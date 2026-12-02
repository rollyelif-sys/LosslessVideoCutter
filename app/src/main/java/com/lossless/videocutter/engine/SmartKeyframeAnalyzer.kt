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
import kotlin.math.ceil
import kotlin.math.roundToInt

/**
 * 智能筛帧结果快照（按档位 O(1) 取出，切换档位零重算）。
 */
data class SmartKeyframeResult(
    val allSyncUs: LongArray,
    val balancedSyncUs: LongArray,
    val compactSyncUs: LongArray
) {
    fun forLevel(level: SmartKeyframeLevel): LongArray = when (level) {
        SmartKeyframeLevel.BALANCED -> if (balancedSyncUs.isNotEmpty()) balancedSyncUs else allSyncUs
        SmartKeyframeLevel.COMPACT -> if (compactSyncUs.isNotEmpty()) compactSyncUs else allSyncUs
        SmartKeyframeLevel.ALL -> allSyncUs
    }
}

/**
 * 100% 纯本地轻量级智能筛帧分析器（零外部 AI 模型依赖、不增包体）：
 * 1. 视觉画面变化度评分：使用 64×36 极小帧计算相邻关键帧的区块亮度直方图差异 + 像素 MAD，
 *    自动压低静止/枯燥画面（如一直对着一扇门）得分，突出转场与明显动作变化；
 * 2. 音频能量突变辅助加分：零拷贝读取音频包大小包络（200ms 窗口），检测静音转说话/高能点并前向吸附至最近关键帧；
 * 3. 1.2s 时间冷却非极大值抑制（NMS）去重，输出「均衡 Top ~30%」「精简 Top ~15%」「全部」三档结果。
 */
object SmartKeyframeAnalyzer {

    private const val SAMPLE_WIDTH = 64
    private const val SAMPLE_HEIGHT = 36
    private const val HIST_BINS = 16
    private const val MAX_VISUAL_SAMPLES = 160
    private const val COOLDOWN_WINDOW_US = 1_200_000L // 1.2s 冷却去重
    private const val AUDIO_WINDOW_US = 200_000L      // 200ms 音频能量窗口
    private const val MAX_AUDIO_PACKETS = 120_000

    private val analyzeSemaphore = Semaphore(permits = 1)
    private val cache = ConcurrentHashMap<String, SmartKeyframeResult>()

    private fun buildKey(uri: Uri, fileSize: Long, lastModified: Long): String {
        return "$uri|$fileSize|$lastModified"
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
        if (allSyncUs.size <= 3) {
            return@withContext SmartKeyframeResult(allSyncUs, allSyncUs, allSyncUs)
        }
        val key = buildKey(uri, fileSize, lastModified)
        cache[key]?.let { return@withContext it }

        val appCtx = context.applicationContext
        analyzeSemaphore.withPermit {
            cache[key]?.let { return@withPermit it }

            val candidateSyncUs = selectUniformCandidates(allSyncUs, MAX_VISUAL_SAMPLES)
            val scores = FloatArray(candidateSyncUs.size)

            // 1. 视觉画面变化度评分（64x36 极小灰度图：区块直方图差异 + 像素 MAD）
            computeVisualChangeScores(
                context = appCtx,
                uri = uri,
                candidateSyncUs = candidateSyncUs,
                scoresOut = scores,
                isScrubbingFlow = isScrubbingFlow
            )

            // 2. 音频能量突变辅助加分（零拷贝包大小包络）
            applyAudioEnergyBonus(
                context = appCtx,
                uri = uri,
                candidateSyncUs = candidateSyncUs,
                scoresOut = scores
            )

            // 3. 1.2s 时间冷却非极大值抑制（NMS）输出均衡/精简两档
            val balanced = selectTopWithCooldown(
                candidateSyncUs = candidateSyncUs,
                scores = scores,
                keepRatio = SmartKeyframeLevel.BALANCED.keepRatio,
                minKeep = 3
            )
            val compact = selectTopWithCooldown(
                candidateSyncUs = candidateSyncUs,
                scores = scores,
                keepRatio = SmartKeyframeLevel.COMPACT.keepRatio,
                minKeep = 2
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

    private suspend fun computeVisualChangeScores(
        context: Context,
        uri: Uri,
        candidateSyncUs: LongArray,
        scoresOut: FloatArray,
        isScrubbingFlow: StateFlow<Boolean>
    ) {
        val retriever = MediaMetadataRetriever()
        var prevLuma: ByteArray? = null
        var prevHist: FloatArray? = null

        try {
            retriever.setDataSource(context, uri)
            val pixelBuf = IntArray(SAMPLE_WIDTH * SAMPLE_HEIGHT)

            for (i in candidateSyncUs.indices) {
                currentCoroutineContext().ensureActive()
                if (isScrubbingFlow.value) {
                    isScrubbingFlow.first { !it }
                }
                currentCoroutineContext().ensureActive()

                val syncUs = candidateSyncUs[i]
                val smallBmp = decodeTinyFrame(retriever, syncUs) ?: continue
                try {
                    val w = smallBmp.width.coerceAtMost(SAMPLE_WIDTH)
                    val h = smallBmp.height.coerceAtMost(SAMPLE_HEIGHT)
                    if (w <= 0 || h <= 0) continue

                    val pixelCount = w * h
                    smallBmp.getPixels(pixelBuf, 0, w, 0, 0, w, h)

                    val curLuma = ByteArray(pixelCount)
                    val curHist = FloatArray(HIST_BINS)
                    val invCount = 1f / pixelCount.toFloat()

                    for (p in 0 until pixelCount) {
                        val c = pixelBuf[p]
                        val r = (c shr 16) and 0xFF
                        val g = (c shr 8) and 0xFF
                        val b = c and 0xFF
                        // 快速整数亮度 Y ≈ 0.299R + 0.587G + 0.114B
                        val y = ((r * 77 + g * 150 + b * 29) shr 8) and 0xFF
                        curLuma[p] = y.toByte()
                        val bin = (y shr 4).coerceIn(0, HIST_BINS - 1)
                        curHist[bin] += invCount
                    }

                    if (prevLuma != null && prevHist != null && prevLuma.size == curLuma.size) {
                        // 1. 直方图 L1 差异（归一化到 0..1）
                        var histDiff = 0f
                        for (b in 0 until HIST_BINS) {
                            histDiff += abs(curHist[b] - prevHist[b])
                        }
                        histDiff = (histDiff * 0.5f).coerceIn(0f, 1f)

                        // 2. 像素平均绝对差 MAD（归一化到 0..1）
                        var sumAbs = 0L
                        for (p in 0 until pixelCount) {
                            val d = abs((curLuma[p].toInt() and 0xFF) - (prevLuma[p].toInt() and 0xFF))
                            sumAbs += d
                        }
                        val madNorm = (sumAbs.toFloat() / (pixelCount * 255f)).coerceIn(0f, 1f)

                        // 综合视觉变化分（静止画面得分极低，转场与大动作变化得分显著高出）
                        scoresOut[i] += 0.65f * histDiff + 0.35f * madNorm
                    } else {
                        // 首帧给轻量基础分，避免极短视频完全无锚点
                        scoresOut[i] += 0.08f
                    }

                    prevLuma = curLuma
                    prevHist = curHist
                } finally {
                    runCatching { smallBmp.recycle() }
                }
            }
        } catch (ce: CancellationException) {
            throw ce
        } catch (t: Throwable) {
            CrashLogger.recordNonFatal("SmartKeyframe", t)
        } finally {
            runCatching { retriever.release() }
        }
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
                    val scaled = Bitmap.createScaledBitmap(full, SAMPLE_WIDTH, SAMPLE_HEIGHT, true)
                    if (scaled !== full) runCatching { full.recycle() }
                    scaled
                } else {
                    null
                }
            } ?: return@runCatching null

            // 确保非 HARDWARE Bitmap 以便安全调用 getPixels
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && raw.config == Bitmap.Config.HARDWARE) {
                val sw = raw.copy(Bitmap.Config.RGB_565, false)
                runCatching { raw.recycle() }
                sw
            } else {
                raw
            }
        }.getOrNull()
    }

    /**
     * 轻量音频能量突变检测：零拷贝统计 200ms 窗口内音频包字节大小包络，
     * 识别静音转说话或声音突变点，前向吸附到最近候选关键帧追加高能加分。
     */
    private suspend fun applyAudioEnergyBonus(
        context: Context,
        uri: Uri,
        candidateSyncUs: LongArray,
        scoresOut: FloatArray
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

                val avgBytes = windowBytes.sum().toFloat() / windowBytes.size.toFloat()
                if (avgBytes <= 1f) return

                for (w in 1 until windowBytes.size) {
                    val prev = windowBytes[w - 1].toFloat()
                    val cur = windowBytes[w].toFloat()
                    // 检测明显能量突增（如静音转说话 / 爆点音效）
                    if (cur > avgBytes * 1.15f && cur > prev * 1.65f) {
                        val spikeTimeUs = windowTimes[w]
                        val snappedIdx = findPreviousOrEqualIndex(candidateSyncUs, spikeTimeUs)
                        if (snappedIdx >= 0) {
                            val ratioBoost = ((cur - prev) / (avgBytes * 2f)).coerceIn(0.08f, 0.28f)
                            scoresOut[snappedIdx] += ratioBoost
                        }
                    }
                }
            }
        } catch (ce: CancellationException) {
            throw ce
        } catch (t: Throwable) {
            CrashLogger.recordNonFatal("SmartKeyframeAudio", t)
        } finally {
            runCatching { extractor.release() }
        }
    }

    private fun findPreviousOrEqualIndex(sortedUs: LongArray, targetUs: Long): Int {
        if (sortedUs.isEmpty()) return -1
        if (targetUs <= sortedUs[0]) return 0
        var low = 0
        var high = sortedUs.lastIndex
        while (low < high) {
            val mid = (low + high + 1) ushr 1
            if (sortedUs[mid] <= targetUs) low = mid else high = mid - 1
        }
        return low
    }

    /**
     * 1.2s 时间冷却非极大值抑制（NMS）筛选 Top K 重点关键帧，结果按 PTS 升序排列。
     */
    private fun selectTopWithCooldown(
        candidateSyncUs: LongArray,
        scores: FloatArray,
        keepRatio: Float,
        minKeep: Int
    ): LongArray {
        val n = candidateSyncUs.size
        if (n <= minKeep) return candidateSyncUs

        val targetCount = ceil(n * keepRatio).toInt().coerceIn(minKeep, n)
        val order = (0 until n).sortedByDescending { scores[it] }
        val picked = ArrayList<Long>(targetCount)

        for (idx in order) {
            if (picked.size >= targetCount) break
            val tUs = candidateSyncUs[idx]
            val tooClose = picked.any { existing -> abs(existing - tUs) < COOLDOWN_WINDOW_US }
            if (!tooClose) {
                picked.add(tUs)
            }
        }

        // 若因冷却窗口导致选出过少，补齐高分帧
        if (picked.size < minKeep) {
            for (idx in order) {
                if (picked.size >= minKeep) break
                val tUs = candidateSyncUs[idx]
                if (tUs !in picked) picked.add(tUs)
            }
        }

        val arr = LongArray(picked.size)
        for (i in picked.indices) arr[i] = picked[i]
        Arrays.sort(arr)
        return arr
    }
}
