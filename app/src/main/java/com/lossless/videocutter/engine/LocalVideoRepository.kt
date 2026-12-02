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
import com.lossless.videocutter.util.AppPreferences
import com.lossless.videocutter.util.CrashLogger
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
    val isMainUserZeroStorage: Boolean,
    val isAppExportedVideo: Boolean
)

data class LocalVideoQueryResult(
    val videos: List<LocalVideoItem>,
    val filteredOutCount: Int,
    val isRunningInSecondarySpace: Boolean
)

/**
 * 本机可作为 MediaStore.Video 直接写入目标的相册条目（仅限 Movies/ 或 DCIM/）。
 */
data class WritableVideoAlbum(
    val albumName: String,
    val displayLabel: String,
    val relativePath: String,
    val videoCount: Int,
    val coverVideoId: Long,
    val coverUri: Uri
)

/**
 * 直接在当前 App 进程中通过 MediaStore 查询本地视频。
 * - 不限制 SIZE > 0（避免刚导出尚未异步写完 SIZE 列的新视频被误过滤，SIZE==0 时自动使用 statSize 兜底）。
 * - 确保本应用导出至 Movies/无损剪辑/ 的视频绝不会被跨空间路径剔除逻辑误伤。
 */
object LocalVideoRepository {

    private const val MAIN_USER_ZERO_PREFIX = "/storage/emulated/0/"
    const val APP_EXPORT_FOLDER_NAME = MediaStoreExporter.OUTPUT_SUBFOLDER

    @Volatile
    private var lastThumbErrMs: Long = 0L

    private val thumbnailCache = object : LruCache<Long, Bitmap>(12 * 1024) {
        override fun sizeOf(key: Long, value: Bitmap): Int {
            return (value.allocationByteCount / 1024).coerceAtLeast(1)
        }
    }

    fun getCachedThumbnail(videoId: Long): Bitmap? {
        val bmp = thumbnailCache.get(videoId)
        return if (bmp != null && !bmp.isRecycled && bmp.width > 0 && bmp.height > 0) bmp else null
    }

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
                add(MediaStore.Video.Media.OWNER_PACKAGE_NAME)
                add(MediaStore.Video.Media.IS_PENDING)
            }
        }

        // 取消过于严格的 SIZE > 0 条件，允许 SIZE 为 NULL 或 >= 0 的已落盘新视频立即展示
        val selection = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            "(${MediaStore.Video.Media.IS_PENDING} IS NULL OR ${MediaStore.Video.Media.IS_PENDING} = 0)"
        } else {
            null
        }
        val sortOrder = "${MediaStore.Video.Media.DATE_MODIFIED} DESC, ${MediaStore.Video.Media._ID} DESC"

        val allItems = mutableListOf<LocalVideoItem>()
        runCatching {
            context.contentResolver.query(
                collection,
                projection.toTypedArray(),
                selection,
                null,
                sortOrder
            )?.use { cursor ->
                val idCol = cursor.getColumnIndex(MediaStore.Video.Media._ID)
                if (idCol < 0) return@use
                val nameCol = cursor.getColumnIndex(MediaStore.Video.Media.DISPLAY_NAME)
                val durationCol = cursor.getColumnIndex(MediaStore.Video.Media.DURATION)
                val sizeCol = cursor.getColumnIndex(MediaStore.Video.Media.SIZE)
                val modifiedCol = cursor.getColumnIndex(MediaStore.Video.Media.DATE_MODIFIED)
                val bucketCol = cursor.getColumnIndex(MediaStore.Video.Media.BUCKET_DISPLAY_NAME)
                val dataCol = cursor.getColumnIndex(MediaStore.Video.Media.DATA)
                val volumeCol = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    cursor.getColumnIndex(MediaStore.Video.Media.VOLUME_NAME)
                } else -1
                val relPathCol = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    cursor.getColumnIndex(MediaStore.Video.Media.RELATIVE_PATH)
                } else -1
                val ownerPkgCol = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    cursor.getColumnIndex(MediaStore.Video.Media.OWNER_PACKAGE_NAME)
                } else -1

                while (cursor.moveToNext()) {
                    if (cursor.isNull(idCol)) continue
                    val id = cursor.getLong(idCol)
                    val name = if (nameCol >= 0 && !cursor.isNull(nameCol)) {
                        cursor.getString(nameCol)?.takeIf { it.isNotBlank() } ?: "未命名视频.mp4"
                    } else {
                        "未命名视频.mp4"
                    }
                    val duration = if (durationCol >= 0 && !cursor.isNull(durationCol)) {
                        cursor.getLong(durationCol).coerceAtLeast(0L)
                    } else 0L
                    var size = if (sizeCol >= 0 && !cursor.isNull(sizeCol)) {
                        cursor.getLong(sizeCol).coerceAtLeast(0L)
                    } else 0L
                    val modified = if (modifiedCol >= 0 && !cursor.isNull(modifiedCol)) {
                        cursor.getLong(modifiedCol).coerceAtLeast(0L)
                    } else 0L
                    val dataPath = if (dataCol >= 0 && !cursor.isNull(dataCol)) cursor.getString(dataCol).orEmpty() else ""
                    val rawRelPath = if (relPathCol >= 0 && !cursor.isNull(relPathCol)) cursor.getString(relPathCol).orEmpty() else ""
                    val ownerPkg = if (ownerPkgCol >= 0 && !cursor.isNull(ownerPkgCol)) cursor.getString(ownerPkgCol).orEmpty() else ""

                    val relPath = rawRelPath.trim('/').ifEmpty {
                        dataPath.substringBeforeLast('/', "").substringAfterLast("/0/", "").trim('/')
                    }
                    val folder = (if (bucketCol >= 0 && !cursor.isNull(bucketCol)) cursor.getString(bucketCol).orEmpty() else "")
                        .ifBlank { relPath.substringAfterLast('/').ifBlank { "默认目录" } }
                    val folderKey = if (relPath.isNotBlank()) "$folder|$relPath" else folder
                    val volumeName = if (volumeCol >= 0 && !cursor.isNull(volumeCol)) cursor.getString(volumeCol).orEmpty() else ""

                    val itemCollection = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q && volumeName.isNotBlank()) {
                        runCatching { MediaStore.Video.Media.getContentUri(volumeName) }
                            .getOrDefault(MediaStore.Video.Media.EXTERNAL_CONTENT_URI)
                    } else {
                        MediaStore.Video.Media.EXTERNAL_CONTENT_URI
                    }
                    val uri = ContentUris.withAppendedId(itemCollection, id)

                    // 若刚写入的条目 MediaStore 尚未异步填充 SIZE 列，使用底层文件描述符 statSize 兜底读取
                    if (size <= 0L) {
                        size = runCatching {
                            context.contentResolver.openFileDescriptor(uri, "r")?.use { it.statSize } ?: 0L
                        }.getOrDefault(0L).coerceAtLeast(0L)
                    }

                    val isAppExported = folder == APP_EXPORT_FOLDER_NAME ||
                        relPath.contains(APP_EXPORT_FOLDER_NAME) ||
                        dataPath.contains("/$APP_EXPORT_FOLDER_NAME/") ||
                        (ownerPkg.isNotBlank() && ownerPkg == context.packageName)

                    val isUserZeroPath = dataPath.startsWith(MAIN_USER_ZERO_PREFIX, ignoreCase = true)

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
                            isMainUserZeroStorage = isUserZeroPath,
                            isAppExportedVideo = isAppExported
                        )
                    )
                }
            }
        }.onFailure { t ->
            CrashLogger.recordNonFatal("LocalVideoQuery", t)
        }

        val nonUserZeroItems = allItems.filter { !it.isMainUserZeroStorage && !it.isAppExportedVideo }
        val hasIsolatedStorageItems = nonUserZeroItems.isNotEmpty()
        val isIsolatedEnvironment = isSecondaryUser || hasIsolatedStorageItems

        return@withContext if (excludeMainSystemWhenIsolated && isIsolatedEnvironment) {
            // 始终放行本应用导出到 Movies/无损剪辑/ 的视频，绝不误判剔除
            val kept = allItems.filter { item ->
                item.isAppExportedVideo ||
                    (isSecondaryUser && currentExternalRoot != MAIN_USER_ZERO_PREFIX &&
                        item.dataPath.startsWith(currentExternalRoot, ignoreCase = true)) ||
                    !item.isMainUserZeroStorage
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
                            180,
                            102
                        )
                    } else {
                        val full = retriever.getFrameAtTime(0L, MediaMetadataRetriever.OPTION_CLOSEST_SYNC)
                        if (full != null) {
                            val scaled = Bitmap.createScaledBitmap(full, 180, 102, true)
                            if (scaled !== full) runCatching { full.recycle() }
                            scaled
                        } else {
                            null
                        }
                    }
                } catch (t: Throwable) {
                    val now = System.currentTimeMillis()
                    if (now - lastThumbErrMs > 10_000L) {
                        lastThumbErrMs = now
                        CrashLogger.recordNonFatal("LocalVideoThumb", t)
                    }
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

    /**
     * 扫描本机系统中真实存在且允许 MediaStore.Video 直接写入的视频相册（仅限 Movies/ 与 DCIM/），
     * 按 BUCKET_DISPLAY_NAME 与规范化 RELATIVE_PATH 去重聚合，包含封面缩略图与视频数量。
     */
    @Suppress("DEPRECATION")
    suspend fun queryWritableVideoAlbums(context: Context): List<WritableVideoAlbum> = withContext(Dispatchers.IO) {
        val collection = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            MediaStore.Video.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
        } else {
            MediaStore.Video.Media.EXTERNAL_CONTENT_URI
        }

        val projection = mutableListOf(
            MediaStore.Video.Media._ID,
            MediaStore.Video.Media.BUCKET_DISPLAY_NAME,
            MediaStore.Video.Media.DATA
        ).apply {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                add(MediaStore.Video.Media.RELATIVE_PATH)
                add(MediaStore.Video.Media.IS_PENDING)
            }
        }

        val selection = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            "(${MediaStore.Video.Media.IS_PENDING} IS NULL OR ${MediaStore.Video.Media.IS_PENDING} = 0)"
        } else {
            null
        }
        val sortOrder = "${MediaStore.Video.Media.DATE_MODIFIED} DESC, ${MediaStore.Video.Media._ID} DESC"

        data class MutableAlbumAcc(
            val albumName: String,
            val relativePath: String,
            var count: Int,
            val coverVideoId: Long,
            val coverUri: Uri
        )

        val albumsByPathKey = LinkedHashMap<String, MutableAlbumAcc>()

        runCatching {
            context.contentResolver.query(
                collection,
                projection.toTypedArray(),
                selection,
                null,
                sortOrder
            )?.use { cursor ->
                val idCol = cursor.getColumnIndex(MediaStore.Video.Media._ID)
                if (idCol < 0) return@use
                val bucketCol = cursor.getColumnIndex(MediaStore.Video.Media.BUCKET_DISPLAY_NAME)
                val dataCol = cursor.getColumnIndex(MediaStore.Video.Media.DATA)
                val relPathCol = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    cursor.getColumnIndex(MediaStore.Video.Media.RELATIVE_PATH)
                } else -1

                while (cursor.moveToNext()) {
                    if (cursor.isNull(idCol)) continue
                    val id = cursor.getLong(idCol)
                    val rawRelPath = if (relPathCol >= 0 && !cursor.isNull(relPathCol)) {
                        cursor.getString(relPathCol).orEmpty()
                    } else {
                        ""
                    }
                    val dataPath = if (dataCol >= 0 && !cursor.isNull(dataCol)) {
                        cursor.getString(dataCol).orEmpty()
                    } else {
                        ""
                    }
                    val bucketName = if (bucketCol >= 0 && !cursor.isNull(bucketCol)) {
                        cursor.getString(bucketCol).orEmpty().trim()
                    } else {
                        ""
                    }

                    val candidateRelPath = rawRelPath.ifBlank {
                        extractPublicRelativeDirFromDataPath(dataPath)
                    }
                    val normalizedPath = AppPreferences.normalizeWritableRelativePath(candidateRelPath)
                        ?: continue

                    val key = normalizedPath.lowercase()
                    val existing = albumsByPathKey[key]
                    if (existing != null) {
                        existing.count += 1
                    } else {
                        val fallbackName = normalizedPath.trim('/').substringAfterLast('/').ifBlank {
                            normalizedPath.trim('/')
                        }
                        val resolvedAlbumName = bucketName.ifBlank { fallbackName }
                        val coverUri = ContentUris.withAppendedId(collection, id)
                        albumsByPathKey[key] = MutableAlbumAcc(
                            albumName = resolvedAlbumName,
                            relativePath = normalizedPath,
                            count = 1,
                            coverVideoId = id,
                            coverUri = coverUri
                        )
                    }
                }
            }
        }.onFailure { t ->
            CrashLogger.recordNonFatal("QueryWritableAlbums", t)
        }

        val defaultPathKey = AppPreferences.DEFAULT_EXPORT_ALBUM_REL_PATH.lowercase()
        albumsByPathKey.values
            .map { acc ->
                WritableVideoAlbum(
                    albumName = acc.albumName,
                    displayLabel = AppPreferences.formatRelativePathAsDisplayName(acc.relativePath),
                    relativePath = acc.relativePath,
                    videoCount = acc.count,
                    coverVideoId = acc.coverVideoId,
                    coverUri = acc.coverUri
                )
            }
            .sortedWith(
                compareByDescending<WritableVideoAlbum> { it.relativePath.lowercase() == defaultPathKey }
                    .thenByDescending { it.videoCount }
                    .thenBy { it.albumName.lowercase() }
            )
    }

    private fun extractPublicRelativeDirFromDataPath(dataPath: String): String {
        if (dataPath.isBlank()) return ""
        val normalized = dataPath.replace('\\', '/')
        val parent = normalized.substringBeforeLast('/', "")
        val moviesMarker = "/${Environment.DIRECTORY_MOVIES}"
        val dcimMarker = "/${Environment.DIRECTORY_DCIM}"
        val moviesIdx = parent.indexOf(moviesMarker, ignoreCase = true)
        if (moviesIdx >= 0) {
            return parent.substring(moviesIdx + 1)
        }
        val dcimIdx = parent.indexOf(dcimMarker, ignoreCase = true)
        if (dcimIdx >= 0) {
            return parent.substring(dcimIdx + 1)
        }
        return ""
    }
}
