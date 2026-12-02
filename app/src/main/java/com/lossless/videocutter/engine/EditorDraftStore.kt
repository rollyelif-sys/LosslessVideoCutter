package com.lossless.videocutter.engine

import android.content.Context
import android.net.Uri
import com.lossless.videocutter.model.NormalizedCropRect
import com.lossless.videocutter.model.VideoInfo
import com.lossless.videocutter.model.VideoSegment
import com.lossless.videocutter.util.CrashLogger
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/**
 * 校验通过的可恢复草稿快照。
 */
data class ValidatedEditorDraft(
    val sources: List<VideoInfo>,
    val segments: List<VideoSegment>,
    val coverSourceUri: Uri?,
    val coverKeyframeUs: Long?,
    val editedPositionMs: Long,
    val savedAtMs: Long,
    val droppedMissingCount: Int,
    val cropRect: NormalizedCropRect? = null
)

/**
 * 轻量级本地剪辑草稿持久化（使用 Android 内置 org.json，零额外依赖）：
 * - 存储于 `context.filesDir/editor_draft.json`；
 * - 写入采用先写 `.tmp` 再原子替换，防止进程被杀导致 JSON 半截损坏；
 * - 冷启动读取时通过 ContentResolver 校验每个源 Uri 是否仍可读，自动剔除已被外部删除的失效条目。
 */
object EditorDraftStore {

    private const val DRAFT_FILE_NAME = "editor_draft.json"
    private const val DRAFT_TMP_NAME = "editor_draft.json.tmp"

    suspend fun saveDraft(
        context: Context,
        segments: List<VideoSegment>,
        coverSourceUri: Uri?,
        coverKeyframeUs: Long?,
        editedPositionMs: Long,
        cropRect: NormalizedCropRect? = null
    ) = withContext(Dispatchers.IO) {
        if (segments.isEmpty()) {
            clearDraftSync(context)
            return@withContext
        }

        val root = JSONObject().apply {
            put("version", 1)
            put("savedAtMs", System.currentTimeMillis())
            put("editedPositionMs", editedPositionMs.coerceAtLeast(0L))
            if (coverSourceUri != null && coverKeyframeUs != null) {
                put("coverSourceUri", coverSourceUri.toString())
                put("coverKeyframeUs", coverKeyframeUs)
            }
            if (cropRect != null && !cropRect.isFullFrame) {
                put(
                    "cropRect",
                    JSONObject().apply {
                        put("left", cropRect.left.toDouble())
                        put("top", cropRect.top.toDouble())
                        put("right", cropRect.right.toDouble())
                        put("bottom", cropRect.bottom.toDouble())
                    }
                )
            }
            val segArray = JSONArray()
            segments.forEach { seg ->
                segArray.put(
                    JSONObject().apply {
                        put("sourceUri", seg.sourceUri.toString())
                        put("sourceName", seg.sourceName)
                        put("startUs", seg.startUs)
                        put("endUs", seg.endUs)
                        put("sourceDurationUs", seg.sourceDurationUs)
                        put("sourceSizeBytes", seg.sourceSizeBytes)
                        if (seg.exactStartUs != null) put("exactStartUs", seg.exactStartUs)
                        if (seg.exactEndUs != null) put("exactEndUs", seg.exactEndUs)
                    }
                )
            }
            put("segments", segArray)
        }

        runCatching {
            val tmpFile = File(context.filesDir, DRAFT_TMP_NAME)
            val targetFile = File(context.filesDir, DRAFT_FILE_NAME)
            tmpFile.writeText(root.toString(), Charsets.UTF_8)
            if (targetFile.exists()) {
                targetFile.delete()
            }
            if (!tmpFile.renameTo(targetFile)) {
                targetFile.writeText(root.toString(), Charsets.UTF_8)
                tmpFile.delete()
            }
        }
    }

    suspend fun clearDraft(context: Context) = withContext(Dispatchers.IO) {
        clearDraftSync(context)
    }

    fun clearDraftSync(context: Context) {
        runCatching {
            val targetFile = File(context.filesDir, DRAFT_FILE_NAME)
            if (targetFile.exists()) targetFile.delete()
            val tmpFile = File(context.filesDir, DRAFT_TMP_NAME)
            if (tmpFile.exists()) tmpFile.delete()
        }
    }

    suspend fun loadAndValidateDraft(
        context: Context,
        nextSegmentId: () -> Long
    ): ValidatedEditorDraft? = withContext(Dispatchers.IO) {
        try {
            val draftFile = File(context.filesDir, DRAFT_FILE_NAME)
            if (!draftFile.exists() || draftFile.length() <= 0L) return@withContext null

            val root = runCatching {
                JSONObject(draftFile.readText(Charsets.UTF_8))
            }.getOrNull() ?: run {
                clearDraftSync(context)
                return@withContext null
            }

            val segArray = root.optJSONArray("segments") ?: run {
                clearDraftSync(context)
                return@withContext null
            }

            val savedAtMs = root.optLong("savedAtMs", System.currentTimeMillis())
            val savedEditedPosMs = root.optLong("editedPositionMs", 0L).coerceAtLeast(0L)
            val rawCoverUriStr = root.optString("coverSourceUri", "").takeIf { it.isNotBlank() }
            val rawCoverKeyframeUs = if (root.has("coverKeyframeUs")) root.optLong("coverKeyframeUs", -1L) else -1L

            val validatedSourceMap = LinkedHashMap<Uri, VideoInfo>()
            val failedUris = HashSet<Uri>()
            val validSegments = mutableListOf<VideoSegment>()
            var droppedCount = 0

            for (i in 0 until segArray.length()) {
                val obj = segArray.optJSONObject(i) ?: continue
                val uriStr = obj.optString("sourceUri", "").trim()
                if (uriStr.isEmpty()) {
                    droppedCount++
                    continue
                }
                val uri = runCatching { Uri.parse(uriStr) }.getOrNull()
                if (uri == null) {
                    droppedCount++
                    continue
                }
                if (uri in failedUris) {
                    droppedCount++
                    continue
                }

                val info = validatedSourceMap[uri] ?: run {
                    val readable = isUriReadable(context, uri)
                    val readInfo = if (readable) {
                        runCatching { VideoMetadataReader.read(context, uri) }.getOrNull()
                    } else {
                        null
                    }
                    if (readInfo != null && readInfo.durationMs > 0L) {
                        validatedSourceMap[uri] = readInfo
                        readInfo
                    } else {
                        failedUris.add(uri)
                        null
                    }
                }

                if (info == null) {
                    droppedCount++
                    continue
                }

                val durUs = (info.durationMs * 1000L).coerceAtLeast(1L)
                val startUs = obj.optLong("startUs", 0L).coerceIn(0L, durUs)
                val endUs = obj.optLong("endUs", durUs).coerceIn(0L, durUs)
                val exactStartUs = if (obj.has("exactStartUs")) {
                    obj.optLong("exactStartUs", -1L).takeIf { it >= 0L }?.coerceIn(0L, durUs)
                } else null
                val exactEndUs = if (obj.has("exactEndUs")) {
                    obj.optLong("exactEndUs", -1L).takeIf { it >= 0L }?.coerceIn(0L, durUs)
                } else null
                if (endUs - startUs < 50_000L) {
                    droppedCount++
                    continue
                }

                validSegments.add(
                    VideoSegment(
                        id = nextSegmentId(),
                        sourceUri = uri,
                        sourceName = info.displayName,
                        startUs = startUs,
                        endUs = endUs,
                        sourceDurationUs = durUs,
                        sourceSizeBytes = info.fileSizeBytes,
                        exactStartUs = exactStartUs,
                        exactEndUs = exactEndUs
                    )
                )
            }

            if (validSegments.isEmpty()) {
                clearDraftSync(context)
                return@withContext null
            }

            val activeUris = validSegments.map { it.sourceUri }.toSet()
            val parsedCoverUri = rawCoverUriStr?.let { runCatching { Uri.parse(it) }.getOrNull() }?.takeIf { it in activeUris }
            val validCoverUs = if (parsedCoverUri != null && rawCoverKeyframeUs >= 0L) rawCoverKeyframeUs else null

            val savedCropRect = root.optJSONObject("cropRect")?.let { cObj ->
                val l = cObj.optDouble("left", 0.0).toFloat()
                val t = cObj.optDouble("top", 0.0).toFloat()
                val r = cObj.optDouble("right", 1.0).toFloat()
                val b = cObj.optDouble("bottom", 1.0).toFloat()
                if (l.isFinite() && t.isFinite() && r.isFinite() && b.isFinite() && r > l + 0.05f && b > t + 0.05f) {
                    NormalizedCropRect(l, t, r, b).sanitized().takeUnless { it.isFullFrame }
                } else {
                    null
                }
            }

            val totalDurMs = validSegments.sumOf { it.durationMs }.coerceAtLeast(0L)
            ValidatedEditorDraft(
                sources = validatedSourceMap.values.filter { it.uri in activeUris },
                segments = validSegments,
                coverSourceUri = parsedCoverUri,
                coverKeyframeUs = validCoverUs,
                editedPositionMs = savedEditedPosMs.coerceIn(0L, totalDurMs),
                savedAtMs = savedAtMs,
                droppedMissingCount = droppedCount,
                cropRect = savedCropRect
            )
        } catch (ce: CancellationException) {
            throw ce
        } catch (t: Throwable) {
            CrashLogger.recordNonFatal("DraftLoad", t)
            clearDraftSync(context)
            null
        }
    }

    private fun isUriReadable(context: Context, uri: Uri): Boolean {
        return runCatching {
            context.contentResolver.openAssetFileDescriptor(uri, "r")?.use { true } ?: false
        }.getOrDefault(false)
    }
}
