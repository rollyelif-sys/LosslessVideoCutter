package com.lossless.videocutter.engine

import android.content.Context
import android.net.Uri
import com.lossless.videocutter.model.ExportTask
import com.lossless.videocutter.model.ExportTaskStatus
import com.lossless.videocutter.model.VideoInfo
import com.lossless.videocutter.model.VideoSegment
import com.lossless.videocutter.service.ExportForegroundService
import kotlinx.coroutines.CancellationException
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
import java.util.UUID

/**
 * 全局单例非阻塞导出任务队列管理器：
 * - 接收提交时刻的深拷贝不可变快照，与前台编辑器及 ExoPlayer 完全解耦；
 * - 内部采用 FIFO 单任务串行消费（同一时刻仅执行 1 个导出任务，避免磁盘随机 I/O 争抢）；
 * - 支持取消运行中任务（自动清理残余临时缓存与 IS_PENDING 条目）、移出排队任务、清空已完成记录。
 */
object ExportQueueManager {

    private val queueScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val queueLock = Any()

    private val _tasks = MutableStateFlow<List<ExportTask>>(emptyList())
    val tasks: StateFlow<List<ExportTask>> = _tasks.asStateFlow()

    @Volatile
    private var consumerJob: Job? = null

    @Volatile
    private var currentRunningTaskId: String? = null

    @Volatile
    private var currentRunningJob: Job? = null

    /**
     * 将当前剪辑工程快照提交至后台导出队列并立即返回。
     */
    fun enqueue(
        context: Context,
        primaryVideoInfo: VideoInfo,
        totalOriginalSizeBytes: Long,
        segments: List<VideoSegment>,
        coverSourceUri: Uri?,
        coverKeyframeUs: Long?
    ): ExportTask {
        val appContext = context.applicationContext
        val snapshotPrimary = primaryVideoInfo.copy()
        val snapshotSegments = segments.map { it.copy() }
        val normalized = LosslessVideoTrimmer.normalizeSegments(snapshotSegments)
        val totalSegCount = normalized.size.coerceAtLeast(1)
        val sourceCount = snapshotSegments.map { it.sourceUri }.distinct().size
        val estimatedDurationMs = snapshotSegments.sumOf { it.durationMs }
        val estimatedSizeBytes = snapshotSegments.sumOf { it.estimatedBytes }

        val taskId = UUID.randomUUID().toString().replace("-", "").take(10)
        val title = if (sourceCount > 1) {
            "合并${sourceCount}个源 · ${snapshotPrimary.displayName}"
        } else {
            snapshotPrimary.displayName
        }

        val newTask = ExportTask(
            taskId = taskId,
            title = title,
            primaryVideoInfo = snapshotPrimary,
            totalOriginalSizeBytes = totalOriginalSizeBytes,
            segments = snapshotSegments,
            coverSourceUri = coverSourceUri,
            coverKeyframeUs = coverKeyframeUs,
            estimatedDurationMs = estimatedDurationMs,
            estimatedSizeBytes = estimatedSizeBytes,
            status = ExportTaskStatus.QUEUED,
            progress = 0f,
            currentSegment = 1,
            totalSegments = totalSegCount
        )

        synchronized(queueLock) {
            _tasks.update { it + newTask }
            ensureConsumerRunningLocked(appContext)
        }

        runCatching {
            ExportForegroundService.startOrSync(appContext)
        }

        return newTask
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
        while (true) {
            var selectedTask: ExportTask? = null
            var selectedJob: Job? = null

            synchronized(queueLock) {
                val candidate = _tasks.value.firstOrNull { it.status == ExportTaskStatus.QUEUED }
                if (candidate == null) {
                    currentRunningTaskId = null
                    currentRunningJob = null
                    consumerJob = null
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

                // 在同一把锁内创建 LAZY 子 Job 并绑定 currentRunningJob，消除刚切换状态瞬间点取消的竞态窗口
                val lazyJob = queueScope.launch(start = CoroutineStart.LAZY) {
                    try {
                        val result = MediaStoreExporter.exportToGallery(
                            context = appContext,
                            taskId = candidate.taskId,
                            primaryVideoInfo = candidate.primaryVideoInfo,
                            totalOriginalSizeBytes = candidate.totalOriginalSizeBytes,
                            segments = candidate.segments,
                            coverSourceUri = candidate.coverSourceUri,
                            coverKeyframeUs = candidate.coverKeyframeUs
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
                        updateTaskById(candidate.taskId) { item ->
                            item.copy(
                                status = ExportTaskStatus.CANCELLED,
                                errorMessage = "已取消导出"
                            )
                        }
                    } catch (e: Throwable) {
                        updateTaskById(candidate.taskId) { item ->
                            item.copy(
                                status = ExportTaskStatus.FAILED,
                                errorMessage = e.localizedMessage ?: "无损导出失败，请检查视频格式与剩余存储空间"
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

            if (!jobToRun.start()) {
                // 若在锁释放至 start() 之前已被外部取消，确保状态置为 CANCELLED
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
