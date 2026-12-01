package com.lossless.videocutter.ui.components

import android.view.ViewGroup
import android.widget.FrameLayout
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.ui.PlayerView
import com.lossless.videocutter.model.VideoSegment
import com.lossless.videocutter.util.FormatUtils

@Composable
fun VideoPlayerSection(
    exoPlayer: ExoPlayer,
    durationMs: Long,
    currentPositionMs: Long,
    isPlaying: Boolean,
    isMuted: Boolean,
    draftStartMs: Long?,
    draftEndMs: Long?,
    segments: List<VideoSegment>,
    onTogglePlayPause: () -> Unit,
    onToggleMute: () -> Unit,
    onSeekTo: (Long) -> Unit,
    onNudgeMs: (Long) -> Unit,
    modifier: Modifier = Modifier
) {
    val primaryColor = MaterialTheme.colorScheme.primary
    val draftColor = MaterialTheme.colorScheme.secondary
    val trackBgColor = MaterialTheme.colorScheme.surfaceVariant

    var isDragging by remember { mutableStateOf(false) }
    var dragPositionMs by remember { mutableLongStateOf(0L) }
    val safeDurationMs = durationMs.coerceAtLeast(1L)
    val displayedPositionMs = (if (isDragging) dragPositionMs else currentPositionMs)
        .coerceIn(0L, safeDurationMs)

    Column(modifier = modifier.fillMaxWidth()) {
        // 视频预览窗口
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .aspectRatio(16f / 9f)
                .clip(RoundedCornerShape(14.dp))
                .background(Color.Black),
            contentAlignment = Alignment.Center
        ) {
            AndroidView(
                factory = { ctx ->
                    PlayerView(ctx).apply {
                        useController = false
                        layoutParams = FrameLayout.LayoutParams(
                            ViewGroup.LayoutParams.MATCH_PARENT,
                            ViewGroup.LayoutParams.MATCH_PARENT
                        )
                        player = exoPlayer
                    }
                },
                update = { view ->
                    if (view.player !== exoPlayer) {
                        view.player = exoPlayer
                    }
                },
                modifier = Modifier.matchParentSize()
            )
        }

        Spacer(modifier = Modifier.height(10.dp))

        // 实时精准时间（0.1秒）+ 播放/静音控制
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    text = FormatUtils.formatTimePrecise(displayedPositionMs),
                    style = MaterialTheme.typography.titleMedium,
                    fontFamily = FontFamily.Monospace,
                    fontWeight = FontWeight.Bold,
                    color = MaterialTheme.colorScheme.primary
                )
                Text(
                    text = " / ${FormatUtils.formatTimePrecise(durationMs)}",
                    style = MaterialTheme.typography.bodyMedium,
                    fontFamily = FontFamily.Monospace,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }

            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                FilledTonalButton(
                    onClick = onTogglePlayPause,
                    contentPadding = PaddingValues(horizontal = 14.dp, vertical = 6.dp),
                    shape = RoundedCornerShape(10.dp)
                ) {
                    Text(text = if (isPlaying) "暂停" else "播放")
                }
                OutlinedButton(
                    onClick = onToggleMute,
                    contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp),
                    shape = RoundedCornerShape(10.dp)
                ) {
                    Text(text = if (isMuted) "已静音" else "静音")
                }
            }
        }

        Spacer(modifier = Modifier.height(6.dp))

        // 保留区间可视化进度条（清晰区分保留段与待裁剪中间段）
        Canvas(
            modifier = Modifier
                .fillMaxWidth()
                .height(10.dp)
                .padding(horizontal = 6.dp)
        ) {
            val total = durationMs.coerceAtLeast(1L).toFloat()
            drawRoundRect(
                color = trackBgColor,
                size = size,
                cornerRadius = CornerRadius(6f, 6f)
            )
            // 已添加的保留片段（高亮主色）
            segments.forEach { seg ->
                val left = (seg.startMs / total).coerceIn(0f, 1f) * size.width
                val right = (seg.endMs / total).coerceIn(0f, 1f) * size.width
                if (right > left) {
                    drawRoundRect(
                        color = primaryColor,
                        topLeft = Offset(left, 0f),
                        size = Size((right - left).coerceAtLeast(3f), size.height),
                        cornerRadius = CornerRadius(4f, 4f)
                    )
                }
            }
            // 当前正在标记的草稿区间（琥珀色半透明）
            if (draftStartMs != null && draftEndMs != null && draftEndMs > draftStartMs) {
                val left = (draftStartMs / total).coerceIn(0f, 1f) * size.width
                val right = (draftEndMs / total).coerceIn(0f, 1f) * size.width
                drawRoundRect(
                    color = draftColor.copy(alpha = 0.75f),
                    topLeft = Offset(left, 0f),
                    size = Size((right - left).coerceAtLeast(3f), size.height),
                    cornerRadius = CornerRadius(4f, 4f)
                )
            }
            // 起点/终点单点刻度
            draftStartMs?.let { s ->
                val x = (s / total).coerceIn(0f, 1f) * size.width
                drawRect(color = draftColor, topLeft = Offset(x - 1.5f, 0f), size = Size(3f, size.height))
            }
            draftEndMs?.let { e ->
                val x = (e / total).coerceIn(0f, 1f) * size.width
                drawRect(color = draftColor, topLeft = Offset(x - 1.5f, 0f), size = Size(3f, size.height))
            }
        }

        // 可拖动精准时间轴（拖动时本地平滑更新，松手后再精准 seek，避免播放中回弹抖动）
        Slider(
            value = displayedPositionMs.toFloat(),
            onValueChange = { newVal ->
                isDragging = true
                dragPositionMs = newVal.toLong().coerceIn(0L, safeDurationMs)
            },
            onValueChangeFinished = {
                if (isDragging) {
                    onSeekTo(dragPositionMs)
                    isDragging = false
                }
            },
            valueRange = 0f..safeDurationMs.toFloat(),
            colors = SliderDefaults.colors(
                thumbColor = MaterialTheme.colorScheme.primary,
                activeTrackColor = MaterialTheme.colorScheme.primary.copy(alpha = 0.7f),
                inactiveTrackColor = MaterialTheme.colorScheme.surfaceVariant
            ),
            modifier = Modifier.fillMaxWidth()
        )

        // 微调按钮：-5秒、-1秒、+1秒、+5秒
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            NudgeButton(label = "-5秒", onClick = { onNudgeMs(-5_000L) }, modifier = Modifier.weight(1f))
            NudgeButton(label = "-1秒", onClick = { onNudgeMs(-1_000L) }, modifier = Modifier.weight(1f))
            NudgeButton(label = "+1秒", onClick = { onNudgeMs(1_000L) }, modifier = Modifier.weight(1f))
            NudgeButton(label = "+5秒", onClick = { onNudgeMs(5_000L) }, modifier = Modifier.weight(1f))
        }
    }
}

@Composable
private fun NudgeButton(
    label: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier
) {
    FilledTonalButton(
        onClick = onClick,
        modifier = modifier.height(38.dp),
        shape = RoundedCornerShape(10.dp),
        contentPadding = PaddingValues(horizontal = 4.dp, vertical = 0.dp),
        colors = ButtonDefaults.filledTonalButtonColors(
            containerColor = MaterialTheme.colorScheme.surfaceVariant,
            contentColor = MaterialTheme.colorScheme.onSurface
        )
    ) {
        Text(
            text = label,
            style = MaterialTheme.typography.labelLarge,
            fontWeight = FontWeight.Medium
        )
    }
}
