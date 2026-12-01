package com.lossless.videocutter.ui.components

import android.net.Uri
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.lossless.videocutter.model.VideoSegment
import com.lossless.videocutter.util.FormatUtils
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlin.math.roundToInt

private val PlayheadYellow = Color(0xFFFACC15)
private const val SCRUB_SEEK_THROTTLE_MS = 70L // 60ms~80ms 拖动节流，避免解码队列堆积

@Composable
fun FilmstripTimeline(
    segments: List<VideoSegment>,
    isMultiSource: Boolean,
    selectedSegmentId: Long?,
    editedDurationMs: Long,
    editedPositionMs: Long,
    dpPerSecond: Float,
    thumbnailsByUri: Map<Uri, List<Pair<Long, ImageBitmap>>>,
    onSelectSegment: (Long) -> Unit,
    onAppendVideoClick: () -> Unit,
    onScrubStart: () -> Unit,
    onScrubPosition: (Long) -> Unit,
    onScrubThrottledSeek: (Long) -> Unit,
    onScrubFinished: (Long) -> Unit,
    modifier: Modifier = Modifier
) {
    val density = LocalDensity.current
    val pxPerSecond = with(density) { dpPerSecond.dp.toPx() }.coerceAtLeast(1f)
    val scrollState = rememberScrollState()
    var wasUserScrolling by remember { mutableStateOf(false) }
    var lastLiveSeekClock by remember { mutableLongStateOf(0L) }

    // 监听用户手动滑动时间轴：
    // - 开始拖动：立即通知切换 CLOSEST_SYNC 并挂起缩略图抽帧
    // - 拖动过程：70ms 节流 seekTo，杜绝解码队列拥塞
    // - 手指松开：执行最终一次精准 seek 并恢复 EXACT
    LaunchedEffect(scrollState, pxPerSecond, editedDurationMs) {
        snapshotFlow { scrollState.isScrollInProgress to scrollState.value }
            .distinctUntilChanged()
            .collect { (scrolling, scrollX) ->
                val computedMs = ((scrollX / pxPerSecond) * 1000f).toLong()
                    .coerceIn(0L, editedDurationMs)
                if (scrolling) {
                    if (!wasUserScrolling) {
                        wasUserScrolling = true
                        onScrubStart()
                    }
                    onScrubPosition(computedMs)
                    val now = android.os.SystemClock.elapsedRealtime()
                    if (now - lastLiveSeekClock >= SCRUB_SEEK_THROTTLE_MS) {
                        lastLiveSeekClock = now
                        onScrubThrottledSeek(computedMs)
                    }
                } else if (wasUserScrolling) {
                    wasUserScrolling = false
                    onScrubPosition(computedMs)
                    onScrubFinished(computedMs)
                }
            }
    }

    // 播放中、缩放轨道或外部微调时，自动将轨道对齐到中心指针
    LaunchedEffect(editedPositionMs, pxPerSecond, scrollState.maxValue) {
        if (!scrollState.isScrollInProgress) {
            val targetScrollX = ((editedPositionMs / 1000f) * pxPerSecond).roundToInt()
                .coerceIn(0, scrollState.maxValue)
            if (kotlin.math.abs(scrollState.value - targetScrollX) > 1) {
                scrollState.scrollTo(targetScrollX)
            }
        }
    }

    val totalTrackWidthDp = ((editedDurationMs / 1000f) * dpPerSecond).coerceAtLeast(24f).dp

    BoxWithConstraints(
        modifier = modifier
            .fillMaxWidth()
            .height(106.dp)
            .clip(RoundedCornerShape(14.dp))
            .background(Color(0xFF0A0D14))
    ) {
        val halfViewportWidth = maxWidth / 2

        Column(
            modifier = Modifier
                .fillMaxSize()
                .horizontalScroll(scrollState)
        ) {
            // 1. 顶部时间刻度尺
            Row(
                modifier = Modifier
                    .height(26.dp)
                    .padding(top = 4.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Spacer(modifier = Modifier.width(halfViewportWidth))
                TimeRulerStrip(
                    editedDurationMs = editedDurationMs,
                    dpPerSecond = dpPerSecond,
                    modifier = Modifier
                        .width(totalTrackWidthDp)
                        .fillMaxHeight()
                )
                Spacer(modifier = Modifier.width(halfViewportWidth))
            }

            // 2. 多段视频缩略图轨道 + 末尾「+」追加按钮（剪映同款）
            Row(
                modifier = Modifier
                    .height(68.dp)
                    .padding(vertical = 4.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Spacer(modifier = Modifier.width(halfViewportWidth))

                segments.forEachIndexed { index, segment ->
                    val segWidthDp = ((segment.durationMs / 1000f) * dpPerSecond)
                        .coerceAtLeast(20f).dp
                    val isSelected = segment.id == selectedSegmentId
                    val segThumbs = thumbnailsByUri[segment.sourceUri].orEmpty()

                    ClipThumbnailBlock(
                        segment = segment,
                        index = index,
                        showSourceName = isMultiSource,
                        isSelected = isSelected,
                        thumbnails = segThumbs,
                        onClick = { onSelectSegment(segment.id) },
                        modifier = Modifier
                            .width(segWidthDp)
                            .fillMaxHeight()
                            .padding(horizontal = 1.dp)
                    )
                }

                Spacer(modifier = Modifier.width(8.dp))

                // 轨道末尾醒目的「+」添加视频按钮
                Box(
                    modifier = Modifier
                        .size(34.dp)
                        .clip(CircleShape)
                        .background(Color.White)
                        .clickable(onClick = onAppendVideoClick),
                    contentAlignment = Alignment.Center
                ) {
                    Text(
                        text = "+",
                        fontSize = 20.sp,
                        fontWeight = FontWeight.Bold,
                        color = Color(0xFF0F172A)
                    )
                }

                Spacer(modifier = Modifier.width((halfViewportWidth - 42.dp).coerceAtLeast(8.dp)))
            }
        }

        // 3. 居中固定的黄色播放头指针
        Box(
            modifier = Modifier
                .align(Alignment.Center)
                .width(2.5.dp)
                .fillMaxHeight()
                .padding(vertical = 4.dp)
                .background(PlayheadYellow, RoundedCornerShape(2.dp))
        )
    }
}

@Composable
private fun TimeRulerStrip(
    editedDurationMs: Long,
    dpPerSecond: Float,
    modifier: Modifier = Modifier
) {
    val majorStepSec = when {
        dpPerSecond >= 60f -> 1
        dpPerSecond >= 28f -> 2
        dpPerSecond >= 14f -> 5
        dpPerSecond >= 7f -> 10
        else -> 30
    }
    val totalSec = ((editedDurationMs + 999L) / 1000L).toInt().coerceAtLeast(1)
    val textPaint = remember {
        android.graphics.Paint().apply {
            color = android.graphics.Color.parseColor("#94A3B8")
            isAntiAlias = true
            typeface = android.graphics.Typeface.MONOSPACE
        }
    }

    Canvas(modifier = modifier) {
        val pxPerSec = dpPerSecond.dp.toPx()
        val tickColor = Color(0xFF64748B)
        textPaint.textSize = 10.sp.toPx()
        val textBaselineY = 11.dp.toPx()
        val minorStepSec = (majorStepSec / 2).coerceAtLeast(1)

        var s = 0
        while (s <= totalSec) {
            val x = s * pxPerSec
            if (x <= size.width + 1f) {
                val isMajor = s % majorStepSec == 0
                val tickHeight = if (isMajor) 7.dp.toPx() else 3.dp.toPx()
                drawLine(
                    color = tickColor,
                    start = Offset(x, size.height - tickHeight),
                    end = Offset(x, size.height),
                    strokeWidth = if (isMajor) 1.5f else 1f
                )
                if (isMajor) {
                    val mins = s / 60
                    val secs = s % 60
                    val label = String.format(java.util.Locale.US, "%02d:%02d", mins, secs)
                    drawContext.canvas.nativeCanvas.drawText(label, x + 2.dp.toPx(), textBaselineY, textPaint)
                }
            }
            s += minorStepSec
        }
    }
}

@Composable
private fun ClipThumbnailBlock(
    segment: VideoSegment,
    index: Int,
    showSourceName: Boolean,
    isSelected: Boolean,
    thumbnails: List<Pair<Long, ImageBitmap>>,
    onClick: () -> Unit,
    modifier: Modifier = Modifier
) {
    val shape = RoundedCornerShape(6.dp)
    val borderColor = if (isSelected) PlayheadYellow else Color(0xFF334155)
    val borderWidth = if (isSelected) 2.5.dp else 1.dp

    Box(
        modifier = modifier
            .clip(shape)
            .background(Color(0xFF1E293B))
            .border(borderWidth, borderColor, shape)
            .clickable(onClick = onClick)
    ) {
        if (thumbnails.isNotEmpty()) {
            Canvas(modifier = Modifier.fillMaxSize()) {
                val tileWidthPx = (size.height * 16f / 9f).coerceAtLeast(36f)
                val tileCount = kotlin.math.ceil(size.width / tileWidthPx).toInt().coerceAtLeast(1)
                val segDur = segment.durationMs.coerceAtLeast(1L)

                for (i in 0 until tileCount) {
                    val leftPx = (i * tileWidthPx).roundToInt()
                    val rightPx = (((i + 1) * tileWidthPx).roundToInt()).coerceAtMost(size.width.roundToInt())
                    val drawW = (rightPx - leftPx).coerceAtLeast(1)
                    val ratio = (i + 0.5f) / tileCount.toFloat()
                    val targetSourceMs = segment.startMs + (segDur * ratio).toLong()

                    val nearest = findNearestThumbnail(thumbnails, targetSourceMs)
                    if (nearest != null) {
                        drawImage(
                            image = nearest,
                            dstOffset = IntOffset(leftPx, 0),
                            dstSize = IntSize(drawW, size.height.roundToInt())
                        )
                    }
                }
            }
        }

        val namePrefix = if (showSourceName) {
            "${segment.sourceName.substringBeforeLast('.').take(6)} · "
        } else {
            ""
        }

        Surface(
            color = Color.Black.copy(alpha = 0.65f),
            shape = RoundedCornerShape(4.dp),
            modifier = Modifier
                .align(Alignment.BottomStart)
                .padding(4.dp)
        ) {
            Text(
                text = "#${index + 1} $namePrefix${FormatUtils.formatDurationChinese(segment.durationMs)}",
                style = MaterialTheme.typography.labelSmall,
                fontSize = 10.sp,
                fontWeight = FontWeight.SemiBold,
                color = if (isSelected) PlayheadYellow else Color.White,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.padding(horizontal = 4.dp, vertical = 1.dp)
            )
        }
    }
}

private fun findNearestThumbnail(
    thumbnails: List<Pair<Long, ImageBitmap>>,
    targetMs: Long
): ImageBitmap? {
    if (thumbnails.isEmpty()) return null
    var low = 0
    var high = thumbnails.lastIndex
    while (low < high) {
        val mid = (low + high) ushr 1
        if (thumbnails[mid].first < targetMs) {
            low = mid + 1
        } else {
            high = mid
        }
    }
    if (low > 0) {
        val prevDiff = kotlin.math.abs(thumbnails[low - 1].first - targetMs)
        val currDiff = kotlin.math.abs(thumbnails[low].first - targetMs)
        if (prevDiff < currDiff) return thumbnails[low - 1].second
    }
    return thumbnails[low].second
}
