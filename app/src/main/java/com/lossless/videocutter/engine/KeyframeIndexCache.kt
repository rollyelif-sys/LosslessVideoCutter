package com.lossless.videocutter.engine

import android.content.Context
import android.media.MediaExtractor
import android.net.Uri
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.ConcurrentHashMap

/**
 * 极速异步关键帧（Sync Frame）索引缓存：
 * - 仅选中视频轨，利用 MediaExtractor.seekTo(currUs + 1, SEEK_TO_NEXT_SYNC) 跳跃式收集所有关键帧时间戳；
 * - 内置死循环防护（nextUs <= currUs 时多级步进探测 + 连续无进展中止 + 10 万帧安全上限 + 15s 超时保护）；
 * - 提供 O(log N) 二分查找：前向吸附切点、上一关键帧、下一关键帧。
 */
object KeyframeIndexCache {

    private const val MAX_KEYFRAMES = 100_000
    private const val BUILD_TIMEOUT_MS = 15_000L
    private const val MAX_STALL_RETRIES = 8

    private val memoryCache = ConcurrentHashMap<Uri, LongArray>()
    private val inFlightJobs = ConcurrentHashMap<Uri, CompletableDeferred<LongArray>>()

    fun getCached(uri: Uri): LongArray? = memoryCache[uri]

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
        val extractor = MediaExtractor()
        val keyframes = ArrayList<Long>(256)

        try {
            val pfd = context.contentResolver.openFileDescriptor(uri, "r") ?: return@withContext LongArray(0)
            pfd.use { descriptor ->
                extractor.setDataSource(descriptor.fileDescriptor)
                val primary = LosslessVideoTrimmer.selectPrimaryVideoTrack(extractor)
                    ?: return@withContext LongArray(0)
                val videoTrackIndex = primary.first
                extractor.selectTrack(videoTrackIndex)

                val trackDurationUs = if (durationUs > 0L) {
                    durationUs
                } else {
                    runCatching { primary.second.getLong(android.media.MediaFormat.KEY_DURATION) }
                        .getOrDefault(0L)
                }

                extractor.seekTo(0L, MediaExtractor.SEEK_TO_PREVIOUS_SYNC)
                var currUs = extractor.sampleTime
                if (currUs < 0L) {
                    return@withContext LongArray(0)
                }
                keyframes.add(currUs)

                var stallCount = 0
                var probeStepUs = 50_000L // 初始步进探测 50ms

                while (keyframes.size < MAX_KEYFRAMES) {
                    currentCoroutineContext().ensureActive()

                    val seekTargetUs = if (stallCount == 0) {
                        currUs + 1L
                    } else {
                        currUs + probeStepUs
                    }

                    if (trackDurationUs > 0L && seekTargetUs > trackDurationUs + 500_000L) {
                        break
                    }

                    extractor.seekTo(seekTargetUs, MediaExtractor.SEEK_TO_NEXT_SYNC)
                    val nextUs = extractor.sampleTime

                    if (nextUs < 0L) {
                        break
                    }

                    if (nextUs <= currUs) {
                        // 死循环防护：不规范 MP4 停在原地时逐步扩大探测步长，超过重试上限优雅中止
                        stallCount++
                        if (stallCount > MAX_STALL_RETRIES) {
                            break
                        }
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
        } finally {
            runCatching { extractor.release() }
        }

        val result = LongArray(keyframes.size)
        for (i in keyframes.indices) {
            result[i] = keyframes[i]
        }
        result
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
