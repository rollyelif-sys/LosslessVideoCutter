package com.lossless.videocutter.ui

import android.Manifest
import android.app.Activity
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.Toast
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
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
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.SeekParameters
import androidx.media3.ui.PlayerView
import com.lossless.videocutter.model.ExportTaskStatus
import com.lossless.videocutter.ui.components.CoverPreviewDialog
import com.lossless.videocutter.ui.components.EditorToolBar
import com.lossless.videocutter.ui.components.EnqueuedQuickSwitchBanner
import com.lossless.videocutter.ui.components.ExportQueueBottomSheet
import com.lossless.videocutter.ui.components.FilmstripTimeline
import com.lossless.videocutter.ui.components.IncompatibilityAlertDialog
import com.lossless.videocutter.ui.components.LocalVideoPickerDialog
import com.lossless.videocutter.ui.components.VideoInfoHeader
import com.lossless.videocutter.util.FormatUtils
import kotlinx.coroutines.delay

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

@Composable
fun MainScreen(
    incomingVideoUri: Uri? = null,
    onConsumeIncomingUri: () -> Unit = {},
    viewModel: MainViewModel = viewModel()
) {
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current
    val uiState by viewModel.uiState.collectAsState()
    val exportTasks by viewModel.exportTasks.collectAsState()

    var showCoverDialog by remember { mutableStateOf(false) }
    var showLocalPickerDialog by remember { mutableStateOf(false) }
    var pickerOpenSession by remember { mutableIntStateOf(0) }
    var showExitConfirmDialog by remember { mutableStateOf(false) }
    var isAppendPickerMode by remember { mutableStateOf(false) }
    var permissionVersion by remember { mutableIntStateOf(0) }
    var askedNotificationPermission by remember { mutableStateOf(false) }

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
        ExoPlayer.Builder(context).build().apply {
            repeatMode = Player.REPEAT_MODE_OFF
            setSeekParameters(SeekParameters.EXACT)
        }
    }

    // 防误触系统侧滑返回：有剪辑进度时二次确认，防止滑时间轴时误退丢失工程
    BackHandler(enabled = hasUnsavedEdits) {
        exoPlayer.pause()
        showExitConfirmDialog = true
    }

    DisposableEffect(exoPlayer, lifecycleOwner) {
        val playerListener = object : Player.Listener {
            override fun onIsPlayingChanged(isPlaying: Boolean) {
                viewModel.updateIsPlaying(isPlaying)
            }

            override fun onPlaybackStateChanged(playbackState: Int) {
                if (playbackState == Player.STATE_ENDED) {
                    viewModel.updateIsPlaying(false)
                    viewModel.updateEditedPosition(
                        viewModel.uiState.value.editedDurationMs,
                        syncSelectedToPlayhead = true
                    )
                }
            }
        }
        exoPlayer.addListener(playerListener)

        val lifecycleObserver = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_PAUSE) {
                exoPlayer.pause()
                viewModel.setScrubbing(false)
                exoPlayer.setSeekParameters(SeekParameters.EXACT)
            }
        }
        lifecycleOwner.lifecycle.addObserver(lifecycleObserver)

        onDispose {
            lifecycleOwner.lifecycle.removeObserver(lifecycleObserver)
            exoPlayer.removeListener(playerListener)
            exoPlayer.release()
        }
    }

    // 通过 ExoPlayer 多 MediaItem + ClippingConfiguration 构建无缝跨视频播放列表，自动跳过已删段落
    val playlistSignature = remember(uiState.segments) {
        uiState.segments.map { Triple(it.id, it.startUs, it.endUs) }
    }

    LaunchedEffect(playlistSignature) {
        val segments = uiState.segments
        if (segments.isEmpty()) {
            exoPlayer.stop()
            exoPlayer.clearMediaItems()
        } else {
            val mediaItems = segments.map { seg ->
                MediaItem.Builder()
                    .setMediaId(seg.id.toString())
                    .setUri(seg.sourceUri)
                    .setClippingConfiguration(
                        MediaItem.ClippingConfiguration.Builder()
                            .setStartPositionUs(seg.startUs)
                            .setEndPositionUs(seg.endUs)
                            .build()
                    )
                    .build()
            }
            val mapping = uiState.mapEditedToSource(uiState.editedPositionMs)
            val startIndex = mapping?.segmentIndex ?: 0
            val startOffsetMs = mapping?.offsetInSegmentMs ?: 0L
            val wasPlaying = exoPlayer.isPlaying

            exoPlayer.setMediaItems(mediaItems, startIndex, startOffsetMs)
            exoPlayer.prepare()
            exoPlayer.playWhenReady = wasPlaying
        }
    }

    // 同步静音（原声）状态
    LaunchedEffect(uiState.isMuted) {
        exoPlayer.volume = if (uiState.isMuted) 0f else 1f
    }

    // 播放预览循环：根据 ExoPlayer 当前 MediaItem 索引与片内位置实时同步总剪辑时间轴
    LaunchedEffect(uiState.isPlaying, playlistSignature) {
        while (uiState.isPlaying) {
            val state = viewModel.uiState.value
            val segments = state.segments
            if (segments.isEmpty()) {
                exoPlayer.pause()
                break
            }
            val itemIdx = exoPlayer.currentMediaItemIndex.coerceIn(0, segments.lastIndex)
            var prefixMs = 0L
            for (i in 0 until itemIdx) {
                prefixMs += segments[i].durationMs
            }
            val inClipMs = exoPlayer.currentPosition.coerceIn(0L, segments[itemIdx].durationMs)
            viewModel.updateEditedPosition(prefixMs + inClipMs, syncSelectedToPlayhead = true)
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
        exoPlayer.pause()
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

    val seekExoToEditedMs: (Long) -> Unit = { editedMs ->
        val state = viewModel.uiState.value
        state.mapEditedToSource(editedMs)?.let { m ->
            if (exoPlayer.mediaItemCount > m.segmentIndex) {
                exoPlayer.seekTo(m.segmentIndex, m.offsetInSegmentMs)
            }
        }
    }

    val seekAndUpdateEditedPosition: (Long) -> Unit = { targetEditedMs ->
        val state = viewModel.uiState.value
        val clamped = targetEditedMs.coerceIn(0L, state.editedDurationMs)
        viewModel.updateEditedPosition(clamped, syncSelectedToPlayhead = true)
        seekExoToEditedMs(clamped)
    }

    Scaffold(
        containerColor = MaterialTheme.colorScheme.background,
        bottomBar = {
            EditorToolBar(
                hasVideo = uiState.primaryVideoInfo != null,
                segmentCount = uiState.segments.size,
                editedDurationMs = uiState.editedDurationMs,
                deletedDurationMs = uiState.deletedDurationMs,
                estimatedOutputBytes = uiState.estimatedOutputBytes,
                hasCover = uiState.coverKeyframeUs != null,
                isCapturingCover = uiState.isCapturingCover,
                canSplit = uiState.canSplit,
                canDelete = uiState.canDelete,
                canMoveLeft = uiState.canMoveLeft,
                canMoveRight = uiState.canMoveRight,
                canReverseOrder = uiState.canReverseOrder,
                canExport = uiState.primaryVideoInfo != null &&
                    uiState.segments.isNotEmpty() &&
                    !uiState.isLoadingVideo,
                onSplit = {
                    exoPlayer.pause()
                    viewModel.splitAtPlayhead()
                },
                onDelete = {
                    exoPlayer.pause()
                    viewModel.deleteSelectedSegment()
                },
                onMoveLeft = {
                    exoPlayer.pause()
                    viewModel.moveSelectedSegmentLeft()
                },
                onMoveRight = {
                    exoPlayer.pause()
                    viewModel.moveSelectedSegmentRight()
                },
                onReverseOrder = {
                    exoPlayer.pause()
                    viewModel.reverseSegmentsOrder()
                },
                onCoverClick = {
                    exoPlayer.pause()
                    if (uiState.coverKeyframeUs == null) {
                        viewModel.setCoverFromCurrentPlayhead()
                    } else {
                        showCoverDialog = true
                    }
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

        Box(
            modifier = Modifier
                .fillMaxSize()
                .statusBarsPadding()
                .padding(innerPadding)
        ) {
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(horizontal = 12.dp, vertical = 8.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                val activeSourceCount = remember(uiState.segments) {
                    uiState.segments.map { it.sourceUri }.distinct().size
                }

                // 1. 顶部视频信息栏 + 常驻「导出任务」状态胶囊 + 「+ 添加视频 / 选择视频 / SAF」
                VideoInfoHeader(
                    primaryVideo = uiState.primaryVideoInfo,
                    sourceCount = activeSourceCount,
                    totalOriginalDurationMs = uiState.totalOriginalDurationMs,
                    totalOriginalSizeBytes = uiState.totalOriginalSizeBytes,
                    isLoading = uiState.isLoadingVideo,
                    exportTasks = exportTasks,
                    recentAllCompletedHighlight = uiState.recentAllCompletedHighlight,
                    onOpenExportQueue = viewModel::openExportQueueSheet,
                    onOpenLocalPickerNew = { openLocalPicker(false) },
                    onOpenLocalPickerAppend = { openLocalPicker(true) },
                    onPickFromSaf = {
                        exoPlayer.pause()
                        isAppendPickerMode = uiState.primaryVideoInfo != null
                        openSafLauncher.launch(arrayOf("video/mp4", "video/*"))
                    }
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
                                    text = "点击此处选择本地视频（支持多选合并）",
                                    style = MaterialTheme.typography.titleMedium,
                                    fontWeight = FontWeight.SemiBold,
                                    color = MaterialTheme.colorScheme.onSurface
                                )
                                Text(
                                    text = "支持边剪边导后台队列 · 自由分割、删除中间段、调整顺序，\n" +
                                        "纯原生流复制极速无损导出，切后台或锁屏不中断。",
                                    style = MaterialTheme.typography.bodySmall,
                                    textAlign = TextAlign.Center,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                        }
                    }
                } else {
                    // 2. 视频预览窗口
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .weight(1f)
                            .clip(RoundedCornerShape(14.dp))
                            .background(Color.Black),
                        contentAlignment = Alignment.Center
                    ) {
                        AndroidView(
                            factory = { ctx ->
                                PlayerView(ctx).apply {
                                    useController = false
                                    layoutParams = FrameLayout.LayoutParams(
                                        ViewGroup.LayoutParams.MATCH_PARENT,
                                        ViewGroup.LayoutParams.MATCH_PARENT
                                    )
                                    player = exoPlayer
                                }
                            },
                            update = { view ->
                                if (view.player !== exoPlayer) {
                                    view.player = exoPlayer
                                }
                            },
                            modifier = Modifier.matchParentSize()
                        )
                    }

                    // 3. 播控栏（撤销 / 重做 · 播放/暂停与 0.1s 时间 · 原声与轨道缩放）
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                            CompactActionBtn(
                                label = "撤销",
                                enabled = uiState.canUndo,
                                onClick = {
                                    exoPlayer.pause()
                                    viewModel.undo()
                                }
                            )
                            CompactActionBtn(
                                label = "重做",
                                enabled = uiState.canRedo,
                                onClick = {
                                    exoPlayer.pause()
                                    viewModel.redo()
                                }
                            )
                        }

                        FilledTonalButton(
                            onClick = {
                                if (exoPlayer.isPlaying) {
                                    exoPlayer.pause()
                                } else {
                                    exoPlayer.setSeekParameters(SeekParameters.EXACT)
                                    val startPos = if (uiState.editedPositionMs >= uiState.editedDurationMs - 50L) {
                                        0L
                                    } else {
                                        uiState.editedPositionMs
                                    }
                                    seekAndUpdateEditedPosition(startPos)
                                    exoPlayer.play()
                                }
                            },
                            shape = RoundedCornerShape(50),
                            contentPadding = PaddingValues(horizontal = 10.dp, vertical = 6.dp),
                            colors = ButtonDefaults.filledTonalButtonColors(
                                containerColor = Color(0xFF1E293B),
                                contentColor = Color.White
                            )
                        ) {
                            val icon = if (uiState.isPlaying) "⏸ " else "▶ "
                            Text(
                                text = "$icon${FormatUtils.formatTimePrecise(uiState.editedPositionMs)} / ${FormatUtils.formatTimePrecise(uiState.editedDurationMs)}",
                                style = MaterialTheme.typography.labelMedium,
                                fontFamily = FontFamily.Monospace,
                                fontWeight = FontWeight.SemiBold
                            )
                        }

                        Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                            CompactActionBtn(
                                label = if (uiState.isMuted) "静音" else "原声",
                                enabled = true,
                                onClick = viewModel::toggleMute
                            )
                            CompactActionBtn(
                                label = "−",
                                enabled = true,
                                onClick = viewModel::zoomOut
                            )
                            CompactActionBtn(
                                label = "+",
                                enabled = true,
                                onClick = viewModel::zoomIn
                            )
                        }
                    }

                    // 4. 亚秒级精准微调栏
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(5.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        NudgeChip("-5秒", Modifier.weight(1f)) {
                            exoPlayer.pause()
                            exoPlayer.setSeekParameters(SeekParameters.EXACT)
                            seekAndUpdateEditedPosition(uiState.editedPositionMs - 5_000L)
                        }
                        NudgeChip("-1秒", Modifier.weight(1f)) {
                            exoPlayer.pause()
                            exoPlayer.setSeekParameters(SeekParameters.EXACT)
                            seekAndUpdateEditedPosition(uiState.editedPositionMs - 1_000L)
                        }
                        NudgeChip("-0.2秒", Modifier.weight(1.1f)) {
                            exoPlayer.pause()
                            exoPlayer.setSeekParameters(SeekParameters.EXACT)
                            seekAndUpdateEditedPosition(uiState.editedPositionMs - 200L)
                        }
                        NudgeChip("+0.2秒", Modifier.weight(1.1f)) {
                            exoPlayer.pause()
                            exoPlayer.setSeekParameters(SeekParameters.EXACT)
                            seekAndUpdateEditedPosition(uiState.editedPositionMs + 200L)
                        }
                        NudgeChip("+1秒", Modifier.weight(1f)) {
                            exoPlayer.pause()
                            exoPlayer.setSeekParameters(SeekParameters.EXACT)
                            seekAndUpdateEditedPosition(uiState.editedPositionMs + 1_000L)
                        }
                        NudgeChip("+5秒", Modifier.weight(1f)) {
                            exoPlayer.pause()
                            exoPlayer.setSeekParameters(SeekParameters.EXACT)
                            seekAndUpdateEditedPosition(uiState.editedPositionMs + 5_000L)
                        }
                    }

                    // 5. 剪映风格多视频胶片时间轴（拖动切换 CLOSEST_SYNC + 70ms 节流 + 暂缓后台抽帧）
                    FilmstripTimeline(
                        segments = uiState.segments,
                        isMultiSource = activeSourceCount > 1,
                        selectedSegmentId = uiState.selectedSegmentId,
                        editedDurationMs = uiState.editedDurationMs,
                        editedPositionMs = uiState.editedPositionMs,
                        dpPerSecond = uiState.dpPerSecond,
                        thumbnailsByUri = uiState.thumbnailsByUri,
                        onSelectSegment = { segId ->
                            exoPlayer.pause()
                            exoPlayer.setSeekParameters(SeekParameters.EXACT)
                            viewModel.selectSegment(segId)?.let { (idx, offsetMs) ->
                                if (exoPlayer.mediaItemCount > idx) exoPlayer.seekTo(idx, offsetMs)
                            }
                        },
                        onAppendVideoClick = { openLocalPicker(true) },
                        onScrubStart = {
                            exoPlayer.pause()
                            viewModel.setScrubbing(true)
                            exoPlayer.setSeekParameters(SeekParameters.CLOSEST_SYNC)
                        },
                        onScrubPosition = { editedMs ->
                            viewModel.updateEditedPosition(editedMs, syncSelectedToPlayhead = true)
                        },
                        onScrubThrottledSeek = { editedMs ->
                            seekExoToEditedMs(editedMs)
                        },
                        onScrubFinished = { editedMs ->
                            exoPlayer.setSeekParameters(SeekParameters.EXACT)
                            seekExoToEditedMs(editedMs)
                            viewModel.setScrubbing(false)
                        }
                    )
                }
            }

            // 提交导出后的底部 5 秒非阻塞快捷切换浮条（「选下一个视频」/「留在此页微调」）
            EnqueuedQuickSwitchBanner(
                visible = uiState.showQuickSwitchBanner,
                activeQueueCount = activeQueueCount,
                onPickNextVideo = {
                    exoPlayer.pause()
                    exoPlayer.stop()
                    exoPlayer.clearMediaItems()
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

    // 多视频不兼容逐项参数对比弹窗
    if (uiState.incompatibilityReports.isNotEmpty() || uiState.incompatibilityExtraNotes.isNotEmpty()) {
        IncompatibilityAlertDialog(
            reports = uiState.incompatibilityReports,
            extraErrorNotes = uiState.incompatibilityExtraNotes,
            onDismiss = viewModel::dismissIncompatibilityDialog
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
            onCancelRunningTask = viewModel::cancelExportTask,
            onRemoveQueuedTask = viewModel::removeQueuedExportTask,
            onClearFinishedTasks = viewModel::clearFinishedExportTasks,
            onPlayOutput = { result ->
                exoPlayer.pause()
                val playIntent = Intent(Intent.ACTION_VIEW).apply {
                    setDataAndType(result.outputUri, "video/mp4")
                    addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                }
                val launched = runCatching {
                    context.startActivity(Intent.createChooser(playIntent, "选择播放器播放"))
                }.isSuccess
                if (!launched) {
                    Toast.makeText(context, "未找到可用的视频播放器，请到系统相册查看", Toast.LENGTH_SHORT).show()
                }
            },
            onDismiss = viewModel::closeExportQueueSheet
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
