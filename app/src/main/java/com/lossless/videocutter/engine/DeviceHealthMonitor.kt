package com.lossless.videocutter.engine

import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.BatteryManager
import android.os.Build
import android.os.Environment
import android.os.PowerManager
import android.os.StatFs
import android.provider.DocumentsContract
import com.lossless.videocutter.model.StoragePrecheckResult
import com.lossless.videocutter.util.AppPreferences
import java.io.File

/**
 * 设备健康监控：
 * 1. 入队前存储空间双份预检（兼顾 cacheDir 与外部相册共用分区，预留安全余量防写满失败）；
 * 2. 运行期热状态监测（Android 10+ PowerManager.currentThermalStatus + 电池温度广播双保险）。
 */
object DeviceHealthMonitor {

    private const val SAFETY_HEADROOM_BYTES = 300L * 1024L * 1024L // 300 MB 安全余量
    private const val SEVERE_TEMP_CELSIUS = 44.0f
    private const val CRITICAL_TEMP_CELSIUS = 47.0f

    enum class ThermalLevel {
        NORMAL,
        SEVERE,
        CRITICAL
    }

    data class ThermalSnapshot(
        val level: ThermalLevel,
        val batteryTempCelsius: Float?
    )

    /**
     * 入队前存储空间双份预检：
     * - 累加本次预计输出体积与队列中所有未完成任务预计占用体积；
     * - 正常缓存直写流程需预留 `总预计输出 × 2.2 + 300MB`；
     * - 若本次与队列均为纯无损模式且空间允许直写回退，则最低需 `总预计输出 × 1.2 + 300MB`。
     */
    fun checkStorageBeforeEnqueue(
        context: Context,
        newEstimatedBytes: Long,
        activePendingEstimatedBytes: Long,
        requiresCacheStaging: Boolean
    ): StoragePrecheckResult {
        val totalEstimated = (newEstimatedBytes.coerceAtLeast(0L) +
            activePendingEstimatedBytes.coerceAtLeast(0L)).coerceAtLeast(1024L * 1024L)

        val cacheUsable = queryUsableBytes(context.cacheDir.absolutePath)
        val externalUsable = runCatching {
            val extDir = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_MOVIES)
                ?: Environment.getExternalStorageDirectory()
            queryUsableBytes(extDir.absolutePath)
        }.getOrDefault(cacheUsable)
        val safTargetUsable = queryCustomSafTargetUsableBytes(context)

        // 综合内部缓存与目标输出存储卷（含自定义 SAF 目录所在卷），取最小可用空间作为保守值
        val candidates = listOf(cacheUsable, externalUsable, safTargetUsable).filter { it > 0L }
        val conservativeAvailable = candidates.minOrNull() ?: 0L

        val fullBufferRequired = (totalEstimated * 2.2).toLong() + SAFETY_HEADROOM_BYTES
        val directFallbackRequired = (totalEstimated * 1.2).toLong() + SAFETY_HEADROOM_BYTES

        val requiredBytes = if (requiresCacheStaging) {
            fullBufferRequired
        } else {
            directFallbackRequired
        }

        return StoragePrecheckResult(
            passed = conservativeAvailable >= requiredBytes,
            requiredBytes = if (conservativeAvailable >= fullBufferRequired) fullBufferRequired else requiredBytes,
            availableBytes = conservativeAvailable,
            estimatedOutputBytes = totalEstimated
        )
    }

    /**
     * 读取当前设备热状态与电池温度（°C）。
     */
    fun readThermalSnapshot(context: Context): ThermalSnapshot {
        val batteryTemp = readBatteryTempCelsius(context)

        var powerLevel = ThermalLevel.NORMAL
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val pm = context.getSystemService(Context.POWER_SERVICE) as? PowerManager
            val status = runCatching { pm?.currentThermalStatus ?: PowerManager.THERMAL_STATUS_NONE }
                .getOrDefault(PowerManager.THERMAL_STATUS_NONE)
            powerLevel = when {
                status >= PowerManager.THERMAL_STATUS_CRITICAL -> ThermalLevel.CRITICAL
                status >= PowerManager.THERMAL_STATUS_SEVERE -> ThermalLevel.SEVERE
                else -> ThermalLevel.NORMAL
            }
        }

        val tempLevel = when {
            batteryTemp != null && batteryTemp >= CRITICAL_TEMP_CELSIUS -> ThermalLevel.CRITICAL
            batteryTemp != null && batteryTemp >= SEVERE_TEMP_CELSIUS -> ThermalLevel.SEVERE
            else -> ThermalLevel.NORMAL
        }

        val combined = when {
            powerLevel == ThermalLevel.CRITICAL || tempLevel == ThermalLevel.CRITICAL -> ThermalLevel.CRITICAL
            powerLevel == ThermalLevel.SEVERE || tempLevel == ThermalLevel.SEVERE -> ThermalLevel.SEVERE
            else -> ThermalLevel.NORMAL
        }

        return ThermalSnapshot(
            level = combined,
            batteryTempCelsius = batteryTemp
        )
    }

    private fun readBatteryTempCelsius(context: Context): Float? {
        return runCatching {
            val intent = context.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
            val tenths = intent?.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, Int.MIN_VALUE)
                ?: Int.MIN_VALUE
            if (tenths != Int.MIN_VALUE && tenths > 0) tenths / 10f else null
        }.getOrNull()
    }

    private fun queryCustomSafTargetUsableBytes(context: Context): Long {
        val treeUri = AppPreferences.getCustomExportTreeUri(context) ?: return 0L
        return runCatching {
            val docId = DocumentsContract.getTreeDocumentId(treeUri) ?: return 0L
            val parts = docId.split(':', limit = 2)
            if (parts.isEmpty()) return 0L
            val volume = parts[0]
            if (volume.equals("primary", ignoreCase = true)) {
                queryUsableBytes(Environment.getExternalStorageDirectory().absolutePath)
            } else if (volume.isNotBlank()) {
                val mountDir = File("/storage/$volume")
                if (mountDir.exists() && mountDir.isDirectory) {
                    queryUsableBytes(mountDir.absolutePath)
                } else {
                    0L
                }
            } else {
                0L
            }
        }.getOrDefault(0L)
    }

    private fun queryUsableBytes(path: String): Long {
        return runCatching {
            val stat = StatFs(path)
            stat.availableBytes
        }.getOrDefault(0L)
    }
}
