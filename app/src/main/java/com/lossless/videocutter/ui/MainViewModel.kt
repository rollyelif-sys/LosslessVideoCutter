package com.lossless.videocutter.ui

import android.app.Application
import android.net.Uri
import java.util.Locale
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.lossless.videocutter.engine.AutoCropDetector
import com.lossless.videocutter.engine.DeviceHealthMonitor
import com.lossless.videocutter.engine.EditorDraftStore
import com.lossless.videocutter.engine.ExportQueueManager
import com.lossless.videocutter.engine.ExportTempCleaner
import com.lossless.videocutter.engine.KeyframeIndexCache
import com.lossless.videocutter.engine.LocalVideoRepository
import com.lossless.videocutter.engine.LosslessVideoTrimmer
import com.lossless.videocutter.engine.MediaStoreExporter
import com.lossless.videocutter.engine.SmartKeyframeAnalyzer
import com.lossless.videocutter.engine.SmartKeyframeResult
import com.lossless.videocutter.engine.ThumbnailCacheManager
import com.lossless.videocutter.engine.ValidatedEditorDraft
import com.lossless.videocutter.engine.VideoMetadataReader
import com.lossless.videocutter.engine.VideoThumbnailExtractor
import com.lossless.videocutter.engine.WritableVideoAlbum
import com.lossless.videocutter.model.CropAspectPreset
import com.lossless.videocutter.model.ExportAction
import com.lossless.videocutter.model.ExportMode
import com.lossless.videocutter.model.ExportTask
import com.lossless.videocutter.model.ExportTaskStatus
import com.lossless.videocutter.model.NormalizedCropRect
import com.lossless.videocutter.model.QueueThermalState
import com.lossless.videocutter.model.SmartKeyframeLevel
import com.lossless.videocutter.model.SpecAnalysisResult
import com.lossless.videocutter.model.StoragePrecheckResult
import com.lossless.videocutter.model.VideoIncompatibilityReport
import com.lossless.videocutter.model.VideoInfo
import com.lossless.videocutter.model.VideoSegment
import com.lossless.videocutter.util.AppPreferences
import com.lossless.videocutter.util.CrashLogger
import com.lossless.videocutter.util.FormatUtils
import com.lossless.videocutter.util.SessionLogger
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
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

data class LosslessSyncHint(
    val actualSyncEditedMs: Long,
    val actualSyncSourceMs: Long,
    val shiftDeltaMs: Long,
    val isAligned: Boolean
)

data class MainUiState(
    val videoSources: List<VideoInfo> = emptyList(),
    val isLoadingVideo: Boolean = false,
    val segments: List<VideoSegment> = emptyList(),
    val selectedSegmentId: Long? = null,
    val editedPositionMs: Long = 0L,
    val isPlaying: Boolean = false,
    val isMuted: Boolean = false,
    val extraRotationDegrees: Int = 0,
    val cropRect: NormalizedCropRect? = null,
    val isCropMode: Boolean = false,
    val isAutoDetectingCrop: Boolean = false,
    val isCapturingSnapshot: Boolean = false,
    val dpPerSecond: Float = 24f,
    val thumbnailsByUri: Map<Uri, List<Pair<Long, ImageBitmap>>> = emptyMap(),
    val keyframesByUri: Map<Uri, LongArray> = emptyMap(),
    val smartKeyframesByUri: Map<Uri, SmartKeyframeResult> = emptyMap(),
    val smartAnalyzingUris: Set<Uri> = emptySet(),
    val smartAnalyzeProgressByUri: Map<Uri, Float> = emptyMap(),
    val smartKeyframeLevel: SmartKeyframeLevel = SmartKeyframeLevel.BALANCED,
    val snapToKeyframeEnabled: Boolean = true,
    val coverSourceUri: Uri? = null,
    val coverKeyframeUs: Long? = null,
    val coverPreviewBitmap: ImageBitmap? = null,
    val isCapturingCover: Boolean = false,
    val undoStack: List<List<VideoSegment>> = emptyList(),
    val redoStack: List<List<VideoSegment>> = emptyList(),
    val showQuickSwitchBanner: Boolean = false,
    val showExportQueueSheet: Boolean = false,
    val showSpecOutlierSheet: Boolean = false,
    val showSettingsSheet: Boolean = false,
    val showAlbumPickerSheet: Boolean = false,
    val writableAlbums: List<WritableVideoAlbum> = emptyList(),
    val isLoadingAlbums: Boolean = false,
    val exportAlbumDisplayName: String = AppPreferences.DEFAULT_EXPORT_ALBUM_NAME,
    val exportAlbumRelativePath: String = AppPreferences.DEFAULT_EXPORT_ALBUM_REL_PATH,
    val isCustomExportAlbum: Boolean = false,
    val autoCleanOnExit: Boolean = false,
    val autoCleanSourceAfterExport: Boolean = false,
    val hdrToSdrEnabled: Boolean = false,
    val privateCacheSizeBytes: Long = 0L,
    val isCleaningCache: Boolean = false,
    val storagePrecheckAlert: StoragePrecheckResult? = null,
    val pendingDraft: ValidatedEditorDraft? = null,
    val pendingAutoCleanTasks: List<ExportTask> = emptyList(),
    val crashLogDialogTitle: String = "",
    val crashLogDialogContent: String? = null,
    val recentAllCompletedHighlight: Boolean = false,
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

    val hasActiveCrop: Boolean
        get() = cropRect != null && !cropRect.isFullFrame

    val rotatedSourceResolution: Pair<Int, Int>
        get() {
            val info = primaryVideoInfo ?: return 1920 to 1080
            val baseW = info.effectiveWidth.coerceAtLeast(64)
            val baseH = info.effectiveHeight.coerceAtLeast(64)
            val swap = extraRotationDegrees == 90 || extraRotationDegrees == 270
            return if (swap) baseH to baseW else baseW to baseH
        }

    val croppedOutputResolution: Pair<Int, Int>?
        get() {
            val rect = cropRect?.takeUnless { it.isFullFrame } ?: return null
            val (srcW, srcH) = rotatedSourceResolution
            return rect.computeEvenOutputSize(srcW, srcH)
        }

    val exportMode: ExportMode
        get() = if (hasActiveCrop) {
            ExportMode.COMPATIBLE_TRANSCODE
        } else {
            VideoMetadataReader.evaluateExportMode(videoSources, segments)
        }

    val specAnalysis: SpecAnalysisResult
        get() = VideoMetadataReader.analyzeSpecGroups(videoSources, segments)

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

    val isSmartAnalyzing: Boolean
        get() = smartAnalyzingUris.isNotEmpty()

    val smartAnalyzeProgressPercent: Int
        get() {
            if (smartAnalyzingUris.isEmpty()) return 100
            var sum = 0f
            for (uri in smartAnalyzingUris) {
                sum += (smartAnalyzeProgressByUri[uri] ?: 0f).coerceIn(0f, 1f)
            }
            return ((sum / smartAnalyzingUris.size.toFloat()) * 100f).toInt().coerceIn(0, 99)
        }

    val isSmartAnalysisReady: Boolean
        get() {
            if (segments.isEmpty()) return false
            val activeUris = segments.map { it.sourceUri }.distinct()
            return activeUris.all { uri -> smartKeyframesByUri.containsKey(uri) && uri !in smartAnalyzingUris }
        }

    /**
     * 统计当前时间轴各片段内部（距起止边界 >= 0.5s 且相邻间隔 >= 0.5s）的有效场景切换点总数。
     */
    val detectedInternalSceneCutCount: Int
        get() {
            if (!isSmartAnalysisReady) return 0
            val effectiveLevel = if (smartKeyframeLevel == SmartKeyframeLevel.ALL) {
                SmartKeyframeLevel.BALANCED
            } else {
                smartKeyframeLevel
            }
            val minPieceUs = 500_000L
            var count = 0
            for (seg in segments) {
                val res = smartKeyframesByUri[seg.sourceUri] ?: continue
                val cuts = res.forLevel(effectiveLevel)
                val segStartUs = seg.resolvedStartUs
                val segEndUs = seg.resolvedEndUs
                var lastCutUs = segStartUs
                for (cutUs in cuts) {
                    if (cutUs - lastCutUs >= minPieceUs && segEndUs - cutUs >= minPieceUs) {
                        count++
                        lastCutUs = cutUs
                    }
                }
            }
            return count
        }

    val smartTotalKeyframeCount: Int
        get() {
            var total = 0
            for (seg in segments) {
                val all = keyframesByUri[seg.sourceUri] ?: continue
                val startUs = seg.resolvedStartUs
                val endUs = seg.resolvedEndUs
                for (kf in all) {
                    if (kf in startUs..endUs) total++
                }
            }
            return total
        }

    val smartFilteredKeyframeCount: Int
        get() {
            if (smartKeyframeLevel == SmartKeyframeLevel.ALL) return smartTotalKeyframeCount
            var count = 0
            for (seg in segments) {
                val res = smartKeyframesByUri[seg.sourceUri] ?: continue
                val list = res.forLevel(smartKeyframeLevel)
                val startUs = seg.resolvedStartUs
                val endUs = seg.resolvedEndUs
                for (kf in list) {
                    if (kf in startUs..endUs) count++
                }
            }
            return count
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

    /**
     * 计算无损切点对齐提示（仅极速无损直拷模式显示；兼容硬件转码模式支持逐帧裁剪，返回 null 自动隐藏）。
     */
    fun computeLosslessSyncHint(editedMs: Long): LosslessSyncHint? {
        if (exportMode == ExportMode.COMPATIBLE_TRANSCODE) return null
        val mapping = mapEditedToSource(editedMs) ?: return null
        val keyframes = keyframesByUri[mapping.segment.sourceUri] ?: return null
        if (keyframes.isEmpty()) return null

        val sourcePosUs = mapping.sourcePosMs * 1000L
        val actualSyncUs = KeyframeIndexCache.findPreviousOrEqualSyncUs(keyframes, sourcePosUs) ?: return null
        val shiftDeltaMs = ((sourcePosUs - actualSyncUs) / 1000L).coerceAtLeast(0L)
        val actualSyncEditedMs = (editedMs - shiftDeltaMs).coerceAtLeast(mapping.editedStartMs)
        return LosslessSyncHint(
            actualSyncEditedMs = actualSyncEditedMs,
            actualSyncSourceMs = (actualSyncUs / 1000L).coerceAtLeast(0L),
            shiftDeltaMs = shiftDeltaMs,
            isAligned = shiftDeltaMs < 100L
        )
    }
}

class MainViewModel(application: Application) : AndroidViewModel(application) {

    private val _uiState = MutableStateFlow(MainUiState())
    val uiState: StateFlow<MainUiState> = _uiState.asStateFlow()

    val exportTasks: StateFlow<List<ExportTask>> = ExportQueueManager.tasks
    val thermalState: StateFlow<QueueThermalState> = ExportQueueManager.thermalState

    private val _isScrubbing = MutableStateFlow(false)
    val isScrubbing: StateFlow<Boolean> = _isScrubbing.asStateFlow()

    private val segmentIdGenerator = AtomicLong(1L)
    private val projectSessionGenerator = AtomicLong(1L)
    private var currentProjectSessionId = 0L
    private var loadVideoJob: Job? = null
    private val thumbnailJobs = ConcurrentHashMap<Uri, Job>()
    private val keyframeJobs = ConcurrentHashMap<Uri, Job>()
    private var bannerAutoHideJob: Job? = null
    private var completedHighlightJob: Job? = null
    private var draftSaveJob: Job? = null
    private val vmExceptionHandler = CoroutineExceptionHandler { _, throwable ->
        CrashLogger.recordNonFatal("MainViewModelScope", throwable)
    }
    private val deferredAutoCleanTaskIds = linkedSetOf<String>()

    @Volatile
    private var isAppInForeground: Boolean = true

    private val zoomLevels = listOf(4f, 8f, 14f, 24f, 40f, 68f, 110f)

    init {
        val initApp = getApplication<Application>()
        val unreadCrashLog = if (CrashLogger.hasUnreadCrashLog(initApp)) {
            CrashLogger.readCrashLog(initApp)?.also {
                CrashLogger.markCrashLogRead(initApp)
            }
        } else {
            null
        }
        _uiState.update {
            it.copy(
                exportAlbumDisplayName = AppPreferences.getExportAlbumDisplayName(initApp),
                exportAlbumRelativePath = AppPreferences.getExportAlbumRelativePath(initApp),
                isCustomExportAlbum = AppPreferences.isUsingCustomExportAlbum(initApp),
                autoCleanOnExit = AppPreferences.isAutoCleanOnExitEnabled(initApp),
                autoCleanSourceAfterExport = AppPreferences.isAutoCleanSourceAfterExportEnabled(initApp),
                hdrToSdrEnabled = AppPreferences.isHdrToSdrEnabled(initApp),
                crashLogDialogTitle = if (unreadCrashLog != null) "检测到上次意外闪退" else "",
                crashLogDialogContent = unreadCrashLog
            )
        }

        var hadActive = false
        var prevCompletedIds = emptySet<String>()
        viewModelScope.launch {
            ExportQueueManager.tasks.collect { list ->
                val activeCount = list.count {
                    it.status == ExportTaskStatus.RUNNING || it.status == ExportTaskStatus.QUEUED
                }
                val completedTasks = list.filter { it.status == ExportTaskStatus.COMPLETED }
                val currentCompletedIds = completedTasks.map { it.taskId }.toSet()
                val newlyCompletedIds = currentCompletedIds - prevCompletedIds

                // 若刚完成的任务因自定义 SAF 目录失效而回退至系统相册，轻提示告知用户
                if (newlyCompletedIds.isNotEmpty()) {
                    val notice = completedTasks
                        .firstOrNull { it.taskId in newlyCompletedIds && !it.result?.fallbackNotice.isNullOrBlank() }
                        ?.result?.fallbackNotice
                    if (!notice.isNullOrBlank()) {
                        _uiState.update { it.copy(toastMessage = notice) }
                    }

                    // 导出完成后自动清理源视频：先纳入待清理集合；前台立即触发，后台暂存待 ON_RESUME 合并批量唤起
                    if (AppPreferences.isAutoCleanSourceAfterExportEnabled(initApp)) {
                        val newEligibleIds = completedTasks
                            .filter {
                                it.taskId in newlyCompletedIds &&
                                    !it.sourceCleaned &&
                                    it.result != null &&
                                    it.result.outputSizeBytes > 0L &&
                                    it.sourceUris.isNotEmpty()
                            }
                            .map { it.taskId }
                        if (newEligibleIds.isNotEmpty()) {
                            synchronized(deferredAutoCleanTaskIds) {
                                deferredAutoCleanTaskIds.addAll(newEligibleIds)
                            }
                            if (isAppInForeground) {
                                flushDeferredAutoCleanTasksIfReady()
                            }
                        }
                    }
                }

                if (activeCount > 0) {
                    hadActive = true
                    completedHighlightJob?.cancel()
                    if (_uiState.value.recentAllCompletedHighlight) {
                        _uiState.update { it.copy(recentAllCompletedHighlight = false) }
                    }
                } else if (hadActive) {
                    hadActive = false
                    if (newlyCompletedIds.isNotEmpty()) {
                        triggerRecentCompletedHighlight()
                    }
                }
                prevCompletedIds = currentCompletedIds
            }
        }

        // 冷启动自动任务 1：清理孤儿导出临时文件（释放 > 10MB 时轻提示）
        viewModelScope.launch {
            val app = getApplication<Application>()
            val reclaimedBytes = runCatching {
                ExportTempCleaner.cleanOrphanTempFiles(
                    context = app,
                    activeTaskIds = ExportQueueManager.getActiveTaskIds()
                )
            }.getOrDefault(0L)
            if (reclaimedBytes > ExportTempCleaner.TOAST_THRESHOLD_BYTES) {
                _uiState.update {
                    it.copy(toastMessage = "已自动清理残留导出缓存 ${FormatUtils.formatFileSizeMb(reclaimedBytes)}")
                }
            }
        }

        // 冷启动自动任务 2：静默校验未完成剪辑草稿
        viewModelScope.launch {
            val app = getApplication<Application>()
            val validated = runCatching {
                EditorDraftStore.loadAndValidateDraft(app) { segmentIdGenerator.getAndIncrement() }
            }.getOrNull()
            if (validated != null && _uiState.value.segments.isEmpty()) {
                _uiState.update { it.copy(pendingDraft = validated) }
            }
        }
    }

    private fun triggerRecentCompletedHighlight() {
        completedHighlightJob?.cancel()
        _uiState.update { it.copy(recentAllCompletedHighlight = true) }
        completedHighlightJob = viewModelScope.launch {
            delay(4_000L)
            _uiState.update { it.copy(recentAllCompletedHighlight = false) }
        }
    }

    fun setScrubbing(scrubbing: Boolean) {
        _isScrubbing.value = scrubbing
    }

    /**
     * 新建工程导入 1 个或多个视频（彻底解除格式阻断，支持任意编码/分辨率/横竖屏自由混拼，由双引擎自动路由导出）。
     */
    fun loadNewProjectVideos(uris: List<Uri>) {
        if (uris.isEmpty()) return
        bannerAutoHideJob?.cancel()
        bannerAutoHideJob = null
        loadVideoJob?.cancel()
        thumbnailJobs.values.forEach { it.cancel() }
        thumbnailJobs.clear()
        keyframeJobs.values.forEach { it.cancel() }
        keyframeJobs.clear()

        val sessionId = projectSessionGenerator.getAndIncrement()
        currentProjectSessionId = sessionId

        loadVideoJob = viewModelScope.launch {
            _uiState.update {
                it.copy(
                    isLoadingVideo = true,
                    pendingDraft = null,
                    showQuickSwitchBanner = false,
                    toastMessage = null,
                    incompatibilityReports = emptyList(),
                    incompatibilityExtraNotes = emptyList()
                )
            }
            try {
                val app = getApplication<Application>()
                val acceptedSources = mutableListOf<VideoInfo>()
                val newSegments = mutableListOf<VideoSegment>()
                var unreadableCount = 0

                for (uri in uris) {
                    val info = runCatching { VideoMetadataReader.read(app, uri) }.getOrNull()
                    if (info == null || info.durationMs <= 0L) {
                        unreadableCount++
                        continue
                    }
                    if (acceptedSources.none { it.uri == info.uri }) {
                        acceptedSources.add(info)
                    }
                    newSegments.add(createFullSegment(info))
                }

                if (newSegments.isEmpty()) {
                    _uiState.update {
                        it.copy(
                            isLoadingVideo = false,
                            toastMessage = "无法解析所选视频时长，请选择标准视频文件"
                        )
                    }
                    return@launch
                }

                val totalDurMs = newSegments.sumOf { it.durationMs }
                val initialZoom = when {
                    totalDurMs >= 15 * 60_000L -> 8f
                    totalDurMs >= 5 * 60_000L -> 14f
                    else -> 24f
                }

                val mode = VideoMetadataReader.evaluateExportMode(acceptedSources, newSegments)
                SessionLogger.startNewSession("导入新视频(${acceptedSources.size}个)")
                acceptedSources.forEachIndexed { idx, src ->
                    SessionLogger.log(
                        "Import",
                        "源#${idx + 1} name=${src.displayName} res=${src.width}x${src.height}(eff=${src.effectiveWidth}x${src.effectiveHeight},rot=${src.rotationDegrees}) " +
                            "dur=${src.durationMs}ms v=${src.videoMime}(csd=${src.videoCsdHash ?: "none"}) " +
                            "a=${src.audioMime}(${src.audioSampleRate}Hz/${src.audioChannelCount}ch/csd=${src.audioCsdHash ?: "none"}) " +
                            "br=${src.averageBitrateBps / 1000}kbps size=${src.fileSizeBytes}B"
                    )
                }
                SessionLogger.log("Import", "初始导出模式=$mode, 初始片段数=${newSegments.size}, 总时长=${totalDurMs}ms")
                val importToast = buildString {
                    if (newSegments.size > 1) {
                        append("已导入 ${newSegments.size} 段视频")
                        if (mode == ExportMode.COMPATIBLE_TRANSCODE) {
                            append("（将自动走兼容硬件转码合并）")
                        }
                    }
                    if (unreadableCount > 0) {
                        if (isNotEmpty()) append("，")
                        append("跳过 $unreadableCount 个无法解析的文件")
                    }
                }.ifBlank { null }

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
                        showQuickSwitchBanner = false,
                        incompatibilityReports = emptyList(),
                        incompatibilityExtraNotes = emptyList(),
                        toastMessage = importToast
                    )
                }

                acceptedSources.forEach { src -> startKeyframeIndexing(src) }
                scheduleDraftSave()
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
     * 在现有工程末尾「+ 添加视频」：不再因为编码/分辨率/横竖屏/音频差异拦截，自动切换双引擎导出模式。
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
                var unreadableCount = 0

                for (uri in uris) {
                    val candInfo = runCatching { VideoMetadataReader.read(app, uri) }.getOrNull()
                    if (candInfo == null || candInfo.durationMs <= 0L) {
                        unreadableCount++
                        continue
                    }
                    newlyAcceptedSources.add(candInfo)
                    appendedSegments.add(createFullSegment(candInfo))
                }

                if (appendedSegments.isEmpty()) {
                    _uiState.update {
                        it.copy(
                            isLoadingVideo = false,
                            toastMessage = "未能解析所选视频文件"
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
                    val mode = VideoMetadataReader.evaluateExportMode(mergedSources, updatedSegments)
                    val modeHint = when (mode) {
                        ExportMode.COMPATIBLE_TRANSCODE -> "（已切换兼容硬件转码合并）"
                        ExportMode.LOSSLESS_VIDEO_AUDIO_UNIFIED -> "（视频无损，音频自动统一）"
                        ExportMode.LOSSLESS_DIRECT -> ""
                    }
                    val skipHint = if (unreadableCount > 0) "，跳过 $unreadableCount 个损坏文件" else ""
                    state.copy(
                        videoSources = mergedSources,
                        isLoadingVideo = false,
                        segments = updatedSegments,
                        selectedSegmentId = appendedSegments.first().id,
                        editedPositionMs = prevDuration,
                        undoStack = (state.undoStack + listOf(state.segments)).takeLast(30),
                        redoStack = emptyList(),
                        incompatibilityReports = emptyList(),
                        incompatibilityExtraNotes = emptyList(),
                        toastMessage = "已追加 ${appendedSegments.size} 段视频$modeHint$skipHint"
                    )
                }

                newlyAcceptedSources.forEach { src -> startKeyframeIndexing(src) }
                scheduleDraftSave()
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

    /**
     * 清空当前前台编辑器时间轴与预览状态，以便无缝切换下一个视频（完全不影响后台导出队列）。
     */
    fun resetEditorForNextVideo() {
        bannerAutoHideJob?.cancel()
        bannerAutoHideJob = null
        draftSaveJob?.cancel()
        draftSaveJob = null
        loadVideoJob?.cancel()
        thumbnailJobs.values.forEach { it.cancel() }
        thumbnailJobs.clear()
        keyframeJobs.values.forEach { it.cancel() }
        keyframeJobs.clear()
        currentProjectSessionId = projectSessionGenerator.getAndIncrement()

        viewModelScope.launch {
            EditorDraftStore.clearDraft(getApplication())
        }

        _uiState.update {
            it.copy(
                videoSources = emptyList(),
                isLoadingVideo = false,
                segments = emptyList(),
                selectedSegmentId = null,
                editedPositionMs = 0L,
                isPlaying = false,
                extraRotationDegrees = 0,
                cropRect = null,
                isCropMode = false,
                dpPerSecond = 24f,
                thumbnailsByUri = emptyMap(),
                keyframesByUri = emptyMap(),
                smartKeyframesByUri = emptyMap(),
                smartAnalyzingUris = emptySet(),
                smartAnalyzeProgressByUri = emptyMap(),
                coverSourceUri = null,
                coverKeyframeUs = null,
                coverPreviewBitmap = null,
                isCapturingCover = false,
                undoStack = emptyList(),
                redoStack = emptyList(),
                showQuickSwitchBanner = false,
                showSpecOutlierSheet = false,
                incompatibilityReports = emptyList(),
                incompatibilityExtraNotes = emptyList()
            )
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

    private fun startKeyframeIndexing(info: VideoInfo) {
        val uri = info.uri
        if (_uiState.value.keyframesByUri.containsKey(uri) || keyframeJobs.containsKey(uri)) return

        val sessionSnapshot = currentProjectSessionId
        _uiState.update { state ->
            if (state.videoSources.any { it.uri == uri }) {
                state.copy(
                    smartAnalyzingUris = state.smartAnalyzingUris + uri,
                    smartAnalyzeProgressByUri = state.smartAnalyzeProgressByUri + (uri to 0f)
                )
            } else {
                state
            }
        }
        val job = viewModelScope.launch(vmExceptionHandler) {
            try {
                // 导入后短暂错峰 180ms 让 ExoPlayer 优先完成首帧渲染
                delay(180L)
                val appCtx = getApplication<Application>()
                val indexData = KeyframeIndexCache.getOrBuildWithSizes(
                    context = appCtx,
                    uri = uri,
                    durationUs = info.durationMs * 1000L
                )
                val keyframes = indexData.syncUs
                if (currentProjectSessionId != sessionSnapshot || keyframes.isEmpty()) return@launch
                SessionLogger.log(
                    "Keyframe",
                    "包头扫描完成 name=${info.displayName} allSync=${keyframes.size} sizesValid=${indexData.sampleSizes.count { it > 0L }}"
                )
                _uiState.update { state ->
                    if (state.videoSources.any { it.uri == uri }) {
                        state.copy(keyframesByUri = state.keyframesByUri + (uri to keyframes))
                    } else {
                        state
                    }
                }

                // 全量执行 PySceneDetect AdaptiveDetector 场景检测 + 音频波形扫描（绝不跳帧抽样）
                delay(150L)
                if (currentProjectSessionId != sessionSnapshot) return@launch
                val lastMod = ThumbnailCacheManager.resolveLastModified(appCtx, uri)
                var lastUiPercent = -1
                val smartResult = SmartKeyframeAnalyzer.analyzeOrGet(
                    context = appCtx,
                    uri = uri,
                    fileSize = info.fileSizeBytes,
                    lastModified = lastMod,
                    allSyncUs = keyframes,
                    sampleSizes = indexData.sampleSizes,
                    isScrubbingFlow = _isScrubbing,
                    onProgress = { progress ->
                        val pct = (progress * 100f).toInt().coerceIn(0, 100)
                        if (pct != lastUiPercent && currentProjectSessionId == sessionSnapshot) {
                            lastUiPercent = pct
                            _uiState.update { st ->
                                if (uri in st.smartAnalyzingUris) {
                                    st.copy(smartAnalyzeProgressByUri = st.smartAnalyzeProgressByUri + (uri to progress))
                                } else {
                                    st
                                }
                            }
                        }
                    }
                )
                if (currentProjectSessionId != sessionSnapshot) return@launch
                SessionLogger.log(
                    "SceneAnalyze",
                    "场景分析完成 name=${info.displayName} all=${smartResult.allSyncUs.size} " +
                        "scenes=${smartResult.balancedSyncUs.size} majorCuts=${smartResult.compactSyncUs.size} " +
                        "waveformBins=${smartResult.audioWaveform.size}"
                )
                _uiState.update { state ->
                    if (state.videoSources.any { it.uri == uri }) {
                        state.copy(
                            smartKeyframesByUri = state.smartKeyframesByUri + (uri to smartResult),
                            smartAnalyzingUris = state.smartAnalyzingUris - uri,
                            smartAnalyzeProgressByUri = state.smartAnalyzeProgressByUri - uri
                        )
                    } else {
                        state.copy(
                            smartAnalyzingUris = state.smartAnalyzingUris - uri,
                            smartAnalyzeProgressByUri = state.smartAnalyzeProgressByUri - uri
                        )
                    }
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                CrashLogger.recordNonFatal("KeyframeIndex", t)
            } finally {
                keyframeJobs.remove(uri)
                _uiState.update { state ->
                    if (uri in state.smartAnalyzingUris || uri in state.smartAnalyzeProgressByUri) {
                        state.copy(
                            smartAnalyzingUris = state.smartAnalyzingUris - uri,
                            smartAnalyzeProgressByUri = state.smartAnalyzeProgressByUri - uri
                        )
                    } else {
                        state
                    }
                }
            }
        }
        keyframeJobs[uri] = job
    }

    fun cycleSmartKeyframeLevel() {
        val current = _uiState.value
        val next = current.smartKeyframeLevel.next()
        val previewState = current.copy(smartKeyframeLevel = next)
        val total = previewState.smartTotalKeyframeCount
        val filtered = previewState.smartFilteredKeyframeCount
        val countHint = when {
            previewState.isSmartAnalyzing -> "（场景分析 ${previewState.smartAnalyzeProgressPercent}%）"
            total > 0 && next != SmartKeyframeLevel.ALL -> "（识别 $filtered/$total 处转场）"
            total > 0 -> "（共 $total 个无损关键帧）"
            else -> ""
        }
        _uiState.update {
            it.copy(
                smartKeyframeLevel = next,
                toastMessage = when (next) {
                    SmartKeyframeLevel.BALANCED -> "智能场景$countHint"
                    SmartKeyframeLevel.COMPACT -> "仅大转场$countHint"
                    SmartKeyframeLevel.ALL -> "全部关键帧$countHint"
                }
            )
        }
    }

    fun toggleSnapToKeyframe() {
        val next = !_uiState.value.snapToKeyframeEnabled
        _uiState.update {
            it.copy(
                snapToKeyframeEnabled = next,
                toastMessage = if (next) "已开启分割自动吸附关键帧" else "已关闭分割自动吸附"
            )
        }
    }

    /**
     * 100% 严格按当前筛帧档位解析步进关键帧：
     * - 在均衡/精简模式下，只要该视频已完成筛帧分析，就严格使用 smartSyncUs（绝不误回退全量）；
     * - 仅在后台尚未分析完成时，临时使用全量 keyframesByUri 兜底。
     */
    private fun resolveStepKeyframes(state: MainUiState, uri: Uri): LongArray? {
        if (state.smartKeyframeLevel != SmartKeyframeLevel.ALL) {
            val smartRes = state.smartKeyframesByUri[uri]
            if (smartRes != null) {
                return smartRes.forLevel(state.smartKeyframeLevel)
            }
        }
        return state.keyframesByUri[uri]
    }

    /**
     * 借鉴 LosslessCut：按识别出的所有场景转场点一键自动分段（严格锁定无损关键帧 + 自动合并 < 0.5s 极短碎片 + 支持一键撤销）。
     */
    fun splitByDetectedScenes(): Long? {
        val state = _uiState.value
        if (state.segments.isEmpty()) return null

        if (!state.isSmartAnalysisReady) {
            _uiState.update {
                it.copy(toastMessage = "正在进行场景分析（${state.smartAnalyzeProgressPercent}%），请完成后再试")
            }
            return null
        }

        val effectiveLevel = if (state.smartKeyframeLevel == SmartKeyframeLevel.ALL) {
            SmartKeyframeLevel.BALANCED
        } else {
            state.smartKeyframeLevel
        }
        val minPieceUs = 500_000L // 自动合并 < 0.5s 的极短碎片

        val newSegments = mutableListOf<VideoSegment>()
        var totalCutsApplied = 0

        for (seg in state.segments) {
            val smartRes = state.smartKeyframesByUri[seg.sourceUri]
            if (smartRes == null) {
                newSegments.add(seg)
                continue
            }

            val segStartUs = seg.resolvedStartUs
            val segEndUs = seg.resolvedEndUs
            val cuts = smartRes.forLevel(effectiveLevel)
            val validCutPoints = mutableListOf<Long>()
            var lastEdgeUs = segStartUs

            for (cutUs in cuts) {
                if (cutUs - lastEdgeUs >= minPieceUs && segEndUs - cutUs >= minPieceUs) {
                    validCutPoints.add(cutUs)
                    lastEdgeUs = cutUs
                }
            }

            if (validCutPoints.isEmpty()) {
                newSegments.add(seg)
                continue
            }

            totalCutsApplied += validCutPoints.size
            var pieceStartUs = segStartUs
            for (cutUs in validCutPoints) {
                newSegments.add(
                    seg.copy(
                        id = segmentIdGenerator.getAndIncrement(),
                        startUs = pieceStartUs,
                        endUs = cutUs,
                        exactStartUs = pieceStartUs,
                        exactEndUs = cutUs
                    )
                )
                pieceStartUs = cutUs
            }
            newSegments.add(
                seg.copy(
                    id = segmentIdGenerator.getAndIncrement(),
                    startUs = pieceStartUs,
                    endUs = segEndUs,
                    exactStartUs = pieceStartUs,
                    exactEndUs = segEndUs
                )
            )
        }

        if (totalCutsApplied == 0) {
            _uiState.update { it.copy(toastMessage = "当前档位未识别出可切分的内部场景转场") }
            return null
        }

        val levelNote = if (state.smartKeyframeLevel == SmartKeyframeLevel.ALL) "（按智能场景档）" else ""
        _uiState.update {
            it.copy(
                segments = newSegments,
                selectedSegmentId = newSegments.first().id,
                editedPositionMs = 0L,
                isPlaying = false,
                undoStack = (it.undoStack + listOf(state.segments)).takeLast(30),
                redoStack = emptyList(),
                toastMessage = "已按场景自动切分为 ${newSegments.size} 段$levelNote（$totalCutsApplied 处转场，支持撤销）"
            )
        }
        scheduleDraftSave()
        CrashLogger.recordBreadcrumb("按场景自动分段 cuts=$totalCutsApplied segments=${newSegments.size}")
        SessionLogger.log("Edit", "按场景自动分段 level=$effectiveLevel cuts=$totalCutsApplied -> segments=${newSegments.size}")
        return 0L
    }

    /**
     * 一键剔除静止废段（严格对齐无损关键帧 + 完整支持撤销）：
     * - 按当前档位（均衡或精简；若当前为全部则自动按均衡）读取重点关键帧；
     * - 为每颗重点帧前后各扩展 1.0 秒安全缓冲并合并重叠区间；
     * - 仅剔除连续无任何重点帧且时长超过 3.0 秒的纯静止区间；
     * - 所有切点吸附至 allSyncUs 真实无损关键帧并写入 exactStartUs / exactEndUs，压入 undoStack。
     */
    fun removeStaticSegments(): Long? {
        val state = _uiState.value
        if (state.segments.isEmpty()) return null

        if (!state.isSmartAnalysisReady) {
            _uiState.update { it.copy(toastMessage = "正在分析关键帧，请稍候 1~2 秒再试") }
            return null
        }

        val effectiveLevel = if (state.smartKeyframeLevel == SmartKeyframeLevel.ALL) {
            SmartKeyframeLevel.BALANCED
        } else {
            state.smartKeyframeLevel
        }

        val padUs = 1_000_000L              // 重点帧前后各 1.0s 安全缓冲
        val minStaticGapUs = 3_000_000L     // 连续静止超过 3.0s 才切分剔除
        val minKeepSegmentUs = 200_000L     // 保留片段最短 200ms

        val newSegments = mutableListOf<VideoSegment>()
        var removedStaticCount = 0
        var totalSavedUs = 0L

        for (seg in state.segments) {
            val segStartUs = seg.resolvedStartUs
            val segEndUs = seg.resolvedEndUs
            val segDurUs = (segEndUs - segStartUs).coerceAtLeast(0L)
            if (segDurUs <= minStaticGapUs) {
                newSegments.add(seg)
                continue
            }

            val smartRes = state.smartKeyframesByUri[seg.sourceUri]
            val allSyncUs = state.keyframesByUri[seg.sourceUri]
            if (smartRes == null) {
                newSegments.add(seg)
                continue
            }

            val smartList = smartRes.forLevel(effectiveLevel)
            val rawIntervals = mutableListOf<LongArray>()
            for (kfUs in smartList) {
                if (kfUs in segStartUs..segEndUs) {
                    val s = (kfUs - padUs).coerceAtLeast(segStartUs)
                    val e = (kfUs + padUs).coerceAtMost(segEndUs)
                    if (e > s) {
                        rawIntervals.add(longArrayOf(s, e))
                    }
                }
            }

            // 该片段完全没有重点帧且时长 > 3s：整段视为静止废段
            if (rawIntervals.isEmpty()) {
                removedStaticCount++
                totalSavedUs += segDurUs
                continue
            }

            // 1. 合并重叠或静止间隔 <= 3.0s 的区间（仅剔除 > 3.0s 的连续纯静止区间）
            rawIntervals.sortBy { it[0] }
            val merged = mutableListOf<LongArray>()
            for (iv in rawIntervals) {
                if (merged.isEmpty()) {
                    merged.add(longArrayOf(iv[0], iv[1]))
                } else {
                    val last = merged.last()
                    if (iv[0] - last[1] <= minStaticGapUs) {
                        last[1] = maxOf(last[1], iv[1])
                    } else {
                        merged.add(longArrayOf(iv[0], iv[1]))
                    }
                }
            }

            // 首尾静止不足 3.0s 时向段边界扩展，避免切出无意义小碎边
            if (merged.first()[0] - segStartUs <= minStaticGapUs) {
                merged.first()[0] = segStartUs
            }
            if (segEndUs - merged.last()[1] <= minStaticGapUs) {
                merged.last()[1] = segEndUs
            }

            // 若合并后覆盖整段，说明本段无 >3s 静止区间
            if (merged.size == 1 && merged[0][0] <= segStartUs && merged[0][1] >= segEndUs) {
                newSegments.add(seg)
                continue
            }

            // 2. 严格对齐到 allSyncUs 真实无损关键帧
            val snappedIntervals = mutableListOf<LongArray>()
            for (iv in merged) {
                var sUs = iv[0]
                var eUs = iv[1]
                if (allSyncUs != null && allSyncUs.isNotEmpty()) {
                    if (sUs > segStartUs) {
                        val snappedStart = KeyframeIndexCache.findPreviousOrEqualSyncUs(allSyncUs, sUs)
                            ?: KeyframeIndexCache.findClosestSyncUs(allSyncUs, sUs)
                        if (snappedStart != null) {
                            sUs = snappedStart.coerceIn(segStartUs, segEndUs)
                        }
                    }
                    if (eUs < segEndUs) {
                        val snappedEnd = KeyframeIndexCache.findClosestSyncUs(allSyncUs, eUs)
                        if (snappedEnd != null) {
                            eUs = snappedEnd.coerceIn(segStartUs, segEndUs)
                        }
                    }
                }
                if (eUs - sUs >= minKeepSegmentUs) {
                    if (snappedIntervals.isNotEmpty() && sUs - snappedIntervals.last()[1] < 500_000L) {
                        snappedIntervals.last()[1] = maxOf(snappedIntervals.last()[1], eUs)
                    } else {
                        snappedIntervals.add(longArrayOf(sUs, eUs))
                    }
                }
            }

            if (snappedIntervals.isEmpty()) {
                removedStaticCount++
                totalSavedUs += segDurUs
                continue
            }

            // 统计本段剔除的静止区间数量与节省时长
            var prevEdge = segStartUs
            for (iv in snappedIntervals) {
                if (iv[0] - prevEdge > 500_000L) {
                    removedStaticCount++
                    totalSavedUs += (iv[0] - prevEdge)
                }
                prevEdge = iv[1]
            }
            if (segEndUs - prevEdge > 500_000L) {
                removedStaticCount++
                totalSavedUs += (segEndUs - prevEdge)
            }

            for (iv in snappedIntervals) {
                val startUs = iv[0].coerceAtLeast(0L)
                val endUs = iv[1].coerceAtLeast(startUs + minKeepSegmentUs)
                newSegments.add(
                    seg.copy(
                        id = segmentIdGenerator.getAndIncrement(),
                        startUs = startUs,
                        endUs = endUs,
                        exactStartUs = startUs,
                        exactEndUs = endUs
                    )
                )
            }
        }

        if (newSegments.isEmpty()) {
            _uiState.update {
                it.copy(toastMessage = "全片均为静止画面（无变化点），未执行自动剔除")
            }
            return null
        }

        if (removedStaticCount == 0 || totalSavedUs < 300_000L) {
            _uiState.update {
                it.copy(toastMessage = "未检测到超过 3 秒的连续静止废段")
            }
            return null
        }

        val savedSec = totalSavedUs / 1_000_000.0
        val savedText = if (savedSec >= 60.0) {
            val mins = (savedSec / 60.0).toInt()
            val secs = (savedSec % 60.0).toInt()
            "${mins}分${secs}秒"
        } else {
            String.format(Locale.US, "%.1f 秒", savedSec)
        }
        val levelNote = if (state.smartKeyframeLevel == SmartKeyframeLevel.ALL) "（按均衡档）" else ""

        _uiState.update {
            it.copy(
                segments = newSegments,
                selectedSegmentId = newSegments.first().id,
                editedPositionMs = 0L,
                isPlaying = false,
                undoStack = (it.undoStack + listOf(state.segments)).takeLast(30),
                redoStack = emptyList(),
                toastMessage = "已自动剔除 $removedStaticCount 段静止画面$levelNote（共省去 $savedText），可随时撤销"
            )
        }
        scheduleDraftSave()
        CrashLogger.recordBreadcrumb("一键剔除静止废段 removed=$removedStaticCount saved=${savedText}")
        SessionLogger.log("Edit", "一键剔除静止废段 level=$effectiveLevel removed=$removedStaticCount saved=$savedText -> segments=${newSegments.size}")
        return 0L
    }

    /**
     * 「上一关键帧」步进微调（开启智能筛帧时在 smartSyncUs 重点帧中二分跳转；向上取整 +1ms 零偏差定位）。
     */
    fun stepToPreviousKeyframe(currentEditedMs: Long): Long? {
        val state = _uiState.value
        val mapping = state.mapEditedToSource(currentEditedMs) ?: return null
        val seg = mapping.segment
        val keyframes = resolveStepKeyframes(state, seg.sourceUri)

        if (keyframes != null && keyframes.isNotEmpty()) {
            val currentSourceUs = mapping.sourcePosMs * 1000L
            val prevKfUs = KeyframeIndexCache.findStrictlyPreviousSyncUs(keyframes, currentSourceUs)
            if (prevKfUs != null && prevKfUs >= seg.resolvedStartUs) {
                val relMs = KeyframeIndexCache.syncUsToPreviewMs(
                    syncUs = prevKfUs - seg.resolvedStartUs,
                    minMs = 0L,
                    maxMs = seg.durationMs
                )
                return (mapping.editedStartMs + relMs).coerceIn(0L, state.editedDurationMs)
            }
        }

        // 若当前不在本段开头，先吸附至本段开头
        if (mapping.offsetInSegmentMs > 40L) {
            return mapping.editedStartMs
        }

        // 已在本段开头：平滑切到上一段的最后一个有效关键帧
        if (mapping.segmentIndex > 0) {
            val prevIdx = mapping.segmentIndex - 1
            val prevSeg = state.segments[prevIdx]
            var prevEditedStart = 0L
            for (i in 0 until prevIdx) prevEditedStart += state.segments[i].durationMs
            val prevKeyframes = resolveStepKeyframes(state, prevSeg.sourceUri)
            if (prevKeyframes != null && prevKeyframes.isNotEmpty()) {
                val lastKfInPrev = KeyframeIndexCache.findStrictlyPreviousSyncUs(
                    prevKeyframes,
                    prevSeg.resolvedEndUs
                )
                if (lastKfInPrev != null && lastKfInPrev >= prevSeg.resolvedStartUs) {
                    val relMs = KeyframeIndexCache.syncUsToPreviewMs(
                        syncUs = lastKfInPrev - prevSeg.resolvedStartUs,
                        minMs = 0L,
                        maxMs = prevSeg.durationMs
                    )
                    return (prevEditedStart + relMs).coerceIn(0L, state.editedDurationMs)
                }
            }
            return prevEditedStart
        }

        return 0L
    }

    /**
     * 「下一关键帧」步进微调（开启智能筛帧时在 smartSyncUs 重点帧中二分跳转；向上取整 +1ms 零偏差定位）。
     */
    fun stepToNextKeyframe(currentEditedMs: Long): Long? {
        val state = _uiState.value
        val mapping = state.mapEditedToSource(currentEditedMs) ?: return null
        val seg = mapping.segment
        val keyframes = resolveStepKeyframes(state, seg.sourceUri)

        if (keyframes != null && keyframes.isNotEmpty()) {
            val currentSourceUs = mapping.sourcePosMs * 1000L
            val nextKfUs = KeyframeIndexCache.findStrictlyNextSyncUs(keyframes, currentSourceUs)
            if (nextKfUs != null && nextKfUs < seg.resolvedEndUs) {
                val relMs = KeyframeIndexCache.syncUsToPreviewMs(
                    syncUs = nextKfUs - seg.resolvedStartUs,
                    minMs = 0L,
                    maxMs = seg.durationMs
                )
                return (mapping.editedStartMs + relMs).coerceIn(0L, state.editedDurationMs)
            }
        }

        // 跨越至下一段的第一个有效关键帧（或下一段起点）
        if (mapping.segmentIndex < state.segments.lastIndex) {
            val nextIdx = mapping.segmentIndex + 1
            val nextSeg = state.segments[nextIdx]
            val nextEditedStart = mapping.editedEndMs
            val nextKeyframes = resolveStepKeyframes(state, nextSeg.sourceUri)
            if (nextKeyframes != null && nextKeyframes.isNotEmpty()) {
                val firstKfInNext = KeyframeIndexCache.findStrictlyNextSyncUs(
                    nextKeyframes,
                    nextSeg.resolvedStartUs - 1_000L,
                    toleranceUs = 0L
                )
                if (firstKfInNext != null && firstKfInNext < nextSeg.resolvedEndUs) {
                    val relMs = KeyframeIndexCache.syncUsToPreviewMs(
                        syncUs = firstKfInNext - nextSeg.resolvedStartUs,
                        minMs = 0L,
                        maxMs = nextSeg.durationMs
                    )
                    return (nextEditedStart + relMs).coerceIn(0L, state.editedDurationMs)
                }
            }
            return nextEditedStart.coerceIn(0L, state.editedDurationMs)
        }

        return state.editedDurationMs
    }

    fun setDpPerSecond(newDpPerSecond: Float) {
        val clamped = newDpPerSecond.coerceIn(1.5f, 115f)
        _uiState.update { state ->
            if (kotlin.math.abs(state.dpPerSecond - clamped) < 0.05f) state
            else state.copy(dpPerSecond = clamped)
        }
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
        _uiState.update {
            val next = !it.isMuted
            it.copy(
                isMuted = next,
                toastMessage = if (next) "已开启静音（导出时将无损去除音轨）" else "已恢复原声导出"
            )
        }
    }

    fun rotateVideoClockwise90() {
        _uiState.update { state ->
            val nextRot = (state.extraRotationDegrees + 90) % 360
            state.copy(
                extraRotationDegrees = nextRot,
                toastMessage = if (nextRot == 0) "已恢复原始方向" else "已无损旋转 +${nextRot}°（导出零重编码）"
            )
        }
    }

    fun enterCropMode() {
        _uiState.update { state ->
            if (state.primaryVideoInfo == null) return@update state
            state.copy(isCropMode = true, isPlaying = false)
        }
    }

    fun exitCropMode() {
        _uiState.update { it.copy(isCropMode = false) }
    }

    fun updateCropRect(rect: NormalizedCropRect?) {
        val cleaned = rect?.sanitized()?.takeUnless { it.isFullFrame }
        _uiState.update { it.copy(cropRect = cleaned) }
        scheduleDraftSave()
    }

    fun applyCropPreset(preset: CropAspectPreset) {
        val state = _uiState.value
        val (srcW, srcH) = state.rotatedSourceResolution
        val nextRect = if (preset.ratio != null) {
            NormalizedCropRect.centeredForAspect(srcW, srcH, preset.ratio)
                .takeUnless { it.isFullFrame }
        } else {
            state.cropRect
        }
        val outRes = nextRect?.computeEvenOutputSize(srcW, srcH)
        _uiState.update {
            it.copy(
                cropRect = nextRect,
                toastMessage = if (outRes != null) {
                    "已锁定 ${preset.label}（${srcW}×${srcH} → ${outRes.first}×${outRes.second}）"
                } else {
                    "已切换至${preset.label}裁剪"
                }
            )
        }
        scheduleDraftSave()
        SessionLogger.log("Crop", "应用预设 preset=${preset.label} rect=$nextRect out=$outRes")
    }

    fun resetCrop(exitAfter: Boolean = false) {
        _uiState.update {
            it.copy(
                cropRect = null,
                isCropMode = if (exitAfter) false else it.isCropMode,
                toastMessage = "已重置画面裁剪（恢复无损直拷模式）"
            )
        }
        scheduleDraftSave()
        SessionLogger.log("Crop", "重置画面裁剪")
    }

    fun autoDetectCropBlackBars(currentEditedMs: Long) {
        val state = _uiState.value
        if (state.isAutoDetectingCrop) return
        val mapping = state.mapEditedToSource(currentEditedMs) ?: return
        val seg = mapping.segment
        val segStartUs = seg.resolvedStartUs
        val segEndUs = seg.resolvedEndUs
        val segDurUs = (segEndUs - segStartUs).coerceAtLeast(1L)
        val curUs = (mapping.sourcePosMs * 1000L).coerceIn(segStartUs, segEndUs)
        val sampleTimes = listOf(
            curUs,
            segStartUs + (segDurUs * 25L) / 100L,
            segStartUs + (segDurUs * 75L) / 100L
        )
        val extraRot = state.extraRotationDegrees
        val (srcW, srcH) = state.rotatedSourceResolution

        _uiState.update { it.copy(isAutoDetectingCrop = true) }
        viewModelScope.launch(vmExceptionHandler) {
            try {
                val detected = AutoCropDetector.detectContentRect(
                    context = getApplication(),
                    sourceUri = seg.sourceUri,
                    sampleTimesUs = sampleTimes,
                    extraRotationDegrees = extraRot
                )
                if (detected != null && !detected.isFullFrame) {
                    val (outW, outH) = detected.computeEvenOutputSize(srcW, srcH)
                    _uiState.update {
                        it.copy(
                            cropRect = detected,
                            isAutoDetectingCrop = false,
                            toastMessage = "已自动去黑边（${srcW}×${srcH} → ${outW}×${outH}）"
                        )
                    }
                    scheduleDraftSave()
                    SessionLogger.log("Crop", "自动去黑边命中 rect=$detected out=${outW}x${outH}")
                } else {
                    SessionLogger.log("Crop", "自动去黑边未检测到明显边框")
                    _uiState.update {
                        it.copy(
                            isAutoDetectingCrop = false,
                            toastMessage = "未检测到明显纯黑边框，请手动拖拽或选 9:16 预设"
                        )
                    }
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                CrashLogger.recordNonFatal("AutoCrop", t)
                _uiState.update {
                    it.copy(
                        isAutoDetectingCrop = false,
                        toastMessage = "自动去黑边分析失败，请手动调整裁剪框"
                    )
                }
            }
        }
    }

    fun captureOriginalFrameSnapshot(currentEditedMs: Long) {
        val state = _uiState.value
        if (state.isCapturingSnapshot) return
        val mapping = state.mapEditedToSource(currentEditedMs) ?: return
        viewModelScope.launch {
            _uiState.update { it.copy(isCapturingSnapshot = true) }
            try {
                val (_, displayPath) = MediaStoreExporter.saveCurrentFrameSnapshot(
                    context = getApplication(),
                    sourceUri = mapping.segment.sourceUri,
                    sourceName = mapping.segment.sourceName,
                    sourcePosUs = mapping.sourcePosMs * 1000L,
                    extraRotationDegrees = state.extraRotationDegrees
                )
                _uiState.update {
                    it.copy(
                        isCapturingSnapshot = false,
                        toastMessage = "原画截图已保存：$displayPath"
                    )
                }
            } catch (e: Exception) {
                _uiState.update {
                    it.copy(
                        isCapturingSnapshot = false,
                        toastMessage = "截图失败：${e.localizedMessage ?: "未知错误"}"
                    )
                }
            }
        }
    }

    fun enqueueAudioOnlyExport() {
        val state = _uiState.value
        val primaryInfo = state.primaryVideoInfo ?: return
        if (state.segments.isEmpty()) return

        val app = getApplication<Application>()
        val estAudioBytes = ((state.editedDurationMs / 1000L) * 16_384L).coerceAtLeast(256L * 1024L)
        val precheck = DeviceHealthMonitor.checkStorageBeforeEnqueue(
            context = app,
            newEstimatedBytes = estAudioBytes,
            activePendingEstimatedBytes = ExportQueueManager.getActivePendingEstimatedBytes(),
            requiresCacheStaging = true
        )
        if (!precheck.passed) {
            _uiState.update { it.copy(storagePrecheckAlert = precheck) }
            return
        }

        ExportQueueManager.enqueue(
            context = app,
            primaryVideoInfo = primaryInfo,
            totalOriginalSizeBytes = state.totalOriginalSizeBytes,
            segments = state.segments,
            coverSourceUri = null,
            coverKeyframeUs = null,
            exportMode = ExportMode.LOSSLESS_DIRECT,
            exportAction = ExportAction.AUDIO_ONLY_M4A
        )

        bannerAutoHideJob?.cancel()
        _uiState.update {
            it.copy(
                showQuickSwitchBanner = true,
                toastMessage = "已提交无损纯音频提取（.m4a）至后台队列"
            )
        }
        bannerAutoHideJob = viewModelScope.launch {
            delay(5_000L)
            _uiState.update { it.copy(showQuickSwitchBanner = false) }
        }
    }

    fun enqueueSeparateSegmentsExport() {
        val state = _uiState.value
        if (state.segments.size < 2) {
            enqueueCurrentExport()
            return
        }

        val app = getApplication<Application>()
        val precheck = DeviceHealthMonitor.checkStorageBeforeEnqueue(
            context = app,
            newEstimatedBytes = state.estimatedOutputBytes,
            activePendingEstimatedBytes = ExportQueueManager.getActivePendingEstimatedBytes(),
            requiresCacheStaging = ExportQueueManager.hasActiveTranscodeTasks()
        )
        if (!precheck.passed) {
            _uiState.update { it.copy(storagePrecheckAlert = precheck) }
            return
        }

        val sourceByUri = state.videoSources.associateBy { it.uri }
        var submitted = 0
        state.segments.forEachIndexed { idx, seg ->
            val info = sourceByUri[seg.sourceUri] ?: state.primaryVideoInfo ?: return@forEachIndexed
            ExportQueueManager.enqueue(
                context = app,
                primaryVideoInfo = info,
                totalOriginalSizeBytes = info.fileSizeBytes,
                segments = listOf(seg),
                coverSourceUri = null,
                coverKeyframeUs = null,
                exportMode = ExportMode.LOSSLESS_DIRECT,
                muteAudio = state.isMuted,
                extraRotationDegrees = state.extraRotationDegrees,
                cropRect = state.cropRect,
                exportAction = ExportAction.VIDEO_MP4,
                customFileSuffix = "_第${idx + 1}段",
                customTitlePrefix = "独立导出 #${idx + 1}"
            )
            submitted++
        }

        bannerAutoHideJob?.cancel()
        _uiState.update {
            it.copy(
                showQuickSwitchBanner = submitted > 0,
                toastMessage = "已将 $submitted 个片段分别作为独立无损任务加入队列"
            )
        }
        bannerAutoHideJob = viewModelScope.launch {
            delay(5_000L)
            _uiState.update { it.copy(showQuickSwitchBanner = false) }
        }
    }

    fun selectSegment(segmentId: Long): Pair<Int, Long>? {
        val state = _uiState.value
        val idx = state.segments.indexOfFirst { it.id == segmentId }
        if (idx < 0) return null

        var segEditedStart = 0L
        for (i in 0 until idx) {
            segEditedStart += state.segments[i].durationMs
        }
        val seg = state.segments[idx]
        state.videoSources.firstOrNull { it.uri == seg.sourceUri }?.let { startKeyframeIndexing(it) }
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
        scheduleDraftSave()
        return (idx - 1) to 0L
    }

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
        scheduleDraftSave()
        return (idx + 1) to 0L
    }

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
        scheduleDraftSave()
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
     * 在当前播放头位置分割片段：
     * - 当「吸附关键帧」开启且为无损直拷模式时，从完整 allSyncUs 中吸附至最近真实关键帧，
     *   写入 exactStartUs/exactEndUs 并返回吸附后的预览时间（供 MainScreen 对齐画面与触感反馈）。
     */
    fun splitAtPlayhead(): Long? {
        val state = _uiState.value
        val mapping = state.mapEditedToSource(state.editedPositionMs) ?: return null
        val target = mapping.segment
        val rawSplitUs = target.resolvedStartUs + mapping.offsetInSegmentMs * 1000L

        val shouldSnap = state.snapToKeyframeEnabled && state.exportMode != ExportMode.COMPATIBLE_TRANSCODE
        val allKeyframes = if (shouldSnap) state.keyframesByUri[target.sourceUri] else null
        val snappedSyncUs = if (allKeyframes != null && allKeyframes.isNotEmpty()) {
            KeyframeIndexCache.findClosestSyncUs(allKeyframes, rawSplitUs)
        } else {
            null
        }

        val useSnapped = snappedSyncUs != null &&
            (snappedSyncUs - target.resolvedStartUs >= 150_000L) &&
            (target.resolvedEndUs - snappedSyncUs >= 150_000L)
        val splitUs = if (useSnapped) snappedSyncUs!! else rawSplitUs

        if (splitUs - target.resolvedStartUs < 150_000L || target.resolvedEndUs - splitUs < 150_000L) {
            _uiState.update { it.copy(toastMessage = "指针太靠近片段边缘，请移动后再分割") }
            return null
        }

        val leftSeg = target.copy(
            id = segmentIdGenerator.getAndIncrement(),
            endUs = splitUs,
            exactEndUs = if (useSnapped) splitUs else null
        )
        val rightSeg = target.copy(
            id = segmentIdGenerator.getAndIncrement(),
            startUs = splitUs,
            exactStartUs = if (useSnapped) splitUs else null
        )

        val newSegments = state.segments.toMutableList().apply {
            removeAt(mapping.segmentIndex)
            add(mapping.segmentIndex, rightSeg)
            add(mapping.segmentIndex, leftSeg)
        }

        val alignedEditedMs = if (useSnapped) {
            val relMs = KeyframeIndexCache.syncUsToPreviewMs(
                syncUs = splitUs - target.resolvedStartUs,
                minMs = 0L,
                maxMs = target.durationMs
            )
            (mapping.editedStartMs + relMs).coerceIn(0L, state.editedDurationMs)
        } else {
            state.editedPositionMs
        }

        val toast = if (useSnapped) {
            "已吸附关键帧分割（共 ${newSegments.size} 段）"
        } else {
            "已分割，当前共 ${newSegments.size} 段"
        }

        _uiState.update {
            it.copy(
                segments = newSegments,
                selectedSegmentId = rightSeg.id,
                editedPositionMs = alignedEditedMs,
                undoStack = (it.undoStack + listOf(state.segments)).takeLast(30),
                redoStack = emptyList(),
                toastMessage = toast
            )
        }
        scheduleDraftSave()
        SessionLogger.log(
            "Edit",
            "分割片段 rawUs=$rawSplitUs splitUs=$splitUs snapped=$useSnapped -> segments=${newSegments.size}"
        )
        return if (useSnapped) alignedEditedMs else null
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
        scheduleDraftSave()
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
        scheduleDraftSave()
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
        scheduleDraftSave()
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
                scheduleDraftSave()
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
        scheduleDraftSave()
    }

    /**
     * 500ms 防抖自动保存剪辑草稿到 filesDir/editor_draft.json（防后台被杀白剪）。
     */
    private fun scheduleDraftSave() {
        draftSaveJob?.cancel()
        draftSaveJob = viewModelScope.launch {
            delay(500L)
            persistCurrentDraft()
        }
    }

    /**
     * 切后台（ON_STOP）时立即刷盘保存草稿。
     */
    fun flushDraftImmediately() {
        draftSaveJob?.cancel()
        draftSaveJob = null
        val state = _uiState.value
        if (state.segments.isEmpty()) return
        viewModelScope.launch {
            persistCurrentDraft()
        }
    }

    private suspend fun persistCurrentDraft() {
        val state = _uiState.value
        if (state.segments.isEmpty()) return
        EditorDraftStore.saveDraft(
            context = getApplication(),
            segments = state.segments,
            coverSourceUri = state.coverSourceUri,
            coverKeyframeUs = state.coverKeyframeUs,
            editedPositionMs = state.editedPositionMs,
            cropRect = state.cropRect
        )
    }

    /**
     * 恢复冷启动检测到的未完成剪辑草稿。
     */
    fun restorePendingDraft() {
        val draft = _uiState.value.pendingDraft ?: return
        bannerAutoHideJob?.cancel()
        loadVideoJob?.cancel()
        thumbnailJobs.values.forEach { it.cancel() }
        thumbnailJobs.clear()
        keyframeJobs.values.forEach { it.cancel() }
        keyframeJobs.clear()
        currentProjectSessionId = projectSessionGenerator.getAndIncrement()

        val totalDurMs = draft.segments.sumOf { it.durationMs }
        val initialZoom = when {
            totalDurMs >= 15 * 60_000L -> 8f
            totalDurMs >= 5 * 60_000L -> 14f
            else -> 24f
        }
        val dropNote = if (draft.droppedMissingCount > 0) {
            "（已自动跳过 ${draft.droppedMissingCount} 个失效源片段）"
        } else {
            ""
        }

        _uiState.update {
            it.copy(
                videoSources = draft.sources,
                cropRect = draft.cropRect,
                isCropMode = false,
                isLoadingVideo = false,
                segments = draft.segments,
                selectedSegmentId = draft.segments.firstOrNull()?.id,
                editedPositionMs = draft.editedPositionMs,
                isPlaying = false,
                dpPerSecond = initialZoom,
                thumbnailsByUri = emptyMap(),
                coverSourceUri = draft.coverSourceUri,
                coverKeyframeUs = draft.coverKeyframeUs,
                coverPreviewBitmap = null,
                isCapturingCover = false,
                undoStack = emptyList(),
                redoStack = emptyList(),
                pendingDraft = null,
                toastMessage = "已恢复上次未完成的 ${draft.segments.size} 段剪辑$dropNote"
            )
        }

        draft.sources.forEach { src -> startKeyframeIndexing(src) }
        if (draft.coverSourceUri != null && draft.coverKeyframeUs != null) {
            viewModelScope.launch {
                val bmp = VideoThumbnailExtractor.extractSingleFrame(
                    getApplication(),
                    draft.coverSourceUri,
                    draft.coverKeyframeUs
                )
                if (bmp != null) {
                    _uiState.update { state ->
                        if (state.coverSourceUri == draft.coverSourceUri) {
                            state.copy(coverPreviewBitmap = bmp.asImageBitmap())
                        } else {
                            state
                        }
                    }
                }
            }
        }
    }

    fun discardPendingDraft() {
        _uiState.update { it.copy(pendingDraft = null) }
        viewModelScope.launch {
            EditorDraftStore.clearDraft(getApplication())
        }
    }

    fun openSpecOutlierSheet() {
        _uiState.update { it.copy(showSpecOutlierSheet = true) }
    }

    fun closeSpecOutlierSheet() {
        _uiState.update { it.copy(showSpecOutlierSheet = false) }
    }

    /**
     * 一键移出所有异类片段，仅保留主力规格组，并记入撤销栈支持一键撤销，自动切回「极速无损直拷」。
     */
    fun removeOutlierSegments() {
        val state = _uiState.value
        val analysis = state.specAnalysis
        val primaryGroup = analysis.primaryGroup ?: return
        if (!analysis.hasOutliers || primaryGroup.segments.isEmpty()) {
            _uiState.update { it.copy(showSpecOutlierSheet = false) }
            return
        }

        val removedCount = analysis.outlierSegmentCount
        val keptSegments = primaryGroup.segments
        val newTotalDur = keptSegments.sumOf { it.durationMs }
        val clampedPos = state.editedPositionMs.coerceIn(0L, newTotalDur)
        val activeUris = keptSegments.map { it.sourceUri }.toSet()

        _uiState.update {
            val keepCover = it.coverSourceUri == null || it.coverSourceUri in activeUris
            it.copy(
                segments = keptSegments,
                selectedSegmentId = keptSegments.firstOrNull()?.id,
                editedPositionMs = clampedPos,
                coverSourceUri = if (keepCover) it.coverSourceUri else null,
                coverKeyframeUs = if (keepCover) it.coverKeyframeUs else null,
                coverPreviewBitmap = if (keepCover) it.coverPreviewBitmap else null,
                undoStack = (it.undoStack + listOf(state.segments)).takeLast(30),
                redoStack = emptyList(),
                showSpecOutlierSheet = false,
                toastMessage = "已移出 $removedCount 个异类片段，切换为极速无损直拷（支持撤销）"
            )
        }
        scheduleDraftSave()
    }

    /**
     * 按规格自动拆分为多个独立的纯无损导出任务，一次性提交至 ExportQueueManager（附带 _1080p_H264 等后缀）。
     */
    fun enqueueSplitBySpecTasks() {
        val state = _uiState.value
        val analysis = state.specAnalysis
        if (analysis.groups.size <= 1) {
            closeSpecOutlierSheet()
            enqueueCurrentExport()
            return
        }

        val app = getApplication<Application>()
        val totalNewEstimatedBytes = analysis.groups.sumOf { group ->
            group.segments.sumOf { it.estimatedBytes }
        }
        val precheck = DeviceHealthMonitor.checkStorageBeforeEnqueue(
            context = app,
            newEstimatedBytes = totalNewEstimatedBytes,
            activePendingEstimatedBytes = ExportQueueManager.getActivePendingEstimatedBytes(),
            requiresCacheStaging = ExportQueueManager.hasActiveTranscodeTasks()
        )
        if (!precheck.passed) {
            _uiState.update {
                it.copy(
                    showSpecOutlierSheet = false,
                    storagePrecheckAlert = precheck
                )
            }
            return
        }

        val sourceByUri = state.videoSources.associateBy { it.uri }
        var submittedCount = 0
        for (group in analysis.groups) {
            val groupSegs = group.segments
            if (groupSegs.isEmpty()) continue
            val groupUris = groupSegs.map { it.sourceUri }.distinct()
            val groupPrimary = sourceByUri[groupUris.first()] ?: state.primaryVideoInfo ?: continue
            val groupOrigBytes = groupUris.sumOf { uri -> sourceByUri[uri]?.fileSizeBytes ?: 0L }
            val groupMode = VideoMetadataReader.evaluateExportMode(state.videoSources, groupSegs)
            val groupCoverUri = state.coverSourceUri?.takeIf { it in groupUris }
            val groupCoverUs = if (groupCoverUri != null) state.coverKeyframeUs else null

            ExportQueueManager.enqueue(
                context = app,
                primaryVideoInfo = groupPrimary,
                totalOriginalSizeBytes = groupOrigBytes,
                segments = groupSegs,
                coverSourceUri = groupCoverUri,
                coverKeyframeUs = groupCoverUs,
                exportMode = groupMode,
                muteAudio = state.isMuted,
                extraRotationDegrees = state.extraRotationDegrees,
                cropRect = state.cropRect,
                customFileSuffix = group.specKey.fileNameSuffix,
                customTitlePrefix = "无损拆分(${group.specKey.resolutionTag} ${group.specKey.codecShortName})"
            )
            submittedCount++
        }

        bannerAutoHideJob?.cancel()
        _uiState.update {
            it.copy(
                showSpecOutlierSheet = false,
                showQuickSwitchBanner = submittedCount > 0,
                toastMessage = "已按规格拆分为 $submittedCount 个纯无损导出任务入队"
            )
        }
        bannerAutoHideJob = viewModelScope.launch {
            delay(5_000L)
            _uiState.update { it.copy(showQuickSwitchBanner = false) }
        }
    }

    /**
     * 非阻塞提交导出任务：先执行存储空间双份预检，通过后深拷贝快照入队并展示 5 秒快捷切视频浮条。
     */
    fun enqueueCurrentExport() {
        val state = _uiState.value
        val primaryInfo = state.primaryVideoInfo ?: return
        if (state.segments.isEmpty()) {
            _uiState.update { it.copy(toastMessage = "没有可导出的视频片段") }
            return
        }

        val app = getApplication<Application>()
        val requiresCacheStaging = state.exportMode == ExportMode.COMPATIBLE_TRANSCODE ||
            ExportQueueManager.hasActiveTranscodeTasks()
        val precheck = DeviceHealthMonitor.checkStorageBeforeEnqueue(
            context = app,
            newEstimatedBytes = state.estimatedOutputBytes,
            activePendingEstimatedBytes = ExportQueueManager.getActivePendingEstimatedBytes(),
            requiresCacheStaging = requiresCacheStaging
        )
        if (!precheck.passed) {
            _uiState.update { it.copy(storagePrecheckAlert = precheck) }
            return
        }

        ExportQueueManager.enqueue(
            context = app,
            primaryVideoInfo = primaryInfo,
            totalOriginalSizeBytes = state.totalOriginalSizeBytes,
            segments = state.segments,
            coverSourceUri = state.coverSourceUri,
            coverKeyframeUs = state.coverKeyframeUs,
            exportMode = state.exportMode,
            muteAudio = state.isMuted,
            extraRotationDegrees = state.extraRotationDegrees,
            cropRect = state.cropRect
        )

        bannerAutoHideJob?.cancel()
        val cropToast = if (state.hasActiveCrop) {
            val outRes = state.croppedOutputResolution
            if (outRes != null) {
                "含画面裁剪（${outRes.first}×${outRes.second}），已自动使用硬件高质量重编码导出"
            } else {
                "含画面裁剪，已自动使用硬件高质量重编码导出"
            }
        } else {
            null
        }
        _uiState.update {
            it.copy(
                showQuickSwitchBanner = true,
                toastMessage = cropToast ?: it.toastMessage
            )
        }
        bannerAutoHideJob = viewModelScope.launch {
            delay(5_000L)
            _uiState.update { it.copy(showQuickSwitchBanner = false) }
        }
    }

    fun dismissStoragePrecheckDialog() {
        _uiState.update { it.copy(storagePrecheckAlert = null) }
    }

    fun resumeQueueFromThermalPause() {
        ExportQueueManager.resumeFromThermalPause()
        _uiState.update { it.copy(toastMessage = "已手动恢复导出队列") }
    }

    fun markTaskSourcesCleaned(taskId: String) {
        ExportQueueManager.markSourcesCleaned(taskId)
    }

    /**
     * 源视频确认移入回收站/删除成功后的联动处理：
     * 1. 批量标记对应任务 sourceCleaned = true；
     * 2. 若被清理的源视频仍在当前前台编辑器时间轴中，立即移除对应片段与源视频并同步更新/清理草稿，防止播放器读取已删文件报错或黑屏。
     */
    fun onSourceVideosCleaned(taskIds: Collection<String>, cleanedUris: Set<Uri>) {
        ExportQueueManager.markTasksSourcesCleaned(taskIds)
        synchronized(deferredAutoCleanTaskIds) {
            deferredAutoCleanTaskIds.removeAll(taskIds.toSet())
        }
        if (cleanedUris.isEmpty()) return

        val state = _uiState.value
        val hasAffectedSource = state.videoSources.any { it.uri in cleanedUris } ||
            state.segments.any { it.sourceUri in cleanedUris }
        if (!hasAffectedSource) return

        // 取消受影响源视频的缩略图与关键帧后台任务
        cleanedUris.forEach { uri ->
            thumbnailJobs.remove(uri)?.cancel()
            keyframeJobs.remove(uri)?.cancel()
        }

        val remainingSources = state.videoSources.filterNot { it.uri in cleanedUris }
        val remainingSegments = state.segments.filterNot { it.sourceUri in cleanedUris }

        if (remainingSegments.isEmpty()) {
            draftSaveJob?.cancel()
            draftSaveJob = null
            _uiState.update {
                it.copy(
                    videoSources = emptyList(),
                    segments = emptyList(),
                    selectedSegmentId = null,
                    editedPositionMs = 0L,
                    isPlaying = false,
                    extraRotationDegrees = 0,
                    cropRect = null,
                    isCropMode = false,
                    thumbnailsByUri = emptyMap(),
                    keyframesByUri = emptyMap(),
                    smartKeyframesByUri = emptyMap(),
                    smartAnalyzingUris = emptySet(),
                    smartAnalyzeProgressByUri = emptyMap(),
                    coverSourceUri = null,
                    coverKeyframeUs = null,
                    coverPreviewBitmap = null,
                    undoStack = emptyList(),
                    redoStack = emptyList(),
                    showSpecOutlierSheet = false
                )
            }
            val app = getApplication<Application>()
            viewModelScope.launch(Dispatchers.IO) {
                EditorDraftStore.clearDraftSync(app)
            }
        } else {
            val newSelectedId = state.selectedSegmentId
                ?.takeIf { selId -> remainingSegments.any { it.id == selId } }
                ?: remainingSegments.first().id
            val newTotalDurMs = remainingSegments.sumOf { it.durationMs }
            val newEditedPos = state.editedPositionMs.coerceIn(0L, newTotalDurMs)
            val coverInvalidated = state.coverSourceUri != null && state.coverSourceUri in cleanedUris

            _uiState.update {
                it.copy(
                    videoSources = remainingSources,
                    segments = remainingSegments,
                    selectedSegmentId = newSelectedId,
                    editedPositionMs = newEditedPos,
                    isPlaying = false,
                    thumbnailsByUri = it.thumbnailsByUri - cleanedUris,
                    keyframesByUri = it.keyframesByUri - cleanedUris,
                    smartKeyframesByUri = it.smartKeyframesByUri - cleanedUris,
                    smartAnalyzingUris = it.smartAnalyzingUris - cleanedUris,
                    smartAnalyzeProgressByUri = it.smartAnalyzeProgressByUri - cleanedUris,
                    coverSourceUri = if (coverInvalidated) null else it.coverSourceUri,
                    coverKeyframeUs = if (coverInvalidated) null else it.coverKeyframeUs,
                    coverPreviewBitmap = if (coverInvalidated) null else it.coverPreviewBitmap,
                    undoStack = emptyList(),
                    redoStack = emptyList()
                )
            }
            scheduleDraftSave()
        }
    }

    /**
     * 更新 App 前后台状态：切回前台（ON_RESUME）时自动汇总并触发后台已导完任务的合并清理请求。
     */
    fun setAppForegroundState(inForeground: Boolean) {
        isAppInForeground = inForeground
        if (inForeground && AppPreferences.isAutoCleanSourceAfterExportEnabled(getApplication())) {
            flushDeferredAutoCleanTasksIfReady()
        }
    }

    fun consumePendingAutoCleanTasks() {
        _uiState.update { it.copy(pendingAutoCleanTasks = emptyList()) }
    }

    private fun flushDeferredAutoCleanTasksIfReady() {
        val currentTasks = ExportQueueManager.tasks.value
        val activeProtectedUris = ExportQueueManager.getAllActiveProtectedSourceUris()

        val readyTasks = synchronized(deferredAutoCleanTaskIds) {
            if (deferredAutoCleanTaskIds.isEmpty()) return
            val taskById = currentTasks.associateBy { it.taskId }
            val ready = mutableListOf<ExportTask>()
            val stillDeferred = linkedSetOf<String>()

            for (id in deferredAutoCleanTaskIds) {
                val task = taskById[id] ?: continue
                if (task.status != ExportTaskStatus.COMPLETED || task.sourceCleaned) continue
                val res = task.result ?: continue
                if (res.outputSizeBytes <= 0L || task.sourceUris.isEmpty()) continue

                val hasUnprotectedSource = task.sourceUris.any { it !in activeProtectedUris }
                if (hasUnprotectedSource) {
                    ready.add(task)
                } else {
                    // 该任务的源视频仍被其他 QUEUED/RUNNING 任务占用，继续顺延等那些任务导完后再一并清理
                    stillDeferred.add(id)
                }
            }
            deferredAutoCleanTaskIds.clear()
            deferredAutoCleanTaskIds.addAll(stillDeferred)
            ready
        }

        if (readyTasks.isNotEmpty()) {
            _uiState.update { cur ->
                val merged = (cur.pendingAutoCleanTasks + readyTasks).distinctBy { it.taskId }
                cur.copy(pendingAutoCleanTasks = merged)
            }
        }
    }

    fun showToastMessage(message: String) {
        _uiState.update { it.copy(toastMessage = message) }
    }

    fun openSettingsSheet() {
        val app = getApplication<Application>()
        _uiState.update {
            it.copy(
                showSettingsSheet = true,
                exportAlbumDisplayName = AppPreferences.getExportAlbumDisplayName(app),
                exportAlbumRelativePath = AppPreferences.getExportAlbumRelativePath(app),
                isCustomExportAlbum = AppPreferences.isUsingCustomExportAlbum(app),
                autoCleanOnExit = AppPreferences.isAutoCleanOnExitEnabled(app),
                autoCleanSourceAfterExport = AppPreferences.isAutoCleanSourceAfterExportEnabled(app),
                hdrToSdrEnabled = AppPreferences.isHdrToSdrEnabled(app)
            )
        }
        refreshPrivateCacheSize()
    }

    fun closeSettingsSheet() {
        _uiState.update { it.copy(showSettingsSheet = false) }
    }

    fun openExportAlbumPickerSheet() {
        _uiState.update {
            it.copy(
                showSettingsSheet = false,
                showAlbumPickerSheet = true,
                isLoadingAlbums = true
            )
        }
        viewModelScope.launch(vmExceptionHandler) {
            val albums = LocalVideoRepository.queryWritableVideoAlbums(getApplication())
            _uiState.update {
                it.copy(
                    writableAlbums = albums,
                    isLoadingAlbums = false
                )
            }
        }
    }

    fun closeExportAlbumPickerSheet() {
        _uiState.update { it.copy(showAlbumPickerSheet = false) }
    }

    fun selectExportAlbum(displayName: String, relativePath: String) {
        val app = getApplication<Application>()
        val (savedName, savedPath) = AppPreferences.setExportAlbum(app, displayName, relativePath)
        _uiState.update {
            it.copy(
                showAlbumPickerSheet = false,
                exportAlbumDisplayName = savedName,
                exportAlbumRelativePath = savedPath,
                isCustomExportAlbum = AppPreferences.isUsingCustomExportAlbum(app),
                toastMessage = "已切换导出相册：$savedName"
            )
        }
    }

    fun createAndSelectExportAlbum(baseDir: String, rawAlbumName: String) {
        val cleanName = AppPreferences.sanitizeAlbumName(rawAlbumName)
        if (cleanName.isEmpty()) {
            _uiState.update { it.copy(toastMessage = "请输入有效的相册名称") }
            return
        }
        val relPath = "$baseDir/$cleanName/"
        val displayName = "$baseDir / $cleanName"
        selectExportAlbum(displayName, relPath)
    }

    fun resetExportAlbumToDefault() {
        val app = getApplication<Application>()
        AppPreferences.resetExportAlbumToDefault(app)
        _uiState.update {
            it.copy(
                showAlbumPickerSheet = false,
                exportAlbumDisplayName = AppPreferences.DEFAULT_EXPORT_ALBUM_NAME,
                exportAlbumRelativePath = AppPreferences.DEFAULT_EXPORT_ALBUM_REL_PATH,
                isCustomExportAlbum = false,
                toastMessage = "已恢复默认导出相册：${AppPreferences.DEFAULT_EXPORT_ALBUM_NAME}"
            )
        }
    }

    private fun refreshPrivateCacheSize() {
        viewModelScope.launch {
            val bytes = ExportTempCleaner.calculateTotalPrivateCacheBytes(getApplication())
            _uiState.update { it.copy(privateCacheSizeBytes = bytes) }
        }
    }

    fun setAutoCleanOnExit(enabled: Boolean) {
        AppPreferences.setAutoCleanOnExitEnabled(getApplication(), enabled)
        _uiState.update { it.copy(autoCleanOnExit = enabled) }
    }

    fun setAutoCleanSourceAfterExport(enabled: Boolean) {
        AppPreferences.setAutoCleanSourceAfterExportEnabled(getApplication(), enabled)
        _uiState.update {
            it.copy(
                autoCleanSourceAfterExport = enabled,
                toastMessage = if (enabled) {
                    "已开启：新视频导出校验无误后将自动询问移入回收站"
                } else {
                    "已关闭导出完成后自动清理源视频"
                }
            )
        }
    }

    fun setHdrToSdrEnabled(enabled: Boolean) {
        AppPreferences.setHdrToSdrEnabled(getApplication(), enabled)
        _uiState.update { it.copy(hdrToSdrEnabled = enabled) }
    }

    /**
     * 一键清理本地缓存与记录：清空缩略图磁盘/内存缓存、非活跃导出临时文件、草稿文件及已完成/失败/取消的历史任务。
     * 严禁删除任何已导出的成品视频，且跳过当前仍在 RUNNING/QUEUED 的活跃任务。
     */
    fun cleanAllCachesAndRecords() {
        if (_uiState.value.isCleaningCache) return
        // 取消尚未落盘的防抖草稿保存任务，防止清空 editor_draft.json 后立刻被回写
        draftSaveJob?.cancel()
        draftSaveJob = null
        viewModelScope.launch {
            _uiState.update { it.copy(isCleaningCache = true) }
            try {
                val app = getApplication<Application>()
                val activeIds = ExportQueueManager.getActiveTaskIds()
                ExportTempCleaner.cleanAllPrivateCaches(
                    context = app,
                    activeTaskIds = activeIds,
                    clearDraft = true
                )
                ExportQueueManager.clearFinishedTasks()
                val remainingBytes = ExportTempCleaner.calculateTotalPrivateCacheBytes(app)
                _uiState.update {
                    it.copy(
                        isCleaningCache = false,
                        privateCacheSizeBytes = remainingBytes,
                        pendingDraft = null,
                        toastMessage = "已清空全部缓存与历史记录，已导出视频不受影响"
                    )
                }
            } catch (e: Exception) {
                _uiState.update {
                    it.copy(
                        isCleaningCache = false,
                        toastMessage = "清理缓存时发生异常：${e.localizedMessage ?: "未知错误"}"
                    )
                }
            }
        }
    }

    /**
     * 退出/切后台自动清痕：当开关开启且无活跃后台导出任务时，使用应用级 IO 协程自动清理缩略图磁盘缓存、
     * 非活跃临时文件与已完成任务记录（不随 ViewModel 销毁被取消）。
     */
    fun performAutoCleanOnExitIfEnabled() {
        val app = getApplication<Application>()
        if (!AppPreferences.isAutoCleanOnExitEnabled(app)) return
        if (ExportQueueManager.getActiveTaskIds().isNotEmpty()) return
        ExportTempCleaner.launchAutoCleanInBackground(app)
    }

    override fun onCleared() {
        performAutoCleanOnExitIfEnabled()
        super.onCleared()
    }

    fun dismissQuickSwitchBanner() {
        bannerAutoHideJob?.cancel()
        bannerAutoHideJob = null
        _uiState.update { it.copy(showQuickSwitchBanner = false) }
    }

    fun openExportQueueSheet() {
        _uiState.update { it.copy(showExportQueueSheet = true) }
    }

    fun closeExportQueueSheet() {
        _uiState.update { it.copy(showExportQueueSheet = false) }
    }

    fun cancelExportTask(taskId: String) {
        ExportQueueManager.cancelTask(taskId)
    }

    fun removeQueuedExportTask(taskId: String) {
        ExportQueueManager.removeQueuedTask(taskId)
    }

    fun clearFinishedExportTasks() {
        ExportQueueManager.clearFinishedTasks()
    }

    fun dismissIncompatibilityDialog() {
        _uiState.update {
            it.copy(
                incompatibilityReports = emptyList(),
                incompatibilityExtraNotes = emptyList()
            )
        }
    }

    fun openLastCrashLogFromSettings() {
        val log = CrashLogger.readCrashLog(getApplication())
        if (log.isNullOrBlank()) {
            _uiState.update {
                it.copy(
                    showSettingsSheet = false,
                    toastMessage = "当前暂无崩溃日志记录"
                )
            }
        } else {
            CrashLogger.markCrashLogRead(getApplication())
            _uiState.update {
                it.copy(
                    showSettingsSheet = false,
                    crashLogDialogTitle = "最近崩溃日志",
                    crashLogDialogContent = log
                )
            }
        }
    }

    fun dismissCrashLogDialog() {
        _uiState.update {
            it.copy(
                crashLogDialogTitle = "",
                crashLogDialogContent = null
            )
        }
    }

    fun clearCrashLog() {
        CrashLogger.clearCrashLog(getApplication())
        _uiState.update {
            it.copy(
                crashLogDialogTitle = "",
                crashLogDialogContent = null,
                toastMessage = "已清除崩溃日志"
            )
        }
    }

    fun consumeToast() {
        _uiState.update { it.copy(toastMessage = null) }
    }
}
