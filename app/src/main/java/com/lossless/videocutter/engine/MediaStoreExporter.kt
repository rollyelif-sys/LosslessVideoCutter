package com.lossless.videocutter.engine

import android.content.ContentValues
import android.content.Context
import android.media.MediaMetadataRetriever
import android.media.MediaScannerConnection
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import android.provider.MediaStore
import android.provider.OpenableColumns
import com.lossless.videocutter.model.ExportResult
import com.lossless.videocutter.model.VideoInfo
import com.lossless.videocutter.model.VideoSegment
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.File
import java.io.IOException
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.coroutines.resume

object MediaStoreExporter {

    const val OUTPUT_SUBFOLDER = "无损剪辑"

    suspend fun exportToGallery(
        context: Context,
        primaryVideoInfo: VideoInfo,
        totalOriginalSizeBytes: Long,
        segments: List<VideoSegment>,
        coverSourceUri: Uri? = null,
        coverKeyframeUs: Long? = null,
        onProgress: (progress: Float, currentSegment: Int, totalSegments: Int) -> Unit
    ): ExportResult = withContext(Dispatchers.IO) {
        val normalized = LosslessVideoTrimmer.normalizeSegments(segments)
        if (normalized.isEmpty()) {
            throw IllegalArgumentException("请先添加至少一个有效的保留片段")
        }

        val sourceCount = normalized.map { it.sourceUri }.distinct().size
        val startClockMs = SystemClock.elapsedRealtime()
        val outputFileName = buildOutputFileName(primaryVideoInfo.displayName, sourceCount)
        val displayPath = "Movies/$OUTPUT_SUBFOLDER/$outputFileName"

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            exportWithMediaStoreApi29Plus(
                context = context,
                totalOriginalSizeBytes = totalOriginalSizeBytes,
                sourceCount = sourceCount,
                segments = normalized,
                coverSourceUri = coverSourceUri,
                coverKeyframeUs = coverKeyframeUs,
                outputFileName = outputFileName,
                displayPath = displayPath,
                startClockMs = startClockMs,
                onProgress = onProgress
            )
        } else {
            exportLegacyApi26To28(
                context = context,
                totalOriginalSizeBytes = totalOriginalSizeBytes,
                sourceCount = sourceCount,
                segments = normalized,
                coverSourceUri = coverSourceUri,
                coverKeyframeUs = coverKeyframeUs,
                outputFileName = outputFileName,
                displayPath = displayPath,
                startClockMs = startClockMs,
                onProgress = onProgress
            )
        }
    }

    @Suppress("DEPRECATION")
    private suspend fun exportWithMediaStoreApi29Plus(
        context: Context,
        totalOriginalSizeBytes: Long,
        sourceCount: Int,
        segments: List<VideoSegment>,
        coverSourceUri: Uri?,
        coverKeyframeUs: Long?,
        outputFileName: String,
        displayPath: String,
        startClockMs: Long,
        onProgress: (Float, Int, Int) -> Unit
    ): ExportResult {
        val resolver = context.contentResolver
        val relativePath = "${Environment.DIRECTORY_MOVIES}/$OUTPUT_SUBFOLDER"
        val nowSec = System.currentTimeMillis() / 1000L

        val values = ContentValues().apply {
            put(MediaStore.Video.Media.DISPLAY_NAME, outputFileName)
            put(MediaStore.Video.Media.MIME_TYPE, "video/mp4")
            put(MediaStore.Video.Media.RELATIVE_PATH, relativePath)
            put(MediaStore.Video.Media.DATE_ADDED, nowSec)
            put(MediaStore.Video.Media.DATE_MODIFIED, nowSec)
            put(MediaStore.Video.Media.IS_PENDING, 1)
        }

        val collection = MediaStore.Video.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
        val outputUri = resolver.insert(collection, values)
            ?: throw IOException("无法在系统相册目录 Movies/$OUTPUT_SUBFOLDER 创建输出文件")

        try {
            // 1. 完成全部流复制写入，并确保 MediaMuxer.release() 与 ParcelFileDescriptor.close() 均已彻底关闭落盘
            resolver.openFileDescriptor(outputUri, "rw")?.use { pfd ->
                LosslessVideoTrimmer.trimAndConcat(
                    context = context,
                    outputFd = pfd.fileDescriptor,
                    rawSegments = segments,
                    coverSourceUri = coverSourceUri,
                    coverKeyframeUs = coverKeyframeUs,
                    onProgress = onProgress
                )
                runCatching { pfd.fileDescriptor.sync() }
            } ?: throw IOException("无法获取输出文件写入句柄")

            // 2. 落盘关闭后显式读取真实输出字节数与时长
            val actualSizeBytes = queryActualStatSize(context, outputUri)
            val estimatedDurMs = segments.sumOf { it.durationMs }.coerceAtLeast(1L)
            val actualDurationMs = readActualDurationMs(context, outputUri, estimatedDurMs)
            val finishSec = System.currentTimeMillis() / 1000L

            // 3. 显式将 SIZE、DURATION、DATE_MODIFIED 与 IS_PENDING = 0 一并写回 MediaStore 索引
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

            // 4. 额外触发 MediaScannerConnection.scanFile 确保各厂商定制 ROM 相册与本应用 MediaStore 立即索引可见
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

            val finalSize = if (actualSizeBytes > 0L) actualSizeBytes else queryFileSize(context, outputUri)
            val elapsedMs = (SystemClock.elapsedRealtime() - startClockMs).coerceAtLeast(1L)

            return ExportResult(
                outputUri = outputUri,
                displayName = outputFileName,
                displayPath = displayPath,
                elapsedMs = elapsedMs,
                outputSizeBytes = finalSize,
                originalSizeBytes = totalOriginalSizeBytes,
                segmentCount = segments.size,
                sourceVideoCount = sourceCount
            )
        } catch (t: Throwable) {
            runCatching { resolver.delete(outputUri, null, null) }
            throw t
        }
    }

    @Suppress("DEPRECATION")
    private suspend fun exportLegacyApi26To28(
        context: Context,
        totalOriginalSizeBytes: Long,
        sourceCount: Int,
        segments: List<VideoSegment>,
        coverSourceUri: Uri?,
        coverKeyframeUs: Long?,
        outputFileName: String,
        displayPath: String,
        startClockMs: Long,
        onProgress: (Float, Int, Int) -> Unit
    ): ExportResult {
        val moviesDir = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_MOVIES)
        val outputDir = File(moviesDir, OUTPUT_SUBFOLDER)
        if (!outputDir.exists() && !outputDir.mkdirs()) {
            throw IOException("无法创建输出目录: ${outputDir.absolutePath}")
        }
        val outputFile = File(outputDir, outputFileName)

        try {
            ParcelFileDescriptor.open(
                outputFile,
                ParcelFileDescriptor.MODE_CREATE or
                    ParcelFileDescriptor.MODE_TRUNCATE or
                    ParcelFileDescriptor.MODE_READ_WRITE
            ).use { pfd ->
                LosslessVideoTrimmer.trimAndConcat(
                    context = context,
                    outputFd = pfd.fileDescriptor,
                    rawSegments = segments,
                    coverSourceUri = coverSourceUri,
                    coverKeyframeUs = coverKeyframeUs,
                    onProgress = onProgress
                )
                runCatching { pfd.fileDescriptor.sync() }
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
                sourceVideoCount = sourceCount
            )
        } catch (t: Throwable) {
            runCatching { if (outputFile.exists()) outputFile.delete() }
            throw t
        }
    }

    private fun buildOutputFileName(originalName: String, sourceCount: Int): String {
        val baseName = originalName
            .substringBeforeLast('.')
            .replace(Regex("[\\\\/:*?\"<>|]"), "_")
            .trim()
            .ifEmpty { "视频" }
            .take(36)
        val tag = if (sourceCount > 1) "合并${sourceCount}段" else "无损剪辑"
        val timestamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
        return "${baseName}_${tag}_${timestamp}.mp4"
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
