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
 * 纯原生 Android MediaExtractor + MediaMuxer 无损视频流复制引擎。
 *
 * 核心原则：
 * 1. 绝不解码、绝不重新编码，直接拷贝原始音视频压缩比特流（Stream Copy）。
 * 2. 支持多段保留片段拼接，自动丢弃中间未选中区域；自动避开多视频轨中的缩略图/封面轨。
 * 3. 每段视频起点优先使用 SEEK_TO_PREVIOUS_SYNC 吸附至前置关键帧（I帧），防止切点花屏/黑屏；
 *    若相邻两段间隔小于 1 个 GOP 导致前置关键帧回退重叠上一段，则自动改用 SEEK_TO_NEXT_SYNC 防止重复回放。
 * 4. 音频严格对齐到该段实际视频关键帧起止时间窗口 [actualStartUs, actualEndUs]，
 *    并通过统一累加时间轴偏移量 timelineOffsetUs 重置每帧 presentationTimeUs，确保多段拼接音画同步。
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

    /**
     * 对用户标记的片段按开始时间排序并自动合并重叠/相连片段，避免导出重复帧或时间戳冲突。
     */
    fun normalizeSegments(segments: List<VideoSegment>): List<VideoSegment> {
        val valid = segments
            .filter { it.endMs > it.startMs }
            .sortedBy { it.startMs }
        if (valid.isEmpty()) return emptyList()

        val merged = mutableListOf<VideoSegment>()
        var current = valid.first()
        for (i in 1 until valid.size) {
            val next = valid[i]
            if (next.startMs <= current.endMs) {
                current = current.copy(endMs = max(current.endMs, next.endMs))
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
     * 查找距离 targetMs 最近的视频关键帧（I帧）精确时间戳（微秒），用于无损封面吸附与所见即所得预览。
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
     * 将 sourceUri 中的多个保留片段无损拼接写入 outputFd。
     * 若指定 coverKeyframeUs，则在时间轴 0ms 处纯流复制插入 1 帧原视频关键帧作为相册封面（零重编码、零 SPS/PPS 冲突）。
     */
    suspend fun trimAndConcat(
        context: Context,
        sourceUri: Uri,
        outputFd: FileDescriptor,
        rawSegments: List<VideoSegment>,
        coverKeyframeUs: Long? = null,
        onProgress: (progress: Float, currentSegment: Int, totalSegments: Int) -> Unit
    ) {
        val segments = normalizeSegments(rawSegments)
        if (segments.isEmpty()) {
            throw IllegalArgumentException("没有有效的保留片段可供导出")
        }

        val totalTargetDurationUs = segments.sumOf { (it.endMs - it.startMs) * 1000L }.coerceAtLeast(1L)

        var videoPfd: ParcelFileDescriptor? = null
        var audioPfd: ParcelFileDescriptor? = null
        var videoExtractor: MediaExtractor? = null
        var audioExtractor: MediaExtractor? = null
        var muxer: MediaMuxer? = null
        var muxerStarted = false

        try {
            videoPfd = context.contentResolver.openFileDescriptor(sourceUri, "r")
                ?: throw IOException("无法打开原视频文件")
            videoExtractor = MediaExtractor().apply {
                setDataSource(videoPfd.fileDescriptor)
            }

            val primaryVideo = selectPrimaryVideoTrack(videoExtractor)
            val srcVideoTrackIndex = primaryVideo?.first ?: -1
            val videoFormat = primaryVideo?.second

            var srcAudioTrackIndex = -1
            var audioFormat: MediaFormat? = null
            for (i in 0 until videoExtractor.trackCount) {
                val format = videoExtractor.getTrackFormat(i)
                val mime = format.getString(MediaFormat.KEY_MIME) ?: continue
                if (mime.startsWith("audio/")) {
                    srcAudioTrackIndex = i
                    audioFormat = format
                    break
                }
            }

            if (srcVideoTrackIndex == -1 && srcAudioTrackIndex == -1) {
                throw IOException("未在文件中检测到有效的视频或音频轨道")
            }

            // 校验音视频编码是否为 Android 原生 MP4 MediaMuxer 支持的格式
            videoFormat?.getString(MediaFormat.KEY_MIME)?.let { vMime ->
                if (vMime !in SUPPORTED_MP4_VIDEO_MIMES) {
                    throw IllegalArgumentException(
                        "当前视频编码格式（$vMime）不支持原生 MP4 无损直拷，请选择 H.264 / H.265 编码的 MP4 视频"
                    )
                }
            }
            audioFormat?.getString(MediaFormat.KEY_MIME)?.let { aMime ->
                if (aMime !in SUPPORTED_MP4_AUDIO_MIMES) {
                    throw IllegalArgumentException(
                        "当前音频编码格式（$aMime）不支持原生 MP4 无损直拷，请选择 AAC 音频编码的 MP4 视频"
                    )
                }
            }

            if (srcAudioTrackIndex != -1) {
                audioPfd = context.contentResolver.openFileDescriptor(sourceUri, "r")
                    ?: throw IOException("无法打开原视频音频流")
                audioExtractor = MediaExtractor().apply {
                    setDataSource(audioPfd.fileDescriptor)
                    selectTrack(srcAudioTrackIndex)
                }
            }

            // 探测选区范围内是否确实存在音频样本，避免添加空音轨导致 MediaMuxer.stop() 崩溃
            val includeAudioTrack = srcAudioTrackIndex != -1 &&
                audioFormat != null &&
                audioExtractor != null &&
                hasAnyAudioSampleInSegments(audioExtractor, segments)

            muxer = MediaMuxer(outputFd, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)

            val dstVideoTrackIndex = videoFormat?.let { muxer.addTrack(it) } ?: -1
            val dstAudioTrackIndex = if (includeAudioTrack && audioFormat != null) {
                muxer.addTrack(audioFormat)
            } else {
                -1
            }

            // 保留原视频方向元数据
            val rotation = readRotationDegrees(context, sourceUri, videoFormat)
            if (rotation != 0) {
                muxer.setOrientationHint(rotation)
            }

            val videoFrameDurationUs = estimateFrameDurationUs(videoFormat)
            var buffer = ByteBuffer.allocateDirect(computeInitialBufferSize(videoFormat, audioFormat))
            val bufferInfo = MediaCodec.BufferInfo()

            muxer.start()
            muxerStarted = true

            if (srcVideoTrackIndex != -1) {
                videoExtractor.selectTrack(srcVideoTrackIndex)
            }

            var timelineOffsetUs = 0L
            var prevActualVideoEndUs = -1L
            var lastVideoMaxPtsUs = -1L
            var lastAudioPtsUs = -1L
            var completedTargetDurationUs = 0L
            var totalVideoSamplesWritten = 0
            var totalAudioSamplesWritten = 0

            // 0. 若用户设置了自定义封面，纯流复制 1 个原视频关键帧置于 0ms（确保系统相册 100% 识别该帧为封面）
            if (coverKeyframeUs != null && srcVideoTrackIndex != -1 && dstVideoTrackIndex != -1) {
                videoExtractor.seekTo(coverKeyframeUs.coerceAtLeast(0L), MediaExtractor.SEEK_TO_CLOSEST_SYNC)
                val syncTime = videoExtractor.sampleTime
                val isSync = (videoExtractor.sampleFlags and MediaExtractor.SAMPLE_FLAG_SYNC) != 0
                if (syncTime >= 0L && isSync) {
                    val (coverSize, activeBuffer) = readSampleWithResize(videoExtractor, buffer)
                    buffer = activeBuffer
                    if (coverSize > 0) {
                        bufferInfo.offset = 0
                        bufferInfo.size = coverSize
                        bufferInfo.presentationTimeUs = 0L
                        bufferInfo.flags = MediaCodec.BUFFER_FLAG_KEY_FRAME
                        muxer.writeSampleData(dstVideoTrackIndex, buffer, bufferInfo)
                        totalVideoSamplesWritten++
                        lastVideoMaxPtsUs = 0L
                        timelineOffsetUs = videoFrameDurationUs
                    }
                }
            }

            segments.forEachIndexed { index, segment ->
                currentCoroutineContext().ensureActive()

                val segIndex1Based = index + 1
                val targetStartUs = segment.startMs * 1000L
                val targetEndUs = segment.endMs * 1000L
                val targetSegDurationUs = (targetEndUs - targetStartUs).coerceAtLeast(1L)

                onProgress(
                    (completedTargetDurationUs.toFloat() / totalTargetDurationUs).coerceIn(0f, 0.99f),
                    segIndex1Based,
                    segments.size
                )

                var actualWindowStartUs = targetStartUs
                var actualWindowDurationUs = targetSegDurationUs
                var wroteAnyVideo = false
                var skipSegmentBecauseSameGop = false

                // 1. 拷贝视频轨道原始比特流
                if (srcVideoTrackIndex != -1 && dstVideoTrackIndex != -1) {
                    videoExtractor.seekTo(targetStartUs, MediaExtractor.SEEK_TO_PREVIOUS_SYNC)
                    var firstSampleTime = videoExtractor.sampleTime

                    // 防重复回放：若相邻剪辑间隔小于 1 个 GOP，导致前置关键帧回退到了上一段已写入的范围内，
                    // 则改用 SEEK_TO_NEXT_SYNC 吸附至本段内下一个关键帧
                    if (firstSampleTime >= 0L && prevActualVideoEndUs >= 0L && firstSampleTime < prevActualVideoEndUs) {
                        videoExtractor.seekTo(targetStartUs, MediaExtractor.SEEK_TO_NEXT_SYNC)
                        val nextSyncTime = videoExtractor.sampleTime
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

                            val sampleTime = videoExtractor.sampleTime
                            if (sampleTime < 0L) break

                            // 跳过开放 GOP 中早于起始关键帧的孤立 B 帧，避免花屏或负偏移
                            if (sampleTime < actualWindowStartUs) {
                                if (!videoExtractor.advance()) break
                                continue
                            }

                            // 达到片段终点后停止（至少保证写入 1 帧）
                            if (sampleTime >= targetEndUs && wroteAnyVideo) {
                                break
                            }

                            val (sampleSize, activeBuffer) = readSampleWithResize(videoExtractor, buffer)
                            buffer = activeBuffer
                            if (sampleSize < 0) break

                            val newPtsUs = timelineOffsetUs + (sampleTime - actualWindowStartUs)
                            bufferInfo.offset = 0
                            bufferInfo.size = sampleSize
                            bufferInfo.presentationTimeUs = newPtsUs
                            bufferInfo.flags = mapSampleFlags(videoExtractor.sampleFlags)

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

                            if (!videoExtractor.advance()) break
                        }

                        if (wroteAnyVideo) {
                            val inferredFrameStep = if (frameCount > 1) {
                                ((segMaxSrcVideoPtsUs - actualWindowStartUs) / (frameCount - 1))
                                    .coerceIn(8_000L, 100_000L)
                            } else {
                                videoFrameDurationUs
                            }
                            actualWindowDurationUs = (segMaxSrcVideoPtsUs - actualWindowStartUs) + inferredFrameStep
                            prevActualVideoEndUs = actualWindowStartUs + actualWindowDurationUs
                        }
                    }
                }

                // 2. 拷贝音频轨道原始比特流（严格对齐到视频实际关键帧窗口 [actualWindowStartUs, actualWindowEndUs]）
                if (!skipSegmentBecauseSameGop &&
                    dstAudioTrackIndex != -1 &&
                    audioExtractor != null &&
                    (srcVideoTrackIndex == -1 || wroteAnyVideo)
                ) {
                    val actualWindowEndUs = actualWindowStartUs + actualWindowDurationUs
                    audioExtractor.seekTo(actualWindowStartUs, MediaExtractor.SEEK_TO_PREVIOUS_SYNC)

                    var audioSampleCount = 0
                    while (true) {
                        currentCoroutineContext().ensureActive()

                        val sampleTime = audioExtractor.sampleTime
                        if (sampleTime < 0L) break

                        if (sampleTime < actualWindowStartUs) {
                            if (!audioExtractor.advance()) break
                            continue
                        }

                        if (sampleTime >= actualWindowEndUs) {
                            break
                        }

                        val (sampleSize, activeBuffer) = readSampleWithResize(audioExtractor, buffer)
                        buffer = activeBuffer
                        if (sampleSize < 0) break

                        var newAudioPtsUs = timelineOffsetUs + (sampleTime - actualWindowStartUs)
                        if (newAudioPtsUs <= lastAudioPtsUs) {
                            newAudioPtsUs = lastAudioPtsUs + 1L
                        }
                        lastAudioPtsUs = newAudioPtsUs

                        bufferInfo.offset = 0
                        bufferInfo.size = sampleSize
                        bufferInfo.presentationTimeUs = newAudioPtsUs
                        bufferInfo.flags = mapSampleFlags(audioExtractor.sampleFlags)

                        muxer.writeSampleData(dstAudioTrackIndex, buffer, bufferInfo)
                        audioSampleCount++
                        totalAudioSamplesWritten++

                        if (!audioExtractor.advance()) break
                    }

                    // 纯音频文件兜底
                    if (!wroteAnyVideo && audioSampleCount > 0 && lastAudioPtsUs >= timelineOffsetUs) {
                        actualWindowDurationUs = (lastAudioPtsUs - timelineOffsetUs) + 21_333L
                    }
                }

                // 3. 推进下一段的统一时间轴起点，确保多段拼接严格单调递增且音画锁定
                if (wroteAnyVideo || (srcVideoTrackIndex == -1 && totalAudioSamplesWritten > 0)) {
                    val nextOffsetFromDuration = timelineOffsetUs + actualWindowDurationUs
                    val nextOffsetFromVideo = if (lastVideoMaxPtsUs >= 0L) {
                        lastVideoMaxPtsUs + videoFrameDurationUs
                    } else {
                        0L
                    }
                    val nextOffsetFromAudio = if (lastAudioPtsUs >= 0L) {
                        lastAudioPtsUs + 1L
                    } else {
                        0L
                    }
                    timelineOffsetUs = max(nextOffsetFromDuration, max(nextOffsetFromVideo, nextOffsetFromAudio))
                }

                completedTargetDurationUs += targetSegDurationUs

                onProgress(
                    (completedTargetDurationUs.toFloat() / totalTargetDurationUs).coerceIn(0f, 0.99f),
                    segIndex1Based,
                    segments.size
                )
            }

            if (totalVideoSamplesWritten == 0 && totalAudioSamplesWritten == 0) {
                throw IOException("选定时间范围内未读取到有效音视频帧，请调整片段起止位置后重试")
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
            runCatching { videoExtractor?.release() }
            runCatching { audioExtractor?.release() }
            runCatching { videoPfd?.close() }
            runCatching { audioPfd?.close() }
        }
    }

    /**
     * 快速探测选区时间窗内是否至少存在 1 个音频样本，避免添加 0 样本音轨导致 MediaMuxer.stop() 异常。
     */
    private fun hasAnyAudioSampleInSegments(
        audioExtractor: MediaExtractor,
        segments: List<VideoSegment>
    ): Boolean {
        for (segment in segments) {
            val startUs = segment.startMs * 1000L
            val endUs = segment.endMs * 1000L
            audioExtractor.seekTo(startUs, MediaExtractor.SEEK_TO_PREVIOUS_SYNC)
            var probeSteps = 0
            while (probeSteps < 64) {
                val t = audioExtractor.sampleTime
                if (t < 0L || t >= endUs) break
                if (t >= startUs) return true
                if (!audioExtractor.advance()) break
                probeSteps++
            }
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
