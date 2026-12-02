package com.lossless.videocutter.ui.components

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
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.lossless.videocutter.model.ExportMode
import com.lossless.videocutter.util.FormatUtils

@Composable
fun EditorToolBar(
    hasVideo: Boolean,
    exportMode: ExportMode,
    segmentCount: Int,
    editedDurationMs: Long,
    deletedDurationMs: Long,
    estimatedOutputBytes: Long,
    hasCover: Boolean,
    isMuted: Boolean = false,
    extraRotationDegrees: Int = 0,
    isCapturingCover: Boolean,
    canSplit: Boolean,
    canDelete: Boolean,
    canMoveLeft: Boolean,
    canMoveRight: Boolean,
    canReverseOrder: Boolean,
    canExport: Boolean,
    onSplit: () -> Unit,
    onDelete: () -> Unit,
    onMoveLeft: () -> Unit,
    onMoveRight: () -> Unit,
    onReverseOrder: () -> Unit,
    onCoverClick: () -> Unit,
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
                .padding(horizontal = 12.dp, vertical = 10.dp)
        ) {
            if (hasVideo) {
                // 实时预计输出统计栏
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        text = "保留 $segmentCount 段 · ${FormatUtils.formatTimePrecise(editedDurationMs)}",
                        style = MaterialTheme.typography.labelMedium,
                        fontFamily = FontFamily.Monospace,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    val deletedHint = if (deletedDurationMs > 0L) {
                        "已删 ${FormatUtils.formatDurationChinese(deletedDurationMs)} · "
                    } else {
                        ""
                    }
                    Text(
                        text = "${deletedHint}约 ${FormatUtils.formatFileSizeMb(estimatedOutputBytes)}",
                        style = MaterialTheme.typography.labelMedium,
                        fontWeight = FontWeight.SemiBold,
                        color = MaterialTheme.colorScheme.primary
                    )
                }

                Spacer(modifier = Modifier.height(8.dp))

                // 多段顺序管理条（单段前移 / 单段后移 / 一键翻转全部片段顺序）
                if (segmentCount > 1) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        OutlinedButton(
                            onClick = onMoveLeft,
                            enabled = canMoveLeft,
                            modifier = Modifier
                                .weight(1f)
                                .height(34.dp),
                            shape = RoundedCornerShape(8.dp),
                            contentPadding = PaddingValues(horizontal = 4.dp, vertical = 0.dp)
                        ) {
                            Text(
                                text = "◀ 单段前移",
                                style = MaterialTheme.typography.labelSmall,
                                fontWeight = FontWeight.SemiBold
                            )
                        }

                        OutlinedButton(
                            onClick = onMoveRight,
                            enabled = canMoveRight,
                            modifier = Modifier
                                .weight(1f)
                                .height(34.dp),
                            shape = RoundedCornerShape(8.dp),
                            contentPadding = PaddingValues(horizontal = 4.dp, vertical = 0.dp)
                        ) {
                            Text(
                                text = "单段后移 ▶",
                                style = MaterialTheme.typography.labelSmall,
                                fontWeight = FontWeight.SemiBold
                            )
                        }

                        FilledTonalButton(
                            onClick = onReverseOrder,
                            enabled = canReverseOrder,
                            modifier = Modifier
                                .weight(1.2f)
                                .height(34.dp),
                            shape = RoundedCornerShape(8.dp),
                            contentPadding = PaddingValues(horizontal = 4.dp, vertical = 0.dp)
                        ) {
                            Text(
                                text = "⇅ 翻转全部顺序",
                                style = MaterialTheme.typography.labelSmall,
                                fontWeight = FontWeight.Bold
                            )
                        }
                    }

                    Spacer(modifier = Modifier.height(8.dp))
                }

                // 核心操作栏：分割 · 删除 · 设封面
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    FilledTonalButton(
                        onClick = onSplit,
                        enabled = canSplit,
                        modifier = Modifier
                            .weight(1f)
                            .height(48.dp),
                        shape = RoundedCornerShape(12.dp),
                        contentPadding = PaddingValues(horizontal = 6.dp),
                        colors = ButtonDefaults.filledTonalButtonColors(
                            containerColor = Color(0xFF1E293B),
                            contentColor = Color(0xFFFACC15)
                        )
                    ) {
                        Text(
                            text = "]|[ 分割",
                            style = MaterialTheme.typography.titleSmall,
                            fontWeight = FontWeight.Bold
                        )
                    }

                    FilledTonalButton(
                        onClick = onDelete,
                        enabled = canDelete,
                        modifier = Modifier
                            .weight(1f)
                            .height(48.dp),
                        shape = RoundedCornerShape(12.dp),
                        contentPadding = PaddingValues(horizontal = 6.dp),
                        colors = ButtonDefaults.filledTonalButtonColors(
                            containerColor = Color(0xFF3B151A),
                            contentColor = Color(0xFFF87171)
                        )
                    ) {
                        Text(
                            text = "删除段",
                            style = MaterialTheme.typography.titleSmall,
                            fontWeight = FontWeight.Bold
                        )
                    }

                    FilledTonalButton(
                        onClick = onCoverClick,
                        enabled = !isCapturingCover,
                        modifier = Modifier
                            .weight(1f)
                            .height(48.dp),
                        shape = RoundedCornerShape(12.dp),
                        contentPadding = PaddingValues(horizontal = 6.dp),
                        colors = ButtonDefaults.filledTonalButtonColors(
                            containerColor = if (hasCover) Color(0xFF0C4A6E) else Color(0xFF1E293B),
                            contentColor = if (hasCover) Color(0xFF38BDF8) else Color(0xFFE2E8F0)
                        )
                    ) {
                        Text(
                            text = when {
                                isCapturingCover -> "截取中"
                                hasCover -> "已设封面"
                                else -> "设封面"
                            },
                            style = MaterialTheme.typography.titleSmall,
                            fontWeight = FontWeight.Bold
                        )
                    }
                }

                Spacer(modifier = Modifier.height(8.dp))
            }

            // 底部常驻：一键无损导出
            Button(
                onClick = onExport,
                enabled = canExport,
                modifier = Modifier
                    .fillMaxWidth()
                    .height(48.dp),
                shape = RoundedCornerShape(14.dp),
                colors = ButtonDefaults.buttonColors(
                    containerColor = MaterialTheme.colorScheme.primary,
                    contentColor = MaterialTheme.colorScheme.onPrimary
                )
            ) {
                val coverTag = if (hasCover && exportMode != ExportMode.COMPATIBLE_TRANSCODE) " + 封面" else ""
                val muteTag = if (isMuted) " · 静音" else ""
                val rotTag = if (extraRotationDegrees != 0) " · ↻${extraRotationDegrees}°" else ""
                val suffix = if (hasVideo && segmentCount > 0) "（合并 $segmentCount 段$coverTag$muteTag$rotTag）" else ""
                val actionTitle = if (exportMode == ExportMode.COMPATIBLE_TRANSCODE) {
                    "开始兼容合并导出"
                } else {
                    "开始无损导出"
                }
                Text(
                    text = "$actionTitle$suffix",
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.Bold
                )
            }
        }
    }
}
