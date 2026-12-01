package com.lossless.videocutter.engine

import android.content.Context
import android.graphics.Bitmap
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.os.Build
import android.util.LruCache
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext

/**
 * 单线程后台队列缩略图抽取器（Dispatchers.IO.limitedParallelism(1)）。
 * - 使用 getScaledFrameAtTime(..., OPTION_CLOSEST_SYNC, 160, 90) + RGB_565 轻量解码并做内存缓存。
 * - 当检测到用户正在拖动时间轴（isScrubbingFlow == true）时自动挂起暂缓抽帧，防止与 ExoPlayer 抢占硬件解码器。
 */
object VideoThumbnailExtractor {

    private const val THUMB_WIDTH = 160
    private const val THUMB_HEIGHT = 90

    @OptIn(ExperimentalCoroutinesApi::class)
    private val singleThreadExtractorDispatcher = Dispatchers.IO.limitedParallelism(1)

    // 8MB 胶片条缩略图内存缓存（key = "uri@timeMs"）
    private val filmstripCache = object : LruCache<String, Bitmap>(8 * 1024) {
        override fun sizeOf(key: String, value: Bitmap): Int {
            return (value.allocationByteCount / 1024).coerceAtLeast(1)
        }
    }

    suspend fun extractThumbnails(
        context: Context,
        uri: Uri,
        durationMs: Long,
        count: Int,
        isScrubbingFlow: StateFlow<Boolean>,
        onProgressBatch: (List<Pair<Long, Bitmap>>) -> Unit
    ) = withContext(singleThreadExtractorDispatcher) {
        if (durationMs <= 0L || count <= 0) return@withContext

        val stepMs = (durationMs.toDouble() / count.toDouble()).coerceAtLeast(1.0)
        val result = mutableListOf<Pair<Long, Bitmap>>()
        var retriever: MediaMetadataRetriever? = null

        try {
            for (i in 0 until count) {
                currentCoroutineContext().ensureActive()
                // 若用户正在拖动时间轴，立即挂起让出硬件解码器，松手后自动继续
                if (isScrubbingFlow.value) {
                    isScrubbingFlow.first { !it }
                }
                currentCoroutineContext().ensureActive()

                val timeMs = (i * stepMs).toLong().coerceIn(0L, (durationMs - 1L).coerceAtLeast(0L))
                val cacheKey = "$uri@$timeMs"
                val cached = filmstripCache.get(cacheKey)
                if (cached != null && !cached.isRecycled) {
                    result.add(timeMs to cached)
                    if (result.size % 4 == 0 || i == count - 1) {
                        onProgressBatch(result.toList())
                    }
                    continue
                }

                if (retriever == null) {
                    retriever = MediaMetadataRetriever().apply {
                        setDataSource(context, uri)
                    }
                }

                val timeUs = timeMs * 1000L
                val bmp = runCatching {
                    val decoded = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O_MR1) {
                        retriever.getScaledFrameAtTime(
                            timeUs,
                            MediaMetadataRetriever.OPTION_CLOSEST_SYNC,
                            THUMB_WIDTH,
                            THUMB_HEIGHT
                        )
                    } else {
                        val raw = retriever.getFrameAtTime(timeUs, MediaMetadataRetriever.OPTION_CLOSEST_SYNC)
                        if (raw != null) {
                            val scaled = Bitmap.createScaledBitmap(raw, THUMB_WIDTH, THUMB_HEIGHT, true)
                            if (scaled !== raw) raw.recycle()
                            scaled
                        } else {
                            null
                        }
                    }
                    if (decoded != null &&
                        decoded.config != Bitmap.Config.RGB_565 &&
                        decoded.config != Bitmap.Config.HARDWARE
                    ) {
                        val compact = decoded.copy(Bitmap.Config.RGB_565, false)
                        if (compact != null) {
                            decoded.recycle()
                            compact
                        } else {
                            decoded
                        }
                    } else {
                        decoded
                    }
                }.getOrNull()

                if (bmp != null) {
                    filmstripCache.put(cacheKey, bmp)
                    result.add(timeMs to bmp)
                    if (result.size % 4 == 0 || i == count - 1) {
                        onProgressBatch(result.toList())
                    }
                }
            }
            if (result.isNotEmpty()) {
                onProgressBatch(result.toList())
            }
        } catch (_: Exception) {
            // 缩略图抽取失败不影响正常剪辑与导出
        } finally {
            runCatching { retriever?.release() }
        }
    }

    suspend fun extractSingleFrame(
        context: Context,
        uri: Uri,
        timeUs: Long
    ): Bitmap? = withContext(singleThreadExtractorDispatcher) {
        val retriever = MediaMetadataRetriever()
        try {
            retriever.setDataSource(context, uri)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O_MR1) {
                retriever.getScaledFrameAtTime(
                    timeUs.coerceAtLeast(0L),
                    MediaMetadataRetriever.OPTION_CLOSEST_SYNC,
                    480,
                    270
                )
            } else {
                retriever.getFrameAtTime(
                    timeUs.coerceAtLeast(0L),
                    MediaMetadataRetriever.OPTION_CLOSEST_SYNC
                )
            }
        } catch (_: Exception) {
            null
        } finally {
            runCatching { retriever.release() }
        }
    }
}
