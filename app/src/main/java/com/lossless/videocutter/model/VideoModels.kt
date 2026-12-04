package com.lossless.videocutter.model

import android.net.Uri

/**
 * 单个源视频的完整元数据与编解码参数（用于双引擎自动路由与规格分组分析）。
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
    val audioChannelCount: Int = 0,
    val videoCsdHash: String? = null,
    val audioCsdHash: String? = null
) {
    val effectiveWidth: Int
        get() = if (rotationDegrees == 90 || rotationDegrees == 270) height else width

    val effectiveHeight: Int
        get() = if (rotationDegrees == 90 || rotationDegrees == 270) width else height
}

/**
 * 导出引擎路由模式：
 * - [LOSSLESS_DIRECT]：所有片段视频编码、旋转后实际显示宽高及音频参数一致 → 100% 极速无损直拷；
 * - [LOSSLESS_VIDEO_AUDIO_UNIFIED]：视频编码与旋转后显示宽高一致，仅音频不同 → 视频无损，音频自动统一；
 * - [COMPATIBLE_TRANSCODE]：存在分辨率、横竖屏方向或视频编码不一致 → Media3 Transformer 后台硬件转码兼容合并。
 */
enum class ExportMode {
    LOSSLESS_DIRECT,
    LOSSLESS_VIDEO_AUDIO_UNIFIED,
    COMPATIBLE_TRANSCODE
}

/**
 * 导出任务目标类型：合并视频（MP4）或无损提取纯音频（M4A）。
 */
enum class ExportAction {
    VIDEO_MP4,
    AUDIO_ONLY_M4A
}

/**
 * 用于规格分组分析的归一化视频规格键（已对齐 1088 vs 1080 宏块高度与旋转角度）。
 */
data class VideoSpecKey(
    val videoMime: String,
    val displayWidth: Int,
    val displayHeight: Int,
    val rotationDegrees: Int
) {
    val codecShortName: String
        get() = when (videoMime.lowercase()) {
            "video/avc" -> "H264"
            "video/hevc" -> "H265"
            "video/av01" -> "AV1"
            "video/mp4v-es" -> "MPEG4"
            "video/dolby-vision" -> "DV"
            else -> videoMime.substringAfter('/').uppercase().ifBlank { "VIDEO" }
        }

    val resolutionTag: String
        get() {
            val shortSide = minOf(displayWidth, displayHeight)
            return when {
                shortSide >= 2100 -> "4K"
                shortSide in 1400..1500 -> "2K"
                shortSide in 1060..1100 -> "1080p"
                shortSide in 700..740 -> "720p"
                shortSide in 460..500 -> "480p"
                else -> "${displayWidth}x${displayHeight}"
            }
        }

    /** 用于拆分任务文件名的规格后缀，如 `_1080p_H264` */
    val fileNameSuffix: String
        get() = "_${resolutionTag}_${codecShortName}"

    /** 面向用户的清晰规格描述，如 `1920×1080 · H264` */
    val displayLabel: String
        get() = "${displayWidth}×${displayHeight} · $codecShortName"
}

/**
 * 同一视频规格下的片段分组（区分主力规格组与异类规格组）。
 */
data class SpecGroupItem(
    val specKey: VideoSpecKey,
    val segments: List<VideoSegment>,
    val sourceNames: List<String>,
    val totalDurationMs: Long,
    val isPrimary: Boolean
)

/**
 * 当前时间轴的实时规格分组分析结果。
 */
data class SpecAnalysisResult(
    val groups: List<SpecGroupItem> = emptyList()
) {
    val primaryGroup: SpecGroupItem?
        get() = groups.firstOrNull { it.isPrimary } ?: groups.firstOrNull()

    val outlierGroups: List<SpecGroupItem>
        get() = groups.filter { !it.isPrimary }

    val hasOutliers: Boolean
        get() = groups.size > 1

    val outlierSegmentCount: Int
        get() = outlierGroups.sumOf { it.segments.size }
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
 * 智能场景检测档位（移植 PySceneDetect AdaptiveDetector）：
 * - [BALANCED]：默认「智能场景」，自适应比值 >= 2.6 且综合分 >= 14.0；
 * - [COMPACT]：「仅大转场」，自适应比值 >= 3.8 且综合分 >= 22.0；
 * - [ALL]：「全部」，关闭过滤，使用全部原始无损关键帧。
 */
enum class SmartKeyframeLevel(val label: String) {
    BALANCED("场景"),
    COMPACT("大转场"),
    ALL("全部");

    fun next(): SmartKeyframeLevel = when (this) {
        BALANCED -> COMPACT
        COMPACT -> ALL
        ALL -> BALANCED
    }
}

/**
 * 支持多视频来源的剪辑片段模型（时间单位统一使用微秒 Us，并提供可选精确微秒切点与毫秒便捷属性）。
 */
data class VideoSegment(
    val id: Long,
    val sourceUri: Uri,
    val sourceName: String,
    val startUs: Long,
    val endUs: Long,
    val sourceDurationUs: Long,
    val sourceSizeBytes: Long,
    val exactStartUs: Long? = null,
    val exactEndUs: Long? = null
) {
    val resolvedStartUs: Long get() = exactStartUs ?: startUs
    val resolvedEndUs: Long get() = exactEndUs ?: endUs

    val startMs: Long get() = resolvedStartUs / 1000L
    val endMs: Long get() = resolvedEndUs / 1000L

    val durationUs: Long
        get() = (resolvedEndUs - resolvedStartUs).coerceAtLeast(0L)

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
    val sourceVideoCount: Int = 1,
    val exportMode: ExportMode = ExportMode.LOSSLESS_DIRECT,
    val exportAction: ExportAction = ExportAction.VIDEO_MP4,
    val fallbackNotice: String? = null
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
    val sourceUris: List<Uri> = emptyList(),
    val sourceCleaned: Boolean = false,
    val customFileSuffix: String? = null,
    val coverSourceUri: Uri?,
    val coverKeyframeUs: Long?,
    val muteAudio: Boolean = false,
    val extraRotationDegrees: Int = 0,
    val cropRect: NormalizedCropRect? = null,
    val exportAction: ExportAction = ExportAction.VIDEO_MP4,
    val estimatedDurationMs: Long,
    val estimatedSizeBytes: Long,
    val exportMode: ExportMode = ExportMode.LOSSLESS_DIRECT,
    val status: ExportTaskStatus = ExportTaskStatus.QUEUED,
    val progress: Float = 0f,
    val currentSegment: Int = 1,
    val totalSegments: Int = 1,
    val result: ExportResult? = null,
    val errorMessage: String? = null,
    val createdAtMs: Long = System.currentTimeMillis()
)

/**
 * 队列温控状态（保护后台硬件转码队列不因高温过热降频卡死）。
 */
sealed interface QueueThermalState {
    data object Normal : QueueThermalState
    data class CoolingDown(
        val remainingSeconds: Int,
        val temperatureCelsius: Float?
    ) : QueueThermalState

    data class OverheatPaused(
        val temperatureCelsius: Float?
    ) : QueueThermalState
}

/**
 * 入队前存储空间双份预检结果。
 */
data class StoragePrecheckResult(
    val passed: Boolean,
    val requiredBytes: Long,
    val availableBytes: Long,
    val estimatedOutputBytes: Long
)

/**
 * 快捷画面裁剪比例预设。
 */
enum class CropAspectPreset(val label: String, val ratio: Float?) {
    PORTRAIT_9_16("9:16", 9f / 16f),
    PORTRAIT_3_4("3:4", 3f / 4f),
    SQUARE_1_1("1:1", 1f),
    FREE("自由", null)
}

/**
 * 归一化画面空间裁剪坐标（范围 0f..1f，左上角为 (0,0)，右下角为 (1,1)）。
 */
data class NormalizedCropRect(
    val left: Float = 0f,
    val top: Float = 0f,
    val right: Float = 1f,
    val bottom: Float = 1f
) {
    val widthFraction: Float get() = (right - left).coerceIn(0f, 1f)
    val heightFraction: Float get() = (bottom - top).coerceIn(0f, 1f)

    val isFullFrame: Boolean
        get() = left <= 0.004f && top <= 0.004f && right >= 0.996f && bottom >= 0.996f

    fun sanitized(minFraction: Float = 0.08f): NormalizedCropRect {
        val l = left.coerceIn(0f, 1f - minFraction)
        val t = top.coerceIn(0f, 1f - minFraction)
        val r = right.coerceIn(l + minFraction, 1f)
        val b = bottom.coerceIn(t + minFraction, 1f)
        return NormalizedCropRect(left = l, top = t, right = r, bottom = b)
    }

    /**
     * 计算裁剪后的目标输出分辨率（强制向下偶数对齐且最小不低于 64px，防止 Android 硬件编码器崩溃）。
     */
    fun computeEvenOutputSize(sourceWidth: Int, sourceHeight: Int): Pair<Int, Int> {
        val safeW = sourceWidth.coerceAtLeast(64)
        val safeH = sourceHeight.coerceAtLeast(64)
        val rawW = kotlin.math.round(safeW * widthFraction).toInt()
        val rawH = kotlin.math.round(safeH * heightFraction).toInt()
        val evenW = (rawW and 1.inv()).coerceIn(64, (safeW and 1.inv()).coerceAtLeast(64))
        val evenH = (rawH and 1.inv()).coerceIn(64, (safeH and 1.inv()).coerceAtLeast(64))
        return evenW to evenH
    }

    companion object {
        val FULL = NormalizedCropRect(0f, 0f, 1f, 1f)

        /**
         * 按目标宽高比在给定源画面尺寸内居中生成最大裁剪框（如横屏 16:9 内居中锁定 9:16 竖屏区）。
         */
        fun centeredForAspect(
            sourceWidth: Int,
            sourceHeight: Int,
            targetAspect: Float
        ): NormalizedCropRect {
            val safeW = sourceWidth.coerceAtLeast(1).toFloat()
            val safeH = sourceHeight.coerceAtLeast(1).toFloat()
            val srcAspect = safeW / safeH
            val safeTarget = targetAspect.coerceIn(0.1f, 10f)
            return if (srcAspect > safeTarget) {
                // 源画面更宽：左右裁边，高度占满 100%
                val fracW = (safeTarget / srcAspect).coerceIn(0.08f, 1f)
                val padX = (1f - fracW) * 0.5f
                NormalizedCropRect(left = padX, top = 0f, right = 1f - padX, bottom = 1f)
            } else {
                // 源画面更高：上下裁边，宽度占满 100%
                val fracH = (srcAspect / safeTarget).coerceIn(0.08f, 1f)
                val padY = (1f - fracH) * 0.5f
                NormalizedCropRect(left = 0f, top = padY, right = 1f, bottom = 1f - padY)
            }.sanitized()
        }
    }
}
