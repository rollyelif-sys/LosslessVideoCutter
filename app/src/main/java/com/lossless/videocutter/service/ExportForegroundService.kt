package com.lossless.videocutter.service

import android.app.ForegroundServiceStartNotAllowedException
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import android.os.SystemClock
import androidx.core.app.NotificationCompat
import com.lossless.videocutter.MainActivity
import com.lossless.videocutter.R
import com.lossless.videocutter.engine.ExportQueueManager
import com.lossless.videocutter.model.ExportMode
import com.lossless.videocutter.model.ExportTask
import com.lossless.videocutter.model.ExportTaskStatus
import com.lossless.videocutter.model.QueueThermalState
import com.lossless.videocutter.util.AppPreferences
import com.lossless.videocutter.util.CrashLogger
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch
import java.util.Locale
import kotlin.math.roundToInt

/**
 * 无损导出队列后台保活前台服务（foregroundServiceType = dataSync）：
 * - 当队列存在导出任务时启动前台通知并持有 PARTIAL_WAKE_LOCK，防止用户切后台或锁屏时系统挂起导出线程；
 * - 通知栏更新节流至 500ms，展示当前进度与剩余排队数量，提供「取消当前」操作按钮；
 * - 队列全部执行完毕后立即释放 WakeLock、发送完成汇总通知并自动停止服务。
 */
class ExportForegroundService : Service() {

    private val serviceExceptionHandler = CoroutineExceptionHandler { _, throwable ->
        CrashLogger.recordNonFatal("ExportForegroundService", throwable)
    }
    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate + serviceExceptionHandler)
    private var observeJob: Job? = null
    private var wakeLock: PowerManager.WakeLock? = null
    private var lastNotifyClockMs: Long = 0L
    private var lastRunningTaskId: String? = null
    private var lastThermalState: QueueThermalState = QueueThermalState.Normal
    private var sawActiveWork: Boolean = false
    private var baselineFinishedIds: Set<String> = emptySet()

    override fun onCreate() {
        super.onCreate()
        ensureNotificationChannel()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_CANCEL_CURRENT) {
            ExportQueueManager.cancelCurrentRunningTask()
            return START_NOT_STICKY
        }

        val snapshot = ExportQueueManager.tasks.value
        val running = snapshot.firstOrNull { it.status == ExportTaskStatus.RUNNING }
        val queuedCount = snapshot.count { it.status == ExportTaskStatus.QUEUED }

        // 必须在 startForegroundService 后立即调用 startForeground，避免 Android 12+/14+ 超时异常
        val initialNotification = buildProgressNotification(
            runningTask = running,
            queuedCount = queuedCount,
            thermalState = ExportQueueManager.thermalState.value
        )
        promoteToForeground(initialNotification)

        if (running == null && queuedCount == 0) {
            stopForegroundAndSelf()
            return START_NOT_STICKY
        }

        acquireOrRefreshWakeLock()
        startObservingQueueIfNeeded(snapshot)
        return START_NOT_STICKY
    }

    private fun startObservingQueueIfNeeded(initialTasks: List<ExportTask>) {
        if (observeJob?.isActive == true) return
        baselineFinishedIds = initialTasks
            .filter {
                it.status == ExportTaskStatus.COMPLETED ||
                    it.status == ExportTaskStatus.FAILED ||
                    it.status == ExportTaskStatus.CANCELLED
            }
            .map { it.taskId }
            .toSet()

        observeJob = serviceScope.launch {
            combine(
                ExportQueueManager.tasks,
                ExportQueueManager.thermalState
            ) { list, thermal -> list to thermal }.collect { (list, thermal) ->
                val runningTask = list.firstOrNull { it.status == ExportTaskStatus.RUNNING }
                val queuedCount = list.count { it.status == ExportTaskStatus.QUEUED }

                if (runningTask != null || queuedCount > 0) {
                    sawActiveWork = true
                    if (runningTask?.taskId != lastRunningTaskId) {
                        acquireOrRefreshWakeLock()
                    }
                    val nowMs = SystemClock.elapsedRealtime()
                    val taskChanged = runningTask?.taskId != lastRunningTaskId
                    val thermalChanged = thermal != lastThermalState
                    if (taskChanged || thermalChanged || nowMs - lastNotifyClockMs >= NOTIFY_THROTTLE_MS) {
                        lastRunningTaskId = runningTask?.taskId
                        lastThermalState = thermal
                        lastNotifyClockMs = nowMs
                        val notification = buildProgressNotification(runningTask, queuedCount, thermal)
                        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
                        runCatching { nm.notify(PROGRESS_NOTIFICATION_ID, notification) }
                    }
                } else {
                    if (sawActiveWork) {
                        postCompletionSummaryNotification(list)
                    }
                    stopForegroundAndSelf()
                }
            }
        }
    }

    private fun promoteToForeground(notification: Notification) {
        runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                startForeground(
                    PROGRESS_NOTIFICATION_ID,
                    notification,
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
                )
            } else {
                startForeground(PROGRESS_NOTIFICATION_ID, notification)
            }
        }
    }

    private fun buildProgressNotification(
        runningTask: ExportTask?,
        queuedCount: Int,
        thermalState: QueueThermalState
    ): Notification {
        val pct = ((runningTask?.progress ?: 0f) * 100f).roundToInt().coerceIn(0, 100)
        val queueSuffix = if (queuedCount > 0) " · 排队剩余 $queuedCount 个" else ""
        val isCompatibleMode = runningTask?.exportMode == ExportMode.COMPATIBLE_TRANSCODE
        val modeVerb = if (isCompatibleMode) "兼容硬件转码合并" else "无损导出"

        val contentTitle: String
        val contentText: String
        val subText: String

        when (thermalState) {
            is QueueThermalState.OverheatPaused -> {
                val tempTag = thermalState.temperatureCelsius?.let {
                    String.format(Locale.US, " (%.1f°C)", it)
                }.orEmpty()
                contentTitle = "设备高温已暂停队列$tempTag"
                contentText = "剩余 $queuedCount 个排队任务等待降温恢复，点击可手动继续"
                subText = "高温保护已触发"
            }
            is QueueThermalState.CoolingDown -> {
                val tempTag = thermalState.temperatureCelsius?.let {
                    String.format(Locale.US, " %.1f°C", it)
                }.orEmpty()
                contentTitle = "设备温度偏高，已启用温控冷却$tempTag"
                contentText = "剩余 $queuedCount 个排队任务，约 ${thermalState.remainingSeconds} 秒后自动继续"
                subText = "温控冷却保护"
            }
            QueueThermalState.Normal -> {
                contentTitle = if (runningTask != null) {
                    "正在$modeVerb ($pct%)$queueSuffix"
                } else {
                    "准备导出队列 ($queuedCount 个等待中)"
                }
                contentText = if (runningTask != null) {
                    "${runningTask.title}（第 ${runningTask.currentSegment}/${runningTask.totalSegments} 段）"
                } else {
                    "即将开始后台导出…"
                }
                subText = if (isCompatibleMode) "兼容硬件转码 · 后台导出" else "零重编码 · 后台导出"
            }
        }

        val openAppIntent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val contentPendingIntent = PendingIntent.getActivity(
            this,
            0,
            openAppIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val cancelIntent = Intent(this, ExportForegroundService::class.java).apply {
            action = ACTION_CANCEL_CURRENT
        }
        val cancelPendingIntent = PendingIntent.getService(
            this,
            1,
            cancelIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_stat_video_cut)
            .setContentTitle(contentTitle)
            .setContentText(contentText)
            .setSubText(subText)
            .setProgress(100, pct, runningTask == null)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setCategory(NotificationCompat.CATEGORY_PROGRESS)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setContentIntent(contentPendingIntent)
            .addAction(0, "取消当前", cancelPendingIntent)
            .build()
    }

    private fun postCompletionSummaryNotification(allTasks: List<ExportTask>) {
        val newlyFinished = allTasks.filter { it.taskId !in baselineFinishedIds }
        val completedCount = newlyFinished.count { it.status == ExportTaskStatus.COMPLETED }
        val failedCount = newlyFinished.count { it.status == ExportTaskStatus.FAILED }
        if (completedCount == 0 && failedCount == 0) return

        val title = if (failedCount == 0) {
            "无损导出已完成"
        } else {
            "导出队列处理结束"
        }
        val albumName = AppPreferences.getExportAlbumDisplayName(this)
        val body = when {
            failedCount == 0 -> "成功导出 $completedCount 个视频至相册「$albumName」"
            completedCount > 0 -> "成功 $completedCount 个，失败 $failedCount 个，点击查看详情"
            else -> "共 $failedCount 个任务导出失败，点击查看原因"
        }

        val openAppIntent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val contentPendingIntent = PendingIntent.getActivity(
            this,
            2,
            openAppIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val summary = NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_stat_video_cut)
            .setContentTitle(title)
            .setContentText(body)
            .setAutoCancel(true)
            .setOnlyAlertOnce(false)
            .setPriority(NotificationCompat.PRIORITY_DEFAULT)
            .setContentIntent(contentPendingIntent)
            .build()

        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        runCatching { nm.notify(SUMMARY_NOTIFICATION_ID, summary) }
    }

    private fun acquireOrRefreshWakeLock() {
        runCatching {
            val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
            val lock = wakeLock ?: pm.newWakeLock(
                PowerManager.PARTIAL_WAKE_LOCK,
                "LosslessVideoCutter::ExportQueueWakeLock"
            ).apply {
                setReferenceCounted(false)
                wakeLock = this
            }
            // 设置 25 分钟安全超时并在切换新任务时续期，杜绝异常情况下长持唤醒锁
            lock.acquire(WAKE_LOCK_TIMEOUT_MS)
        }
    }

    private fun releaseWakeLockQuietly() {
        runCatching {
            wakeLock?.let { lock ->
                if (lock.isHeld) {
                    lock.release()
                }
            }
        }
        wakeLock = null
    }

    private fun stopForegroundAndSelf() {
        observeJob?.cancel()
        observeJob = null
        releaseWakeLockQuietly()
        runCatching { stopForeground(STOP_FOREGROUND_REMOVE) }
        stopSelf()
    }

    override fun onTimeout(startId: Int) {
        handleForegroundTimeout()
    }

    override fun onTimeout(startId: Int, fgsType: Int) {
        handleForegroundTimeout()
    }

    private fun handleForegroundTimeout() {
        postTimeoutPauseNotification()
        stopForegroundAndSelf()
    }

    private fun postTimeoutPauseNotification() {
        val openAppIntent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val contentPendingIntent = PendingIntent.getActivity(
            this,
            3,
            openAppIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val notification = NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_stat_video_cut)
            .setContentTitle("后台导出服务已达系统时长上限")
            .setContentText("已安全暂停前台保活服务，点击返回应用可查看或继续导出队列")
            .setAutoCancel(true)
            .setPriority(NotificationCompat.PRIORITY_DEFAULT)
            .setContentIntent(contentPendingIntent)
            .build()
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        runCatching { nm.notify(SUMMARY_NOTIFICATION_ID, notification) }
    }

    override fun onDestroy() {
        observeJob?.cancel()
        releaseWakeLockQuietly()
        serviceScope.cancel()
        super.onDestroy()
    }

    private fun ensureNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            val channel = NotificationChannel(
                CHANNEL_ID,
                "无损导出后台任务",
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = "展示后台视频无损流复制导出进度，防止锁屏中断"
                setShowBadge(false)
            }
            nm.createNotificationChannel(channel)
        }
    }

    companion object {
        private const val CHANNEL_ID = "lossless_export_queue_channel"
        private const val PROGRESS_NOTIFICATION_ID = 1001
        private const val SUMMARY_NOTIFICATION_ID = 1002
        private const val NOTIFY_THROTTLE_MS = 500L
        private const val WAKE_LOCK_TIMEOUT_MS = 25 * 60 * 1000L

        const val ACTION_START_OR_SYNC = "com.lossless.videocutter.action.START_EXPORT_SERVICE"
        const val ACTION_CANCEL_CURRENT = "com.lossless.videocutter.action.CANCEL_CURRENT_EXPORT"

        fun startOrSync(context: Context) {
            val appCtx = context.applicationContext
            val intent = Intent(appCtx, ExportForegroundService::class.java).apply {
                action = ACTION_START_OR_SYNC
            }
            try {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    ContextCompatStarter.startForeground(appCtx, intent)
                } else {
                    appCtx.startService(intent)
                }
            } catch (e: SecurityException) {
                CrashLogger.recordNonFatal("StartFGS_Security", e)
            } catch (t: Throwable) {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && t is ForegroundServiceStartNotAllowedException) {
                    CrashLogger.recordNonFatal("StartFGS_NotAllowed", t)
                } else {
                    CrashLogger.recordNonFatal("StartFGS_Other", t)
                }
            }
        }

        private object ContextCompatStarter {
            fun startForeground(context: Context, intent: Intent) {
                androidx.core.content.ContextCompat.startForegroundService(context, intent)
            }
        }
    }
}
