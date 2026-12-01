package com.lossless.videocutter.engine

import android.content.ContentUris
import android.content.Context
import android.graphics.Bitmap
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.os.Process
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
    val folderName: String,
    val relativePath: String,
    val folderKey: String,
    val dataPath: String,
    val isMainUserZeroStorage: Boolean
)

data class LocalVideoQueryResult(
    val videos: List<LocalVideoItem>,
    val filteredOutCount: Int,
    val isRunningInSecondarySpace: Boolean
)

/**
 * 直接在当前 App 进程中通过 MediaStore 查询本地视频。
 * 当检测到应用运行在独立子空间（userId != 0，如 OriginOS 原子隐私系统 u666/u999）或挂载了非主存储路径时，
 * 自动剔除来自主系统（/storage/emulated/0/）的跨空间视频，仅保留当前独立空间内的视频。
 */
object LocalVideoRepository {

    private const val MAIN_USER_ZERO_PREFIX = "/storage/emulated/0/"

    // 12MB 内存缩略图缓存（以 KB 为单位），避免本地视频列表上下滑动重复磁盘解码闪烁
    private val thumbnailCache = object : LruCache<Long, Bitmap>(12 * 1024) {
        override fun sizeOf(key: Long, value: Bitmap): Int {
            return (value.allocationByteCount / 1024).coerceAtLeast(1)
        }
    }

    fun getCachedThumbnail(videoId: Long): Bitmap? = thumbnailCache.get(videoId)

    @Suppress("DEPRECATION")
    suspend fun queryLocalVideos(
        context: Context,
        excludeMainSystemWhenIsolated: Boolean = true
    ): LocalVideoQueryResult = withContext(Dispatchers.IO) {
        val myUserId = Process.myUid() / 100_000
        val currentExternalRoot = runCatching {
            Environment.getExternalStorageDirectory().absolutePath.trimEnd('/') + "/"
        }.getOrDefault(MAIN_USER_ZERO_PREFIX)

        val isSecondaryUser = myUserId != 0 ||
            (currentExternalRoot.isNotBlank() && !currentExternalRoot.equals(MAIN_USER_ZERO_PREFIX, ignoreCase = true))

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
            MediaStore.Video.Media.BUCKET_DISPLAY_NAME,
            MediaStore.Video.Media.DATA
        ).apply {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                add(MediaStore.Video.Media.VOLUME_NAME)
                add(MediaStore.Video.Media.RELATIVE_PATH)
            }
        }

        val selection = "${MediaStore.Video.Media.SIZE} > 0"
        val sortOrder = "${MediaStore.Video.Media.DATE_MODIFIED} DESC"

        val allItems = mutableListOf<LocalVideoItem>()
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
            val dataCol = cursor.getColumnIndex(MediaStore.Video.Media.DATA)
            val volumeCol = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                cursor.getColumnIndex(MediaStore.Video.Media.VOLUME_NAME)
            } else {
                -1
            }
            val relPathCol = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                cursor.getColumnIndex(MediaStore.Video.Media.RELATIVE_PATH)
            } else {
                -1
            }

            while (cursor.moveToNext()) {
                val id = cursor.getLong(idCol)
                val name = cursor.getString(nameCol)?.takeIf { it.isNotBlank() } ?: "未命名视频.mp4"
                val duration = cursor.getLong(durationCol).coerceAtLeast(0L)
                val size = cursor.getLong(sizeCol).coerceAtLeast(0L)
                val modified = cursor.getLong(modifiedCol).coerceAtLeast(0L)
                val dataPath = if (dataCol >= 0) cursor.getString(dataCol).orEmpty() else ""
                val rawRelPath = if (relPathCol >= 0) cursor.getString(relPathCol).orEmpty() else ""
                val relPath = rawRelPath.trim('/').ifEmpty {
                    dataPath.substringBeforeLast('/', "").substringAfterLast("/0/", "").trim('/')
                }
                val folder = (if (bucketCol >= 0) cursor.getString(bucketCol).orEmpty() else "")
                    .ifBlank { relPath.substringAfterLast('/').ifBlank { "默认目录" } }
                val folderKey = if (relPath.isNotBlank()) "$folder|$relPath" else folder
                val volumeName = if (volumeCol >= 0) cursor.getString(volumeCol).orEmpty() else ""

                val isUserZeroPath = dataPath.startsWith(MAIN_USER_ZERO_PREFIX, ignoreCase = true)

                val itemCollection = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q && volumeName.isNotBlank()) {
                    MediaStore.Video.Media.getContentUri(volumeName)
                } else {
                    MediaStore.Video.Media.EXTERNAL_CONTENT_URI
                }
                val uri = ContentUris.withAppendedId(itemCollection, id)

                allItems.add(
                    LocalVideoItem(
                        id = id,
                        contentUri = uri,
                        displayName = name,
                        durationMs = duration,
                        sizeBytes = size,
                        dateModifiedSec = modified,
                        folderName = folder,
                        relativePath = relPath,
                        folderKey = folderKey,
                        dataPath = dataPath,
                        isMainUserZeroStorage = isUserZeroPath
                    )
                )
            }
        }

        val nonUserZeroItems = allItems.filter { !it.isMainUserZeroStorage }
        val hasIsolatedStorageItems = nonUserZeroItems.isNotEmpty()
        val isIsolatedEnvironment = isSecondaryUser || hasIsolatedStorageItems

        return@withContext if (excludeMainSystemWhenIsolated && isIsolatedEnvironment) {
            // 当前处于子空间（如 u666/u999）或存在非 /storage/emulated/0/ 的独立空间视频：
            // 直接剔除主系统 /storage/emulated/0/ 下的全部视频
            val kept = if (isSecondaryUser && currentExternalRoot != MAIN_USER_ZERO_PREFIX) {
                allItems.filter { item ->
                    item.dataPath.startsWith(currentExternalRoot, ignoreCase = true) || !item.isMainUserZeroStorage
                }
            } else {
                nonUserZeroItems
            }
            LocalVideoQueryResult(
                videos = kept,
                filteredOutCount = (allItems.size - kept.size).coerceAtLeast(0),
                isRunningInSecondarySpace = true
            )
        } else {
            LocalVideoQueryResult(
                videos = allItems,
                filteredOutCount = 0,
                isRunningInSecondarySpace = isIsolatedEnvironment
            )
        }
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
