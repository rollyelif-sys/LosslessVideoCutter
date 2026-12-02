package com.lossless.videocutter.util

import android.content.Context
import android.net.Uri
import android.provider.DocumentsContract
import androidx.documentfile.provider.DocumentFile

/**
 * 应用轻量设置持久化（SharedPreferences）：
 * - 自定义 SAF 独立导出目录（treeUri 及可读路径）；
 * - 退出/切后台时自动清理缩略图缓存与已完成任务记录开关（默认关闭）。
 */
object AppPreferences {

    private const val PREF_NAME = "lossless_cutter_settings"
    private const val KEY_CUSTOM_EXPORT_TREE_URI = "custom_export_tree_uri"
    private const val KEY_CUSTOM_EXPORT_DISPLAY_PATH = "custom_export_display_path"
    private const val KEY_AUTO_CLEAN_ON_EXIT = "auto_clean_on_exit"
    private const val KEY_HDR_TO_SDR_ENABLED = "hdr_to_sdr_enabled"
    private const val KEY_AUTO_CLEAN_SOURCE_AFTER_EXPORT = "auto_clean_source_after_export"

    const val DEFAULT_EXPORT_DISPLAY_LABEL = "系统相册 · Movies/无损剪辑"

    private fun prefs(context: Context) =
        context.applicationContext.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)

    fun getCustomExportTreeUri(context: Context): Uri? {
        return runCatching {
            val raw = prefs(context).getString(KEY_CUSTOM_EXPORT_TREE_URI, null)
            raw?.takeIf { it.isNotBlank() }?.let { Uri.parse(it) }
        }.getOrNull()
    }

    fun getCustomExportDisplayPath(context: Context): String? {
        return runCatching {
            prefs(context).getString(KEY_CUSTOM_EXPORT_DISPLAY_PATH, null)
                ?.takeIf { it.isNotBlank() }
        }.getOrNull()
    }

    fun setCustomExportTree(context: Context, treeUri: Uri): String {
        val displayPath = resolveTreeDisplayPath(context, treeUri)
        runCatching {
            prefs(context).edit()
                .putString(KEY_CUSTOM_EXPORT_TREE_URI, treeUri.toString())
                .putString(KEY_CUSTOM_EXPORT_DISPLAY_PATH, displayPath)
                .apply()
        }
        return displayPath
    }

    fun clearCustomExportTree(context: Context) {
        runCatching {
            prefs(context).edit()
                .remove(KEY_CUSTOM_EXPORT_TREE_URI)
                .remove(KEY_CUSTOM_EXPORT_DISPLAY_PATH)
                .apply()
        }
    }

    fun isAutoCleanOnExitEnabled(context: Context): Boolean {
        return runCatching { prefs(context).getBoolean(KEY_AUTO_CLEAN_ON_EXIT, false) }.getOrDefault(false)
    }

    fun setAutoCleanOnExitEnabled(context: Context, enabled: Boolean) {
        runCatching {
            prefs(context).edit()
                .putBoolean(KEY_AUTO_CLEAN_ON_EXIT, enabled)
                .apply()
        }
    }

    fun isHdrToSdrEnabled(context: Context): Boolean {
        return runCatching { prefs(context).getBoolean(KEY_HDR_TO_SDR_ENABLED, false) }.getOrDefault(false)
    }

    fun setHdrToSdrEnabled(context: Context, enabled: Boolean) {
        runCatching {
            prefs(context).edit()
                .putBoolean(KEY_HDR_TO_SDR_ENABLED, enabled)
                .apply()
        }
    }

    fun isAutoCleanSourceAfterExportEnabled(context: Context): Boolean {
        return runCatching { prefs(context).getBoolean(KEY_AUTO_CLEAN_SOURCE_AFTER_EXPORT, false) }.getOrDefault(false)
    }

    fun setAutoCleanSourceAfterExportEnabled(context: Context, enabled: Boolean) {
        runCatching {
            prefs(context).edit()
                .putBoolean(KEY_AUTO_CLEAN_SOURCE_AFTER_EXPORT, enabled)
                .apply()
        }
    }

    /**
     * 校验已配置的自定义 SAF 导出目录是否仍持有持久化写入权限且目录真实存在可写。
     */
    fun isCustomExportTreeValid(context: Context, treeUri: Uri): Boolean {
        val hasPersistedWrite = runCatching {
            context.contentResolver.persistedUriPermissions.any { perm ->
                perm.uri == treeUri && perm.isWritePermission
            }
        }.getOrDefault(false)
        if (!hasPersistedWrite) return false

        val doc = runCatching { DocumentFile.fromTreeUri(context, treeUri) }.getOrNull()
        return doc != null && doc.exists() && doc.isDirectory && doc.canWrite()
    }

    /**
     * 将 SAF 树形 Uri 格式化为用户易读的本地目录路径（例如 `内部存储/Download/无损成品`）。
     */
    fun resolveTreeDisplayPath(context: Context, treeUri: Uri): String {
        val docId = runCatching { DocumentsContract.getTreeDocumentId(treeUri) }.getOrNull()
        if (!docId.isNullOrBlank()) {
            val parts = docId.split(':', limit = 2)
            if (parts.size == 2) {
                val volume = parts[0]
                val relPath = parts[1].trim('/')
                val prefix = if (volume.equals("primary", ignoreCase = true)) "内部存储" else volume
                return if (relPath.isNotEmpty()) "$prefix/$relPath" else prefix
            }
        }
        val docName = runCatching { DocumentFile.fromTreeUri(context, treeUri)?.name }.getOrNull()
        return docName?.takeIf { it.isNotBlank() } ?: "自定义本地文件夹"
    }
}
