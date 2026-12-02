package com.lossless.videocutter.engine

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Matrix
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.os.Build
import com.lossless.videocutter.model.NormalizedCropRect
import com.lossless.videocutter.util.CrashLogger
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlin.math.max
import kotlin.math.min

/**
 * 一键自动去黑边检测器：
 * - 采样 3 个代表性时间点（当前帧 + 25% + 75%），分别扫描上下左右纯黑/极暗边框；
 * - 对 3 帧有效内容区域取并集（等价于对黑边区域取交集），避免单帧暗场误裁有效画面；
 * - 支持自动叠合用户手动旋转角 extraRotationDegrees。
 */
object AutoCropDetector {

    private const val SAMPLE_MAX_EDGE = 320
    private const val DARK_LUMA_THRESHOLD = 22        // 像素亮度 <= 22 视为极暗/黑边
    private const val NON_BLACK_RATIO_TRIGGER = 0.04f // 行/列中超过 4% 非黑像素即认定进入有效画面
    private const val MIN_BORDER_FRACTION = 0.015f    // 至少存在 1.5% 边框才触发自动去黑边

    suspend fun detectContentRect(
        context: Context,
        sourceUri: Uri,
        sampleTimesUs: List<Long>,
        extraRotationDegrees: Int = 0
    ): NormalizedCropRect? = withContext(Dispatchers.IO) {
        if (sampleTimesUs.isEmpty()) return@withContext null
        val retriever = MediaMetadataRetriever()
        val rot = ((extraRotationDegrees % 360) + 360) % 360

        // 3 帧有效内容边界取并集（left/top 取最小，right/bottom 取最大）
        var unionLeft = 1f
        var unionTop = 1f
        var unionRight = 0f
        var unionBottom = 0f
        var validFrameCount = 0

        try {
            retriever.setDataSource(context.applicationContext, sourceUri)
            for (timeUs in sampleTimesUs.distinct().take(3)) {
                val raw = decodeSampleFrame(retriever, timeUs) ?: continue
                var rotated: Bitmap? = null
                try {
                    val bmp = if (rot != 0) {
                        val m = Matrix().apply { postRotate(rot.toFloat()) }
                        Bitmap.createBitmap(raw, 0, 0, raw.width, raw.height, m, false).also { rotated = it }
                    } else {
                        raw
                    }
                    val rect = scanSingleFrameBounds(bmp) ?: continue
                    unionLeft = min(unionLeft, rect.left)
                    unionTop = min(unionTop, rect.top)
                    unionRight = max(unionRight, rect.right)
                    unionBottom = max(unionBottom, rect.bottom)
                    validFrameCount++
                } finally {
                    runCatching { rotated?.recycle() }
                    runCatching { raw.recycle() }
                }
            }
        } catch (t: Throwable) {
            CrashLogger.recordNonFatal("AutoCropDetect", t)
            return@withContext null
        } finally {
            runCatching { retriever.release() }
        }

        if (validFrameCount == 0 || unionRight <= unionLeft + 0.1f || unionBottom <= unionTop + 0.1f) {
            return@withContext null
        }

        val hasMeaningfulBorder =
            unionLeft >= MIN_BORDER_FRACTION ||
                unionTop >= MIN_BORDER_FRACTION ||
                (1f - unionRight) >= MIN_BORDER_FRACTION ||
                (1f - unionBottom) >= MIN_BORDER_FRACTION
        if (!hasMeaningfulBorder) return@withContext null

        val candidate = NormalizedCropRect(
            left = if (unionLeft < MIN_BORDER_FRACTION) 0f else unionLeft,
            top = if (unionTop < MIN_BORDER_FRACTION) 0f else unionTop,
            right = if ((1f - unionRight) < MIN_BORDER_FRACTION) 1f else unionRight,
            bottom = if ((1f - unionBottom) < MIN_BORDER_FRACTION) 1f else unionBottom
        ).sanitized()

        if (candidate.isFullFrame) null else candidate
    }

    private fun decodeSampleFrame(retriever: MediaMetadataRetriever, timeUs: Long): Bitmap? {
        return runCatching {
            val safeUs = timeUs.coerceAtLeast(0L)
            val raw = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O_MR1) {
                retriever.getScaledFrameAtTime(
                    safeUs,
                    MediaMetadataRetriever.OPTION_CLOSEST_SYNC,
                    SAMPLE_MAX_EDGE,
                    SAMPLE_MAX_EDGE
                )
            } else {
                val full = retriever.getFrameAtTime(safeUs, MediaMetadataRetriever.OPTION_CLOSEST_SYNC)
                if (full != null && full.width > 0 && full.height > 0) {
                    val scale = (SAMPLE_MAX_EDGE.toFloat() / max(full.width, full.height).toFloat()).coerceAtMost(1f)
                    val dstW = (full.width * scale).toInt().coerceAtLeast(16)
                    val dstH = (full.height * scale).toInt().coerceAtLeast(16)
                    val scaled = Bitmap.createScaledBitmap(full, dstW, dstH, false)
                    if (scaled !== full) runCatching { full.recycle() }
                    scaled
                } else {
                    null
                }
            } ?: return@runCatching null

            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && raw.config == Bitmap.Config.HARDWARE) {
                val sw = raw.copy(Bitmap.Config.RGB_565, false)
                runCatching { raw.recycle() }
                sw
            } else {
                raw
            }
        }.getOrNull()
    }

    private fun scanSingleFrameBounds(bmp: Bitmap): NormalizedCropRect? {
        val w = bmp.width
        val h = bmp.height
        if (w < 16 || h < 16) return null

        val pixels = IntArray(w * h)
        bmp.getPixels(pixels, 0, w, 0, 0, w, h)

        fun isNonBlack(pixel: Int): Boolean {
            val r = (pixel shr 16) and 0xFF
            val g = (pixel shr 8) and 0xFF
            val b = pixel and 0xFF
            val y = (r * 77 + g * 150 + b * 29) shr 8
            return y > DARK_LUMA_THRESHOLD
        }

        val colNonBlackThreshold = (h * NON_BLACK_RATIO_TRIGGER).toInt().coerceAtLeast(2)
        val rowNonBlackThreshold = (w * NON_BLACK_RATIO_TRIGGER).toInt().coerceAtLeast(2)

        // 从左向右扫
        var leftPx = 0
        while (leftPx < w / 2) {
            var brightCount = 0
            for (y in 0 until h) {
                if (isNonBlack(pixels[y * w + leftPx])) {
                    brightCount++
                    if (brightCount >= colNonBlackThreshold) break
                }
            }
            if (brightCount >= colNonBlackThreshold) break
            leftPx++
        }

        // 从右向左扫
        var rightPx = w - 1
        while (rightPx > w / 2) {
            var brightCount = 0
            for (y in 0 until h) {
                if (isNonBlack(pixels[y * w + rightPx])) {
                    brightCount++
                    if (brightCount >= colNonBlackThreshold) break
                }
            }
            if (brightCount >= colNonBlackThreshold) break
            rightPx--
        }

        // 从上向下扫（只在已识别的左右内容区间内扫，避免侧边黑条稀释行比例）
        val scanLeft = leftPx.coerceIn(0, w - 1)
        val scanRight = rightPx.coerceIn(scanLeft, w - 1)
        val effectiveW = (scanRight - scanLeft + 1).coerceAtLeast(1)
        val effectiveRowThreshold = (effectiveW * NON_BLACK_RATIO_TRIGGER).toInt().coerceAtLeast(2)

        var topPx = 0
        while (topPx < h / 2) {
            var brightCount = 0
            val rowOff = topPx * w
            for (x in scanLeft..scanRight) {
                if (isNonBlack(pixels[rowOff + x])) {
                    brightCount++
                    if (brightCount >= effectiveRowThreshold) break
                }
            }
            if (brightCount >= effectiveRowThreshold) break
            topPx++
        }

        // 从下向上扫
        var bottomPx = h - 1
        while (bottomPx > h / 2) {
            var brightCount = 0
            val rowOff = bottomPx * w
            for (x in scanLeft..scanRight) {
                if (isNonBlack(pixels[rowOff + x])) {
                    brightCount++
                    if (brightCount >= effectiveRowThreshold) break
                }
            }
            if (brightCount >= effectiveRowThreshold) break
            bottomPx--
        }

        if (rightPx <= leftPx + 8 || bottomPx <= topPx + 8) return null
        return NormalizedCropRect(
            left = leftPx.toFloat() / w.toFloat(),
            top = topPx.toFloat() / h.toFloat(),
            right = (rightPx + 1).toFloat() / w.toFloat(),
            bottom = (bottomPx + 1).toFloat() / h.toFloat()
        )
    }
}
