package com.lossless.videocutter.util

import android.app.ActivityManager
import android.content.Context
import android.content.Intent
import android.os.Build
import androidx.core.content.FileProvider
import java.io.File
import java.io.FileOutputStream
import java.io.PrintWriter
import java.io.StringWriter
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

data class SessionLogInfo(
    val fileName: String,
    val displayTitle: String,
    val sizeBytes: Long,
    val lastModifiedMs: Long,
    val file: File
)

/**
 * 100% 离线轻量级「剪辑与导出会话诊断日志」系统：
 * - 按「每轮剪辑」独立落盘至 `filesDir/session_logs/session_yyyyMMdd_HHmmss.log`，自动保留最近 5 轮；
 * - 单线程异步追加写入，绝不阻塞主线程或播放预览，单文件上限 256KB 防爆；
 * - 支持一键复制全文或通过 FileProvider 系统分享 .log 文件，方便用户直接转发排查问题。
 */
object SessionLogger {

    private const val LOG_DIR_NAME = "session_logs"
    private const val MAX_SESSION_FILES = 5
    private const val MAX_FILE_BYTES = 256 * 1024L
    private const val MAX_READ_CHARS = 180_000

    private val writerExecutor = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "SessionLoggerIO").apply { isDaemon = true }
    }

    @Volatile
    private var appContext: Context? = null

    @Volatile
    private var currentSessionFile: File? = null

    @Volatile
    private var currentFileTruncated: Boolean = false

    fun init(context: Context) {
        appContext = context.applicationContext
        startNewSession("应用启动")
    }

    /**
     * 开启新一轮日志（冷启动、重选全新视频时调用），自动清理超出最近 5 轮的旧日志。
     */
    fun startNewSession(reason: String) {
        val ctx = appContext ?: return
        val nowMs = System.currentTimeMillis()
        writerExecutor.execute {
            runCatching {
                val dir = getLogDir(ctx)
                val tsName = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date(nowMs))
                var candidate = File(dir, "session_${tsName}.log")
                var suffix = 1
                while (candidate.exists() && suffix < 20) {
                    candidate = File(dir, "session_${tsName}_${suffix}.log")
                    suffix++
                }
                currentSessionFile = candidate
                currentFileTruncated = false

                val header = buildSessionHeader(ctx, reason, nowMs)
                writeLineLocked(candidate, header)
                pruneOldSessionsLocked(dir)
            }
        }
    }

    fun log(category: String, message: String) {
        val ctx = appContext ?: return
        val ts = SimpleDateFormat("HH:mm:ss.SSS", Locale.US).format(Date())
        val safeMsg = message.replace('\r', ' ').take(1200)
        val line = "[$ts][$category] $safeMsg\n"
        writerExecutor.execute {
            runCatching {
                val file = ensureSessionFileLocked(ctx) ?: return@runCatching
                writeLineLocked(file, line)
            }
        }
    }

    fun logError(category: String, message: String, throwable: Throwable? = null) {
        val ctx = appContext ?: return
        val ts = SimpleDateFormat("HH:mm:ss.SSS", Locale.US).format(Date())
        val sb = StringBuilder(512)
        sb.append("[$ts][ERR/$category] ").append(message.take(800)).append('\n')
        if (throwable != null) {
            val sw = StringWriter()
            throwable.printStackTrace(PrintWriter(sw))
            sb.append(sw.toString().take(4000)).append('\n')
        }
        val payload = sb.toString()
        writerExecutor.execute {
            runCatching {
                val file = ensureSessionFileLocked(ctx) ?: return@runCatching
                writeLineLocked(file, payload)
            }
        }
    }

    fun flushSync() {
        runCatching {
            writerExecutor.submit { }.get(800L, TimeUnit.MILLISECONDS)
        }
    }

    fun listSessions(context: Context): List<SessionLogInfo> {
        flushSync()
        val dir = getLogDir(context.applicationContext)
        val files = dir.listFiles { f -> f.isFile && f.name.endsWith(".log") } ?: return emptyList()
        val displayFmt = SimpleDateFormat("MM-dd HH:mm:ss", Locale.US)
        return files
            .sortedByDescending { it.lastModified() }
            .mapIndexed { idx, file ->
                val tag = if (idx == 0) "本轮 · " else ""
                val timeStr = displayFmt.format(Date(file.lastModified()))
                SessionLogInfo(
                    fileName = file.name,
                    displayTitle = "$tag$timeStr",
                    sizeBytes = file.length(),
                    lastModifiedMs = file.lastModified(),
                    file = file
                )
            }
    }

    fun readSession(file: File): String {
        flushSync()
        return runCatching {
            if (!file.exists() || file.length() <= 0L) return@runCatching "（日志为空）"
            file.readText(Charsets.UTF_8).take(MAX_READ_CHARS)
        }.getOrDefault("（读取日志失败）")
    }

    fun clearAll(context: Context) {
        val ctx = context.applicationContext
        appContext = ctx
        flushSync()
        writerExecutor.execute {
            runCatching {
                val dir = getLogDir(ctx)
                dir.listFiles()?.forEach { f ->
                    if (f.isFile) runCatching { f.delete() }
                }
                currentSessionFile = null
                currentFileTruncated = false
            }
        }
        startNewSession("手动清空后新建")
    }

    fun buildShareIntent(context: Context, file: File): Intent? {
        flushSync()
        if (!file.exists() || file.length() <= 0L) return null
        return runCatching {
            val authority = "${context.packageName}.fileprovider"
            val contentUri = FileProvider.getUriForFile(context, authority, file)
            Intent(Intent.ACTION_SEND).apply {
                type = "text/plain"
                putExtra(Intent.EXTRA_SUBJECT, "LosslessVideoCutter 剪辑导出日志 (${file.name})")
                putExtra(Intent.EXTRA_STREAM, contentUri)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
        }.getOrNull()
    }

    private fun getLogDir(context: Context): File {
        return File(context.filesDir, LOG_DIR_NAME).apply {
            if (!exists()) runCatching { mkdirs() }
        }
    }

    private fun ensureSessionFileLocked(context: Context): File? {
        val existing = currentSessionFile
        if (existing != null && existing.exists()) return existing
        val dir = getLogDir(context)
        val tsName = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
        val created = File(dir, "session_${tsName}.log")
        currentSessionFile = created
        currentFileTruncated = false
        writeLineLocked(created, buildSessionHeader(context, "自动初始化", System.currentTimeMillis()))
        pruneOldSessionsLocked(dir)
        return created
    }

    private fun writeLineLocked(file: File, text: String) {
        if (currentFileTruncated) return
        if (file.exists() && file.length() >= MAX_FILE_BYTES) {
            currentFileTruncated = true
            runCatching {
                FileOutputStream(file, true).use { out ->
                    out.write("\n[SessionLogger] 已达到单轮日志上限(256KB)，后续记录已省略。\n".toByteArray(Charsets.UTF_8))
                }
            }
            return
        }
        FileOutputStream(file, true).use { out ->
            out.write(text.toByteArray(Charsets.UTF_8))
        }
    }

    private fun pruneOldSessionsLocked(dir: File) {
        val files = dir.listFiles { f -> f.isFile && f.name.endsWith(".log") } ?: return
        if (files.size <= MAX_SESSION_FILES) return
        val sorted = files.sortedByDescending { it.lastModified() }
        for (i in MAX_SESSION_FILES until sorted.size) {
            runCatching { sorted[i].delete() }
        }
    }

    private fun buildSessionHeader(context: Context, reason: String, nowMs: Long): String {
        val pkgInfo = runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                context.packageManager.getPackageInfo(
                    context.packageName,
                    android.content.pm.PackageManager.PackageInfoFlags.of(0)
                )
            } else {
                @Suppress("DEPRECATION")
                context.packageManager.getPackageInfo(context.packageName, 0)
            }
        }.getOrNull()
        val versionName = pkgInfo?.versionName ?: "unknown"
        val versionCode = pkgInfo?.let {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) it.longVersionCode else {
                @Suppress("DEPRECATION")
                it.versionCode.toLong()
            }
        } ?: -1L

        val memInfo = ActivityManager.MemoryInfo()
        val am = context.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager
        runCatching { am?.getMemoryInfo(memInfo) }
        val availMb = memInfo.availMem / (1024L * 1024L)
        val totalMb = memInfo.totalMem / (1024L * 1024L)
        val timeStr = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).format(Date(nowMs))

        return buildString {
            appendLine("=== LosslessVideoCutter 剪辑与导出诊断日志 ===")
            appendLine("会话开始: $timeStr ($reason)")
            appendLine("应用版本: v$versionName (code=$versionCode)")
            appendLine("设备型号: ${Build.MANUFACTURER} ${Build.MODEL} / Android ${Build.VERSION.RELEASE} (API ${Build.VERSION.SDK_INT})")
            appendLine("系统内存: 可用 ${availMb}MB / 总计 ${totalMb}MB")
            appendLine("--------------------------------------------")
        }
    }
}
