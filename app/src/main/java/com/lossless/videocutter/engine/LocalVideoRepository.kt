package com.lossless.videocutter.engine

import android.content.ContentUris
import android.content.Context
import android.graphics.Bitmap
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.os.Build
import android.provider.MediaStore
import android.util.LruCache
import android.util.Size
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

data class LocalVideoItem(
    val id: Long,
    val contentUri: Uri,
    val displayName: String,
    val durationMs: Long,
    val sizeBytes: Long,
    val dateModifiedSec: Long,
    val folderName: String
)

/**
 * 直接在当前 App 进程中通过 MediaStore 查询当前用户沙盒内的本地视频。
 * 按修改时间倒序排列，不拉起跨空间外部选择器。
 */
object LocalVideoRepository {

    // 12MB 内存缩略图缓存（以 KB 为单位），避免本地视频列表上下滑动重复磁盘解码闪烁
    private val thumbnailCache = object : LruCache<Long, Bitmap>(12 * 1024) {
        override fun sizeOf(key: Long, value: Bitmap): Int {
            return (value.allocationByteCount / 1024).coerceAtLeast(1)
        }
    }

    fun getCachedThumbnail(videoId: Long): Bitmap? = thumbnailCache.get(videoId)

    suspend fun queryLocalVideos(context: Context): List<LocalVideoItem> = withContext(Dispatchers.IO) {
        val collection = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            MediaStore.Video.Media.getContentUri(MediaStore.VOLUME_EXTERNAL)
        } else {
            MediaStore.Video.Media.EXTERNAL_CONTENT_URI
        }

        val projection = mutableListOf(
            MediaStore.Video.Media._ID,
            MediaStore.Video.Media.DISPLAY_NAME,
            MediaStore.Video.Media.DURATION,
            MediaStore.Video.Media.SIZE,
            MediaStore.Video.Media.DATE_MODIFIED,
            MediaStore.Video.Media.BUCKET_DISPLAY_NAME
        )

        val selection = "${MediaStore.Video.Media.SIZE} > 0"
        val sortOrder = "${MediaStore.Video.Media.DATE_MODIFIED} DESC"

        val items = mutableListOf<LocalVideoItem>()
        context.contentResolver.query(
            collection,
            projection.toTypedArray(),
            selection,
            null,
            sortOrder
        )?.use { cursor ->
            val idCol = cursor.getColumnIndexOrThrow(MediaStore.Video.Media._ID)
            val nameCol = cursor.getColumnIndexOrThrow(MediaStore.Video.Media.DISPLAY_NAME)
            val durationCol = cursor.getColumnIndexOrThrow(MediaStore.Video.Media.DURATION)
            val sizeCol = cursor.getColumnIndexOrThrow(MediaStore.Video.Media.SIZE)
            val modifiedCol = cursor.getColumnIndexOrThrow(MediaStore.Video.Media.DATE_MODIFIED)
            val bucketCol = cursor.getColumnIndex(MediaStore.Video.Media.BUCKET_DISPLAY_NAME)

            while (cursor.moveToNext()) {
                val id = cursor.getLong(idCol)
                val name = cursor.getString(nameCol)?.takeIf { it.isNotBlank() } ?: "未命名视频.mp4"
                val duration = cursor.getLong(durationCol).coerceAtLeast(0L)
                val size = cursor.getLong(sizeCol).coerceAtLeast(0L)
                val modified = cursor.getLong(modifiedCol).coerceAtLeast(0L)
                val folder = if (bucketCol >= 0) cursor.getString(bucketCol).orEmpty() else ""

                val uri = ContentUris.withAppendedId(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, id)
                items.add(
                    LocalVideoItem(
                        id = id,
                        contentUri = uri,
                        displayName = name,
                        durationMs = duration,
                        sizeBytes = size,
                        dateModifiedSec = modified,
                        folderName = folder
                    )
                )
            }
        }
        items
    }

    suspend fun loadVideoThumbnail(
        context: Context,
        videoId: Long,
        uri: Uri
    ): Bitmap? {
        thumbnailCache.get(videoId)?.let { return it }

        return withContext(Dispatchers.IO) {
            thumbnailCache.get(videoId)?.let { return@withContext it }

            val rawBmp = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                runCatching {
                    context.contentResolver.loadThumbnail(uri, Size(240, 135), null)
                }.getOrNull()
            } else {
                null
            } ?: run {
                val retriever = MediaMetadataRetriever()
                try {
                    retriever.setDataSource(context, uri)
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O_MR1) {
                        retriever.getScaledFrameAtTime(
                            0L,
                            MediaMetadataRetriever.OPTION_CLOSEST_SYNC,
                            240,
                            135
                        )
                    } else {
                        retriever.getFrameAtTime(0L, MediaMetadataRetriever.OPTION_CLOSEST_SYNC)
                    }
                } catch (_: Exception) {
                    null
                } finally {
                    runCatching { retriever.release() }
                }
            }

            val finalBmp = if (rawBmp != null &&
                rawBmp.config != Bitmap.Config.RGB_565 &&
                rawBmp.config != Bitmap.Config.HARDWARE
            ) {
                val compact = rawBmp.copy(Bitmap.Config.RGB_565, false)
                if (compact != null) {
                    rawBmp.recycle()
                    compact
                } else {
                    rawBmp
                }
            } else {
                rawBmp
            }

            if (finalBmp != null) {
                thumbnailCache.put(videoId, finalBmp)
            }
            finalBmp
        }
    }
}
