package com.lossless.videocutter.ui

import android.app.Application
import android.net.Uri
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.lossless.videocutter.engine.LosslessVideoTrimmer
import com.lossless.videocutter.engine.MediaStoreExporter
import com.lossless.videocutter.engine.VideoMetadataReader
import com.lossless.videocutter.model.ExportState
import com.lossless.videocutter.model.VideoInfo
import com.lossless.videocutter.model.VideoSegment
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import java.util.concurrent.atomic.AtomicLong

data class MainUiState(
    val videoInfo: VideoInfo? = null,
    val isLoadingVideo: Boolean = false,
    val currentPositionMs: Long = 0L,
    val isPlaying: Boolean = false,
    val isMuted: Boolean = false,
    val draftStartMs: Long? = null,
    val draftEndMs: Long? = null,
    val segments: List<VideoSegment> = emptyList(),
    val exportState: ExportState = ExportState.Idle,
    val toastMessage: String? = null
) {
    val normalizedKeptDurationMs: Long
        get() = LosslessVideoTrimmer.normalizeSegments(segments).sumOf { it.durationMs }

    val estimatedOutputBytes: Long
        get() {
            val info = videoInfo ?: return 0L
            if (info.durationMs <= 0L || info.fileSizeBytes <= 0L) return 0L
            val ratio = (normalizedKeptDurationMs.toDouble() / info.durationMs.toDouble()).coerceIn(0.0, 1.0)
            return (info.fileSizeBytes * ratio).toLong()
        }
}

class MainViewModel(application: Application) : AndroidViewModel(application) {

    private val _uiState = MutableStateFlow(MainUiState())
    val uiState: StateFlow<MainUiState> = _uiState.asStateFlow()

    private val segmentIdGenerator = AtomicLong(1L)
    private var exportJob: Job? = null

    fun loadVideo(uri: Uri) {
        viewModelScope.launch {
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
                _uiState.update {
                    it.copy(
                        videoInfo = info,
                        isLoadingVideo = false,
                        currentPositionMs = 0L,
                        isPlaying = false,
                        draftStartMs = 0L,
                        draftEndMs = null,
                        segments = emptyList(),
                        exportState = ExportState.Idle
                    )
                }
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

    fun updatePlaybackPosition(positionMs: Long) {
        val duration = _uiState.value.videoInfo?.durationMs ?: 0L
        val clamped = if (duration > 0L) positionMs.coerceIn(0L, duration) else positionMs.coerceAtLeast(0L)
        _uiState.update { it.copy(currentPositionMs = clamped) }
    }

    fun updateIsPlaying(playing: Boolean) {
        _uiState.update { it.copy(isPlaying = playing) }
    }

    fun toggleMute() {
        _uiState.update { it.copy(isMuted = !it.isMuted) }
    }

    fun markDraftStart() {
        val state = _uiState.value
        if (state.videoInfo == null) return
        val pos = state.currentPositionMs
        _uiState.update {
            it.copy(
                draftStartMs = pos,
                toastMessage = "已设为片段起点"
            )
        }
    }

    fun markDraftEnd() {
        val state = _uiState.value
        if (state.videoInfo == null) return
        val pos = state.currentPositionMs
        _uiState.update {
            it.copy(
                draftEndMs = pos,
                toastMessage = "已设为片段终点"
            )
        }
    }

    fun addCurrentSegment() {
        val state = _uiState.value
        val info = state.videoInfo ?: return
        val start = state.draftStartMs
        val end = state.draftEndMs

        if (start == null) {
            _uiState.update { it.copy(toastMessage = "请先点击「设为片段起点」") }
            return
        }
        if (end == null) {
            _uiState.update { it.copy(toastMessage = "请先点击「设为片段终点」") }
            return
        }
        if (end <= start) {
            _uiState.update { it.copy(toastMessage = "片段终点必须晚于片段起点") }
            return
        }
        if (end - start < 200L) {
            _uiState.update { it.copy(toastMessage = "片段时长过短（至少 0.2 秒）") }
            return
        }

        val newSegment = VideoSegment(
            id = segmentIdGenerator.getAndIncrement(),
            startMs = start.coerceIn(0L, info.durationMs),
            endMs = end.coerceIn(0L, info.durationMs)
        )
        val updatedList = (state.segments + newSegment).sortedBy { it.startMs }

        _uiState.update {
            it.copy(
                segments = updatedList,
                draftStartMs = newSegment.endMs.coerceAtMost(info.durationMs),
                draftEndMs = null,
                toastMessage = "已添加保留片段（当前共 ${updatedList.size} 段）"
            )
        }
    }

    fun removeSegment(id: Long) {
        _uiState.update { state ->
            state.copy(segments = state.segments.filterNot { it.id == id })
        }
    }

    fun clearSegments() {
        _uiState.update { it.copy(segments = emptyList(), toastMessage = "已清空所有保留片段") }
    }

    fun startExport() {
        val state = _uiState.value
        val info = state.videoInfo ?: return
        if (state.segments.isEmpty()) {
            _uiState.update { it.copy(toastMessage = "请先添加至少一个保留片段") }
            return
        }
        if (state.exportState is ExportState.Exporting) return

        exportJob = viewModelScope.launch {
            _uiState.update {
                it.copy(
                    exportState = ExportState.Exporting(
                        progress = 0f,
                        currentSegment = 1,
                        totalSegments = state.segments.size
                    )
                )
            }
            try {
                val result = MediaStoreExporter.exportToGallery(
                    context = getApplication(),
                    videoInfo = info,
                    segments = state.segments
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
