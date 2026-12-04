package com.lossless.videocutter.engine

import android.content.Context
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.provider.OpenableColumns
import com.lossless.videocutter.model.CompatibilityItemRow
import com.lossless.videocutter.model.ExportMode
import com.lossless.videocutter.model.SpecAnalysisResult
import com.lossless.videocutter.model.SpecGroupItem
import com.lossless.videocutter.model.VideoIncompatibilityReport
import com.lossless.videocutter.model.VideoInfo
import com.lossless.videocutter.model.VideoSegment
import com.lossless.videocutter.model.VideoSpecKey
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlin.math.abs
import kotlin.math.max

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
        var videoCsdHash: String? = null
        var audioCsdHash: String? = null

        val extractor = MediaExtractor()
        try {
            context.contentResolver.openFileDescriptor(uri, "r")?.use { pfd ->
                extractor.setDataSource(pfd.fileDescriptor)
                val primary = LosslessVideoTrimmer.selectPrimaryVideoTrack(extractor)
                if (primary != null) {
                    val vFormat = primary.second
                    videoMime = vFormat.getString(MediaFormat.KEY_MIME)
                    videoCsdHash = computeCsdHash(vFormat)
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
                        audioCsdHash = computeCsdHash(format)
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
            audioChannelCount = audioChannelCount,
            videoCsdHash = videoCsdHash,
            audioCsdHash = audioCsdHash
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

    /**
     * 评估当前片段集合适用的导出引擎模式（绝不阻断导入）：
     * - 仅单源视频或所有源视频的视频编码、旋转后实际显示宽高（兼容 1088 vs 1080 宏块对齐）及旋转角度一致：
     *   - 若音频参数也一致 → [ExportMode.LOSSLESS_DIRECT]
     *   - 若仅音频参数不同或部分无音轨 → [ExportMode.LOSSLESS_VIDEO_AUDIO_UNIFIED]
     * - 若任意片段视频编码、显示宽高或横竖屏/旋转方向不一致 → [ExportMode.COMPATIBLE_TRANSCODE]
     */
    fun evaluateExportMode(
        sources: List<VideoInfo>,
        segments: List<VideoSegment>
    ): ExportMode {
        if (segments.isEmpty()) return ExportMode.LOSSLESS_DIRECT
        val activeUris = segments.map { it.sourceUri }.distinct()
        if (activeUris.size <= 1) return ExportMode.LOSSLESS_DIRECT

        val sourceByUri = sources.associateBy { it.uri }
        val activeInfos = activeUris.mapNotNull { sourceByUri[it] }
        if (activeInfos.size <= 1) return ExportMode.LOSSLESS_DIRECT

        return evaluateExportModeForInfos(activeInfos)
    }

    fun evaluateExportModeForInfos(activeInfos: List<VideoInfo>): ExportMode {
        if (activeInfos.size <= 1) return ExportMode.LOSSLESS_DIRECT
        val base = activeInfos.first()

        for (i in 1 until activeInfos.size) {
            val cand = activeInfos[i]
            val videoMimeMatch = !base.videoMime.isNullOrBlank() && base.videoMime == cand.videoMime
            val rotationMatch = normalizeRotation(base.rotationDegrees) == normalizeRotation(cand.rotationDegrees)
            val widthMatch = isDimensionMatch(base.effectiveWidth, cand.effectiveWidth)
            val heightMatch = isDimensionMatch(base.effectiveHeight, cand.effectiveHeight)
            // 多源 MP4 单轨无损合并要求 SPS/PPS/VPS (csd-0/1/2) 完全一致，否则切到第二段必然解码失败黑屏卡死
            val videoCsdMatch = base.videoCsdHash != null && base.videoCsdHash == cand.videoCsdHash

            if (!videoMimeMatch || !rotationMatch || !widthMatch || !heightMatch || !videoCsdMatch) {
                return ExportMode.COMPATIBLE_TRANSCODE
            }

            val baseHasAudio = !base.audioMime.isNullOrBlank()
            val candHasAudio = !cand.audioMime.isNullOrBlank()
            val audioSame = baseHasAudio == candHasAudio &&
                base.audioMime.orEmpty() == cand.audioMime.orEmpty() &&
                (!baseHasAudio || (
                    base.audioSampleRate == cand.audioSampleRate &&
                        base.audioChannelCount == cand.audioChannelCount &&
                        (base.audioCsdHash == null || cand.audioCsdHash == null || base.audioCsdHash == cand.audioCsdHash)
                    ))
            // 音频参数或 AAC AudioSpecificConfig 不一致时同样走硬件兼容转码统一音频，防止播完首段后音轨卡死
            if (!audioSame) {
                return ExportMode.COMPATIBLE_TRANSCODE
            }
        }

        return ExportMode.LOSSLESS_DIRECT
    }

    private fun computeCsdHash(format: MediaFormat): String? {
        return runCatching {
            val md = java.security.MessageDigest.getInstance("SHA-256")
            var hasAny = false
            for (key in arrayOf("csd-0", "csd-1", "csd-2")) {
                if (!format.containsKey(key)) continue
                val buf = format.getByteBuffer(key) ?: continue
                val dup = buf.duplicate()
                val remaining = dup.remaining()
                if (remaining <= 0) continue
                val bytes = ByteArray(remaining)
                dup.get(bytes)
                md.update(key.toByteArray(Charsets.US_ASCII))
                md.update(bytes)
                hasAny = true
            }
            if (!hasAny) return@runCatching null
            val digest = md.digest()
            val sb = StringBuilder(16)
            for (i in 0 until 8) {
                val v = digest[i].toInt() and 0xFF
                if (v < 16) sb.append('0')
                sb.append(v.toString(16))
            }
            sb.toString()
        }.getOrNull()
    }

    /**
     * 导出队列执行前轻量扫描任务快照中所有源视频，返回各源元数据与精确双引擎路由模式。
     */
    suspend fun scanSourcesForExport(
        context: Context,
        segments: List<VideoSegment>
    ): Pair<ExportMode, Map<Uri, VideoInfo>> = withContext(Dispatchers.IO) {
        val uniqueUris = segments.map { it.sourceUri }.distinct()
        val infoMap = LinkedHashMap<Uri, VideoInfo>(uniqueUris.size)
        for (uri in uniqueUris) {
            val info = read(context, uri)
            infoMap[uri] = info
        }
        val mode = evaluateExportModeForInfos(infoMap.values.toList())
        mode to infoMap
    }

    private fun normalizeRotation(deg: Int): Int {
        val mod = deg % 360
        return if (mod < 0) mod + 360 else mod
    }

    private fun isDimensionMatch(a: Int, b: Int): Boolean {
        if (a == b) return true
        if (a <= 0 || b <= 0) return false
        return abs(a - b) <= 8 && max(a, b) % 16 == 0
    }

    /**
     * 实时按 (videoMime, rotatedDisplayWidth, rotatedDisplayHeight, rotationDegrees) 对当前时间轴所有片段分组：
     * - 沿用裁切区域与 1088 vs 1080 宏块对齐归一化，避免同规格 1080p 被拆成两组；
     * - 主力规格组按总时长降序（时长相同按片段数降序）自动选出，其余为异类规格组。
     */
    fun analyzeSpecGroups(
        sources: List<VideoInfo>,
        segments: List<VideoSegment>
    ): SpecAnalysisResult {
        if (segments.isEmpty()) return SpecAnalysisResult(emptyList())
        val sourceMap = sources.associateBy { it.uri }

        // 使用有序分组列表并按宏块兼容规则合并近似宽高（如 1088 -> 1080）
        val bucketKeys = mutableListOf<VideoSpecKey>()
        val bucketSegments = mutableListOf<MutableList<VideoSegment>>()

        for (seg in segments) {
            val info = sourceMap[seg.sourceUri]
            val mime = info?.videoMime?.ifBlank { "video/unknown" } ?: "video/unknown"
            val w = info?.effectiveWidth?.coerceAtLeast(0) ?: 0
            val h = info?.effectiveHeight?.coerceAtLeast(0) ?: 0
            val rot = normalizeRotation(info?.rotationDegrees ?: 0)

            val matchIdx = bucketKeys.indexOfFirst { key ->
                key.videoMime == mime &&
                    key.rotationDegrees == rot &&
                    isDimensionMatch(key.displayWidth, w) &&
                    isDimensionMatch(key.displayHeight, h)
            }

            if (matchIdx >= 0) {
                bucketSegments[matchIdx].add(seg)
                // 若当前片段为标准非宏块填充高度（如 1080 而非 1088），用更标准的宽高更新组代表
                val existing = bucketKeys[matchIdx]
                if (h > 0 && existing.displayHeight > h && existing.displayHeight % 16 == 0) {
                    bucketKeys[matchIdx] = existing.copy(displayHeight = h)
                }
                if (w > 0 && existing.displayWidth > w && existing.displayWidth % 16 == 0) {
                    bucketKeys[matchIdx] = existing.copy(displayWidth = w)
                }
            } else {
                bucketKeys.add(VideoSpecKey(mime, w, h, rot))
                bucketSegments.add(mutableListOf(seg))
            }
        }

        if (bucketKeys.isEmpty()) return SpecAnalysisResult(emptyList())

        val rawGroups = bucketKeys.indices.map { idx ->
            val segs = bucketSegments[idx].toList()
            val totalDur = segs.sumOf { it.durationMs }
            val names = segs.map { it.sourceName }.distinct()
            Triple(bucketKeys[idx], segs, Pair(names, totalDur))
        }

        // 选出主力规格组：总时长最多优先，其次片段数最多
        val primaryIdx = rawGroups.indices.maxWithOrNull(
            compareBy<Int> { rawGroups[it].third.second }
                .thenBy { rawGroups[it].second.size }
        ) ?: 0

        val sortedGroups = rawGroups.mapIndexed { idx, (key, segs, meta) ->
            SpecGroupItem(
                specKey = key,
                segments = segs,
                sourceNames = meta.first,
                totalDurationMs = meta.second,
                isPrimary = idx == primaryIdx
            )
        }.sortedWith(
            compareByDescending<SpecGroupItem> { it.isPrimary }
                .thenByDescending { it.totalDurationMs }
                .thenByDescending { it.segments.size }
        )

        return SpecAnalysisResult(groups = sortedGroups)
    }
}
