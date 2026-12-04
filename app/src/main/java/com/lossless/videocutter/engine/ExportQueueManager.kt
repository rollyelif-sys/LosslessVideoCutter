package com.lossless.videocutter.engine

import android.content.Context
import android.net.Uri
import com.lossless.videocutter.model.ExportAction
import com.lossless.videocutter.model.ExportMode
import com.lossless.videocutter.model.ExportTask
import com.lossless.videocutter.model.ExportTaskStatus
import com.lossless.videocutter.model.NormalizedCropRect
import com.lossless.videocutter.model.QueueThermalState
import com.lossless.videocutter.model.VideoInfo
import com.lossless.videocutter.model.VideoSegment
import com.lossless.videocutter.service.ExportForegroundService
import com.lossless.videocutter.util.SessionLogger
import com.lossless.videocutter.util.CrashLogger
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import java.util.UUID

/**
 * 全局单例非阻塞导出任务队列管理器：
 * - 接收提交时刻的深拷贝不可变快照（含去重 sourceUris 与规格后缀），与前台编辑器彻底解耦；
 * - FIFO 单任务串行消费，自动路由无损直拷与兼容硬件转码；
 * - 内置设备温控保护：任务间检测热状态，SEVERE 自动冷却等待（每 15s 复检、最长 60s），CRITICAL 高温暂停，支持手动「立即继续」覆盖。
 */
object ExportQueueManager {

    private const val THERMAL_POLL_INTERVAL_MS = 15_000L
    private const val THERMAL_MAX_COOLDOWN_SEC = 60

    private val queueExceptionHandler = CoroutineExceptionHandler { _, throwable ->
        CrashLogger.recordNonFatal("ExportQueueScope", throwable)
    }
    private val queueScope = CoroutineScope(SupervisorJob() + Dispatchers.IO + queueExceptionHandler)
    private val queueLock = Any()

    private val _tasks = MutableStateFlow<List<ExportTask>>(emptyList())
    val tasks: StateFlow<List<ExportTask>> = _tasks.asStateFlow()

    private val _thermalState = MutableStateFlow<QueueThermalState>(QueueThermalState.Normal)
    val thermalState: StateFlow<QueueThermalState> = _thermalState.asStateFlow()

    @Volatile
    private var consumerJob: Job? = null

    @Volatile
    private var currentRunningTaskId: String? = null

    @Volatile
    private var currentRunningJob: Job? = null

    @Volatile
    private var thermalResumeSignal: CompletableDeferred<Unit>? = null

    /**
     * 将当前剪辑工程快照提交至后台导出队列并立即返回。
     */
    fun enqueue(
        context: Context,
        primaryVideoInfo: VideoInfo,
        totalOriginalSizeBytes: Long,
        segments: List<VideoSegment>,
        coverSourceUri: Uri?,
        coverKeyframeUs: Long?,
        exportMode: ExportMode = ExportMode.LOSSLESS_DIRECT,
        muteAudio: Boolean = false,
        extraRotationDegrees: Int = 0,
        cropRect: NormalizedCropRect? = null,
        exportAction: ExportAction = ExportAction.VIDEO_MP4,
        customFileSuffix: String? = null,
        customTitlePrefix: String? = null
    ): ExportTask {
        val appContext = context.applicationContext
        val snapshotPrimary = primaryVideoInfo.copy()
        val snapshotSegments = segments.map { it.copy() }
        val normalized = LosslessVideoTrimmer.normalizeSegments(snapshotSegments)
        val totalSegCount = normalized.size.coerceAtLeast(1)
        val distinctSourceUris = snapshotSegments.map { it.sourceUri }.distinct()
        val sourceCount = distinctSourceUris.size
        val estimatedDurationMs = snapshotSegments.sumOf { it.durationMs }
        val estimatedSizeBytes = if (exportAction == ExportAction.AUDIO_ONLY_M4A) {
            // 纯音频大约按 16KB/s 估算
            ((estimatedDurationMs / 1000L) * 16_384L).coerceAtLeast(128L * 1024L)
        } else {
            snapshotSegments.sumOf { it.estimatedBytes }
        }

        val taskId = UUID.randomUUID().toString().replace("-", "").take(10)
        val title = when {
            exportAction == ExportAction.AUDIO_ONLY_M4A -> "提取音频(.m4a) · ${snapshotPrimary.displayName}"
            !customTitlePrefix.isNullOrBlank() -> "$customTitlePrefix · ${snapshotPrimary.displayName}"
            sourceCount > 1 -> "合并${sourceCount}个源 · ${snapshotPrimary.displayName}"
            else -> snapshotPrimary.displayName
        }

        val newTask = ExportTask(
            taskId = taskId,
            title = title,
            primaryVideoInfo = snapshotPrimary,
            totalOriginalSizeBytes = totalOriginalSizeBytes,
            segments = snapshotSegments,
            sourceUris = distinctSourceUris,
            sourceCleaned = false,
            customFileSuffix = customFileSuffix,
            coverSourceUri = coverSourceUri,
            coverKeyframeUs = coverKeyframeUs,
            muteAudio = muteAudio,
            extraRotationDegrees = extraRotationDegrees,
            cropRect = cropRect?.sanitized()?.takeUnless { it.isFullFrame },
            exportAction = exportAction,
            estimatedDurationMs = estimatedDurationMs,
            estimatedSizeBytes = estimatedSizeBytes,
            exportMode = exportMode,
            status = ExportTaskStatus.QUEUED,
            progress = 0f,
            currentSegment = 1,
            totalSegments = totalSegCount
        )

        synchronized(queueLock) {
            _tasks.update { it + newTask }
            ensureConsumerRunningLocked(appContext)
        }

        val segSummary = snapshotSegments.mapIndexed { idx, s ->
            "#${idx + 1}[${s.resolvedStartUs / 1000}ms..${s.resolvedEndUs / 1000}ms,dur=${s.durationMs}ms,exact=${s.exactStartUs != null}/${s.exactEndUs != null}]"
        }.joinToString(" ")
        SessionLogger.log(
            "ExportQueue",
            "任务入队 id=$taskId mode=$exportMode action=$exportAction title=${newTask.title} " +
                "rot=$extraRotationDegrees mute=$muteAudio crop=${newTask.cropRect} segs(${snapshotSegments.size})=$segSummary"
        )

        runCatching {
            ExportForegroundService.startOrSync(appContext)
        }

        return newTask
    }

    /**
     * 获取当前仍活跃（QUEUED / RUNNING）的任务 ID 集合，供冷启动孤儿临时文件清理保护使用。
     */
    fun getActiveTaskIds(): Set<String> {
        return _tasks.value
            .filter { it.status == ExportTaskStatus.RUNNING || it.status == ExportTaskStatus.QUEUED }
            .map { it.taskId }
            .toSet()
    }

    /**
     * 累加当前队列中所有未完成任务的预计输出占用体积（用于入队前存储空间双份预检）。
     */
    fun getActivePendingEstimatedBytes(): Long {
        return _tasks.value
            .filter { it.status == ExportTaskStatus.RUNNING || it.status == ExportTaskStatus.QUEUED }
            .sumOf { it.estimatedSizeBytes.coerceAtLeast(0L) }
    }

    /**
     * 判断当前队列中是否存在未完成的兼容硬件转码任务。
     */
    fun hasActiveTranscodeTasks(): Boolean {
        return _tasks.value.any {
            (it.status == ExportTaskStatus.RUNNING || it.status == ExportTaskStatus.QUEUED) &&
                it.exportMode == ExportMode.COMPATIBLE_TRANSCODE
        }
    }

    /**
     * 获取当前所有仍在 QUEUED / RUNNING 的任务所引用的源 Uri 集合（跨任务防误删保护）。
     */
    fun getAllActiveProtectedSourceUris(): Set<Uri> {
        return _tasks.value
            .asSequence()
            .filter {
                it.status == ExportTaskStatus.RUNNING || it.status == ExportTaskStatus.QUEUED
            }
            .flatMap { it.sourceUris.asSequence() }
            .toSet()
    }

    /**
     * 获取除指定任务外，其他仍在 QUEUED / RUNNING 的任务所引用的源 Uri 集合（跨任务防误删保护）。
     */
    fun getProtectedSourceUrisExcluding(taskId: String): Set<Uri> {
        return _tasks.value
            .asSequence()
            .filter {
                it.taskId != taskId &&
                    (it.status == ExportTaskStatus.RUNNING || it.status == ExportTaskStatus.QUEUED)
            }
            .flatMap { it.sourceUris.asSequence() }
            .toSet()
    }

    /**
     * 标记指定任务的源视频已成功移入回收站/清理。
     */
    fun markSourcesCleaned(taskId: String) {
        updateTaskById(taskId) { item ->
            item.copy(sourceCleaned = true)
        }
    }

    /**
     * 批量标记多个已完成任务的源视频已成功移入回收站/清理。
     */
    fun markTasksSourcesCleaned(taskIds: Collection<String>) {
        if (taskIds.isEmpty()) return
        val idSet = taskIds.toSet()
        _tasks.update { list ->
            list.map { item ->
                if (item.taskId in idSet) item.copy(sourceCleaned = true) else item
            }
        }
    }

    /**
     * 用户在任务抽屉点击「立即继续」时，手动覆盖温控冷却或高温暂停，立刻恢复队列消费。
     */
    fun resumeFromThermalPause() {
        synchronized(queueLock) {
            thermalResumeSignal?.complete(Unit)
            thermalResumeSignal = null
        }
        _thermalState.value = QueueThermalState.Normal
    }

    /**
     * 取消指定任务（若正在运行则立即中断协程并清理残余缓存；若仍在排队则直接移出）。
     */
    fun cancelTask(taskId: String) {
        synchronized(queueLock) {
            if (currentRunningTaskId == taskId) {
                currentRunningJob?.cancel()
            } else {
                _tasks.update { list ->
                    list.filterNot { it.taskId == taskId && it.status == ExportTaskStatus.QUEUED }
                }
                if (!hasQueuedTasks()) {
                    thermalResumeSignal?.complete(Unit)
                    thermalResumeSignal = null
                }
            }
        }
    }

    /**
     * 取消当前正在运行的导出任务（供前台服务通知栏「取消当前」按钮调用）。
     */
    fun cancelCurrentRunningTask() {
        synchronized(queueLock) {
            currentRunningJob?.cancel()
        }
    }

    /**
     * 将尚未开始的排队任务直接移出队列。
     */
    fun removeQueuedTask(taskId: String) {
        synchronized(queueLock) {
            _tasks.update { list ->
                list.filterNot { it.taskId == taskId && it.status == ExportTaskStatus.QUEUED }
            }
            if (!hasQueuedTasks()) {
                thermalResumeSignal?.complete(Unit)
                thermalResumeSignal = null
            }
        }
    }

    /**
     * 一键清空所有已结束（已完成 / 失败 / 已取消）的历史任务记录。
     */
    fun clearFinishedTasks() {
        synchronized(queueLock) {
            _tasks.update { list ->
                list.filter {
                    it.status == ExportTaskStatus.RUNNING || it.status == ExportTaskStatus.QUEUED
                }
            }
        }
    }

    private fun ensureConsumerRunningLocked(appContext: Context) {
        if (consumerJob?.isActive == true) return
        consumerJob = queueScope.launch {
            processQueueLoop(appContext)
        }
    }

    private suspend fun processQueueLoop(appContext: Context) {
        var executedAnyTaskInSession = false

        while (true) {
            // 若刚完成一个任务且还有后续排队任务，先进行温控检测与冷却保护
            if (executedAnyTaskInSession && hasQueuedTasks()) {
                waitForThermalSafetyIfNeeded(appContext)
            }

            var selectedTask: ExportTask? = null
            var selectedJob: Job? = null

            synchronized(queueLock) {
                val candidate = _tasks.value.firstOrNull { it.status == ExportTaskStatus.QUEUED }
                if (candidate == null) {
                    currentRunningTaskId = null
                    currentRunningJob = null
                    consumerJob = null
                    _thermalState.value = QueueThermalState.Normal
                    return
                }
                currentRunningTaskId = candidate.taskId
                _tasks.update { list ->
                    list.map { item ->
                        if (item.taskId == candidate.taskId) {
                            item.copy(status = ExportTaskStatus.RUNNING, progress = 0f)
                        } else {
                            item
                        }
                    }
                }

                val lazyJob = queueScope.launch(start = CoroutineStart.LAZY) {
                    try {
                        val result = MediaStoreExporter.exportToGallery(
                            context = appContext,
                            taskId = candidate.taskId,
                            primaryVideoInfo = candidate.primaryVideoInfo,
                            totalOriginalSizeBytes = candidate.totalOriginalSizeBytes,
                            segments = candidate.segments,
                            customFileSuffix = candidate.customFileSuffix,
                            coverSourceUri = candidate.coverSourceUri,
                            coverKeyframeUs = candidate.coverKeyframeUs,
                            muteAudio = candidate.muteAudio,
                            extraRotationDegrees = candidate.extraRotationDegrees,
                            cropRect = candidate.cropRect,
                            exportAction = candidate.exportAction,
                            onModeResolved = { resolvedMode ->
                                updateTaskById(candidate.taskId) { item ->
                                    item.copy(exportMode = resolvedMode)
                                }
                            }
                        ) { progress, currentSeg, totalSeg ->
                            updateTaskById(candidate.taskId) { item ->
                                item.copy(
                                    status = ExportTaskStatus.RUNNING,
                                    progress = progress.coerceIn(0f, 1f),
                                    currentSegment = currentSeg,
                                    totalSegments = totalSeg
                                )
                            }
                        }

                        SessionLogger.log(
                            "ExportQueue",
                            "导出完成 id=${candidate.taskId} mode=${result.exportMode} elapsed=${result.elapsedMs}ms " +
                                "outSize=${result.outputSizeBytes}B path=${result.displayPath} fallback=${result.fallbackNotice ?: "none"}"
                        )
                        updateTaskById(candidate.taskId) { item ->
                            item.copy(
                                status = ExportTaskStatus.COMPLETED,
                                progress = 1f,
                                currentSegment = item.totalSegments,
                                result = result,
                                errorMessage = null
                            )
                        }
                    } catch (_: CancellationException) {
                        SessionLogger.log("ExportQueue", "导出取消 id=${candidate.taskId}")
                        updateTaskById(candidate.taskId) { item ->
                            item.copy(
                                status = ExportTaskStatus.CANCELLED,
                                errorMessage = "已取消导出"
                            )
                        }
                    } catch (e: Throwable) {
                        SessionLogger.logError("ExportQueue", "导出失败 id=${candidate.taskId}: ${e.localizedMessage}", e)
                        updateTaskById(candidate.taskId) { item ->
                            item.copy(
                                status = ExportTaskStatus.FAILED,
                                errorMessage = e.localizedMessage ?: "导出失败，请检查视频格式与剩余存储空间"
                            )
                        }
                    }
                }

                currentRunningJob = lazyJob
                selectedTask = candidate
                selectedJob = lazyJob
            }

            val taskToRun = selectedTask ?: return
            val jobToRun = selectedJob ?: return
            executedAnyTaskInSession = true

            if (!jobToRun.start()) {
                updateTaskById(taskToRun.taskId) { item ->
                    if (item.status == ExportTaskStatus.RUNNING) {
                        item.copy(status = ExportTaskStatus.CANCELLED, errorMessage = "已取消导出")
                    } else {
                        item
                    }
                }
            } else {
                jobToRun.join()
            }

            synchronized(queueLock) {
                if (currentRunningTaskId == taskToRun.taskId) {
                    currentRunningTaskId = null
                    currentRunningJob = null
                }
            }
        }
    }

    private fun hasQueuedTasks(): Boolean {
        return _tasks.value.any { it.status == ExportTaskStatus.QUEUED }
    }

    private suspend fun waitForThermalSafetyIfNeeded(appContext: Context) {
        var severeElapsedSec = 0

        while (hasQueuedTasks()) {
            val snap = DeviceHealthMonitor.readThermalSnapshot(appContext)
            when (snap.level) {
                DeviceHealthMonitor.ThermalLevel.NORMAL -> {
                    _thermalState.value = QueueThermalState.Normal
                    return
                }
                DeviceHealthMonitor.ThermalLevel.CRITICAL -> {
                    // 严重高温（CRITICAL / >= 47°C）：暂停后续排队任务，每 15s 复检或等待用户手动「立即继续」
                    severeElapsedSec = 0
                    val signal = createOrReplaceThermalSignal()
                    _thermalState.value = QueueThermalState.OverheatPaused(snap.batteryTempCelsius)
                    val manuallyResumed = withTimeoutOrNull(THERMAL_POLL_INTERVAL_MS) {
                        signal.await()
                        true
                    } ?: false
                    if (manuallyResumed) {
                        _thermalState.value = QueueThermalState.Normal
                        return
                    }
                }
                DeviceHealthMonitor.ThermalLevel.SEVERE -> {
                    // 偏高温度（SEVERE / >= 44°C）：每 15s 复检，温度回落或最长冷却 60 秒后自动继续
                    if (severeElapsedSec >= THERMAL_MAX_COOLDOWN_SEC) {
                        _thermalState.value = QueueThermalState.Normal
                        return
                    }
                    val remainingSec = (THERMAL_MAX_COOLDOWN_SEC - severeElapsedSec).coerceAtLeast(1)
                    val signal = createOrReplaceThermalSignal()
                    _thermalState.value = QueueThermalState.CoolingDown(
                        remainingSeconds = remainingSec,
                        temperatureCelsius = snap.batteryTempCelsius
                    )
                    val waitMs = minOf(THERMAL_POLL_INTERVAL_MS, remainingSec * 1000L)
                    val manuallyResumed = withTimeoutOrNull(waitMs) {
                        signal.await()
                        true
                    } ?: false
                    if (manuallyResumed) {
                        _thermalState.value = QueueThermalState.Normal
                        return
                    }
                    severeElapsedSec += (waitMs / 1000L).toInt()
                }
            }
        }

        _thermalState.value = QueueThermalState.Normal
    }

    private fun createOrReplaceThermalSignal(): CompletableDeferred<Unit> {
        return synchronized(queueLock) {
            CompletableDeferred<Unit>().also { thermalResumeSignal = it }
        }
    }

    private inline fun updateTaskById(
        taskId: String,
        crossinline transform: (ExportTask) -> ExportTask
    ) {
        _tasks.update { list ->
            list.map { item ->
                if (item.taskId == taskId) transform(item) else item
            }
        }
    }
}
