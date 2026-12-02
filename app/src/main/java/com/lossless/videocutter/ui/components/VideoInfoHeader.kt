package com.lossless.videocutter.ui.components

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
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
import kotlin.math.roundToInt

/**
 * 极简单行顶栏（高度 ~44dp，释放 ~100dp 空间给主预览区）：
 * - 左侧：「重选」按钮 + 可点击导出模式小胶囊（绿色「无损直拷」/ 橙色「兼容合并 · N异类」）；
 * - 右侧：「信息 i」（点击弹窗看原片详细参数）+「导出任务」（带实时进度/角标）+「设置」。
 */
@Composable
fun VideoInfoHeader(
    primaryVideo: VideoInfo?,
    sourceCount: Int,
    exportMode: ExportMode,
    outlierSegmentCount: Int,
    isLoading: Boolean,
    exportTasks: List<ExportTask>,
    recentAllCompletedHighlight: Boolean,
    onOpenSpecOutlierSheet: () -> Unit,
    onOpenVideoInfoDialog: () -> Unit,
    onOpenExportQueue: () -> Unit,
    onOpenSettings: () -> Unit,
    onOpenLocalPickerNew: () -> Unit,
    modifier: Modifier = Modifier
) {
    Row(
        modifier = modifier
            .fillMaxWidth()
            .height(42.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween
    ) {
        // 左侧：重选 + 导出模式状态小胶囊
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp),
            modifier = Modifier.weight(1f)
        ) {
            Surface(
                shape = RoundedCornerShape(10.dp),
                color = MaterialTheme.colorScheme.surfaceVariant,
                modifier = Modifier
                    .clip(RoundedCornerShape(10.dp))
                    .clickable(enabled = !isLoading, onClick = onOpenLocalPickerNew)
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(4.dp),
                    modifier = Modifier.padding(horizontal = 10.dp, vertical = 7.dp)
                ) {
                    if (isLoading) {
                        CircularProgressIndicator(
                            strokeWidth = 1.8.dp,
                            modifier = Modifier.size(12.dp),
                            color = MaterialTheme.colorScheme.primary
                        )
                    }
                    Text(
                        text = if (primaryVideo == null) "选片" else "重选",
                        style = MaterialTheme.typography.labelMedium,
                        fontWeight = FontWeight.SemiBold,
                        color = MaterialTheme.colorScheme.onSurface
                    )
                }
            }

            if (primaryVideo != null) {
                CompactExportModePill(
                    exportMode = exportMode,
                    sourceCount = sourceCount,
                    outlierSegmentCount = outlierSegmentCount,
                    onClick = if (exportMode == ExportMode.COMPATIBLE_TRANSCODE && outlierSegmentCount > 0) {
                        onOpenSpecOutlierSheet
                    } else {
                        onOpenVideoInfoDialog
                    }
                )
            } else {
                Text(
                    text = "无损剪辑",
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.Bold,
                    color = MaterialTheme.colorScheme.onSurface,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }
        }

        // 右侧：信息 i + 导出任务胶囊 + 设置
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp),
            modifier = Modifier.padding(start = 6.dp)
        ) {
            if (primaryVideo != null) {
                Surface(
                    shape = RoundedCornerShape(10.dp),
                    color = MaterialTheme.colorScheme.surfaceVariant,
                    modifier = Modifier
                        .clip(RoundedCornerShape(10.dp))
                        .clickable(onClick = onOpenVideoInfoDialog)
                ) {
                    Text(
                        text = "i",
                        style = MaterialTheme.typography.labelMedium,
                        fontWeight = FontWeight.Bold,
                        color = MaterialTheme.colorScheme.primary,
                        modifier = Modifier.padding(horizontal = 9.dp, vertical = 7.dp)
                    )
                }
            }

            ExportQueueStatusPill(
                tasks = exportTasks,
                recentAllCompletedHighlight = recentAllCompletedHighlight,
                onClick = onOpenExportQueue
            )

            Surface(
                shape = RoundedCornerShape(10.dp),
                color = MaterialTheme.colorScheme.surfaceVariant,
                modifier = Modifier
                    .clip(RoundedCornerShape(10.dp))
                    .clickable(onClick = onOpenSettings)
            ) {
                Text(
                    text = "设置",
                    style = MaterialTheme.typography.labelMedium,
                    fontWeight = FontWeight.SemiBold,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(horizontal = 9.dp, vertical = 7.dp)
                )
            }
        }
    }
}

@Composable
private fun CompactExportModePill(
    exportMode: ExportMode,
    sourceCount: Int,
    outlierSegmentCount: Int,
    onClick: () -> Unit
) {
    val (bgColor, textColor, label) = when (exportMode) {
        ExportMode.LOSSLESS_DIRECT -> Triple(
            Color(0xFF14532D),
            Color(0xFF4ADE80),
            if (sourceCount > 1) "无损直拷·${sourceCount}源" else "无损直拷"
        )
        ExportMode.LOSSLESS_VIDEO_AUDIO_UNIFIED -> Triple(
            Color(0xFF14532D),
            Color(0xFF86EFAC),
            "视频无损·音轨统一"
        )
        ExportMode.COMPATIBLE_TRANSCODE -> Triple(
            Color(0xFF7C2D12),
            Color(0xFFFDBA74),
            if (outlierSegmentCount > 0) "兼容合并·${outlierSegmentCount}异类" else "兼容合并"
        )
    }

    Surface(
        shape = RoundedCornerShape(10.dp),
        color = bgColor,
        modifier = Modifier
            .clip(RoundedCornerShape(10.dp))
            .clickable(onClick = onClick)
    ) {
        Text(
            text = label,
            style = MaterialTheme.typography.labelSmall,
            fontWeight = FontWeight.Bold,
            color = textColor,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.padding(horizontal = 8.dp, vertical = 6.dp)
        )
    }
}

@Composable
private fun ExportQueueStatusPill(
    tasks: List<ExportTask>,
    recentAllCompletedHighlight: Boolean,
    onClick: () -> Unit
) {
    val runningTask = tasks.firstOrNull { it.status == ExportTaskStatus.RUNNING }
    val queuedCount = tasks.count { it.status == ExportTaskStatus.QUEUED }
    val activeCount = (if (runningTask != null) 1 else 0) + queuedCount
    val finishedCount = tasks.count {
        it.status == ExportTaskStatus.COMPLETED || it.status == ExportTaskStatus.FAILED
    }

    val (bgColor, textColor, label) = when {
        activeCount > 0 -> {
            val pct = ((runningTask?.progress ?: 0f) * 100f).roundToInt().coerceIn(0, 100)
            Triple(Color(0xFF0C4A6E), Color(0xFF7DD3FC), "导出($activeCount) $pct%")
        }
        recentAllCompletedHighlight -> {
            Triple(Color(0xFF14532D), Color(0xFF4ADE80), "✓ 已完成")
        }
        finishedCount > 0 -> {
            Triple(MaterialTheme.colorScheme.surfaceVariant, MaterialTheme.colorScheme.onSurface, "任务($finishedCount)")
        }
        else -> {
            Triple(MaterialTheme.colorScheme.surfaceVariant, MaterialTheme.colorScheme.onSurfaceVariant, "任务")
        }
    }

    Surface(
        shape = RoundedCornerShape(10.dp),
        color = bgColor,
        modifier = Modifier
            .clip(RoundedCornerShape(10.dp))
            .clickable(onClick = onClick)
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(4.dp),
            modifier = Modifier.padding(horizontal = 9.dp, vertical = 7.dp)
        ) {
            if (activeCount > 0) {
                CircularProgressIndicator(
                    strokeWidth = 1.8.dp,
                    modifier = Modifier.size(11.dp),
                    color = textColor
                )
            }
            Text(
                text = label,
                style = MaterialTheme.typography.labelSmall,
                fontWeight = FontWeight.Bold,
                color = textColor,
                maxLines = 1
            )
        }
    }
}
