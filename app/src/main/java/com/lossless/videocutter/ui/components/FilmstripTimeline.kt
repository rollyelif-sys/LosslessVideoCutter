package com.lossless.videocutter.ui.components

import android.net.Uri
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.calculateCentroid
import androidx.compose.foundation.gestures.calculateZoom
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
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
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.lossless.videocutter.engine.SmartKeyframeResult
import com.lossless.videocutter.engine.ThumbnailCacheManager
import com.lossless.videocutter.model.SmartKeyframeLevel
import com.lossless.videocutter.model.VideoSegment
import com.lossless.videocutter.ui.LosslessSyncHint
import com.lossless.videocutter.util.CrashLogger
import com.lossless.videocutter.util.FormatUtils
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.Locale
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.roundToInt
import kotlin.math.roundToLong

private val PlayheadYellow = Color(0xFFFACC15)
private val SyncMarkerCyan = Color(0xFF38BDF8)
private val SmartKeyframeAmber = Color(0xFFF59E0B)
private val NormalKeyframeMuted = Color(0xFF94A3B8)
private val WaveformMint = Color(0xFF34D399)
private const val THUMB_TARGET_WIDTH_PX = 280
private const val THUMB_TARGET_HEIGHT_PX = 280
private const val THUMB_TILE_ASPECT = 1.1f
private const val MAX_DP_PER_SECOND = 115f
// 限制时间轴轨道总宽度上限，防止长视频放大时撑爆 Compose Constraints / HWUI 纹理导致闪退
private const val MAX_SAFE_TRACK_WIDTH_DP = 14_000f

@Volatile
private var lastTimelineDrawErrMs: Long = 0L

private data class VisibleThumbSlot(
    val sourceUri: Uri,
    val fileSize: Long,
    val lastModified: Long,
    val quantizedTimeMs: Long,
    val cacheKey: String
)

@Composable
fun FilmstripTimeline(
    segments: List<VideoSegment>,
    isMultiSource: Boolean,
    selectedSegmentId: Long?,
    editedDurationMs: Long,
    isExternalScrubbing: Boolean,
    isScrubbingFlow: StateFlow<Boolean>,
    editedPositionMsProvider: () -> Long,
    losslessSyncHintProvider: () -> LosslessSyncHint?,
    keyframesByUri: Map<Uri, LongArray> = emptyMap(),
    smartKeyframesByUri: Map<Uri, LongArray> = emptyMap(),
    smartResultsByUri: Map<Uri, SmartKeyframeResult> = emptyMap(),
    smartKeyframeLevel: SmartKeyframeLevel = SmartKeyframeLevel.BALANCED,
    isSmartAnalyzing: Boolean = false,
    smartAnalyzeProgressPercent: Int = 100,
    smartFilteredCount: Int = 0,
    smartTotalCount: Int = 0,
    snapToKeyframeEnabled: Boolean = true,
    isCompatibleTranscodeMode: Boolean = false,
    onCycleSmartKeyframeLevel: () -> Unit = {},
    onToggleSnapToKeyframe: () -> Unit = {},
    dpPerSecond: Float,
    onDpPerSecondChange: (Float) -> Unit,
    onSelectSegment: (Long) -> Unit,
    onAppendVideoClick: () -> Unit,
    onScrubStart: () -> Unit,
    onScrubPosition: (Long) -> Unit,
    onScrubFinished: (Long) -> Unit,
    modifier: Modifier = Modifier
) {
    val context = LocalContext.current
    val density = LocalDensity.current
    val uiScope = rememberCoroutineScope()

    val scrollState = rememberScrollState()
    var wasUserScrolling by remember { mutableStateOf(false) }
    var isPinchZooming by remember { mutableStateOf(false) }
    var pendingAnchorScrollX by remember { mutableStateOf<Int?>(null) }

    // 缩略图版本号：每从 L2 磁盘或抽帧新加载进 L1 缓存时递增，触发轻量局部重绘
    var thumbRenderVersion by remember { mutableIntStateOf(0) }
    // 缓存各源视频的 lastModified 时间戳，避免重复查 ContentResolver
    var lastModifiedByUri by remember { mutableStateOf<Map<Uri, Long>>(emptyMap()) }

    val latestDpPerSecond by rememberUpdatedState(dpPerSecond)
    val latestOnDpPerSecondChange by rememberUpdatedState(onDpPerSecondChange)

    val uniqueSourceUris = remember(segments) { segments.map { it.sourceUri }.distinct() }
    LaunchedEffect(uniqueSourceUris) {
        val resolved = withContext(Dispatchers.IO) {
            uniqueSourceUris.associateWith { uri ->
                ThumbnailCacheManager.resolveLastModified(context, uri)
            }
        }
        lastModifiedByUri = resolved
    }

    val safeEditedDurationMs = editedDurationMs.coerceAtLeast(0L)
    val totalDurationSec = (safeEditedDurationMs / 1000f).coerceAtLeast(1f)
    val safeMaxDpPerSecond = (MAX_SAFE_TRACK_WIDTH_DP / totalDurationSec).coerceIn(1.5f, MAX_DP_PER_SECOND)
    val safeDpPerSecond = dpPerSecond.takeIf { it.isFinite() }?.coerceIn(1.5f, safeMaxDpPerSecond) ?: 24f.coerceAtMost(safeMaxDpPerSecond)
    val pxPerSecond = with(density) { safeDpPerSecond.dp.toPx() }.takeIf { it.isFinite() }?.coerceAtLeast(1f) ?: 1f

    // 当双指缩放触发锚点滚动修正时，等待新布局 maxValue 就绪后立刻对齐，并同步更新中心游标时间，避免松手回跳
    LaunchedEffect(safeDpPerSecond, scrollState.maxValue, pendingAnchorScrollX) {
        val target = pendingAnchorScrollX
        if (target != null) {
            val maxScroll = scrollState.maxValue.coerceAtLeast(0)
            val clampedScrollX = target.coerceIn(0, maxScroll)
            scrollState.scrollTo(clampedScrollX)
            val newCenterMs = ((clampedScrollX / pxPerSecond) * 1000f).toLong()
                .coerceIn(0L, safeEditedDurationMs)
            onScrubPosition(newCenterMs)
            pendingAnchorScrollX = null
        }
    }

    // 监听用户单指手动滑动时间轴（双指缩放期间屏蔽单指拖动）
    LaunchedEffect(scrollState, pxPerSecond, safeEditedDurationMs) {
        snapshotFlow { Triple(scrollState.isScrollInProgress, scrollState.value, isPinchZooming) }
            .distinctUntilChanged()
            .collect { (scrolling, scrollX, pinching) ->
                if (pinching) {
                    if (wasUserScrolling) {
                        wasUserScrolling = false
                    }
                    return@collect
                }
                val computedMs = ((scrollX / pxPerSecond) * 1000f).toLong()
                    .coerceIn(0L, safeEditedDurationMs)
                if (scrolling) {
                    if (!wasUserScrolling) {
                        wasUserScrolling = true
                        onScrubStart()
                    }
                    onScrubPosition(computedMs)
                } else if (wasUserScrolling) {
                    wasUserScrolling = false
                    onScrubFinished(computedMs)
                }
            }
    }

    // 播放中、拖动主进度条或外部微调时同步滚动位置
    LaunchedEffect(scrollState, pxPerSecond, safeEditedDurationMs) {
        snapshotFlow {
            Triple(editedPositionMsProvider(), scrollState.maxValue, isExternalScrubbing)
        }
            .distinctUntilChanged()
            .collect { (posMs, maxVal, _) ->
                if (!scrollState.isScrollInProgress && !wasUserScrolling && !isPinchZooming && pendingAnchorScrollX == null) {
                    val safeMax = maxVal.coerceAtLeast(0)
                    val targetScrollX = ((posMs.coerceAtLeast(0L) / 1000f) * pxPerSecond).roundToInt()
                        .coerceIn(0, safeMax)
                    if (abs(scrollState.value - targetScrollX) > 1) {
                        scrollState.scrollTo(targetScrollX)
                    }
                }
            }
    }

    Column(
        modifier = modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(4.dp)
    ) {
        BoxWithConstraints(modifier = Modifier.fillMaxWidth()) {
            val viewportWidthDp = maxWidth.value.coerceAtLeast(160f)
            val viewportWidthPx = with(density) { maxWidth.toPx() }.coerceAtLeast(160f)
            val halfViewportWidth = maxWidth / 2
            val halfViewportPx = viewportWidthPx / 2f

            // 最小缩放：完整展示整条时间轴（左右留余量）
            val minDpPerSecond = remember(viewportWidthDp, totalDurationSec, safeMaxDpPerSecond) {
                val rawMin = ((viewportWidthDp * 0.85f) / totalDurationSec).coerceIn(1.5f, 24f)
                rawMin.coerceAtMost(safeMaxDpPerSecond)
            }

            // 视口虚拟化懒加载：导入后延迟 350ms 让 ExoPlayer 优先完成首帧渲染，避免抢占硬件解码器
            LaunchedEffect(segments, safeDpPerSecond, viewportWidthPx, lastModifiedByUri) {
                if (segments.isEmpty()) return@LaunchedEffect
                delay(350L)
                val tileWidthPx = with(density) { (72.dp.toPx() * THUMB_TILE_ASPECT).coerceAtLeast(36f) }
                val quantStepMs = quantizeStepMsForZoom(safeDpPerSecond)

                snapshotFlow { scrollState.value }
                    .distinctUntilChanged { old, new -> abs(old - new) < (tileWidthPx * 0.5f).toInt() }
                    .collectLatest { scrollX ->
                        val visibleCenterMs = ((scrollX / pxPerSecond) * 1000f).toLong()
                        val viewportDurMs = ((viewportWidthPx / pxPerSecond) * 1000f).toLong().coerceAtLeast(1_000L)
                        val windowStartMs = (visibleCenterMs - viewportDurMs * 1.5f).toLong().coerceAtLeast(0L)
                        val windowEndMs = (visibleCenterMs + viewportDurMs * 1.5f).toLong()

                        val neededSlots = collectVisibleThumbSlots(
                            segments = segments,
                            dpPerSecond = safeDpPerSecond,
                            pxPerSecond = pxPerSecond,
                            tileWidthPx = tileWidthPx,
                            quantStepMs = quantStepMs,
                            windowStartMs = windowStartMs,
                            windowEndMs = windowEndMs,
                            lastModifiedByUri = lastModifiedByUri
                        )

                        var loadedInBatch = 0
                        for (slot in neededSlots) {
                            if (ThumbnailCacheManager.getFromMemory(slot.cacheKey) != null) continue
                            val bmp = ThumbnailCacheManager.loadThumbnail(
                                context = context,
                                sourceUri = slot.sourceUri,
                                fileSize = slot.fileSize,
                                lastModified = slot.lastModified,
                                quantizedTimeMs = slot.quantizedTimeMs,
                                targetWidth = THUMB_TARGET_WIDTH_PX,
                                targetHeight = THUMB_TARGET_HEIGHT_PX,
                                isScrubbingFlow = isScrubbingFlow
                            )
                            if (bmp != null) {
                                loadedInBatch++
                                if (loadedInBatch % 2 == 1) {
                                    thumbRenderVersion++
                                }
                            }
                        }
                        if (loadedInBatch > 0) {
                            thumbRenderVersion++
                        }
                    }
            }

            Column(
                modifier = Modifier.fillMaxWidth(),
                verticalArrangement = Arrangement.spacedBy(4.dp)
            ) {
                // 顶部轻量单行条：左侧关键帧对齐提示，右侧「智能筛帧」「吸附关键帧」双胶囊开关 +「重置」
                TimelineAlignmentHeaderBar(
                    syncHintProvider = losslessSyncHintProvider,
                    smartKeyframeLevel = smartKeyframeLevel,
                    isSmartAnalyzing = isSmartAnalyzing,
                    smartAnalyzeProgressPercent = smartAnalyzeProgressPercent,
                    smartFilteredCount = smartFilteredCount,
                    smartTotalCount = smartTotalCount,
                    snapToKeyframeEnabled = snapToKeyframeEnabled,
                    isCompatibleTranscodeMode = isCompatibleTranscodeMode,
                    onCycleSmartKeyframeLevel = onCycleSmartKeyframeLevel,
                    onToggleSnapToKeyframe = onToggleSnapToKeyframe,
                    onResetZoom = {
                        onDpPerSecondChange(minDpPerSecond)
                    }
                )

                val totalTrackWidthDp = ((safeEditedDurationMs / 1000f) * safeDpPerSecond)
                    .takeIf { it.isFinite() }
                    ?.coerceIn(24f, MAX_SAFE_TRACK_WIDTH_DP)
                    ?.dp ?: 24.dp

                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(98.dp)
                        .clip(RoundedCornerShape(12.dp))
                        .background(Color(0xFF0A0D14))
                        // 多指双指捏合缩放手势（Initial 阶段拦截两指事件，彻底隔离单指滚动与切段误触）
                        .pointerInput(safeEditedDurationMs, viewportWidthPx, minDpPerSecond, safeMaxDpPerSecond) {
                            awaitEachGesture {
                                var localPinching = false
                                while (true) {
                                    val event = awaitPointerEvent(PointerEventPass.Initial)
                                    val pressedCount = event.changes.count { it.pressed }
                                    if (pressedCount >= 2) {
                                        if (!localPinching) {
                                            localPinching = true
                                            isPinchZooming = true
                                        }
                                        val zoom = event.calculateZoom()
                                        if (zoom != 1f && zoom.isFinite()) {
                                            val oldDp = latestDpPerSecond.takeIf { it.isFinite() }
                                                ?.coerceIn(minDpPerSecond, safeMaxDpPerSecond)
                                                ?: minDpPerSecond
                                            val newDp = (oldDp * zoom).coerceIn(minDpPerSecond, safeMaxDpPerSecond)
                                            if (abs(newDp - oldDp) > 0.05f) {
                                                val centroid = event.calculateCentroid(useCurrent = true)
                                                val anchorX = if (centroid != Offset.Unspecified && centroid.x.isFinite()) {
                                                    centroid.x
                                                } else {
                                                    halfViewportPx
                                                }
                                                val oldPxPerSec = with(density) { oldDp.dp.toPx() }.coerceAtLeast(1f)
                                                val newPxPerSec = with(density) { newDp.dp.toPx() }.coerceAtLeast(1f)
                                                val anchorTimeSec = (scrollState.value + anchorX - halfViewportPx) / oldPxPerSec
                                                val rawScrollX = anchorTimeSec * newPxPerSec - (anchorX - halfViewportPx)
                                                if (rawScrollX.isFinite()) {
                                                    pendingAnchorScrollX = rawScrollX.roundToInt().coerceAtLeast(0)
                                                    latestOnDpPerSecondChange(newDp)
                                                }
                                            }
                                        }
                                        event.changes.forEach { it.consume() }
                                    } else if (pressedCount == 0) {
                                        if (localPinching) {
                                            localPinching = false
                                            isPinchZooming = false
                                            val finalPxPerSec = with(density) {
                                                latestDpPerSecond.coerceIn(minDpPerSecond, safeMaxDpPerSecond).dp.toPx()
                                            }.coerceAtLeast(1f)
                                            val finalMs = ((scrollState.value / finalPxPerSec) * 1000f).toLong()
                                                .coerceIn(0L, safeEditedDurationMs)
                                            onScrubFinished(finalMs)
                                        }
                                        break
                                    } else if (localPinching) {
                                        // 尾指尚未抬起（2 -> 1）：持续消费事件，严防误触发单指拖动或切段
                                        event.changes.forEach { it.consume() }
                                    }
                                }
                            }
                        }
                ) {
                    Column(
                        modifier = Modifier
                            .fillMaxSize()
                            .horizontalScroll(scrollState, enabled = !isPinchZooming)
                    ) {
                        // 1. 顶部时间刻度尺（支持双击一键重置缩放看全貌）
                        Row(
                            modifier = Modifier
                                .height(22.dp)
                                .pointerInput(minDpPerSecond) {
                                    detectTapGestures(
                                        onDoubleTap = {
                                            uiScope.launch {
                                                latestOnDpPerSecondChange(minDpPerSecond)
                                            }
                                        }
                                    )
                                },
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Spacer(modifier = Modifier.width(halfViewportWidth))
                            TimeRulerStrip(
                                editedDurationMs = safeEditedDurationMs,
                                dpPerSecond = safeDpPerSecond,
                                modifier = Modifier
                                    .width(totalTrackWidthDp)
                                    .fillMaxHeight()
                            )
                            Spacer(modifier = Modifier.width(halfViewportWidth))
                        }

                        // 2. 多段视频缩略图轨道 + 末尾「+」追加按钮（剪映同款，72dp 清晰高度）
                        Row(
                            modifier = Modifier
                                .height(72.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Spacer(modifier = Modifier.width(halfViewportWidth))

                            val quantStepMs = quantizeStepMsForZoom(safeDpPerSecond)

                            segments.forEachIndexed { index, segment ->
                                val segWidthDp = ((segment.durationMs.coerceAtLeast(1L) / 1000f) * safeDpPerSecond)
                                    .takeIf { it.isFinite() }
                                    ?.coerceIn(20f, MAX_SAFE_TRACK_WIDTH_DP)
                                    ?.dp ?: 20.dp
                                val isSelected = segment.id == selectedSegmentId
                                val lastMod = lastModifiedByUri[segment.sourceUri] ?: 0L

                                ClipThumbnailBlock(
                                    segment = segment,
                                    index = index,
                                    showSourceName = isMultiSource,
                                    isSelected = isSelected,
                                    lastModified = lastMod,
                                    quantStepMs = quantStepMs,
                                    keyframes = keyframesByUri[segment.sourceUri],
                                    smartKeyframes = if (smartKeyframeLevel != SmartKeyframeLevel.ALL) {
                                        smartKeyframesByUri[segment.sourceUri]
                                    } else {
                                        null
                                    },
                                    smartResult = smartResultsByUri[segment.sourceUri],
                                    renderVersion = thumbRenderVersion,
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

                    // 2.5 无损真实切点前向吸附虚线刻度与偏移高亮带（仅极速无损直拷模式且存在 >= 0.1s 偏移时绘制）
                    LosslessSyncOverlayCanvas(
                        syncHintProvider = losslessSyncHintProvider,
                        currentEditedMsProvider = editedPositionMsProvider,
                        pxPerSecond = pxPerSecond,
                        modifier = Modifier.matchParentSize()
                    )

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
        }
    }
}

@Composable
private fun TimelineAlignmentHeaderBar(
    syncHintProvider: () -> LosslessSyncHint?,
    smartKeyframeLevel: SmartKeyframeLevel,
    isSmartAnalyzing: Boolean,
    smartAnalyzeProgressPercent: Int,
    smartFilteredCount: Int,
    smartTotalCount: Int,
    snapToKeyframeEnabled: Boolean,
    isCompatibleTranscodeMode: Boolean,
    onCycleSmartKeyframeLevel: () -> Unit,
    onToggleSnapToKeyframe: () -> Unit,
    onResetZoom: () -> Unit
) {
    val hint = syncHintProvider()
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 2.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(4.dp)
    ) {
        if (hint != null) {
            val hintText = if (hint.isAligned) {
                "✓ 关键帧已对齐"
            } else {
                val shiftSec = hint.shiftDeltaMs / 1000.0
                val formattedShift = String.format(Locale.US, "-%.1fs", shiftSec)
                "切点前移 $formattedShift"
            }
            val hintColor = if (hint.isAligned) Color(0xFF4ADE80) else SyncMarkerCyan
            Text(
                text = hintText,
                style = MaterialTheme.typography.labelSmall,
                fontWeight = FontWeight.Medium,
                color = hintColor,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f)
            )
        } else {
            Text(
                text = "双指缩放 · 双击重置",
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f)
            )
        }

        // 「智能场景」实时进度与计数胶囊（如 场景分析 68% / 场景 46/380 / 大转场 12/380 / 全部 380）
        val isSmartActive = smartKeyframeLevel != SmartKeyframeLevel.ALL
        val smartCapsuleText = when {
            isSmartAnalyzing -> "场景分析 ${smartAnalyzeProgressPercent}%"
            smartTotalCount > 0 && isSmartActive -> "${smartKeyframeLevel.label} $smartFilteredCount/$smartTotalCount"
            smartTotalCount > 0 -> "全部 $smartTotalCount"
            else -> smartKeyframeLevel.label
        }
        Surface(
            shape = RoundedCornerShape(6.dp),
            color = if (isSmartActive) Color(0xFF451A03) else MaterialTheme.colorScheme.surfaceVariant,
            modifier = Modifier
                .clip(RoundedCornerShape(6.dp))
                .clickable(onClick = onCycleSmartKeyframeLevel)
        ) {
            Text(
                text = smartCapsuleText,
                style = MaterialTheme.typography.labelSmall,
                fontSize = 10.sp,
                fontWeight = FontWeight.Bold,
                color = if (isSmartActive) SmartKeyframeAmber else MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp)
            )
        }

        // 「吸附关键帧」轻量胶囊（无损模式默认开启；兼容合并模式下自动置灰禁用）
        val snapEffective = snapToKeyframeEnabled && !isCompatibleTranscodeMode
        Surface(
            shape = RoundedCornerShape(6.dp),
            color = if (snapEffective) Color(0xFF0C4A6E) else MaterialTheme.colorScheme.surfaceVariant,
            modifier = Modifier
                .clip(RoundedCornerShape(6.dp))
                .clickable(enabled = !isCompatibleTranscodeMode, onClick = onToggleSnapToKeyframe)
        ) {
            Text(
                text = if (isCompatibleTranscodeMode) "吸附(关)" else if (snapToKeyframeEnabled) "吸附✓" else "吸附",
                style = MaterialTheme.typography.labelSmall,
                fontSize = 10.sp,
                fontWeight = FontWeight.Bold,
                color = when {
                    isCompatibleTranscodeMode -> MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.45f)
                    snapToKeyframeEnabled -> SyncMarkerCyan
                    else -> MaterialTheme.colorScheme.onSurfaceVariant
                },
                modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp)
            )
        }

        Text(
            text = "重置",
            style = MaterialTheme.typography.labelSmall,
            fontSize = 10.sp,
            fontWeight = FontWeight.SemiBold,
            color = MaterialTheme.colorScheme.primary,
            modifier = Modifier
                .clip(RoundedCornerShape(6.dp))
                .clickable(onClick = onResetZoom)
                .padding(horizontal = 4.dp, vertical = 2.dp)
        )
    }
}

@Composable
private fun LosslessSyncOverlayCanvas(
    syncHintProvider: () -> LosslessSyncHint?,
    currentEditedMsProvider: () -> Long,
    pxPerSecond: Float,
    modifier: Modifier = Modifier
) {
    val dashEffect = remember { PathEffect.dashPathEffect(floatArrayOf(8f, 6f), 0f) }

    Canvas(modifier = modifier) {
        val hint = syncHintProvider() ?: return@Canvas
        if (hint.isAligned || hint.shiftDeltaMs < 100L) return@Canvas

        val centerX = size.width / 2f
        val deltaPx = (hint.shiftDeltaMs / 1000f) * pxPerSecond
        val syncX = (centerX - deltaPx).coerceAtLeast(0f)
        if (centerX - syncX < 2f) return@Canvas

        // 半透明高亮区：展示真实前向吸附区间
        drawRect(
            color = SyncMarkerCyan.copy(alpha = 0.16f),
            topLeft = Offset(syncX, 26.dp.toPx()),
            size = Size(centerX - syncX, (size.height - 30.dp.toPx()).coerceAtLeast(1f))
        )
        // 半透明虚线刻度：标出真实无损起切位置
        drawLine(
            color = SyncMarkerCyan.copy(alpha = 0.9f),
            start = Offset(syncX, 4.dp.toPx()),
            end = Offset(syncX, size.height - 4.dp.toPx()),
            strokeWidth = 2.dp.toPx(),
            pathEffect = dashEffect
        )
    }
}

private fun quantizeStepMsForZoom(dpPerSecond: Float): Long {
    return when {
        dpPerSecond >= 60f -> 250L
        dpPerSecond >= 28f -> 500L
        dpPerSecond >= 14f -> 1_000L
        dpPerSecond >= 7f -> 2_000L
        else -> 5_000L
    }
}

private fun quantizeTimeMs(rawMs: Long, stepMs: Long): Long {
    if (stepMs <= 1L) return rawMs.coerceAtLeast(0L)
    return ((rawMs.toDouble() / stepMs.toDouble()).roundToLong() * stepMs).coerceAtLeast(0L)
}

private fun collectVisibleThumbSlots(
    segments: List<VideoSegment>,
    dpPerSecond: Float,
    pxPerSecond: Float,
    tileWidthPx: Float,
    quantStepMs: Long,
    windowStartMs: Long,
    windowEndMs: Long,
    lastModifiedByUri: Map<Uri, Long>
): List<VisibleThumbSlot> {
    val result = ArrayList<VisibleThumbSlot>(32)
    val seenKeys = HashSet<String>(32)
    var accEditedMs = 0L

    for (seg in segments) {
        val segDurMs = seg.durationMs.coerceAtLeast(1L)
        val segStartEdited = accEditedMs
        val segEndEdited = accEditedMs + segDurMs
        accEditedMs = segEndEdited

        if (segEndEdited < windowStartMs || segStartEdited > windowEndMs) {
            continue
        }

        val segWidthPx = ((segDurMs / 1000f) * pxPerSecond).coerceAtLeast(20f)
        val tileCount = ceil(segWidthPx / tileWidthPx).toInt().coerceAtLeast(1)
        val lastMod = lastModifiedByUri[seg.sourceUri] ?: 0L

        for (i in 0 until tileCount) {
            val ratio = (i + 0.5f) / tileCount.toFloat()
            val tileEditedMs = segStartEdited + (segDurMs * ratio).toLong()
            if (tileEditedMs < windowStartMs || tileEditedMs > windowEndMs) continue

            val rawSourceMs = seg.startMs + (segDurMs * ratio).toLong()
            val qTimeMs = quantizeTimeMs(rawSourceMs, quantStepMs)
                .coerceIn(0L, (seg.sourceDurationUs / 1000L - 1L).coerceAtLeast(0L))
            val key = ThumbnailCacheManager.buildCacheKey(
                sourceUri = seg.sourceUri,
                fileSize = seg.sourceSizeBytes,
                lastModified = lastMod,
                quantizedTimeMs = qTimeMs,
                targetHeight = THUMB_TARGET_HEIGHT_PX
            )
            if (seenKeys.add(key)) {
                result.add(
                    VisibleThumbSlot(
                        sourceUri = seg.sourceUri,
                        fileSize = seg.sourceSizeBytes,
                        lastModified = lastMod,
                        quantizedTimeMs = qTimeMs,
                        cacheKey = key
                    )
                )
            }
        }
    }
    return result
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
        if (!size.width.isFinite() || !size.height.isFinite() || size.width <= 1f || size.height <= 1f) {
            return@Canvas
        }
        val pxPerSec = dpPerSecond.dp.toPx()
        if (!pxPerSec.isFinite() || pxPerSec <= 0f) return@Canvas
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
                    val label = String.format(Locale.US, "%02d:%02d", mins, secs)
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
    lastModified: Long,
    quantStepMs: Long,
    keyframes: LongArray?,
    smartKeyframes: LongArray?,
    smartResult: SmartKeyframeResult?,
    renderVersion: Int,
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
        Canvas(modifier = Modifier.fillMaxSize()) {
            // 读取 renderVersion 建立 Compose 局部重绘依赖
            @Suppress("UNUSED_VARIABLE")
            val versionTick = renderVersion

            if (!size.width.isFinite() || !size.height.isFinite() || size.width <= 1f || size.height <= 1f) {
                return@Canvas
            }
            val drawHeightInt = size.height.roundToInt().coerceAtLeast(1)
            val canvasWidthInt = size.width.roundToInt().coerceAtLeast(1)

            val tileWidthPx = (size.height * THUMB_TILE_ASPECT).coerceAtLeast(36f)
            val tileCount = ceil(size.width / tileWidthPx).toInt().coerceIn(1, 2000)
            val segDur = segment.durationMs.coerceAtLeast(1L)
            val maxSourceMs = (segment.sourceDurationUs / 1000L - 1L).coerceAtLeast(0L)

            for (i in 0 until tileCount) {
                val leftPx = (i * tileWidthPx).roundToInt().coerceIn(0, canvasWidthInt - 1)
                val rightPx = (((i + 1) * tileWidthPx).roundToInt()).coerceIn(leftPx + 1, canvasWidthInt)
                val drawW = (rightPx - leftPx).coerceAtLeast(1)
                val ratio = (i + 0.5f) / tileCount.toFloat()
                val rawSourceMs = segment.startMs + (segDur * ratio).toLong()
                val qTimeMs = quantizeTimeMs(rawSourceMs, quantStepMs).coerceIn(0L, maxSourceMs)

                val cacheKey = ThumbnailCacheManager.buildCacheKey(
                    sourceUri = segment.sourceUri,
                    fileSize = segment.sourceSizeBytes,
                    lastModified = lastModified,
                    quantizedTimeMs = qTimeMs,
                    targetHeight = THUMB_TARGET_HEIGHT_PX
                )
                val bmp = ThumbnailCacheManager.getFromMemory(cacheKey)
                if (bmp != null && !bmp.isRecycled && bmp.width > 0 && bmp.height > 0) {
                    runCatching {
                        val bmpW = bmp.width
                        val bmpH = bmp.height
                        val srcAspect = bmpW.toFloat() / bmpH.toFloat()
                        val dstAspect = drawW.toFloat() / drawHeightInt.toFloat()
                        val srcOffset: IntOffset
                        val srcSize: IntSize
                        if (srcAspect > dstAspect) {
                            val cropW = (bmpH * dstAspect).roundToInt().coerceIn(1, bmpW)
                            val offsetX = ((bmpW - cropW) / 2).coerceAtLeast(0)
                            srcOffset = IntOffset(offsetX, 0)
                            srcSize = IntSize(cropW, bmpH)
                        } else {
                            val cropH = (bmpW / dstAspect).roundToInt().coerceIn(1, bmpH)
                            val offsetY = ((bmpH - cropH) / 2).coerceAtLeast(0)
                            srcOffset = IntOffset(0, offsetY)
                            srcSize = IntSize(bmpW, cropH)
                        }
                        drawImage(
                            image = bmp.asImageBitmap(),
                            srcOffset = srcOffset,
                            srcSize = srcSize,
                            dstOffset = IntOffset(leftPx, 0),
                            dstSize = IntSize(drawW, drawHeightInt)
                        )
                    }.onFailure { t ->
                        val now = System.currentTimeMillis()
                        if (now - lastTimelineDrawErrMs > 10_000L) {
                            lastTimelineDrawErrMs = now
                            CrashLogger.recordNonFatal("TimelineDrawImage", t)
                        }
                    }
                }
            }

            // 借鉴 LosslessCut：在缩略图底部边缘叠加半透明音轨能量波形条（直观区分人声与安静空镜）
            val waveform = smartResult?.audioWaveform
            val wfWindowUs = smartResult?.waveformWindowUs ?: 0L
            if (waveform != null && waveform.isNotEmpty() && wfWindowUs > 0L && segment.durationUs > 0L) {
                val wfStartUs = smartResult.waveformStartUs
                val segStartUs = segment.resolvedStartUs
                val segDurUs = segment.durationUs.toDouble().coerceAtLeast(1.0)
                val bandHeight = 20.dp.toPx().coerceAtMost(size.height * 0.34f)
                val bandTop = size.height - bandHeight
                val barStepPx = 3.dp.toPx().coerceAtLeast(2f)
                val barStrokePx = 1.8.dp.toPx().coerceAtLeast(1f)
                val minBarH = 1.5.dp.toPx()
                val maxBarH = (bandHeight - 2.dp.toPx()).coerceAtLeast(minBarH)

                // 底层微暗半透明渐变带，确保浅色画面上也能清晰读出音量起伏
                drawRect(
                    color = Color(0x52000000),
                    topLeft = Offset(0f, bandTop),
                    size = Size(size.width, bandHeight)
                )

                val waveColor = WaveformMint.copy(alpha = 0.72f)
                var x = barStepPx * 0.5f
                while (x < size.width) {
                    val t0Us = segStartUs + ((x - barStepPx * 0.5f).coerceAtLeast(0f) / size.width.toDouble() * segDurUs).toLong()
                    val t1Us = segStartUs + ((x + barStepPx * 0.5f).coerceAtMost(size.width) / size.width.toDouble() * segDurUs).toLong()
                    val rawIdx0 = ((t0Us - wfStartUs) / wfWindowUs).toInt()
                    val rawIdx1 = ((t1Us - wfStartUs) / wfWindowUs).toInt()
                    var peak = 0f
                    if (rawIdx1 >= 0 && rawIdx0 <= waveform.lastIndex) {
                        val idx0 = rawIdx0.coerceIn(0, waveform.lastIndex)
                        val idx1 = rawIdx1.coerceIn(idx0, waveform.lastIndex)
                        for (k in idx0..idx1) {
                            val v = waveform[k]
                            if (v > peak) peak = v
                        }
                    }
                    val barH = (minBarH + peak * (maxBarH - minBarH)).coerceIn(minBarH, maxBarH)
                    drawLine(
                        color = waveColor,
                        start = Offset(x, size.height - 1.dp.toPx()),
                        end = Offset(x, (size.height - 1.dp.toPx() - barH).coerceAtLeast(bandTop)),
                        strokeWidth = barStrokePx
                    )
                    x += barStepPx
                }
            }

            // 高反差双色关键帧可视化：
            // - 均衡/精简模式（smartKeyframes != null）：被过滤普通帧仅留底边极细微点，重点变化帧在顶部绘制琥珀金色菱形 + 粗竖线；
            // - 全部模式或分析中（smartKeyframes == null）：绘制全量青色无损关键帧圆点。
            if (keyframes != null && keyframes.isNotEmpty() && segment.durationUs > 0L) {
                val segStartUs = segment.resolvedStartUs
                val segEndUs = segment.resolvedEndUs
                val segDurUs = segment.durationUs.toFloat().coerceAtLeast(1f)
                val isSmartFilterActive = smartKeyframes != null

                if (isSmartFilterActive) {
                    // 被过滤掉的普通关键帧：仅在轨道最底边保留极微弱参考底点，不干扰顶边重点刻度
                    val mutedRadius = 1.1.dp.toPx()
                    val mutedY = (size.height - 3.dp.toPx()).coerceAtLeast(2f)
                    val mutedColor = NormalKeyframeMuted.copy(alpha = 0.22f)
                    var lastMutedX = -999f
                    val minMutedGapPx = 6.dp.toPx()

                    for (kfUs in keyframes) {
                        if (kfUs < segStartUs) continue
                        if (kfUs > segEndUs) break
                        val x = ((kfUs - segStartUs) / segDurUs) * size.width
                        if (x.isFinite() && x in 0f..size.width && x - lastMutedX >= minMutedGapPx) {
                            drawCircle(
                                color = mutedColor,
                                radius = mutedRadius,
                                center = Offset(x, mutedY)
                            )
                            lastMutedX = x
                        }
                    }

                    // 重点变化/转场关键帧：醒目琥珀金色菱形 + 深色描边粗竖线
                    val highlightFrames = smartKeyframes!!
                    if (highlightFrames.isNotEmpty()) {
                        val tickBottomY = 24.dp.toPx().coerceAtMost(size.height * 0.45f)
                        val tickOuterStroke = 3.6.dp.toPx()
                        val tickInnerStroke = 2.2.dp.toPx()
                        val diamondHalf = 4.2.dp.toPx()
                        val diamondCenterY = diamondHalf + 1.2.dp.toPx()
                        val outlineStroke = Stroke(width = 1.1.dp.toPx())
                        val outlineDark = Color(0xCC0F172A)
                        val diamondPath = Path()
                        var lastSmartX = -999f
                        val minSmartGapPx = 8.dp.toPx()

                        for (skfUs in highlightFrames) {
                            if (skfUs < segStartUs) continue
                            if (skfUs > segEndUs) break
                            val x = ((skfUs - segStartUs) / segDurUs) * size.width
                            if (x.isFinite() && x in 0f..size.width && x - lastSmartX >= minSmartGapPx) {
                                // 深色底边线 + 琥珀金色粗竖线
                                drawLine(
                                    color = outlineDark,
                                    start = Offset(x, diamondCenterY),
                                    end = Offset(x, tickBottomY),
                                    strokeWidth = tickOuterStroke
                                )
                                drawLine(
                                    color = SmartKeyframeAmber,
                                    start = Offset(x, diamondCenterY),
                                    end = Offset(x, tickBottomY),
                                    strokeWidth = tickInnerStroke
                                )
                                // 顶部琥珀金色菱形标记（带深色描边，浅色画面也清晰锐利）
                                diamondPath.reset()
                                diamondPath.moveTo(x, diamondCenterY - diamondHalf)
                                diamondPath.lineTo(x + diamondHalf, diamondCenterY)
                                diamondPath.lineTo(x, diamondCenterY + diamondHalf)
                                diamondPath.lineTo(x - diamondHalf, diamondCenterY)
                                diamondPath.close()
                                drawPath(path = diamondPath, color = SmartKeyframeAmber)
                                drawPath(path = diamondPath, color = outlineDark, style = outlineStroke)
                                lastSmartX = x
                            }
                        }
                    }
                } else {
                    // 「全部」模式或后台尚未分析完成：绘制全量青色关键帧点
                    val dotRadius = 2.dp.toPx()
                    val dotY = 4.5.dp.toPx()
                    val dotColor = SyncMarkerCyan.copy(alpha = 0.85f)
                    var lastDrawnX = -999f
                    val minGapPx = 6.dp.toPx()

                    for (kfUs in keyframes) {
                        if (kfUs < segStartUs) continue
                        if (kfUs > segEndUs) break
                        val x = ((kfUs - segStartUs) / segDurUs) * size.width
                        if (x.isFinite() && x in 0f..size.width && x - lastDrawnX >= minGapPx) {
                            drawCircle(
                                color = dotColor,
                                radius = dotRadius,
                                center = Offset(x, dotY)
                            )
                            lastDrawnX = x
                        }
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
