package com.lossless.videocutter.engine

import android.content.Context
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.provider.OpenableColumns
import com.lossless.videocutter.model.VideoInfo
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

data class CompatibilityCheckResult(
    val compatible: Boolean,
    val reasonDetail: String? = null
)

object VideoMetadataReader {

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
            context.contentResolver.openAssetFileDescriptor(uri, "r")?.use { afd ->
                if (afd.length > 0L) {
                    fileSizeBytes = afd.length
                }
            }
        }

        var durationMs = 0L
        var width = 0
        var height = 0
        var rotation = 0
        var metaBitrate = 0L

        val retriever = MediaMetadataRetriever()
        try {
            retriever.setDataSource(context, uri)
            durationMs = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)
                ?.toLongOrNull() ?: 0L
            width = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH)
                ?.toIntOrNull() ?: 0
            height = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT)
                ?.toIntOrNull() ?: 0
            rotation = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_ROTATION)
                ?.toIntOrNull() ?: 0
            metaBitrate = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_BITRATE)
                ?.toLongOrNull() ?: 0L
        } finally {
            runCatching { retriever.release() }
        }

        var videoMime: String? = null
        var audioMime: String? = null
        var audioSampleRate = 0
        var audioChannelCount = 0

        // 使用 MediaExtractor 读取精确的视频/音频轨道编解码格式参数（用于多视频无损合并兼容性校验）
        val extractor = MediaExtractor()
        try {
            context.contentResolver.openFileDescriptor(uri, "r")?.use { pfd ->
                extractor.setDataSource(pfd.fileDescriptor)
                val primary = LosslessVideoTrimmer.selectPrimaryVideoTrack(extractor)
                if (primary != null) {
                    val vFormat = primary.second
                    videoMime = vFormat.getString(MediaFormat.KEY_MIME)
                    if (vFormat.containsKey(MediaFormat.KEY_WIDTH)) {
                        width = vFormat.getInteger(MediaFormat.KEY_WIDTH)
                    }
                    if (vFormat.containsKey(MediaFormat.KEY_HEIGHT)) {
                        height = vFormat.getInteger(MediaFormat.KEY_HEIGHT)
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
     * 校验待追加的新视频与工程首个视频是否满足 MediaMuxer 物理无损流合并条件：
     * - 视频轨：MIME 类型一致、编码宽高（及有效显示方向宽高）一致
     * - 音频轨：若两者均含音轨，则音频 MIME 类型、采样率、声道数必须一致（若首视频无音轨而新视频有音轨，或反之不一致也提示）
     */
    fun checkLosslessMergeCompatibility(base: VideoInfo, candidate: VideoInfo): CompatibilityCheckResult {
        if (base.videoMime != candidate.videoMime) {
            return CompatibilityCheckResult(
                compatible = false,
                reasonDetail = "视频编码不同：当前为 ${base.videoMime ?: "无"}，待添加为 ${candidate.videoMime ?: "无"}"
            )
        }
        if (base.width != candidate.width || base.height != candidate.height ||
            base.effectiveWidth != candidate.effectiveWidth || base.effectiveHeight != candidate.effectiveHeight
        ) {
            return CompatibilityCheckResult(
                compatible = false,
                reasonDetail = "分辨率或方向不同：当前为 ${base.effectiveWidth}×${base.effectiveHeight}（原始 ${base.width}×${base.height}），" +
                    "待添加为 ${candidate.effectiveWidth}×${candidate.effectiveHeight}（原始 ${candidate.width}×${candidate.height}）"
            )
        }

        val baseHasAudio = !base.audioMime.isNullOrBlank()
        val candHasAudio = !candidate.audioMime.isNullOrBlank()
        if (baseHasAudio && candHasAudio) {
            if (base.audioMime != candidate.audioMime ||
                base.audioSampleRate != candidate.audioSampleRate ||
                base.audioChannelCount != candidate.audioChannelCount
            ) {
                return CompatibilityCheckResult(
                    compatible = false,
                    reasonDetail = "音频参数不同：当前为 ${base.audioMime} ${base.audioSampleRate}Hz ${base.audioChannelCount}声道，" +
                        "待添加为 ${candidate.audioMime} ${candidate.audioSampleRate}Hz ${candidate.audioChannelCount}声道"
                )
            }
        } else if (!baseHasAudio && candHasAudio) {
            return CompatibilityCheckResult(
                compatible = false,
                reasonDetail = "音轨不一致：首个视频无音轨，待添加视频包含音轨（${candidate.audioMime}）"
            )
        }

        return CompatibilityCheckResult(compatible = true)
    }
}
