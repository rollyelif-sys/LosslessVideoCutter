package com.lossless.videocutter.ui

import android.app.Application
import android.net.Uri
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.lossless.videocutter.engine.LosslessVideoTrimmer
import com.lossless.videocutter.engine.MediaStoreExporter
import com.lossless.videocutter.engine.VideoMetadataReader
import com.lossless.videocutter.engine.VideoThumbnailExtractor
import com.lossless.videocutter.model.ExportState
import com.lossless.videocutter.model.VideoIncompatibilityReport
import com.lossless.videocutter.model.VideoInfo
import com.lossless.videocutter.model.VideoSegment
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong

data class SegmentMapping(
    val segment: VideoSegment,
    val segmentIndex: Int,
    val editedStartMs: Long,
    val editedEndMs: Long,
    val offsetInSegmentMs: Long,
    val sourcePosMs: Long
)

data class MainUiState(
    val videoSources: List<VideoInfo> = emptyList(),
    val isLoadingVideo: Boolean = false,
    val segments: List<VideoSegment> = emptyList(),
    val selectedSegmentId: Long? = null,
    val editedPositionMs: Long = 0L,
    val isPlaying: Boolean = false,
    val isMuted: Boolean = false,
    val dpPerSecond: Float = 24f,
    val thumbnailsByUri: Map<Uri, List<Pair<Long, ImageBitmap>>> = emptyMap(),
    val coverSourceUri: Uri? = null,
    val coverKeyframeUs: Long? = null,
    val coverPreviewBitmap: ImageBitmap? = null,
    val isCapturingCover: Boolean = false,
    val undoStack: List<List<VideoSegment>> = emptyList(),
    val redoStack: List<List<VideoSegment>> = emptyList(),
    val exportState: ExportState = ExportState.Idle,
    val incompatibilityReports: List<VideoIncompatibilityReport> = emptyList(),
    val incompatibilityExtraNotes: List<String> = emptyList(),
    val toastMessage: String? = null
) {
    val primaryVideoInfo: VideoInfo?
        get() = videoSources.firstOrNull()

    val totalOriginalSizeBytes: Long
        get() {
            val activeUris = segments.map { it.sourceUri }.toSet()
            return videoSources.filter { it.uri in activeUris }.sumOf { it.fileSizeBytes }
        }

    val totalOriginalDurationMs: Long
        get() {
            val activeUris = segments.map { it.sourceUri }.toSet()
            return videoSources.filter { it.uri in activeUris }.sumOf { it.durationMs }
        }

    val editedDurationMs: Long
        get() = segments.sumOf { it.durationMs }

    val estimatedOutputBytes: Long
        get() = segments.sumOf { it.estimatedBytes }

    val deletedDurationMs: Long
        get() = (totalOriginalDurationMs - editedDurationMs).coerceAtLeast(0L)

    val selectedSegmentIndex: Int
        get() = segments.indexOfFirst { it.id == selectedSegmentId }

    val canUndo: Boolean get() = undoStack.isNotEmpty()
    val canRedo: Boolean get() = redoStack.isNotEmpty()
    val canDelete: Boolean get() = segments.size > 1 && selectedSegmentId != null
    val canMoveLeft: Boolean get() = selectedSegmentIndex > 0
    val canMoveRight: Boolean get() = selectedSegmentIndex >= 0 && selectedSegmentIndex < segments.lastIndex
    val canReverseOrder: Boolean get() = segments.size > 1

    val canSplit: Boolean
        get() {
            val mapping = mapEditedToSource(editedPositionMs) ?: return false
            val seg = mapping.segment
            return (mapping.offsetInSegmentMs >= 200L) && (seg.durationMs - mapping.offsetInSegmentMs >= 200L)
        }

    /**
     * 将剪辑后连续时间轴上的位置（editedMs）映射到对应片段及片内偏移量（左闭右开，末段闭合）。
     */
    fun mapEditedToSource(editedMs: Long): SegmentMapping? {
        if (segments.isEmpty()) return null
        val clamped = editedMs.coerceIn(0L, editedDurationMs)
        var acc = 0L
        segments.forEachIndexed { idx, seg ->
            val segDur = seg.durationMs
            val end = acc + segDur
            if (clamped < end || idx == segments.lastIndex) {
                val offsetInSeg = (clamped - acc).coerceIn(0L, segDur)
                return SegmentMapping(
                    segment = seg,
                    segmentIndex = idx,
                    editedStartMs = acc,
                    editedEndMs = end,
                    offsetInSegmentMs = offsetInSeg,
                    sourcePosMs = seg.startMs + offsetInSeg
                )
            }
            acc = end
        }
        return null
    }
}

class MainViewModel(application: Application) : AndroidViewModel(application) {

    private val _uiState = MutableStateFlow(MainUiState())
    val uiState: StateFlow<MainUiState> = _uiState.asStateFlow()

    private val _isScrubbing = MutableStateFlow(false)
    val isScrubbing: StateFlow<Boolean> = _isScrubbing.asStateFlow()

    private val segmentIdGenerator = AtomicLong(1L)
    private val projectSessionGenerator = AtomicLong(1L)
    private var currentProjectSessionId = 0L
    private var loadVideoJob: Job? = null
    private val thumbnailJobs = ConcurrentHashMap<Uri, Job>()
    private var exportJob: Job? = null

    private val zoomLevels = listOf(4f, 8f, 14f, 24f, 40f, 68f, 110f)

    fun setScrubbing(scrubbing: Boolean) {
        _isScrubbing.value = scrubbing
    }

    /**
     * 新建工程导入 1 个或多个视频（首个作为基准格式，后续视频自动校验无损合并兼容性）。
     */
    fun loadNewProjectVideos(uris: List<Uri>) {
        if (uris.isEmpty()) return
        loadVideoJob?.cancel()
        thumbnailJobs.values.forEach { it.cancel() }
        thumbnailJobs.clear()

        val sessionId = projectSessionGenerator.getAndIncrement()
        currentProjectSessionId = sessionId

        loadVideoJob = viewModelScope.launch {
            _uiState.update {
                it.copy(
                    isLoadingVideo = true,
                    toastMessage = null,
                    incompatibilityReports = emptyList(),
                    incompatibilityExtraNotes = emptyList()
                )
            }
            try {
                val app = getApplication<Application>()
                val baseInfo = VideoMetadataReader.read(app, uris.first())
                if (baseInfo.durationMs <= 0L) {
                    _uiState.update {
                        it.copy(
                            isLoadingVideo = false,
                            toastMessage = "无法解析该视频时长，请选择标准 MP4 视频文件"
                        )
                    }
                    return@launch
                }

                val acceptedSources = mutableListOf(baseInfo)
                val newSegments = mutableListOf(createFullSegment(baseInfo))
                val rejectedReports = mutableListOf<VideoIncompatibilityReport>()
                val extraNotes = mutableListOf<String>()

                for (i in 1 until uris.size) {
                    val uri = uris[i]
                    val candInfo = runCatching { VideoMetadataReader.read(app, uri) }.getOrNull()
                    if (candInfo == null || candInfo.durationMs <= 0L) {
                        extraNotes.add("• 无法读取视频元数据：$uri")
                        continue
                    }
                    val check = VideoMetadataReader.checkLosslessMergeCompatibility(baseInfo, candInfo)
                    if (!check.compatible) {
                        rejectedReports.add(check.report)
                    } else {
                        if (acceptedSources.none { it.uri == candInfo.uri }) {
                            acceptedSources.add(candInfo)
                        }
                        newSegments.add(createFullSegment(candInfo))
                    }
                }

                val totalDurMs = newSegments.sumOf { it.durationMs }
                val initialZoom = when {
                    totalDurMs >= 15 * 60_000L -> 8f
                    totalDurMs >= 5 * 60_000L -> 14f
                    else -> 24f
                }

                _uiState.update {
                    it.copy(
                        videoSources = acceptedSources,
                        isLoadingVideo = false,
                        segments = newSegments,
                        selectedSegmentId = newSegments.first().id,
                        editedPositionMs = 0L,
                        isPlaying = false,
                        dpPerSecond = initialZoom,
                        thumbnailsByUri = emptyMap(),
                        coverSourceUri = null,
                        coverKeyframeUs = null,
                        coverPreviewBitmap = null,
                        isCapturingCover = false,
                        undoStack = emptyList(),
                        redoStack = emptyList(),
                        exportState = ExportState.Idle,
                        incompatibilityReports = rejectedReports,
                        incompatibilityExtraNotes = extraNotes,
                        toastMessage = if (newSegments.size > 1) "已导入 ${newSegments.size} 段视频" else null
                    )
                }

                acceptedSources.forEach { src -> startThumbnailExtraction(src) }
            } catch (_: CancellationException) {
                // ignore
            } catch (e: Exception) {
                _uiState.update {
                    it.copy(
                        isLoadingVideo = false,
                        toastMessage = "读取视频失败：${e.localizedMessage ?: "未知错误"}"
                    )
                }
            }
        }
    }

    /**
     * 在现有工程末尾「+ 添加视频」无损合并：先用 MediaExtractor 严格校验编解码与分辨率兼容性。
     */
    fun appendVideosToTimeline(uris: List<Uri>) {
        if (uris.isEmpty()) return
        val currentState = _uiState.value
        val baseInfo = currentState.primaryVideoInfo
        if (baseInfo == null || currentState.segments.isEmpty()) {
            loadNewProjectVideos(uris)
            return
        }

        loadVideoJob?.cancel()
        loadVideoJob = viewModelScope.launch {
            _uiState.update {
                it.copy(
                    isLoadingVideo = true,
                    incompatibilityReports = emptyList(),
                    incompatibilityExtraNotes = emptyList()
                )
            }
            try {
                val app = getApplication<Application>()
                val newlyAcceptedSources = mutableListOf<VideoInfo>()
                val appendedSegments = mutableListOf<VideoSegment>()
                val rejectedReports = mutableListOf<VideoIncompatibilityReport>()
                val extraNotes = mutableListOf<String>()

                for (uri in uris) {
                    val candInfo = runCatching { VideoMetadataReader.read(app, uri) }.getOrNull()
                    if (candInfo == null || candInfo.durationMs <= 0L) {
                        extraNotes.add("• 无法解析视频文件：$uri")
                        continue
                    }
                    val check = VideoMetadataReader.checkLosslessMergeCompatibility(baseInfo, candInfo)
                    if (!check.compatible) {
                        rejectedReports.add(check.report)
                    } else {
                        newlyAcceptedSources.add(candInfo)
                        appendedSegments.add(createFullSegment(candInfo))
                    }
                }

                if (appendedSegments.isEmpty()) {
                    _uiState.update {
                        it.copy(
                            isLoadingVideo = false,
                            incompatibilityReports = rejectedReports,
                            incompatibilityExtraNotes = extraNotes
                        )
                    }
                    return@launch
                }

                _uiState.update { state ->
                    val mergedSources = state.videoSources.toMutableList()
                    for (src in newlyAcceptedSources) {
                        if (mergedSources.none { it.uri == src.uri }) {
                            mergedSources.add(src)
                        }
                    }
                    val prevDuration = state.editedDurationMs
                    val updatedSegments = state.segments + appendedSegments
                    state.copy(
                        videoSources = mergedSources,
                        isLoadingVideo = false,
                        segments = updatedSegments,
                        selectedSegmentId = appendedSegments.first().id,
                        editedPositionMs = prevDuration,
                        undoStack = (state.undoStack + listOf(state.segments)).takeLast(30),
                        redoStack = emptyList(),
                        incompatibilityReports = rejectedReports,
                        incompatibilityExtraNotes = extraNotes,
                        toastMessage = "已追加 ${appendedSegments.size} 个视频片段到末尾"
                    )
                }

                newlyAcceptedSources.forEach { src -> startThumbnailExtraction(src) }
            } catch (_: CancellationException) {
                // ignore
            } catch (e: Exception) {
                _uiState.update {
                    it.copy(
                        isLoadingVideo = false,
                        toastMessage = "添加视频失败：${e.localizedMessage ?: "未知错误"}"
                    )
                }
            }
        }
    }

    private fun createFullSegment(info: VideoInfo): VideoSegment {
        val durUs = info.durationMs * 1000L
        return VideoSegment(
            id = segmentIdGenerator.getAndIncrement(),
            sourceUri = info.uri,
            sourceName = info.displayName,
            startUs = 0L,
            endUs = durUs,
            sourceDurationUs = durUs,
            sourceSizeBytes = info.fileSizeBytes
        )
    }

    private fun startThumbnailExtraction(info: VideoInfo) {
        val uri = info.uri
        if (_uiState.value.thumbnailsByUri.containsKey(uri) || thumbnailJobs.containsKey(uri)) return

        val sessionSnapshot = currentProjectSessionId
        val thumbCount = (info.durationMs / 15_000L).toInt().coerceIn(20, 48)
        val job = viewModelScope.launch {
            try {
                VideoThumbnailExtractor.extractThumbnails(
                    context = getApplication(),
                    uri = uri,
                    durationMs = info.durationMs,
                    count = thumbCount,
                    isScrubbingFlow = _isScrubbing
                ) { batch ->
                    if (currentProjectSessionId != sessionSnapshot) return@extractThumbnails
                    val imageBatch = batch.map { (ts, bmp) -> ts to bmp.asImageBitmap() }
                    _uiState.update { state ->
                        if (state.videoSources.any { it.uri == uri }) {
                            state.copy(thumbnailsByUri = state.thumbnailsByUri + (uri to imageBatch))
                        } else {
                            state
                        }
                    }
                }
            } finally {
                thumbnailJobs.remove(uri)
            }
        }
        thumbnailJobs[uri] = job
    }

    fun updateEditedPosition(editedMs: Long, syncSelectedToPlayhead: Boolean = false) {
        _uiState.update { state ->
            val clamped = editedMs.coerceIn(0L, state.editedDurationMs)
            val newSelected = if (syncSelectedToPlayhead) {
                state.mapEditedToSource(clamped)?.segment?.id ?: state.selectedSegmentId
            } else {
                state.selectedSegmentId
            }
            state.copy(
                editedPositionMs = clamped,
                selectedSegmentId = newSelected
            )
        }
    }

    fun updateIsPlaying(playing: Boolean) {
        _uiState.update { it.copy(isPlaying = playing) }
    }

    fun toggleMute() {
        _uiState.update { it.copy(isMuted = !it.isMuted) }
    }

    /**
     * 点击轨道上某一段：选中该段；若当前指针不在该段内，返回 (segmentIndex, 0L) 供 ExoPlayer 联动跳转。
     */
    fun selectSegment(segmentId: Long): Pair<Int, Long>? {
        val state = _uiState.value
        val idx = state.segments.indexOfFirst { it.id == segmentId }
        if (idx < 0) return null

        var segEditedStart = 0L
        for (i in 0 until idx) {
            segEditedStart += state.segments[i].durationMs
        }
        val seg = state.segments[idx]
        val segEditedEnd = segEditedStart + seg.durationMs
        val isPlayheadInside = state.editedPositionMs >= segEditedStart &&
            (state.editedPositionMs < segEditedEnd || (idx == state.segments.lastIndex && state.editedPositionMs <= segEditedEnd))

        return if (isPlayheadInside) {
            _uiState.update { it.copy(selectedSegmentId = segmentId) }
            null
        } else {
            _uiState.update {
                it.copy(
                    selectedSegmentId = segmentId,
                    editedPositionMs = segEditedStart
                )
            }
            idx to 0L
        }
    }

    /**
     * 调整片段顺序：将当前选中片段向左前移一位。
     */
    fun moveSelectedSegmentLeft(): Pair<Int, Long>? {
        val state = _uiState.value
        val idx = state.selectedSegmentIndex
        if (idx <= 0) return null

        val reordered = state.segments.toMutableList().apply {
            val tmp = this[idx - 1]
            this[idx - 1] = this[idx]
            this[idx] = tmp
        }
        var newEditedStart = 0L
        for (i in 0 until (idx - 1)) newEditedStart += reordered[i].durationMs

        _uiState.update {
            it.copy(
                segments = reordered,
                editedPositionMs = newEditedStart,
                undoStack = (it.undoStack + listOf(state.segments)).takeLast(30),
                redoStack = emptyList(),
                toastMessage = "已前移至第 $idx 段"
            )
        }
        return (idx - 1) to 0L
    }

    /**
     * 调整片段顺序：将当前选中片段向右后移一位。
     */
    fun moveSelectedSegmentRight(): Pair<Int, Long>? {
        val state = _uiState.value
        val idx = state.selectedSegmentIndex
        if (idx < 0 || idx >= state.segments.lastIndex) return null

        val reordered = state.segments.toMutableList().apply {
            val tmp = this[idx + 1]
            this[idx + 1] = this[idx]
            this[idx] = tmp
        }
        var newEditedStart = 0L
        for (i in 0 until (idx + 1)) newEditedStart += reordered[i].durationMs

        _uiState.update {
            it.copy(
                segments = reordered,
                editedPositionMs = newEditedStart,
                undoStack = (it.undoStack + listOf(state.segments)).takeLast(30),
                redoStack = emptyList(),
                toastMessage = "已后移至第 ${idx + 2} 段"
            )
        }
        return (idx + 1) to 0L
    }

    /**
     * 一键翻转全部已添加片段的拼接排列顺序（仅翻转片段先后顺序，不倒放视频帧，保持 100% 原生无损流复制）。
     */
    fun reverseSegmentsOrder() {
        val state = _uiState.value
        if (state.segments.size <= 1) return

        val reversed = state.segments.asReversed()
        _uiState.update {
            it.copy(
                segments = reversed,
                selectedSegmentId = reversed.first().id,
                editedPositionMs = 0L,
                undoStack = (it.undoStack + listOf(state.segments)).takeLast(30),
                redoStack = emptyList(),
                toastMessage = "已翻转全部 ${reversed.size} 段的拼接顺序"
            )
        }
    }

    fun zoomIn() {
        _uiState.update { state ->
            val next = zoomLevels.firstOrNull { it > state.dpPerSecond } ?: zoomLevels.last()
            state.copy(dpPerSecond = next)
        }
    }

    fun zoomOut() {
        _uiState.update { state ->
            val prev = zoomLevels.lastOrNull { it < state.dpPerSecond } ?: zoomLevels.first()
            state.copy(dpPerSecond = prev)
        }
    }

    fun splitAtPlayhead() {
        val state = _uiState.value
        val mapping = state.mapEditedToSource(state.editedPositionMs) ?: return
        val target = mapping.segment
        val splitUs = target.startUs + mapping.offsetInSegmentMs * 1000L

        if (splitUs - target.startUs < 200_000L || target.endUs - splitUs < 200_000L) {
            _uiState.update { it.copy(toastMessage = "指针太靠近片段边缘，请移动后再分割") }
            return
        }

        val leftSeg = target.copy(
            id = segmentIdGenerator.getAndIncrement(),
            endUs = splitUs
        )
        val rightSeg = target.copy(
            id = segmentIdGenerator.getAndIncrement(),
            startUs = splitUs
        )

        val newSegments = state.segments.toMutableList().apply {
            removeAt(mapping.segmentIndex)
            add(mapping.segmentIndex, rightSeg)
            add(mapping.segmentIndex, leftSeg)
        }

        _uiState.update {
            it.copy(
                segments = newSegments,
                selectedSegmentId = rightSeg.id,
                undoStack = (it.undoStack + listOf(state.segments)).takeLast(30),
                redoStack = emptyList(),
                toastMessage = "已分割，当前共 ${newSegments.size} 段"
            )
        }
    }

    fun deleteSelectedSegment(): Pair<Int, Long>? {
        val state = _uiState.value
        if (state.segments.size <= 1) {
            _uiState.update { it.copy(toastMessage = "至少需要保留 1 个视频片段") }
            return null
        }

        val targetId = state.selectedSegmentId
            ?: state.mapEditedToSource(state.editedPositionMs)?.segment?.id
            ?: return null

        val idx = state.segments.indexOfFirst { it.id == targetId }
        if (idx < 0) return null

        var editedStartOfDeleted = 0L
        for (i in 0 until idx) {
            editedStartOfDeleted += state.segments[i].durationMs
        }

        val newSegments = state.segments.filterNot { it.id == targetId }
        val newEditedDuration = newSegments.sumOf { it.durationMs }
        val newEditedPos = editedStartOfDeleted.coerceIn(0L, newEditedDuration)
        val nextIdx = idx.coerceAtMost(newSegments.lastIndex)
        val nextSelectedId = newSegments.getOrNull(nextIdx)?.id
        val activeUris = newSegments.map { it.sourceUri }.toSet()

        _uiState.update {
            val keepCover = it.coverSourceUri == null || it.coverSourceUri in activeUris
            it.copy(
                segments = newSegments,
                selectedSegmentId = nextSelectedId,
                editedPositionMs = newEditedPos,
                coverSourceUri = if (keepCover) it.coverSourceUri else null,
                coverKeyframeUs = if (keepCover) it.coverKeyframeUs else null,
                coverPreviewBitmap = if (keepCover) it.coverPreviewBitmap else null,
                undoStack = (it.undoStack + listOf(state.segments)).takeLast(30),
                redoStack = emptyList(),
                toastMessage = "已删除该片段，剩余 ${newSegments.size} 段"
            )
        }
        return null
    }

    fun undo(): Pair<Int, Long>? {
        val state = _uiState.value
        if (state.undoStack.isEmpty()) return null

        val previousSegments = state.undoStack.last()
        val newEditedDuration = previousSegments.sumOf { it.durationMs }
        val clampedPos = state.editedPositionMs.coerceIn(0L, newEditedDuration)

        var seekTarget: Pair<Int, Long>? = null
        _uiState.update {
            val temp = it.copy(
                segments = previousSegments,
                editedPositionMs = clampedPos,
                undoStack = it.undoStack.dropLast(1),
                redoStack = (it.redoStack + listOf(state.segments)).takeLast(30)
            )
            val mapping = temp.mapEditedToSource(clampedPos)
            if (mapping != null) {
                seekTarget = mapping.segmentIndex to mapping.offsetInSegmentMs
            }
            temp.copy(selectedSegmentId = mapping?.segment?.id ?: previousSegments.firstOrNull()?.id)
        }
        return seekTarget
    }

    fun redo(): Pair<Int, Long>? {
        val state = _uiState.value
        if (state.redoStack.isEmpty()) return null

        val nextSegments = state.redoStack.last()
        val newEditedDuration = nextSegments.sumOf { it.durationMs }
        val clampedPos = state.editedPositionMs.coerceIn(0L, newEditedDuration)

        var seekTarget: Pair<Int, Long>? = null
        _uiState.update {
            val temp = it.copy(
                segments = nextSegments,
                editedPositionMs = clampedPos,
                undoStack = (it.undoStack + listOf(state.segments)).takeLast(30),
                redoStack = it.redoStack.dropLast(1)
            )
            val mapping = temp.mapEditedToSource(clampedPos)
            if (mapping != null) {
                seekTarget = mapping.segmentIndex to mapping.offsetInSegmentMs
            }
            temp.copy(selectedSegmentId = mapping?.segment?.id ?: nextSegments.firstOrNull()?.id)
        }
        return seekTarget
    }

    fun setCoverFromCurrentPlayhead() {
        val state = _uiState.value
        val mapping = state.mapEditedToSource(state.editedPositionMs) ?: return
        val targetUri = mapping.segment.sourceUri
        val targetSourceMs = mapping.sourcePosMs

        viewModelScope.launch {
            _uiState.update { it.copy(isCapturingCover = true) }
            try {
                val appCtx = getApplication<Application>()
                val keyframeUs = withContext(Dispatchers.IO) {
                    LosslessVideoTrimmer.findClosestKeyframeUs(appCtx, targetUri, targetSourceMs)
                } ?: (targetSourceMs * 1000L)

                val bmp = VideoThumbnailExtractor.extractSingleFrame(appCtx, targetUri, keyframeUs)
                _uiState.update {
                    it.copy(
                        coverSourceUri = targetUri,
                        coverKeyframeUs = keyframeUs,
                        coverPreviewBitmap = bmp?.asImageBitmap(),
                        isCapturingCover = false,
                        toastMessage = "已设为无损封面（导出时自动置首）"
                    )
                }
            } catch (e: Exception) {
                _uiState.update {
                    it.copy(
                        isCapturingCover = false,
                        toastMessage = "设置封面失败：${e.localizedMessage ?: "未知错误"}"
                    )
                }
            }
        }
    }

    fun clearCover() {
        _uiState.update {
            it.copy(
                coverSourceUri = null,
                coverKeyframeUs = null,
                coverPreviewBitmap = null,
                toastMessage = "已清除自定义封面（恢复默认首帧）"
            )
        }
    }

    fun startExport() {
        val state = _uiState.value
        val primaryInfo = state.primaryVideoInfo ?: return
        if (state.segments.isEmpty()) {
            _uiState.update { it.copy(toastMessage = "没有可导出的视频片段") }
            return
        }
        if (state.exportState is ExportState.Exporting) return

        val normalizedCount = LosslessVideoTrimmer.normalizeSegments(state.segments).size.coerceAtLeast(1)
        val totalOrigBytes = state.totalOriginalSizeBytes

        exportJob = viewModelScope.launch {
            _uiState.update {
                it.copy(
                    exportState = ExportState.Exporting(
                        progress = 0f,
                        currentSegment = 1,
                        totalSegments = normalizedCount
                    )
                )
            }
            try {
                val result = MediaStoreExporter.exportToGallery(
                    context = getApplication(),
                    primaryVideoInfo = primaryInfo,
                    totalOriginalSizeBytes = totalOrigBytes,
                    segments = state.segments,
                    coverSourceUri = state.coverSourceUri,
                    coverKeyframeUs = state.coverKeyframeUs
                ) { progress, currentSeg, totalSeg ->
                    _uiState.update {
                        it.copy(
                            exportState = ExportState.Exporting(
                                progress = progress,
                                currentSegment = currentSeg,
                                totalSegments = totalSeg
                            )
                        )
                    }
                }
                _uiState.update {
                    it.copy(exportState = ExportState.Success(result))
                }
            } catch (_: CancellationException) {
                _uiState.update {
                    it.copy(
                        exportState = ExportState.Idle,
                        toastMessage = "已取消导出"
                    )
                }
            } catch (e: Exception) {
                _uiState.update {
                    it.copy(
                        exportState = ExportState.Error(
                            e.localizedMessage ?: "无损导出失败，请确认视频为兼容的 MP4/H.264/HEVC 格式"
                        )
                    )
                }
            }
        }
    }

    fun cancelExport() {
        exportJob?.cancel()
        exportJob = null
    }

    fun dismissExportDialog() {
        _uiState.update { it.copy(exportState = ExportState.Idle) }
    }

    fun dismissIncompatibilityDialog() {
        _uiState.update {
            it.copy(
                incompatibilityReports = emptyList(),
                incompatibilityExtraNotes = emptyList()
            )
        }
    }

    fun consumeToast() {
        _uiState.update { it.copy(toastMessage = null) }
    }
}
