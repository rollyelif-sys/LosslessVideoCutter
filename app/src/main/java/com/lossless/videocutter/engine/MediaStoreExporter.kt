package com.lossless.videocutter.engine

import android.content.ContentValues
import android.content.Context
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
import kotlin.coroutines.resume
import java.io.File
import java.io.IOException
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

object MediaStoreExporter {

    private const val OUTPUT_SUBFOLDER = "无损剪辑"

    suspend fun exportToGallery(
        context: Context,
        videoInfo: VideoInfo,
        segments: List<VideoSegment>,
        coverKeyframeUs: Long? = null,
        onProgress: (progress: Float, currentSegment: Int, totalSegments: Int) -> Unit
    ): ExportResult = withContext(Dispatchers.IO) {
        val normalized = LosslessVideoTrimmer.normalizeSegments(segments)
        if (normalized.isEmpty()) {
            throw IllegalArgumentException("请先添加至少一个有效的保留片段")
        }

        val startClockMs = SystemClock.elapsedRealtime()
        val outputFileName = buildOutputFileName(videoInfo.displayName)
        val displayPath = "Movies/$OUTPUT_SUBFOLDER/$outputFileName"

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            exportWithMediaStoreApi29Plus(
                context = context,
                videoInfo = videoInfo,
                segments = normalized,
                coverKeyframeUs = coverKeyframeUs,
                outputFileName = outputFileName,
                displayPath = displayPath,
                startClockMs = startClockMs,
                onProgress = onProgress
            )
        } else {
            exportLegacyApi26To28(
                context = context,
                videoInfo = videoInfo,
                segments = normalized,
                coverKeyframeUs = coverKeyframeUs,
                outputFileName = outputFileName,
                displayPath = displayPath,
                startClockMs = startClockMs,
                onProgress = onProgress
            )
        }
    }

    private suspend fun exportWithMediaStoreApi29Plus(
        context: Context,
        videoInfo: VideoInfo,
        segments: List<VideoSegment>,
        coverKeyframeUs: Long?,
        outputFileName: String,
        displayPath: String,
        startClockMs: Long,
        onProgress: (Float, Int, Int) -> Unit
    ): ExportResult {
        val resolver = context.contentResolver
        val relativePath = "${Environment.DIRECTORY_MOVIES}/$OUTPUT_SUBFOLDER"

        val values = ContentValues().apply {
            put(MediaStore.Video.Media.DISPLAY_NAME, outputFileName)
            put(MediaStore.Video.Media.MIME_TYPE, "video/mp4")
            put(MediaStore.Video.Media.RELATIVE_PATH, relativePath)
            put(MediaStore.Video.Media.IS_PENDING, 1)
        }

        val collection = MediaStore.Video.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
        val outputUri = resolver.insert(collection, values)
            ?: throw IOException("无法在系统相册目录 Movies/$OUTPUT_SUBFOLDER 创建输出文件")

        try {
            resolver.openFileDescriptor(outputUri, "rw")?.use { pfd ->
                LosslessVideoTrimmer.trimAndConcat(
                    context = context,
                    sourceUri = videoInfo.uri,
                    outputFd = pfd.fileDescriptor,
                    rawSegments = segments,
                    coverKeyframeUs = coverKeyframeUs,
                    onProgress = onProgress
                )
            } ?: throw IOException("无法获取输出文件写入句柄")

            // 清除 IS_PENDING 标志，系统相册会立即自动索引并显示该视频
            val doneValues = ContentValues().apply {
                put(MediaStore.Video.Media.IS_PENDING, 0)
            }
            resolver.update(outputUri, doneValues, null, null)

            val outputSizeBytes = queryFileSize(context, outputUri)
            val elapsedMs = (SystemClock.elapsedRealtime() - startClockMs).coerceAtLeast(1L)

            return ExportResult(
                outputUri = outputUri,
                displayName = outputFileName,
                displayPath = displayPath,
                elapsedMs = elapsedMs,
                outputSizeBytes = outputSizeBytes,
                originalSizeBytes = videoInfo.fileSizeBytes,
                segmentCount = segments.size
            )
        } catch (t: Throwable) {
            // 导出失败或取消时清理未完成的占位记录，防止相册出现损坏文件
            runCatching { resolver.delete(outputUri, null, null) }
            throw t
        }
    }

    @Suppress("DEPRECATION")
    private suspend fun exportLegacyApi26To28(
        context: Context,
        videoInfo: VideoInfo,
        segments: List<VideoSegment>,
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
                    sourceUri = videoInfo.uri,
                    outputFd = pfd.fileDescriptor,
                    rawSegments = segments,
                    coverKeyframeUs = coverKeyframeUs,
                    onProgress = onProgress
                )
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
                originalSizeBytes = videoInfo.fileSizeBytes,
                segmentCount = segments.size
            )
        } catch (t: Throwable) {
            runCatching { if (outputFile.exists()) outputFile.delete() }
            throw t
        }
    }

    private fun buildOutputFileName(originalName: String): String {
        val baseName = originalName
            .substringBeforeLast('.')
            .replace(Regex("[\\\\/:*?\"<>|]"), "_")
            .trim()
            .ifEmpty { "视频" }
            .take(40)
        val timestamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
        return "${baseName}_无损剪辑_${timestamp}.mp4"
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
