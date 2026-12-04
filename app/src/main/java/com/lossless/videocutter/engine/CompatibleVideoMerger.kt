package com.lossless.videocutter.engine

import android.content.Context
import android.media.MediaCodecList
import android.media.MediaFormat
import android.media.metrics.LogSessionId
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.Process
import androidx.annotation.OptIn
import androidx.media3.common.Format
import androidx.media3.common.MediaItem
import androidx.media3.common.MimeTypes
import androidx.media3.common.audio.AudioProcessor
import androidx.media3.common.audio.ChannelMixingAudioProcessor
import androidx.media3.common.audio.ChannelMixingMatrix
import androidx.media3.common.audio.SonicAudioProcessor
import androidx.media3.common.util.UnstableApi
import androidx.media3.effect.Crop
import androidx.media3.effect.Presentation
import androidx.media3.effect.ScaleAndRotateTransformation
import androidx.media3.transformer.Codec
import androidx.media3.transformer.Composition
import androidx.media3.transformer.DefaultEncoderFactory
import androidx.media3.transformer.EditedMediaItem
import androidx.media3.transformer.EditedMediaItemSequence
import androidx.media3.transformer.Effects
import androidx.media3.transformer.ExportException
import androidx.media3.transformer.ExportResult
import androidx.media3.transformer.ProgressHolder
import androidx.media3.transformer.Transformer
import androidx.media3.transformer.VideoEncoderSettings
import com.lossless.videocutter.model.NormalizedCropRect
import com.lossless.videocutter.model.VideoInfo
import com.lossless.videocutter.model.VideoSegment
import com.lossless.videocutter.util.SessionLogger
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.suspendCancellableCoroutine
import java.io.File
import java.io.IOException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.roundToLong

/**
 * 异规格视频兼容合并引擎（基于 Media3 Transformer 硬件转码）：
 * - 目标分辨率「就高不就低」：取参与合并片段旋转后像素面积最大者，宽高向下取 2 的倍数且不超过源最高分辨率；
 * - 横竖屏混拼按总时长占比较高方向为主画布方向，全片段挂载 LAYOUT_SCALE_TO_FIT 居中补黑边防拉伸变形；
 * - 优先使用本机硬件 H.265 (video/hevc) 编码（不支持则回退 H.264），参考码率按 H.265 0.85x / H.264 1.0x 折算并限幅 1.5~14 Mbps；
 * - 音频统一输出 AAC（128kbps、48kHz、双声道），混入无音轨片段时自动填充静音轨保持音画同步；
 * - 严格在同一专用 HandlerThread Looper 上调用 start() / getProgress() / cancel()，每 300ms 轮询同步进度并支持随时取消。
 */
@OptIn(UnstableApi::class)
object CompatibleVideoMerger {

    private const val PROGRESS_POLL_INTERVAL_MS = 300L
    private const val TARGET_AUDIO_BITRATE_BPS = 128_000
    private const val TARGET_AUDIO_SAMPLE_RATE_HZ = 48_000
    private const val TARGET_AUDIO_CHANNEL_COUNT = 2
    private const val MIN_VIDEO_BITRATE_BPS = 1_500_000
    private const val MAX_VIDEO_BITRATE_BPS = 14_000_000

    private data class MergeTargetSpec(
        val targetWidth: Int,
        val targetHeight: Int,
        val videoMimeType: String,
        val targetVideoBitrateBps: Int,
        val hasAnyAudio: Boolean
    )

    suspend fun mergeWithHardwareTranscode(
        context: Context,
        outputPath: String,
        segments: List<VideoSegment>,
        sourceInfos: Map<Uri, VideoInfo>,
        muteAudio: Boolean = false,
        extraRotationDegrees: Int = 0,
        hdrToSdr: Boolean = false,
        cropRect: NormalizedCropRect? = null,
        onProgress: (progress: Float, currentSegment: Int, totalSegments: Int) -> Unit
    ) {
        if (segments.isEmpty()) {
            throw IllegalArgumentException("没有有效的视频片段可供合并")
        }

        val normalizedExtraRot = ((extraRotationDegrees % 360) + 360) % 360
        val effectiveCrop = cropRect?.sanitized()?.takeUnless { it.isFullFrame }
        val spec = computeMergeTargetSpec(segments, sourceInfos, muteAudio, normalizedExtraRot, effectiveCrop)
        val totalDurationMs = segments.sumOf { it.durationMs }.coerceAtLeast(1L)
        SessionLogger.log(
            "Transcode",
            "开始硬件转码: segs=${segments.size}, dur=${totalDurationMs}ms, target=${spec.targetWidth}x${spec.targetHeight}, " +
                "mime=${spec.videoMimeType}, bitrate=${spec.targetVideoBitrateBps / 1000}kbps, rot=$normalizedExtraRot, " +
                "hdrToSdr=$hdrToSdr, hasAudio=${spec.hasAnyAudio}, crop=$effectiveCrop"
        )

        val outFile = File(outputPath)
        if (outFile.exists()) {
            runCatching { outFile.delete() }
        }

        val handlerThread = HandlerThread(
            "CompatibleVideoMerger",
            Process.THREAD_PRIORITY_BACKGROUND
        ).apply { start() }
        val handler = Handler(handlerThread.looper)
        val finished = AtomicBoolean(false)
        val activeTransformerRef = AtomicReference<Transformer?>(null)
        val activePollRunnableRef = AtomicReference<Runnable?>(null)

        try {
            suspendCancellableCoroutine<Unit> { cont ->
                val progressHolder = ProgressHolder()

                val pollRunnable = object : Runnable {
                    override fun run() {
                        if (finished.get()) return
                        val activeTransformer = activeTransformerRef.get() ?: return
                        val state = runCatching { activeTransformer.getProgress(progressHolder) }
                            .getOrDefault(Transformer.PROGRESS_STATE_NOT_STARTED)
                        if (state == Transformer.PROGRESS_STATE_AVAILABLE) {
                            val ratio = (progressHolder.progress / 100f).coerceIn(0f, 0.99f)
                            val approxSeg = estimateCurrentSegment(segments, totalDurationMs, ratio)
                            onProgress(ratio, approxSeg, segments.size)
                        }
                        if (!finished.get()) {
                            handler.postDelayed(this, PROGRESS_POLL_INTERVAL_MS)
                        }
                    }
                }
                activePollRunnableRef.set(pollRunnable)

                cont.invokeOnCancellation {
                    finished.set(true)
                }

                handler.post {
                    if (finished.get()) return@post
                    try {
                        val composition = buildComposition(segments, spec, normalizedExtraRot, hdrToSdr, effectiveCrop)
                        val encoderFactory = buildEncoderFactory(context, spec.targetVideoBitrateBps)

                        val listener = object : Transformer.Listener {
                            override fun onCompleted(
                                composition: Composition,
                                exportResult: ExportResult
                            ) {
                                handler.removeCallbacks(pollRunnable)
                                SessionLogger.log(
                                    "Transcode",
                                    "硬件转码完成: out=${exportResult.width}x${exportResult.height}, " +
                                        "dur=${exportResult.durationMs}ms, size=${exportResult.fileSizeBytes}B, " +
                                        "frames=${exportResult.videoFrameCount}, encoder=${exportResult.videoEncoderName}"
                                )
                                if (finished.compareAndSet(false, true) && cont.isActive) {
                                    onProgress(1f, segments.size, segments.size)
                                    cont.resume(Unit)
                                }
                            }

                            override fun onError(
                                composition: Composition,
                                exportResult: ExportResult,
                                exportException: ExportException
                            ) {
                                handler.removeCallbacks(pollRunnable)
                                SessionLogger.logError(
                                    "Transcode",
                                    "硬件转码失败: code=${exportException.errorCodeName}, msg=${exportException.localizedMessage}",
                                    exportException
                                )
                                runCatching {
                                    if (outFile.exists()) outFile.delete()
                                }
                                if (finished.compareAndSet(false, true) && cont.isActive) {
                                    val detail = exportException.localizedMessage
                                        ?: exportException.errorCodeName
                                    cont.resumeWithException(
                                        IOException("兼容硬件转码合并失败：$detail", exportException)
                                    )
                                }
                            }
                        }

                        val built = Transformer.Builder(context)
                            .setLooper(handlerThread.looper)
                            .setVideoMimeType(spec.videoMimeType)
                            .setAudioMimeType(MimeTypes.AUDIO_AAC)
                            .setEncoderFactory(encoderFactory)
                            .addListener(listener)
                            .build()

                        activeTransformerRef.set(built)
                        onProgress(0f, 1, segments.size)
                        built.start(composition, outputPath)
                        handler.postDelayed(pollRunnable, PROGRESS_POLL_INTERVAL_MS)
                    } catch (t: Throwable) {
                        handler.removeCallbacks(pollRunnable)
                        runCatching {
                            if (outFile.exists()) outFile.delete()
                        }
                        if (finished.compareAndSet(false, true) && cont.isActive) {
                            if (t is CancellationException) {
                                cont.cancel(t)
                            } else {
                                cont.resumeWithException(t)
                            }
                        }
                    }
                }
            }
        } finally {
            // 同步等待 Transformer 在其绑定 Looper 上完成 cancel() 释放底层 MediaCodec 后再退出线程
            val latch = CountDownLatch(1)
            val posted = handler.post {
                activePollRunnableRef.get()?.let { handler.removeCallbacks(it) }
                val active = activeTransformerRef.get()
                if (active != null && finished.get()) {
                    runCatching { active.cancel() }
                }
                latch.countDown()
            }
            if (posted) {
                runCatching { latch.await(2_000L, TimeUnit.MILLISECONDS) }
            }
            handler.removeCallbacksAndMessages(null)
            runCatching { handlerThread.quitSafely() }
        }
    }

    private fun buildComposition(
        segments: List<VideoSegment>,
        spec: MergeTargetSpec,
        extraRotationDegrees: Int,
        hdrToSdr: Boolean,
        cropRect: NormalizedCropRect?
    ): Composition {
        val presentation = Presentation.createForWidthAndHeight(
            spec.targetWidth,
            spec.targetHeight,
            Presentation.LAYOUT_SCALE_TO_FIT
        )
        val videoEffects = buildList<androidx.media3.common.Effect> {
            if (extraRotationDegrees != 0) {
                // Media3 旋转角为逆时针，顺时针旋转 90° 对应 -90f
                add(
                    ScaleAndRotateTransformation.Builder()
                        .setRotationDegrees(-extraRotationDegrees.toFloat())
                        .build()
                )
            }
            if (cropRect != null && !cropRect.isFullFrame) {
                // Media3 Crop 使用 OpenGL NDC 坐标 [-1f, 1f]（x 左-1右+1，y 底-1顶+1）
                val leftNdc = (cropRect.left * 2f - 1f).coerceIn(-1f, 0.98f)
                val rightNdc = (cropRect.right * 2f - 1f).coerceIn(leftNdc + 0.02f, 1f)
                val topNdc = (1f - cropRect.top * 2f).coerceIn(-0.98f, 1f)
                val bottomNdc = (1f - cropRect.bottom * 2f).coerceIn(-1f, topNdc - 0.02f)
                add(Crop(leftNdc, rightNdc, bottomNdc, topNdc))
            }
            add(presentation)
        }

        val editedItems = segments.map { segment ->
            val mediaItem = MediaItem.Builder()
                .setUri(segment.sourceUri)
                .setClippingConfiguration(
                    MediaItem.ClippingConfiguration.Builder()
                        .setStartPositionUs(segment.startUs.coerceAtLeast(0L))
                        .setEndPositionUs(segment.endUs.coerceAtLeast(segment.startUs + 1_000L))
                        .build()
                )
                .build()

            val audioProcessors: List<AudioProcessor> = if (spec.hasAnyAudio) {
                listOf(
                    buildStereoMixingProcessor(),
                    SonicAudioProcessor().apply {
                        setOutputSampleRateHz(TARGET_AUDIO_SAMPLE_RATE_HZ)
                    }
                )
            } else {
                emptyList()
            }

            val builder = EditedMediaItem.Builder(mediaItem)
                .setEffects(Effects(audioProcessors, videoEffects))
            if (!spec.hasAnyAudio) {
                builder.setRemoveAudio(true)
            }
            builder.build()
        }

        val sequenceBuilder = EditedMediaItemSequence.Builder(editedItems)
        if (spec.hasAnyAudio) {
            // 混入无音轨片段时自动填充静音轨，确保全程音画同步
            sequenceBuilder.experimentalSetForceAudioTrack(true)
        }
        val sequence = sequenceBuilder.build()

        val compBuilder = Composition.Builder(listOf(sequence))
            .setTransmuxAudio(false)
            .setTransmuxVideo(false)
        if (hdrToSdr) {
            compBuilder.setHdrMode(Composition.HDR_MODE_TONE_MAP_HDR_TO_SDR_USING_OPEN_GL)
        }
        return compBuilder.build()
    }

    @Suppress("DEPRECATION")
    private fun buildStereoMixingProcessor(): ChannelMixingAudioProcessor {
        return ChannelMixingAudioProcessor().apply {
            for (inputChannels in listOf(1, 2, 3, 4, 5, 6, 8)) {
                runCatching {
                    putChannelMixingMatrix(
                        ChannelMixingMatrix.create(inputChannels, TARGET_AUDIO_CHANNEL_COUNT)
                    )
                }
            }
        }
    }

    private fun buildEncoderFactory(
        context: Context,
        targetVideoBitrateBps: Int
    ): Codec.EncoderFactory {
        val videoSettings = VideoEncoderSettings.Builder()
            .setBitrate(targetVideoBitrateBps)
            .build()

        val delegate = DefaultEncoderFactory.Builder(context)
            .setRequestedVideoEncoderSettings(videoSettings)
            .setEnableFallback(true)
            .build()

        return object : Codec.EncoderFactory {
            override fun createForAudioEncoding(
                format: Format,
                logSessionId: LogSessionId?
            ): Codec {
                val unifiedAudioFormat = format.buildUpon()
                    .setSampleMimeType(MimeTypes.AUDIO_AAC)
                    .setAverageBitrate(TARGET_AUDIO_BITRATE_BPS)
                    .setSampleRate(TARGET_AUDIO_SAMPLE_RATE_HZ)
                    .setChannelCount(TARGET_AUDIO_CHANNEL_COUNT)
                    .build()
                return delegate.createForAudioEncoding(unifiedAudioFormat, logSessionId)
            }

            override fun createForVideoEncoding(
                format: Format,
                logSessionId: LogSessionId?
            ): Codec {
                return delegate.createForVideoEncoding(format, logSessionId)
            }

            override fun audioNeedsEncoding(): Boolean = true

            override fun videoNeedsEncoding(): Boolean = true
        }
    }

    private fun computeMergeTargetSpec(
        segments: List<VideoSegment>,
        sourceInfos: Map<Uri, VideoInfo>,
        muteAudio: Boolean,
        extraRotationDegrees: Int,
        cropRect: NormalizedCropRect?
    ): MergeTargetSpec {
        var landscapeDurationMs = 0L
        var portraitDurationMs = 0L

        var maxArea = 0L
        var maxAreaW = 1920
        var maxAreaH = 1080
        var maxSourceLongSide = 0
        var maxSourceShortSide = 0
        var hasAnyAudio = false

        val segmentWithInfo = segments.mapNotNull { seg ->
            val info = sourceInfos[seg.sourceUri] ?: return@mapNotNull null
            seg to info
        }

        for ((seg, info) in segmentWithInfo) {
            val w = info.effectiveWidth.coerceAtLeast(16)
            val h = info.effectiveHeight.coerceAtLeast(16)
            val dur = seg.durationMs.coerceAtLeast(1L)

            if (w >= h) {
                landscapeDurationMs += dur
            } else {
                portraitDurationMs += dur
            }

            val area = w.toLong() * h.toLong()
            if (area > maxArea) {
                maxArea = area
                maxAreaW = w
                maxAreaH = h
            }

            val longSide = max(w, h)
            val shortSide = min(w, h)
            if (longSide > maxSourceLongSide) maxSourceLongSide = longSide
            if (shortSide > maxSourceShortSide) maxSourceShortSide = shortSide

            if (!info.audioMime.isNullOrBlank()) {
                hasAnyAudio = true
            }
        }

        // 以总时长占比较高的方向为主画布方向（若用户手动旋转 90°/270° 则同步翻转画布宽高）
        val swapCanvas = extraRotationDegrees == 90 || extraRotationDegrees == 270
        val isLandscapeCanvas = if (swapCanvas) {
            portraitDurationMs > landscapeDurationMs
        } else {
            landscapeDurationMs >= portraitDurationMs
        }
        val bestLong = max(maxAreaW, maxAreaH).coerceAtMost(maxSourceLongSide.coerceAtLeast(16))
        val bestShort = min(maxAreaW, maxAreaH).coerceAtMost(maxSourceShortSide.coerceAtLeast(16))

        val rawTargetW = if (isLandscapeCanvas) bestLong else bestShort
        val rawTargetH = if (isLandscapeCanvas) bestShort else bestLong
        val (targetW, targetH) = if (cropRect != null && !cropRect.isFullFrame) {
            cropRect.computeEvenOutputSize(rawTargetW, rawTargetH)
        } else {
            roundDownEven(rawTargetW).coerceAtLeast(64) to roundDownEven(rawTargetH).coerceAtLeast(64)
        }

        // 优先检测本机硬件 H.265 (HEVC) 编码器，不支持时自动回退 H.264 (AVC)
        val supportsHwHevc = supportsHardwareHevcEncoder()
        val videoMime = if (supportsHwHevc) {
            MediaFormat.MIMETYPE_VIDEO_HEVC
        } else {
            MediaFormat.MIMETYPE_VIDEO_AVC
        }

        // 参考码率：取「高分辨率片段平均码率」与「整体时长加权平均码率」较大值，H.265 折算 0.85x，H.264 1.0x
        var weightedBitrateSum = 0.0
        var weightedDurSum = 0L
        var highResBitrateSum = 0.0
        var highResDurSum = 0L
        val highResAreaThreshold = (maxArea * 0.80).toLong()

        for ((seg, info) in segmentWithInfo) {
            val dur = seg.durationMs.coerceAtLeast(1L)
            val area = info.effectiveWidth.toLong() * info.effectiveHeight.toLong()
            val br = info.averageBitrateBps.takeIf { it > 0L } ?: estimateFallbackBitrateBps(area)
            weightedBitrateSum += br.toDouble() * dur.toDouble()
            weightedDurSum += dur
            if (area >= highResAreaThreshold) {
                highResBitrateSum += br.toDouble() * dur.toDouble()
                highResDurSum += dur
            }
        }

        val weightedAvg = if (weightedDurSum > 0L) (weightedBitrateSum / weightedDurSum).roundToLong() else 0L
        val highResAvg = if (highResDurSum > 0L) (highResBitrateSum / highResDurSum).roundToLong() else 0L
        val refBitrate = max(highResAvg, weightedAvg)
            .takeIf { it > 0L }
            ?: estimateFallbackBitrateBps(targetW.toLong() * targetH.toLong())

        val codecFactor = if (supportsHwHevc) 0.85 else 1.0
        val targetBitrate = (refBitrate * codecFactor)
            .roundToInt()
            .coerceIn(MIN_VIDEO_BITRATE_BPS, MAX_VIDEO_BITRATE_BPS)

        return MergeTargetSpec(
            targetWidth = targetW,
            targetHeight = targetH,
            videoMimeType = videoMime,
            targetVideoBitrateBps = targetBitrate,
            hasAnyAudio = !muteAudio && hasAnyAudio
        )
    }

    private fun supportsHardwareHevcEncoder(): Boolean {
        return runCatching {
            val list = MediaCodecList(MediaCodecList.REGULAR_CODECS)
            list.codecInfos.any { info ->
                if (!info.isEncoder) return@any false
                val supportsHevc = info.supportedTypes.any {
                    it.equals(MediaFormat.MIMETYPE_VIDEO_HEVC, ignoreCase = true)
                }
                if (!supportsHevc) return@any false
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    info.isHardwareAccelerated
                } else {
                    val name = info.name.lowercase()
                    !name.startsWith("omx.google.") && !name.startsWith("c2.android.")
                }
            }
        }.getOrDefault(false)
    }

    private fun estimateFallbackBitrateBps(pixelArea: Long): Long {
        return when {
            pixelArea >= 3840L * 2160L -> 12_000_000L
            pixelArea >= 1920L * 1080L -> 6_000_000L
            pixelArea >= 1280L * 720L -> 3_500_000L
            else -> 2_000_000L
        }
    }

    private fun roundDownEven(value: Int): Int {
        return value and 1.inv()
    }

    private fun estimateCurrentSegment(
        segments: List<VideoSegment>,
        totalDurationMs: Long,
        ratio: Float
    ): Int {
        val targetMs = (totalDurationMs * ratio).toLong()
        var acc = 0L
        segments.forEachIndexed { idx, seg ->
            acc += seg.durationMs
            if (targetMs <= acc || idx == segments.lastIndex) {
                return idx + 1
            }
        }
        return segments.size
    }
}
