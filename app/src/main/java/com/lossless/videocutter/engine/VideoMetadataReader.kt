package com.lossless.videocutter.engine

import android.content.Context
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.provider.OpenableColumns
import com.lossless.videocutter.model.CompatibilityItemRow
import com.lossless.videocutter.model.VideoIncompatibilityReport
import com.lossless.videocutter.model.VideoInfo
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

data class CompatibilityCheckResult(
    val compatible: Boolean,
    val report: VideoIncompatibilityReport
)

object VideoMetadataReader {

    private const val KEY_CROP_LEFT = "crop-left"
    private const val KEY_CROP_RIGHT = "crop-right"
    private const val KEY_CROP_TOP = "crop-top"
    private const val KEY_CROP_BOTTOM = "crop-bottom"

    /**
     * 优先读取 MediaFormat 的显示裁切区域（解决 1080p 宏块对齐编码为 1920x1088 导致误判分辨率不同的问题），
     * 无裁切字段时再回退读取 KEY_WIDTH / KEY_HEIGHT。
     */
    fun extractDisplayResolution(format: MediaFormat): Pair<Int, Int> {
        if (format.containsKey(KEY_CROP_LEFT) &&
            format.containsKey(KEY_CROP_RIGHT) &&
            format.containsKey(KEY_CROP_TOP) &&
            format.containsKey(KEY_CROP_BOTTOM)
        ) {
            val cropW = runCatching {
                format.getInteger(KEY_CROP_RIGHT) - format.getInteger(KEY_CROP_LEFT) + 1
            }.getOrDefault(0)
            val cropH = runCatching {
                format.getInteger(KEY_CROP_BOTTOM) - format.getInteger(KEY_CROP_TOP) + 1
            }.getOrDefault(0)
            if (cropW > 0 && cropH > 0) {
                return cropW to cropH
            }
        }
        val w = if (format.containsKey(MediaFormat.KEY_WIDTH)) {
            runCatching { format.getInteger(MediaFormat.KEY_WIDTH) }.getOrDefault(0)
        } else {
            0
        }
        val h = if (format.containsKey(MediaFormat.KEY_HEIGHT)) {
            runCatching { format.getInteger(MediaFormat.KEY_HEIGHT) }.getOrDefault(0)
        } else {
            0
        }
        return w to h
    }

    suspend fun read(context: Context, uri: Uri): VideoInfo = withContext(Dispatchers.IO) {
        var displayName = "未命名视频.mp4"
        var fileSizeBytes = 0L

        context.contentResolver.query(
            uri,
            arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE),
            null,
            null,
            null
        )?.use { cursor ->
            if (cursor.moveToFirst()) {
                val nameIndex = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                val sizeIndex = cursor.getColumnIndex(OpenableColumns.SIZE)
                if (nameIndex >= 0) {
                    cursor.getString(nameIndex)?.takeIf { it.isNotBlank() }?.let { displayName = it }
                }
                if (sizeIndex >= 0 && !cursor.isNull(sizeIndex)) {
                    fileSizeBytes = cursor.getLong(sizeIndex)
                }
            }
        }

        if (fileSizeBytes <= 0L) {
            context.contentResolver.openFileDescriptor(uri, "r")?.use { pfd ->
                if (pfd.statSize > 0L) {
                    fileSizeBytes = pfd.statSize
                }
            }
        }

        var durationMs = 0L
        var retrieverWidth = 0
        var retrieverHeight = 0
        var rotation = 0
        var metaBitrate = 0L

        val retriever = MediaMetadataRetriever()
        try {
            retriever.setDataSource(context, uri)
            durationMs = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)
                ?.toLongOrNull() ?: 0L
            retrieverWidth = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH)
                ?.toIntOrNull() ?: 0
            retrieverHeight = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT)
                ?.toIntOrNull() ?: 0
            rotation = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_ROTATION)
                ?.toIntOrNull() ?: 0
            metaBitrate = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_BITRATE)
                ?.toLongOrNull() ?: 0L
        } finally {
            runCatching { retriever.release() }
        }

        var width = retrieverWidth
        var height = retrieverHeight
        var videoMime: String? = null
        var audioMime: String? = null
        var audioSampleRate = 0
        var audioChannelCount = 0

        val extractor = MediaExtractor()
        try {
            context.contentResolver.openFileDescriptor(uri, "r")?.use { pfd ->
                extractor.setDataSource(pfd.fileDescriptor)
                val primary = LosslessVideoTrimmer.selectPrimaryVideoTrack(extractor)
                if (primary != null) {
                    val vFormat = primary.second
                    videoMime = vFormat.getString(MediaFormat.KEY_MIME)
                    val (dispW, dispH) = extractDisplayResolution(vFormat)
                    // 若 MediaMetadataRetriever 给出了标准显示宽高（如 1920x1080），而 MediaFormat 是未写 crop 的 1088 宏块高度，优先采用实际显示宽高
                    if (dispW > 0 && dispH > 0) {
                        val isMacroblockPadded = retrieverWidth == dispW &&
                            retrieverHeight > 0 &&
                            dispH - retrieverHeight in 1..15 &&
                            dispH % 16 == 0
                        if (!isMacroblockPadded) {
                            width = dispW
                            height = dispH
                        }
                    }
                    if (durationMs <= 0L && vFormat.containsKey(MediaFormat.KEY_DURATION)) {
                        durationMs = vFormat.getLong(MediaFormat.KEY_DURATION) / 1000L
                    }
                    if (rotation == 0 && vFormat.containsKey(MediaFormat.KEY_ROTATION)) {
                        rotation = vFormat.getInteger(MediaFormat.KEY_ROTATION)
                    }
                }

                for (i in 0 until extractor.trackCount) {
                    val format = extractor.getTrackFormat(i)
                    val mime = format.getString(MediaFormat.KEY_MIME) ?: continue
                    if (mime.startsWith("audio/")) {
                        audioMime = mime
                        if (format.containsKey(MediaFormat.KEY_SAMPLE_RATE)) {
                            audioSampleRate = runCatching { format.getInteger(MediaFormat.KEY_SAMPLE_RATE) }.getOrDefault(0)
                        }
                        if (format.containsKey(MediaFormat.KEY_CHANNEL_COUNT)) {
                            audioChannelCount = runCatching { format.getInteger(MediaFormat.KEY_CHANNEL_COUNT) }.getOrDefault(0)
                        }
                        break
                    }
                }
            }
        } finally {
            runCatching { extractor.release() }
        }

        val averageBitrateBps = when {
            fileSizeBytes > 0L && durationMs > 0L -> (fileSizeBytes * 8L * 1000L) / durationMs
            metaBitrate > 0L -> metaBitrate
            else -> 0L
        }

        VideoInfo(
            uri = uri,
            displayName = displayName,
            durationMs = durationMs,
            width = width,
            height = height,
            rotationDegrees = rotation,
            fileSizeBytes = fileSizeBytes,
            averageBitrateBps = averageBitrateBps,
            videoMime = videoMime,
            audioMime = audioMime,
            audioSampleRate = audioSampleRate,
            audioChannelCount = audioChannelCount
        )
    }

    /**
     * 逐项比对「当前基准视频」与「新选视频」的 5 项核心流复制参数（移除过严的字节级 SPS/PPS 拦截，解决同规格 1080p/25fps 误拦）。
     */
    fun checkLosslessMergeCompatibility(base: VideoInfo, candidate: VideoInfo): CompatibilityCheckResult {
        val videoMimeMatch = base.videoMime == candidate.videoMime

        val resMatch = base.effectiveWidth == candidate.effectiveWidth &&
            base.effectiveHeight == candidate.effectiveHeight &&
            base.rotationDegrees == candidate.rotationDegrees

        val baseResText = if (base.rotationDegrees != 0) {
            "${base.effectiveWidth}×${base.effectiveHeight} (${base.rotationDegrees}°)"
        } else {
            "${base.effectiveWidth}×${base.effectiveHeight}"
        }
        val candResText = if (candidate.rotationDegrees != 0) {
            "${candidate.effectiveWidth}×${candidate.effectiveHeight} (${candidate.rotationDegrees}°)"
        } else {
            "${candidate.effectiveWidth}×${candidate.effectiveHeight}"
        }

        val baseHasAudio = !base.audioMime.isNullOrBlank()
        val candHasAudio = !candidate.audioMime.isNullOrBlank()
        val audioMimeMatch = base.audioMime.orEmpty() == candidate.audioMime.orEmpty()
        val sampleRateMatch = if (!baseHasAudio && !candHasAudio) {
            true
        } else {
            base.audioSampleRate == candidate.audioSampleRate
        }
        val channelMatch = if (!baseHasAudio && !candHasAudio) {
            true
        } else {
            base.audioChannelCount == candidate.audioChannelCount
        }

        val rows = listOf(
            CompatibilityItemRow(
                paramName = "视频编码",
                baseValue = base.videoMime ?: "无视频轨",
                candidateValue = candidate.videoMime ?: "无视频轨",
                isMatched = videoMimeMatch
            ),
            CompatibilityItemRow(
                paramName = "显示分辨率",
                baseValue = baseResText,
                candidateValue = candResText,
                isMatched = resMatch
            ),
            CompatibilityItemRow(
                paramName = "音频编码",
                baseValue = base.audioMime ?: "无音轨",
                candidateValue = candidate.audioMime ?: "无音轨",
                isMatched = audioMimeMatch
            ),
            CompatibilityItemRow(
                paramName = "音频采样率",
                baseValue = if (baseHasAudio) "${base.audioSampleRate} Hz" else "—",
                candidateValue = if (candHasAudio) "${candidate.audioSampleRate} Hz" else "—",
                isMatched = sampleRateMatch
            ),
            CompatibilityItemRow(
                paramName = "音频声道数",
                baseValue = if (baseHasAudio) "${base.audioChannelCount} 声道" else "—",
                candidateValue = if (candHasAudio) "${candidate.audioChannelCount} 声道" else "—",
                isMatched = channelMatch
            )
        )

        val allMatched = rows.all { it.isMatched }
        return CompatibilityCheckResult(
            compatible = allMatched,
            report = VideoIncompatibilityReport(
                baseVideoName = base.displayName,
                candidateVideoName = candidate.displayName,
                rows = rows
            )
        )
    }
}
