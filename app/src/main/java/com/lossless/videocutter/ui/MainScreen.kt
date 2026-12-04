package com.lossless.videocutter.ui

import android.Manifest
import android.app.Activity
import android.app.RecoverableSecurityException
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.IntentSender
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.provider.MediaStore
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.Toast
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.IntentSenderRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.annotation.OptIn
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.ScrubbingModeParameters
import androidx.media3.exoplayer.SeekParameters
import androidx.media3.ui.AspectRatioFrameLayout
import androidx.media3.ui.PlayerView
import com.lossless.videocutter.engine.ExportQueueManager
import com.lossless.videocutter.model.ExportAction
import com.lossless.videocutter.model.ExportMode
import com.lossless.videocutter.model.ExportTask
import com.lossless.videocutter.model.ExportTaskStatus
import com.lossless.videocutter.ui.components.CoverPreviewDialog
import com.lossless.videocutter.ui.components.CrashReportDialog
import com.lossless.videocutter.ui.components.DraftRecoveryDialog
import com.lossless.videocutter.ui.components.EditorToolBar
import com.lossless.videocutter.ui.components.EnqueuedQuickSwitchBanner
import com.lossless.videocutter.ui.components.ExportAlbumPickerBottomSheet
import com.lossless.videocutter.ui.components.ExportQueueBottomSheet
import com.lossless.videocutter.ui.components.CropEditorControlBar
import com.lossless.videocutter.ui.components.FilmstripTimeline
import com.lossless.videocutter.ui.components.VideoCropOverlay
import com.lossless.videocutter.ui.components.LegacyDeleteSourceConfirmDialog
import com.lossless.videocutter.ui.components.LocalVideoPickerDialog
import com.lossless.videocutter.ui.components.SessionLogDialog
import com.lossless.videocutter.ui.components.SettingsBottomSheet
import com.lossless.videocutter.ui.components.SpecOutlierBottomSheet
import com.lossless.videocutter.ui.components.StorageInsufficientDialog
import com.lossless.videocutter.ui.components.VideoInfoHeader
import com.lossless.videocutter.util.CrashLogger
import com.lossless.videocutter.util.FormatUtils
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private const val SCRUB_SEEK_THROTTLE_MS = 55L

private fun checkVideoReadAccess(context: Context): Pair<Boolean, Boolean> {
    return when {
        Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE -> {
            val full = ContextCompat.checkSelfPermission(
                context,
                Manifest.permission.READ_MEDIA_VIDEO
            ) == PackageManager.PERMISSION_GRANTED
            if (full) {
                true to false
            } else {
                val partial = ContextCompat.checkSelfPermission(
                    context,
                    Manifest.permission.READ_MEDIA_VISUAL_USER_SELECTED
                ) == PackageManager.PERMISSION_GRANTED
                partial to partial
            }
        }
        Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU -> {
            val granted = ContextCompat.checkSelfPermission(
                context,
                Manifest.permission.READ_MEDIA_VIDEO
            ) == PackageManager.PERMISSION_GRANTED
            granted to false
        }
        else -> {
            val granted = ContextCompat.checkSelfPermission(
                context,
                Manifest.permission.READ_EXTERNAL_STORAGE
            ) == PackageManager.PERMISSION_GRANTED
            granted to false
        }
    }
}

private fun requiredVideoPermissions(): Array<String> {
    return when {
        Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE -> arrayOf(
            Manifest.permission.READ_MEDIA_VIDEO,
            Manifest.permission.READ_MEDIA_VISUAL_USER_SELECTED
        )
        Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU -> arrayOf(
            Manifest.permission.READ_MEDIA_VIDEO
        )
        else -> arrayOf(
            Manifest.permission.READ_EXTERNAL_STORAGE
        )
    }
}

@OptIn(UnstableApi::class)
@kotlin.OptIn(ExperimentalMaterial3Api::class)
@Composable
fun MainScreen(
    incomingVideoUri: Uri? = null,
    onConsumeIncomingUri: () -> Unit = {},
    viewModel: MainViewModel = viewModel()
) {
    val context = LocalContext.current
    val haptic = LocalHapticFeedback.current
    val lifecycleOwner = LocalLifecycleOwner.current
    val uiScope = rememberCoroutineScope()
    val uiState by viewModel.uiState.collectAsState()
    val exportTasks by viewModel.exportTasks.collectAsState()
    val thermalState by viewModel.thermalState.collectAsState()

    var showCoverDialog by remember { mutableStateOf(false) }
    var showLocalPickerDialog by remember { mutableStateOf(false) }
    var showFineTuneBar by remember { mutableStateOf(false) }
    var showToolsSheet by remember { mutableStateOf(false) }
    var showReorderSheet by remember { mutableStateOf(false) }
    var showVideoInfoDialog by remember { mutableStateOf(false) }
    var showFullscreenPreview by remember { mutableStateOf(false) }
    var showSessionLogDialog by remember { mutableStateOf(false) }
    var pickerOpenSession by remember { mutableIntStateOf(0) }
    var showExitConfirmDialog by remember { mutableStateOf(false) }
    var isAppendPickerMode by remember { mutableStateOf(false) }
    var permissionVersion by remember { mutableIntStateOf(0) }
    var askedNotificationPermission by remember { mutableStateOf(false) }

    // 清理源视频状态（统一支持单任务/多任务批量合并清理：Android 11+ 系统回收站 & Android 10 及以下二次确认与 RecoverableSecurityException 续删队列）
    val playerRef = remember { mutableStateOf<ExoPlayer?>(null) }
    var isPlayerReleased by remember { mutableStateOf(false) }
    var pendingTrashBatch by remember { mutableStateOf<Pair<List<String>, List<Uri>>?>(null) }
    var legacyDeleteRequest by remember { mutableStateOf<Pair<List<String>, List<Uri>>?>(null) }
    var pendingRecoverableDeleteQueue by remember { mutableStateOf<Triple<List<String>, Uri, List<Uri>>?>(null) }
    var pendingNextRecoverableSender by remember { mutableStateOf<android.content.IntentSender?>(null) }

    val trashRequestLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.StartIntentSenderForResult()
    ) { result ->
        val batch = pendingTrashBatch
        pendingTrashBatch = null
        if (result.resultCode == Activity.RESULT_OK && batch != null) {
            val (taskIds, uris) = batch
            playerRef.value?.pause()
            viewModel.onSourceVideosCleaned(taskIds, uris.toSet())
            viewModel.showToastMessage("已将 ${uris.size} 个源视频移入回收站（30 天内可恢复）")
        }
    }

    val legacyRecoverableDeleteLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.StartIntentSenderForResult()
    ) { result ->
        val pending = pendingRecoverableDeleteQueue
        pendingRecoverableDeleteQueue = null
        if (result.resultCode == Activity.RESULT_OK && pending != null) {
            val (taskIds, approvedUri, remainingUris) = pending
            uiScope.launch {
                val allToProcess = listOf(approvedUri) + remainingUris
                val deletedUris = mutableSetOf<Uri>()
                var nextNeedUri: Uri? = null
                var nextRemaining = emptyList<Uri>()
                var nextSender: android.content.IntentSender? = null

                withContext(Dispatchers.IO) {
                    for (idx in allToProcess.indices) {
                        val uri = allToProcess[idx]
                        try {
                            if (context.contentResolver.delete(uri, null, null) > 0) {
                                deletedUris.add(uri)
                            }
                        } catch (se: SecurityException) {
                            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q && se is RecoverableSecurityException) {
                                nextNeedUri = uri
                                nextRemaining = allToProcess.drop(idx + 1)
                                nextSender = se.userAction.actionIntent.intentSender
                                break
                            }
                        } catch (_: Exception) {
                            // ignore single failure
                        }
                    }
                }

                if (nextSender != null && nextNeedUri != null) {
                    if (deletedUris.isNotEmpty()) {
                        playerRef.value?.pause()
                        viewModel.onSourceVideosCleaned(emptyList(), deletedUris)
                    }
                    pendingRecoverableDeleteQueue = Triple(taskIds, nextNeedUri!!, nextRemaining)
                    pendingNextRecoverableSender = nextSender
                } else if (deletedUris.isNotEmpty()) {
                    playerRef.value?.pause()
                    viewModel.onSourceVideosCleaned(taskIds, deletedUris)
                    viewModel.showToastMessage("已将 ${deletedUris.size} 个源视频移入回收站")
                }
            }
        }
    }

    LaunchedEffect(pendingNextRecoverableSender) {
        val sender = pendingNextRecoverableSender ?: return@LaunchedEffect
        pendingNextRecoverableSender = null
        legacyRecoverableDeleteLauncher.launch(
            IntentSenderRequest.Builder(sender).build()
        )
    }

    // 独立本地拖动状态：拖动期间滑块与时间数字直接跟随手指，彻底与解码器解耦，避免回弹与全页重组
    var isScrubbing by remember { mutableStateOf(false) }
    var isExoScrubbingModeOn by remember { mutableStateOf(false) }
    var scrubbingPositionMs by remember { mutableLongStateOf(0L) }
    var wasPlayingBeforeScrub by remember { mutableStateOf(false) }
    val scrubSeekFlow = remember { MutableStateFlow<Long?>(null) }

    val hasUnsavedEdits = uiState.primaryVideoInfo != null &&
        (uiState.canUndo || uiState.segments.size > 1 || uiState.coverKeyframeUs != null)

    val initialAccess = remember { checkVideoReadAccess(context) }
    var hasVideoReadPermission by remember { mutableStateOf(initialAccess.first) }
    var isPartialVideoAccess by remember { mutableStateOf(initialAccess.second) }

    // Android 13+ 后台导出通知栏进度权限（可选申请，绝不阻塞导出队列入队）
    val requestNotificationPermissionLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestPermission()
    ) { /* 拒绝通知权限时仍保持前台服务与内存队列正常导出 */ }

    // 接收外部「分享」或「打开方式」传入的视频
    LaunchedEffect(incomingVideoUri) {
        if (incomingVideoUri != null) {
            viewModel.loadNewProjectVideos(listOf(incomingVideoUri))
            onConsumeIncomingUri()
        }
    }

    val exoPlayer = remember {
        val scrubbingParams = ScrubbingModeParameters.Builder()
            .setFractionalSeekTolerance(0.005, 0.005)
            .build()
        ExoPlayer.Builder(context)
            .setScrubbingModeParameters(scrubbingParams)
            .build()
            .apply {
                repeatMode = Player.REPEAT_MODE_OFF
                setSeekParameters(SeekParameters.EXACT)
            }
    }
    SideEffect {
        playerRef.value = exoPlayer
    }

    fun runWithPlayer(action: (ExoPlayer) -> Unit) {
        if (isPlayerReleased) return
        runCatching { action(exoPlayer) }
            .onFailure { CrashLogger.recordNonFatal("MainScreen.Player", it) }
    }

    val triggerBatchCleanSourceVideos: (List<ExportTask>, Boolean) -> Unit = { targetTasks, isAutoTrigger ->
        CrashLogger.recordBreadcrumb("触发源视频清理(auto=$isAutoTrigger, tasks=${targetTasks.size})")
        uiScope.launch {
            handleCleanSourceVideosBatch(
                context = context,
                tasks = targetTasks,
                isAutoTrigger = isAutoTrigger,
                onShowToast = viewModel::showToastMessage,
                onLaunchAndroid11Trash = { taskIds, deletableUris ->
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                        if (!lifecycleOwner.lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) {
                            return@handleCleanSourceVideosBatch
                        }
                        // MediaStore.createTrashRequest 仅接受 MediaStore 权威 URI，提前过滤 SAF 文档 URI 避免整批报错
                        val mediaStoreUris = deletableUris.filter { it.authority == MediaStore.AUTHORITY }
                        val safSkipped = deletableUris.size - mediaStoreUris.size
                        if (safSkipped > 0 && !isAutoTrigger) {
                            viewModel.showToastMessage("已跳过 $safSkipped 个 SAF 来源文件（仅相册媒体库支持系统回收站）")
                        }
                        if (mediaStoreUris.isEmpty()) {
                            if (!isAutoTrigger && safSkipped == 0) {
                                viewModel.showToastMessage("当前文件来源不支持系统回收站，请到系统相册手动清理")
                            }
                        } else {
                            try {
                                val pendingIntent = MediaStore.createTrashRequest(
                                    context.contentResolver,
                                    mediaStoreUris,
                                    true
                                )
                                pendingTrashBatch = taskIds to mediaStoreUris
                                trashRequestLauncher.launch(
                                    IntentSenderRequest.Builder(pendingIntent.intentSender).build()
                                )
                            } catch (e: SecurityException) {
                                pendingTrashBatch = null
                                CrashLogger.recordNonFatal("TrashRequest_Security", e)
                                if (!isAutoTrigger) viewModel.showToastMessage("无权限访问回收站，请到系统相册手动清理")
                            } catch (e: IllegalArgumentException) {
                                pendingTrashBatch = null
                                CrashLogger.recordNonFatal("TrashRequest_IllegalArg", e)
                                if (!isAutoTrigger) viewModel.showToastMessage("部分文件来源不支持系统回收站，请到系统相册手动清理")
                            } catch (e: IntentSender.SendIntentException) {
                                pendingTrashBatch = null
                                CrashLogger.recordNonFatal("TrashRequest_SendIntent", e)
                                if (!isAutoTrigger) viewModel.showToastMessage("系统回收站弹窗唤起失败，请稍后重试")
                            } catch (t: Throwable) {
                                pendingTrashBatch = null
                                CrashLogger.recordNonFatal("TrashRequest_Other", t)
                                if (!isAutoTrigger) viewModel.showToastMessage("无法唤起系统回收站，请到系统相册手动清理")
                            }
                        }
                    }
                },
                onRequestLegacyConfirm = { taskIds, deletableUris ->
                    if (lifecycleOwner.lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED) &&
                        deletableUris.isNotEmpty()
                    ) {
                        legacyDeleteRequest = taskIds to deletableUris
                    }
                }
            )
        }
    }

    // 监听自动清理源视频队列：仅在当前无活跃回收站/删除弹窗时消费，防止连续完成任务相互覆盖回调
    LaunchedEffect(uiState.pendingAutoCleanTasks, pendingTrashBatch, legacyDeleteRequest) {
        val batch = uiState.pendingAutoCleanTasks
        if (batch.isNotEmpty() && pendingTrashBatch == null && legacyDeleteRequest == null) {
            viewModel.consumePendingAutoCleanTasks()
            triggerBatchCleanSourceVideos(batch, true)
        }
    }

    val seekExoToEditedMs: (Long) -> Unit = { editedMs ->
        val state = viewModel.uiState.value
        state.mapEditedToSource(editedMs)?.let { m ->
            val segDurMs = state.segments.getOrNull(m.segmentIndex)?.durationMs ?: Long.MAX_VALUE
            // 避免 seek 到精确段尾 EOS 触发 Media3 1.8.0 Scrubbing/Transition 边界状态异常
            val safeOffsetMs = m.offsetInSegmentMs.coerceIn(0L, (segDurMs - 20L).coerceAtLeast(0L))
            runWithPlayer { player ->
                if (m.segmentIndex in 0 until player.mediaItemCount) {
                    player.seekTo(m.segmentIndex, safeOffsetMs)
                }
            }
        }
    }

    val seekAndUpdateEditedPosition: (Long) -> Unit = { targetEditedMs ->
        val state = viewModel.uiState.value
        val clamped = targetEditedMs.coerceIn(0L, state.editedDurationMs.coerceAtLeast(0L))
        viewModel.updateEditedPosition(clamped, syncSelectedToPlayhead = true)
        seekExoToEditedMs(clamped)
    }

    // 拖动期间 55ms 跳转合并节流：始终仅消费最新目标位置，避免高频 seekTo 打断正在解码的帧
    LaunchedEffect(exoPlayer) {
        scrubSeekFlow
            .filterNotNull()
            .collect { targetMs ->
                if (isScrubbing) {
                    seekExoToEditedMs(targetMs)
                    delay(SCRUB_SEEK_THROTTLE_MS)
                }
            }
    }

    val startScrub: () -> Unit = {
        if (!isScrubbing && !isPlayerReleased) {
            val state = viewModel.uiState.value
            wasPlayingBeforeScrub = runCatching { exoPlayer.isPlaying }.getOrDefault(false)
            runWithPlayer { it.pause() }
            scrubbingPositionMs = state.editedPositionMs
            isScrubbing = true
            viewModel.setScrubbing(true)
            // Media3 1.8.0 在多段 MediaItem 播放列表开启 ScrubbingMode 跨段拖动时，
            // 内部 SEEK_ADJUSTMENT 易触发 ExoPlayerImpl.evaluateMediaItemTransitionReason(2379) IllegalStateException；
            // 因此仅在单段时启用原生 ScrubbingMode（且不同时覆写 SeekParameters），多段时改用 CLOSEST_SYNC + 节流，丝滑且零崩溃。
            if (state.segments.size == 1) {
                runWithPlayer {
                    it.setScrubbingModeEnabled(true)
                    isExoScrubbingModeOn = true
                }
            } else {
                runWithPlayer { it.setSeekParameters(SeekParameters.CLOSEST_SYNC) }
            }
        }
    }

    val updateScrub: (Long) -> Unit = { editedMs ->
        val clamped = editedMs.coerceIn(0L, viewModel.uiState.value.editedDurationMs.coerceAtLeast(0L))
        scrubbingPositionMs = clamped
        scrubSeekFlow.value = clamped
    }

    val finishScrub: (Long) -> Unit = { editedMs ->
        val state = viewModel.uiState.value
        val clamped = editedMs.coerceIn(0L, state.editedDurationMs.coerceAtLeast(0L))
        scrubSeekFlow.value = null
        scrubbingPositionMs = clamped
        runWithPlayer { player ->
            if (isExoScrubbingModeOn) {
                player.setScrubbingModeEnabled(false)
                isExoScrubbingModeOn = false
            }
            player.setSeekParameters(SeekParameters.EXACT)
        }
        viewModel.updateEditedPosition(clamped, syncSelectedToPlayhead = true)
        seekExoToEditedMs(clamped)
        val shouldResume = wasPlayingBeforeScrub
        wasPlayingBeforeScrub = false
        isScrubbing = false
        viewModel.setScrubbing(false)
        if (!isPlayerReleased && shouldResume && clamped < state.editedDurationMs - 50L) {
            runWithPlayer { it.play() }
        }
    }

    // 防误触系统侧滑返回：有剪辑进度时二次确认，防止滑时间轴时误退丢失工程
    BackHandler(enabled = hasUnsavedEdits) {
        runWithPlayer { it.pause() }
        showExitConfirmDialog = true
    }

    DisposableEffect(exoPlayer, lifecycleOwner) {
        val playerListener = object : Player.Listener {
            override fun onIsPlayingChanged(isPlaying: Boolean) {
                viewModel.updateIsPlaying(isPlaying)
            }

            override fun onPlaybackStateChanged(playbackState: Int) {
                if (playbackState == Player.STATE_ENDED && !isScrubbing) {
                    viewModel.updateIsPlaying(false)
                    viewModel.updateEditedPosition(
                        viewModel.uiState.value.editedDurationMs,
                        syncSelectedToPlayhead = true
                    )
                }
            }

            override fun onPlayerError(error: androidx.media3.common.PlaybackException) {
                CrashLogger.recordNonFatal("ExoPlayerError", error)
                viewModel.updateIsPlaying(false)
            }
        }
        exoPlayer.addListener(playerListener)

        val lifecycleObserver = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                viewModel.setAppForegroundState(true)
            } else if (event == Lifecycle.Event.ON_PAUSE) {
                viewModel.setAppForegroundState(false)
                scrubSeekFlow.value = null
                wasPlayingBeforeScrub = false
                isScrubbing = false
                viewModel.setScrubbing(false)
                runWithPlayer {
                    it.pause()
                    if (isExoScrubbingModeOn) {
                        it.setScrubbingModeEnabled(false)
                        isExoScrubbingModeOn = false
                    }
                    it.setSeekParameters(SeekParameters.EXACT)
                }
            } else if (event == Lifecycle.Event.ON_STOP) {
                viewModel.flushDraftImmediately()
                viewModel.performAutoCleanOnExitIfEnabled()
            }
        }
        lifecycleOwner.lifecycle.addObserver(lifecycleObserver)

        onDispose {
            isPlayerReleased = true
            isExoScrubbingModeOn = false
            playerRef.value = null
            lifecycleOwner.lifecycle.removeObserver(lifecycleObserver)
            runCatching { exoPlayer.removeListener(playerListener) }
            runCatching { exoPlayer.release() }
        }
    }

    // 通过 ExoPlayer 多 MediaItem + ClippingConfiguration 构建无缝跨视频播放列表，自动跳过已删段落
    val playlistSignature = remember(uiState.segments) {
        uiState.segments.map { Triple(it.id, it.startUs, it.endUs) }
    }

    LaunchedEffect(playlistSignature) {
        val segments = uiState.segments
        if (segments.isEmpty()) {
            runWithPlayer {
                if (isExoScrubbingModeOn) {
                    it.setScrubbingModeEnabled(false)
                    isExoScrubbingModeOn = false
                }
                it.stop()
                it.clearMediaItems()
            }
        } else {
            val mediaItems = segments.map { seg ->
                val safeStartUs = seg.startUs.coerceAtLeast(0L)
                val safeEndUs = seg.endUs.coerceAtLeast(safeStartUs + 1_000L)
                MediaItem.Builder()
                    .setMediaId(seg.id.toString())
                    .setUri(seg.sourceUri)
                    .setClippingConfiguration(
                        MediaItem.ClippingConfiguration.Builder()
                            .setStartPositionUs(safeStartUs)
                            .setEndPositionUs(safeEndUs)
                            .build()
                    )
                    .build()
            }
            val mapping = uiState.mapEditedToSource(uiState.editedPositionMs)
            val startIndex = (mapping?.segmentIndex ?: 0).coerceIn(0, mediaItems.lastIndex)
            val segDurMs = segments[startIndex].durationMs.coerceAtLeast(1L)
            val startOffsetMs = (mapping?.offsetInSegmentMs ?: 0L).coerceIn(0L, (segDurMs - 20L).coerceAtLeast(0L))
            runWithPlayer { player ->
                val wasPlaying = player.isPlaying
                if (isExoScrubbingModeOn) {
                    player.setScrubbingModeEnabled(false)
                    isExoScrubbingModeOn = false
                }
                player.setSeekParameters(SeekParameters.EXACT)
                player.setMediaItems(mediaItems, startIndex, startOffsetMs)
                player.prepare()
                player.playWhenReady = wasPlaying
            }
        }
    }

    // 同步静音（原声）状态
    LaunchedEffect(uiState.isMuted) {
        runWithPlayer { it.volume = if (uiState.isMuted) 0f else 1f }
    }

    // 播放预览循环：拖动期间暂停用 player.currentPosition 反推覆盖 UI
    LaunchedEffect(uiState.isPlaying, playlistSignature) {
        while (uiState.isPlaying && !isPlayerReleased) {
            if (!isScrubbing) {
                val state = viewModel.uiState.value
                val segments = state.segments
                if (segments.isEmpty()) {
                    runWithPlayer { it.pause() }
                    break
                }
                runWithPlayer { player ->
                    val itemIdx = player.currentMediaItemIndex.coerceIn(0, segments.lastIndex)
                    var prefixMs = 0L
                    for (i in 0 until itemIdx) {
                        prefixMs += segments[i].durationMs
                    }
                    val inClipMs = player.currentPosition.coerceIn(0L, segments[itemIdx].durationMs.coerceAtLeast(0L))
                    viewModel.updateEditedPosition(prefixMs + inClipMs, syncSelectedToPlayhead = true)
                }
            }
            delay(45L)
        }
    }

    // 轻量提示
    LaunchedEffect(uiState.toastMessage) {
        val msg = uiState.toastMessage
        if (!msg.isNullOrBlank()) {
            Toast.makeText(context, msg, Toast.LENGTH_SHORT).show()
            viewModel.consumeToast()
        }
    }

    val requestPermissionLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestMultiplePermissions()
    ) {
        val (hasAccess, isPartial) = checkVideoReadAccess(context)
        hasVideoReadPermission = hasAccess
        isPartialVideoAccess = isPartial
        permissionVersion++
        if (!hasAccess) {
            Toast.makeText(context, "未授予视频读取权限，也可使用「SAF」选择视频", Toast.LENGTH_SHORT).show()
        }
    }

    // 备用系统文件选择器（SAF 支持单选或多选）
    val openSafLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenMultipleDocuments()
    ) { uris ->
        if (uris.isNotEmpty()) {
            uris.forEach { uri ->
                runCatching {
                    context.contentResolver.takePersistableUriPermission(
                        uri,
                        Intent.FLAG_GRANT_READ_URI_PERMISSION
                    )
                }
            }
            if (isAppendPickerMode && uiState.primaryVideoInfo != null) {
                viewModel.appendVideosToTimeline(uris)
            } else {
                viewModel.loadNewProjectVideos(uris)
            }
        }
    }

    val openLocalPicker: (appendMode: Boolean) -> Unit = { appendMode ->
        runWithPlayer { it.pause() }
        isAppendPickerMode = appendMode
        pickerOpenSession++
        val (hasAccess, isPartial) = checkVideoReadAccess(context)
        hasVideoReadPermission = hasAccess
        isPartialVideoAccess = isPartial
        showLocalPickerDialog = true
        if (!hasAccess) {
            requestPermissionLauncher.launch(requiredVideoPermissions())
        }
    }

    Scaffold(
        containerColor = MaterialTheme.colorScheme.background,
        bottomBar = {
            EditorToolBar(
                hasVideo = uiState.primaryVideoInfo != null,
                exportMode = uiState.exportMode,
                segmentCount = uiState.segments.size,
                editedDurationMs = uiState.editedDurationMs,
                estimatedOutputBytes = uiState.estimatedOutputBytes,
                isFineTuneExpanded = showFineTuneBar,
                canSplit = uiState.canSplit,
                canDelete = uiState.canDelete,
                canExport = uiState.primaryVideoInfo != null &&
                    uiState.segments.isNotEmpty() &&
                    !uiState.isLoadingVideo,
                onSplit = {
                    runWithPlayer { it.pause() }
                    val snappedEditedMs = viewModel.splitAtPlayhead()
                    if (snappedEditedMs != null) {
                        haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                        seekExoToEditedMs(snappedEditedMs)
                    }
                },
                onDelete = {
                    runWithPlayer { it.pause() }
                    viewModel.deleteSelectedSegment()
                },
                onToggleFineTune = {
                    showFineTuneBar = !showFineTuneBar
                },
                onOpenToolsSheet = {
                    runWithPlayer { it.pause() }
                    showToolsSheet = true
                },
                onOpenReorderSheet = {
                    runWithPlayer { it.pause() }
                    showReorderSheet = true
                },
                onExport = {
                    // 注意：不暂停前台 ExoPlayer，保持边剪边导立即可操作
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU && !askedNotificationPermission) {
                        val granted = ContextCompat.checkSelfPermission(
                            context,
                            Manifest.permission.POST_NOTIFICATIONS
                        ) == PackageManager.PERMISSION_GRANTED
                        if (!granted) {
                            askedNotificationPermission = true
                            requestNotificationPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
                        }
                    }
                    viewModel.enqueueCurrentExport()
                }
            )
        }
    ) { innerPadding ->
        val activeQueueCount = remember(exportTasks) {
            exportTasks.count {
                it.status == ExportTaskStatus.RUNNING || it.status == ExportTaskStatus.QUEUED
            }
        }

        val togglePlayback: () -> Unit = {
            runWithPlayer { player ->
                if (player.isPlaying) {
                    player.pause()
                } else {
                    if (isExoScrubbingModeOn) {
                        player.setScrubbingModeEnabled(false)
                        isExoScrubbingModeOn = false
                    }
                    player.setSeekParameters(SeekParameters.EXACT)
                    val curPos = viewModel.uiState.value.editedPositionMs
                    val startPos = if (curPos >= uiState.editedDurationMs - 50L) 0L else curPos
                    seekAndUpdateEditedPosition(startPos)
                    player.play()
                }
            }
        }

        Box(
            modifier = Modifier
                .fillMaxSize()
                .statusBarsPadding()
                .padding(innerPadding)
        ) {
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(horizontal = 10.dp, vertical = 4.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                val activeSourceCount = remember(uiState.segments) {
                    uiState.segments.map { it.sourceUri }.distinct().size
                }

                // 1. 极简单行顶栏（~42dp，释放 ~100dp 空间给主预览区）
                VideoInfoHeader(
                    primaryVideo = uiState.primaryVideoInfo,
                    sourceCount = activeSourceCount,
                    exportMode = uiState.exportMode,
                    outlierSegmentCount = uiState.specAnalysis.outlierSegmentCount,
                    isLoading = uiState.isLoadingVideo,
                    exportTasks = exportTasks,
                    recentAllCompletedHighlight = uiState.recentAllCompletedHighlight,
                    onOpenSpecOutlierSheet = viewModel::openSpecOutlierSheet,
                    onOpenVideoInfoDialog = { showVideoInfoDialog = true },
                    onOpenExportQueue = viewModel::openExportQueueSheet,
                    onOpenSettings = viewModel::openSettingsSheet,
                    onOpenLocalPickerNew = { openLocalPicker(false) }
                )

                if (uiState.primaryVideoInfo == null) {
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .weight(1f),
                        contentAlignment = Alignment.Center
                    ) {
                        Surface(
                            shape = RoundedCornerShape(16.dp),
                            color = MaterialTheme.colorScheme.surfaceVariant,
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(16.dp))
                                .clickable(
                                    enabled = !uiState.isLoadingVideo,
                                    onClick = { openLocalPicker(false) }
                                )
                        ) {
                            Column(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(horizontal = 20.dp, vertical = 40.dp),
                                horizontalAlignment = Alignment.CenterHorizontally,
                                verticalArrangement = Arrangement.spacedBy(10.dp)
                            ) {
                                Text(
                                    text = "点击此处选择本地视频（支持任意规格自由合并）",
                                    style = MaterialTheme.typography.titleMedium,
                                    fontWeight = FontWeight.SemiBold,
                                    color = MaterialTheme.colorScheme.onSurface
                                )
                                Text(
                                    text = "同规格自动极速无损直拷 · 异规格自动后台硬件转码兼容合并，\n" +
                                        "支持边剪边导队列，切后台或锁屏不中断。",
                                    style = MaterialTheme.typography.bodySmall,
                                    textAlign = TextAlign.Center,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                        }
                    }
                } else {
                    // 2. 大主视频预览区（weight(1f) + heightIn(min = 240.dp)，点击画面切换播放/暂停，底边 3dp 极细进度条，右下角全屏按钮）
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .weight(1f)
                            .heightIn(min = 240.dp)
                            .clip(RoundedCornerShape(12.dp))
                            .background(Color.Black)
                            .clickable(onClick = togglePlayback),
                        contentAlignment = Alignment.Center
                    ) {
                        AndroidView(
                            factory = { ctx ->
                                PlayerView(ctx).apply {
                                    useController = false
                                    resizeMode = AspectRatioFrameLayout.RESIZE_MODE_FIT
                                    layoutParams = FrameLayout.LayoutParams(
                                        ViewGroup.LayoutParams.MATCH_PARENT,
                                        ViewGroup.LayoutParams.MATCH_PARENT
                                    )
                                    if (!isPlayerReleased && !showFullscreenPreview) {
                                        player = exoPlayer
                                    }
                                }
                            },
                            update = { view ->
                                val target = if (isPlayerReleased || showFullscreenPreview) null else exoPlayer
                                if (view.player !== target) {
                                    runCatching { view.player = target }
                                }
                            },
                            onRelease = { view ->
                                runCatching { view.player = null }
                            },
                            modifier = Modifier
                                .matchParentSize()
                                .graphicsLayer {
                                    rotationZ = uiState.extraRotationDegrees.toFloat()
                                }
                        )

                        if (uiState.isCropMode || uiState.hasActiveCrop) {
                            val (srcW, srcH) = uiState.rotatedSourceResolution
                            VideoCropOverlay(
                                cropRect = uiState.cropRect,
                                sourceWidth = srcW,
                                sourceHeight = srcH,
                                interactive = uiState.isCropMode,
                                onCropRectChange = viewModel::updateCropRect,
                                modifier = Modifier.matchParentSize()
                            )
                        }

                        // 预览区顶部状态胶囊：无损旋转 + 已裁剪（点击重新调整 / 右侧 × 一键取消）
                        if (uiState.extraRotationDegrees != 0 || (uiState.hasActiveCrop && !uiState.isCropMode)) {
                            Row(
                                modifier = Modifier
                                    .align(Alignment.TopStart)
                                    .padding(8.dp),
                                horizontalArrangement = Arrangement.spacedBy(6.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                if (uiState.extraRotationDegrees != 0) {
                                    Surface(
                                        shape = RoundedCornerShape(8.dp),
                                        color = Color.Black.copy(alpha = 0.65f)
                                    ) {
                                        Text(
                                            text = "↻ +${uiState.extraRotationDegrees}°",
                                            style = MaterialTheme.typography.labelSmall,
                                            fontWeight = FontWeight.SemiBold,
                                            color = Color(0xFF38BDF8),
                                            modifier = Modifier.padding(horizontal = 8.dp, vertical = 3.dp)
                                        )
                                    }
                                }
                                if (uiState.hasActiveCrop && !uiState.isCropMode) {
                                    val outRes = uiState.croppedOutputResolution
                                    val cropTag = if (outRes != null) {
                                        "✂ 已裁剪 ${outRes.first}×${outRes.second}"
                                    } else {
                                        "✂ 已裁剪"
                                    }
                                    Surface(
                                        shape = RoundedCornerShape(8.dp),
                                        color = Color(0xCC451A03)
                                    ) {
                                        Row(
                                            verticalAlignment = Alignment.CenterVertically,
                                            modifier = Modifier.padding(horizontal = 6.dp, vertical = 3.dp)
                                        ) {
                                            Text(
                                                text = cropTag,
                                                style = MaterialTheme.typography.labelSmall,
                                                fontWeight = FontWeight.Bold,
                                                color = Color(0xFFF59E0B),
                                                modifier = Modifier
                                                    .clip(RoundedCornerShape(4.dp))
                                                    .clickable {
                                                        runWithPlayer { it.pause() }
                                                        viewModel.enterCropMode()
                                                    }
                                                    .padding(horizontal = 2.dp)
                                            )
                                            Text(
                                                text = " ✕",
                                                style = MaterialTheme.typography.labelSmall,
                                                fontWeight = FontWeight.Bold,
                                                color = Color.White.copy(alpha = 0.85f),
                                                modifier = Modifier
                                                    .clip(RoundedCornerShape(4.dp))
                                                    .clickable { viewModel.resetCrop() }
                                                    .padding(horizontal = 3.dp)
                                            )
                                        }
                                    }
                                }
                            }
                        }

                        // 右下角半透明全屏预览按钮（裁剪模式下隐藏避免遮挡右下角手柄）
                        if (!uiState.isCropMode) {
                            Surface(
                                shape = RoundedCornerShape(8.dp),
                                color = Color.Black.copy(alpha = 0.55f),
                                modifier = Modifier
                                    .align(Alignment.BottomEnd)
                                    .padding(end = 8.dp, bottom = 10.dp)
                                    .clip(RoundedCornerShape(8.dp))
                                    .clickable { showFullscreenPreview = true }
                            ) {
                                Text(
                                    text = "⛶ 全屏",
                                    style = MaterialTheme.typography.labelSmall,
                                    fontWeight = FontWeight.SemiBold,
                                    color = Color.White,
                                    modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp)
                                )
                            }
                        }

                        // 紧贴预览区底边的 3dp 极细播放进度指示条
                        val safeDur = uiState.editedDurationMs.coerceAtLeast(1L)
                        val curPos = if (isScrubbing) scrubbingPositionMs else uiState.editedPositionMs
                        val progressFraction = (curPos.toFloat() / safeDur.toFloat()).coerceIn(0f, 1f)
                        LinearProgressIndicator(
                            progress = { progressFraction },
                            color = Color(0xFFFACC15),
                            trackColor = Color.White.copy(alpha = 0.2f),
                            modifier = Modifier
                                .align(Alignment.BottomCenter)
                                .fillMaxWidth()
                                .height(3.dp)
                        )
                    }

                    // 裁剪模式专属控制栏（实时分辨率 + 9:16/3:4/1:1/自由 + 自动去黑边 + 重置 + 完成）
                    if (uiState.isCropMode) {
                        val (srcW, srcH) = uiState.rotatedSourceResolution
                        CropEditorControlBar(
                            sourceWidth = srcW,
                            sourceHeight = srcH,
                            cropRect = uiState.cropRect,
                            isAutoDetecting = uiState.isAutoDetectingCrop,
                            onApplyPreset = viewModel::applyCropPreset,
                            onAutoDetectBlackBars = {
                                val curMs = if (isScrubbing) scrubbingPositionMs else viewModel.uiState.value.editedPositionMs
                                viewModel.autoDetectCropBlackBars(curMs)
                            },
                            onReset = { viewModel.resetCrop(exitAfter = false) },
                            onDone = viewModel::exitCropMode
                        )
                    }

                    // 3. 单行紧凑播控 + 关键帧步进栏（~38dp，将原 5 行收口为 1 行）
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(38.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(4.dp)
                    ) {
                        CompactActionBtn(
                            label = "↶",
                            enabled = uiState.canUndo,
                            onClick = {
                                runWithPlayer { it.pause() }
                                viewModel.undo()
                            }
                        )
                        CompactActionBtn(
                            label = "↷",
                            enabled = uiState.canRedo,
                            onClick = {
                                runWithPlayer { it.pause() }
                                viewModel.redo()
                            }
                        )
                        CompactActionBtn(
                            label = "⏮",
                            enabled = true,
                            onClick = {
                                runWithPlayer {
                                    it.pause()
                                    if (isExoScrubbingModeOn) {
                                        it.setScrubbingModeEnabled(false)
                                        isExoScrubbingModeOn = false
                                    }
                                    it.setSeekParameters(SeekParameters.EXACT)
                                }
                                val currentMs = if (isScrubbing) scrubbingPositionMs else viewModel.uiState.value.editedPositionMs
                                viewModel.stepToPreviousKeyframe(currentMs)?.let { targetMs ->
                                    seekAndUpdateEditedPosition(targetMs)
                                }
                            }
                        )

                        PlaybackTimePill(
                            isPlaying = uiState.isPlaying,
                            editedDurationMs = uiState.editedDurationMs,
                            positionProvider = {
                                if (isScrubbing) scrubbingPositionMs else uiState.editedPositionMs
                            },
                            onTogglePlay = togglePlayback,
                            modifier = Modifier.weight(1f)
                        )

                        CompactActionBtn(
                            label = "⏭",
                            enabled = true,
                            onClick = {
                                runWithPlayer {
                                    it.pause()
                                    if (isExoScrubbingModeOn) {
                                        it.setScrubbingModeEnabled(false)
                                        isExoScrubbingModeOn = false
                                    }
                                    it.setSeekParameters(SeekParameters.EXACT)
                                }
                                val currentMs = if (isScrubbing) scrubbingPositionMs else viewModel.uiState.value.editedPositionMs
                                viewModel.stepToNextKeyframe(currentMs)?.let { targetMs ->
                                    seekAndUpdateEditedPosition(targetMs)
                                }
                            }
                        )
                        CompactActionBtn(
                            label = if (uiState.isMuted) "🔇" else "🔊",
                            enabled = true,
                            onClick = viewModel::toggleMute
                        )
                    }

                    // 4. 按需折叠的亚秒级精调栏（点击底部「精调」时临时展开，再点即收起）
                    AnimatedVisibility(visible = showFineTuneBar) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(5.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            val nudgeBy: (Long) -> Unit = { deltaMs ->
                                runWithPlayer {
                                    it.pause()
                                    if (isExoScrubbingModeOn) {
                                        it.setScrubbingModeEnabled(false)
                                        isExoScrubbingModeOn = false
                                    }
                                    it.setSeekParameters(SeekParameters.EXACT)
                                }
                                seekAndUpdateEditedPosition(viewModel.uiState.value.editedPositionMs + deltaMs)
                            }
                            NudgeChip("-5秒", Modifier.weight(1f)) { nudgeBy(-5_000L) }
                            NudgeChip("-1秒", Modifier.weight(1f)) { nudgeBy(-1_000L) }
                            NudgeChip("-0.2秒", Modifier.weight(1.1f)) { nudgeBy(-200L) }
                            NudgeChip("+0.2秒", Modifier.weight(1.1f)) { nudgeBy(200L) }
                            NudgeChip("+1秒", Modifier.weight(1f)) { nudgeBy(1_000L) }
                            NudgeChip("+5秒", Modifier.weight(1f)) { nudgeBy(5_000L) }
                        }
                    }

                    // 5. 剪映风格多视频胶片时间轴（双指缩放 + L1/L2 缩略图视口懒加载 + 无损关键帧对齐虚线提示）
                    FilmstripTimeline(
                        segments = uiState.segments,
                        isMultiSource = activeSourceCount > 1,
                        selectedSegmentId = uiState.selectedSegmentId,
                        editedDurationMs = uiState.editedDurationMs,
                        isExternalScrubbing = isScrubbing,
                        isScrubbingFlow = viewModel.isScrubbing,
                        editedPositionMsProvider = {
                            if (isScrubbing) scrubbingPositionMs else uiState.editedPositionMs
                        },
                        losslessSyncHintProvider = {
                            val curMs = if (isScrubbing) scrubbingPositionMs else uiState.editedPositionMs
                            uiState.computeLosslessSyncHint(curMs)
                        },
                        keyframesByUri = uiState.keyframesByUri,
                        smartKeyframesByUri = remember(uiState.smartKeyframesByUri, uiState.smartKeyframeLevel) {
                            uiState.smartKeyframesByUri.mapValues { (_, res) ->
                                res.forLevel(uiState.smartKeyframeLevel)
                            }
                        },
                        smartResultsByUri = uiState.smartKeyframesByUri,
                        smartKeyframeLevel = uiState.smartKeyframeLevel,
                        isSmartAnalyzing = uiState.isSmartAnalyzing,
                        smartAnalyzeProgressPercent = uiState.smartAnalyzeProgressPercent,
                        smartFilteredCount = uiState.smartFilteredKeyframeCount,
                        smartTotalCount = uiState.smartTotalKeyframeCount,
                        snapToKeyframeEnabled = uiState.snapToKeyframeEnabled,
                        isCompatibleTranscodeMode = uiState.exportMode == ExportMode.COMPATIBLE_TRANSCODE,
                        onCycleSmartKeyframeLevel = viewModel::cycleSmartKeyframeLevel,
                        onToggleSnapToKeyframe = viewModel::toggleSnapToKeyframe,
                        dpPerSecond = uiState.dpPerSecond,
                        onDpPerSecondChange = viewModel::setDpPerSecond,
                        onSelectSegment = { segId ->
                            runWithPlayer {
                                it.pause()
                                if (isExoScrubbingModeOn) {
                                    it.setScrubbingModeEnabled(false)
                                    isExoScrubbingModeOn = false
                                }
                                it.setSeekParameters(SeekParameters.EXACT)
                            }
                            viewModel.selectSegment(segId)?.let { (idx, offsetMs) ->
                                runWithPlayer {
                                    if (it.mediaItemCount > idx && idx >= 0) it.seekTo(idx, offsetMs.coerceAtLeast(0L))
                                }
                            }
                        },
                        onAppendVideoClick = { openLocalPicker(true) },
                        onScrubStart = startScrub,
                        onScrubPosition = updateScrub,
                        onScrubFinished = finishScrub
                    )
                }
            }

            // 提交导出后的底部 5 秒非阻塞快捷切换浮条（「选下一个视频」/「留在此页微调」+ 自动清理源视频状态）
            EnqueuedQuickSwitchBanner(
                visible = uiState.showQuickSwitchBanner,
                activeQueueCount = activeQueueCount,
                autoCleanSourceAfterExport = uiState.autoCleanSourceAfterExport,
                onToggleAutoCleanSourceAfterExport = viewModel::setAutoCleanSourceAfterExport,
                onPickNextVideo = {
                    runWithPlayer {
                        it.pause()
                        it.stop()
                        it.clearMediaItems()
                    }
                    viewModel.resetEditorForNextVideo()
                    openLocalPicker(false)
                },
                onStayHere = viewModel::dismissQuickSwitchBanner,
                modifier = Modifier
                    .align(Alignment.BottomCenter)
                    .padding(horizontal = 12.dp, vertical = 8.dp)
            )
        }
    }

    // 应用内本地视频浏览器（每次打开强制刷新 MediaStore / 支持正倒序与按名排序 / 置顶「无损剪辑」目录）
    if (showLocalPickerDialog) {
        LocalVideoPickerDialog(
            openSessionId = pickerOpenSession,
            isAppendMode = isAppendPickerMode,
            hasPermission = hasVideoReadPermission,
            isPartialAccess = isPartialVideoAccess,
            permissionVersion = permissionVersion,
            onRequestPermission = {
                requestPermissionLauncher.launch(requiredVideoPermissions())
            },
            onConfirmSelection = { selectedItems ->
                showLocalPickerDialog = false
                val uris = selectedItems.map { it.contentUri }
                if (isAppendPickerMode && uiState.primaryVideoInfo != null) {
                    viewModel.appendVideosToTimeline(uris)
                } else {
                    viewModel.loadNewProjectVideos(uris)
                }
            },
            onFallbackSaf = {
                openSafLauncher.launch(arrayOf("video/mp4", "video/*"))
            },
            onDismiss = { showLocalPickerDialog = false }
        )
    }

    // 封面预览与管理弹窗
    if (showCoverDialog) {
        CoverPreviewDialog(
            coverBitmap = uiState.coverPreviewBitmap,
            coverKeyframeUs = uiState.coverKeyframeUs,
            currentEditedTimeText = FormatUtils.formatTimePrecise(uiState.editedPositionMs),
            onSetCurrentFrameAsCover = viewModel::setCoverFromCurrentPlayhead,
            onClearCover = viewModel::clearCover,
            onDismiss = { showCoverDialog = false }
        )
    }

    // 退出剪辑二次确认弹窗（防全屏手势侧滑误退）
    if (showExitConfirmDialog) {
        AlertDialog(
            onDismissRequest = { showExitConfirmDialog = false },
            shape = RoundedCornerShape(18.dp),
            title = { Text("退出当前剪辑？", fontWeight = FontWeight.Bold) },
            text = { Text("当前有尚未导出的剪辑片段，直接退出将清空本次前台剪辑进度（已加入后台队列的导出任务仍会继续完成）。") },
            confirmButton = {
                TextButton(
                    onClick = {
                        showExitConfirmDialog = false
                        (context as? Activity)?.finish()
                    }
                ) {
                    Text("确认退出", color = MaterialTheme.colorScheme.error)
                }
            },
            dismissButton = {
                Button(
                    onClick = { showExitConfirmDialog = false },
                    shape = RoundedCornerShape(10.dp)
                ) {
                    Text("继续剪辑")
                }
            }
        )
    }

    // 顶部「导出任务」胶囊点击弹出的非阻塞导出任务队列抽屉（ModalBottomSheet）
    if (uiState.showExportQueueSheet) {
        ExportQueueBottomSheet(
            tasks = exportTasks,
            thermalState = thermalState,
            autoCleanSourceAfterExport = uiState.autoCleanSourceAfterExport,
            onToggleAutoCleanSourceAfterExport = viewModel::setAutoCleanSourceAfterExport,
            onResumeFromThermalPause = viewModel::resumeQueueFromThermalPause,
            onCancelRunningTask = viewModel::cancelExportTask,
            onRemoveQueuedTask = viewModel::removeQueuedExportTask,
            onClearFinishedTasks = viewModel::clearFinishedExportTasks,
            onPlayOutput = { result ->
                runWithPlayer { it.pause() }
                val mime = if (result.exportAction == ExportAction.AUDIO_ONLY_M4A) "audio/mp4" else "video/mp4"
                val playIntent = Intent(Intent.ACTION_VIEW).apply {
                    setDataAndType(result.outputUri, mime)
                    addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                }
                val launched = runCatching {
                    context.startActivity(Intent.createChooser(playIntent, "选择播放器播放"))
                }.isSuccess
                if (!launched) {
                    Toast.makeText(context, "未找到可用的媒体播放器，请到文件管理查看", Toast.LENGTH_SHORT).show()
                }
            },
            onCleanSourceVideos = { task ->
                triggerBatchCleanSourceVideos(listOf(task), false)
            },
            onCleanAllCompletedSources = { completedTasks ->
                triggerBatchCleanSourceVideos(completedTasks, false)
            },
            onViewSessionLogs = { showSessionLogDialog = true },
            onDismiss = viewModel::closeExportQueueSheet
        )
    }

    // 导出与隐私设置底部抽屉（视频导出相册 + 一键清痕 + 退出自动清痕 + 导出后自动清理源视频）
    if (uiState.showSettingsSheet) {
        SettingsBottomSheet(
            exportAlbumDisplayName = uiState.exportAlbumDisplayName,
            exportAlbumRelativePath = uiState.exportAlbumRelativePath,
            isCustomExportAlbum = uiState.isCustomExportAlbum,
            privateCacheSizeBytes = uiState.privateCacheSizeBytes,
            isCleaningCache = uiState.isCleaningCache,
            autoCleanOnExit = uiState.autoCleanOnExit,
            autoCleanSourceAfterExport = uiState.autoCleanSourceAfterExport,
            hdrToSdrEnabled = uiState.hdrToSdrEnabled,
            onOpenExportAlbumPicker = viewModel::openExportAlbumPickerSheet,
            onResetDefaultExportAlbum = viewModel::resetExportAlbumToDefault,
            onCleanCachesAndRecords = viewModel::cleanAllCachesAndRecords,
            onToggleAutoCleanOnExit = viewModel::setAutoCleanOnExit,
            onToggleAutoCleanSourceAfterExport = viewModel::setAutoCleanSourceAfterExport,
            onToggleHdrToSdr = viewModel::setHdrToSdrEnabled,
            onViewSessionLogs = { showSessionLogDialog = true },
            onViewLastCrashLog = viewModel::openLastCrashLogFromSettings,
            onDismiss = viewModel::closeSettingsSheet
        )
    }

    if (showSessionLogDialog) {
        SessionLogDialog(
            onDismiss = { showSessionLogDialog = false }
        )
    }

    // 「选择视频导出相册」底部抽屉（列出本机 Movies/ 与 DCIM/ 相册 + 支持新建相册与恢复默认）
    if (uiState.showAlbumPickerSheet) {
        ExportAlbumPickerBottomSheet(
            albums = uiState.writableAlbums,
            isLoading = uiState.isLoadingAlbums,
            selectedRelativePath = uiState.exportAlbumRelativePath,
            onSelectAlbum = viewModel::selectExportAlbum,
            onCreateNewAlbum = viewModel::createAndSelectExportAlbum,
            onResetDefaultAlbum = viewModel::resetExportAlbumToDefault,
            onDismiss = viewModel::closeExportAlbumPickerSheet
        )
    }

    // 崩溃日志展示与一键复制弹窗（下次启动自动检测或设置页随时查看）
    uiState.crashLogDialogContent?.let { fullCrashLog ->
        CrashReportDialog(
            title = uiState.crashLogDialogTitle.ifBlank { "检测到上次意外闪退" },
            fullLog = fullCrashLog,
            onCopyFullLog = {
                val copied = runCatching {
                    val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                    cm?.setPrimaryClip(ClipData.newPlainText("LosslessVideoCutter Crash Log", fullCrashLog))
                    cm != null
                }.getOrDefault(false)
                viewModel.showToastMessage(
                    if (copied) "已复制完整崩溃日志到剪贴板" else "复制失败，请重试"
                )
            },
            onClearLog = viewModel::clearCrashLog,
            onDismiss = viewModel::dismissCrashLogDialog
        )
    }

    // 异类视频规格差异处理底部抽屉（一键移出异类 / 按规格自动拆分无损任务）
    if (uiState.showSpecOutlierSheet) {
        SpecOutlierBottomSheet(
            analysis = uiState.specAnalysis,
            onRemoveOutliers = {
                runWithPlayer { it.pause() }
                viewModel.removeOutlierSegments()
            },
            onSplitBySpecToQueue = viewModel::enqueueSplitBySpecTasks,
            onDismiss = viewModel::closeSpecOutlierSheet
        )
    }

    // 入队前存储空间双份预检不足拦截弹窗
    uiState.storagePrecheckAlert?.let { precheck ->
        StorageInsufficientDialog(
            result = precheck,
            onDismiss = viewModel::dismissStoragePrecheckDialog
        )
    }

    // 冷启动未完成剪辑草稿恢复弹窗（若同时存在崩溃日志弹窗，优先展示崩溃日志，关闭后再弹出草稿恢复）
    if (uiState.crashLogDialogContent == null) {
        uiState.pendingDraft?.let { draft ->
            DraftRecoveryDialog(
                draft = draft,
                onRestore = viewModel::restorePendingDraft,
                onDiscard = viewModel::discardPendingDraft
            )
        }
    }

    // Android 10 及以下源视频删除二次确认弹窗
    legacyDeleteRequest?.let { (taskIds, deletableUris) ->
        LegacyDeleteSourceConfirmDialog(
            fileCount = deletableUris.size,
            onConfirmDelete = {
                legacyDeleteRequest = null
                uiScope.launch {
                    val deletedUris = mutableSetOf<Uri>()
                    var needPermissionUri: Uri? = null
                    var remainingAfterNeed = emptyList<Uri>()
                    var recoverableIntentSender: android.content.IntentSender? = null

                    withContext(Dispatchers.IO) {
                        for (idx in deletableUris.indices) {
                            val uri = deletableUris[idx]
                            try {
                                if (context.contentResolver.delete(uri, null, null) > 0) {
                                    deletedUris.add(uri)
                                }
                            } catch (se: SecurityException) {
                                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q && se is RecoverableSecurityException) {
                                    needPermissionUri = uri
                                    remainingAfterNeed = deletableUris.drop(idx + 1)
                                    recoverableIntentSender = se.userAction.actionIntent.intentSender
                                    break
                                }
                            } catch (_: Exception) {
                                // ignore single failure
                            }
                        }
                    }

                    if (recoverableIntentSender != null && needPermissionUri != null) {
                        if (deletedUris.isNotEmpty()) {
                            runWithPlayer { it.pause() }
                            viewModel.onSourceVideosCleaned(emptyList(), deletedUris)
                        }
                        pendingRecoverableDeleteQueue = Triple(taskIds, needPermissionUri!!, remainingAfterNeed)
                        legacyRecoverableDeleteLauncher.launch(
                            IntentSenderRequest.Builder(recoverableIntentSender!!).build()
                        )
                    } else if (deletedUris.isNotEmpty()) {
                        runWithPlayer { it.pause() }
                        viewModel.onSourceVideosCleaned(taskIds, deletedUris)
                        viewModel.showToastMessage("已将 ${deletedUris.size} 个源视频移入回收站")
                    } else {
                        viewModel.showToastMessage("未能删除原视频，请到系统相册手动清理")
                    }
                }
            },
            onDismiss = { legacyDeleteRequest = null }
        )
    }

    // 底部「工具」抽屉：收纳无损旋转90° / 原画截图 / 提取纯音频 / 每段独立导出 / 设封面 / SAF 系统文件导入
    if (showToolsSheet) {
        ModalBottomSheet(
            onDismissRequest = { showToolsSheet = false },
            sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
            shape = RoundedCornerShape(topStart = 20.dp, topEnd = 20.dp),
            containerColor = MaterialTheme.colorScheme.surface
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .navigationBarsPadding()
                    .padding(horizontal = 16.dp)
                    .padding(bottom = 18.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                Text(
                    text = "无损实用工具",
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.Bold,
                    color = MaterialTheme.colorScheme.onSurface
                )

                Button(
                    onClick = {
                        showToolsSheet = false
                        runWithPlayer { it.pause() }
                        viewModel.enterCropMode()
                    },
                    colors = ButtonDefaults.buttonColors(
                        containerColor = if (uiState.hasActiveCrop) Color(0xFFB45309) else Color(0xFF7C3AED),
                        contentColor = Color.White
                    ),
                    shape = RoundedCornerShape(10.dp),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    val cropBtnText = if (uiState.hasActiveCrop) {
                        val outRes = uiState.croppedOutputResolution
                        if (outRes != null) {
                            "✂ 画面裁剪（已裁至 ${outRes.first}×${outRes.second} · 点击调整）"
                        } else {
                            "✂ 画面裁剪（已启用 · 点击调整）"
                        }
                    } else {
                        "✂ 画面裁剪（去黑边 / 横屏裁 9:16 竖屏）"
                    }
                    Text(
                        text = cropBtnText,
                        style = MaterialTheme.typography.labelMedium,
                        fontWeight = FontWeight.Bold
                    )
                }

                val staticTrimReady = uiState.isSmartAnalysisReady
                val detectedCutCount = uiState.detectedInternalSceneCutCount
                val canAutoSplitScenes = staticTrimReady && detectedCutCount > 0
                val sceneLevelLabel = if (uiState.smartKeyframeLevel == com.lossless.videocutter.model.SmartKeyframeLevel.COMPACT) {
                    "仅大转场"
                } else {
                    "智能场景"
                }
                Button(
                    onClick = {
                        showToolsSheet = false
                        runWithPlayer { it.pause() }
                        val newPos = viewModel.splitByDetectedScenes()
                        if (newPos != null) {
                            seekExoToEditedMs(newPos)
                        }
                    },
                    enabled = canAutoSplitScenes,
                    colors = ButtonDefaults.buttonColors(
                        containerColor = Color(0xFF0284C7),
                        contentColor = Color.White
                    ),
                    shape = RoundedCornerShape(10.dp),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Text(
                        text = when {
                            !staticTrimReady -> "🎬 按场景自动分段（场景分析 ${uiState.smartAnalyzeProgressPercent}%…）"
                            detectedCutCount > 0 -> "🎬 按场景自动分段（$detectedCutCount 处转场 · ${sceneLevelLabel} · 可撤销）"
                            else -> "🎬 按场景自动分段（当前档位暂无内部转场）"
                        },
                        style = MaterialTheme.typography.labelMedium,
                        fontWeight = FontWeight.Bold
                    )
                }

                Button(
                    onClick = {
                        if (!staticTrimReady) {
                            viewModel.removeStaticSegments()
                        } else {
                            showToolsSheet = false
                            runWithPlayer { it.pause() }
                            val newPos = viewModel.removeStaticSegments()
                            if (newPos != null) {
                                seekExoToEditedMs(newPos)
                            }
                        }
                    },
                    colors = ButtonDefaults.buttonColors(
                        containerColor = if (staticTrimReady) Color(0xFFD97706) else MaterialTheme.colorScheme.surfaceVariant,
                        contentColor = if (staticTrimReady) Color.White else MaterialTheme.colorScheme.onSurfaceVariant
                    ),
                    shape = RoundedCornerShape(10.dp),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Text(
                        text = if (staticTrimReady) {
                            "✨ 一键剔除静止废段（按${sceneLevelLabel}档 · 无损可撤销）"
                        } else {
                            "✨ 一键剔除静止废段（场景分析 ${uiState.smartAnalyzeProgressPercent}%…）"
                        },
                        style = MaterialTheme.typography.labelMedium,
                        fontWeight = FontWeight.Bold
                    )
                }

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    val rotLabel = if (uiState.extraRotationDegrees == 0) {
                        "↻ 无损旋转 90°"
                    } else {
                        "↻ 已旋转 +${uiState.extraRotationDegrees}°"
                    }
                    FilledTonalButton(
                        onClick = { viewModel.rotateVideoClockwise90() },
                        shape = RoundedCornerShape(10.dp),
                        modifier = Modifier.weight(1f)
                    ) {
                        Text(rotLabel, style = MaterialTheme.typography.labelMedium, fontWeight = FontWeight.SemiBold)
                    }
                    FilledTonalButton(
                        onClick = {
                            showToolsSheet = false
                            runWithPlayer { it.pause() }
                            val curMs = if (isScrubbing) scrubbingPositionMs else viewModel.uiState.value.editedPositionMs
                            viewModel.captureOriginalFrameSnapshot(curMs)
                        },
                        enabled = !uiState.isCapturingSnapshot,
                        shape = RoundedCornerShape(10.dp),
                        modifier = Modifier.weight(1f)
                    ) {
                        Text(
                            if (uiState.isCapturingSnapshot) "截图中…" else "📷 原画截图",
                            style = MaterialTheme.typography.labelMedium,
                            fontWeight = FontWeight.SemiBold
                        )
                    }
                }

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    FilledTonalButton(
                        onClick = {
                            showToolsSheet = false
                            viewModel.enqueueAudioOnlyExport()
                        },
                        shape = RoundedCornerShape(10.dp),
                        modifier = Modifier.weight(1f)
                    ) {
                        Text("🎵 提取纯音频 .m4a", style = MaterialTheme.typography.labelMedium, fontWeight = FontWeight.SemiBold)
                    }
                    FilledTonalButton(
                        onClick = {
                            showToolsSheet = false
                            runWithPlayer { it.pause() }
                            if (uiState.coverKeyframeUs == null) {
                                viewModel.setCoverFromCurrentPlayhead()
                            } else {
                                showCoverDialog = true
                            }
                        },
                        enabled = !uiState.isCapturingCover,
                        shape = RoundedCornerShape(10.dp),
                        modifier = Modifier.weight(1f)
                    ) {
                        Text(
                            if (uiState.coverKeyframeUs == null) "🖼 设当前帧为封面" else "🖼 管理封面",
                            style = MaterialTheme.typography.labelMedium,
                            fontWeight = FontWeight.SemiBold
                        )
                    }
                }

                if (uiState.segments.size >= 2) {
                    FilledTonalButton(
                        onClick = {
                            showToolsSheet = false
                            viewModel.enqueueSeparateSegmentsExport()
                        },
                        shape = RoundedCornerShape(10.dp),
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Text(
                            "✂ 每段独立导出（共 ${uiState.segments.size} 个无损文件入队）",
                            style = MaterialTheme.typography.labelMedium,
                            fontWeight = FontWeight.Bold
                        )
                    }
                }

                OutlinedButton(
                    onClick = {
                        showToolsSheet = false
                        runWithPlayer { it.pause() }
                        isAppendPickerMode = uiState.primaryVideoInfo != null
                        openSafLauncher.launch(arrayOf("video/mp4", "video/*"))
                    },
                    shape = RoundedCornerShape(10.dp),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Text(
                        "📂 从系统文件管理器导入视频 (SAF)",
                        style = MaterialTheme.typography.labelMedium
                    )
                }
            }
        }
    }

    // 多段排序抽屉（点击底栏「⇅ 排序」弹出，不再常驻占高）
    if (showReorderSheet && uiState.segments.size > 1) {
        ModalBottomSheet(
            onDismissRequest = { showReorderSheet = false },
            sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
            shape = RoundedCornerShape(topStart = 20.dp, topEnd = 20.dp),
            containerColor = MaterialTheme.colorScheme.surface
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .navigationBarsPadding()
                    .padding(horizontal = 16.dp)
                    .padding(bottom = 18.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                Text(
                    text = "片段顺序调整（共 ${uiState.segments.size} 段）",
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.Bold
                )
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    FilledTonalButton(
                        onClick = {
                            runWithPlayer { it.pause() }
                            viewModel.moveSelectedSegmentLeft()
                        },
                        enabled = uiState.canMoveLeft,
                        shape = RoundedCornerShape(10.dp),
                        modifier = Modifier.weight(1f)
                    ) {
                        Text("◀ 单段前移", style = MaterialTheme.typography.labelMedium, fontWeight = FontWeight.SemiBold)
                    }
                    FilledTonalButton(
                        onClick = {
                            runWithPlayer { it.pause() }
                            viewModel.moveSelectedSegmentRight()
                        },
                        enabled = uiState.canMoveRight,
                        shape = RoundedCornerShape(10.dp),
                        modifier = Modifier.weight(1f)
                    ) {
                        Text("单段后移 ▶", style = MaterialTheme.typography.labelMedium, fontWeight = FontWeight.SemiBold)
                    }
                }
                OutlinedButton(
                    onClick = {
                        runWithPlayer { it.pause() }
                        viewModel.reverseSegmentsOrder()
                    },
                    enabled = uiState.canReverseOrder,
                    shape = RoundedCornerShape(10.dp),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Text("⇅ 一键翻转全部片段顺序", style = MaterialTheme.typography.labelMedium, fontWeight = FontWeight.SemiBold)
                }
            }
        }
    }

    // 顶栏「i」视频原片信息详情弹窗
    if (showVideoInfoDialog) {
        val pv = uiState.primaryVideoInfo
        if (pv != null) {
            val activeSourceCount = uiState.segments.map { it.sourceUri }.distinct().size
            AlertDialog(
                onDismissRequest = { showVideoInfoDialog = false },
                shape = RoundedCornerShape(18.dp),
                title = { Text("视频源信息", fontWeight = FontWeight.Bold) },
                text = {
                    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        Text("主文件：${pv.displayName}", style = MaterialTheme.typography.bodySmall)
                        Text("源视频数量：$activeSourceCount 个", style = MaterialTheme.typography.bodySmall)
                        Text("分辨率：${pv.effectiveWidth} × ${pv.effectiveHeight}", style = MaterialTheme.typography.bodySmall)
                        Text("原总时长：${FormatUtils.formatTimePrecise(uiState.totalOriginalDurationMs)}", style = MaterialTheme.typography.bodySmall)
                        Text("原总大小：${FormatUtils.formatFileSizeMb(uiState.totalOriginalSizeBytes)}", style = MaterialTheme.typography.bodySmall)
                        if (pv.averageBitrateBps > 0L) {
                            Text("平均码率：${FormatUtils.formatBitrateMbps(pv.averageBitrateBps)}", style = MaterialTheme.typography.bodySmall)
                        }
                        if (!pv.videoMime.isNullOrBlank()) {
                            Text("视频编码：${pv.videoMime}", style = MaterialTheme.typography.bodySmall)
                        }
                    }
                },
                confirmButton = {
                    Button(
                        onClick = { showVideoInfoDialog = false },
                        shape = RoundedCornerShape(10.dp)
                    ) {
                        Text("关闭")
                    }
                }
            )
        }
    }

    // 全屏沉浸式预览弹窗（弹出时主编辑页 PlayerView 自动让出 player，退出时归还）
    if (showFullscreenPreview && uiState.primaryVideoInfo != null) {
        Dialog(
            onDismissRequest = { showFullscreenPreview = false },
            properties = DialogProperties(usePlatformDefaultWidth = false)
        ) {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .background(Color.Black)
                    .clickable {
                        runWithPlayer { p -> if (p.isPlaying) p.pause() else p.play() }
                    }
            ) {
                AndroidView(
                    factory = { ctx ->
                        PlayerView(ctx).apply {
                            useController = false
                            resizeMode = AspectRatioFrameLayout.RESIZE_MODE_FIT
                            layoutParams = FrameLayout.LayoutParams(
                                ViewGroup.LayoutParams.MATCH_PARENT,
                                ViewGroup.LayoutParams.MATCH_PARENT
                            )
                            if (!isPlayerReleased) {
                                player = exoPlayer
                            }
                        }
                    },
                    update = { view ->
                        val target = if (isPlayerReleased) null else exoPlayer
                        if (view.player !== target) {
                            runCatching { view.player = target }
                        }
                    },
                    onRelease = { view ->
                        runCatching { view.player = null }
                    },
                    modifier = Modifier
                        .fillMaxSize()
                        .graphicsLayer {
                            rotationZ = uiState.extraRotationDegrees.toFloat()
                        }
                )

                Surface(
                    shape = RoundedCornerShape(10.dp),
                    color = Color.Black.copy(alpha = 0.65f),
                    modifier = Modifier
                        .align(Alignment.TopEnd)
                        .statusBarsPadding()
                        .padding(14.dp)
                        .clip(RoundedCornerShape(10.dp))
                        .clickable { showFullscreenPreview = false }
                ) {
                    Text(
                        text = "✕ 退出全屏",
                        style = MaterialTheme.typography.labelMedium,
                        fontWeight = FontWeight.Bold,
                        color = Color.White,
                        modifier = Modifier.padding(horizontal = 12.dp, vertical = 7.dp)
                    )
                }
            }
        }
    }
}

private suspend fun handleCleanSourceVideosBatch(
    context: Context,
    tasks: List<ExportTask>,
    isAutoTrigger: Boolean,
    onShowToast: (String) -> Unit,
    onLaunchAndroid11Trash: (List<String>, List<Uri>) -> Unit,
    onRequestLegacyConfirm: (List<String>, List<Uri>) -> Unit
) {
    val candidates = tasks.filter {
        it.status == ExportTaskStatus.COMPLETED &&
            !it.sourceCleaned &&
            it.result != null &&
            it.sourceUris.isNotEmpty()
    }
    if (candidates.isEmpty()) {
        if (!isAutoTrigger) onShowToast("没有可清理的已完成任务源视频")
        return
    }

    // 导出结果完整性强校验（防误删）：逐个校验成品 Uri 真实存在且 size > 0（兼容 MediaStore 与 SAF）
    val verifiedTasks = withContext(Dispatchers.IO) {
        candidates.filter { task ->
            val outUri = task.result?.outputUri ?: return@filter false
            runCatching {
                val fdSize = context.contentResolver.openFileDescriptor(outUri, "r")?.use { it.statSize } ?: 0L
                if (fdSize > 0L) {
                    true
                } else {
                    val afdLen = context.contentResolver.openAssetFileDescriptor(outUri, "r")?.use { it.length } ?: 0L
                    afdLen > 0L
                }
            }.getOrDefault(false)
        }
    }

    if (verifiedTasks.isEmpty()) {
        if (!isAutoTrigger) onShowToast("导出成品文件不可用，为保护原片已取消清理")
        return
    }

    // 跨任务防误删过滤：排除仍在 ExportQueueManager 中 QUEUED / RUNNING 的任务所占用的源视频
    val activeProtectedUris = ExportQueueManager.getAllActiveProtectedSourceUris()
    val allCandidateUris = verifiedTasks.flatMap { it.sourceUris }.distinct()
    val deletableUris = allCandidateUris.filterNot { it in activeProtectedUris }
    val skippedCount = allCandidateUris.size - deletableUris.size

    if (skippedCount > 0 && !isAutoTrigger) {
        onShowToast("已跳过 $skippedCount 个仍在排队导出中的源视频")
    }
    if (deletableUris.isEmpty()) {
        if (!isAutoTrigger && skippedCount == 0) {
            onShowToast("没有可清理的源视频")
        }
        return
    }

    val deletableSet = deletableUris.toSet()
    val eligibleTaskIds = verifiedTasks
        .filter { task -> task.sourceUris.all { it in deletableSet } }
        .map { it.taskId }

    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
        onLaunchAndroid11Trash(eligibleTaskIds, deletableUris)
    } else {
        onRequestLegacyConfirm(eligibleTaskIds, deletableUris)
    }
}

@Composable
private fun PlaybackTimePill(
    isPlaying: Boolean,
    editedDurationMs: Long,
    positionProvider: () -> Long,
    onTogglePlay: () -> Unit,
    modifier: Modifier = Modifier
) {
    val currentPosMs = positionProvider()
    FilledTonalButton(
        onClick = onTogglePlay,
        shape = RoundedCornerShape(50),
        contentPadding = PaddingValues(horizontal = 8.dp, vertical = 0.dp),
        colors = ButtonDefaults.filledTonalButtonColors(
            containerColor = Color(0xFF1E293B),
            contentColor = Color.White
        ),
        modifier = modifier.height(34.dp)
    ) {
        val icon = if (isPlaying) "⏸ " else "▶ "
        Text(
            text = "$icon${FormatUtils.formatTimePrecise(currentPosMs)} / ${FormatUtils.formatTimePrecise(editedDurationMs)}",
            style = MaterialTheme.typography.labelSmall,
            fontSize = 11.sp,
            fontFamily = FontFamily.Monospace,
            fontWeight = FontWeight.SemiBold,
            maxLines = 1
        )
    }
}

@Composable
private fun CompactActionBtn(
    label: String,
    enabled: Boolean,
    onClick: () -> Unit
) {
    OutlinedButton(
        onClick = onClick,
        enabled = enabled,
        shape = RoundedCornerShape(10.dp),
        contentPadding = PaddingValues(horizontal = 8.dp, vertical = 4.dp),
        modifier = Modifier.height(34.dp)
    ) {
        Text(
            text = label,
            style = MaterialTheme.typography.labelMedium,
            fontWeight = FontWeight.Medium
        )
    }
}

@Composable
private fun NudgeChip(
    label: String,
    modifier: Modifier = Modifier,
    onClick: () -> Unit
) {
    FilledTonalButton(
        onClick = onClick,
        modifier = modifier.height(34.dp),
        shape = RoundedCornerShape(8.dp),
        contentPadding = PaddingValues(horizontal = 2.dp, vertical = 0.dp),
        colors = ButtonDefaults.filledTonalButtonColors(
            containerColor = MaterialTheme.colorScheme.surfaceVariant,
            contentColor = MaterialTheme.colorScheme.onSurface
        )
    ) {
        Text(
            text = label,
            style = MaterialTheme.typography.labelSmall,
            fontWeight = FontWeight.Medium
        )
    }
}
