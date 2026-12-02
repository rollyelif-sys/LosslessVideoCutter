package com.lossless.videocutter.ui.components

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.lossless.videocutter.model.ExportMode
import com.lossless.videocutter.util.FormatUtils

/**
 * 瘦身版底部操作栏（总高约 82dp，释放 ~100dp 高度给主预览区）：
 * 1. 顶部 22dp 紧凑状态条：左侧显示「保留 X 段 · 时长 · 约 XX MB」，右侧在多段时显示「排序」入口；
 * 2. 底部 48dp 单行核心操作栏：左侧紧凑按钮「分割」「删除」「精调」「工具」，右侧醒目主按钮「导出」。
 */
@Composable
fun EditorToolBar(
    hasVideo: Boolean,
    exportMode: ExportMode,
    segmentCount: Int,
    editedDurationMs: Long,
    estimatedOutputBytes: Long,
    isFineTuneExpanded: Boolean,
    canSplit: Boolean,
    canDelete: Boolean,
    canExport: Boolean,
    onSplit: () -> Unit,
    onDelete: () -> Unit,
    onToggleFineTune: () -> Unit,
    onOpenToolsSheet: () -> Unit,
    onOpenReorderSheet: () -> Unit,
    onExport: () -> Unit,
    modifier: Modifier = Modifier
) {
    Surface(
        modifier = modifier.fillMaxWidth(),
        tonalElevation = 4.dp,
        shadowElevation = 8.dp,
        color = MaterialTheme.colorScheme.surface
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .navigationBarsPadding()
                .padding(horizontal = 10.dp, vertical = 6.dp)
        ) {
            if (hasVideo) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(22.dp),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        text = "保留 ${segmentCount}段 · ${FormatUtils.formatTimePrecise(editedDurationMs)} · 约 ${FormatUtils.formatFileSizeMb(estimatedOutputBytes)}",
                        style = MaterialTheme.typography.labelSmall,
                        fontFamily = FontFamily.Monospace,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f)
                    )

                    if (segmentCount > 1) {
                        Text(
                            text = "⇅ 排序",
                            style = MaterialTheme.typography.labelSmall,
                            fontWeight = FontWeight.Bold,
                            color = MaterialTheme.colorScheme.primary,
                            modifier = Modifier
                                .clip(RoundedCornerShape(6.dp))
                                .clickable(onClick = onOpenReorderSheet)
                                .padding(horizontal = 6.dp, vertical = 2.dp)
                        )
                    }
                }

                Spacer(modifier = Modifier.height(6.dp))
            }

            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(44.dp),
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                if (hasVideo) {
                    CompactToolChip(
                        label = "分割",
                        enabled = canSplit,
                        highlighted = false,
                        isDanger = false,
                        onClick = onSplit,
                        modifier = Modifier.weight(1f)
                    )
                    CompactToolChip(
                        label = "删除",
                        enabled = canDelete,
                        highlighted = false,
                        isDanger = true,
                        onClick = onDelete,
                        modifier = Modifier.weight(1f)
                    )
                    CompactToolChip(
                        label = "精调",
                        enabled = true,
                        highlighted = isFineTuneExpanded,
                        isDanger = false,
                        onClick = onToggleFineTune,
                        modifier = Modifier.weight(1f)
                    )
                    CompactToolChip(
                        label = "工具",
                        enabled = true,
                        highlighted = false,
                        isDanger = false,
                        onClick = onOpenToolsSheet,
                        modifier = Modifier.weight(1f)
                    )
                }

                val exportLabel = if (exportMode == ExportMode.COMPATIBLE_TRANSCODE) "兼容导出" else "导出"
                Button(
                    onClick = onExport,
                    enabled = canExport,
                    shape = RoundedCornerShape(10.dp),
                    contentPadding = PaddingValues(horizontal = 12.dp, vertical = 0.dp),
                    colors = ButtonDefaults.buttonColors(
                        containerColor = if (exportMode == ExportMode.COMPATIBLE_TRANSCODE) {
                            Color(0xFFC2410C)
                        } else {
                            MaterialTheme.colorScheme.primary
                        }
                    ),
                    modifier = Modifier
                        .weight(if (hasVideo) 1.35f else 1f)
                        .height(42.dp)
                ) {
                    Text(
                        text = exportLabel,
                        style = MaterialTheme.typography.labelLarge,
                        fontWeight = FontWeight.Bold,
                        maxLines = 1
                    )
                }
            }
        }
    }
}

@Composable
private fun CompactToolChip(
    label: String,
    enabled: Boolean,
    highlighted: Boolean,
    isDanger: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier
) {
    val containerColor = when {
        highlighted -> Color(0xFF0C4A6E)
        isDanger && enabled -> MaterialTheme.colorScheme.errorContainer
        else -> MaterialTheme.colorScheme.surfaceVariant
    }
    val contentColor = when {
        highlighted -> Color(0xFF7DD3FC)
        isDanger && enabled -> MaterialTheme.colorScheme.onErrorContainer
        else -> MaterialTheme.colorScheme.onSurface
    }

    FilledTonalButton(
        onClick = onClick,
        enabled = enabled,
        shape = RoundedCornerShape(10.dp),
        contentPadding = PaddingValues(horizontal = 4.dp, vertical = 0.dp),
        colors = ButtonDefaults.filledTonalButtonColors(
            containerColor = containerColor,
            contentColor = contentColor
        ),
        modifier = modifier.height(42.dp)
    ) {
        Text(
            text = label,
            style = MaterialTheme.typography.labelMedium,
            fontWeight = FontWeight.SemiBold,
            maxLines = 1
        )
    }
}
