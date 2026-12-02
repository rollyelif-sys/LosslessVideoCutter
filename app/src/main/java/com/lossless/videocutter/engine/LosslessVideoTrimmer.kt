package com.lossless.videocutter.engine

import android.content.Context
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMetadataRetriever
import android.media.MediaMuxer
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.os.Process
import android.os.SystemClock
import com.lossless.videocutter.model.VideoSegment
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import java.io.FileDescriptor
import java.io.IOException
import java.nio.ByteBuffer
import kotlin.math.max
import kotlin.math.roundToLong

/**
 * 高性能纯原生 MediaExtractor + MediaMuxer 无损视频流复制引擎：
 * 1. 单 MediaExtractor 同时选中视频轨与音频轨，一遍交错读取写入，省去双倍文件读取与寻道开销。
 * 2. 源视频句柄按需懒加载、切换源时立即关闭上一个句柄，极低内存占用支持大批量视频合并。
 * 3. 支持直写内部 cacheDir 文件路径或 FileDescriptor。
 * 4. 后台线程降级为 THREAD_PRIORITY_BACKGROUND，每 64 帧检查协程取消，进度回调按 200ms 节流，前台边剪边导零卡顿。
 */
object LosslessVideoTrimmer {

    private const val DEFAULT_BUFFER_SIZE = 2 * 1024 * 1024 // 2 MB
    private const val MAX_BUFFER_SIZE = 16 * 1024 * 1024    // 16 MB
    private const val DEFAULT_FRAME_DURATION_US = 33_333L   // ~30 fps 兜底帧间隔
    private const val PROGRESS_THROTTLE_MS = 200L           // 进度回调最小间隔 200ms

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
     * 单个当前活动源视频句柄（单 MediaExtractor 承载音视频交错读取，用完即关）。
     */
    private class ActiveSourceHandle(
        val uri: Uri,
        val pfd: ParcelFileDescriptor,
        val extractor: MediaExtractor,
        val videoTrackIndex: Int,
        val videoFormat: MediaFormat?,
        val audioTrackIndex: Int,
        val audioFormat: MediaFormat?,
        val frameDurationUs: Long
    ) {
        fun unselectAllTracks() {
            if (videoTrackIndex != -1) runCatching { extractor.unselectTrack(videoTrackIndex) }
            if (audioTrackIndex != -1) runCatching { extractor.unselectTrack(audioTrackIndex) }
        }

        fun closeQuietly() {
            runCatching { extractor.release() }
            runCatching { pfd.close() }
        }
    }

    private data class ProbedMuxConfig(
        val baseVideoFormat: MediaFormat?,
        val baseVideoMime: String?,
        val baseWidth: Int,
        val baseHeight: Int,
        val baseAudioFormat: MediaFormat?,
        val includeAudioTrack: Boolean,
        val rotationDegrees: Int,
        val initialBufferSize: Int
    )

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
            val width = getIntSafe(format, MediaFormat.KEY_WIDTH)
            val height = getIntSafe(format, MediaFormat.KEY_HEIGHT)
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
     * 按保留片段顺序无损拼接写入目标文件（outputPath 与 outputFd 二选一传入）。
     */
    suspend fun trimAndConcat(
        context: Context,
        outputPath: String? = null,
        outputFd: FileDescriptor? = null,
        rawSegments: List<VideoSegment>,
        coverSourceUri: Uri? = null,
        coverKeyframeUs: Long? = null,
        muteAudio: Boolean = false,
        extraRotationDegrees: Int = 0,
        onProgress: (progress: Float, currentSegment: Int, totalSegments: Int) -> Unit
    ) {
        require(outputPath != null || outputFd != null) { "必须提供 outputPath 或 outputFd" }

        val segments = normalizeSegments(rawSegments)
        if (segments.isEmpty()) {
            throw IllegalArgumentException("没有有效的保留片段可供导出")
        }

        val prevThreadPriority = Process.getThreadPriority(Process.myTid())
        runCatching { Process.setThreadPriority(Process.THREAD_PRIORITY_BACKGROUND) }

        val totalTargetDurationUs = segments.sumOf { it.durationUs }.coerceAtLeast(1L)
        var activeHandle: ActiveSourceHandle? = null
        var muxer: MediaMuxer? = null
        var muxerStarted = false

        try {
            currentCoroutineContext().ensureActive()
            onProgress(0f, 1, segments.size)

            // 1. 轻量级串行探测首段格式与音轨存在性（每次仅打开 1 个文件并立即关闭，不占句柄）
            val muxConfig = probeMuxConfiguration(context, segments)

            muxer = if (outputPath != null) {
                MediaMuxer(outputPath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
            } else {
                MediaMuxer(outputFd!!, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
            }

            val dstVideoTrackIndex = muxConfig.baseVideoFormat?.let { muxer.addTrack(it) } ?: -1
            val dstAudioTrackIndex = if (!muteAudio && muxConfig.includeAudioTrack && muxConfig.baseAudioFormat != null) {
                muxer.addTrack(muxConfig.baseAudioFormat)
            } else {
                -1
            }

            val finalRotation = ((muxConfig.rotationDegrees + extraRotationDegrees) % 360 + 360) % 360
            if (finalRotation != 0) {
                muxer.setOrientationHint(finalRotation)
            }

            var buffer = ByteBuffer.allocateDirect(muxConfig.initialBufferSize)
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
            var lastProgressEmitClockMs = SystemClock.elapsedRealtime()
            var packetCheckCounter = 0

            fun getOrSwitchHandle(targetUri: Uri): ActiveSourceHandle {
                val current = activeHandle
                if (current != null && current.uri == targetUri) {
                    current.unselectAllTracks()
                    return current
                }
                current?.closeQuietly()
                val opened = openSingleExtractorHandle(context, targetUri)
                if (muxConfig.baseVideoFormat != null) {
                    val candVf = opened.videoFormat
                        ?: run {
                            opened.closeQuietly()
                            throw IllegalArgumentException("部分视频缺少视频轨，无法无损合并")
                        }
                    val m = candVf.getString(MediaFormat.KEY_MIME)
                    val (w, h) = VideoMetadataReader.extractDisplayResolution(candVf)
                    val widthMatch = w == muxConfig.baseWidth
                    val heightMatch = h == muxConfig.baseHeight ||
                        (kotlin.math.abs(h - muxConfig.baseHeight) <= 8 && max(h, muxConfig.baseHeight) % 16 == 0)
                    if (m != muxConfig.baseVideoMime || !widthMatch || !heightMatch) {
                        opened.closeQuietly()
                        throw IllegalArgumentException(
                            "存在编码或分辨率不一致的视频片段（基准: ${muxConfig.baseVideoMime} ${muxConfig.baseWidth}×${muxConfig.baseHeight}，当前: $m ${w}×${h}），无法无损合并"
                        )
                    }
                }
                activeHandle = opened
                return opened
            }

            // 2. 若设置了无损封面，前置 1 个原视频关键帧置于 0ms（若封面与首段同源，直接复用句柄不重开）
            if (coverSourceUri != null && coverKeyframeUs != null && dstVideoTrackIndex != -1) {
                val coverHandle = getOrSwitchHandle(coverSourceUri)
                if (coverHandle.videoTrackIndex != -1) {
                    coverHandle.extractor.selectTrack(coverHandle.videoTrackIndex)
                    coverHandle.extractor.seekTo(
                        coverKeyframeUs.coerceAtLeast(0L),
                        MediaExtractor.SEEK_TO_CLOSEST_SYNC
                    )
                    val syncTime = coverHandle.extractor.sampleTime
                    val isSync = (coverHandle.extractor.sampleFlags and MediaExtractor.SAMPLE_FLAG_SYNC) != 0
                    if (syncTime >= 0L && isSync) {
                        val (coverSize, activeBuf) = readSampleWithResize(coverHandle.extractor, buffer)
                        buffer = activeBuf
                        if (coverSize > 0) {
                            bufferInfo.offset = 0
                            bufferInfo.size = coverSize
                            bufferInfo.presentationTimeUs = 0L
                            bufferInfo.flags = MediaCodec.BUFFER_FLAG_KEY_FRAME
                            muxer.writeSampleData(dstVideoTrackIndex, buffer, bufferInfo)
                            totalVideoSamplesWritten++
                            lastVideoMaxPtsUs = 0L
                            videoOffsetUs = coverHandle.frameDurationUs
                            audioOffsetUs = coverHandle.frameDurationUs
                        }
                    }
                    coverHandle.unselectAllTracks()
                }
            }

            // 3. 按片段顺序单句柄懒加载、单 MediaExtractor 音视频一遍交错拷贝
            segments.forEachIndexed { index, segment ->
                currentCoroutineContext().ensureActive()

                val handle = getOrSwitchHandle(segment.sourceUri)
                val extractor = handle.extractor
                val vTrack = handle.videoTrackIndex
                val aTrack = if (dstAudioTrackIndex != -1) handle.audioTrackIndex else -1

                val segIndex1Based = index + 1
                val targetStartUs = segment.resolvedStartUs
                val targetEndUs = segment.resolvedEndUs
                // 若非微秒精确切点（由毫秒换算而来），起点加 +1.5ms 容差避免 0.x ms 舍入误差倒退至上一关键帧；
                // 若为精确微秒切点，加 +500us 稳定命中该 I 帧本身
                val seekStartUs = if (segment.exactStartUs != null) {
                    (targetStartUs + 500L).coerceAtMost((targetEndUs - 1L).coerceAtLeast(targetStartUs))
                } else {
                    (targetStartUs + 1_500L).coerceAtMost((targetEndUs - 1L).coerceAtLeast(targetStartUs))
                }
                val targetSegDurationUs = (targetEndUs - targetStartUs).coerceAtLeast(1L)

                val isSameSourceChronological = prevSourceUri == segment.sourceUri &&
                    prevTargetStartUs >= 0L &&
                    targetStartUs >= prevTargetStartUs
                if (!isSameSourceChronological) {
                    prevActualVideoEndUs = -1L
                }

                var actualWindowStartUs = targetStartUs
                var actualWindowDurationUs = targetSegDurationUs
                var actualWindowEndUs = Long.MAX_VALUE
                var wroteAnyVideo = false
                var skipSegmentBecauseSameGop = false

                if (vTrack != -1 && dstVideoTrackIndex != -1) {
                    // 先仅选中视频轨做关键帧精准定位（带 +1.5ms/+0.5ms 容差防 0.x ms 误差倒退至上一关键帧）
                    extractor.selectTrack(vTrack)
                    extractor.seekTo(seekStartUs, MediaExtractor.SEEK_TO_PREVIOUS_SYNC)
                    var firstVideoTime = extractor.sampleTime

                    if (firstVideoTime >= 0L && prevActualVideoEndUs >= 0L && firstVideoTime < prevActualVideoEndUs) {
                        extractor.seekTo(targetStartUs, MediaExtractor.SEEK_TO_NEXT_SYNC)
                        val nextSyncTime = extractor.sampleTime
                        if (nextSyncTime in prevActualVideoEndUs until targetEndUs) {
                            firstVideoTime = nextSyncTime
                        } else {
                            skipSegmentBecauseSameGop = true
                        }
                    }

                    if (firstVideoTime < 0L) {
                        skipSegmentBecauseSameGop = true
                    } else if (!skipSegmentBecauseSameGop) {
                        actualWindowStartUs = firstVideoTime
                        // 若包含音轨，同时选中音轨并重新 seek 到该精确视频关键帧起点，实现一遍交错读取
                        if (aTrack != -1) {
                            extractor.selectTrack(aTrack)
                            extractor.seekTo(actualWindowStartUs, MediaExtractor.SEEK_TO_PREVIOUS_SYNC)
                        }
                    }
                } else if (aTrack != -1 && dstAudioTrackIndex != -1) {
                    // 纯音频兜底
                    extractor.selectTrack(aTrack)
                    extractor.seekTo(targetStartUs, MediaExtractor.SEEK_TO_PREVIOUS_SYNC)
                    actualWindowStartUs = targetStartUs
                    actualWindowEndUs = targetEndUs
                } else {
                    skipSegmentBecauseSameGop = true
                }

                if (!skipSegmentBecauseSameGop) {
                    var videoDone = (vTrack == -1 || dstVideoTrackIndex == -1)
                    var firstVideoSyncSeen = videoDone
                    var wroteAnyAudio = false
                    var segMaxSrcVideoPtsUs = actualWindowStartUs
                    var videoFrameCount = 0
                    var audioSampleCount = 0

                    while (true) {
                        if ((++packetCheckCounter and 63) == 0) {
                            currentCoroutineContext().ensureActive()
                        }

                        val sampleTrack = extractor.sampleTrackIndex
                        if (sampleTrack < 0) break

                        val sampleTime = extractor.sampleTime
                        if (sampleTime < 0L) break

                        if (sampleTrack == vTrack && !videoDone) {
                            if (!firstVideoSyncSeen) {
                                val isSync = (extractor.sampleFlags and MediaExtractor.SAMPLE_FLAG_SYNC) != 0
                                if (!isSync || sampleTime < actualWindowStartUs) {
                                    if (!extractor.advance()) break
                                    continue
                                }
                                firstVideoSyncSeen = true
                                if (!wroteAnyAudio) {
                                    actualWindowStartUs = sampleTime
                                }
                                segMaxSrcVideoPtsUs = sampleTime
                            }

                            // 跳过开放 GOP 中早于起始关键帧的孤立 B 帧
                            if (sampleTime < actualWindowStartUs) {
                                if (!extractor.advance()) break
                                continue
                            }

                            // 视频轨到达片段终点 -> 结算实际视频窗口结束时间，立即取消选中视频轨，仅留音频轨补齐尾部
                            if (sampleTime >= targetEndUs && wroteAnyVideo) {
                                val inferredStep = if (videoFrameCount > 1) {
                                    ((segMaxSrcVideoPtsUs - actualWindowStartUs) / (videoFrameCount - 1))
                                        .coerceIn(8_000L, 100_000L)
                                } else {
                                    handle.frameDurationUs
                                }
                                actualWindowDurationUs = (segMaxSrcVideoPtsUs - actualWindowStartUs) + inferredStep
                                actualWindowEndUs = actualWindowStartUs + actualWindowDurationUs
                                prevActualVideoEndUs = actualWindowEndUs
                                extractor.unselectTrack(vTrack)
                                videoDone = true
                                if (aTrack == -1 || dstAudioTrackIndex == -1) {
                                    break
                                }
                                // 注意：unselectTrack 后当前游标已自动指向剩余音轨样本，无需调用 advance()
                                continue
                            }

                            val (sampleSize, activeBuf) = readSampleWithResize(extractor, buffer)
                            buffer = activeBuf
                            if (sampleSize < 0) break

                            val newPtsUs = videoOffsetUs + (sampleTime - actualWindowStartUs)
                            bufferInfo.offset = 0
                            bufferInfo.size = sampleSize
                            bufferInfo.presentationTimeUs = newPtsUs
                            bufferInfo.flags = mapSampleFlags(extractor.sampleFlags)

                            muxer.writeSampleData(dstVideoTrackIndex, buffer, bufferInfo)
                            wroteAnyVideo = true
                            videoFrameCount++
                            totalVideoSamplesWritten++

                            if (sampleTime > segMaxSrcVideoPtsUs) {
                                segMaxSrcVideoPtsUs = sampleTime
                            }
                            if (newPtsUs > lastVideoMaxPtsUs) {
                                lastVideoMaxPtsUs = newPtsUs
                            }

                            val nowMs = SystemClock.elapsedRealtime()
                            if (nowMs - lastProgressEmitClockMs >= PROGRESS_THROTTLE_MS) {
                                lastProgressEmitClockMs = nowMs
                                val segProgressUs = (sampleTime - targetStartUs).coerceIn(0L, targetSegDurationUs)
                                val overall = (completedTargetDurationUs + segProgressUs).toFloat() / totalTargetDurationUs
                                onProgress(overall.coerceIn(0f, 0.99f), segIndex1Based, segments.size)
                            }

                            if (!extractor.advance()) break
                        } else if (sampleTrack == aTrack && dstAudioTrackIndex != -1) {
                            // 跳过早于实际视频起始关键帧的音频包，保证起点音画严格对齐
                            if (sampleTime < actualWindowStartUs) {
                                if (!extractor.advance()) break
                                continue
                            }

                            // 若视频尚未因到达 targetEndUs 而主动结束，但视频已在文件末尾自然 EOF（音频时间戳明显超出最后视频帧）
                            if (!videoDone && wroteAnyVideo && sampleTime > segMaxSrcVideoPtsUs + 1_500_000L) {
                                val inferredStep = if (videoFrameCount > 1) {
                                    ((segMaxSrcVideoPtsUs - actualWindowStartUs) / (videoFrameCount - 1))
                                        .coerceIn(8_000L, 100_000L)
                                } else {
                                    handle.frameDurationUs
                                }
                                actualWindowDurationUs = (segMaxSrcVideoPtsUs - actualWindowStartUs) + inferredStep
                                actualWindowEndUs = actualWindowStartUs + actualWindowDurationUs
                                prevActualVideoEndUs = actualWindowEndUs
                                extractor.unselectTrack(vTrack)
                                videoDone = true
                            }

                            if (videoDone && sampleTime >= actualWindowEndUs) {
                                break
                            }
                            // 防止异常非交错文件中在视频尚未读完时写入超出 targetEndUs 太多的尾部音频
                            if (!videoDone && sampleTime >= targetEndUs + 250_000L) {
                                // 若遇到极端非交错容器（音频全排在视频前），临时取消音轨先读完视频再回补音轨
                                extractor.unselectTrack(aTrack)
                                continue
                            }

                            val (sampleSize, activeBuf) = readSampleWithResize(extractor, buffer)
                            buffer = activeBuf
                            if (sampleSize < 0) break

                            var newAudioPtsUs = audioOffsetUs + (sampleTime - actualWindowStartUs)
                            if (newAudioPtsUs <= lastAudioPtsUs) {
                                newAudioPtsUs = lastAudioPtsUs + 1L
                            }
                            lastAudioPtsUs = newAudioPtsUs

                            bufferInfo.offset = 0
                            bufferInfo.size = sampleSize
                            bufferInfo.presentationTimeUs = newAudioPtsUs
                            bufferInfo.flags = mapSampleFlags(extractor.sampleFlags)

                            muxer.writeSampleData(dstAudioTrackIndex, buffer, bufferInfo)
                            wroteAnyAudio = true
                            audioSampleCount++
                            totalAudioSamplesWritten++

                            if (!extractor.advance()) break
                        } else {
                            if (!extractor.advance()) break
                        }
                    }

                    // 若视频读到文件自然末尾（EOF）而未触发 sampleTime >= targetEndUs 分支，补算实际窗口时长
                    if (!videoDone && wroteAnyVideo) {
                        val inferredStep = if (videoFrameCount > 1) {
                            ((segMaxSrcVideoPtsUs - actualWindowStartUs) / (videoFrameCount - 1))
                                .coerceIn(8_000L, 100_000L)
                        } else {
                            handle.frameDurationUs
                        }
                        actualWindowDurationUs = (segMaxSrcVideoPtsUs - actualWindowStartUs) + inferredStep
                        actualWindowEndUs = actualWindowStartUs + actualWindowDurationUs
                        prevActualVideoEndUs = actualWindowEndUs
                    } else if (!wroteAnyVideo && audioSampleCount > 0 && lastAudioPtsUs >= audioOffsetUs) {
                        actualWindowDurationUs = (lastAudioPtsUs - audioOffsetUs) + 21_333L
                    }

                    // 若因极端非交错容器在中途临时取消了音轨，快速补齐剩余窗口音频
                    if (aTrack != -1 && dstAudioTrackIndex != -1 && wroteAnyVideo && audioSampleCount == 0) {
                        handle.unselectAllTracks()
                        extractor.selectTrack(aTrack)
                        extractor.seekTo(actualWindowStartUs, MediaExtractor.SEEK_TO_PREVIOUS_SYNC)
                        while (true) {
                            if ((++packetCheckCounter and 63) == 0) {
                                currentCoroutineContext().ensureActive()
                            }
                            val t = extractor.sampleTime
                            if (t < 0L || t >= actualWindowEndUs) break
                            if (t >= actualWindowStartUs) {
                                val (sz, activeBuf) = readSampleWithResize(extractor, buffer)
                                buffer = activeBuf
                                if (sz < 0) break
                                var pts = audioOffsetUs + (t - actualWindowStartUs)
                                if (pts <= lastAudioPtsUs) pts = lastAudioPtsUs + 1L
                                lastAudioPtsUs = pts
                                bufferInfo.offset = 0
                                bufferInfo.size = sz
                                bufferInfo.presentationTimeUs = pts
                                bufferInfo.flags = mapSampleFlags(extractor.sampleFlags)
                                muxer.writeSampleData(dstAudioTrackIndex, buffer, bufferInfo)
                                totalAudioSamplesWritten++
                            }
                            if (!extractor.advance()) break
                        }
                    }
                }

                handle.unselectAllTracks()

                if (wroteAnyVideo || (vTrack == -1 && totalAudioSamplesWritten > 0)) {
                    val nextFromVideoDur = videoOffsetUs + actualWindowDurationUs
                    val nextFromVideoMax = if (lastVideoMaxPtsUs >= 0L) {
                        lastVideoMaxPtsUs + handle.frameDurationUs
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
                val nowMs = SystemClock.elapsedRealtime()
                if (nowMs - lastProgressEmitClockMs >= PROGRESS_THROTTLE_MS || index == segments.lastIndex) {
                    lastProgressEmitClockMs = nowMs
                    onProgress(
                        (completedTargetDurationUs.toFloat() / totalTargetDurationUs).coerceIn(0f, 0.99f),
                        segIndex1Based,
                        segments.size
                    )
                }
            }

            // 立即释放最后一个源句柄
            activeHandle?.closeQuietly()
            activeHandle = null

            if (totalVideoSamplesWritten == 0 && totalAudioSamplesWritten == 0) {
                throw IOException("选定时间范围内未读取到有效音视频帧，请调整片段后重试")
            }

            muxer.stop()
            muxerStarted = false
            onProgress(1f, segments.size, segments.size)
        } finally {
            activeHandle?.closeQuietly()
            if (muxer != null) {
                if (muxerStarted) {
                    runCatching { muxer.stop() }
                }
                runCatching { muxer.release() }
            }
            runCatching { Process.setThreadPriority(prevThreadPriority) }
        }
    }

    /**
     * 轻量级探测首段格式以配置 MediaMuxer（首段已确认音视频轨时立即返回，不预先遍历打开后续源视频）。
     */
    private suspend fun probeMuxConfiguration(
        context: Context,
        segments: List<VideoSegment>
    ): ProbedMuxConfig {
        var baseVideoFormat: MediaFormat? = null
        var baseAudioFormat: MediaFormat? = null
        var baseMime: String? = null
        var baseW = 0
        var baseH = 0
        var rotation = 0
        var maxBufSize = DEFAULT_BUFFER_SIZE
        var foundAnyAudioSample = false

        val segmentsByUri = segments.groupBy { it.sourceUri }
        var isFirst = true

        for ((uri, uriSegments) in segmentsByUri) {
            currentCoroutineContext().ensureActive()
            val handle = openSingleExtractorHandle(context, uri)
            try {
                val vf = handle.videoFormat
                val af = handle.audioFormat
                maxBufSize = max(maxBufSize, computeInitialBufferSize(vf, af))

                if (isFirst) {
                    baseVideoFormat = vf
                    if (vf != null) {
                        baseMime = vf.getString(MediaFormat.KEY_MIME)
                        val (w, h) = VideoMetadataReader.extractDisplayResolution(vf)
                        baseW = w
                        baseH = h
                        rotation = readRotationDegrees(context, uri, vf)
                    }
                    isFirst = false
                }

                if (baseAudioFormat == null && af != null) {
                    baseAudioFormat = af
                }

                if (!foundAnyAudioSample && handle.audioTrackIndex != -1) {
                    handle.extractor.selectTrack(handle.audioTrackIndex)
                    for (seg in uriSegments) {
                        if (hasAnyAudioSampleInSegment(handle.extractor, seg)) {
                            foundAnyAudioSample = true
                            break
                        }
                    }
                }

                // 首段视频轨与音频轨均已就绪时立即结束探测，后续源视频在正式拷贝切换时按需懒加载
                if (baseVideoFormat != null && foundAnyAudioSample) {
                    break
                }
            } finally {
                handle.closeQuietly()
            }
        }

        if (baseVideoFormat == null && baseAudioFormat == null) {
            throw IOException("未在文件中检测到有效的视频或音频轨道")
        }

        return ProbedMuxConfig(
            baseVideoFormat = baseVideoFormat,
            baseVideoMime = baseMime,
            baseWidth = baseW,
            baseHeight = baseH,
            baseAudioFormat = baseAudioFormat,
            includeAudioTrack = baseAudioFormat != null && foundAnyAudioSample,
            rotationDegrees = rotation,
            initialBufferSize = maxBufSize.coerceAtMost(MAX_BUFFER_SIZE)
        )
    }

    private fun openSingleExtractorHandle(context: Context, uri: Uri): ActiveSourceHandle {
        val pfd = context.contentResolver.openFileDescriptor(uri, "r")
            ?: throw IOException("无法打开视频文件: $uri")
        var extractor: MediaExtractor? = null
        try {
            extractor = MediaExtractor().apply {
                setDataSource(pfd.fileDescriptor)
            }
            val primaryVideo = selectPrimaryVideoTrack(extractor)
            val vIndex = primaryVideo?.first ?: -1
            val vFormat = primaryVideo?.second

            var aIndex = -1
            var aFormat: MediaFormat? = null
            for (i in 0 until extractor.trackCount) {
                val f = extractor.getTrackFormat(i)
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

            return ActiveSourceHandle(
                uri = uri,
                pfd = pfd,
                extractor = extractor,
                videoTrackIndex = vIndex,
                videoFormat = vFormat,
                audioTrackIndex = aIndex,
                audioFormat = aFormat,
                frameDurationUs = estimateFrameDurationUs(vFormat)
            )
        } catch (t: Throwable) {
            runCatching { extractor?.release() }
            runCatching { pfd.close() }
            throw t
        }
    }

    private fun hasAnyAudioSampleInSegment(
        extractor: MediaExtractor,
        segment: VideoSegment
    ): Boolean {
        val startUs = segment.startUs
        val endUs = segment.endUs
        extractor.seekTo(startUs, MediaExtractor.SEEK_TO_PREVIOUS_SYNC)
        var probeSteps = 0
        while (probeSteps < 64) {
            val t = extractor.sampleTime
            if (t < 0L || t >= endUs) break
            if (t >= startUs) return true
            if (!extractor.advance()) break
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
        val videoMax = videoFormat?.let { getIntSafe(it, MediaFormat.KEY_MAX_INPUT_SIZE) } ?: 0
        val audioMax = audioFormat?.let { getIntSafe(it, MediaFormat.KEY_MAX_INPUT_SIZE) } ?: 0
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

    /**
     * 纯音频无损流复制提取（导出 .m4a，零重编码 1 秒完成）：
     * 仅选中源视频的音频轨，按保留片段顺序拷贝原始音频帧并保持严格单调递增时间戳。
     */
    suspend fun extractAudioOnly(
        context: Context,
        outputPath: String? = null,
        outputFd: FileDescriptor? = null,
        rawSegments: List<VideoSegment>,
        onProgress: (progress: Float, currentSegment: Int, totalSegments: Int) -> Unit
    ) {
        require(outputPath != null || outputFd != null) { "必须提供 outputPath 或 outputFd" }

        val segments = normalizeSegments(rawSegments)
        if (segments.isEmpty()) {
            throw IllegalArgumentException("没有有效的片段可供提取音频")
        }

        val prevThreadPriority = Process.getThreadPriority(Process.myTid())
        runCatching { Process.setThreadPriority(Process.THREAD_PRIORITY_BACKGROUND) }

        val totalTargetDurationUs = segments.sumOf { it.durationUs }.coerceAtLeast(1L)
        var activeHandle: ActiveSourceHandle? = null
        var muxer: MediaMuxer? = null
        var muxerStarted = false

        try {
            currentCoroutineContext().ensureActive()
            onProgress(0f, 1, segments.size)

            // 探测首个可用音频轨格式
            var baseAudioFormat: MediaFormat? = null
            for (seg in segments) {
                currentCoroutineContext().ensureActive()
                val h = openSingleExtractorHandle(context, seg.sourceUri)
                try {
                    if (h.audioTrackIndex != -1 && h.audioFormat != null) {
                        baseAudioFormat = h.audioFormat
                        break
                    }
                } finally {
                    h.closeQuietly()
                }
            }
            val audioFmt = baseAudioFormat
                ?: throw IllegalArgumentException("所选视频片段不包含音轨，无法提取音频")

            muxer = if (outputPath != null) {
                MediaMuxer(outputPath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
            } else {
                MediaMuxer(outputFd!!, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
            }
            val dstAudioTrack = muxer.addTrack(audioFmt)
            var buffer = ByteBuffer.allocateDirect(computeInitialBufferSize(null, audioFmt))
            val bufferInfo = MediaCodec.BufferInfo()

            muxer.start()
            muxerStarted = true

            var audioOffsetUs = 0L
            var lastAudioPtsUs = -1L
            var totalSamplesWritten = 0
            var completedTargetDurationUs = 0L
            var lastProgressEmitClockMs = SystemClock.elapsedRealtime()
            var packetCheckCounter = 0

            segments.forEachIndexed { index, segment ->
                currentCoroutineContext().ensureActive()
                val current = activeHandle
                val handle = if (current != null && current.uri == segment.sourceUri) {
                    current.unselectAllTracks()
                    current
                } else {
                    current?.closeQuietly()
                    openSingleExtractorHandle(context, segment.sourceUri).also { activeHandle = it }
                }

                val aTrack = handle.audioTrackIndex
                if (aTrack == -1) {
                    completedTargetDurationUs += segment.durationUs
                    audioOffsetUs += segment.durationUs
                    return@forEachIndexed
                }

                val extractor = handle.extractor
                extractor.selectTrack(aTrack)
                extractor.seekTo(segment.startUs.coerceAtLeast(0L), MediaExtractor.SEEK_TO_PREVIOUS_SYNC)

                var firstSegAudioUs = -1L
                var maxSegAudioUs = -1L
                val segTargetDurUs = segment.durationUs.coerceAtLeast(1L)

                while (true) {
                    if ((++packetCheckCounter and 63) == 0) {
                        currentCoroutineContext().ensureActive()
                    }
                    val sampleTime = extractor.sampleTime
                    if (sampleTime < 0L || sampleTime > segment.endUs) break
                    if (sampleTime < segment.startUs) {
                        if (!extractor.advance()) break
                        continue
                    }

                    val (sampleSize, activeBuf) = readSampleWithResize(extractor, buffer)
                    buffer = activeBuf
                    if (sampleSize < 0) break

                    if (firstSegAudioUs < 0L) firstSegAudioUs = sampleTime
                    if (sampleTime > maxSegAudioUs) maxSegAudioUs = sampleTime

                    var outPts = audioOffsetUs + (sampleTime - firstSegAudioUs)
                    if (outPts <= lastAudioPtsUs) {
                        outPts = lastAudioPtsUs + 1L
                    }
                    lastAudioPtsUs = outPts

                    bufferInfo.offset = 0
                    bufferInfo.size = sampleSize
                    bufferInfo.presentationTimeUs = outPts
                    bufferInfo.flags = mapSampleFlags(extractor.sampleFlags)
                    muxer.writeSampleData(dstAudioTrack, buffer, bufferInfo)
                    totalSamplesWritten++

                    val nowMs = SystemClock.elapsedRealtime()
                    if (nowMs - lastProgressEmitClockMs >= PROGRESS_THROTTLE_MS) {
                        lastProgressEmitClockMs = nowMs
                        val inSeg = (sampleTime - segment.startUs).coerceIn(0L, segTargetDurUs)
                        val ratio = ((completedTargetDurationUs + inSeg).toFloat() / totalTargetDurationUs.toFloat())
                            .coerceIn(0f, 0.99f)
                        onProgress(ratio, index + 1, segments.size)
                    }

                    if (!extractor.advance()) break
                }

                handle.unselectAllTracks()
                val segSpanUs = if (firstSegAudioUs >= 0L && maxSegAudioUs >= firstSegAudioUs) {
                    (maxSegAudioUs - firstSegAudioUs) + 23_220L
                } else {
                    segTargetDurUs
                }
                audioOffsetUs += segSpanUs
                completedTargetDurationUs += segTargetDurUs
            }

            if (totalSamplesWritten <= 0) {
                throw IOException("选定时间范围内未提取到有效音频帧")
            }

            onProgress(1f, segments.size, segments.size)
        } finally {
            activeHandle?.closeQuietly()
            if (muxer != null) {
                if (muxerStarted) {
                    runCatching { muxer.stop() }
                }
                runCatching { muxer.release() }
            }
            runCatching { Process.setThreadPriority(prevThreadPriority) }
        }
    }
}
