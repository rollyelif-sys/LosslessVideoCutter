package com.lossless.videocutter.ui.components

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.lossless.videocutter.model.CropAspectPreset
import com.lossless.videocutter.model.NormalizedCropRect
import kotlin.math.abs
import kotlin.math.hypot

private enum class CropDragHandle {
    NONE,
    TOP_LEFT,
    TOP_RIGHT,
    BOTTOM_LEFT,
    BOTTOM_RIGHT,
    LEFT,
    RIGHT,
    TOP,
    BOTTOM,
    MOVE
}

/**
 * 计算 RESIZE_MODE_FIT 下视频真实画面在容器内的绘制矩形（像素坐标），确保裁剪框 100% 贴合视频内容。
 */
private fun computeFittedVideoRect(
    containerWidth: Float,
    containerHeight: Float,
    videoWidth: Int,
    videoHeight: Int
): Rect {
    if (containerWidth <= 1f || containerHeight <= 1f) return Rect.Zero
    val safeVw = videoWidth.coerceAtLeast(1).toFloat()
    val safeVh = videoHeight.coerceAtLeast(1).toFloat()
    val videoAspect = safeVw / safeVh
    val containerAspect = containerWidth / containerHeight
    return if (videoAspect > containerAspect) {
        val drawW = containerWidth
        val drawH = drawW / videoAspect
        val top = (containerHeight - drawH) * 0.5f
        Rect(0f, top, drawW, top + drawH)
    } else {
        val drawH = containerHeight
        val drawW = drawH * videoAspect
        val left = (containerWidth - drawW) * 0.5f
        Rect(left, 0f, left + drawW, drawH)
    }
}

/**
 * 预览区交互式画面裁剪取景框：
 * - 半透明暗遮罩直观隐藏将被裁掉的边缘；
 * - 支持四角 + 四边手柄拉伸与框内平移，带九宫格辅助线；
 * - interactive == false 时作为轻量只读遮罩，预览当前已生效裁剪效果。
 */
@Composable
fun VideoCropOverlay(
    cropRect: NormalizedCropRect?,
    sourceWidth: Int,
    sourceHeight: Int,
    interactive: Boolean,
    onCropRectChange: (NormalizedCropRect) -> Unit,
    modifier: Modifier = Modifier
) {
    val activeRect = (cropRect ?: NormalizedCropRect.FULL).sanitized()
    val latestRect by rememberUpdatedState(activeRect)
    val latestOnChange by rememberUpdatedState(onCropRectChange)
    val density = LocalDensity.current
    val dashEffect = remember { PathEffect.dashPathEffect(floatArrayOf(10f, 8f), 0f) }

    BoxWithConstraints(modifier = modifier) {
        val containerW = with(density) { maxWidth.toPx() }
        val containerH = with(density) { maxHeight.toPx() }
        val videoBounds = remember(containerW, containerH, sourceWidth, sourceHeight) {
            computeFittedVideoRect(containerW, containerH, sourceWidth, sourceHeight)
        }
        val hitSlopPx = with(density) { 26.dp.toPx() }

        var activeHandle by remember { mutableStateOf(CropDragHandle.NONE) }
        var dragStartRect by remember { mutableStateOf(activeRect) }
        var totalDragOffset by remember { mutableStateOf(Offset.Zero) }

        val dragModifier = if (interactive && videoBounds.width > 10f && videoBounds.height > 10f) {
            Modifier.pointerInput(videoBounds) {
                detectDragGestures(
                    onDragStart = { startPos ->
                        val cur = latestRect
                        dragStartRect = cur
                        totalDragOffset = Offset.Zero

                        val lPx = videoBounds.left + cur.left * videoBounds.width
                        val rPx = videoBounds.left + cur.right * videoBounds.width
                        val tPx = videoBounds.top + cur.top * videoBounds.height
                        val bPx = videoBounds.top + cur.bottom * videoBounds.height

                        activeHandle = when {
                            hypot(startPos.x - lPx, startPos.y - tPx) <= hitSlopPx -> CropDragHandle.TOP_LEFT
                            hypot(startPos.x - rPx, startPos.y - tPx) <= hitSlopPx -> CropDragHandle.TOP_RIGHT
                            hypot(startPos.x - lPx, startPos.y - bPx) <= hitSlopPx -> CropDragHandle.BOTTOM_LEFT
                            hypot(startPos.x - rPx, startPos.y - bPx) <= hitSlopPx -> CropDragHandle.BOTTOM_RIGHT
                            abs(startPos.x - lPx) <= hitSlopPx && startPos.y in (tPx - hitSlopPx)..(bPx + hitSlopPx) -> CropDragHandle.LEFT
                            abs(startPos.x - rPx) <= hitSlopPx && startPos.y in (tPx - hitSlopPx)..(bPx + hitSlopPx) -> CropDragHandle.RIGHT
                            abs(startPos.y - tPx) <= hitSlopPx && startPos.x in (lPx - hitSlopPx)..(rPx + hitSlopPx) -> CropDragHandle.TOP
                            abs(startPos.y - bPx) <= hitSlopPx && startPos.x in (lPx - hitSlopPx)..(rPx + hitSlopPx) -> CropDragHandle.BOTTOM
                            startPos.x in lPx..rPx && startPos.y in tPx..bPx -> CropDragHandle.MOVE
                            else -> CropDragHandle.NONE
                        }
                    },
                    onDragEnd = { activeHandle = CropDragHandle.NONE },
                    onDragCancel = { activeHandle = CropDragHandle.NONE },
                    onDrag = { change, dragAmount ->
                        if (activeHandle == CropDragHandle.NONE) return@detectDragGestures
                        change.consume()
                        totalDragOffset += dragAmount
                        val dx = totalDragOffset.x / videoBounds.width.coerceAtLeast(1f)
                        val dy = totalDragOffset.y / videoBounds.height.coerceAtLeast(1f)
                        val minFrac = 0.10f
                        val s = dragStartRect

                        val updated = when (activeHandle) {
                            CropDragHandle.TOP_LEFT -> NormalizedCropRect(
                                left = (s.left + dx).coerceIn(0f, s.right - minFrac),
                                top = (s.top + dy).coerceIn(0f, s.bottom - minFrac),
                                right = s.right,
                                bottom = s.bottom
                            )
                            CropDragHandle.TOP_RIGHT -> NormalizedCropRect(
                                left = s.left,
                                top = (s.top + dy).coerceIn(0f, s.bottom - minFrac),
                                right = (s.right + dx).coerceIn(s.left + minFrac, 1f),
                                bottom = s.bottom
                            )
                            CropDragHandle.BOTTOM_LEFT -> NormalizedCropRect(
                                left = (s.left + dx).coerceIn(0f, s.right - minFrac),
                                top = s.top,
                                right = s.right,
                                bottom = (s.bottom + dy).coerceIn(s.top + minFrac, 1f)
                            )
                            CropDragHandle.BOTTOM_RIGHT -> NormalizedCropRect(
                                left = s.left,
                                top = s.top,
                                right = (s.right + dx).coerceIn(s.left + minFrac, 1f),
                                bottom = (s.bottom + dy).coerceIn(s.top + minFrac, 1f)
                            )
                            CropDragHandle.LEFT -> NormalizedCropRect(
                                left = (s.left + dx).coerceIn(0f, s.right - minFrac),
                                top = s.top,
                                right = s.right,
                                bottom = s.bottom
                            )
                            CropDragHandle.RIGHT -> NormalizedCropRect(
                                left = s.left,
                                top = s.top,
                                right = (s.right + dx).coerceIn(s.left + minFrac, 1f),
                                bottom = s.bottom
                            )
                            CropDragHandle.TOP -> NormalizedCropRect(
                                left = s.left,
                                top = (s.top + dy).coerceIn(0f, s.bottom - minFrac),
                                right = s.right,
                                bottom = s.bottom
                            )
                            CropDragHandle.BOTTOM -> NormalizedCropRect(
                                left = s.left,
                                top = s.top,
                                right = s.right,
                                bottom = (s.bottom + dy).coerceIn(s.top + minFrac, 1f)
                            )
                            CropDragHandle.MOVE -> {
                                val w = s.right - s.left
                                val h = s.bottom - s.top
                                val newL = (s.left + dx).coerceIn(0f, (1f - w).coerceAtLeast(0f))
                                val newT = (s.top + dy).coerceIn(0f, (1f - h).coerceAtLeast(0f))
                                NormalizedCropRect(
                                    left = newL,
                                    top = newT,
                                    right = (newL + w).coerceAtMost(1f),
                                    bottom = (newT + h).coerceAtMost(1f)
                                )
                            }
                            CropDragHandle.NONE -> s
                        }
                        latestOnChange(updated.sanitized(minFrac))
                    }
                )
            }
        } else {
            Modifier
        }

        Canvas(
            modifier = Modifier
                .fillMaxSize()
                .then(dragModifier)
        ) {
            if (videoBounds.width <= 1f || videoBounds.height <= 1f) return@Canvas

            val cropL = videoBounds.left + activeRect.left * videoBounds.width
            val cropR = videoBounds.left + activeRect.right * videoBounds.width
            val cropT = videoBounds.top + activeRect.top * videoBounds.height
            val cropB = videoBounds.top + activeRect.bottom * videoBounds.height
            val cropW = (cropR - cropL).coerceAtLeast(1f)
            val cropH = (cropB - cropT).coerceAtLeast(1f)

            // 遮罩外部变暗，直观展示将被裁掉的两侧/上下边缘
            val scrimColor = if (interactive) Color(0xB3000000) else Color(0x88000000)
            // 上方遮罩
            if (cropT > videoBounds.top) {
                drawRect(
                    color = scrimColor,
                    topLeft = Offset(videoBounds.left, videoBounds.top),
                    size = Size(videoBounds.width, cropT - videoBounds.top)
                )
            }
            // 下方遮罩
            if (cropB < videoBounds.bottom) {
                drawRect(
                    color = scrimColor,
                    topLeft = Offset(videoBounds.left, cropB),
                    size = Size(videoBounds.width, videoBounds.bottom - cropB)
                )
            }
            // 左侧遮罩
            if (cropL > videoBounds.left) {
                drawRect(
                    color = scrimColor,
                    topLeft = Offset(videoBounds.left, cropT),
                    size = Size(cropL - videoBounds.left, cropH)
                )
            }
            // 右侧遮罩
            if (cropR < videoBounds.right) {
                drawRect(
                    color = scrimColor,
                    topLeft = Offset(cropR, cropT),
                    size = Size(videoBounds.right - cropR, cropH)
                )
            }

            if (interactive) {
                // 九宫格三分辅助线
                val gridColor = Color.White.copy(alpha = 0.35f)
                val gridStroke = 1.dp.toPx()
                for (i in 1..2) {
                    val gx = cropL + (cropW * i / 3f)
                    drawLine(gridColor, Offset(gx, cropT), Offset(gx, cropB), strokeWidth = gridStroke)
                    val gy = cropT + (cropH * i / 3f)
                    drawLine(gridColor, Offset(cropL, gy), Offset(cropR, gy), strokeWidth = gridStroke)
                }

                // 白色主边框
                drawRect(
                    color = Color.White,
                    topLeft = Offset(cropL, cropT),
                    size = Size(cropW, cropH),
                    style = Stroke(width = 1.8.dp.toPx())
                )

                // 四角 L 形加粗高亮手柄
                val cornerLen = 18.dp.toPx().coerceAtMost(minOf(cropW, cropH) * 0.35f)
                val cornerStroke = 3.6.dp.toPx()
                val accent = Color(0xFFFACC15)

                // 左上
                drawLine(accent, Offset(cropL, cropT), Offset(cropL + cornerLen, cropT), cornerStroke, StrokeCap.Round)
                drawLine(accent, Offset(cropL, cropT), Offset(cropL, cropT + cornerLen), cornerStroke, StrokeCap.Round)
                // 右上
                drawLine(accent, Offset(cropR, cropT), Offset(cropR - cornerLen, cropT), cornerStroke, StrokeCap.Round)
                drawLine(accent, Offset(cropR, cropT), Offset(cropR, cropT + cornerLen), cornerStroke, StrokeCap.Round)
                // 左下
                drawLine(accent, Offset(cropL, cropB), Offset(cropL + cornerLen, cropB), cornerStroke, StrokeCap.Round)
                drawLine(accent, Offset(cropL, cropB), Offset(cropL, cropB - cornerLen), cornerStroke, StrokeCap.Round)
                // 右下
                drawLine(accent, Offset(cropR, cropB), Offset(cropR - cornerLen, cropB), cornerStroke, StrokeCap.Round)
                drawLine(accent, Offset(cropR, cropB), Offset(cropR, cropB - cornerLen), cornerStroke, StrokeCap.Round)

                // 四边中点短条手柄
                val edgeHalf = 10.dp.toPx().coerceAtMost(minOf(cropW, cropH) * 0.22f)
                val midX = (cropL + cropR) * 0.5f
                val midY = (cropT + cropB) * 0.5f
                drawLine(Color.White, Offset(midX - edgeHalf, cropT), Offset(midX + edgeHalf, cropT), 3.dp.toPx(), StrokeCap.Round)
                drawLine(Color.White, Offset(midX - edgeHalf, cropB), Offset(midX + edgeHalf, cropB), 3.dp.toPx(), StrokeCap.Round)
                drawLine(Color.White, Offset(cropL, midY - edgeHalf), Offset(cropL, midY + edgeHalf), 3.dp.toPx(), StrokeCap.Round)
                drawLine(Color.White, Offset(cropR, midY - edgeHalf), Offset(cropR, midY + edgeHalf), 3.dp.toPx(), StrokeCap.Round)
            } else {
                // 只读预览态：细虚线标出裁剪边界
                drawRect(
                    color = Color(0xFFFACC15).copy(alpha = 0.85f),
                    topLeft = Offset(cropL, cropT),
                    size = Size(cropW, cropH),
                    style = Stroke(width = 1.4.dp.toPx(), pathEffect = dashEffect)
                )
            }
        }
    }
}

/**
 * 裁剪模式底部紧凑控制栏：
 * - 第一行：实时目标像素分辨率预览（如 1920×1080 → 608×1080）+ 「完成」按钮；
 * - 第二行：快捷比例预设（9:16 / 3:4 / 1:1 / 自由）+ 「自动去黑边」 + 「重置」。
 */
@Composable
fun CropEditorControlBar(
    sourceWidth: Int,
    sourceHeight: Int,
    cropRect: NormalizedCropRect?,
    isAutoDetecting: Boolean,
    onApplyPreset: (CropAspectPreset) -> Unit,
    onAutoDetectBlackBars: () -> Unit,
    onReset: () -> Unit,
    onDone: () -> Unit,
    modifier: Modifier = Modifier
) {
    val activeRect = cropRect?.takeUnless { it.isFullFrame }
    val outputSize = activeRect?.computeEvenOutputSize(sourceWidth, sourceHeight)
    val resolutionText = if (outputSize != null) {
        "${sourceWidth}×${sourceHeight} → ${outputSize.first}×${outputSize.second}（硬件高质量导出）"
    } else {
        "${sourceWidth}×${sourceHeight}（未裁剪 · 保持无损直拷）"
    }

    Surface(
        shape = RoundedCornerShape(12.dp),
        color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.92f),
        modifier = modifier.fillMaxWidth()
    ) {
        Column(
            modifier = Modifier.padding(horizontal = 10.dp, vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Text(
                    text = resolutionText,
                    style = MaterialTheme.typography.labelSmall,
                    fontWeight = FontWeight.SemiBold,
                    color = if (outputSize != null) Color(0xFFF59E0B) else MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    modifier = Modifier.weight(1f)
                )
                Button(
                    onClick = onDone,
                    shape = RoundedCornerShape(8.dp),
                    contentPadding = androidx.compose.foundation.layout.PaddingValues(horizontal = 12.dp, vertical = 2.dp),
                    colors = ButtonDefaults.buttonColors(
                        containerColor = Color(0xFF0284C7),
                        contentColor = Color.White
                    )
                ) {
                    Text("完成", fontSize = 12.sp, fontWeight = FontWeight.Bold)
                }
            }

            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                CropAspectPreset.entries.forEach { preset ->
                    val highlight916 = preset == CropAspectPreset.PORTRAIT_9_16
                    Surface(
                        shape = RoundedCornerShape(8.dp),
                        color = if (highlight916) Color(0xFF451A03) else MaterialTheme.colorScheme.surface,
                        modifier = Modifier
                            .clip(RoundedCornerShape(8.dp))
                            .clickable { onApplyPreset(preset) }
                    ) {
                        Text(
                            text = preset.label,
                            style = MaterialTheme.typography.labelSmall,
                            fontWeight = FontWeight.Bold,
                            color = if (highlight916) Color(0xFFF59E0B) else MaterialTheme.colorScheme.onSurface,
                            modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp)
                        )
                    }
                }

                Surface(
                    shape = RoundedCornerShape(8.dp),
                    color = Color(0xFF0C4A6E),
                    modifier = Modifier
                        .clip(RoundedCornerShape(8.dp))
                        .clickable(enabled = !isAutoDetecting, onClick = onAutoDetectBlackBars)
                ) {
                    Text(
                        text = if (isAutoDetecting) "检测中…" else "✨ 自动去黑边",
                        style = MaterialTheme.typography.labelSmall,
                        fontWeight = FontWeight.Bold,
                        color = Color(0xFF38BDF8),
                        modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp)
                    )
                }

                Surface(
                    shape = RoundedCornerShape(8.dp),
                    color = MaterialTheme.colorScheme.surface,
                    modifier = Modifier
                        .clip(RoundedCornerShape(8.dp))
                        .clickable(onClick = onReset)
                ) {
                    Text(
                        text = "重置",
                        style = MaterialTheme.typography.labelSmall,
                        fontWeight = FontWeight.SemiBold,
                        color = MaterialTheme.colorScheme.error,
                        modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp)
                    )
                }
            }
        }
    }
}
