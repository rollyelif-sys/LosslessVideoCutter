package com.lossless.videocutter.ui.components

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.lossless.videocutter.model.ExportResult
import com.lossless.videocutter.model.ExportState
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
                        ResultRow(label = "合并段数", value = "共 ${result.segmentCount} 段无损拼接")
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
