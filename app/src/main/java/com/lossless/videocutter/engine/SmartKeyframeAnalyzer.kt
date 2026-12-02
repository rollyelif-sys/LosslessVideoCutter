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

/**
 * 智能场景检测与音频波形结果快照（按档位 O(1) 取出，切换档位零重算）：
 * - [allSyncUs]：完整无损关键帧时间戳列表；
 * - [balancedSyncUs]：「智能场景」档位识别出的场景转场与明显动作点；
 * - [compactSyncUs]：「仅大转场」档位识别出的高置信度硬切转场点；
 * - [audioWaveform]：归一化到 0f..1f 的音轨能量波形包络（每个元素代表 [waveformWindowUs] 微秒窗口），供时间轴直接绘制。
 */
data class SmartKeyframeResult(
    val allSyncUs: LongArray,
    val balancedSyncUs: LongArray,
    val compactSyncUs: LongArray,
    val audioWaveform: FloatArray = FloatArray(0),
    val waveformStartUs: Long = 0L,
    val waveformWindowUs: Long = 200_000L
) {
    fun forLevel(level: SmartKeyframeLevel): LongArray = when (level) {
        SmartKeyframeLevel.BALANCED -> balancedSyncUs
        SmartKeyframeLevel.COMPACT -> compactSyncUs
        SmartKeyframeLevel.ALL -> allSyncUs
    }
}

/**
 * 融合 PySceneDetect (AdaptiveDetector) 与 LosslessCut 工作流的纯本地场景检测引擎：
 * 1. 零抽样妥协：对 allSyncUs 中的每一个无损关键帧逐一抽取 96×54 缩略图进行全量比对，绝不跳帧；
 * 2. HSV 三通道（H权重1.2 / S权重1.0 / V权重1.0）+ 4×4 局部 Top-3 网格 + MP4 I 帧体积突变比融合评分；
 * 3. 前后各 4 帧滑动窗口自适应基线 rollingMean（保底 4.0f）与 adaptiveRatio，彻底解决镜头慢移误报；
 * 4. 零拷贝音轨能量包络扫描：同时生成时间轴声音波形条，并在声音突增处前向吸附关键帧降低转场门槛。
 */
object SmartKeyframeAnalyzer {

    private const val SAMPLE_WIDTH = 96
    private const val SAMPLE_HEIGHT = 54
    private const val GRID_COLS = 4
    private const val GRID_ROWS = 4
    private const val GRID_COUNT = GRID_COLS * GRID_ROWS // 16 网格
    private const val TOP_K_CELLS = 3

    private const val ROLLING_HALF_WINDOW = 4            // 前后各 4 帧（共 8 帧邻域）
    private const val ROLLING_MEAN_FLOOR = 4.0f          // 局部基线最低保底 4.0f 防除零
    private const val COOLDOWN_WINDOW_US = 800_000L      // 转场最小间隔 0.8s

    // PySceneDetect AdaptiveDetector 校准判定门槛
    private const val SCENE_ADAPTIVE_RATIO = 2.6f
    private const val SCENE_MIN_RAW_SCORE = 14.0f
    private const val MAJOR_CUT_ADAPTIVE_RATIO = 3.8f
    private const val MAJOR_CUT_MIN_RAW_SCORE = 22.0f
    private const val AUDIO_SPIKE_ADAPTIVE_RATIO = 1.8f

    private const val AUDIO_WINDOW_US = 200_000L         // 200ms 音频包络窗口
    private const val MAX_AUDIO_PACKETS = 2_000_000

    private val analyzeSemaphore = Semaphore(permits = 1)
    private val cache = ConcurrentHashMap<String, SmartKeyframeResult>()

    private class HsvFrameBuffer(
        val h: ByteArray, // 0..255（由 0..360° 归一化）
        val s: ByteArray, // 0..255
        val v: ByteArray  // 0..255
    )

    private data class AudioScanResult(
        val spikeFlags: BooleanArray,
        val waveform: FloatArray,
        val startUs: Long,
        val windowUs: Long
    )

    private fun buildKey(uri: Uri, fileSize: Long, lastModified: Long): String {
        return "pyscene_v3|$uri|$fileSize|$lastModified"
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
        sampleSizes: LongArray = LongArray(0),
        isScrubbingFlow: StateFlow<Boolean>,
        onProgress: (Float) -> Unit = {}
    ): SmartKeyframeResult = withContext(Dispatchers.IO) {
        if (allSyncUs.size <= 1) {
            onProgress(1f)
            return@withContext SmartKeyframeResult(allSyncUs, LongArray(0), LongArray(0))
        }
        val key = buildKey(uri, fileSize, lastModified)
        cache[key]?.let {
            onProgress(1f)
            return@withContext it
        }

        val appCtx = context.applicationContext
        analyzeSemaphore.withPermit {
            cache[key]?.let {
                onProgress(1f)
                return@withPermit it
            }

            val n = allSyncUs.size
            val visualDeltas = FloatArray(n)

            // 1. 全量逐关键帧 96×54 HSV 三通道 + 4×4 局部 Top-3 网格比对（绝不跳帧抽样）
            computeFullKeyframeVisualDeltas(
                context = appCtx,
                uri = uri,
                allSyncUs = allSyncUs,
                visualDeltasOut = visualDeltas,
                isScrubbingFlow = isScrubbingFlow,
                onProgress = { visualProg ->
                    // 视觉扫描占总进度 0..90%
                    onProgress((visualProg * 0.90f).coerceIn(0f, 0.90f))
                }
            )

            // 2. 融合 MP4 I 帧体积突变比：rawScore = visualDelta * (0.7f + 0.3f * sizeRatio)
            val rawScores = computeRawScoresWithPacketSize(visualDeltas, sampleSizes)

            // 3. 零拷贝音轨能量包络扫描：同步产出时间轴波形条 + 声音突变关键帧标记
            val audioScan = scanAudioEnvelopeAndSpikes(
                context = appCtx,
                uri = uri,
                allSyncUs = allSyncUs
            )
            onProgress(0.96f)

            // 4. PySceneDetect AdaptiveDetector 自适应滑动窗口比值判定
            val balanced = selectAdaptiveScenes(
                allSyncUs = allSyncUs,
                rawScores = rawScores,
                audioSpikeFlags = audioScan.spikeFlags,
                minAdaptiveRatio = SCENE_ADAPTIVE_RATIO,
                minRawScore = SCENE_MIN_RAW_SCORE,
                allowAudioBoost = true
            )
            val compact = selectAdaptiveScenes(
                allSyncUs = allSyncUs,
                rawScores = rawScores,
                audioSpikeFlags = audioScan.spikeFlags,
                minAdaptiveRatio = MAJOR_CUT_ADAPTIVE_RATIO,
                minRawScore = MAJOR_CUT_MIN_RAW_SCORE,
                allowAudioBoost = false
            )

            val result = SmartKeyframeResult(
                allSyncUs = allSyncUs,
                balancedSyncUs = balanced,
                compactSyncUs = compact,
                audioWaveform = audioScan.waveform,
                waveformStartUs = audioScan.startUs,
                waveformWindowUs = audioScan.windowUs
            )
            cache[key] = result
            onProgress(1f)
            result
        }
    }

    /**
     * 对 allSyncUs 中的每一个关键帧全量抽取 96×54 缩略图计算 HSV 三通道 + 4×4 网格局部动作分。
     */
    private suspend fun computeFullKeyframeVisualDeltas(
        context: Context,
        uri: Uri,
        allSyncUs: LongArray,
        visualDeltasOut: FloatArray,
        isScrubbingFlow: StateFlow<Boolean>,
        onProgress: (Float) -> Unit
    ) {
        var retriever: MediaMetadataRetriever? = null
        var prevFrame: HsvFrameBuffer? = null
        val pixelBuf = IntArray(SAMPLE_WIDTH * SAMPLE_HEIGHT)
        val total = allSyncUs.size.coerceAtLeast(1)
        var lastReportedPercent = -1

        try {
            for (i in allSyncUs.indices) {
                currentCoroutineContext().ensureActive()
                if (isScrubbingFlow.value) {
                    isScrubbingFlow.first { !it }
                }
                currentCoroutineContext().ensureActive()

                val syncUs = allSyncUs[i]
                val syncMs = (syncUs / 1000L).coerceAtLeast(0L)

                var tinyBmp: Bitmap? = null
                var shouldRecycleTiny = false

                // 仅在极窄容差（<= 40ms，精确命中同一关键帧）时复用缓存，确保零错帧、零漏转场
                val cachedPair = ThumbnailCacheManager.findNearestCachedBitmap(
                    context = context,
                    uri = uri,
                    targetTimeMs = syncMs,
                    toleranceMs = 40L
                )
                if (cachedPair != null) {
                    val (cachedBmp, recycleCached) = cachedPair
                    try {
                        val prepared = toSampleSoftwareBitmap(cachedBmp, recycleSource = recycleCached)
                        if (prepared != null) {
                            tinyBmp = prepared.first
                            shouldRecycleTiny = prepared.second
                        }
                    } catch (_: Throwable) {
                        if (recycleCached) runCatching { cachedBmp.recycle() }
                    }
                }

                if (tinyBmp == null) {
                    val activeRetriever = retriever ?: MediaMetadataRetriever().apply {
                        setDataSource(context, uri)
                        retriever = this
                    }
                    tinyBmp = decodeSampleFrame(activeRetriever, syncUs)
                    shouldRecycleTiny = tinyBmp != null
                }

                val bmp = tinyBmp
                if (bmp != null) {
                    try {
                        val curFrame = extractHsvFrame(bmp, pixelBuf)
                        if (curFrame != null) {
                            val prev = prevFrame
                            if (prev != null) {
                                visualDeltasOut[i] = computeVisualDelta(prev, curFrame)
                            }
                            prevFrame = curFrame
                        }
                    } finally {
                        if (shouldRecycleTiny) {
                            runCatching { bmp.recycle() }
                        }
                    }
                }

                val pct = ((i + 1) * 100) / total
                if (pct != lastReportedPercent) {
                    lastReportedPercent = pct
                    onProgress((i + 1).toFloat() / total.toFloat())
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

    private fun toSampleSoftwareBitmap(src: Bitmap, recycleSource: Boolean): Pair<Bitmap, Boolean>? {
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

    private fun decodeSampleFrame(retriever: MediaMetadataRetriever, timeUs: Long): Bitmap? {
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

            toSampleSoftwareBitmap(raw, recycleSource = true)?.first
        }.getOrNull()
    }

    /**
     * 将 96×54 RGB 位图转换为归一化 HSV 缓冲（H: 0..255, S: 0..255, V: 0..255）。
     */
    private fun extractHsvFrame(bmp: Bitmap, pixelBuf: IntArray): HsvFrameBuffer? {
        if (bmp.isRecycled || bmp.width <= 0 || bmp.height <= 0) return null
        val alignedBmp: Bitmap
        val needRecycleAligned: Boolean
        if (bmp.width != SAMPLE_WIDTH || bmp.height != SAMPLE_HEIGHT) {
            alignedBmp = Bitmap.createScaledBitmap(bmp, SAMPLE_WIDTH, SAMPLE_HEIGHT, false)
            needRecycleAligned = alignedBmp !== bmp
        } else {
            alignedBmp = bmp
            needRecycleAligned = false
        }

        return try {
            alignedBmp.getPixels(pixelBuf, 0, SAMPLE_WIDTH, 0, 0, SAMPLE_WIDTH, SAMPLE_HEIGHT)
            val totalPixels = SAMPLE_WIDTH * SAMPLE_HEIGHT
            val hArr = ByteArray(totalPixels)
            val sArr = ByteArray(totalPixels)
            val vArr = ByteArray(totalPixels)

            for (i in 0 until totalPixels) {
                val c = pixelBuf[i]
                val r = (c shr 16) and 0xFF
                val g = (c shr 8) and 0xFF
                val b = c and 0xFF

                val maxC = max(r, max(g, b))
                val minC = min(r, min(g, b))
                val delta = maxC - minC

                val v = maxC
                val s = if (maxC == 0) 0 else (delta * 255) / maxC
                val h = if (delta == 0) {
                    0
                } else {
                    val rawDeg = when (maxC) {
                        r -> 60f * (((g - b).toFloat() / delta.toFloat()) % 6f)
                        g -> 60f * (((b - r).toFloat() / delta.toFloat()) + 2f)
                        else -> 60f * (((r - g).toFloat() / delta.toFloat()) + 4f)
                    }
                    val normDeg = if (rawDeg < 0f) rawDeg + 360f else rawDeg
                    ((normDeg / 360f) * 255f).toInt().coerceIn(0, 255)
                }

                hArr[i] = h.toByte()
                sArr[i] = s.toByte()
                vArr[i] = v.toByte()
            }

            HsvFrameBuffer(h = hArr, s = sArr, v = vArr)
        } finally {
            if (needRecycleAligned) {
                runCatching { alignedBmp.recycle() }
            }
        }
    }

    /**
     * 计算相邻关键帧的视觉综合变化分（0..255 尺度）：
     * - hsvDelta：全图 HSV 平均绝对差（H 权重 1.2，S 权重 1.0，V 权重 1.0，色相取环形最短距离）；
     * - localPeakDelta：4×4 = 16 网格中变化最剧烈的前 3 个网格局部动作平均分；
     * - visualDelta = hsvDelta * 0.7f + localPeakDelta * 0.3f。
     */
    private fun computeVisualDelta(prev: HsvFrameBuffer, cur: HsvFrameBuffer): Float {
        val totalPixels = SAMPLE_WIDTH * SAMPLE_HEIGHT
        var sumDH = 0L
        var sumDS = 0L
        var sumDV = 0L

        val cellDeltaSum = FloatArray(GRID_COUNT)
        val cellCounts = IntArray(GRID_COUNT)

        for (py in 0 until SAMPLE_HEIGHT) {
            val gy = (py * GRID_ROWS) / SAMPLE_HEIGHT
            val rowOffset = py * SAMPLE_WIDTH
            for (px in 0 until SAMPLE_WIDTH) {
                val gx = (px * GRID_COLS) / SAMPLE_WIDTH
                val cellIdx = gy * GRID_COLS + gx
                val idx = rowOffset + px

                val rawDH = abs((cur.h[idx].toInt() and 0xFF) - (prev.h[idx].toInt() and 0xFF))
                val dH = min(rawDH, 255 - rawDH)
                val dS = abs((cur.s[idx].toInt() and 0xFF) - (prev.s[idx].toInt() and 0xFF))
                val dV = abs((cur.v[idx].toInt() and 0xFF) - (prev.v[idx].toInt() and 0xFF))

                sumDH += dH
                sumDS += dS
                sumDV += dV

                val weightedPixelDelta = (1.2f * dH + 1.0f * dS + 1.0f * dV) / 3.2f
                cellDeltaSum[cellIdx] += weightedPixelDelta
                cellCounts[cellIdx]++
            }
        }

        val invTotal = 1f / totalPixels.toFloat()
        val meanDH = sumDH * invTotal
        val meanDS = sumDS * invTotal
        val meanDV = sumDV * invTotal
        val hsvDelta = (1.2f * meanDH + 1.0f * meanDS + 1.0f * meanDV) / 3.2f

        val cellMeans = FloatArray(GRID_COUNT)
        for (c in 0 until GRID_COUNT) {
            cellMeans[c] = cellDeltaSum[c] / cellCounts[c].coerceAtLeast(1).toFloat()
        }
        Arrays.sort(cellMeans)
        var top3Sum = 0f
        for (k in 0 until TOP_K_CELLS) {
            top3Sum += cellMeans[GRID_COUNT - 1 - k]
        }
        val localPeakDelta = top3Sum / TOP_K_CELLS.toFloat()

        return hsvDelta * 0.7f + localPeakDelta * 0.3f
    }

    /**
     * 叠加 MP4 I 帧体积突变比：
     * sizeRatio = (currentSampleSize / localAvgSampleSize).coerceIn(0.8f, 2.0f)
     * rawScore = visualDelta * (0.7f + 0.3f * sizeRatio)
     */
    private fun computeRawScoresWithPacketSize(
        visualDeltas: FloatArray,
        sampleSizes: LongArray
    ): FloatArray {
        val n = visualDeltas.size
        val out = FloatArray(n)
        val hasValidSizes = sampleSizes.size == n && sampleSizes.any { it > 0L }

        for (i in 0 until n) {
            val sizeRatio = if (hasValidSizes && sampleSizes[i] > 0L) {
                var sum = 0.0
                var count = 0
                val lo = (i - ROLLING_HALF_WINDOW).coerceAtLeast(0)
                val hi = (i + ROLLING_HALF_WINDOW).coerceAtMost(n - 1)
                for (j in lo..hi) {
                    if (j != i && sampleSizes[j] > 0L) {
                        sum += sampleSizes[j].toDouble()
                        count++
                    }
                }
                if (count > 0 && sum > 0.0) {
                    val localAvg = sum / count.toDouble()
                    (sampleSizes[i].toDouble() / localAvg).toFloat().coerceIn(0.8f, 2.0f)
                } else {
                    1.0f
                }
            } else {
                1.0f
            }
            out[i] = visualDeltas[i] * (0.7f + 0.3f * sizeRatio)
        }
        return out
    }

    /**
     * PySceneDetect AdaptiveDetector 自适应滑动窗口比值判定：
     * - 前后各 4 帧（共 8 帧邻域，不含自身）均值作为局部基线 rollingMean（最低保底 4.0f）；
     * - adaptiveRatio = rawScore / rollingMean；
     * - 满足阈值且距上一已选转场 >= 0.8s 才入选；命中音频能量突变时降低门槛至 adaptiveRatio >= 1.8f。
     */
    private fun selectAdaptiveScenes(
        allSyncUs: LongArray,
        rawScores: FloatArray,
        audioSpikeFlags: BooleanArray,
        minAdaptiveRatio: Float,
        minRawScore: Float,
        allowAudioBoost: Boolean
    ): LongArray {
        val n = allSyncUs.size
        if (n <= 1) return LongArray(0)

        val picked = ArrayList<Long>(64)

        for (i in 1 until n) {
            var sum = 0f
            var count = 0
            val lo = (i - ROLLING_HALF_WINDOW).coerceAtLeast(0)
            val hi = (i + ROLLING_HALF_WINDOW).coerceAtMost(n - 1)
            for (j in lo..hi) {
                if (j != i) {
                    sum += rawScores[j]
                    count++
                }
            }
            val rollingMean = max(if (count > 0) sum / count.toFloat() else 0f, ROLLING_MEAN_FLOOR)
            val score = rawScores[i]
            val adaptiveRatio = score / rollingMean

            val isVisualCut = adaptiveRatio >= minAdaptiveRatio && score >= minRawScore
            val isAudioAssistedCut = allowAudioBoost &&
                i < audioSpikeFlags.size &&
                audioSpikeFlags[i] &&
                adaptiveRatio >= AUDIO_SPIKE_ADAPTIVE_RATIO

            if (isVisualCut || isAudioAssistedCut) {
                val syncUs = allSyncUs[i]
                if (picked.isEmpty() || syncUs - picked.last() >= COOLDOWN_WINDOW_US) {
                    picked.add(syncUs)
                }
            }
        }

        return picked.toLongArray()
    }

    /**
     * 零拷贝音轨能量包络扫描：
     * 1. 按 200ms 窗口累计音频包字节大小，用 P95 分位归一化生成 0..1 波形条（供给时间轴直接绘制）；
     * 2. 识别静音转说话 / 声音突增点，前向吸附到最近 allSyncUs 标记音频突变。
     */
    private suspend fun scanAudioEnvelopeAndSpikes(
        context: Context,
        uri: Uri,
        allSyncUs: LongArray
    ): AudioScanResult {
        val spikeFlags = BooleanArray(allSyncUs.size)
        val extractor = MediaExtractor()
        try {
            val pfd = context.contentResolver.openFileDescriptor(uri, "r")
                ?: return AudioScanResult(spikeFlags, FloatArray(0), 0L, AUDIO_WINDOW_US)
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
                if (audioTrackIndex < 0) {
                    return AudioScanResult(spikeFlags, FloatArray(0), 0L, AUDIO_WINDOW_US)
                }

                extractor.selectTrack(audioTrackIndex)

                val windowTimes = ArrayList<Long>(512)
                val windowBytes = ArrayList<Long>(512)
                var firstAudioUs = -1L
                var curWindowIdx = -1L
                var curBytesAcc = 0L
                var packetCount = 0

                while (packetCount < MAX_AUDIO_PACKETS) {
                    if ((packetCount and 2047) == 0) {
                        currentCoroutineContext().ensureActive()
                    }
                    val t = extractor.sampleTime
                    if (t < 0L) break
                    val sz = extractor.sampleSize.coerceAtLeast(0L)
                    if (firstAudioUs < 0L) {
                        firstAudioUs = t.coerceAtLeast(0L)
                    }
                    val wIdx = ((t - firstAudioUs).coerceAtLeast(0L)) / AUDIO_WINDOW_US
                    if (curWindowIdx < 0L) {
                        curWindowIdx = wIdx
                        curBytesAcc = sz
                    } else if (wIdx <= curWindowIdx) {
                        // 兼容偶发音频包时间戳轻微回退，避免波形时间轴倒退错位
                        curBytesAcc += sz
                    } else {
                        // 写出上一个窗口并补齐中间静音空窗（确保波形时间轴严格等距单调对齐）
                        windowTimes.add(firstAudioUs + curWindowIdx * AUDIO_WINDOW_US)
                        windowBytes.add(curBytesAcc)
                        var gap = curWindowIdx + 1L
                        while (gap < wIdx && windowBytes.size < 60_000) {
                            windowTimes.add(firstAudioUs + gap * AUDIO_WINDOW_US)
                            windowBytes.add(0L)
                            gap++
                        }
                        curWindowIdx = wIdx
                        curBytesAcc = sz
                    }
                    packetCount++
                    if (!extractor.advance()) break
                }
                if (curWindowIdx >= 0L) {
                    windowTimes.add(firstAudioUs + curWindowIdx * AUDIO_WINDOW_US)
                    windowBytes.add(curBytesAcc)
                }

                if (windowBytes.isEmpty()) {
                    return AudioScanResult(spikeFlags, FloatArray(0), 0L, AUDIO_WINDOW_US)
                }

                val sorted = windowBytes.sorted()
                val median = sorted[sorted.size / 2].coerceAtLeast(1L).toFloat()
                val p95 = sorted[((sorted.size - 1) * 0.95f).toInt().coerceIn(0, sorted.lastIndex)]
                    .coerceAtLeast(1L).toFloat()

                // 归一化为 0f..1f 音频波形条
                val waveform = FloatArray(windowBytes.size) { idx ->
                    (windowBytes[idx].toFloat() / p95).coerceIn(0f, 1f)
                }

                // 检测静音转说话或声音突增，前向吸附到最近 allSyncUs
                if (windowBytes.size >= 4) {
                    for (w in 1 until windowBytes.size) {
                        val prev = windowBytes[w - 1].toFloat().coerceAtLeast(1f)
                        val cur = windowBytes[w].toFloat()
                        val delta = cur - prev
                        if (delta > median * 0.42f && cur > prev * 1.48f) {
                            val spikeUs = windowTimes[w]
                            val snappedIdx = findPreviousOrEqualIndex(allSyncUs, spikeUs)
                            if (snappedIdx in spikeFlags.indices) {
                                spikeFlags[snappedIdx] = true
                            }
                        }
                    }
                }

                return AudioScanResult(
                    spikeFlags = spikeFlags,
                    waveform = waveform,
                    startUs = firstAudioUs.coerceAtLeast(0L),
                    windowUs = AUDIO_WINDOW_US
                )
            }
        } catch (ce: CancellationException) {
            throw ce
        } catch (_: Throwable) {
            return AudioScanResult(spikeFlags, FloatArray(0), 0L, AUDIO_WINDOW_US)
        } finally {
            runCatching { extractor.release() }
        }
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
