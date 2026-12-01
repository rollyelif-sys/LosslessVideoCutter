package com.lossless.videocutter.ui

import android.content.Intent
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import androidx.media3.exoplayer.ExoPlayer
import com.lossless.videocutter.model.ExportState
import com.lossless.videocutter.ui.components.ExportStateDialog
import com.lossless.videocutter.ui.components.SegmentControlSection
import com.lossless.videocutter.ui.components.SegmentListSection
import com.lossless.videocutter.ui.components.VideoInfoHeader
import com.lossless.videocutter.ui.components.VideoPlayerSection
import kotlinx.coroutines.delay

@Composable
fun MainScreen(
    viewModel: MainViewModel = viewModel()
) {
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current
    val uiState by viewModel.uiState.collectAsState()

    val exoPlayer = remember {
        ExoPlayer.Builder(context).build().apply {
            repeatMode = Player.REPEAT_MODE_OFF
        }
    }

    // 监听播放器播放状态变化，并在页面退到后台时自动暂停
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

    // 加载新选中的视频到 ExoPlayer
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

    // 同步静音状态
    LaunchedEffect(uiState.isMuted) {
        exoPlayer.volume = if (uiState.isMuted) 0f else 1f
    }

    // 播放时按 100ms 刷新精确时间轴（0.1 秒精度）
    LaunchedEffect(uiState.isPlaying, uiState.videoInfo?.uri) {
        while (uiState.isPlaying) {
            viewModel.updatePlaybackPosition(exoPlayer.currentPosition)
            delay(80L)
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

    // SAF 系统文件选择器（无需高危存储权限）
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

    val seekAndSync: (Long) -> Unit = { targetMs ->
        val duration = uiState.videoInfo?.durationMs ?: 0L
        val clamped = targetMs.coerceIn(0L, duration.coerceAtLeast(0L))
        exoPlayer.seekTo(clamped)
        viewModel.updatePlaybackPosition(clamped)
    }

    Scaffold(
        containerColor = MaterialTheme.colorScheme.background,
        bottomBar = {
            Surface(
                tonalElevation = 4.dp,
                shadowElevation = 8.dp,
                color = MaterialTheme.colorScheme.surface
            ) {
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .navigationBarsPadding()
                        .padding(horizontal = 16.dp, vertical = 12.dp)
                ) {
                    val canExport = uiState.videoInfo != null &&
                        uiState.segments.isNotEmpty() &&
                        uiState.exportState !is ExportState.Exporting

                    Button(
                        onClick = {
                            exoPlayer.pause()
                            viewModel.startExport()
                        },
                        enabled = canExport,
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(54.dp),
                        shape = RoundedCornerShape(14.dp),
                        colors = ButtonDefaults.buttonColors(
                            containerColor = MaterialTheme.colorScheme.primary,
                            contentColor = MaterialTheme.colorScheme.onPrimary
                        )
                    ) {
                        val suffix = if (uiState.segments.isNotEmpty()) {
                            "（合并 ${uiState.segments.size} 段）"
                        } else {
                            ""
                        }
                        Text(
                            text = "开始无损导出$suffix",
                            style = MaterialTheme.typography.titleMedium,
                            fontWeight = FontWeight.Bold
                        )
                    }
                }
            }
        }
    ) { innerPadding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .statusBarsPadding()
                .padding(innerPadding)
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 16.dp, vertical = 12.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            // 1. 顶部视频信息栏 + 「选择视频」按钮
            VideoInfoHeader(
                videoInfo = uiState.videoInfo,
                isLoading = uiState.isLoadingVideo,
                onPickVideo = {
                    exoPlayer.pause()
                    openVideoLauncher.launch(arrayOf("video/mp4", "video/*"))
                }
            )

            val info = uiState.videoInfo
            if (info == null) {
                // 未选择视频时的极简引导卡片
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
                            text = "支持在长视频中标记多个保留片段，自动丢弃中间未选中内容，\n" +
                                "以物理流复制方式 1~5 秒极速导出，画质与码率 100% 原样保留。",
                            style = MaterialTheme.typography.bodySmall,
                            textAlign = TextAlign.Center,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }
            } else {
                // 2. 中间预览播放器 + 精准时间轴
                VideoPlayerSection(
                    exoPlayer = exoPlayer,
                    durationMs = info.durationMs,
                    currentPositionMs = uiState.currentPositionMs,
                    isPlaying = uiState.isPlaying,
                    isMuted = uiState.isMuted,
                    draftStartMs = uiState.draftStartMs,
                    draftEndMs = uiState.draftEndMs,
                    segments = uiState.segments,
                    onTogglePlayPause = {
                        if (exoPlayer.isPlaying) {
                            exoPlayer.pause()
                        } else {
                            if (exoPlayer.playbackState == Player.STATE_ENDED) {
                                exoPlayer.seekTo(0L)
                            }
                            exoPlayer.play()
                        }
                    },
                    onToggleMute = viewModel::toggleMute,
                    onSeekTo = seekAndSync,
                    onNudgeMs = { deltaMs ->
                        seekAndSync(uiState.currentPositionMs + deltaMs)
                    }
                )

                // 3. 多段片段标记区（核心操作）
                SegmentControlSection(
                    draftStartMs = uiState.draftStartMs,
                    draftEndMs = uiState.draftEndMs,
                    onMarkStart = viewModel::markDraftStart,
                    onMarkEnd = viewModel::markDraftEnd,
                    onAddSegment = viewModel::addCurrentSegment
                )

                // 4. 已选保留片段列表 + 实时预估统计
                SegmentListSection(
                    segments = uiState.segments,
                    totalKeptDurationMs = uiState.normalizedKeptDurationMs,
                    estimatedOutputBytes = uiState.estimatedOutputBytes,
                    onJumpToSegment = { segment ->
                        seekAndSync(segment.startMs)
                    },
                    onRemoveSegment = viewModel::removeSegment,
                    onClearAll = viewModel::clearSegments
                )

                Spacer(modifier = Modifier.height(8.dp))
            }
        }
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
