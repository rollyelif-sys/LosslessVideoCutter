package com.lossless.videocutter.engine

import android.content.Context
import android.graphics.Bitmap
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.os.Build
import com.lossless.videocutter.model.SmartKeyframeLevel
import com.lossless.videocutter.util.CrashLogger
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import java.util.Arrays
import java.util.concurrent.ConcurrentHashMap
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * 智能筛帧结果快照（按档位 O(1) 取出，切换档位零重算）。
 * 注意：balancedSyncUs / compactSyncUs 均严格返回绝对阈值筛选后的真实列表（哪怕全片静止为 0 帧，也绝不回退全量）。
 */
data class SmartKeyframeResult(
    val allSyncUs: LongArray,
    val balancedSyncUs: LongArray,
    val compactSyncUs: LongArray
) {
    fun forLevel(level: SmartKeyframeLevel): LongArray = when (level) {
        SmartKeyframeLevel.BALANCED -> balancedSyncUs
        SmartKeyframeLevel.COMPACT -> compactSyncUs
        SmartKeyframeLevel.ALL -> allSyncUs
    }
}

/**
 * 100% 纯本地轻量级智能筛帧分析器（零外部 AI 模型依赖、不增包体）：
 * 1. 极速采样：优先复用 ThumbnailCacheManager 已解码缩略图，缺失帧最多抽 80 个均匀采样点（64×36），4K 视频 1~3 秒完成；
 * 2. 4×4 = 16 分块局部动作检测：取相邻帧变化最大的前 3 个网格平均分，80% 画面静止也能敏锐捕捉角落动静；
 * 3. 全局色彩直方图突变：识别硬切转场并赋予高权重；
 * 4. 音频能量突变加分：零拷贝 200ms 窗口包大小包络检测声音突增；
 * 5. 绝对阈值 + 动作起止双保留（0.8s 冷却）：彻底抛弃固定比例截断，同时保留动作入点与回归静止的出点。
 */
object SmartKeyframeAnalyzer {

    private const val SAMPLE_WIDTH = 64
    private const val SAMPLE_HEIGHT = 36
    private const val GRID_COLS = 4
    private const val GRID_ROWS = 4
    private const val GRID_COUNT = GRID_COLS * GRID_ROWS // 16 网格
    private const val TOP_K_CELLS = 3                    // 取变化最大的前 3 个网格

    private const val LUMA_BINS = 16
    private const val COLOR_BINS = 8                     // R/G/B 各 8 bin
    private const val TOTAL_HIST_BINS = LUMA_BINS + COLOR_BINS * 3 // 40 bin

    private const val MAX_VISUAL_SAMPLES = 80            // 最多 80 采样点，确保 4K 1~3 秒完成
    private const val COOLDOWN_WINDOW_US = 800_000L      // 0.8s 冷却窗口
    private const val AUDIO_WINDOW_US = 200_000L         // 200ms 音频包络窗口
    private const val MAX_AUDIO_PACKETS = 120_000

    // 绝对变化阈值（拉大均衡与精简档位反差，专治大段静止画面）
    private const val BALANCED_BASE_THRESHOLD = 0.095f
    private const val COMPACT_BASE_THRESHOLD = 0.195f

    private val analyzeSemaphore = Semaphore(permits = 1)
    private val cache = ConcurrentHashMap<String, SmartKeyframeResult>()

    private class FrameFeature(
        val r: ByteArray,
        val g: ByteArray,
        val b: ByteArray,
        val y: ByteArray,
        val cellMeanY: FloatArray,
        val cellMeanR: FloatArray,
        val cellMeanG: FloatArray,
        val cellMeanB: FloatArray,
        val colorHist: FloatArray
    )

    private fun buildKey(uri: Uri, fileSize: Long, lastModified: Long): String {
        return "v2|$uri|$fileSize|$lastModified"
    }

    fun getCached(uri: Uri, fileSize: Long, lastModified: Long): SmartKeyframeResult? {
        return cache[buildKey(uri, fileSize, lastModified)]
    }

    suspend fun analyzeOrGet(
        context: Context,
        uri: Uri,
        fileSize: Long,
        lastModified: Long,
        allSyncUs: LongArray,
        isScrubbingFlow: StateFlow<Boolean>
    ): SmartKeyframeResult = withContext(Dispatchers.IO) {
        if (allSyncUs.size <= 1) {
            return@withContext SmartKeyframeResult(allSyncUs, allSyncUs, allSyncUs)
        }
        val key = buildKey(uri, fileSize, lastModified)
        cache[key]?.let { return@withContext it }

        val appCtx = context.applicationContext
        analyzeSemaphore.withPermit {
            cache[key]?.let { return@withPermit it }

            val candidateSyncUs = selectUniformCandidates(allSyncUs, MAX_VISUAL_SAMPLES)
            val localScores = FloatArray(candidateSyncUs.size)
            val histScores = FloatArray(candidateSyncUs.size)
            val audioBonus = FloatArray(candidateSyncUs.size)

            // 1. 4×4 分块局部动作 + 全局色彩直方图变化评分（优先复用缩略图缓存）
            computeVisualScores(
                context = appCtx,
                uri = uri,
                candidateSyncUs = candidateSyncUs,
                localScoresOut = localScores,
                histScoresOut = histScores,
                isScrubbingFlow = isScrubbingFlow
            )

            // 2. 音频能量突变辅助加分（零拷贝包大小包络）
            computeAudioEnergyBonus(
                context = appCtx,
                uri = uri,
                candidateSyncUs = candidateSyncUs,
                audioBonusOut = audioBonus
            )

            // 3. 合成每帧综合变化分（局部高动作 + 全局硬切高权重 + 音频突变）
            val combinedScores = FloatArray(candidateSyncUs.size) { i ->
                val local = localScores[i]
                val hist = histScores[i]
                val visual = max(local * 1.15f, hist * 1.40f) + 0.28f * min(local, hist)
                visual + audioBonus[i]
            }

            // 估算静态底噪（取低分位中位数并限幅，避免低照度传感器微噪误触发）
            val noiseFloor = estimateNoiseFloor(combinedScores)
            val balancedThreshold = max(BALANCED_BASE_THRESHOLD, noiseFloor * 1.8f + 0.055f)
            val compactThreshold = max(COMPACT_BASE_THRESHOLD, noiseFloor * 2.6f + 0.135f)

            // 4. 按绝对阈值 + 动作起止双保留 + 0.8s 冷却筛选均衡/精简两档
            val balanced = selectByAbsoluteThresholdWithStartEnd(
                candidateSyncUs = candidateSyncUs,
                scores = combinedScores,
                threshold = balancedThreshold,
                peakMultiplier = 1.45f
            )
            val compact = selectByAbsoluteThresholdWithStartEnd(
                candidateSyncUs = candidateSyncUs,
                scores = combinedScores,
                threshold = compactThreshold,
                peakMultiplier = 1.60f
            )

            val result = SmartKeyframeResult(
                allSyncUs = allSyncUs,
                balancedSyncUs = balanced,
                compactSyncUs = compact
            )
            cache[key] = result
            result
        }
    }

    private fun selectUniformCandidates(allSyncUs: LongArray, maxSamples: Int): LongArray {
        if (allSyncUs.size <= maxSamples) return allSyncUs
        val out = LongArray(maxSamples)
        val step = (allSyncUs.size - 1).toDouble() / (maxSamples - 1).toDouble()
        for (i in 0 until maxSamples) {
            val idx = (i * step).roundToInt().coerceIn(0, allSyncUs.lastIndex)
            out[i] = allSyncUs[idx]
        }
        return out
    }

    private suspend fun computeVisualScores(
        context: Context,
        uri: Uri,
        candidateSyncUs: LongArray,
        localScoresOut: FloatArray,
        histScoresOut: FloatArray,
        isScrubbingFlow: StateFlow<Boolean>
    ) {
        var retriever: MediaMetadataRetriever? = null
        var prevFeature: FrameFeature? = null
        val pixelBuf = IntArray(SAMPLE_WIDTH * SAMPLE_HEIGHT)

        // 预计算缓存复用容差：根据相邻候选帧间隔动态收缩，防止错复用过远帧
        val avgGapMs = if (candidateSyncUs.size >= 2) {
            ((candidateSyncUs.last() - candidateSyncUs.first()) / 1000L / (candidateSyncUs.size - 1))
                .coerceIn(150L, 650L)
        } else {
            400L
        }
        val reuseToleranceMs = (avgGapMs * 0.45).toLong().coerceIn(120L, 450L)

        try {
            for (i in candidateSyncUs.indices) {
                currentCoroutineContext().ensureActive()
                if (isScrubbingFlow.value) {
                    isScrubbingFlow.first { !it }
                }
                currentCoroutineContext().ensureActive()

                val syncUs = candidateSyncUs[i]
                val syncMs = (syncUs / 1000L).coerceAtLeast(0L)

                var tinyBmp: Bitmap? = null
                var shouldRecycleTiny = false

                // 优先复用 ThumbnailCacheManager 中已解码的缩略图（零硬件解码器开销）
                val cachedPair = ThumbnailCacheManager.findNearestCachedBitmap(
                    context = context,
                    uri = uri,
                    targetTimeMs = syncMs,
                    toleranceMs = reuseToleranceMs
                )
                if (cachedPair != null) {
                    val (cachedBmp, recycleCached) = cachedPair
                    try {
                        val prepared = toTinySoftwareBitmap(cachedBmp, recycleSource = recycleCached)
                        if (prepared != null) {
                            tinyBmp = prepared.first
                            shouldRecycleTiny = prepared.second
                        }
                    } catch (_: Throwable) {
                        if (recycleCached) runCatching { cachedBmp.recycle() }
                    }
                }

                // 未命中缩略图缓存时，按需初始化复用的 MediaMetadataRetriever 极速抽 64×36 帧
                if (tinyBmp == null) {
                    val activeRetriever = retriever ?: MediaMetadataRetriever().apply {
                        setDataSource(context, uri)
                        retriever = this
                    }
                    tinyBmp = decodeTinyFrame(activeRetriever, syncUs)
                    shouldRecycleTiny = tinyBmp != null
                }

                val bmp = tinyBmp ?: continue
                try {
                    val curFeature = extractFrameFeature(bmp, pixelBuf) ?: continue
                    val prev = prevFeature
                    if (prev != null) {
                        localScoresOut[i] = computeTop3GridDiff(prev, curFeature)
                        histScoresOut[i] = computeColorHistDiff(prev.colorHist, curFeature.colorHist)
                    }
                    prevFeature = curFeature
                } finally {
                    if (shouldRecycleTiny) {
                        runCatching { bmp.recycle() }
                    }
                }
            }
        } catch (ce: CancellationException) {
            throw ce
        } catch (t: Throwable) {
            CrashLogger.recordNonFatal("SmartKeyframe", t)
        } finally {
            runCatching { retriever?.release() }
        }
    }

    /**
     * 将任意尺寸/格式的缓存缩略图安全缩放为 64×36 软件可读 Bitmap。
     * 注意：若 recycleSource == false，绝不回收原始共享缓存图。
     */
    private fun toTinySoftwareBitmap(src: Bitmap, recycleSource: Boolean): Pair<Bitmap, Boolean>? {
        if (src.isRecycled || src.width <= 0 || src.height <= 0) return null
        val isHw = Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && src.config == Bitmap.Config.HARDWARE
        if (!isHw && src.width == SAMPLE_WIDTH && src.height == SAMPLE_HEIGHT) {
            return Pair(src, recycleSource)
        }
        val working = if (isHw) {
            src.copy(Bitmap.Config.RGB_565, false) ?: return null
        } else {
            src
        }
        val scaled = Bitmap.createScaledBitmap(working, SAMPLE_WIDTH, SAMPLE_HEIGHT, false)
        if (working !== src && working !== scaled) {
            runCatching { working.recycle() }
        }
        if (recycleSource && src !== scaled) {
            runCatching { src.recycle() }
        }
        return Pair(scaled, scaled !== src || recycleSource)
    }

    private fun decodeTinyFrame(retriever: MediaMetadataRetriever, timeUs: Long): Bitmap? {
        return runCatching {
            val safeUs = timeUs.coerceAtLeast(0L)
            val raw = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O_MR1) {
                retriever.getScaledFrameAtTime(
                    safeUs,
                    MediaMetadataRetriever.OPTION_CLOSEST_SYNC,
                    SAMPLE_WIDTH,
                    SAMPLE_HEIGHT
                )
            } else {
                val full = retriever.getFrameAtTime(safeUs, MediaMetadataRetriever.OPTION_CLOSEST_SYNC)
                if (full != null) {
                    val scaled = Bitmap.createScaledBitmap(full, SAMPLE_WIDTH, SAMPLE_HEIGHT, false)
                    if (scaled !== full) runCatching { full.recycle() }
                    scaled
                } else {
                    null
                }
            } ?: return@runCatching null

            val prepared = toTinySoftwareBitmap(raw, recycleSource = true)
            prepared?.first
        }.getOrNull()
    }

    private fun extractFrameFeature(bmp: Bitmap, pixelBuf: IntArray): FrameFeature? {
        if (bmp.isRecycled || bmp.width <= 0 || bmp.height <= 0) return null
        val w = bmp.width.coerceAtMost(SAMPLE_WIDTH)
        val h = bmp.height.coerceAtMost(SAMPLE_HEIGHT)
        val pixelCount = w * h
        if (pixelCount <= 0) return null

        // 若实际尺寸略小于 64×36，统一缩放到固定 64×36 保证相邻帧网格对齐
        val alignedBmp: Bitmap
        val needRecycleAligned: Boolean
        if (w != SAMPLE_WIDTH || h != SAMPLE_HEIGHT) {
            alignedBmp = Bitmap.createScaledBitmap(bmp, SAMPLE_WIDTH, SAMPLE_HEIGHT, false)
            needRecycleAligned = alignedBmp !== bmp
        } else {
            alignedBmp = bmp
            needRecycleAligned = false
        }

        return try {
            alignedBmp.getPixels(pixelBuf, 0, SAMPLE_WIDTH, 0, 0, SAMPLE_WIDTH, SAMPLE_HEIGHT)
            val totalPixels = SAMPLE_WIDTH * SAMPLE_HEIGHT
            val rArr = ByteArray(totalPixels)
            val gArr = ByteArray(totalPixels)
            val bArr = ByteArray(totalPixels)
            val yArr = ByteArray(totalPixels)

            val cellSumY = FloatArray(GRID_COUNT)
            val cellSumR = FloatArray(GRID_COUNT)
            val cellSumG = FloatArray(GRID_COUNT)
            val cellSumB = FloatArray(GRID_COUNT)
            val cellCounts = IntArray(GRID_COUNT)

            val hist = FloatArray(TOTAL_HIST_BINS)
            val invTotal = 1f / totalPixels.toFloat()

            for (py in 0 until SAMPLE_HEIGHT) {
                val gy = (py * GRID_ROWS) / SAMPLE_HEIGHT
                val rowOffset = py * SAMPLE_WIDTH
                for (px in 0 until SAMPLE_WIDTH) {
                    val gx = (px * GRID_COLS) / SAMPLE_WIDTH
                    val cellIdx = gy * GRID_COLS + gx
                    val idx = rowOffset + px

                    val c = pixelBuf[idx]
                    val r = (c shr 16) and 0xFF
                    val g = (c shr 8) and 0xFF
                    val b = c and 0xFF
                    val y = ((r * 77 + g * 150 + b * 29) shr 8) and 0xFF

                    rArr[idx] = r.toByte()
                    gArr[idx] = g.toByte()
                    bArr[idx] = b.toByte()
                    yArr[idx] = y.toByte()

                    cellSumY[cellIdx] += y
                    cellSumR[cellIdx] += r
                    cellSumG[cellIdx] += g
                    cellSumB[cellIdx] += b
                    cellCounts[cellIdx]++

                    // 全局直方图：16-bin 亮度 + 8-bin R/G/B
                    hist[(y shr 4).coerceIn(0, LUMA_BINS - 1)] += invTotal
                    hist[LUMA_BINS + (r shr 5).coerceIn(0, COLOR_BINS - 1)] += invTotal
                    hist[LUMA_BINS + COLOR_BINS + (g shr 5).coerceIn(0, COLOR_BINS - 1)] += invTotal
                    hist[LUMA_BINS + COLOR_BINS * 2 + (b shr 5).coerceIn(0, COLOR_BINS - 1)] += invTotal
                }
            }

            val cellMeanY = FloatArray(GRID_COUNT)
            val cellMeanR = FloatArray(GRID_COUNT)
            val cellMeanG = FloatArray(GRID_COUNT)
            val cellMeanB = FloatArray(GRID_COUNT)
            for (cIdx in 0 until GRID_COUNT) {
                val cnt = cellCounts[cIdx].coerceAtLeast(1).toFloat()
                cellMeanY[cIdx] = cellSumY[cIdx] / cnt
                cellMeanR[cIdx] = cellSumR[cIdx] / cnt
                cellMeanG[cIdx] = cellSumG[cIdx] / cnt
                cellMeanB[cIdx] = cellSumB[cIdx] / cnt
            }

            FrameFeature(
                r = rArr,
                g = gArr,
                b = bArr,
                y = yArr,
                cellMeanY = cellMeanY,
                cellMeanR = cellMeanR,
                cellMeanG = cellMeanG,
                cellMeanB = cellMeanB,
                colorHist = hist
            )
        } finally {
            if (needRecycleAligned) {
                runCatching { alignedBmp.recycle() }
            }
        }
    }

    /**
     * 4×4 = 16 分块局部变化检测：
     * 综合每个网格内的像素级亮度/色彩 MAD 与网格均值色差，取变化最大的前 3 个网格平均分。
     */
    private fun computeTop3GridDiff(prev: FrameFeature, cur: FrameFeature): Float {
        val cellPixelDiffSum = FloatArray(GRID_COUNT)
        val cellPixelCount = IntArray(GRID_COUNT)

        for (py in 0 until SAMPLE_HEIGHT) {
            val gy = (py * GRID_ROWS) / SAMPLE_HEIGHT
            val rowOffset = py * SAMPLE_WIDTH
            for (px in 0 until SAMPLE_WIDTH) {
                val gx = (px * GRID_COLS) / SAMPLE_WIDTH
                val cellIdx = gy * GRID_COLS + gx
                val idx = rowOffset + px

                val dy = abs((cur.y[idx].toInt() and 0xFF) - (prev.y[idx].toInt() and 0xFF))
                val dr = abs((cur.r[idx].toInt() and 0xFF) - (prev.r[idx].toInt() and 0xFF))
                val dg = abs((cur.g[idx].toInt() and 0xFF) - (prev.g[idx].toInt() and 0xFF))
                val db = abs((cur.b[idx].toInt() and 0xFF) - (prev.b[idx].toInt() and 0xFF))
                val rgbDiff = (dr + dg + db) * (1f / 3f)

                cellPixelDiffSum[cellIdx] += (0.55f * dy + 0.45f * rgbDiff) / 255f
                cellPixelCount[cellIdx]++
            }
        }

        val cellScores = FloatArray(GRID_COUNT)
        for (cIdx in 0 until GRID_COUNT) {
            val cnt = cellPixelCount[cIdx].coerceAtLeast(1).toFloat()
            val pixelMad = cellPixelDiffSum[cIdx] / cnt
            val meanYDiff = abs(cur.cellMeanY[cIdx] - prev.cellMeanY[cIdx]) / 255f
            val meanRgbDiff = (
                abs(cur.cellMeanR[cIdx] - prev.cellMeanR[cIdx]) +
                    abs(cur.cellMeanG[cIdx] - prev.cellMeanG[cIdx]) +
                    abs(cur.cellMeanB[cIdx] - prev.cellMeanB[cIdx])
                ) / (3f * 255f)
            val meanDiff = 0.55f * meanYDiff + 0.45f * meanRgbDiff
            cellScores[cIdx] = (0.65f * pixelMad + 0.35f * meanDiff).coerceIn(0f, 1f)
        }

        Arrays.sort(cellScores)
        var topSum = 0f
        for (k in 0 until TOP_K_CELLS) {
            topSum += cellScores[GRID_COUNT - 1 - k]
        }
        return (topSum / TOP_K_CELLS.toFloat()).coerceIn(0f, 1f)
    }

    /**
     * 全局色彩直方图 L1 差异（4 组归一化直方图平均，范围 0..1）。
     */
    private fun computeColorHistDiff(prevHist: FloatArray, curHist: FloatArray): Float {
        var l1Sum = 0f
        for (i in 0 until TOTAL_HIST_BINS) {
            l1Sum += abs(curHist[i] - prevHist[i])
        }
        // 共 4 组独立归一化直方图，每组最大 L1 为 2.0，总最大值为 8.0
        return (l1Sum / 8f).coerceIn(0f, 1f)
    }

    /**
     * 轻量音频能量突变检测：零拷贝统计 200ms 窗口内音频包字节大小包络，
     * 识别静音转说话或声音突变点，前向吸附到最近候选关键帧追加高能加分。
     */
    private suspend fun computeAudioEnergyBonus(
        context: Context,
        uri: Uri,
        candidateSyncUs: LongArray,
        audioBonusOut: FloatArray
    ) {
        val extractor = MediaExtractor()
        try {
            val pfd = context.contentResolver.openFileDescriptor(uri, "r") ?: return
            pfd.use { descriptor ->
                extractor.setDataSource(descriptor.fileDescriptor)
                var audioTrackIndex = -1
                for (i in 0 until extractor.trackCount) {
                    val mime = extractor.getTrackFormat(i).getString(MediaFormat.KEY_MIME) ?: ""
                    if (mime.startsWith("audio/")) {
                        audioTrackIndex = i
                        break
                    }
                }
                if (audioTrackIndex < 0) return

                extractor.selectTrack(audioTrackIndex)

                val windowTimes = ArrayList<Long>(512)
                val windowBytes = ArrayList<Long>(512)
                var curWindowStartUs = -1L
                var curBytesAcc = 0L
                var packetCount = 0

                while (packetCount < MAX_AUDIO_PACKETS) {
                    if ((packetCount and 2047) == 0) {
                        currentCoroutineContext().ensureActive()
                    }
                    val t = extractor.sampleTime
                    if (t < 0L) break
                    val sz = extractor.sampleSize.coerceAtLeast(0L)
                    if (curWindowStartUs < 0L) {
                        curWindowStartUs = t
                    }
                    if (t - curWindowStartUs >= AUDIO_WINDOW_US) {
                        windowTimes.add(curWindowStartUs)
                        windowBytes.add(curBytesAcc)
                        curWindowStartUs = t
                        curBytesAcc = sz
                    } else {
                        curBytesAcc += sz
                    }
                    packetCount++
                    if (!extractor.advance()) break
                }
                if (curWindowStartUs >= 0L && curBytesAcc > 0L) {
                    windowTimes.add(curWindowStartUs)
                    windowBytes.add(curBytesAcc)
                }

                if (windowBytes.size < 4) return

                val sortedBytes = windowBytes.sorted()
                val median = sortedBytes[sortedBytes.size / 2].coerceAtLeast(1L).toFloat()

                for (w in 1 until windowBytes.size) {
                    val prev = windowBytes[w - 1].toFloat().coerceAtLeast(1f)
                    val cur = windowBytes[w].toFloat()
                    val delta = cur - prev
                    // 仅当当前能量显著高于前窗口且高于中位数底噪时触发音频突变加分
                    if (delta > median * 0.42f && cur > prev * 1.48f) {
                        val spikeUs = windowTimes[w]
                        val snappedIdx = findPreviousOrEqualIndex(candidateSyncUs, spikeUs)
                        if (snappedIdx >= 0) {
                            val ratioBoost = ((cur / median) - 1f).coerceIn(0.08f, 0.28f)
                            audioBonusOut[snappedIdx] = max(audioBonusOut[snappedIdx], ratioBoost)
                        }
                    }
                }
            }
        } catch (ce: CancellationException) {
            throw ce
        } catch (_: Throwable) {
            // 无音轨或解析异常时静默跳过，纯依赖视觉评分
        } finally {
            runCatching { extractor.release() }
        }
    }

    private fun estimateNoiseFloor(scores: FloatArray): Float {
        if (scores.size < 4) return 0f
        val nonZero = FloatArray(scores.size - 1)
        for (i in 1 until scores.size) {
            nonZero[i - 1] = scores[i]
        }
        Arrays.sort(nonZero)
        // 取 35% 低分位作为静态底噪估计，避免全片都是运动画面时抬高底噪，上限 0.03f
        val p35 = nonZero[(nonZero.size * 0.35f).toInt().coerceIn(0, nonZero.lastIndex)]
        return p35.coerceIn(0f, 0.03f)
    }

    /**
     * 绝对阈值 + 动作起止双保留 + 0.8s 冷却窗口：
     * - 扫描所有连续超过 threshold 的动作区间 [runStart..runEnd]；
     * - 保留变化开始的第一帧（入点）+ 区间内显著峰值（距上次保留 >= 0.8s）+ 动作结束回归静止的一帧（出点）；
     * - 全片纯静止时返回空数组（绝不硬塞固定比例的废帧）。
     */
    private fun selectByAbsoluteThresholdWithStartEnd(
        candidateSyncUs: LongArray,
        scores: FloatArray,
        threshold: Float,
        peakMultiplier: Float
    ): LongArray {
        val n = candidateSyncUs.size
        if (n == 0) return LongArray(0)

        val picked = ArrayList<Long>(32)
        fun tryAdd(syncUs: Long) {
            if (picked.isEmpty() || syncUs - picked.last() >= COOLDOWN_WINDOW_US) {
                picked.add(syncUs)
            }
        }

        var i = 0
        while (i < n) {
            if (scores[i] >= threshold) {
                val runStart = i
                var runEnd = i
                while (runEnd + 1 < n && scores[runEnd + 1] >= threshold) {
                    runEnd++
                }

                // 1. 保留变化开始的第一帧（入点）
                tryAdd(candidateSyncUs[runStart])

                // 2. 若连续动作较长，保留内部明显高于阈值的局部峰值点
                val strongPeakThreshold = threshold * peakMultiplier
                for (k in (runStart + 1) until runEnd) {
                    val s = scores[k]
                    if (s >= strongPeakThreshold && s >= scores[k - 1] && s >= scores[k + 1]) {
                        tryAdd(candidateSyncUs[k])
                    }
                }

                // 3. 保留动作结束回归静止的那一帧（出点），方便直接定片段终点
                val endMarkerIdx = if (runEnd + 1 < n) runEnd + 1 else runEnd
                if (endMarkerIdx != runStart) {
                    tryAdd(candidateSyncUs[endMarkerIdx])
                }

                i = runEnd + 1
            } else {
                i++
            }
        }

        return picked.toLongArray()
    }

    private fun findPreviousOrEqualIndex(sortedUs: LongArray, targetUs: Long): Int {
        if (sortedUs.isEmpty()) return -1
        var lo = 0
        var hi = sortedUs.lastIndex
        var ans = 0
        while (lo <= hi) {
            val mid = (lo + hi) ushr 1
            if (sortedUs[mid] <= targetUs) {
                ans = mid
                lo = mid + 1
            } else {
                hi = mid - 1
            }
        }
        return ans
    }
}
