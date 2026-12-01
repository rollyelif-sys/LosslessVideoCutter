package com.lossless.videocutter.engine

import android.content.Context
import android.graphics.Bitmap
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.os.Build
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext

/**
 * 轻量级异步缩略图抽取器，为时间轴胶片条提供视频帧预览。
 * 使用缩小的分辨率（160x90）与 OPTION_CLOSEST_SYNC 仅解关键帧，极速且内存占用 < 3MB。
 */
object VideoThumbnailExtractor {

    private const val THUMB_WIDTH = 160
    private const val THUMB_HEIGHT = 90
    private const val DEFAULT_THUMB_COUNT = 28

    /**
     * 按均匀时间间隔抽取缩略图，返回 (时间戳Ms -> Bitmap) 列表。
     */
    suspend fun extractThumbnails(
        context: Context,
        uri: Uri,
        durationMs: Long,
        count: Int = DEFAULT_THUMB_COUNT,
        onProgressBatch: (List<Pair<Long, Bitmap>>) -> Unit
    ) = withContext(Dispatchers.IO) {
        if (durationMs <= 0L || count <= 0) return@withContext

        val retriever = MediaMetadataRetriever()
        val result = mutableListOf<Pair<Long, Bitmap>>()
        try {
            retriever.setDataSource(context, uri)
            val stepMs = (durationMs.toDouble() / count.toDouble()).coerceAtLeast(1.0)

            for (i in 0 until count) {
                currentCoroutineContext().ensureActive()
                val timeMs = (i * stepMs).toLong().coerceIn(0L, (durationMs - 1L).coerceAtLeast(0L))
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
                    // 转为 RGB_565 节省 50% 内存，支持长视频抽取最多 60 帧也仅占 ~1.6MB
                    if (decoded != null && decoded.config != Bitmap.Config.RGB_565 && decoded.config != Bitmap.Config.HARDWARE) {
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
                    result.add(timeMs to bmp)
                    // 每 4 帧推送一次，让时间轴立刻渐进显示缩略图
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
            runCatching { retriever.release() }
        }
    }

    /**
     * 抽取指定关键帧时间戳的单张封面预览图（用于「设置封面」所见即所得预览）。
     */
    suspend fun extractSingleFrame(
        context: Context,
        uri: Uri,
        timeUs: Long
    ): Bitmap? = withContext(Dispatchers.IO) {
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
