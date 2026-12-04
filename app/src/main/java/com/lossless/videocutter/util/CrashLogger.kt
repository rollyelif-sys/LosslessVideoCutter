package com.lossless.videocutter.util

import android.app.ActivityManager
import android.content.Context
import android.os.Build
import java.io.File
import java.io.PrintWriter
import java.io.StringWriter
import java.text.SimpleDateFormat
import java.util.ArrayDeque
import java.util.Date
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 100% 离线轻量级全局崩溃日志捕手：
 * - 在 Application.onCreate 最早期幂等注册 Thread.setDefaultUncaughtExceptionHandler；
 * - 捕获未处理异常时同步落盘至 `filesDir/last_crash.log`（含时间、机型、Android 版本、内存、最近操作面包屑与完整堆栈）；
 * - 下次启动自动检测未读崩溃日志并弹出简洁展示/复制弹窗，且支持在设置页随时查看与清理。
 */
object CrashLogger {

    private const val CRASH_LOG_FILE_NAME = "last_crash.log"
    private const val PREF_NAME = "lossless_crash_logger_prefs"
    private const val KEY_UNREAD_CRASH = "has_unread_crash_log"
    private const val MAX_BREADCRUMBS = 24
    private const val MAX_LOG_CHARS = 120_000

    private val installed = AtomicBoolean(false)
    private val breadcrumbLock = Any()
    private val breadcrumbs = ArrayDeque<String>(MAX_BREADCRUMBS + 2)

    @Volatile
    private var appContext: Context? = null

    fun install(context: Context) {
        val appCtx = context.applicationContext
        appContext = appCtx
        if (!installed.compareAndSet(false, true)) return

        val previousHandler = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, throwable ->
            runCatching {
                writeCrashReportSync(appCtx, thread, throwable)
            }
            if (previousHandler != null) {
                previousHandler.uncaughtException(thread, throwable)
            } else {
                android.os.Process.killProcess(android.os.Process.myPid())
            }
        }
    }

    /**
     * 记录轻量操作面包屑（线程安全、零 IO、不抛异常）。
     */
    fun recordBreadcrumb(event: String) {
        runCatching {
            val ts = SimpleDateFormat("HH:mm:ss.SSS", Locale.US).format(Date())
            val line = "[$ts] ${event.take(120)}"
            synchronized(breadcrumbLock) {
                if (breadcrumbs.size >= MAX_BREADCRUMBS) {
                    breadcrumbs.removeFirst()
                }
                breadcrumbs.addLast(line)
            }
        }
    }

    /**
     * 记录已捕获的非致命高危异常到面包屑与当前会话日志（便于后续排查）。
     */
    fun recordNonFatal(tag: String, throwable: Throwable) {
        recordBreadcrumb("WARN($tag): ${throwable.javaClass.simpleName}: ${throwable.message?.take(80) ?: ""}")
        SessionLogger.logError("NonFatal/$tag", throwable.message ?: throwable.javaClass.simpleName, throwable)
    }

    fun hasUnreadCrashLog(context: Context): Boolean {
        return runCatching {
            val appCtx = context.applicationContext
            val file = File(appCtx.filesDir, CRASH_LOG_FILE_NAME)
            val unread = appCtx.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
                .getBoolean(KEY_UNREAD_CRASH, false)
            unread && file.exists() && file.length() > 0L
        }.getOrDefault(false)
    }

    fun hasAnyCrashLog(context: Context): Boolean {
        return runCatching {
            val file = File(context.applicationContext.filesDir, CRASH_LOG_FILE_NAME)
            file.exists() && file.length() > 0L
        }.getOrDefault(false)
    }

    fun readCrashLog(context: Context): String? {
        return runCatching {
            val file = File(context.applicationContext.filesDir, CRASH_LOG_FILE_NAME)
            if (!file.exists() || file.length() <= 0L) return@runCatching null
            file.readText(Charsets.UTF_8).take(MAX_LOG_CHARS)
        }.getOrNull()
    }

    fun markCrashLogRead(context: Context) {
        runCatching {
            context.applicationContext
                .getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
                .edit()
                .putBoolean(KEY_UNREAD_CRASH, false)
                .apply()
        }
    }

    fun clearCrashLog(context: Context) {
        runCatching {
            val appCtx = context.applicationContext
            val file = File(appCtx.filesDir, CRASH_LOG_FILE_NAME)
            if (file.exists()) file.delete()
            appCtx.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
                .edit()
                .putBoolean(KEY_UNREAD_CRASH, false)
                .apply()
        }
    }

    fun extractPreviewLines(fullLog: String, maxLines: Int = 38): String {
        val lines = fullLog.lineSequence().take(maxLines).toList()
        val preview = lines.joinToString("\n")
        return if (fullLog.length > preview.length + 10) {
            "$preview\n…（已省略剩余堆栈，点击「一键复制完整日志」获取全部内容）"
        } else {
            preview
        }
    }

    private fun writeCrashReportSync(context: Context, thread: Thread, throwable: Throwable) {
        val nowStr = SimpleDateFormat("yyyy-MM-dd HH:mm:ss.SSS", Locale.US).format(Date())
        val appVersion = runCatching {
            val pm = context.packageManager
            val pkgInfo = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                pm.getPackageInfo(context.packageName, android.content.pm.PackageManager.PackageInfoFlags.of(0))
            } else {
                @Suppress("DEPRECATION")
                pm.getPackageInfo(context.packageName, 0)
            }
            val verCode = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                pkgInfo.longVersionCode
            } else {
                @Suppress("DEPRECATION")
                pkgInfo.versionCode.toLong()
            }
            "${pkgInfo.versionName ?: "unknown"} (code=$verCode)"
        }.getOrDefault("unknown")

        val rt = Runtime.getRuntime()
        val jvmUsedMb = (rt.totalMemory() - rt.freeMemory()) / (1024L * 1024L)
        val jvmMaxMb = rt.maxMemory() / (1024L * 1024L)
        val sysMemText = runCatching {
            val am = context.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager
            val mi = ActivityManager.MemoryInfo()
            if (am != null) {
                am.getMemoryInfo(mi)
                val availMb = mi.availMem / (1024L * 1024L)
                val totalMb = mi.totalMem / (1024L * 1024L)
                "avail=${availMb}MB / total=${totalMb}MB, lowMemory=${mi.lowMemory}"
            } else {
                "unavailable"
            }
        }.getOrDefault("unavailable")

        val crumbsSnapshot = synchronized(breadcrumbLock) { breadcrumbs.toList() }

        val sw = StringWriter()
        val pw = PrintWriter(sw)
        pw.println("=== LosslessVideoCutter Crash Report ===")
        pw.println("Time: $nowStr")
        pw.println("AppVersion: $appVersion")
        pw.println("Device: ${Build.MANUFACTURER} ${Build.MODEL} (Brand=${Build.BRAND}, Product=${Build.PRODUCT})")
        pw.println("Android: ${Build.VERSION.RELEASE} (API ${Build.VERSION.SDK_INT}), ABIs=${Build.SUPPORTED_ABIS.joinToString(",")}")
        pw.println("Memory: JVM=${jvmUsedMb}MB / ${jvmMaxMb}MB | System: $sysMemText")
        pw.println("Thread: ${thread.name} (id=${thread.id})")
        pw.println()
        pw.println("--- Recent Breadcrumbs (${crumbsSnapshot.size}) ---")
        if (crumbsSnapshot.isEmpty()) {
            pw.println("(none)")
        } else {
            crumbsSnapshot.forEach { pw.println(it) }
        }
        pw.println()
        pw.println("--- Stacktrace ---")
        throwable.printStackTrace(pw)
        pw.flush()

        val reportText = sw.toString().take(MAX_LOG_CHARS)
        val outFile = File(context.filesDir, CRASH_LOG_FILE_NAME)
        outFile.writeText(reportText, Charsets.UTF_8)

        context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
            .edit()
            .putBoolean(KEY_UNREAD_CRASH, true)
            .commit()
    }
}
