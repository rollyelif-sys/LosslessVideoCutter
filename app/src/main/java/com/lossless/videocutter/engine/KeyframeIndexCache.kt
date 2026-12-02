package com.lossless.videocutter.engine

import android.content.Context
import android.media.MediaExtractor
import android.net.Uri
import com.lossless.videocutter.util.CrashLogger
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.util.concurrent.ConcurrentHashMap
import kotlin.math.abs

/**
 * 全量无损关键帧索引快照：
 * - [syncUs]：严格按 PTS 升序排列并去重的所有同步帧微秒时间戳；
 * - [sampleSizes]：与 [syncUs] 1:1 对应的 I 帧字节大小（用于检测 VBR 镜头硬切时的体积飙升）。
 */
data class KeyframeIndexData(
    val syncUs: LongArray,
    val sampleSizes: LongArray
)

/**
 * 高精度异步关键帧（Sync Frame）索引缓存：
 * 1. 全量包头扫描（零 ByteBuffer 分配、零 readSampleData，仅读容器索引元数据）：
 *    遍历所有视频包筛选 SAMPLE_FLAG_SYNC，收集全部同步帧微秒时间戳与 I 帧字节体积，
 *    并严格按显示时间戳（PTS）升序排序去重，100% 解决含 B 帧视频 DTS != PTS 导致的漏帧与乱序；
 * 2. 取消超时截断限制，确保长视频 0 漏帧；异常时自动回退 SEEK_TO_NEXT_SYNC 兜底；
 * 3. 提供 O(log N) 二分查找及毫秒向上取整 + 1ms 余量换算，彻底消除预览 1 帧回跳偏差。
 */
object KeyframeIndexCache {

    private const val MAX_HEADER_PACKETS = 2_000_000
    private const val MAX_FALLBACK_KEYFRAMES = 200_000
    private const val MAX_STALL_RETRIES = 8

    private val memoryCache = ConcurrentHashMap<Uri, KeyframeIndexData>()
    private val inFlightJobs = ConcurrentHashMap<Uri, CompletableDeferred<KeyframeIndexData>>()

    fun getCached(uri: Uri): LongArray? = memoryCache[uri]?.syncUs

    fun getCachedData(uri: Uri): KeyframeIndexData? = memoryCache[uri]

    /**
     * 将微秒级关键帧 PTS 换算为预览毫秒：向上取整 + 1ms 余量，保证 ExoPlayer 100% 渲染该关键帧本身。
     */
    fun syncUsToPreviewMs(syncUs: Long, minMs: Long = 0L, maxMs: Long = Long.MAX_VALUE): Long {
        val safeMax = maxMs.coerceAtLeast(minMs)
        val rawMs = ((syncUs.coerceAtLeast(0L) + 999L) / 1000L) + 1L
        return rawMs.coerceIn(minMs, safeMax)
    }

    suspend fun getOrBuild(
        context: Context,
        uri: Uri,
        durationUs: Long
    ): LongArray = getOrBuildWithSizes(context, uri, durationUs).syncUs

    suspend fun getOrBuildWithSizes(
        context: Context,
        uri: Uri,
        durationUs: Long
    ): KeyframeIndexData {
        memoryCache[uri]?.let { return it }

        val existing = inFlightJobs[uri]
        if (existing != null) {
            return runCatching { existing.await() }.getOrDefault(KeyframeIndexData(LongArray(0), LongArray(0)))
        }

        val deferred = CompletableDeferred<KeyframeIndexData>()
        val raced = inFlightJobs.putIfAbsent(uri, deferred)
        if (raced != null) {
            return runCatching { raced.await() }.getOrDefault(KeyframeIndexData(LongArray(0), LongArray(0)))
        }

        return try {
            val built = buildKeyframeIndex(context.applicationContext, uri, durationUs)
            if (built.syncUs.isNotEmpty()) {
                memoryCache[uri] = built
            }
            deferred.complete(built)
            built
        } catch (t: Throwable) {
            val empty = KeyframeIndexData(LongArray(0), LongArray(0))
            deferred.complete(empty)
            if (t is kotlinx.coroutines.CancellationException) throw t
            CrashLogger.recordNonFatal("KeyframeIndexBuild", t)
            empty
        } finally {
            inFlightJobs.remove(uri, deferred)
        }
    }

    private suspend fun buildKeyframeIndex(
        context: Context,
        uri: Uri,
        durationUs: Long
    ): KeyframeIndexData = withContext(Dispatchers.IO) {
        val fullScan = runCatching {
            scanHeadersForAllSyncUs(context, uri)
        }.onFailure { t ->
            if (t is kotlinx.coroutines.CancellationException) throw t
            CrashLogger.recordNonFatal("KeyframeHeaderScan", t)
        }.getOrNull()

        if (fullScan != null && fullScan.syncUs.isNotEmpty()) {
            return@withContext fullScan
        }

        // 兜底：若特定容器全量包头扫描异常或为空，回退至 SEEK_TO_NEXT_SYNC 跳跃探测
        fallbackSeekNextSyncScan(context, uri, durationUs)
    }

    /**
     * 主路径：零拷贝全量包头扫描（不分配 ByteBuffer、不调用 readSampleData），同步采集 I 帧体积。
     */
    private suspend fun scanHeadersForAllSyncUs(
        context: Context,
        uri: Uri
    ): KeyframeIndexData {
        val extractor = MediaExtractor()
        val rawPairs = ArrayList<Pair<Long, Long>>(512)

        try {
            val pfd = context.contentResolver.openFileDescriptor(uri, "r")
                ?: return KeyframeIndexData(LongArray(0), LongArray(0))
            pfd.use { descriptor ->
                extractor.setDataSource(descriptor.fileDescriptor)
                val primary = LosslessVideoTrimmer.selectPrimaryVideoTrack(extractor)
                    ?: return KeyframeIndexData(LongArray(0), LongArray(0))
                extractor.selectTrack(primary.first)

                var packetCount = 0
                while (packetCount < MAX_HEADER_PACKETS) {
                    if ((packetCount and 2047) == 0) {
                        currentCoroutineContext().ensureActive()
                    }
                    val sampleTime = extractor.sampleTime
                    if (sampleTime < 0L) break

                    val flags = extractor.sampleFlags
                    if ((flags and MediaExtractor.SAMPLE_FLAG_SYNC) != 0) {
                        val sampleSize = extractor.sampleSize.coerceAtLeast(0L)
                        rawPairs.add(sampleTime to sampleSize)
                    }
                    packetCount++
                    if (!extractor.advance()) break
                }
            }
        } finally {
            runCatching { extractor.release() }
        }

        return sortAndDeduplicateWithSizes(rawPairs)
    }

    /**
     * 兜底路径：SEEK_TO_NEXT_SYNC 跳跃探测 + 死循环防护。
     */
    private suspend fun fallbackSeekNextSyncScan(
        context: Context,
        uri: Uri,
        durationUs: Long
    ): KeyframeIndexData {
        val extractor = MediaExtractor()
        val keyframes = ArrayList<Pair<Long, Long>>(256)

        try {
            val pfd = context.contentResolver.openFileDescriptor(uri, "r")
                ?: return KeyframeIndexData(LongArray(0), LongArray(0))
            pfd.use { descriptor ->
                extractor.setDataSource(descriptor.fileDescriptor)
                val primary = LosslessVideoTrimmer.selectPrimaryVideoTrack(extractor)
                    ?: return KeyframeIndexData(LongArray(0), LongArray(0))
                extractor.selectTrack(primary.first)

                val trackDurationUs = if (durationUs > 0L) {
                    durationUs
                } else {
                    runCatching { primary.second.getLong(android.media.MediaFormat.KEY_DURATION) }
                        .getOrDefault(0L)
                }

                extractor.seekTo(0L, MediaExtractor.SEEK_TO_PREVIOUS_SYNC)
                var currUs = extractor.sampleTime
                if (currUs < 0L) return KeyframeIndexData(LongArray(0), LongArray(0))
                keyframes.add(currUs to extractor.sampleSize.coerceAtLeast(0L))

                var stallCount = 0
                var probeStepUs = 50_000L

                while (keyframes.size < MAX_FALLBACK_KEYFRAMES) {
                    currentCoroutineContext().ensureActive()
                    val seekTargetUs = if (stallCount == 0) currUs + 1L else currUs + probeStepUs
                    if (trackDurationUs > 0L && seekTargetUs > trackDurationUs + 500_000L) break

                    extractor.seekTo(seekTargetUs, MediaExtractor.SEEK_TO_NEXT_SYNC)
                    val nextUs = extractor.sampleTime
                    if (nextUs < 0L) break

                    if (nextUs <= currUs) {
                        stallCount++
                        if (stallCount > MAX_STALL_RETRIES) break
                        probeStepUs = when (stallCount) {
                            1 -> 50_000L
                            2 -> 200_000L
                            3 -> 500_000L
                            4 -> 1_000_000L
                            5 -> 2_000_000L
                            else -> 5_000_000L
                        }
                        continue
                    }

                    stallCount = 0
                    probeStepUs = 50_000L
                    keyframes.add(nextUs to extractor.sampleSize.coerceAtLeast(0L))
                    currUs = nextUs
                }
            }
        } catch (t: Throwable) {
            if (t is kotlinx.coroutines.CancellationException) throw t
            CrashLogger.recordNonFatal("KeyframeFallbackScan", t)
        } finally {
            runCatching { extractor.release() }
        }

        return sortAndDeduplicateWithSizes(keyframes)
    }

    private fun sortAndDeduplicateWithSizes(list: List<Pair<Long, Long>>): KeyframeIndexData {
        if (list.isEmpty()) return KeyframeIndexData(LongArray(0), LongArray(0))
        val sorted = list.sortedBy { it.first }
        val uniqueUs = LongArray(sorted.size)
        val uniqueSizes = LongArray(sorted.size)
        var uniqueCount = 0
        for (pair in sorted) {
            val t = pair.first
            val sz = pair.second
            if (uniqueCount == 0 || t != uniqueUs[uniqueCount - 1]) {
                uniqueUs[uniqueCount] = t
                uniqueSizes[uniqueCount] = sz
                uniqueCount++
            } else if (sz > uniqueSizes[uniqueCount - 1]) {
                uniqueSizes[uniqueCount - 1] = sz
            }
        }
        return KeyframeIndexData(
            syncUs = uniqueUs.copyOf(uniqueCount),
            sampleSizes = uniqueSizes.copyOf(uniqueCount)
        )
    }

    /**
     * 二分查找 <= targetUs 的最近关键帧（即 SEEK_TO_PREVIOUS_SYNC 真实无损切点）。
     */
    fun findPreviousOrEqualSyncUs(keyframes: LongArray, targetUs: Long): Long? {
        if (keyframes.isEmpty()) return null
        if (targetUs <= keyframes[0]) return keyframes[0]
        var low = 0
        var high = keyframes.lastIndex
        while (low < high) {
            val mid = (low + high + 1) ushr 1
            if (keyframes[mid] <= targetUs) {
                low = mid
            } else {
                high = mid - 1
            }
        }
        return keyframes[low]
    }

    /**
     * 二分查找距离 targetUs 最近的真实关键帧（用于「分割自动吸附」）。
     */
    fun findClosestSyncUs(keyframes: LongArray, targetUs: Long): Long? {
        if (keyframes.isEmpty()) return null
        if (targetUs <= keyframes[0]) return keyframes[0]
        val last = keyframes[keyframes.lastIndex]
        if (targetUs >= last) return last

        var low = 0
        var high = keyframes.lastIndex
        while (low < high) {
            val mid = (low + high) ushr 1
            if (keyframes[mid] < targetUs) {
                low = mid + 1
            } else {
                high = mid
            }
        }
        val rightVal = keyframes[low]
        val leftVal = keyframes[(low - 1).coerceAtLeast(0)]
        return if (abs(targetUs - leftVal) <= abs(rightVal - targetUs)) leftVal else rightVal
    }

    /**
     * 二分查找严格小于 currentUs - toleranceUs 的「上一关键帧」。
     */
    fun findStrictlyPreviousSyncUs(
        keyframes: LongArray,
        currentUs: Long,
        toleranceUs: Long = 25_000L
    ): Long? {
        if (keyframes.isEmpty()) return null
        val threshold = currentUs - toleranceUs
        if (threshold < keyframes[0]) return null
        var low = 0
        var high = keyframes.lastIndex
        while (low < high) {
            val mid = (low + high + 1) ushr 1
            if (keyframes[mid] <= threshold) {
                low = mid
            } else {
                high = mid - 1
            }
        }
        return keyframes[low].takeIf { it <= threshold }
    }

    /**
     * 二分查找严格大于 currentUs + toleranceUs 的「下一关键帧」。
     */
    fun findStrictlyNextSyncUs(
        keyframes: LongArray,
        currentUs: Long,
        toleranceUs: Long = 25_000L
    ): Long? {
        if (keyframes.isEmpty()) return null
        val threshold = currentUs + toleranceUs
        if (threshold > keyframes[keyframes.lastIndex]) return null
        var low = 0
        var high = keyframes.lastIndex
        while (low < high) {
            val mid = (low + high) ushr 1
            if (keyframes[mid] >= threshold) {
                high = mid
            } else {
                low = mid + 1
            }
        }
        return keyframes[low].takeIf { it >= threshold }
    }
}
