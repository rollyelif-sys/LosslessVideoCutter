package com.lossless.videocutter.engine

import android.content.Context
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

/**
 * 统一临时导出缓存隔离目录与冷启动孤儿文件自动大扫除：
 * - 所有临时导出文件统一存放在 `context.cacheDir/export_temp/export_<taskId>.mp4`；
 * - App 冷启动时自动清理不在活跃任务集合内的孤儿临时文件及历史遗留在 cacheDir 根目录的残余 .mp4/.tmp。
 */
object ExportTempCleaner {

    private const val EXPORT_TEMP_DIR_NAME = "export_temp"
    const val TOAST_THRESHOLD_BYTES = 10L * 1024L * 1024L // 10 MB
    private val backgroundCleanScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    fun getExportTempDir(context: Context): File {
        return File(context.cacheDir, EXPORT_TEMP_DIR_NAME).apply {
            if (!exists()) {
                runCatching { mkdirs() }
            }
        }
    }

    fun tempFileForTask(context: Context, taskId: String): File {
        val safeTag = sanitizeTaskId(taskId)
        return File(getExportTempDir(context), "export_${safeTag}.mp4")
    }

    suspend fun cleanOrphanTempFiles(
        context: Context,
        activeTaskIds: Set<String>
    ): Long = withContext(Dispatchers.IO) {
        val activeTags = activeTaskIds.map { sanitizeTaskId(it) }.toSet()
        var reclaimedBytes = 0L

        // 1. 清理 export_temp/ 目录下的所有孤儿文件
        val tempDir = File(context.cacheDir, EXPORT_TEMP_DIR_NAME)
        if (tempDir.exists() && tempDir.isDirectory) {
            tempDir.listFiles()?.forEach { file ->
                if (file.isFile) {
                    val fileTaskTag = extractTaskTagFromFileName(file.name)
                    if (fileTaskTag == null || fileTaskTag !in activeTags) {
                        val size = runCatching { file.length() }.getOrDefault(0L)
                        if (runCatching { file.delete() }.getOrDefault(false)) {
                            reclaimedBytes += size
                        }
                    }
                }
            }
        }

        // 2. 清理历史版本遗留在 cacheDir 根目录的导出 .mp4 / .tmp 残余文件
        context.cacheDir.listFiles()?.forEach { file ->
            if (!file.isFile) return@forEach
            val name = file.name.lowercase()
            val isLegacyExportTemp = name.startsWith("lossless_mux_") ||
                name.startsWith("export_stage_") ||
                name.startsWith("export_") ||
                name.endsWith(".tmp")
            if (isLegacyExportTemp && (name.endsWith(".mp4") || name.endsWith(".tmp"))) {
                val fileTaskTag = extractTaskTagFromFileName(file.name)
                if (fileTaskTag == null || fileTaskTag !in activeTags) {
                    val size = runCatching { file.length() }.getOrDefault(0L)
                    if (runCatching { file.delete() }.getOrDefault(false)) {
                        reclaimedBytes += size
                    }
                }
            }
        }

        reclaimedBytes
    }

    private fun sanitizeTaskId(taskId: String): String {
        return taskId.replace(Regex("[^a-zA-Z0-9_-]"), "").ifEmpty { "unknown" }
    }

    private fun extractTaskTagFromFileName(fileName: String): String? {
        val base = fileName.substringBeforeLast('.')
        return when {
            base.startsWith("export_stage_") -> base.removePrefix("export_stage_")
            base.startsWith("lossless_mux_") -> base.removePrefix("lossless_mux_")
            base.startsWith("export_") -> base.removePrefix("export_")
            else -> null
        }?.takeIf { it.isNotBlank() }
    }

    /**
     * 统计 App 私有目录中全部可清理缓存总占用（缩略图磁盘缓存 + export_temp 非活跃/残余缓存 + 草稿文件）。
     */
    suspend fun calculateTotalPrivateCacheBytes(context: Context): Long = withContext(Dispatchers.IO) {
        val appCtx = context.applicationContext
        var total = ThumbnailCacheManager.calculateDiskCacheBytes(appCtx)

        val tempDir = File(appCtx.cacheDir, EXPORT_TEMP_DIR_NAME)
        if (tempDir.exists() && tempDir.isDirectory) {
            total += tempDir.listFiles()?.filter { it.isFile }?.sumOf { runCatching { it.length() }.getOrDefault(0L) } ?: 0L
        }

        appCtx.cacheDir.listFiles()?.forEach { file ->
            if (!file.isFile) return@forEach
            val name = file.name.lowercase()
            val isLegacyExportTemp = name.startsWith("lossless_mux_") ||
                name.startsWith("export_stage_") ||
                name.startsWith("export_") ||
                name.endsWith(".tmp")
            if (isLegacyExportTemp && (name.endsWith(".mp4") || name.endsWith(".tmp"))) {
                total += runCatching { file.length() }.getOrDefault(0L)
            }
        }

        val draftFile = File(appCtx.filesDir, "editor_draft.json")
        if (draftFile.exists() && draftFile.isFile) {
            total += runCatching { draftFile.length() }.getOrDefault(0L)
        }

        total
    }

    /**
     * 一键清理所有私有缓存与草稿（严格跳过正在 RUNNING / QUEUED 的活跃任务临时文件，绝不删任何已导出成品）。
     */
    suspend fun cleanAllPrivateCaches(
        context: Context,
        activeTaskIds: Set<String>,
        clearDraft: Boolean
    ): Long = withContext(Dispatchers.IO) {
        val appCtx = context.applicationContext
        var reclaimed = 0L
        reclaimed += ThumbnailCacheManager.clearMemoryAndDiskCache(appCtx)
        reclaimed += cleanOrphanTempFiles(appCtx, activeTaskIds)
        if (clearDraft) {
            val draftFile = File(appCtx.filesDir, "editor_draft.json")
            if (draftFile.exists()) {
                reclaimed += runCatching { draftFile.length() }.getOrDefault(0L)
            }
            EditorDraftStore.clearDraftSync(appCtx)
        }
        reclaimed
    }

    /**
     * 在应用级独立 IO 协程中执行退出/切后台自动清痕，避免随 ViewModel 销毁被中途取消。
     * 清理缩略图缓存、非活跃导出临时文件及已完成历史任务记录，绝不触碰已导出成品或活跃任务。
     */
    fun launchAutoCleanInBackground(context: Context) {
        val appCtx = context.applicationContext
        backgroundCleanScope.launch {
            val activeIds = ExportQueueManager.getActiveTaskIds()
            if (activeIds.isNotEmpty()) return@launch
            runCatching { ThumbnailCacheManager.clearMemoryAndDiskCache(appCtx) }
            runCatching { cleanOrphanTempFiles(appCtx, activeIds) }
            runCatching { ExportQueueManager.clearFinishedTasks() }
        }
    }
}
