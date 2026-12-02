package com.lossless.videocutter.engine

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.os.Build
import android.provider.MediaStore
import android.util.LruCache
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import com.lossless.videocutter.util.CrashLogger
import java.io.File
import java.io.FileOutputStream
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger

/**
 * 缩略图 L1 内存 + L2 磁盘两级缓存与视口按需解码管理器：
 * - 缓存键由 (sourceUri, fileSize, lastModified, quantizedTimeMs, targetHeight) SHA-256 哈希生成，防替换错图；
 * - L1 内存缓存：LruCache（上限约可用堆 1/8 且不超过 24MB），保证时间轴滑动与缩放 60fps 零闪烁；
 * - L2 磁盘缓存：cacheDir/thumb_cache/ 下紧凑 WebP 文件，总上限 80MB，超限时按最后访问/修改时间自动淘汰；
 * - 单线程串行解码并在 isScrubbing == true 时自动挂起，避免与 ExoPlayer 争抢硬件解码器。
 */
object ThumbnailCacheManager {

    private const val DISK_CACHE_DIR = "thumb_cache"
    private const val DISK_CACHE_MAX_BYTES = 80L * 1024L * 1024L      // 80 MB 上限
    private const val DISK_CACHE_TARGET_BYTES = 64L * 1024L * 1024L   // 淘汰至 64 MB 水位
    private const val WEBP_QUALITY = 75
    private const val MAX_MEMORY_CACHE_KB = 24 * 1024                 // 24 MB 上限

    @OptIn(ExperimentalCoroutinesApi::class)
    private val decodeDispatcher = Dispatchers.IO.limitedParallelism(1)
    private val decodeSemaphore = Semaphore(permits = 1)

    private val writeCounter = AtomicInteger(0)
    private val lastModifiedMemo = ConcurrentHashMap<Uri, Long>()
    // 轻量级时间索引：uri -> (quantizedTimeMs -> cacheKey)，供智能筛帧直接复用已解码缩略图
    private val cachedTimeKeyIndex = ConcurrentHashMap<Uri, ConcurrentHashMap<Long, String>>()

    // 单线程 decodeDispatcher 内复用的 MediaMetadataRetriever，避免每次抽帧重复解析 MP4 moov
    private var reusableRetrieverUri: Uri? = null
    private var reusableRetriever: MediaMetadataRetriever? = null

    // L1 内存缓存（单位：KB）
    private val memoryCache: LruCache<String, Bitmap> = run {
        val heapEighthKb = ((Runtime.getRuntime().maxMemory() / 1024L) / 8L).toInt()
        val cacheSizeKb = heapEighthKb.coerceIn(8 * 1024, MAX_MEMORY_CACHE_KB)
        object : LruCache<String, Bitmap>(cacheSizeKb) {
            override fun sizeOf(key: String, value: Bitmap): Int {
                return (value.allocationByteCount / 1024).coerceAtLeast(1)
            }
        }
    }

    /**
     * 计算与视频文件指纹绑定的确定性缓存键。
     */
    fun buildCacheKey(
        sourceUri: Uri,
        fileSize: Long,
        lastModified: Long,
        quantizedTimeMs: Long,
        targetHeight: Int
    ): String {
        val raw = "${sourceUri}|${fileSize}|${lastModified}|${quantizedTimeMs}|${targetHeight}"
        val digest = MessageDigest.getInstance("SHA-256").digest(raw.toByteArray(Charsets.UTF_8))
        val sb = StringBuilder(32)
        for (i in 0 until 16) {
            val b = digest[i].toInt() and 0xFF
            if (b < 16) sb.append('0')
            sb.append(b.toString(16))
        }
        return sb.toString()
    }

    /**
     * O(1) 同步读取 L1 内存缓存，供时间轴 Canvas 直接绘制（零闪烁）。
     */
    fun getFromMemory(cacheKey: String): Bitmap? {
        val bmp = memoryCache.get(cacheKey)
        return if (bmp != null && !bmp.isRecycled && bmp.width > 0 && bmp.height > 0) bmp else null
    }

    /**
     * 供智能筛帧复用已解码的缩略图（优先命中 L1 内存，其次 L2 磁盘）：
     * - 在 toleranceMs 容差范围内查找最接近 targetTimeMs 的缓存缩略图；
     * - 返回 Pair(bitmap, shouldRecycle)：命中 L1 内存缓存的共享对象严禁外部 recycle()。
     */
    fun findNearestCachedBitmap(
        context: Context,
        uri: Uri,
        targetTimeMs: Long,
        toleranceMs: Long = 600L
    ): Pair<Bitmap, Boolean>? {
        val timeMap = cachedTimeKeyIndex[uri] ?: return null
        var bestKey: String? = null
        var bestDiff = Long.MAX_VALUE
        for ((tMs, key) in timeMap) {
            val diff = kotlin.math.abs(tMs - targetTimeMs)
            if (diff <= toleranceMs && diff < bestDiff) {
                bestDiff = diff
                bestKey = key
            }
        }
        val key = bestKey ?: return null
        getFromMemory(key)?.let { return Pair(it, false) }
        val diskBmp = readFromDisk(context.applicationContext, key)
        if (diskBmp != null && !diskBmp.isRecycled && diskBmp.width > 0 && diskBmp.height > 0) {
            return Pair(diskBmp, true)
        }
        return null
    }

    private fun recordCachedTimeKey(uri: Uri, quantizedTimeMs: Long, cacheKey: String) {
        val map = cachedTimeKeyIndex.getOrPut(uri) { ConcurrentHashMap() }
        if (map.size > 600) {
            map.clear()
        }
        map[quantizedTimeMs] = cacheKey
    }

    /**
     * 查询并缓存源视频的 lastModified 时间戳（供缓存键防错图使用）。
     */
    fun resolveLastModified(context: Context, uri: Uri): Long {
        lastModifiedMemo[uri]?.let { return it }
        val queried = runCatching {
            context.contentResolver.query(
                uri,
                arrayOf(MediaStore.MediaColumns.DATE_MODIFIED),
                null,
                null,
                null
            )?.use { cursor ->
                if (cursor.moveToFirst()) {
                    val idx = cursor.getColumnIndex(MediaStore.MediaColumns.DATE_MODIFIED)
                    if (idx >= 0 && !cursor.isNull(idx)) cursor.getLong(idx) else 0L
                } else {
                    0L
                }
            } ?: 0L
        }.getOrDefault(0L)
        lastModifiedMemo[uri] = queried
        return queried
    }

    /**
     * 按 L1 -> L2 磁盘 -> 硬件抽帧 的三级路径加载单个缩略图槽位；
     * 若当前处于拖动预览态（isScrubbingFlow == true），自动挂起等待松手后再解码。
     */
    suspend fun loadThumbnail(
        context: Context,
        sourceUri: Uri,
        fileSize: Long,
        lastModified: Long,
        quantizedTimeMs: Long,
        targetWidth: Int,
        targetHeight: Int,
        isScrubbingFlow: StateFlow<Boolean>
    ): Bitmap? {
        val cacheKey = buildCacheKey(sourceUri, fileSize, lastModified, quantizedTimeMs, targetHeight)
        getFromMemory(cacheKey)?.let { return it }

        val appCtx = context.applicationContext

        // L2 磁盘缓存读取（轻量 IO，不占用硬件视频解码器）
        val diskHit = withContext(Dispatchers.IO) {
            readFromDisk(appCtx, cacheKey)
        }
        if (diskHit != null) {
            memoryCache.put(cacheKey, diskHit)
            recordCachedTimeKey(sourceUri, quantizedTimeMs, cacheKey)
            return diskHit
        }

        val safeTargetW = targetWidth.coerceIn(64, 320)
        val safeTargetH = targetHeight.coerceIn(64, 320)

        // 进入单线程 + Semaphore(1) 抽帧解码通道，拖动预览期间自动挂起让出硬件解码器
        return decodeSemaphore.withPermit {
            withContext(decodeDispatcher) {
                currentCoroutineContext().ensureActive()
                if (isScrubbingFlow.value) {
                    isScrubbingFlow.first { !it }
                }
                currentCoroutineContext().ensureActive()

                // 等待期间可能已被相邻请求解码进缓存，二次检查
                getFromMemory(cacheKey)?.let { return@withContext it }

                val decoded = decodeFrameWithRetriever(
                    context = appCtx,
                    uri = sourceUri,
                    timeMs = quantizedTimeMs,
                    targetWidth = safeTargetW,
                    targetHeight = safeTargetH
                ) ?: return@withContext null

                if (!decoded.isRecycled && decoded.width > 0 && decoded.height > 0) {
                    memoryCache.put(cacheKey, decoded)
                    recordCachedTimeKey(sourceUri, quantizedTimeMs, cacheKey)
                    runCatching { writeToDisk(appCtx, cacheKey, decoded) }
                    if (writeCounter.incrementAndGet() % 20 == 0) {
                        runCatching { trimDiskCacheIfNeeded(appCtx) }
                    }
                    decoded
                } else {
                    null
                }
            }
        }
    }

    private fun decodeFrameWithRetriever(
        context: Context,
        uri: Uri,
        timeMs: Long,
        targetWidth: Int,
        targetHeight: Int
    ): Bitmap? {
        return try {
            val retriever = if (reusableRetriever != null && reusableRetrieverUri == uri) {
                reusableRetriever!!
            } else {
                runCatching { reusableRetriever?.release() }
                reusableRetriever = null
                reusableRetrieverUri = null
                MediaMetadataRetriever().apply {
                    setDataSource(context, uri)
                    reusableRetriever = this
                    reusableRetrieverUri = uri
                }
            }

            val timeUs = timeMs.coerceAtLeast(0L) * 1000L
            val raw = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O_MR1) {
                retriever.getScaledFrameAtTime(
                    timeUs,
                    MediaMetadataRetriever.OPTION_CLOSEST_SYNC,
                    targetWidth,
                    targetHeight
                )
            } else {
                val frame = retriever.getFrameAtTime(timeUs, MediaMetadataRetriever.OPTION_CLOSEST_SYNC)
                if (frame != null && frame.width > 0 && frame.height > 0) {
                    val maxEdge = maxOf(targetWidth, targetHeight).toFloat()
                    val scale = (maxEdge / maxOf(frame.width, frame.height).toFloat()).coerceAtMost(1f)
                    val dstW = (frame.width * scale).toInt().coerceAtLeast(1)
                    val dstH = (frame.height * scale).toInt().coerceAtLeast(1)
                    val scaled = Bitmap.createScaledBitmap(frame, dstW, dstH, true)
                    if (scaled !== frame) runCatching { frame.recycle() }
                    scaled
                } else {
                    null
                }
            }

            if (raw != null &&
                !raw.isRecycled &&
                raw.config != Bitmap.Config.RGB_565 &&
                raw.config != Bitmap.Config.HARDWARE
            ) {
                val compact = runCatching { raw.copy(Bitmap.Config.RGB_565, false) }.getOrNull()
                if (compact != null) {
                    runCatching { raw.recycle() }
                    compact
                } else {
                    raw
                }
            } else {
                raw
            }
        } catch (t: Throwable) {
            CrashLogger.recordNonFatal("ThumbnailDecode", t)
            runCatching { reusableRetriever?.release() }
            reusableRetriever = null
            reusableRetrieverUri = null
            null
        }
    }

    private fun getDiskCacheDir(context: Context): File {
        return File(context.cacheDir, DISK_CACHE_DIR).apply {
            if (!exists()) runCatching { mkdirs() }
        }
    }

    private fun readFromDisk(context: Context, cacheKey: String): Bitmap? {
        val file = File(getDiskCacheDir(context), "$cacheKey.webp")
        if (!file.exists() || file.length() <= 0L) return null
        return runCatching {
            val opts = BitmapFactory.Options().apply {
                inPreferredConfig = Bitmap.Config.RGB_565
            }
            val bmp = BitmapFactory.decodeFile(file.absolutePath, opts)
            if (bmp != null) {
                runCatching { file.setLastModified(System.currentTimeMillis()) }
            }
            bmp
        }.getOrNull()
    }

    @Suppress("DEPRECATION")
    private fun writeToDisk(context: Context, cacheKey: String, bitmap: Bitmap) {
        val dir = getDiskCacheDir(context)
        val target = File(dir, "$cacheKey.webp")
        val tmp = File(dir, "$cacheKey.webp.tmp")
        val format = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            Bitmap.CompressFormat.WEBP_LOSSY
        } else {
            Bitmap.CompressFormat.WEBP
        }
        FileOutputStream(tmp).use { out ->
            bitmap.compress(format, WEBP_QUALITY, out)
            out.flush()
        }
        if (target.exists()) target.delete()
        if (!tmp.renameTo(target)) {
            tmp.delete()
        }
    }

    private fun trimDiskCacheIfNeeded(context: Context) {
        val dir = getDiskCacheDir(context)
        val files = dir.listFiles()?.filter { it.isFile } ?: return
        var totalSize = files.sumOf { it.length() }
        if (totalSize <= DISK_CACHE_MAX_BYTES) return

        // 按最后修改/访问时间升序淘汰最旧缩略图
        val sortedByOldest = files.sortedBy { it.lastModified() }
        for (file in sortedByOldest) {
            if (totalSize <= DISK_CACHE_TARGET_BYTES) break
            val len = file.length()
            if (file.delete()) {
                totalSize -= len
            }
        }
    }

    /**
     * 统计 cacheDir/thumb_cache 缩略图磁盘缓存占用字节数。
     */
    fun calculateDiskCacheBytes(context: Context): Long {
        val dir = File(context.applicationContext.cacheDir, DISK_CACHE_DIR)
        if (!dir.exists() || !dir.isDirectory) return 0L
        return dir.listFiles()?.filter { it.isFile }?.sumOf { runCatching { it.length() }.getOrDefault(0L) } ?: 0L
    }

    /**
     * 清空 L1 缩略图内存缓存与 L2 磁盘缓存（严禁触碰任何外部导出成品视频）。
     */
    suspend fun clearMemoryAndDiskCache(context: Context): Long = withContext(decodeDispatcher) {
        memoryCache.evictAll()
        lastModifiedMemo.clear()
        cachedTimeKeyIndex.clear()
        runCatching { reusableRetriever?.release() }
        reusableRetriever = null
        reusableRetrieverUri = null

        val dir = File(context.applicationContext.cacheDir, DISK_CACHE_DIR)
        if (!dir.exists() || !dir.isDirectory) return@withContext 0L
        var reclaimed = 0L
        dir.listFiles()?.forEach { file ->
            if (file.isFile) {
                val len = runCatching { file.length() }.getOrDefault(0L)
                if (runCatching { file.delete() }.getOrDefault(false)) {
                    reclaimed += len
                }
            }
        }
        reclaimed
    }
}
