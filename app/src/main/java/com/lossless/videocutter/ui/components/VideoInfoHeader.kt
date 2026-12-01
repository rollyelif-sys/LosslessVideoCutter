package com.lossless.videocutter.ui.components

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
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.lossless.videocutter.model.VideoInfo
import com.lossless.videocutter.util.FormatUtils

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun VideoInfoHeader(
    primaryVideo: VideoInfo?,
    sourceCount: Int,
    totalOriginalDurationMs: Long,
    totalOriginalSizeBytes: Long,
    isLoading: Boolean,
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
                            text = if (isLoading) "正在读取视频元数据…" else "纯原生流复制 · 100% 离线 · 支持多视频合并",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }

                Row(
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    modifier = Modifier.padding(start = 8.dp)
                ) {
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
