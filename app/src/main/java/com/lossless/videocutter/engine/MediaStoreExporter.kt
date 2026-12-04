package com.lossless.videocutter.engine

import android.content.ContentValues
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Matrix
import android.media.MediaMetadataRetriever
import android.media.MediaScannerConnection
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.os.SystemClock
import android.provider.MediaStore
import android.provider.OpenableColumns
import com.lossless.videocutter.model.ExportAction
import com.lossless.videocutter.model.ExportMode
import com.lossless.videocutter.model.ExportResult
import com.lossless.videocutter.model.NormalizedCropRect
import com.lossless.videocutter.model.VideoInfo
import com.lossless.videocutter.model.VideoSegment
import com.lossless.videocutter.util.AppPreferences
import com.lossless.videocutter.util.CrashLogger
import com.lossless.videocutter.util.SessionLogger
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.File
import java.io.FileInputStream
import java.io.IOException
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.coroutines.resume

object MediaStoreExporter {

    const val OUTPUT_SUBFOLDER = "无损剪辑"
    private const val STREAM_COPY_BUFFER_BYTES = 4 * 1024 * 1024 // 4MB 大缓冲区顺序拷贝
    private const val MIN_CACHE_HEADROOM_BYTES = 200L * 1024L * 1024L // 至少保留 200MB 余量

    suspend fun exportToGallery(
        context: Context,
        taskId: String,
        primaryVideoInfo: VideoInfo,
        totalOriginalSizeBytes: Long,
        segments: List<VideoSegment>,
        customFileSuffix: String? = null,
        coverSourceUri: Uri? = null,
        coverKeyframeUs: Long? = null,
        muteAudio: Boolean = false,
        extraRotationDegrees: Int = 0,
        cropRect: NormalizedCropRect? = null,
        exportAction: ExportAction = ExportAction.VIDEO_MP4,
        onModeResolved: (ExportMode) -> Unit = {},
        onProgress: (progress: Float, currentSegment: Int, totalSegments: Int) -> Unit
    ): ExportResult = withContext(Dispatchers.IO) {
        val normalized = LosslessVideoTrimmer.normalizeSegments(segments)
        if (normalized.isEmpty()) {
            throw IllegalArgumentException("请先添加至少一个有效的保留片段")
        }

        val sourceCount = normalized.map { it.sourceUri }.distinct().size
        val startClockMs = SystemClock.elapsedRealtime()

        // 纯音频无损提取路径（导出 .m4a 至 Music/无损剪辑 或自定义 SAF 目录）
        if (exportAction == ExportAction.AUDIO_ONLY_M4A) {
            onModeResolved(ExportMode.LOSSLESS_DIRECT)
            return@withContext exportAudioOnlyM4a(
                context = context,
                taskId = taskId,
                primaryVideoInfo = primaryVideoInfo,
                totalOriginalSizeBytes = totalOriginalSizeBytes,
                sourceCount = sourceCount,
                segments = normalized,
                customFileSuffix = customFileSuffix,
                startClockMs = startClockMs,
                onProgress = onProgress
            )
        }

        // 执行任务前轻量扫描任务快照中所有源视频，自动决定双引擎路由（无损直拷 vs 兼容硬件转码合并）
        val effectiveCrop = cropRect?.sanitized()?.takeUnless { it.isFullFrame }
        val (scannedMode, sourceInfos) = VideoMetadataReader.scanSourcesForExport(context, normalized)
        val resolvedMode = if (effectiveCrop != null) ExportMode.COMPATIBLE_TRANSCODE else scannedMode
        onModeResolved(resolvedMode)

        val hdrToSdr = AppPreferences.isHdrToSdrEnabled(context)
        val outputFileName = buildOutputFileName(
            originalName = primaryVideoInfo.displayName,
            sourceCount = sourceCount,
            mode = resolvedMode,
            customFileSuffix = customFileSuffix
        )
        val targetRelativePath = AppPreferences.getExportAlbumRelativePath(context)
        SessionLogger.log(
            "Export",
            "路由决议 taskId=$taskId scanned=$scannedMode resolved=$resolvedMode crop=${effectiveCrop != null} " +
                "hdrToSdr=$hdrToSdr dest=$targetRelativePath$outputFileName"
        )

        return@withContext if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            exportWithMediaStoreApi29Plus(
                context = context,
                taskId = taskId,
                totalOriginalSizeBytes = totalOriginalSizeBytes,
                sourceCount = sourceCount,
                segments = normalized,
                sourceInfos = sourceInfos,
                initialMode = resolvedMode,
                coverSourceUri = coverSourceUri,
                coverKeyframeUs = coverKeyframeUs,
                muteAudio = muteAudio,
                extraRotationDegrees = extraRotationDegrees,
                cropRect = effectiveCrop,
                hdrToSdr = hdrToSdr,
                outputFileName = outputFileName,
                targetRelativePath = targetRelativePath,
                startClockMs = startClockMs,
                onModeResolved = onModeResolved,
                onProgress = onProgress
            )
        } else {
            exportLegacyApi26To28(
                context = context,
                totalOriginalSizeBytes = totalOriginalSizeBytes,
                sourceCount = sourceCount,
                segments = normalized,
                sourceInfos = sourceInfos,
                initialMode = resolvedMode,
                coverSourceUri = coverSourceUri,
                coverKeyframeUs = coverKeyframeUs,
                muteAudio = muteAudio,
                extraRotationDegrees = extraRotationDegrees,
                cropRect = effectiveCrop,
                hdrToSdr = hdrToSdr,
                outputFileName = outputFileName,
                targetRelativePath = targetRelativePath,
                startClockMs = startClockMs,
                onModeResolved = onModeResolved,
                onProgress = onProgress
            )
        }
    }

    /**
     * 当前帧原画截图（原始分辨率无缩放，JPEG 95% 保存至自定义 SAF 目录或相册 Pictures/无损剪辑/）。
     */
    suspend fun saveCurrentFrameSnapshot(
        context: Context,
        sourceUri: Uri,
        sourceName: String,
        sourcePosUs: Long,
        extraRotationDegrees: Int = 0
    ): Pair<Uri, String> = withContext(Dispatchers.IO) {
        val retriever = MediaMetadataRetriever()
        var frameBmp: Bitmap? = null
        var rotatedBmp: Bitmap? = null
        try {
            retriever.setDataSource(context, sourceUri)
            frameBmp = retriever.getFrameAtTime(
                sourcePosUs.coerceAtLeast(0L),
                MediaMetadataRetriever.OPTION_CLOSEST
            ) ?: retriever.getFrameAtTime(
                sourcePosUs.coerceAtLeast(0L),
                MediaMetadataRetriever.OPTION_CLOSEST_SYNC
            ) ?: throw IOException("无法截取当前时刻视频帧")

            val rot = ((extraRotationDegrees % 360) + 360) % 360
            val finalBmp = if (rot != 0) {
                val matrix = Matrix().apply { postRotate(rot.toFloat()) }
                Bitmap.createBitmap(frameBmp, 0, 0, frameBmp.width, frameBmp.height, matrix, true)
                    .also { rotatedBmp = it }
            } else {
                frameBmp
            }

            val base = sourceName.substringBeforeLast('.')
                .replace(Regex("[\\\\/:*?\"<>|]"), "_")
                .trim()
                .ifEmpty { "视频截图" }
                .take(32)
            val ts = SimpleDateFormat("yyyyMMdd_HHmmss_SSS", Locale.US).format(Date())
            val fileName = "${base}_原画截图_${ts}.jpg"

            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                val resolver = context.contentResolver
                val relPath = "${Environment.DIRECTORY_PICTURES}/$OUTPUT_SUBFOLDER"
                val values = ContentValues().apply {
                    put(MediaStore.Images.Media.DISPLAY_NAME, fileName)
                    put(MediaStore.Images.Media.MIME_TYPE, "image/jpeg")
                    put(MediaStore.Images.Media.RELATIVE_PATH, relPath)
                    put(MediaStore.Images.Media.IS_PENDING, 1)
                }
                val outUri = resolver.insert(
                    MediaStore.Images.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY),
                    values
                ) ?: throw IOException("无法在系统相册创建截图文件")
                try {
                    resolver.openOutputStream(outUri, "wt")?.use { out ->
                        finalBmp.compress(Bitmap.CompressFormat.JPEG, 95, out)
                        out.flush()
                    } ?: throw IOException("无法写入相册截图流")
                    resolver.update(
                        outUri,
                        ContentValues().apply { put(MediaStore.Images.Media.IS_PENDING, 0) },
                        null,
                        null
                    )
                    return@withContext outUri to "Pictures/$OUTPUT_SUBFOLDER/$fileName"
                } catch (t: Throwable) {
                    runCatching { resolver.delete(outUri, null, null) }
                    throw t
                }
            } else {
                @Suppress("DEPRECATION")
                val picDir = File(
                    Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_PICTURES),
                    OUTPUT_SUBFOLDER
                )
                if (!picDir.exists()) picDir.mkdirs()
                val outFile = File(picDir, fileName)
                outFile.outputStream().use { out ->
                    finalBmp.compress(Bitmap.CompressFormat.JPEG, 95, out)
                    out.flush()
                }
                MediaScannerConnection.scanFile(context, arrayOf(outFile.absolutePath), arrayOf("image/jpeg"), null)
                return@withContext Uri.fromFile(outFile) to "Pictures/$OUTPUT_SUBFOLDER/$fileName"
            }
        } finally {
            runCatching { retriever.release() }
            if (rotatedBmp != null && rotatedBmp !== frameBmp) {
                runCatching { rotatedBmp?.recycle() }
            }
            runCatching { frameBmp?.recycle() }
        }
    }

    private suspend fun exportAudioOnlyM4a(
        context: Context,
        taskId: String,
        primaryVideoInfo: VideoInfo,
        totalOriginalSizeBytes: Long,
        sourceCount: Int,
        segments: List<VideoSegment>,
        customFileSuffix: String?,
        startClockMs: Long,
        onProgress: (Float, Int, Int) -> Unit
    ): ExportResult {
        val baseName = primaryVideoInfo.displayName
            .substringBeforeLast('.')
            .replace(Regex("[\\\\/:*?\"<>|]"), "_")
            .trim()
            .ifEmpty { "音频" }
            .take(36)
        val suffix = customFileSuffix?.replace(Regex("[\\\\/:*?\"<>|\\s]"), "")?.take(24).orEmpty()
        val ts = SimpleDateFormat("yyyyMMdd_HHmmss_SSS", Locale.US).format(Date())
        val outputFileName = "${baseName}_提取音频${suffix}_${ts}.m4a"

        val tempFile = ExportTempCleaner.tempFileForTask(context, taskId)
        try {
            if (tempFile.exists()) runCatching { tempFile.delete() }
            LosslessVideoTrimmer.extractAudioOnly(
                context = context,
                outputPath = tempFile.absolutePath,
                outputFd = null,
                rawSegments = segments
            ) { p, cur, tot ->
                onProgress((p * 0.90f).coerceIn(0f, 0.90f), cur, tot)
            }

            currentCoroutineContext().ensureActive()
            val stagedSize = tempFile.length().coerceAtLeast(1L)

            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                val resolver = context.contentResolver
                val relPath = "${Environment.DIRECTORY_MUSIC}/$OUTPUT_SUBFOLDER"
                val nowSec = System.currentTimeMillis() / 1000L
                val values = ContentValues().apply {
                    put(MediaStore.Audio.Media.DISPLAY_NAME, outputFileName)
                    put(MediaStore.Audio.Media.MIME_TYPE, "audio/mp4")
                    put(MediaStore.Audio.Media.RELATIVE_PATH, relPath)
                    put(MediaStore.Audio.Media.DATE_ADDED, nowSec)
                    put(MediaStore.Audio.Media.DATE_MODIFIED, nowSec)
                    put(MediaStore.Audio.Media.IS_PENDING, 1)
                }
                val collection = MediaStore.Audio.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
                val outUri = resolver.insert(collection, values)
                    ?: throw IOException("无法在 Music/$OUTPUT_SUBFOLDER 创建音频文件")
                try {
                    copyTempFileToMediaStore(context, tempFile, outUri, segments.size, onProgress)
                    runCatching { tempFile.delete() }
                    val actualSize = queryActualStatSize(context, outUri).takeIf { it > 0L } ?: stagedSize
                    val doneValues = ContentValues().apply {
                        put(MediaStore.Audio.Media.IS_PENDING, 0)
                        put(MediaStore.Audio.Media.SIZE, actualSize)
                    }
                    resolver.update(outUri, doneValues, null, null)
                    onProgress(1f, segments.size, segments.size)
                    return ExportResult(
                        outputUri = outUri,
                        displayName = outputFileName,
                        displayPath = "Music/$OUTPUT_SUBFOLDER/$outputFileName",
                        elapsedMs = (SystemClock.elapsedRealtime() - startClockMs).coerceAtLeast(1L),
                        outputSizeBytes = actualSize,
                        originalSizeBytes = totalOriginalSizeBytes,
                        segmentCount = segments.size,
                        sourceVideoCount = sourceCount,
                        exportMode = ExportMode.LOSSLESS_DIRECT,
                        exportAction = ExportAction.AUDIO_ONLY_M4A
                    )
                } catch (t: Throwable) {
                    runCatching { resolver.delete(outUri, null, null) }
                    throw t
                }
            } else {
                @Suppress("DEPRECATION")
                val musicDir = File(
                    Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_MUSIC),
                    OUTPUT_SUBFOLDER
                )
                if (!musicDir.exists()) musicDir.mkdirs()
                val outFile = File(musicDir, outputFileName)
                tempFile.copyTo(outFile, overwrite = true)
                runCatching { tempFile.delete() }
                MediaScannerConnection.scanFile(context, arrayOf(outFile.absolutePath), arrayOf("audio/mp4"), null)
                onProgress(1f, segments.size, segments.size)
                return ExportResult(
                    outputUri = Uri.fromFile(outFile),
                    displayName = outputFileName,
                    displayPath = "Music/$OUTPUT_SUBFOLDER/$outputFileName",
                    elapsedMs = (SystemClock.elapsedRealtime() - startClockMs).coerceAtLeast(1L),
                    outputSizeBytes = outFile.length(),
                    originalSizeBytes = totalOriginalSizeBytes,
                    segmentCount = segments.size,
                    sourceVideoCount = sourceCount,
                    exportMode = ExportMode.LOSSLESS_DIRECT,
                    exportAction = ExportAction.AUDIO_ONLY_M4A
                )
            }
        } finally {
            if (tempFile.exists()) runCatching { tempFile.delete() }
        }
    }

    @Suppress("DEPRECATION")
    private suspend fun exportWithMediaStoreApi29Plus(
        context: Context,
        taskId: String,
        totalOriginalSizeBytes: Long,
        sourceCount: Int,
        segments: List<VideoSegment>,
        sourceInfos: Map<Uri, VideoInfo>,
        initialMode: ExportMode,
        coverSourceUri: Uri?,
        coverKeyframeUs: Long?,
        muteAudio: Boolean,
        extraRotationDegrees: Int,
        cropRect: NormalizedCropRect?,
        hdrToSdr: Boolean,
        outputFileName: String,
        targetRelativePath: String,
        startClockMs: Long,
        onModeResolved: (ExportMode) -> Unit,
        onProgress: (Float, Int, Int) -> Unit
    ): ExportResult {
        val resolver = context.contentResolver
        val normalizedRelPath = AppPreferences.normalizeWritableRelativePath(targetRelativePath)
            ?: "${Environment.DIRECTORY_MOVIES}/$OUTPUT_SUBFOLDER/"
        val fallbackRootPath = "${Environment.DIRECTORY_MOVIES}/"
        val nowSec = System.currentTimeMillis() / 1000L
        val collection = MediaStore.Video.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)

        var effectiveRelativePath = normalizedRelPath
        var fallbackNotice: String? = null

        fun buildInsertValues(relPath: String): ContentValues = ContentValues().apply {
            put(MediaStore.Video.Media.DISPLAY_NAME, outputFileName)
            put(MediaStore.Video.Media.MIME_TYPE, "video/mp4")
            put(MediaStore.Video.Media.RELATIVE_PATH, relPath)
            put(MediaStore.Video.Media.DATE_ADDED, nowSec)
            put(MediaStore.Video.Media.DATE_MODIFIED, nowSec)
            put(MediaStore.Video.Media.IS_PENDING, 1)
        }

        val outputUri = try {
            resolver.insert(collection, buildInsertValues(effectiveRelativePath))
        } catch (e: IllegalArgumentException) {
            CrashLogger.recordNonFatal("MediaStoreInsert_RelPath", e)
            if (!effectiveRelativePath.equals(fallbackRootPath, ignoreCase = true)) {
                effectiveRelativePath = fallbackRootPath
                fallbackNotice = "所选相册路径暂不兼容，已自动回退保存至「Movies/」"
                resolver.insert(collection, buildInsertValues(effectiveRelativePath))
            } else {
                throw e
            }
        } ?: run {
            if (!effectiveRelativePath.equals(fallbackRootPath, ignoreCase = true)) {
                effectiveRelativePath = fallbackRootPath
                fallbackNotice = "所选相册路径暂不兼容，已自动回退保存至「Movies/」"
                resolver.insert(collection, buildInsertValues(effectiveRelativePath))
            } else {
                null
            }
        } ?: throw IOException("无法在系统相册目录 $effectiveRelativePath 创建输出文件")

        val finalDisplayPath = "${effectiveRelativePath.trimEnd('/')}/$outputFileName"

        val estimatedOutputBytes = segments.sumOf { it.estimatedBytes }.coerceAtLeast(1024L * 1024L)
        val usableCacheBytes = runCatching { context.cacheDir.usableSpace }.getOrDefault(0L)
        val canStageInCache = usableCacheBytes > (estimatedOutputBytes * 1.2).toLong() &&
            (usableCacheBytes - estimatedOutputBytes) >= MIN_CACHE_HEADROOM_BYTES

        val tempCacheFile = ExportTempCleaner.tempFileForTask(context, taskId)
        var actualMode = initialMode

        try {
            if (initialMode == ExportMode.COMPATIBLE_TRANSCODE) {
                // 路径 B：异规格硬件转码合并（先写内部 cacheDir 独立临时文件，完成后 4MB 缓冲区顺序拷贝到 MediaStore）
                if (tempCacheFile.exists()) runCatching { tempCacheFile.delete() }
                CompatibleVideoMerger.mergeWithHardwareTranscode(
                    context = context,
                    outputPath = tempCacheFile.absolutePath,
                    segments = segments,
                    sourceInfos = sourceInfos,
                    muteAudio = muteAudio,
                    extraRotationDegrees = extraRotationDegrees,
                    hdrToSdr = hdrToSdr,
                    cropRect = cropRect
                ) { transcodeProgress, currentSeg, totalSeg ->
                    onProgress((transcodeProgress * 0.90f).coerceIn(0f, 0.90f), currentSeg, totalSeg)
                }
                copyTempFileToMediaStore(
                    context = context,
                    tempFile = tempCacheFile,
                    outputUri = outputUri,
                    segmentCount = segments.size,
                    onProgress = onProgress
                )
                runCatching { tempCacheFile.delete() }
            } else {
                // 路径 A：极速无损直拷（若仅音频不同且流复制遇到异常，自动兜底到兼容硬件转码）
                try {
                    if (canStageInCache) {
                        if (tempCacheFile.exists()) runCatching { tempCacheFile.delete() }
                        LosslessVideoTrimmer.trimAndConcat(
                            context = context,
                            outputPath = tempCacheFile.absolutePath,
                            outputFd = null,
                            rawSegments = segments,
                            coverSourceUri = coverSourceUri,
                            coverKeyframeUs = coverKeyframeUs,
                            muteAudio = muteAudio,
                            extraRotationDegrees = extraRotationDegrees
                        ) { muxProgress, currentSeg, totalSeg ->
                            onProgress((muxProgress * 0.90f).coerceIn(0f, 0.90f), currentSeg, totalSeg)
                        }
                        copyTempFileToMediaStore(
                            context = context,
                            tempFile = tempCacheFile,
                            outputUri = outputUri,
                            segmentCount = segments.size,
                            onProgress = onProgress
                        )
                        runCatching { tempCacheFile.delete() }
                    } else {
                        resolver.openFileDescriptor(outputUri, "rw")?.use { pfd ->
                            LosslessVideoTrimmer.trimAndConcat(
                                context = context,
                                outputPath = null,
                                outputFd = pfd.fileDescriptor,
                                rawSegments = segments,
                                coverSourceUri = coverSourceUri,
                                coverKeyframeUs = coverKeyframeUs,
                                muteAudio = muteAudio,
                                extraRotationDegrees = extraRotationDegrees,
                                onProgress = onProgress
                            )
                            runCatching { pfd.fileDescriptor.sync() }
                        } ?: throw IOException("无法获取输出文件写入句柄")
                    }
                } catch (e: Throwable) {
                    if (e is CancellationException) throw e
                    if (sourceCount <= 1) throw e
                    // 多源无损直拷意外失败时自动无缝兜底到硬件转码合并
                    actualMode = ExportMode.COMPATIBLE_TRANSCODE
                    onModeResolved(actualMode)
                    if (tempCacheFile.exists()) runCatching { tempCacheFile.delete() }
                    CompatibleVideoMerger.mergeWithHardwareTranscode(
                        context = context,
                        outputPath = tempCacheFile.absolutePath,
                        segments = segments,
                        sourceInfos = sourceInfos,
                        muteAudio = muteAudio,
                        extraRotationDegrees = extraRotationDegrees,
                        hdrToSdr = hdrToSdr,
                        cropRect = cropRect
                    ) { transcodeProgress, currentSeg, totalSeg ->
                        onProgress((transcodeProgress * 0.90f).coerceIn(0f, 0.90f), currentSeg, totalSeg)
                    }
                    copyTempFileToMediaStore(
                        context = context,
                        tempFile = tempCacheFile,
                        outputUri = outputUri,
                        segmentCount = segments.size,
                        onProgress = onProgress
                    )
                    runCatching { tempCacheFile.delete() }
                }
            }

            // 落盘关闭后显式更新 SIZE、DURATION、DATE_MODIFIED 与 IS_PENDING = 0
            val actualSizeBytes = queryActualStatSize(context, outputUri)
            val estimatedDurMs = segments.sumOf { it.durationMs }.coerceAtLeast(1L)
            val actualDurationMs = readActualDurationMs(context, outputUri, estimatedDurMs)
            val finishSec = System.currentTimeMillis() / 1000L

            val doneValues = ContentValues().apply {
                put(MediaStore.Video.Media.IS_PENDING, 0)
                put(MediaStore.Video.Media.DATE_MODIFIED, finishSec)
                if (actualSizeBytes > 0L) {
                    put(MediaStore.Video.Media.SIZE, actualSizeBytes)
                }
                if (actualDurationMs > 0L) {
                    put(MediaStore.Video.Media.DURATION, actualDurationMs)
                }
            }
            resolver.update(outputUri, doneValues, null, null)

            val realFilePath = queryDataFilePath(context, outputUri)
            if (!realFilePath.isNullOrBlank()) {
                withTimeoutOrNull(1_500L) {
                    suspendCancellableCoroutine<Unit> { cont ->
                        MediaScannerConnection.scanFile(
                            context,
                            arrayOf(realFilePath),
                            arrayOf("video/mp4")
                        ) { _, _ ->
                            if (cont.isActive) cont.resume(Unit)
                        }
                    }
                }
            }

            onProgress(1f, segments.size, segments.size)
            val finalSize = if (actualSizeBytes > 0L) actualSizeBytes else queryFileSize(context, outputUri)
            val elapsedMs = (SystemClock.elapsedRealtime() - startClockMs).coerceAtLeast(1L)

            return ExportResult(
                outputUri = outputUri,
                displayName = outputFileName,
                displayPath = finalDisplayPath,
                elapsedMs = elapsedMs,
                outputSizeBytes = finalSize,
                originalSizeBytes = totalOriginalSizeBytes,
                segmentCount = segments.size,
                sourceVideoCount = sourceCount,
                exportMode = actualMode,
                fallbackNotice = fallbackNotice
            )
        } catch (t: Throwable) {
            runCatching { resolver.delete(outputUri, null, null) }
            throw t
        } finally {
            if (tempCacheFile.exists()) {
                runCatching { tempCacheFile.delete() }
            }
        }
    }

    private suspend fun copyTempFileToMediaStore(
        context: Context,
        tempFile: File,
        outputUri: Uri,
        segmentCount: Int,
        onProgress: (Float, Int, Int) -> Unit
    ) {
        val tempLength = tempFile.length().coerceAtLeast(1L)
        context.contentResolver.openOutputStream(outputUri, "wt")?.use { outStream ->
            FileInputStream(tempFile).use { inStream ->
                val copyBuffer = ByteArray(STREAM_COPY_BUFFER_BYTES)
                var copiedBytes = 0L
                var lastCopyEmitMs = 0L
                while (true) {
                    currentCoroutineContext().ensureActive()
                    val read = inStream.read(copyBuffer)
                    if (read <= 0) break
                    outStream.write(copyBuffer, 0, read)
                    copiedBytes += read
                    val nowMs = SystemClock.elapsedRealtime()
                    if (nowMs - lastCopyEmitMs >= 200L) {
                        lastCopyEmitMs = nowMs
                        val copyRatio = (copiedBytes.toFloat() / tempLength.toFloat()).coerceIn(0f, 1f)
                        onProgress(0.90f + copyRatio * 0.09f, segmentCount, segmentCount)
                    }
                }
                outStream.flush()
            }
        } ?: throw IOException("无法打开目标相册输出流")
    }

    @Suppress("DEPRECATION")
    private suspend fun exportLegacyApi26To28(
        context: Context,
        totalOriginalSizeBytes: Long,
        sourceCount: Int,
        segments: List<VideoSegment>,
        sourceInfos: Map<Uri, VideoInfo>,
        initialMode: ExportMode,
        coverSourceUri: Uri?,
        coverKeyframeUs: Long?,
        muteAudio: Boolean,
        extraRotationDegrees: Int,
        cropRect: NormalizedCropRect?,
        hdrToSdr: Boolean,
        outputFileName: String,
        targetRelativePath: String,
        startClockMs: Long,
        onModeResolved: (ExportMode) -> Unit,
        onProgress: (Float, Int, Int) -> Unit
    ): ExportResult {
        val normalizedRel = AppPreferences.normalizeWritableRelativePath(targetRelativePath)
            ?: "${Environment.DIRECTORY_MOVIES}/$OUTPUT_SUBFOLDER/"
        val parts = normalizedRel.trim('/').split('/').filter { it.isNotBlank() }
        val rootType = if (parts.firstOrNull().equals(Environment.DIRECTORY_DCIM, ignoreCase = true)) {
            Environment.DIRECTORY_DCIM
        } else {
            Environment.DIRECTORY_MOVIES
        }
        val baseDir = Environment.getExternalStoragePublicDirectory(rootType)
        val subPath = parts.drop(1).joinToString(File.separator)
        val outputDir = if (subPath.isNotBlank()) File(baseDir, subPath) else baseDir
        if (!outputDir.exists() && !outputDir.mkdirs()) {
            throw IOException("无法创建输出目录: ${outputDir.absolutePath}")
        }
        val displayPath = "${normalizedRel.trimEnd('/')}/$outputFileName"
        val outputFile = File(outputDir, outputFileName)
        var actualMode = initialMode

        try {
            if (initialMode == ExportMode.COMPATIBLE_TRANSCODE) {
                CompatibleVideoMerger.mergeWithHardwareTranscode(
                    context = context,
                    outputPath = outputFile.absolutePath,
                    segments = segments,
                    sourceInfos = sourceInfos,
                    muteAudio = muteAudio,
                    extraRotationDegrees = extraRotationDegrees,
                    hdrToSdr = hdrToSdr,
                    cropRect = cropRect,
                    onProgress = onProgress
                )
            } else {
                try {
                    LosslessVideoTrimmer.trimAndConcat(
                        context = context,
                        outputPath = outputFile.absolutePath,
                        outputFd = null,
                        rawSegments = segments,
                        coverSourceUri = coverSourceUri,
                        coverKeyframeUs = coverKeyframeUs,
                        muteAudio = muteAudio,
                        extraRotationDegrees = extraRotationDegrees,
                        onProgress = onProgress
                    )
                } catch (e: Throwable) {
                    if (e is CancellationException) throw e
                    if (sourceCount <= 1) throw e
                    actualMode = ExportMode.COMPATIBLE_TRANSCODE
                    onModeResolved(actualMode)
                    if (outputFile.exists()) runCatching { outputFile.delete() }
                    CompatibleVideoMerger.mergeWithHardwareTranscode(
                        context = context,
                        outputPath = outputFile.absolutePath,
                        segments = segments,
                        sourceInfos = sourceInfos,
                        muteAudio = muteAudio,
                        extraRotationDegrees = extraRotationDegrees,
                        hdrToSdr = hdrToSdr,
                        cropRect = cropRect,
                        onProgress = onProgress
                    )
                }
            }

            val scannedUri = withTimeoutOrNull(3_000L) {
                suspendCancellableCoroutine<Uri?> { cont ->
                    MediaScannerConnection.scanFile(
                        context,
                        arrayOf(outputFile.absolutePath),
                        arrayOf("video/mp4")
                    ) { _, uri ->
                        if (cont.isActive) cont.resume(uri)
                    }
                }
            }

            val elapsedMs = (SystemClock.elapsedRealtime() - startClockMs).coerceAtLeast(1L)
            return ExportResult(
                outputUri = scannedUri ?: Uri.fromFile(outputFile),
                displayName = outputFileName,
                displayPath = displayPath,
                elapsedMs = elapsedMs,
                outputSizeBytes = outputFile.length(),
                originalSizeBytes = totalOriginalSizeBytes,
                segmentCount = segments.size,
                sourceVideoCount = sourceCount,
                exportMode = actualMode
            )
        } catch (t: Throwable) {
            runCatching { if (outputFile.exists()) outputFile.delete() }
            throw t
        }
    }

    private fun buildOutputFileName(
        originalName: String,
        sourceCount: Int,
        mode: ExportMode,
        customFileSuffix: String? = null
    ): String {
        val baseName = originalName
            .substringBeforeLast('.')
            .replace(Regex("[\\\\/:*?\"<>|]"), "_")
            .trim()
            .ifEmpty { "视频" }
            .take(36)
        val tag = when {
            mode == ExportMode.COMPATIBLE_TRANSCODE -> "兼容合并${sourceCount}段"
            sourceCount > 1 -> "合并${sourceCount}段"
            else -> "无损剪辑"
        }
        val cleanSuffix = customFileSuffix
            ?.replace(Regex("[\\\\/:*?\"<>|\\s]"), "")
            ?.take(24)
            .orEmpty()
        val timestamp = SimpleDateFormat("yyyyMMdd_HHmmss_SSS", Locale.US).format(Date())
        return "${baseName}_${tag}${cleanSuffix}_${timestamp}.mp4"
    }

    private fun queryActualStatSize(context: Context, uri: Uri): Long {
        val stat = runCatching {
            context.contentResolver.openFileDescriptor(uri, "r")?.use { it.statSize } ?: 0L
        }.getOrDefault(0L)
        return if (stat > 0L) stat else queryFileSize(context, uri)
    }

    private fun readActualDurationMs(context: Context, uri: Uri, fallbackMs: Long): Long {
        val retriever = MediaMetadataRetriever()
        return try {
            retriever.setDataSource(context, uri)
            retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)
                ?.toLongOrNull()
                ?.takeIf { it > 0L }
                ?: fallbackMs
        } catch (_: Exception) {
            fallbackMs
        } finally {
            runCatching { retriever.release() }
        }
    }

    @Suppress("DEPRECATION")
    private fun queryDataFilePath(context: Context, uri: Uri): String? {
        return runCatching {
            context.contentResolver.query(
                uri,
                arrayOf(MediaStore.Video.Media.DATA),
                null,
                null,
                null
            )?.use { cursor ->
                if (cursor.moveToFirst()) {
                    val idx = cursor.getColumnIndex(MediaStore.Video.Media.DATA)
                    if (idx >= 0) cursor.getString(idx) else null
                } else {
                    null
                }
            }
        }.getOrNull()
    }

    private fun queryFileSize(context: Context, uri: Uri): Long {
        context.contentResolver.query(
            uri,
            arrayOf(OpenableColumns.SIZE),
            null,
            null,
            null
        )?.use { cursor ->
            if (cursor.moveToFirst()) {
                val idx = cursor.getColumnIndex(OpenableColumns.SIZE)
                if (idx >= 0 && !cursor.isNull(idx)) {
                    val size = cursor.getLong(idx)
                    if (size > 0L) return size
                }
            }
        }
        return context.contentResolver.openAssetFileDescriptor(uri, "r")?.use { it.length } ?: 0L
    }
}
