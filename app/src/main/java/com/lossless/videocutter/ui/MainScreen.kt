package com.lossless.videocutter.ui

import android.content.Intent
import android.net.Uri
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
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
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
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
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.ui.PlayerView
import com.lossless.videocutter.model.ExportState
import com.lossless.videocutter.ui.components.CoverPreviewDialog
import com.lossless.videocutter.ui.components.EditorToolBar
import com.lossless.videocutter.ui.components.ExportStateDialog
import com.lossless.videocutter.ui.components.FilmstripTimeline
import com.lossless.videocutter.ui.components.VideoInfoHeader
import com.lossless.videocutter.util.FormatUtils
import kotlinx.coroutines.delay

@Composable
fun MainScreen(
    incomingVideoUri: Uri? = null,
    onConsumeIncomingUri: () -> Unit = {},
    viewModel: MainViewModel = viewModel()
) {
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current
    val uiState by viewModel.uiState.collectAsState()
    var showCoverDialog by remember { mutableStateOf(false) }

    // 接收从隐私系统相册 / 文件管理器直接「分享」或「打开方式」传入的视频
    LaunchedEffect(incomingVideoUri) {
        if (incomingVideoUri != null) {
            viewModel.loadVideo(incomingVideoUri)
            onConsumeIncomingUri()
        }
    }

    val exoPlayer = remember {
        ExoPlayer.Builder(context).build().apply {
            repeatMode = Player.REPEAT_MODE_OFF
        }
    }

    // 监听播放器状态并在页面进入后台时自动暂停
    DisposableEffect(exoPlayer, lifecycleOwner) {
        val playerListener = object : Player.Listener {
            override fun onIsPlayingChanged(isPlaying: Boolean) {
                viewModel.updateIsPlaying(isPlaying)
            }

            override fun onPlaybackStateChanged(playbackState: Int) {
                if (playbackState == Player.STATE_ENDED) {
                    viewModel.updateIsPlaying(false)
                }
            }
        }
        exoPlayer.addListener(playerListener)

        val lifecycleObserver = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_PAUSE) {
                exoPlayer.pause()
            }
        }
        lifecycleOwner.lifecycle.addObserver(lifecycleObserver)

        onDispose {
            lifecycleOwner.lifecycle.removeObserver(lifecycleObserver)
            exoPlayer.removeListener(playerListener)
            exoPlayer.release()
        }
    }

    // 加载新视频到 ExoPlayer
    LaunchedEffect(uiState.videoInfo?.uri) {
        val uri = uiState.videoInfo?.uri
        if (uri != null) {
            exoPlayer.setMediaItem(MediaItem.fromUri(uri))
            exoPlayer.prepare()
            exoPlayer.seekTo(0L)
            exoPlayer.playWhenReady = false
        } else {
            exoPlayer.stop()
            exoPlayer.clearMediaItems()
        }
    }

    // 同步静音（原声）状态
    LaunchedEffect(uiState.isMuted) {
        exoPlayer.volume = if (uiState.isMuted) 0f else 1f
    }

    // 播放预览循环：实时同步剪辑时间轴，并在遇到已删除片段时自动无缝跳过！
    LaunchedEffect(uiState.isPlaying, uiState.videoInfo?.uri) {
        while (uiState.isPlaying) {
            val state = viewModel.uiState.value
            val segments = state.segments
            if (segments.isEmpty()) {
                exoPlayer.pause()
                break
            }

            val exoPos = exoPlayer.currentPosition
            val currentMapping = state.mapEditedToSource(state.editedPositionMs)
            val segIdx = currentMapping?.segmentIndex ?: 0
            val currentSeg = segments[segIdx]

            if (exoPos >= currentSeg.endMs - 30L) {
                // 到达当前保留段末尾 -> 无缝跳到下一保留段起点，或结束播放
                val nextIdx = segIdx + 1
                if (nextIdx < segments.size) {
                    val nextSeg = segments[nextIdx]
                    var nextEditedStart = 0L
                    for (i in 0 until nextIdx) nextEditedStart += segments[i].durationMs
                    exoPlayer.seekTo(nextSeg.startMs)
                    viewModel.updateEditedPosition(nextEditedStart, syncSelectedToPlayhead = true)
                } else {
                    exoPlayer.pause()
                    viewModel.updateEditedPosition(state.editedDurationMs, syncSelectedToPlayhead = true)
                    break
                }
            } else if (exoPos >= currentSeg.startMs - 50L) {
                val editedStart = currentMapping?.editedStartMs ?: 0L
                val newEditedPos = editedStart + (exoPos - currentSeg.startMs).coerceIn(0L, currentSeg.durationMs)
                viewModel.updateEditedPosition(newEditedPos, syncSelectedToPlayhead = false)
            }
            delay(50L)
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

    // 1. 隐私系统/系统相册选择器（Photo Picker，零权限直读当前用户空间相册）
    val pickFromGalleryLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.PickVisualMedia()
    ) { uri ->
        if (uri != null) {
            viewModel.loadVideo(uri)
        }
    }

    // 2. 系统文件选择器（SAF，零权限读取当前用户空间任意目录）
    val openVideoLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocument()
    ) { uri ->
        if (uri != null) {
            runCatching {
                context.contentResolver.takePersistableUriPermission(
                    uri,
                    Intent.FLAG_GRANT_READ_URI_PERMISSION
                )
            }
            viewModel.loadVideo(uri)
        }
    }

    val seekEditedPosition: (Long) -> Unit = { targetEditedMs ->
        val state = viewModel.uiState.value
        val clamped = targetEditedMs.coerceIn(0L, state.editedDurationMs)
        viewModel.updateEditedPosition(clamped, syncSelectedToPlayhead = true)
        state.mapEditedToSource(clamped)?.let { mapping ->
            exoPlayer.seekTo(mapping.sourcePosMs)
        }
    }

    Scaffold(
        containerColor = MaterialTheme.colorScheme.background,
        bottomBar = {
            EditorToolBar(
                hasVideo = uiState.videoInfo != null,
                segmentCount = uiState.segments.size,
                editedDurationMs = uiState.editedDurationMs,
                deletedDurationMs = uiState.deletedDurationMs,
                estimatedOutputBytes = uiState.estimatedOutputBytes,
                hasCover = uiState.coverKeyframeUs != null,
                isCapturingCover = uiState.isCapturingCover,
                canSplit = uiState.canSplit,
                canDelete = uiState.canDelete,
                canExport = uiState.videoInfo != null &&
                    uiState.segments.isNotEmpty() &&
                    uiState.exportState !is ExportState.Exporting,
                onSplit = {
                    exoPlayer.pause()
                    viewModel.splitAtPlayhead()
                },
                onDelete = {
                    exoPlayer.pause()
                    val newSourcePos = viewModel.deleteSelectedSegment()
                    if (newSourcePos != null) {
                        exoPlayer.seekTo(newSourcePos)
                    }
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
                    exoPlayer.pause()
                    viewModel.startExport()
                }
            )
        }
    ) { innerPadding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .statusBarsPadding()
                .padding(innerPadding)
                .padding(horizontal = 12.dp, vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            // 1. 顶部视频信息栏 + 「相册 / 文件」双入口（全面兼容隐私空间/系统分身）
            VideoInfoHeader(
                videoInfo = uiState.videoInfo,
                isLoading = uiState.isLoadingVideo || uiState.exportState is ExportState.Exporting,
                onPickFromGallery = {
                    exoPlayer.pause()
                    pickFromGalleryLauncher.launch(
                        PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.VideoOnly)
                    )
                },
                onPickFromFiles = {
                    exoPlayer.pause()
                    openVideoLauncher.launch(arrayOf("video/mp4", "video/*"))
                }
            )

            val info = uiState.videoInfo
            if (info == null) {
                // 未选择视频时的极简引导
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .weight(1f),
                    contentAlignment = Alignment.Center
                ) {
                    Surface(
                        shape = RoundedCornerShape(16.dp),
                        color = MaterialTheme.colorScheme.surfaceVariant,
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 20.dp, vertical = 40.dp),
                            horizontalAlignment = Alignment.CenterHorizontally,
                            verticalArrangement = Arrangement.spacedBy(10.dp)
                        ) {
                            Text(
                                text = "请选择本地视频开始无损剪辑",
                                style = MaterialTheme.typography.titleMedium,
                                fontWeight = FontWeight.SemiBold,
                                color = MaterialTheme.colorScheme.onSurface
                            )
                            Text(
                                text = "滑动时间轴到任意位置点「分割」，选中不要的中间片段点「删除」，\n" +
                                    "支持随意剪掉多段中间内容，纯流复制 1~5 秒无损极速导出。",
                                style = MaterialTheme.typography.bodySmall,
                                textAlign = TextAlign.Center,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                    }
                }
            } else {
                // 2. 视频预览窗口（自适应剩余高度，一屏展示无需上下滚动）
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

                // 3. 播控栏（撤销 / 重做 · 播放/暂停与 0.1s 时间 · 原声与缩放）
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        CompactActionBtn(
                            label = "撤销",
                            enabled = uiState.canUndo,
                            onClick = {
                                exoPlayer.pause()
                                viewModel.undo()?.let { exoPlayer.seekTo(it) }
                            }
                        )
                        CompactActionBtn(
                            label = "重做",
                            enabled = uiState.canRedo,
                            onClick = {
                                exoPlayer.pause()
                                viewModel.redo()?.let { exoPlayer.seekTo(it) }
                            }
                        )
                    }

                    // 中间胶囊：播放/暂停 + 实时剪辑时间
                    FilledTonalButton(
                        onClick = {
                            if (exoPlayer.isPlaying) {
                                exoPlayer.pause()
                            } else {
                                val startPos = if (uiState.editedPositionMs >= uiState.editedDurationMs - 50L) {
                                    0L
                                } else {
                                    uiState.editedPositionMs
                                }
                                seekEditedPosition(startPos)
                                exoPlayer.play()
                            }
                        },
                        shape = RoundedCornerShape(50),
                        contentPadding = PaddingValues(horizontal = 14.dp, vertical = 6.dp),
                        colors = ButtonDefaults.filledTonalButtonColors(
                            containerColor = Color(0xFF1E293B),
                            contentColor = Color.White
                        )
                    ) {
                        val icon = if (uiState.isPlaying) "⏸ " else "▶ "
                        Text(
                            text = "$icon${FormatUtils.formatTimePrecise(uiState.editedPositionMs)} / ${FormatUtils.formatTimePrecise(uiState.editedDurationMs)}",
                            style = MaterialTheme.typography.labelLarge,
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
                    }
                }

                // 4. 精准微调与时间轴缩放栏
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    NudgeChip("-5秒", Modifier.weight(1f)) {
                        exoPlayer.pause()
                        seekEditedPosition(uiState.editedPositionMs - 5_000L)
                    }
                    NudgeChip("-1秒", Modifier.weight(1f)) {
                        exoPlayer.pause()
                        seekEditedPosition(uiState.editedPositionMs - 1_000L)
                    }
                    NudgeChip("+1秒", Modifier.weight(1f)) {
                        exoPlayer.pause()
                        seekEditedPosition(uiState.editedPositionMs + 1_000L)
                    }
                    NudgeChip("+5秒", Modifier.weight(1f)) {
                        exoPlayer.pause()
                        seekEditedPosition(uiState.editedPositionMs + 5_000L)
                    }
                    NudgeChip("缩小", Modifier.weight(0.9f)) { viewModel.zoomOut() }
                    NudgeChip("放大", Modifier.weight(0.9f)) { viewModel.zoomIn() }
                }

                // 5. 剪映风格多段胶片时间轴（居中黄色指针 + 缩略图 + 选中高亮）
                FilmstripTimeline(
                    segments = uiState.segments,
                    selectedSegmentId = uiState.selectedSegmentId,
                    editedDurationMs = uiState.editedDurationMs,
                    editedPositionMs = uiState.editedPositionMs,
                    dpPerSecond = uiState.dpPerSecond,
                    thumbnails = uiState.thumbnails,
                    onSelectSegment = { segId ->
                        viewModel.selectSegment(segId)
                    },
                    onScrubPosition = { editedMs ->
                        if (exoPlayer.isPlaying) exoPlayer.pause()
                        viewModel.updateEditedPosition(editedMs, syncSelectedToPlayhead = true)
                    },
                    onScrubLiveSeek = { editedMs ->
                        viewModel.uiState.value.mapEditedToSource(editedMs)?.let { mapping ->
                            exoPlayer.seekTo(mapping.sourcePosMs)
                        }
                    },
                    onScrubFinished = { editedMs ->
                        viewModel.uiState.value.mapEditedToSource(editedMs)?.let { mapping ->
                            exoPlayer.seekTo(mapping.sourcePosMs)
                        }
                    }
                )
            }
        }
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

    // 导出进度弹窗 & 导出结果卡片
    ExportStateDialog(
        exportState = uiState.exportState,
        onCancelExport = viewModel::cancelExport,
        onDismiss = viewModel::dismissExportDialog,
        onPlayOutput = { result ->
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
        }
    )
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
        contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp),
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
            style = MaterialTheme.typography.labelMedium,
            fontWeight = FontWeight.Medium
        )
    }
}
