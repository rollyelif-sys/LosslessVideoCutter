package com.lossless.videocutter.util

import android.content.Context
import android.os.Environment
import com.lossless.videocutter.engine.MediaStoreExporter

/**
 * 应用轻量设置持久化（SharedPreferences）：
 * - 视频导出相册（规范化 RELATIVE_PATH，仅允许 Movies/ 或 DCIM/，默认 Movies/无损剪辑/）；
 * - 导出完成后自动清理源视频开关（默认关闭）；
 * - 退出/切后台时自动清理缩略图缓存与已完成任务记录开关（默认关闭）；
 * - 兼容硬件转码时自动 HDR 转 SDR 开关（默认关闭）。
 */
object AppPreferences {

    private const val PREF_NAME = "lossless_cutter_settings"

    // 新版相册导出配置键
    private const val KEY_EXPORT_ALBUM_NAME = "export_album_name"
    private const val KEY_EXPORT_ALBUM_REL_PATH = "export_album_relative_path"

    // 历史遗留 SAF 键（自动平滑清理迁移，防止旧配置干扰）
    private const val LEGACY_KEY_CUSTOM_EXPORT_TREE_URI = "custom_export_tree_uri"
    private const val LEGACY_KEY_CUSTOM_EXPORT_DISPLAY_PATH = "custom_export_display_path"

    private const val KEY_AUTO_CLEAN_ON_EXIT = "auto_clean_on_exit"
    private const val KEY_HDR_TO_SDR_ENABLED = "hdr_to_sdr_enabled"
    private const val KEY_AUTO_CLEAN_SOURCE_AFTER_EXPORT = "auto_clean_source_after_export"

    const val DEFAULT_EXPORT_ALBUM_NAME = "Movies / ${MediaStoreExporter.OUTPUT_SUBFOLDER}"
    val DEFAULT_EXPORT_ALBUM_REL_PATH = "${Environment.DIRECTORY_MOVIES}/${MediaStoreExporter.OUTPUT_SUBFOLDER}/"

    private fun prefs(context: Context) =
        context.applicationContext.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)

    /**
     * 平滑迁移：若存在历史 SAF 目录残留配置，自动清理切回新版相册模式。
     */
    private fun migrateLegacySafIfNeeded(context: Context) {
        runCatching {
            val sp = prefs(context)
            if (sp.contains(LEGACY_KEY_CUSTOM_EXPORT_TREE_URI) || sp.contains(LEGACY_KEY_CUSTOM_EXPORT_DISPLAY_PATH)) {
                sp.edit()
                    .remove(LEGACY_KEY_CUSTOM_EXPORT_TREE_URI)
                    .remove(LEGACY_KEY_CUSTOM_EXPORT_DISPLAY_PATH)
                    .apply()
            }
        }
    }

    /**
     * 获取当前规范化的导出相册 RELATIVE_PATH（保证以 Movies/ 或 DCIM/ 开头且以 / 结尾）。
     */
    fun getExportAlbumRelativePath(context: Context): String {
        migrateLegacySafIfNeeded(context)
        return runCatching {
            val saved = prefs(context).getString(KEY_EXPORT_ALBUM_REL_PATH, null)
            normalizeWritableRelativePath(saved) ?: DEFAULT_EXPORT_ALBUM_REL_PATH
        }.getOrDefault(DEFAULT_EXPORT_ALBUM_REL_PATH)
    }

    /**
     * 获取当前已选导出相册的直观显示名（例如 `Movies / 无损剪辑`、`DCIM / Camera`）。
     */
    fun getExportAlbumDisplayName(context: Context): String {
        migrateLegacySafIfNeeded(context)
        return runCatching {
            val savedName = prefs(context).getString(KEY_EXPORT_ALBUM_NAME, null)?.takeIf { it.isNotBlank() }
            if (savedName != null) {
                savedName
            } else {
                formatRelativePathAsDisplayName(getExportAlbumRelativePath(context))
            }
        }.getOrDefault(DEFAULT_EXPORT_ALBUM_NAME)
    }

    fun isUsingCustomExportAlbum(context: Context): Boolean {
        val current = getExportAlbumRelativePath(context)
        return !current.equals(DEFAULT_EXPORT_ALBUM_REL_PATH, ignoreCase = true)
    }

    fun setExportAlbum(context: Context, displayName: String, relativePath: String): Pair<String, String> {
        val normalizedPath = normalizeWritableRelativePath(relativePath) ?: DEFAULT_EXPORT_ALBUM_REL_PATH
        val finalName = displayName.trim().ifEmpty { formatRelativePathAsDisplayName(normalizedPath) }
        runCatching {
            prefs(context).edit()
                .putString(KEY_EXPORT_ALBUM_NAME, finalName)
                .putString(KEY_EXPORT_ALBUM_REL_PATH, normalizedPath)
                .remove(LEGACY_KEY_CUSTOM_EXPORT_TREE_URI)
                .remove(LEGACY_KEY_CUSTOM_EXPORT_DISPLAY_PATH)
                .apply()
        }
        return finalName to normalizedPath
    }

    fun resetExportAlbumToDefault(context: Context) {
        runCatching {
            prefs(context).edit()
                .remove(KEY_EXPORT_ALBUM_NAME)
                .remove(KEY_EXPORT_ALBUM_REL_PATH)
                .remove(LEGACY_KEY_CUSTOM_EXPORT_TREE_URI)
                .remove(LEGACY_KEY_CUSTOM_EXPORT_DISPLAY_PATH)
                .apply()
        }
    }

    /**
     * 过滤新建相册名中的非法路径字符，防止路径穿越或 MediaStore 写入报错。
     */
    fun sanitizeAlbumName(raw: String): String {
        return raw
            .replace(Regex("[\\\\/:*?\"<>|\\r\\n\\t]"), "")
            .replace("..", "")
            .trim()
            .trim('.')
            .take(36)
    }

    /**
     * 校验并规范化为 Android MediaStore.Video 允许直接写入的 RELATIVE_PATH（Movies/ 或 DCIM/，且以 / 结尾）。
     */
    fun normalizeWritableRelativePath(raw: String?): String? {
        if (raw.isNullOrBlank()) return null
        val cleaned = raw
            .replace('\\', '/')
            .trim()
            .trimStart('/')
            .replace(Regex("/+"), "/")
        if (cleaned.contains("..")) return null

        val segments = cleaned.split('/').filter { it.isNotBlank() }
        if (segments.isEmpty()) return null

        val root = when {
            segments[0].equals(Environment.DIRECTORY_MOVIES, ignoreCase = true) -> Environment.DIRECTORY_MOVIES
            segments[0].equals(Environment.DIRECTORY_DCIM, ignoreCase = true) -> Environment.DIRECTORY_DCIM
            else -> return null
        }

        val subSegments = segments.drop(1)
            .map { sanitizeAlbumName(it) }
            .filter { it.isNotBlank() }

        return if (subSegments.isEmpty()) {
            "$root/"
        } else {
            "$root/${subSegments.joinToString("/")}/"
        }
    }

    fun formatRelativePathAsDisplayName(relativePath: String): String {
        val parts = relativePath.trim('/').split('/').filter { it.isNotBlank() }
        return when {
            parts.isEmpty() -> DEFAULT_EXPORT_ALBUM_NAME
            parts.size == 1 -> "${parts[0]} / 根目录"
            else -> "${parts.first()} / ${parts.drop(1).joinToString("/")}"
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
}
