package com.lossless.videocutter.engine

import android.content.Context
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMetadataRetriever
import android.media.MediaMuxer
import android.net.Uri
import android.os.ParcelFileDescriptor
import com.lossless.videocutter.model.VideoSegment
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import java.io.FileDescriptor
import java.io.IOException
import java.nio.ByteBuffer
import kotlin.math.max
import kotlin.math.roundToLong

/**
 * 纯原生 Android MediaExtractor + MediaMuxer 多视频无损流复制与拼接引擎。
 *
 * 核心原则：
 * 1. 绝不解码、绝不重新编码，直接拷贝原始音视频压缩比特流（Stream Copy）。
 * 2. 支持单视频多段裁剪及多视频跨文件无损合并，严格保持用户在时间轴上的排列顺序。
 * 3. 每段视频起点优先使用 SEEK_TO_PREVIOUS_SYNC 吸附至前置关键帧（I帧）；
 *    同一源视频正序相邻裁剪且间隔小于 1 个 GOP 时，自动切换 SEEK_TO_NEXT_SYNC 防止画面重复回放。
 * 4. 统一维护全局单调递增的 videoOffsetUs 与 audioOffsetUs，确保跨视频多段拼接音画严格同步。
 * 5. 保留原视频方向元数据（KEY_ROTATION -> MediaMuxer.setOrientationHint）。
 */
object LosslessVideoTrimmer {

    private const val DEFAULT_BUFFER_SIZE = 2 * 1024 * 1024 // 2 MB
    private const val MAX_BUFFER_SIZE = 16 * 1024 * 1024    // 16 MB
    private const val DEFAULT_FRAME_DURATION_US = 33_333L   // ~30 fps 兜底帧间隔

    private val SUPPORTED_MP4_VIDEO_MIMES = setOf(
        MediaFormat.MIMETYPE_VIDEO_AVC,       // video/avc (H.264)
        MediaFormat.MIMETYPE_VIDEO_HEVC,      // video/hevc (H.265)
        MediaFormat.MIMETYPE_VIDEO_MPEG4,     // video/mp4v-es
        MediaFormat.MIMETYPE_VIDEO_H263,      // video/3gpp
        "video/av01",                         // AV1 (Android 14+)
        "video/dolby-vision"                  // Dolby Vision
    )

    private val SUPPORTED_MP4_AUDIO_MIMES = setOf(
        MediaFormat.MIMETYPE_AUDIO_AAC,       // audio/mp4a-latm
        MediaFormat.MIMETYPE_AUDIO_AMR_NB,    // audio/3gpp
        MediaFormat.MIMETYPE_AUDIO_AMR_WB     // audio/amr-wb
    )

    private class SourceBundle(
        val uri: Uri,
        val videoPfd: ParcelFileDescriptor,
        val videoExtractor: MediaExtractor,
        val videoTrackIndex: Int,
        val videoFormat: MediaFormat?,
        val audioPfd: ParcelFileDescriptor?,
        val audioExtractor: MediaExtractor?,
        val audioTrackIndex: Int,
        val audioFormat: MediaFormat?,
        val frameDurationUs: Long
    ) {
        fun closeQuietly() {
            runCatching { videoExtractor.release() }
            runCatching { audioExtractor?.release() }
            runCatching { videoPfd.close() }
            runCatching { audioPfd?.close() }
        }
    }

    /**
     * 严格保留用户在时间轴上的片段顺序，仅合并【同一视频源且首尾紧邻相连】的相邻片段。
     */
    fun normalizeSegments(segments: List<VideoSegment>): List<VideoSegment> {
        val valid = segments.filter { it.endUs > it.startUs }
        if (valid.isEmpty()) return emptyList()

        val merged = mutableListOf<VideoSegment>()
        var current = valid.first()
        for (i in 1 until valid.size) {
            val next = valid[i]
            val sameSourceContiguous = next.sourceUri == current.sourceUri &&
                next.startUs >= current.startUs &&
                next.startUs <= current.endUs
            if (sameSourceContiguous) {
                current = current.copy(endUs = max(current.endUs, next.endUs))
            } else {
                merged.add(current)
                current = next
            }
        }
        merged.add(current)
        return merged
    }

    /**
     * 选择主视频轨道（优先时长最长、分辨率最大，避免误选手机相机的封面/缩略图视频轨）。
     */
    internal fun selectPrimaryVideoTrack(extractor: MediaExtractor): Pair<Int, MediaFormat>? {
        var bestIndex = -1
        var bestFormat: MediaFormat? = null
        var bestDuration = -1L
        var bestPixels = -1L

        for (i in 0 until extractor.trackCount) {
            val format = extractor.getTrackFormat(i)
            val mime = format.getString(MediaFormat.KEY_MIME) ?: continue
            if (!mime.startsWith("video/")) continue

            val duration = if (format.containsKey(MediaFormat.KEY_DURATION)) {
                runCatching { format.getLong(MediaFormat.KEY_DURATION) }.getOrDefault(0L)
            } else {
                0L
            }
            val width = if (format.containsKey(MediaFormat.KEY_WIDTH)) {
                runCatching { format.getInteger(MediaFormat.KEY_WIDTH) }.getOrDefault(0)
            } else {
                0
            }
            val height = if (format.containsKey(MediaFormat.KEY_HEIGHT)) {
                runCatching { format.getInteger(MediaFormat.KEY_HEIGHT) }.getOrDefault(0)
            } else {
                0
            }
            val pixels = width.toLong() * height.toLong()

            val isBetter = bestIndex == -1 ||
                duration > bestDuration ||
                (duration == bestDuration && pixels > bestPixels)
            if (isBetter) {
                bestIndex = i
                bestFormat = format
                bestDuration = duration
                bestPixels = pixels
            }
        }
        return if (bestIndex != -1 && bestFormat != null) bestIndex to bestFormat else null
    }

    /**
     * 查找距离 targetMs 最近的视频关键帧（I帧）精确时间戳（微秒）。
     */
    fun findClosestKeyframeUs(context: Context, sourceUri: Uri, targetMs: Long): Long? {
        var pfd: ParcelFileDescriptor? = null
        var extractor: MediaExtractor? = null
        return try {
            pfd = context.contentResolver.openFileDescriptor(sourceUri, "r") ?: return null
            extractor = MediaExtractor().apply { setDataSource(pfd.fileDescriptor) }
            val primary = selectPrimaryVideoTrack(extractor) ?: return null
            extractor.selectTrack(primary.first)
            extractor.seekTo(targetMs.coerceAtLeast(0L) * 1000L, MediaExtractor.SEEK_TO_CLOSEST_SYNC)
            val syncTime = extractor.sampleTime
            if (syncTime >= 0L) syncTime else null
        } catch (_: Exception) {
            null
        } finally {
            runCatching { extractor?.release() }
            runCatching { pfd?.close() }
        }
    }

    /**
     * 按保留片段顺序遍历各视频源，将多个保留片段无损拼接写入同一个 MediaMuxer 输出文件。
     */
    suspend fun trimAndConcat(
        context: Context,
        outputFd: FileDescriptor,
        rawSegments: List<VideoSegment>,
        coverSourceUri: Uri? = null,
        coverKeyframeUs: Long? = null,
        onProgress: (progress: Float, currentSegment: Int, totalSegments: Int) -> Unit
    ) {
        val segments = normalizeSegments(rawSegments)
        if (segments.isEmpty()) {
            throw IllegalArgumentException("没有有效的保留片段可供导出")
        }

        val totalTargetDurationUs = segments.sumOf { it.durationUs }.coerceAtLeast(1L)
        val bundles = LinkedHashMap<Uri, SourceBundle>()
        var muxer: MediaMuxer? = null
        var muxerStarted = false

        try {
            val allUris = buildSet {
                segments.forEach { add(it.sourceUri) }
                if (coverSourceUri != null) add(coverSourceUri)
            }
            for (uri in allUris) {
                bundles[uri] = openSourceBundle(context, uri)
            }

            val firstBundle = bundles[segments.first().sourceUri]
                ?: throw IOException("无法读取首个视频片段的轨道信息")

            val baseVideoFormat = firstBundle.videoFormat
            val baseAudioFormat = bundles.values.firstNotNullOfOrNull { it.audioFormat }

            if (baseVideoFormat == null && baseAudioFormat == null) {
                throw IOException("未在文件中检测到有效的视频或音频轨道")
            }

            // 再次在导出层兜底校验多视频轨道兼容性（使用实际显示裁切分辨率，兼容 1088 宏块对齐高度）
            if (bundles.size > 1 && baseVideoFormat != null) {
                val baseMime = baseVideoFormat.getString(MediaFormat.KEY_MIME)
                val (baseW, baseH) = VideoMetadataReader.extractDisplayResolution(baseVideoFormat)
                for ((_, b) in bundles) {
                    val vf = b.videoFormat ?: throw IllegalArgumentException("部分视频缺少视频轨，无法无损合并")
                    val m = vf.getString(MediaFormat.KEY_MIME)
                    val (w, h) = VideoMetadataReader.extractDisplayResolution(vf)
                    val widthMatch = w == baseW
                    val heightMatch = h == baseH || (kotlin.math.abs(h - baseH) <= 8 && max(h, baseH) % 16 == 0)
                    if (m != baseMime || !widthMatch || !heightMatch) {
                        throw IllegalArgumentException(
                            "存在编码或分辨率不一致的视频片段（基准: $baseMime ${baseW}×${baseH}，当前: $m ${w}×${h}），无法无损合并"
                        )
                    }
                }
            }

            val includeAudioTrack = baseAudioFormat != null &&
                segments.any { seg ->
                    val b = bundles[seg.sourceUri]
                    b?.audioExtractor != null && hasAnyAudioSampleInSegment(b.audioExtractor, seg)
                }

            muxer = MediaMuxer(outputFd, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)

            val dstVideoTrackIndex = baseVideoFormat?.let { muxer.addTrack(it) } ?: -1
            val dstAudioTrackIndex = if (includeAudioTrack) {
                muxer.addTrack(baseAudioFormat!!)
            } else {
                -1
            }

            val rotation = readRotationDegrees(context, firstBundle.uri, baseVideoFormat)
            if (rotation != 0) {
                muxer.setOrientationHint(rotation)
            }

            val maxInitialBuf = bundles.values.maxOf {
                computeInitialBufferSize(it.videoFormat, it.audioFormat)
            }
            var buffer = ByteBuffer.allocateDirect(maxInitialBuf)
            val bufferInfo = MediaCodec.BufferInfo()

            muxer.start()
            muxerStarted = true

            var videoOffsetUs = 0L
            var audioOffsetUs = 0L
            var lastVideoMaxPtsUs = -1L
            var lastAudioPtsUs = -1L
            var prevSourceUri: Uri? = null
            var prevTargetStartUs = -1L
            var prevActualVideoEndUs = -1L
            var completedTargetDurationUs = 0L
            var totalVideoSamplesWritten = 0
            var totalAudioSamplesWritten = 0

            // 0. 若设置了无损封面，前置 1 个原视频关键帧置于 0ms
            if (coverSourceUri != null && coverKeyframeUs != null && dstVideoTrackIndex != -1) {
                val coverBundle = bundles[coverSourceUri]
                if (coverBundle != null && coverBundle.videoTrackIndex != -1) {
                    coverBundle.videoExtractor.seekTo(
                        coverKeyframeUs.coerceAtLeast(0L),
                        MediaExtractor.SEEK_TO_CLOSEST_SYNC
                    )
                    val syncTime = coverBundle.videoExtractor.sampleTime
                    val isSync = (coverBundle.videoExtractor.sampleFlags and MediaExtractor.SAMPLE_FLAG_SYNC) != 0
                    if (syncTime >= 0L && isSync) {
                        val (coverSize, activeBuffer) = readSampleWithResize(coverBundle.videoExtractor, buffer)
                        buffer = activeBuffer
                        if (coverSize > 0) {
                            bufferInfo.offset = 0
                            bufferInfo.size = coverSize
                            bufferInfo.presentationTimeUs = 0L
                            bufferInfo.flags = MediaCodec.BUFFER_FLAG_KEY_FRAME
                            muxer.writeSampleData(dstVideoTrackIndex, buffer, bufferInfo)
                            totalVideoSamplesWritten++
                            lastVideoMaxPtsUs = 0L
                            videoOffsetUs = coverBundle.frameDurationUs
                            audioOffsetUs = coverBundle.frameDurationUs
                        }
                    }
                }
            }

            // 1. 按时间轴顺序依次处理每一段（支持跨视频无缝流复制合并）
            segments.forEachIndexed { index, segment ->
                currentCoroutineContext().ensureActive()

                val bundle = bundles[segment.sourceUri]
                    ?: throw IOException("找不到片段对应的源视频流")
                val segIndex1Based = index + 1
                val targetStartUs = segment.startUs
                val targetEndUs = segment.endUs
                val targetSegDurationUs = (targetEndUs - targetStartUs).coerceAtLeast(1L)

                onProgress(
                    (completedTargetDurationUs.toFloat() / totalTargetDurationUs).coerceIn(0f, 0.99f),
                    segIndex1Based,
                    segments.size
                )

                // 若切换了视频源，或用户调整了同视频片段顺序（非正序相邻裁剪），重置同 GOP 防重锚点
                val isSameSourceChronological = prevSourceUri == segment.sourceUri &&
                    prevTargetStartUs >= 0L &&
                    targetStartUs >= prevTargetStartUs
                if (!isSameSourceChronological) {
                    prevActualVideoEndUs = -1L
                }

                var actualWindowStartUs = targetStartUs
                var actualWindowDurationUs = targetSegDurationUs
                var wroteAnyVideo = false
                var skipSegmentBecauseSameGop = false

                // 拷贝视频轨
                if (bundle.videoTrackIndex != -1 && dstVideoTrackIndex != -1) {
                    val vExtractor = bundle.videoExtractor
                    vExtractor.seekTo(targetStartUs, MediaExtractor.SEEK_TO_PREVIOUS_SYNC)
                    var firstSampleTime = vExtractor.sampleTime

                    if (firstSampleTime >= 0L && prevActualVideoEndUs >= 0L && firstSampleTime < prevActualVideoEndUs) {
                        vExtractor.seekTo(targetStartUs, MediaExtractor.SEEK_TO_NEXT_SYNC)
                        val nextSyncTime = vExtractor.sampleTime
                        if (nextSyncTime in prevActualVideoEndUs until targetEndUs) {
                            firstSampleTime = nextSyncTime
                        } else {
                            skipSegmentBecauseSameGop = true
                        }
                    }

                    if (!skipSegmentBecauseSameGop && firstSampleTime >= 0L) {
                        actualWindowStartUs = firstSampleTime
                        var segMaxSrcVideoPtsUs = actualWindowStartUs
                        var frameCount = 0

                        while (true) {
                            currentCoroutineContext().ensureActive()

                            val sampleTime = vExtractor.sampleTime
                            if (sampleTime < 0L) break

                            if (sampleTime < actualWindowStartUs) {
                                if (!vExtractor.advance()) break
                                continue
                            }

                            if (sampleTime >= targetEndUs && wroteAnyVideo) {
                                break
                            }

                            val (sampleSize, activeBuffer) = readSampleWithResize(vExtractor, buffer)
                            buffer = activeBuffer
                            if (sampleSize < 0) break

                            val newPtsUs = videoOffsetUs + (sampleTime - actualWindowStartUs)
                            bufferInfo.offset = 0
                            bufferInfo.size = sampleSize
                            bufferInfo.presentationTimeUs = newPtsUs
                            bufferInfo.flags = mapSampleFlags(vExtractor.sampleFlags)

                            muxer.writeSampleData(dstVideoTrackIndex, buffer, bufferInfo)
                            wroteAnyVideo = true
                            frameCount++
                            totalVideoSamplesWritten++

                            if (sampleTime > segMaxSrcVideoPtsUs) {
                                segMaxSrcVideoPtsUs = sampleTime
                            }
                            if (newPtsUs > lastVideoMaxPtsUs) {
                                lastVideoMaxPtsUs = newPtsUs
                            }

                            if (frameCount % 30 == 0) {
                                val segProgressUs = (sampleTime - targetStartUs).coerceIn(0L, targetSegDurationUs)
                                val overall = (completedTargetDurationUs + segProgressUs).toFloat() / totalTargetDurationUs
                                onProgress(overall.coerceIn(0f, 0.99f), segIndex1Based, segments.size)
                            }

                            if (!vExtractor.advance()) break
                        }

                        if (wroteAnyVideo) {
                            val inferredFrameStep = if (frameCount > 1) {
                                ((segMaxSrcVideoPtsUs - actualWindowStartUs) / (frameCount - 1))
                                    .coerceIn(8_000L, 100_000L)
                            } else {
                                bundle.frameDurationUs
                            }
                            actualWindowDurationUs = (segMaxSrcVideoPtsUs - actualWindowStartUs) + inferredFrameStep
                            prevActualVideoEndUs = actualWindowStartUs + actualWindowDurationUs
                        }
                    }
                }

                // 拷贝音频轨（严格对齐当前段实际视频窗口，使用全局 audioOffsetUs 保持跨视频音画锁定）
                if (!skipSegmentBecauseSameGop &&
                    dstAudioTrackIndex != -1 &&
                    bundle.audioExtractor != null &&
                    (bundle.videoTrackIndex == -1 || wroteAnyVideo)
                ) {
                    val aExtractor = bundle.audioExtractor
                    val actualWindowEndUs = actualWindowStartUs + actualWindowDurationUs
                    aExtractor.seekTo(actualWindowStartUs, MediaExtractor.SEEK_TO_PREVIOUS_SYNC)

                    var audioSampleCount = 0
                    while (true) {
                        currentCoroutineContext().ensureActive()

                        val sampleTime = aExtractor.sampleTime
                        if (sampleTime < 0L) break

                        if (sampleTime < actualWindowStartUs) {
                            if (!aExtractor.advance()) break
                            continue
                        }

                        if (sampleTime >= actualWindowEndUs) {
                            break
                        }

                        val (sampleSize, activeBuffer) = readSampleWithResize(aExtractor, buffer)
                        buffer = activeBuffer
                        if (sampleSize < 0) break

                        var newAudioPtsUs = audioOffsetUs + (sampleTime - actualWindowStartUs)
                        if (newAudioPtsUs <= lastAudioPtsUs) {
                            newAudioPtsUs = lastAudioPtsUs + 1L
                        }
                        lastAudioPtsUs = newAudioPtsUs

                        bufferInfo.offset = 0
                        bufferInfo.size = sampleSize
                        bufferInfo.presentationTimeUs = newAudioPtsUs
                        bufferInfo.flags = mapSampleFlags(aExtractor.sampleFlags)

                        muxer.writeSampleData(dstAudioTrackIndex, buffer, bufferInfo)
                        audioSampleCount++
                        totalAudioSamplesWritten++

                        if (!aExtractor.advance()) break
                    }

                    if (!wroteAnyVideo && audioSampleCount > 0 && lastAudioPtsUs >= audioOffsetUs) {
                        actualWindowDurationUs = (lastAudioPtsUs - audioOffsetUs) + 21_333L
                    }
                }

                // 推进下一段的全局统一时间轴偏移量（videoOffsetUs 与 audioOffsetUs 同步锁相推进，防止跨视频音画脱节）
                if (wroteAnyVideo || (bundle.videoTrackIndex == -1 && totalAudioSamplesWritten > 0)) {
                    val nextFromVideoDur = videoOffsetUs + actualWindowDurationUs
                    val nextFromVideoMax = if (lastVideoMaxPtsUs >= 0L) {
                        lastVideoMaxPtsUs + bundle.frameDurationUs
                    } else {
                        0L
                    }
                    val nextFromAudioMax = if (lastAudioPtsUs >= 0L) {
                        lastAudioPtsUs + 1L
                    } else {
                        0L
                    }
                    val unifiedNextOffsetUs = max(nextFromVideoDur, max(nextFromVideoMax, nextFromAudioMax))
                    videoOffsetUs = unifiedNextOffsetUs
                    audioOffsetUs = unifiedNextOffsetUs
                    prevSourceUri = segment.sourceUri
                    prevTargetStartUs = targetStartUs
                }

                completedTargetDurationUs += targetSegDurationUs

                onProgress(
                    (completedTargetDurationUs.toFloat() / totalTargetDurationUs).coerceIn(0f, 0.99f),
                    segIndex1Based,
                    segments.size
                )
            }

            if (totalVideoSamplesWritten == 0 && totalAudioSamplesWritten == 0) {
                throw IOException("选定时间范围内未读取到有效音视频帧，请调整片段后重试")
            }

            muxer.stop()
            muxerStarted = false
            onProgress(1f, segments.size, segments.size)
        } finally {
            if (muxer != null) {
                if (muxerStarted) {
                    runCatching { muxer.stop() }
                }
                runCatching { muxer.release() }
            }
            bundles.values.forEach { it.closeQuietly() }
        }
    }

    private fun openSourceBundle(context: Context, uri: Uri): SourceBundle {
        val videoPfd = context.contentResolver.openFileDescriptor(uri, "r")
            ?: throw IOException("无法打开视频文件: $uri")
        var audioPfd: ParcelFileDescriptor? = null
        var videoExtractor: MediaExtractor? = null
        var audioExtractor: MediaExtractor? = null

        try {
            videoExtractor = MediaExtractor().apply {
                setDataSource(videoPfd.fileDescriptor)
            }
            val primaryVideo = selectPrimaryVideoTrack(videoExtractor)
            val vIndex = primaryVideo?.first ?: -1
            val vFormat = primaryVideo?.second

            var aIndex = -1
            var aFormat: MediaFormat? = null
            for (i in 0 until videoExtractor.trackCount) {
                val f = videoExtractor.getTrackFormat(i)
                val mime = f.getString(MediaFormat.KEY_MIME) ?: continue
                if (mime.startsWith("audio/")) {
                    aIndex = i
                    aFormat = f
                    break
                }
            }

            vFormat?.getString(MediaFormat.KEY_MIME)?.let { vMime ->
                if (vMime !in SUPPORTED_MP4_VIDEO_MIMES) {
                    throw IllegalArgumentException(
                        "视频编码格式（$vMime）不支持原生 MP4 无损直拷，请使用 H.264 / H.265 编码的 MP4 视频"
                    )
                }
            }
            aFormat?.getString(MediaFormat.KEY_MIME)?.let { aMime ->
                if (aMime !in SUPPORTED_MP4_AUDIO_MIMES) {
                    throw IllegalArgumentException(
                        "音频编码格式（$aMime）不支持原生 MP4 无损直拷，请使用 AAC 音频编码的 MP4 视频"
                    )
                }
            }

            if (vIndex != -1) {
                videoExtractor.selectTrack(vIndex)
            }
            if (aIndex != -1) {
                audioPfd = context.contentResolver.openFileDescriptor(uri, "r")
                    ?: throw IOException("无法打开音频流: $uri")
                audioExtractor = MediaExtractor().apply {
                    setDataSource(audioPfd.fileDescriptor)
                    selectTrack(aIndex)
                }
            }

            return SourceBundle(
                uri = uri,
                videoPfd = videoPfd,
                videoExtractor = videoExtractor,
                videoTrackIndex = vIndex,
                videoFormat = vFormat,
                audioPfd = audioPfd,
                audioExtractor = audioExtractor,
                audioTrackIndex = aIndex,
                audioFormat = aFormat,
                frameDurationUs = estimateFrameDurationUs(vFormat)
            )
        } catch (t: Throwable) {
            runCatching { videoExtractor?.release() }
            runCatching { audioExtractor?.release() }
            runCatching { videoPfd.close() }
            runCatching { audioPfd?.close() }
            throw t
        }
    }

    private fun hasAnyAudioSampleInSegment(
        audioExtractor: MediaExtractor,
        segment: VideoSegment
    ): Boolean {
        val startUs = segment.startUs
        val endUs = segment.endUs
        audioExtractor.seekTo(startUs, MediaExtractor.SEEK_TO_PREVIOUS_SYNC)
        var probeSteps = 0
        while (probeSteps < 64) {
            val t = audioExtractor.sampleTime
            if (t < 0L || t >= endUs) break
            if (t >= startUs) return true
            if (!audioExtractor.advance()) break
            probeSteps++
        }
        return false
    }

    private fun readSampleWithResize(
        extractor: MediaExtractor,
        currentBuffer: ByteBuffer
    ): Pair<Int, ByteBuffer> {
        var buf = currentBuffer
        while (true) {
            try {
                buf.clear()
                val size = extractor.readSampleData(buf, 0)
                return size to buf
            } catch (e: IllegalArgumentException) {
                val nextCapacity = buf.capacity() * 2
                if (nextCapacity > MAX_BUFFER_SIZE) {
                    throw IOException("单帧数据过大，超过 16MB 缓冲区上限", e)
                }
                buf = ByteBuffer.allocateDirect(nextCapacity)
            }
        }
    }

    private fun mapSampleFlags(extractorFlags: Int): Int {
        var muxerFlags = 0
        if ((extractorFlags and MediaExtractor.SAMPLE_FLAG_SYNC) != 0) {
            muxerFlags = muxerFlags or MediaCodec.BUFFER_FLAG_KEY_FRAME
        }
        if ((extractorFlags and MediaExtractor.SAMPLE_FLAG_PARTIAL_FRAME) != 0) {
            muxerFlags = muxerFlags or MediaCodec.BUFFER_FLAG_PARTIAL_FRAME
        }
        return muxerFlags
    }

    private fun getIntSafe(format: MediaFormat, key: String, defaultVal: Int = 0): Int {
        return if (format.containsKey(key)) {
            runCatching { format.getInteger(key) }.getOrDefault(defaultVal)
        } else {
            defaultVal
        }
    }

    private fun computeInitialBufferSize(videoFormat: MediaFormat?, audioFormat: MediaFormat?): Int {
        val videoMax = videoFormat?.let {
            if (it.containsKey(MediaFormat.KEY_MAX_INPUT_SIZE)) it.getInteger(MediaFormat.KEY_MAX_INPUT_SIZE) else 0
        } ?: 0
        val audioMax = audioFormat?.let {
            if (it.containsKey(MediaFormat.KEY_MAX_INPUT_SIZE)) it.getInteger(MediaFormat.KEY_MAX_INPUT_SIZE) else 0
        } ?: 0
        return max(DEFAULT_BUFFER_SIZE, max(videoMax, audioMax)).coerceAtMost(MAX_BUFFER_SIZE)
    }

    private fun estimateFrameDurationUs(videoFormat: MediaFormat?): Long {
        if (videoFormat == null || !videoFormat.containsKey(MediaFormat.KEY_FRAME_RATE)) {
            return DEFAULT_FRAME_DURATION_US
        }
        val fps = runCatching { videoFormat.getFloat(MediaFormat.KEY_FRAME_RATE) }
            .getOrElse {
                runCatching { videoFormat.getInteger(MediaFormat.KEY_FRAME_RATE).toFloat() }
                    .getOrDefault(30f)
            }
        return if (fps > 1f) {
            (1_000_000.0 / fps).roundToLong().coerceIn(8_000L, 100_000L)
        } else {
            DEFAULT_FRAME_DURATION_US
        }
    }

    private fun readRotationDegrees(
        context: Context,
        sourceUri: Uri,
        videoFormat: MediaFormat?
    ): Int {
        if (videoFormat != null && videoFormat.containsKey(MediaFormat.KEY_ROTATION)) {
            val rot = runCatching { videoFormat.getInteger(MediaFormat.KEY_ROTATION) }.getOrDefault(0)
            if (rot in setOf(0, 90, 180, 270)) return rot
        }
        val retriever = MediaMetadataRetriever()
        return try {
            retriever.setDataSource(context, sourceUri)
            val rot = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_ROTATION)
                ?.toIntOrNull() ?: 0
            if (rot in setOf(0, 90, 180, 270)) rot else 0
        } catch (_: Exception) {
            0
        } finally {
            runCatching { retriever.release() }
        }
    }
}
