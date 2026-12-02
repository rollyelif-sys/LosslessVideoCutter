package com.lossless.videocutter.ui.components

import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.lossless.videocutter.model.CompatibilityItemRow
import com.lossless.videocutter.model.ExportResult
import com.lossless.videocutter.model.ExportState
import com.lossless.videocutter.model.VideoIncompatibilityReport
import com.lossless.videocutter.util.FormatUtils
import java.util.Locale
import kotlin.math.roundToInt

@Composable
fun ExportStateDialog(
    exportState: ExportState,
    onCancelExport: () -> Unit,
    onDismiss: () -> Unit,
    onPlayOutput: (ExportResult) -> Unit
) {
    when (exportState) {
        ExportState.Idle -> Unit

        is ExportState.Exporting -> {
            val percent = (exportState.progress * 100f).roundToInt().coerceIn(0, 100)
            AlertDialog(
                onDismissRequest = { /* 导出中禁止误触关闭 */ },
                shape = RoundedCornerShape(18.dp),
                title = {
                    Text(
                        text = "正在无损流复制导出…",
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.Bold
                    )
                },
                text = {
                    Column(modifier = Modifier.fillMaxWidth()) {
                        Text(
                            text = "当前进度：$percent%（第 ${exportState.currentSegment} / ${exportState.totalSegments} 段）",
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurface
                        )
                        Spacer(modifier = Modifier.height(12.dp))
                        LinearProgressIndicator(
                            progress = { exportState.progress.coerceIn(0f, 1f) },
                            modifier = Modifier.fillMaxWidth()
                        )
                        Spacer(modifier = Modifier.height(8.dp))
                        Text(
                            text = "直接复制原始音视频比特流，不进行重新编码",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                },
                confirmButton = {
                    TextButton(onClick = onCancelExport) {
                        Text(text = "取消导出", color = MaterialTheme.colorScheme.error)
                    }
                }
            )
        }

        is ExportState.Success -> {
            val result = exportState.result
            val reductionText = if (result.originalSizeBytes > 0L && result.outputSizeBytes > 0L) {
                val deltaPct = (1.0 - result.outputSizeBytes.toDouble() / result.originalSizeBytes.toDouble()) * 100.0
                if (deltaPct >= 0.0) {
                    String.format(Locale.US, "（原 %s，体积减少 %.1f%%）", FormatUtils.formatFileSizeMb(result.originalSizeBytes), deltaPct)
                } else {
                    String.format(Locale.US, "（原 %s）", FormatUtils.formatFileSizeMb(result.originalSizeBytes))
                }
            } else {
                ""
            }

            AlertDialog(
                onDismissRequest = onDismiss,
                shape = RoundedCornerShape(18.dp),
                title = {
                    Text(
                        text = "无损导出完成",
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.Bold,
                        color = MaterialTheme.colorScheme.primary
                    )
                },
                text = {
                    Column(
                        modifier = Modifier.fillMaxWidth(),
                        verticalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        ResultRow(label = "导出耗时", value = FormatUtils.formatElapsedSeconds(result.elapsedMs))
                        ResultRow(
                            label = "最终大小",
                            value = "${FormatUtils.formatFileSizeMb(result.outputSizeBytes)}$reductionText"
                        )
                        ResultRow(
                            label = "合并信息",
                            value = if (result.sourceVideoCount > 1) {
                                "${result.sourceVideoCount} 个源视频 · 共 ${result.segmentCount} 段无损拼接"
                            } else {
                                "共 ${result.segmentCount} 段无损拼接"
                            }
                        )
                        ResultRow(label = "保存路径", value = result.displayPath)
                        Text(
                            text = "已自动刷新系统相册，可在「相册 / 视频」中直接查看。",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                },
                confirmButton = {
                    Button(
                        onClick = { onPlayOutput(result) },
                        shape = RoundedCornerShape(10.dp)
                    ) {
                        Text(text = "直接播放")
                    }
                },
                dismissButton = {
                    OutlinedButton(
                        onClick = onDismiss,
                        shape = RoundedCornerShape(10.dp)
                    ) {
                        Text(text = "完成")
                    }
                }
            )
        }

        is ExportState.Error -> {
            AlertDialog(
                onDismissRequest = onDismiss,
                shape = RoundedCornerShape(18.dp),
                title = {
                    Text(
                        text = "导出失败",
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.Bold,
                        color = MaterialTheme.colorScheme.error
                    )
                },
                text = {
                    Text(
                        text = exportState.message,
                        style = MaterialTheme.typography.bodyMedium
                    )
                },
                confirmButton = {
                    Button(onClick = onDismiss) {
                        Text(text = "知道了")
                    }
                }
            )
        }
    }
}

@Composable
private fun ResultRow(label: String, value: String) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        Text(
            text = "$label：",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
        Text(
            text = value,
            style = MaterialTheme.typography.bodySmall,
            fontWeight = FontWeight.SemiBold,
            color = MaterialTheme.colorScheme.onSurface,
            modifier = Modifier.weight(1f)
        )
    }
}

@Composable
fun CoverPreviewDialog(
    coverBitmap: ImageBitmap?,
    coverKeyframeUs: Long?,
    currentEditedTimeText: String,
    onSetCurrentFrameAsCover: () -> Unit,
    onClearCover: () -> Unit,
    onDismiss: () -> Unit
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        shape = RoundedCornerShape(18.dp),
        title = {
            Text(
                text = "设置视频封面（无损）",
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.Bold
            )
        },
        text = {
            Column(
                modifier = Modifier.fillMaxWidth(),
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .aspectRatio(16f / 9f)
                        .clip(RoundedCornerShape(12.dp))
                        .background(Color.Black),
                    contentAlignment = Alignment.Center
                ) {
                    if (coverBitmap != null) {
                        Image(
                            bitmap = coverBitmap,
                            contentDescription = "已选视频封面",
                            contentScale = ContentScale.Fit,
                            modifier = Modifier.fillMaxWidth()
                        )
                    } else {
                        Text(
                            text = "尚未设置自定义封面\n（默认使用视频第 1 帧）",
                            style = MaterialTheme.typography.bodySmall,
                            color = Color(0xFF94A3B8)
                        )
                    }
                }

                if (coverKeyframeUs != null) {
                    Text(
                        text = "当前封面帧位置：${FormatUtils.formatTimePrecise(coverKeyframeUs / 1000L)}（纯比特流无损前置 1 帧，确保系统相册 100% 识别）",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.primary
                    )
                } else {
                    Text(
                        text = "可将当前指针画面（$currentEditedTimeText）设为封面，导出时纯流复制前置 1 帧关键帧，零重编码且不增加体积。",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }
        },
        confirmButton = {
            Button(
                onClick = {
                    onSetCurrentFrameAsCover()
                    onDismiss()
                },
                shape = RoundedCornerShape(10.dp)
            ) {
                Text(text = if (coverKeyframeUs != null) "更新为当前画面" else "设为当前画面")
            }
        },
        dismissButton = {
            Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                if (coverKeyframeUs != null) {
                    TextButton(
                        onClick = {
                            onClearCover()
                            onDismiss()
                        }
                    ) {
                        Text(text = "清除封面", color = MaterialTheme.colorScheme.error)
                    }
                }
                OutlinedButton(
                    onClick = onDismiss,
                    shape = RoundedCornerShape(10.dp)
                ) {
                    Text(text = "关闭")
                }
            }
        }
    )
}

@Composable
fun IncompatibilityAlertDialog(
    reports: List<VideoIncompatibilityReport>,
    extraErrorNotes: List<String> = emptyList(),
    onDismiss: () -> Unit
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        shape = RoundedCornerShape(18.dp),
        title = {
            Text(
                text = "参数不一致，无法无损合并",
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.Bold,
                color = MaterialTheme.colorScheme.error
            )
        },
        text = {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                Text(
                    text = "纯流复制（零重编码）要求合并视频的底层轨道参数一致，标红项为不匹配参数：",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )

                reports.forEach { report ->
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(12.dp))
                            .background(MaterialTheme.colorScheme.surfaceVariant)
                            .padding(10.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        Text(
                            text = "对比文件：${report.candidateVideoName}",
                            style = MaterialTheme.typography.labelLarge,
                            fontWeight = FontWeight.Bold,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            color = MaterialTheme.colorScheme.onSurface
                        )

                        // 表头：参数 | 当前基准视频 | 新选视频
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(6.dp)
                        ) {
                            Text(
                                text = "参数项",
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.weight(0.9f)
                            )
                            Text(
                                text = "当前基准视频",
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.weight(1.05f)
                            )
                            Text(
                                text = "新选视频",
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.weight(1.05f)
                            )
                        }

                        report.rows.forEach { row ->
                            ComparisonParamRow(row = row)
                        }
                    }
                }

                extraErrorNotes.forEach { note ->
                    Text(
                        text = note,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error
                    )
                }
            }
        },
        confirmButton = {
            Button(
                onClick = onDismiss,
                shape = RoundedCornerShape(10.dp)
            ) {
                Text(text = "知道了")
            }
        }
    )
}

@Composable
private fun ComparisonParamRow(row: CompatibilityItemRow) {
    val rowBg = if (row.isMatched) {
        Color.Transparent
    } else {
        MaterialTheme.colorScheme.error.copy(alpha = 0.16f)
    }
    val valueColor = if (row.isMatched) {
        MaterialTheme.colorScheme.onSurface
    } else {
        MaterialTheme.colorScheme.error
    }

    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(6.dp))
            .background(rowBg)
            .padding(horizontal = 6.dp, vertical = 4.dp),
        horizontalArrangement = Arrangement.spacedBy(6.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text(
            text = (if (row.isMatched) "✓ " else "✗ ") + row.paramName,
            style = MaterialTheme.typography.labelSmall,
            fontWeight = if (row.isMatched) FontWeight.Normal else FontWeight.Bold,
            color = valueColor,
            modifier = Modifier.weight(0.9f)
        )
        Text(
            text = row.baseValue,
            style = MaterialTheme.typography.labelSmall,
            fontWeight = if (row.isMatched) FontWeight.Normal else FontWeight.SemiBold,
            color = valueColor,
            modifier = Modifier.weight(1.05f)
        )
        Text(
            text = row.candidateValue,
            style = MaterialTheme.typography.labelSmall,
            fontWeight = if (row.isMatched) FontWeight.Normal else FontWeight.Bold,
            color = valueColor,
            modifier = Modifier.weight(1.05f)
        )
    }
}
