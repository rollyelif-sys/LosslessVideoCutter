package com.lossless.videocutter.ui.components

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.lossless.videocutter.model.ExportMode
import com.lossless.videocutter.model.ExportTask
import com.lossless.videocutter.model.ExportTaskStatus
import com.lossless.videocutter.model.VideoInfo
import com.lossless.videocutter.util.FormatUtils
import kotlin.math.roundToInt

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun VideoInfoHeader(
    primaryVideo: VideoInfo?,
    sourceCount: Int,
    exportMode: ExportMode,
    outlierSegmentCount: Int,
    totalOriginalDurationMs: Long,
    totalOriginalSizeBytes: Long,
    isLoading: Boolean,
    exportTasks: List<ExportTask>,
    recentAllCompletedHighlight: Boolean,
    onOpenSpecOutlierSheet: () -> Unit,
    onOpenExportQueue: () -> Unit,
    onOpenSettings: () -> Unit,
    onOpenLocalPickerNew: () -> Unit,
    onOpenLocalPickerAppend: () -> Unit,
    onPickFromSaf: () -> Unit,
    modifier: Modifier = Modifier
) {
    Card(
        modifier = modifier.fillMaxWidth(),
        shape = RoundedCornerShape(16.dp),
        colors = CardDefaults.cardColors(
            containerColor = MaterialTheme.colorScheme.surfaceVariant
        )
    ) {
        Column(modifier = Modifier.padding(12.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    val title = when {
                        primaryVideo == null -> "无损视频剪辑"
                        sourceCount > 1 -> "多视频合并（$sourceCount 个源）· ${primaryVideo.displayName}"
                        else -> primaryVideo.displayName
                    }
                    Text(
                        text = title,
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.SemiBold,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        color = MaterialTheme.colorScheme.onSurface
                    )
                    if (primaryVideo == null) {
                        Spacer(modifier = Modifier.height(2.dp))
                        Text(
                            text = if (isLoading) "正在读取视频元数据…" else "纯原生流复制 · 边剪边导队列 · 100% 离线",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }

                Row(
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    modifier = Modifier.padding(start = 6.dp)
                ) {
                    ExportQueueStatusPill(
                        tasks = exportTasks,
                        recentAllCompletedHighlight = recentAllCompletedHighlight,
                        onClick = onOpenExportQueue
                    )

                    Surface(
                        shape = RoundedCornerShape(10.dp),
                        color = MaterialTheme.colorScheme.surface,
                        modifier = Modifier
                            .clip(RoundedCornerShape(10.dp))
                            .clickable(onClick = onOpenSettings)
                    ) {
                        Text(
                            text = "设置",
                            style = MaterialTheme.typography.labelSmall,
                            fontWeight = FontWeight.SemiBold,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.padding(horizontal = 8.dp, vertical = 6.dp)
                        )
                    }

                    if (primaryVideo != null) {
                        Button(
                            onClick = onOpenLocalPickerAppend,
                            enabled = !isLoading,
                            shape = RoundedCornerShape(10.dp),
                            contentPadding = PaddingValues(horizontal = 10.dp, vertical = 6.dp)
                        ) {
                            Text(text = "+ 添加视频", style = MaterialTheme.typography.labelMedium)
                        }
                        FilledTonalButton(
                            onClick = onOpenLocalPickerNew,
                            enabled = !isLoading,
                            shape = RoundedCornerShape(10.dp),
                            contentPadding = PaddingValues(horizontal = 8.dp, vertical = 6.dp)
                        ) {
                            Text(text = "重选", style = MaterialTheme.typography.labelMedium)
                        }
                    } else {
                        Button(
                            onClick = onOpenLocalPickerNew,
                            enabled = !isLoading,
                            shape = RoundedCornerShape(10.dp),
                            contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp)
                        ) {
                            Text(text = "选择视频", style = MaterialTheme.typography.labelLarge)
                        }
                        OutlinedButton(
                            onClick = onPickFromSaf,
                            enabled = !isLoading,
                            shape = RoundedCornerShape(10.dp),
                            contentPadding = PaddingValues(horizontal = 8.dp, vertical = 6.dp)
                        ) {
                            Text(text = "SAF", style = MaterialTheme.typography.labelMedium)
                        }
                    }
                }
            }

            if (primaryVideo != null) {
                Spacer(modifier = Modifier.height(8.dp))
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalArrangement = Arrangement.spacedBy(4.dp)
                ) {
                    ExportModeBadge(
                        exportMode = exportMode,
                        outlierSegmentCount = outlierSegmentCount,
                        onOpenSpecOutlierSheet = onOpenSpecOutlierSheet
                    )
                    InfoBadge(label = "原总长", value = FormatUtils.formatTimePrecise(totalOriginalDurationMs))
                    if (primaryVideo.effectiveWidth > 0 && primaryVideo.effectiveHeight > 0) {
                        InfoBadge(
                            label = "分辨率",
                            value = "${primaryVideo.effectiveWidth}×${primaryVideo.effectiveHeight}"
                        )
                    }
                    InfoBadge(label = "原总大小", value = FormatUtils.formatFileSizeMb(totalOriginalSizeBytes))
                    if (primaryVideo.averageBitrateBps > 0L) {
                        InfoBadge(
                            label = "码率",
                            value = FormatUtils.formatBitrateMbps(primaryVideo.averageBitrateBps)
                        )
                    }
                }
            }
        }
    }
}

/**
 * 顶部常驻「导出任务」状态胶囊：
 * - 有任务进行或排队时：迷你进度环 + `导出中 45% (1/3)`；
 * - 队列刚全部完成时：短暂绿色成功态 `✓ 已完成 (N)`；
 * - 空闲或存在历史记录时：常驻紧凑胶囊入口，点击打开导出任务列表。
 */
@Composable
private fun ExportQueueStatusPill(
    tasks: List<ExportTask>,
    recentAllCompletedHighlight: Boolean,
    onClick: () -> Unit
) {
    val runningTask = tasks.firstOrNull { it.status == ExportTaskStatus.RUNNING }
    val runningCount = if (runningTask != null) 1 else 0
    val queuedCount = tasks.count { it.status == ExportTaskStatus.QUEUED }
    val completedCount = tasks.count { it.status == ExportTaskStatus.COMPLETED }
    val failedCount = tasks.count { it.status == ExportTaskStatus.FAILED }
    val activeCount = runningCount + queuedCount

    val containerColor: Color
    val contentColor: Color
    val labelText: String

    when {
        activeCount > 0 -> {
            val pct = ((runningTask?.progress ?: 0f) * 100f).roundToInt().coerceIn(0, 100)
            val currentIdx = completedCount + 1
            val batchTotal = completedCount + activeCount
            containerColor = MaterialTheme.colorScheme.primaryContainer
            contentColor = MaterialTheme.colorScheme.onPrimaryContainer
            labelText = "导出中 $pct% ($currentIdx/$batchTotal)"
        }
        failedCount > 0 -> {
            containerColor = MaterialTheme.colorScheme.error.copy(alpha = 0.18f)
            contentColor = MaterialTheme.colorScheme.error
            labelText = "导出任务 ($failedCount 失败)"
        }
        recentAllCompletedHighlight && completedCount > 0 -> {
            containerColor = Color(0xFF14532D)
            contentColor = Color(0xFF4ADE80)
            labelText = "✓ 已完成 ($completedCount)"
        }
        completedCount > 0 -> {
            containerColor = MaterialTheme.colorScheme.surface
            contentColor = MaterialTheme.colorScheme.primary
            labelText = "导出任务 ($completedCount)"
        }
        else -> {
            containerColor = MaterialTheme.colorScheme.surface
            contentColor = MaterialTheme.colorScheme.onSurfaceVariant
            labelText = "导出任务"
        }
    }

    Surface(
        shape = RoundedCornerShape(50),
        color = containerColor,
        modifier = Modifier
            .clip(RoundedCornerShape(50))
            .clickable(onClick = onClick)
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 8.dp, vertical = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(5.dp)
        ) {
            if (activeCount > 0) {
                CircularProgressIndicator(
                    progress = { (runningTask?.progress ?: 0f).coerceIn(0.05f, 1f) },
                    modifier = Modifier.size(13.dp),
                    strokeWidth = 2.dp,
                    color = contentColor,
                    trackColor = contentColor.copy(alpha = 0.25f)
                )
            }
            Text(
                text = labelText,
                style = MaterialTheme.typography.labelSmall,
                fontWeight = FontWeight.SemiBold,
                maxLines = 1,
                color = contentColor
            )
        }
    }
}

@Composable
private fun ExportModeBadge(
    exportMode: ExportMode,
    outlierSegmentCount: Int,
    onOpenSpecOutlierSheet: () -> Unit
) {
    val isClickableOutlier = exportMode == ExportMode.COMPATIBLE_TRANSCODE && outlierSegmentCount > 0
    val (bgColor, textColor, labelText) = when {
        isClickableOutlier -> Triple(
            Color(0xFF7C2D12),
            Color(0xFFFDBA74),
            "兼容合并 · 发现 $outlierSegmentCount 个异类片段，点此处理 ▾"
        )
        exportMode == ExportMode.COMPATIBLE_TRANSCODE -> Triple(
            Color(0xFF7C2D12),
            Color(0xFFFDBA74),
            "兼容合并（后台硬件转码）"
        )
        exportMode == ExportMode.LOSSLESS_VIDEO_AUDIO_UNIFIED -> Triple(
            Color(0xFF14532D),
            Color(0xFF86EFAC),
            "极速无损直拷 · 视频无损，音频自动统一"
        )
        else -> Triple(
            Color(0xFF14532D),
            Color(0xFF4ADE80),
            "极速无损直拷"
        )
    }

    Surface(
        shape = RoundedCornerShape(8.dp),
        color = bgColor,
        modifier = if (isClickableOutlier) {
            Modifier
                .clip(RoundedCornerShape(8.dp))
                .clickable(onClick = onOpenSpecOutlierSheet)
        } else {
            Modifier
        }
    ) {
        Text(
            text = labelText,
            style = MaterialTheme.typography.labelSmall,
            fontWeight = FontWeight.Bold,
            color = textColor,
            modifier = Modifier.padding(horizontal = 8.dp, vertical = 3.dp)
        )
    }
}

@Composable
private fun InfoBadge(label: String, value: String) {
    Surface(
        shape = RoundedCornerShape(8.dp),
        color = MaterialTheme.colorScheme.surface
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 8.dp, vertical = 3.dp),
            horizontalArrangement = Arrangement.spacedBy(4.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(
                text = label,
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            Text(
                text = value,
                style = MaterialTheme.typography.labelSmall,
                fontWeight = FontWeight.Medium,
                color = MaterialTheme.colorScheme.onSurface
            )
        }
    }
}
