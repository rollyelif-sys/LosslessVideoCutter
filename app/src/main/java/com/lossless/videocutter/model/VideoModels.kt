package com.lossless.videocutter.model

import android.net.Uri

data class VideoInfo(
    val uri: Uri,
    val displayName: String,
    val durationMs: Long,
    val width: Int,
    val height: Int,
    val rotationDegrees: Int,
    val fileSizeBytes: Long,
    val averageBitrateBps: Long
) {
    val effectiveWidth: Int
        get() = if (rotationDegrees == 90 || rotationDegrees == 270) height else width

    val effectiveHeight: Int
        get() = if (rotationDegrees == 90 || rotationDegrees == 270) width else height
}

data class VideoSegment(
    val id: Long,
    val startMs: Long,
    val endMs: Long
) {
    val durationMs: Long
        get() = (endMs - startMs).coerceAtLeast(0L)
}

data class ExportResult(
    val outputUri: Uri,
    val displayName: String,
    val displayPath: String,
    val elapsedMs: Long,
    val outputSizeBytes: Long,
    val originalSizeBytes: Long,
    val segmentCount: Int
)

sealed interface ExportState {
    data object Idle : ExportState
    data class Exporting(
        val progress: Float,
        val currentSegment: Int,
        val totalSegments: Int
    ) : ExportState

    data class Success(val result: ExportResult) : ExportState
    data class Error(val message: String) : ExportState
}
