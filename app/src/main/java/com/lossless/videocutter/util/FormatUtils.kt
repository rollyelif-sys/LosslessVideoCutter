package com.lossless.videocutter.util

import java.util.Locale

object FormatUtils {

    /**
     * 精确到 0.1 秒的时间格式化：HH:MM:SS.d，例如 00:12:34.5
     */
    fun formatTimePrecise(ms: Long): String {
        val safeMs = ms.coerceAtLeast(0L)
        val totalTenths = safeMs / 100L
        val tenths = (totalTenths % 10L).toInt()
        val totalSeconds = totalTenths / 10L
        val seconds = (totalSeconds % 60L).toInt()
        val minutes = ((totalSeconds / 60L) % 60L).toInt()
        val hours = (totalSeconds / 3600L).toInt()
        return String.format(Locale.US, "%02d:%02d:%02d.%d", hours, minutes, seconds, tenths)
    }

    /**
     * 简洁时长格式：如 12分34.5秒 或 34.5秒
     */
    fun formatDurationChinese(ms: Long): String {
        val safeMs = ms.coerceAtLeast(0L)
        val totalTenths = safeMs / 100L
        val tenths = (totalTenths % 10L).toInt()
        val totalSeconds = totalTenths / 10L
        val seconds = (totalSeconds % 60L).toInt()
        val minutes = ((totalSeconds / 60L) % 60L).toInt()
        val hours = (totalSeconds / 3600L).toInt()
        return when {
            hours > 0 -> String.format(Locale.US, "%d小时%02d分%02d.%d秒", hours, minutes, seconds, tenths)
            minutes > 0 -> String.format(Locale.US, "%d分%02d.%d秒", minutes, seconds, tenths)
            else -> String.format(Locale.US, "%d.%d秒", seconds, tenths)
        }
    }

    fun formatFileSizeMb(bytes: Long): String {
        val mb = bytes.coerceAtLeast(0L) / (1024.0 * 1024.0)
        return if (mb >= 100.0) {
            String.format(Locale.US, "%.1f MB", mb)
        } else {
            String.format(Locale.US, "%.2f MB", mb)
        }
    }

    fun formatBitrateMbps(bps: Long): String {
        val mbps = bps.coerceAtLeast(0L) / 1_000_000.0
        return String.format(Locale.US, "%.2f Mbps", mbps)
    }

    fun formatElapsedSeconds(ms: Long): String {
        val seconds = ms.coerceAtLeast(1L) / 1000.0
        return String.format(Locale.US, "%.2f 秒", seconds)
    }
}
