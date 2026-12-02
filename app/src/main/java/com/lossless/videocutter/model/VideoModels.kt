package com.lossless.videocutter.model

import android.net.Uri

/**
 * 单个源视频的完整元数据与编解码参数（用于多视频无损合并兼容性校验）。
 */
data class VideoInfo(
    val uri: Uri,
    val displayName: String,
    val durationMs: Long,
    val width: Int,
    val height: Int,
    val rotationDegrees: Int,
    val fileSizeBytes: Long,
    val averageBitrateBps: Long,
    val videoMime: String? = null,
    val audioMime: String? = null,
    val audioSampleRate: Int = 0,
    val audioChannelCount: Int = 0
) {
    val effectiveWidth: Int
        get() = if (rotationDegrees == 90 || rotationDegrees == 270) height else width

    val effectiveHeight: Int
        get() = if (rotationDegrees == 90 || rotationDegrees == 270) width else height
}

/**
 * 不兼容对比表中的单行参数对比项。
 */
data class CompatibilityItemRow(
    val paramName: String,
    val baseValue: String,
    val candidateValue: String,
    val isMatched: Boolean
)

/**
 * 单个新选视频与当前基准视频的逐项参数对比结果。
 */
data class VideoIncompatibilityReport(
    val baseVideoName: String,
    val candidateVideoName: String,
    val rows: List<CompatibilityItemRow>
)

/**
 * 支持多视频来源的剪辑片段模型（时间单位统一使用微秒 Us，并提供毫秒便捷属性）。
 */
data class VideoSegment(
    val id: Long,
    val sourceUri: Uri,
    val sourceName: String,
    val startUs: Long,
    val endUs: Long,
    val sourceDurationUs: Long,
    val sourceSizeBytes: Long
) {
    val startMs: Long get() = startUs / 1000L
    val endMs: Long get() = endUs / 1000L

    val durationUs: Long
        get() = (endUs - startUs).coerceAtLeast(0L)

    val durationMs: Long
        get() = durationUs / 1000L

    val estimatedBytes: Long
        get() {
            if (sourceDurationUs <= 0L || sourceSizeBytes <= 0L) return 0L
            val ratio = (durationUs.toDouble() / sourceDurationUs.toDouble()).coerceIn(0.0, 1.0)
            return (sourceSizeBytes * ratio).toLong()
        }
}

data class ExportResult(
    val outputUri: Uri,
    val displayName: String,
    val displayPath: String,
    val elapsedMs: Long,
    val outputSizeBytes: Long,
    val originalSizeBytes: Long,
    val segmentCount: Int,
    val sourceVideoCount: Int = 1
)

enum class ExportTaskStatus {
    QUEUED,
    RUNNING,
    COMPLETED,
    FAILED,
    CANCELLED
}

/**
 * 不可变导出任务快照（与前台编辑器状态彻底解耦）。
 */
data class ExportTask(
    val taskId: String,
    val title: String,
    val primaryVideoInfo: VideoInfo,
    val totalOriginalSizeBytes: Long,
    val segments: List<VideoSegment>,
    val coverSourceUri: Uri?,
    val coverKeyframeUs: Long?,
    val estimatedDurationMs: Long,
    val estimatedSizeBytes: Long,
    val status: ExportTaskStatus = ExportTaskStatus.QUEUED,
    val progress: Float = 0f,
    val currentSegment: Int = 1,
    val totalSegments: Int = 1,
    val result: ExportResult? = null,
    val errorMessage: String? = null,
    val createdAtMs: Long = System.currentTimeMillis()
)
