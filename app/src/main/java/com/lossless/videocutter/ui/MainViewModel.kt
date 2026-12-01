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
import java.util.concurrent.atomic.AtomicLong

data class SegmentMapping(
    val segment: VideoSegment,
    val segmentIndex: Int,
    val editedStartMs: Long,
    val editedEndMs: Long,
    val sourcePosMs: Long
)

data class MainUiState(
    val videoInfo: VideoInfo? = null,
    val isLoadingVideo: Boolean = false,
    val segments: List<VideoSegment> = emptyList(),
    val selectedSegmentId: Long? = null,
    val editedPositionMs: Long = 0L,
    val isPlaying: Boolean = false,
    val isMuted: Boolean = false,
    val dpPerSecond: Float = 24f,
    val thumbnails: List<Pair<Long, ImageBitmap>> = emptyList(),
    val coverKeyframeUs: Long? = null,
    val coverPreviewBitmap: ImageBitmap? = null,
    val isCapturingCover: Boolean = false,
    val undoStack: List<List<VideoSegment>> = emptyList(),
    val redoStack: List<List<VideoSegment>> = emptyList(),
    val exportState: ExportState = ExportState.Idle,
    val toastMessage: String? = null
) {
    val editedDurationMs: Long
        get() = segments.sumOf { it.durationMs }

    val estimatedOutputBytes: Long
        get() {
            val info = videoInfo ?: return 0L
            if (info.durationMs <= 0L || info.fileSizeBytes <= 0L) return 0L
            val ratio = (editedDurationMs.toDouble() / info.durationMs.toDouble()).coerceIn(0.0, 1.0)
            return (info.fileSizeBytes * ratio).toLong()
        }

    val deletedDurationMs: Long
        get() {
            val total = videoInfo?.durationMs ?: 0L
            return (total - editedDurationMs).coerceAtLeast(0L)
        }

    val canUndo: Boolean get() = undoStack.isNotEmpty()
    val canRedo: Boolean get() = redoStack.isNotEmpty()
    val canDelete: Boolean get() = segments.size > 1 && (selectedSegmentId != null || segments.isNotEmpty())

    val canSplit: Boolean
        get() {
            val mapping = mapEditedToSource(editedPositionMs) ?: return false
            val seg = mapping.segment
            return (mapping.sourcePosMs - seg.startMs >= 200L) && (seg.endMs - mapping.sourcePosMs >= 200L)
        }

    /**
     * 将剪辑后连续时间轴上的位置（editedMs）映射到原视频中对应的片段与源时间戳。
     * 采用左闭右开区间 [acc, end)（最后一段闭合），确保分割切口处精准归属右侧新段，避免播放死循环。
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

    private val segmentIdGenerator = AtomicLong(1L)
    private var loadVideoJob: Job? = null
    private var thumbnailJob: Job? = null
    private var exportJob: Job? = null

    private val zoomLevels = listOf(4f, 8f, 14f, 24f, 40f, 68f, 110f)

    fun loadVideo(uri: Uri) {
        loadVideoJob?.cancel()
        thumbnailJob?.cancel()
        loadVideoJob = viewModelScope.launch {
            _uiState.update {
                it.copy(
                    isLoadingVideo = true,
                    toastMessage = null
                )
            }
            try {
                val info = VideoMetadataReader.read(getApplication(), uri)
                if (info.durationMs <= 0L) {
                    _uiState.update {
                        it.copy(
                            isLoadingVideo = false,
                            toastMessage = "无法解析该视频时长，请选择标准 MP4 视频文件"
                        )
                    }
                    return@launch
                }

                // 默认整段视频作为第 1 段，用户直接在轨道上「分割」和「删除」中间不需要的部分
                val initialSegment = VideoSegment(
                    id = segmentIdGenerator.getAndIncrement(),
                    startMs = 0L,
                    endMs = info.durationMs
                )
                val initialZoom = when {
                    info.durationMs >= 15 * 60_000L -> 8f
                    info.durationMs >= 5 * 60_000L -> 14f
                    else -> 24f
                }

                _uiState.update {
                    it.copy(
                        videoInfo = info,
                        isLoadingVideo = false,
                        segments = listOf(initialSegment),
                        selectedSegmentId = initialSegment.id,
                        editedPositionMs = 0L,
                        isPlaying = false,
                        dpPerSecond = initialZoom,
                        thumbnails = emptyList(),
                        coverKeyframeUs = null,
                        coverPreviewBitmap = null,
                        isCapturingCover = false,
                        undoStack = emptyList(),
                        redoStack = emptyList(),
                        exportState = ExportState.Idle
                    )
                }

                // 后台异步抽取轻量级缩略图胶片条（按时长动态调整为 24~60 帧）
                val thumbCount = (info.durationMs / 15_000L).toInt().coerceIn(24, 60)
                thumbnailJob = viewModelScope.launch {
                    VideoThumbnailExtractor.extractThumbnails(
                        context = getApplication(),
                        uri = uri,
                        durationMs = info.durationMs,
                        count = thumbCount
                    ) { batch ->
                        val imageBatch = batch.map { (ts, bmp) -> ts to bmp.asImageBitmap() }
                        _uiState.update { state ->
                            if (state.videoInfo?.uri == uri) {
                                state.copy(thumbnails = imageBatch)
                            } else {
                                state
                            }
                        }
                    }
                }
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
     * 点击时间轴某一段：选中该段；若当前播放头不在该段内，则将播放头移至该段开头并返回源视频时间戳供预览联动。
     */
    fun selectSegment(segmentId: Long): Long? {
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
            (state.editedPositionMs < segEditedEnd || idx == state.segments.lastIndex && state.editedPositionMs <= segEditedEnd)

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
            seg.startMs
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

    /**
     * 在当前播放指针处「分割」视频片段（一分为二）。
     */
    fun splitAtPlayhead() {
        val state = _uiState.value
        val mapping = state.mapEditedToSource(state.editedPositionMs) ?: return
        val target = mapping.segment
        val splitSourceMs = mapping.sourcePosMs

        if (splitSourceMs - target.startMs < 200L || target.endMs - splitSourceMs < 200L) {
            _uiState.update { it.copy(toastMessage = "指针太靠近片段边缘，请移动后再分割") }
            return
        }

        val leftSeg = VideoSegment(
            id = segmentIdGenerator.getAndIncrement(),
            startMs = target.startMs,
            endMs = splitSourceMs
        )
        val rightSeg = VideoSegment(
            id = segmentIdGenerator.getAndIncrement(),
            startMs = splitSourceMs,
            endMs = target.endMs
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

    /**
     * 「删除」当前选中的片段，返回删除后新的原视频跳转时间戳（供 ExoPlayer 同步画面）。
     */
    fun deleteSelectedSegment(): Long? {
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

        // 计算被删除片段在剪辑时间轴上的起始位置，删除后指针停在切口处
        var editedStartOfDeleted = 0L
        for (i in 0 until idx) {
            editedStartOfDeleted += state.segments[i].durationMs
        }

        val newSegments = state.segments.filterNot { it.id == targetId }
        val newEditedDuration = newSegments.sumOf { it.durationMs }
        val newEditedPos = editedStartOfDeleted.coerceIn(0L, newEditedDuration)
        val nextSelectedId = newSegments.getOrNull(idx.coerceAtMost(newSegments.lastIndex))?.id

        var newSourcePos: Long? = null
        _uiState.update {
            val updated = it.copy(
                segments = newSegments,
                selectedSegmentId = nextSelectedId,
                editedPositionMs = newEditedPos,
                undoStack = (it.undoStack + listOf(state.segments)).takeLast(30),
                redoStack = emptyList(),
                toastMessage = "已删除该片段，剩余 ${newSegments.size} 段"
            )
            newSourcePos = updated.mapEditedToSource(newEditedPos)?.sourcePosMs
            updated
        }
        return newSourcePos
    }

    /**
     * 「撤销」上一步分割/删除操作，返回同步后的源视频时间戳。
     */
    fun undo(): Long? {
        val state = _uiState.value
        if (state.undoStack.isEmpty()) return null

        val previousSegments = state.undoStack.last()
        val newEditedDuration = previousSegments.sumOf { it.durationMs }
        val clampedPos = state.editedPositionMs.coerceIn(0L, newEditedDuration)

        var newSourcePos: Long? = null
        _uiState.update {
            val temp = it.copy(
                segments = previousSegments,
                editedPositionMs = clampedPos,
                undoStack = it.undoStack.dropLast(1),
                redoStack = (it.redoStack + listOf(state.segments)).takeLast(30)
            )
            val mapping = temp.mapEditedToSource(clampedPos)
            newSourcePos = mapping?.sourcePosMs
            temp.copy(selectedSegmentId = mapping?.segment?.id ?: previousSegments.firstOrNull()?.id)
        }
        return newSourcePos
    }

    /**
     * 「重做」已撤销的操作，返回同步后的源视频时间戳。
     */
    fun redo(): Long? {
        val state = _uiState.value
        if (state.redoStack.isEmpty()) return null

        val nextSegments = state.redoStack.last()
        val newEditedDuration = nextSegments.sumOf { it.durationMs }
        val clampedPos = state.editedPositionMs.coerceIn(0L, newEditedDuration)

        var newSourcePos: Long? = null
        _uiState.update {
            val temp = it.copy(
                segments = nextSegments,
                editedPositionMs = clampedPos,
                undoStack = (it.undoStack + listOf(state.segments)).takeLast(30),
                redoStack = it.redoStack.dropLast(1)
            )
            val mapping = temp.mapEditedToSource(clampedPos)
            newSourcePos = mapping?.sourcePosMs
            temp.copy(selectedSegmentId = mapping?.segment?.id ?: nextSegments.firstOrNull()?.id)
        }
        return newSourcePos
    }

    /**
     * 将当前播放头所在画面设为无损封面（自动吸附最近关键帧，所见即所得）。
     */
    fun setCoverFromCurrentPlayhead() {
        val state = _uiState.value
        val info = state.videoInfo ?: return
        val mapping = state.mapEditedToSource(state.editedPositionMs) ?: return
        val targetSourceMs = mapping.sourcePosMs

        viewModelScope.launch {
            _uiState.update { it.copy(isCapturingCover = true) }
            try {
                val appCtx = getApplication<Application>()
                val keyframeUs = withContext(Dispatchers.IO) {
                    LosslessVideoTrimmer.findClosestKeyframeUs(appCtx, info.uri, targetSourceMs)
                } ?: (targetSourceMs * 1000L)

                val bmp = VideoThumbnailExtractor.extractSingleFrame(appCtx, info.uri, keyframeUs)
                _uiState.update {
                    if (it.videoInfo?.uri == info.uri) {
                        it.copy(
                            coverKeyframeUs = keyframeUs,
                            coverPreviewBitmap = bmp?.asImageBitmap(),
                            isCapturingCover = false,
                            toastMessage = "已设为无损封面（导出时自动置首）"
                        )
                    } else {
                        it.copy(isCapturingCover = false)
                    }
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
                coverKeyframeUs = null,
                coverPreviewBitmap = null,
                toastMessage = "已清除自定义封面（恢复默认首帧）"
            )
        }
    }

    fun startExport() {
        val state = _uiState.value
        val info = state.videoInfo ?: return
        if (state.segments.isEmpty()) {
            _uiState.update { it.copy(toastMessage = "没有可导出的视频片段") }
            return
        }
        if (state.exportState is ExportState.Exporting) return

        val totalSegments = state.segments.size
        exportJob = viewModelScope.launch {
            _uiState.update {
                it.copy(
                    exportState = ExportState.Exporting(
                        progress = 0f,
                        currentSegment = 1,
                        totalSegments = totalSegments
                    )
                )
            }
            try {
                val result = MediaStoreExporter.exportToGallery(
                    context = getApplication(),
                    videoInfo = info,
                    segments = state.segments,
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
                            e.localizedMessage ?: "无损导出失败，请确认原视频为标准 MP4/H.264/HEVC 格式"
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

    fun consumeToast() {
        _uiState.update { it.copy(toastMessage = null) }
    }
}
