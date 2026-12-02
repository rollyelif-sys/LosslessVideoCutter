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
import kotlinx.coroutines.withTimeoutOrNull
import java.util.Arrays
import java.util.concurrent.ConcurrentHashMap
import kotlin.math.abs

/**
 * 高精度异步关键帧（Sync Frame）索引缓存：
 * 1. 全量包头扫描（零 ByteBuffer 分配、零 readSampleData，仅读容器索引元数据）：
 *    遍历所有视频包筛选 SAMPLE_FLAG_SYNC，收集全部同步帧微秒时间戳并严格按显示时间戳（PTS）升序排序去重，
 *    100% 解决含 B 帧视频 DTS != PTS 导致的漏帧与乱序；
 * 2. 600,000 包安全上限 + 协程取消检查 + 异常时自动回退 SEEK_TO_NEXT_SYNC 兜底；
 * 3. 提供 O(log N) 二分查找及毫秒向上取整 + 1ms 余量换算，彻底消除预览 1 帧回跳偏差。
 */
object KeyframeIndexCache {

    private const val MAX_HEADER_PACKETS = 600_000
    private const val MAX_FALLBACK_KEYFRAMES = 100_000
    private const val BUILD_TIMEOUT_MS = 20_000L
    private const val MAX_STALL_RETRIES = 8

    private val memoryCache = ConcurrentHashMap<Uri, LongArray>()
    private val inFlightJobs = ConcurrentHashMap<Uri, CompletableDeferred<LongArray>>()

    fun getCached(uri: Uri): LongArray? = memoryCache[uri]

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
    ): LongArray {
        memoryCache[uri]?.let { return it }

        val existing = inFlightJobs[uri]
        if (existing != null) {
            return runCatching { existing.await() }.getOrDefault(LongArray(0))
        }

        val deferred = CompletableDeferred<LongArray>()
        val raced = inFlightJobs.putIfAbsent(uri, deferred)
        if (raced != null) {
            return runCatching { raced.await() }.getOrDefault(LongArray(0))
        }

        return try {
            val built = withTimeoutOrNull(BUILD_TIMEOUT_MS) {
                buildKeyframeIndex(context.applicationContext, uri, durationUs)
            } ?: LongArray(0)
            if (built.isNotEmpty()) {
                memoryCache[uri] = built
            }
            deferred.complete(built)
            built
        } catch (t: Throwable) {
            deferred.complete(LongArray(0))
            if (t is kotlinx.coroutines.CancellationException) throw t
            CrashLogger.recordNonFatal("KeyframeIndexBuild", t)
            LongArray(0)
        } finally {
            inFlightJobs.remove(uri, deferred)
        }
    }

    private suspend fun buildKeyframeIndex(
        context: Context,
        uri: Uri,
        durationUs: Long
    ): LongArray = withContext(Dispatchers.IO) {
        val fullScan = runCatching {
            scanHeadersForAllSyncUs(context, uri)
        }.onFailure { t ->
            if (t is kotlinx.coroutines.CancellationException) throw t
            CrashLogger.recordNonFatal("KeyframeHeaderScan", t)
        }.getOrNull()

        if (fullScan != null && fullScan.isNotEmpty()) {
            return@withContext fullScan
        }

        // 兜底：若特定容器全量包头扫描异常或为空，回退至 SEEK_TO_NEXT_SYNC 跳跃探测
        fallbackSeekNextSyncScan(context, uri, durationUs)
    }

    /**
     * 主路径：零拷贝全量包头扫描（不分配 ByteBuffer、不调用 readSampleData）。
     */
    private suspend fun scanHeadersForAllSyncUs(
        context: Context,
        uri: Uri
    ): LongArray {
        val extractor = MediaExtractor()
        val rawSyncList = ArrayList<Long>(512)

        try {
            val pfd = context.contentResolver.openFileDescriptor(uri, "r") ?: return LongArray(0)
            pfd.use { descriptor ->
                extractor.setDataSource(descriptor.fileDescriptor)
                val primary = LosslessVideoTrimmer.selectPrimaryVideoTrack(extractor)
                    ?: return LongArray(0)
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
                        rawSyncList.add(sampleTime)
                    }
                    packetCount++
                    if (!extractor.advance()) break
                }
            }
        } finally {
            runCatching { extractor.release() }
        }

        return sortAndDeduplicate(rawSyncList)
    }

    /**
     * 兜底路径：SEEK_TO_NEXT_SYNC 跳跃探测 + 死循环防护。
     */
    private suspend fun fallbackSeekNextSyncScan(
        context: Context,
        uri: Uri,
        durationUs: Long
    ): LongArray {
        val extractor = MediaExtractor()
        val keyframes = ArrayList<Long>(256)

        try {
            val pfd = context.contentResolver.openFileDescriptor(uri, "r") ?: return LongArray(0)
            pfd.use { descriptor ->
                extractor.setDataSource(descriptor.fileDescriptor)
                val primary = LosslessVideoTrimmer.selectPrimaryVideoTrack(extractor)
                    ?: return LongArray(0)
                extractor.selectTrack(primary.first)

                val trackDurationUs = if (durationUs > 0L) {
                    durationUs
                } else {
                    runCatching { primary.second.getLong(android.media.MediaFormat.KEY_DURATION) }
                        .getOrDefault(0L)
                }

                extractor.seekTo(0L, MediaExtractor.SEEK_TO_PREVIOUS_SYNC)
                var currUs = extractor.sampleTime
                if (currUs < 0L) return LongArray(0)
                keyframes.add(currUs)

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
                    keyframes.add(nextUs)
                    currUs = nextUs
                }
            }
        } catch (t: Throwable) {
            if (t is kotlinx.coroutines.CancellationException) throw t
            CrashLogger.recordNonFatal("KeyframeFallbackScan", t)
        } finally {
            runCatching { extractor.release() }
        }

        return sortAndDeduplicate(keyframes)
    }

    private fun sortAndDeduplicate(list: List<Long>): LongArray {
        if (list.isEmpty()) return LongArray(0)
        val arr = LongArray(list.size)
        for (i in list.indices) arr[i] = list[i]
        Arrays.sort(arr)

        var writeIdx = 0
        for (i in arr.indices) {
            val v = arr[i]
            if (writeIdx == 0 || v != arr[writeIdx - 1]) {
                arr[writeIdx++] = v
            }
        }
        return if (writeIdx == arr.size) arr else arr.copyOf(writeIdx)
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
