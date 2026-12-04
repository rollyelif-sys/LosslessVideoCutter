package com.lossless.videocutter.ui.components

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.lossless.videocutter.model.CompatibilityItemRow
import com.lossless.videocutter.model.ExportMode
import com.lossless.videocutter.model.ExportResult
import com.lossless.videocutter.model.ExportTask
import com.lossless.videocutter.model.ExportTaskStatus
import com.lossless.videocutter.model.QueueThermalState
import com.lossless.videocutter.model.VideoIncompatibilityReport
import com.lossless.videocutter.util.FormatUtils
import java.util.Locale
import kotlin.math.roundToInt

/**
 * 点击「开始无损导出」后弹出的非阻塞快捷操作浮条（约 5 秒自动收起）：
 * 支持一键重置编辑器并打开选片页切下一个视频，或留在当前页继续微调。
 */
@Composable
fun EnqueuedQuickSwitchBanner(
    visible: Boolean,
    activeQueueCount: Int,
    autoCleanSourceAfterExport: Boolean,
    onToggleAutoCleanSourceAfterExport: (Boolean) -> Unit,
    onPickNextVideo: () -> Unit,
    onStayHere: () -> Unit,
    modifier: Modifier = Modifier
) {
    AnimatedVisibility(
        visible = visible,
        enter = slideInVertically(initialOffsetY = { it / 2 }) + fadeIn(),
        exit = slideOutVertically(targetOffsetY = { it / 2 }) + fadeOut(),
        modifier = modifier
    ) {
        Surface(
            shape = RoundedCornerShape(14.dp),
            color = Color(0xFF1E293B),
            tonalElevation = 8.dp,
            shadowElevation = 8.dp,
            modifier = Modifier.fillMaxWidth()
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 14.dp, vertical = 10.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Text(
                        text = "✓ 已加入后台导出队列",
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.Bold,
                        color = Color(0xFF4ADE80)
                    )
                    if (activeQueueCount > 0) {
                        Text(
                            text = "后台处理中 ($activeQueueCount)",
                            style = MaterialTheme.typography.labelSmall,
                            color = Color(0xFFCBD5E1)
                        )
                    }
                }

                // 自动清理源视频状态提示与快捷开启/关闭入口
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Text(
                        text = if (autoCleanSourceAfterExport) {
                            "♻ 导出完成后将自动询问移入回收站"
                        } else {
                            "导出后自动清理源视频：未开启"
                        },
                        style = MaterialTheme.typography.labelSmall,
                        color = if (autoCleanSourceAfterExport) Color(0xFF86EFAC) else Color(0xFF94A3B8),
                        modifier = Modifier.weight(1f)
                    )
                    TextButton(
                        onClick = { onToggleAutoCleanSourceAfterExport(!autoCleanSourceAfterExport) },
                        contentPadding = PaddingValues(horizontal = 8.dp, vertical = 0.dp),
                        modifier = Modifier.height(26.dp)
                    ) {
                        Text(
                            text = if (autoCleanSourceAfterExport) "关闭" else "一键开启",
                            style = MaterialTheme.typography.labelSmall,
                            fontWeight = FontWeight.Bold,
                            color = if (autoCleanSourceAfterExport) Color(0xFFCBD5E1) else Color(0xFF38BDF8)
                        )
                    }
                }

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Button(
                        onClick = onPickNextVideo,
                        shape = RoundedCornerShape(10.dp),
                        contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp),
                        modifier = Modifier.weight(1.15f)
                    ) {
                        Text(
                            text = "选下一个视频",
                            style = MaterialTheme.typography.labelMedium,
                            fontWeight = FontWeight.Bold
                        )
                    }
                    OutlinedButton(
                        onClick = onStayHere,
                        shape = RoundedCornerShape(10.dp),
                        contentPadding = PaddingValues(horizontal = 10.dp, vertical = 6.dp),
                        modifier = Modifier.weight(1f)
                    ) {
                        Text(
                            text = "留在此页微调",
                            style = MaterialTheme.typography.labelMedium,
                            color = Color.White
                        )
                    }
                }
            }
        }
    }
}

/**
 * 顶部「导出任务」胶囊点击展开的非阻塞导出任务队列面板（ModalBottomSheet）：
 * 分区展示「进行中」「排队中」「已完成 / 失败」。
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ExportQueueBottomSheet(
    tasks: List<ExportTask>,
    thermalState: QueueThermalState,
    autoCleanSourceAfterExport: Boolean,
    onToggleAutoCleanSourceAfterExport: (Boolean) -> Unit,
    onResumeFromThermalPause: () -> Unit,
    onCancelRunningTask: (String) -> Unit,
    onRemoveQueuedTask: (String) -> Unit,
    onClearFinishedTasks: () -> Unit,
    onPlayOutput: (ExportResult) -> Unit,
    onCleanSourceVideos: (ExportTask) -> Unit,
    onCleanAllCompletedSources: (List<ExportTask>) -> Unit,
    onViewSessionLogs: () -> Unit = {},
    onDismiss: () -> Unit
) {
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)

    val runningTasks = tasks.filter { it.status == ExportTaskStatus.RUNNING }
    val queuedTasks = tasks.filter { it.status == ExportTaskStatus.QUEUED }
    val finishedTasks = tasks
        .filter {
            it.status == ExportTaskStatus.COMPLETED ||
                it.status == ExportTaskStatus.FAILED ||
                it.status == ExportTaskStatus.CANCELLED
        }
        .asReversed()
    val cleanableCompletedTasks = finishedTasks.filter {
        it.status == ExportTaskStatus.COMPLETED &&
            !it.sourceCleaned &&
            it.result != null &&
            it.result.outputSizeBytes > 0L &&
            it.sourceUris.isNotEmpty()
    }
    val totalCleanableSourceCount = cleanableCompletedTasks
        .flatMap { it.sourceUris }
        .distinct()
        .size

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
        shape = RoundedCornerShape(topStart = 20.dp, topEnd = 20.dp),
        containerColor = MaterialTheme.colorScheme.surface
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .navigationBarsPadding()
                .padding(horizontal = 16.dp)
                .padding(bottom = 16.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = "导出任务列表",
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.Bold,
                        color = MaterialTheme.colorScheme.onSurface
                    )
                    Text(
                        text = "同规格极速无损直拷 · 异规格后台硬件转码 · 锁屏不中断",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }

                Row(verticalAlignment = Alignment.CenterVertically) {
                    TextButton(onClick = onViewSessionLogs) {
                        Text(
                            text = "📋 日志",
                            style = MaterialTheme.typography.labelMedium,
                            fontWeight = FontWeight.SemiBold
                        )
                    }
                    if (finishedTasks.isNotEmpty()) {
                        TextButton(onClick = onClearFinishedTasks) {
                            Text(
                                text = "清空已完成",
                                style = MaterialTheme.typography.labelMedium,
                                fontWeight = FontWeight.SemiBold
                            )
                        }
                    }
                }
            }

            Spacer(modifier = Modifier.height(10.dp))

            // 导出后自动清理源视频快捷开关条
            Surface(
                shape = RoundedCornerShape(12.dp),
                color = MaterialTheme.colorScheme.surfaceVariant,
                modifier = Modifier.fillMaxWidth()
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 12.dp, vertical = 8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Column(
                        modifier = Modifier
                            .weight(1f)
                            .padding(end = 8.dp)
                    ) {
                        Text(
                            text = "导出完成后自动清理源视频",
                            style = MaterialTheme.typography.labelLarge,
                            fontWeight = FontWeight.SemiBold,
                            color = MaterialTheme.colorScheme.onSurface
                        )
                        Text(
                            text = if (autoCleanSourceAfterExport) {
                                "已开启：校验无误后自动唤起系统回收站确认（30天可恢复）"
                            } else {
                                "未开启：可手动清理单条或一键批量清理已完成任务"
                            },
                            style = MaterialTheme.typography.labelSmall,
                            color = if (autoCleanSourceAfterExport) Color(0xFF4ADE80) else MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                    Switch(
                        checked = autoCleanSourceAfterExport,
                        onCheckedChange = onToggleAutoCleanSourceAfterExport
                    )
                }
            }

            if (cleanableCompletedTasks.size >= 2 && totalCleanableSourceCount > 0) {
                Spacer(modifier = Modifier.height(8.dp))
                FilledTonalButton(
                    onClick = { onCleanAllCompletedSources(cleanableCompletedTasks) },
                    shape = RoundedCornerShape(10.dp),
                    contentPadding = PaddingValues(horizontal = 12.dp, vertical = 8.dp),
                    colors = ButtonDefaults.filledTonalButtonColors(
                        containerColor = MaterialTheme.colorScheme.errorContainer,
                        contentColor = MaterialTheme.colorScheme.onErrorContainer
                    ),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Text(
                        text = "一键清理全部已完成任务的源视频（${cleanableCompletedTasks.size} 个任务 · 共 $totalCleanableSourceCount 个源视频）",
                        style = MaterialTheme.typography.labelMedium,
                        fontWeight = FontWeight.Bold,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
            }

            Spacer(modifier = Modifier.height(10.dp))

            if (thermalState !is QueueThermalState.Normal) {
                ThermalStatusBanner(
                    thermalState = thermalState,
                    onResumeNow = onResumeFromThermalPause
                )
                Spacer(modifier = Modifier.height(10.dp))
            }

            if (tasks.isEmpty()) {
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(vertical = 36.dp),
                    contentAlignment = Alignment.Center
                ) {
                    Text(
                        text = "当前暂无导出任务，剪辑完成后点击「开始无损导出」即可加入后台队列",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            } else {
                LazyColumn(
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(max = 460.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    if (runningTasks.isNotEmpty()) {
                        item(key = "header_running") {
                            QueueSectionHeader(title = "进行中 (${runningTasks.size})")
                        }
                        items(runningTasks, key = { it.taskId }) { task ->
                            RunningTaskCard(
                                task = task,
                                onCancel = { onCancelRunningTask(task.taskId) }
                            )
                        }
                    }

                    if (queuedTasks.isNotEmpty()) {
                        item(key = "header_queued") {
                            QueueSectionHeader(title = "排队中 (${queuedTasks.size})")
                        }
                        items(queuedTasks, key = { it.taskId }) { task ->
                            QueuedTaskCard(
                                task = task,
                                onRemove = { onRemoveQueuedTask(task.taskId) }
                            )
                        }
                    }

                    if (finishedTasks.isNotEmpty()) {
                        item(key = "header_finished") {
                            QueueSectionHeader(title = "已完成 / 失败 (${finishedTasks.size})")
                        }
                        items(finishedTasks, key = { it.taskId }) { task ->
                            FinishedTaskCard(
                                task = task,
                                onPlayOutput = onPlayOutput,
                                onCleanSourceVideos = { onCleanSourceVideos(task) }
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun ThermalStatusBanner(
    thermalState: QueueThermalState,
    onResumeNow: () -> Unit
) {
    val (bgColor, titleColor, titleText, detailText) = when (thermalState) {
        is QueueThermalState.OverheatPaused -> {
            val temp = thermalState.temperatureCelsius?.let { String.format(Locale.US, "（%.1f°C）", it) }.orEmpty()
            Quad(
                Color(0xFF450A0A),
                Color(0xFFFCA5A5),
                "设备高温保护，已暂停后续排队任务$temp",
                "等待降温后自动恢复，或点击右侧手动继续"
            )
        }
        is QueueThermalState.CoolingDown -> {
            val temp = thermalState.temperatureCelsius?.let { String.format(Locale.US, "（%.1f°C）", it) }.orEmpty()
            Quad(
                Color(0xFF431407),
                Color(0xFFFDBA74),
                "设备温度偏高，已启用温控冷却$temp",
                "约 ${thermalState.remainingSeconds} 秒后自动继续下一个任务"
            )
        }
        QueueThermalState.Normal -> return
    }

    Surface(
        shape = RoundedCornerShape(12.dp),
        color = bgColor,
        modifier = Modifier.fillMaxWidth()
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 12.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Column(
                modifier = Modifier
                    .weight(1f)
                    .padding(end = 8.dp),
                verticalArrangement = Arrangement.spacedBy(2.dp)
            ) {
                Text(
                    text = titleText,
                    style = MaterialTheme.typography.labelLarge,
                    fontWeight = FontWeight.Bold,
                    color = titleColor
                )
                Text(
                    text = detailText,
                    style = MaterialTheme.typography.labelSmall,
                    color = Color(0xFFE2E8F0)
                )
            }
            FilledTonalButton(
                onClick = onResumeNow,
                shape = RoundedCornerShape(8.dp),
                contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp)
            ) {
                Text(
                    text = "立即继续",
                    style = MaterialTheme.typography.labelSmall,
                    fontWeight = FontWeight.Bold
                )
            }
        }
    }
}

private data class Quad<A, B, C, D>(val first: A, val second: B, val third: C, val fourth: D)

@Composable
private fun QueueSectionHeader(title: String) {
    Text(
        text = title,
        style = MaterialTheme.typography.labelLarge,
        fontWeight = FontWeight.Bold,
        color = MaterialTheme.colorScheme.primary,
        modifier = Modifier.padding(top = 4.dp)
    )
}

@Composable
private fun RunningTaskCard(
    task: ExportTask,
    onCancel: () -> Unit
) {
    val pct = (task.progress * 100f).roundToInt().coerceIn(0, 100)
    Surface(
        shape = RoundedCornerShape(12.dp),
        color = MaterialTheme.colorScheme.surfaceVariant,
        modifier = Modifier.fillMaxWidth()
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(12.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = task.title,
                        style = MaterialTheme.typography.bodyMedium,
                        fontWeight = FontWeight.SemiBold,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        color = MaterialTheme.colorScheme.onSurface
                    )
                    Text(
                        text = "进度 $pct% · 第 ${task.currentSegment} / ${task.totalSegments} 段",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }

                TextButton(
                    onClick = onCancel,
                    contentPadding = PaddingValues(horizontal = 8.dp, vertical = 4.dp)
                ) {
                    Text(
                        text = "取消",
                        style = MaterialTheme.typography.labelMedium,
                        fontWeight = FontWeight.SemiBold,
                        color = MaterialTheme.colorScheme.error
                    )
                }
            }

            LinearProgressIndicator(
                progress = { task.progress.coerceIn(0f, 1f) },
                modifier = Modifier.fillMaxWidth()
            )
        }
    }
}

@Composable
private fun QueuedTaskCard(
    task: ExportTask,
    onRemove: () -> Unit
) {
    Surface(
        shape = RoundedCornerShape(12.dp),
        color = MaterialTheme.colorScheme.surfaceVariant,
        modifier = Modifier.fillMaxWidth()
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 12.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = task.title,
                    style = MaterialTheme.typography.bodyMedium,
                    fontWeight = FontWeight.Medium,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    color = MaterialTheme.colorScheme.onSurface
                )
                Text(
                    text = "预计时长 ${FormatUtils.formatTimePrecise(task.estimatedDurationMs)} · 约 ${FormatUtils.formatFileSizeMb(task.estimatedSizeBytes)} · 共 ${task.totalSegments} 段",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }

            OutlinedButton(
                onClick = onRemove,
                shape = RoundedCornerShape(8.dp),
                contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp)
            ) {
                Text(
                    text = "移出队列",
                    style = MaterialTheme.typography.labelSmall
                )
            }
        }
    }
}

@Composable
private fun FinishedTaskCard(
    task: ExportTask,
    onPlayOutput: (ExportResult) -> Unit,
    onCleanSourceVideos: () -> Unit
) {
    Surface(
        shape = RoundedCornerShape(12.dp),
        color = MaterialTheme.colorScheme.surfaceVariant,
        modifier = Modifier.fillMaxWidth()
    ) {
        when (task.status) {
            ExportTaskStatus.COMPLETED -> {
                val res = task.result
                val reductionText = if (res != null && res.originalSizeBytes > 0L && res.outputSizeBytes > 0L) {
                    val deltaPct = (1.0 - res.outputSizeBytes.toDouble() / res.originalSizeBytes.toDouble()) * 100.0
                    if (deltaPct >= 0.0) {
                        String.format(Locale.US, "（减少 %.1f%%）", deltaPct)
                    } else {
                        ""
                    }
                } else {
                    ""
                }

                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 12.dp, vertical = 10.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        Column(
                            modifier = Modifier
                                .weight(1f)
                                .padding(end = 8.dp),
                            verticalArrangement = Arrangement.spacedBy(2.dp)
                        ) {
                            Text(
                                text = res?.displayName ?: task.title,
                                style = MaterialTheme.typography.bodyMedium,
                                fontWeight = FontWeight.SemiBold,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                color = MaterialTheme.colorScheme.onSurface
                            )
                            if (res != null) {
                                Text(
                                    text = "耗时 ${FormatUtils.formatElapsedSeconds(res.elapsedMs)} · 大小 ${FormatUtils.formatFileSizeMb(res.outputSizeBytes)}$reductionText",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = Color(0xFF4ADE80)
                                )
                                Text(
                                    text = res.displayPath,
                                    style = MaterialTheme.typography.labelSmall,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                        }

                        if (res != null) {
                            FilledTonalButton(
                                onClick = { onPlayOutput(res) },
                                shape = RoundedCornerShape(8.dp),
                                contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp),
                                colors = ButtonDefaults.filledTonalButtonColors(
                                    containerColor = MaterialTheme.colorScheme.primaryContainer,
                                    contentColor = MaterialTheme.colorScheme.onPrimaryContainer
                                )
                            ) {
                                Text(
                                    text = "播放",
                                    style = MaterialTheme.typography.labelMedium,
                                    fontWeight = FontWeight.Bold
                                )
                            }
                        }
                    }

                    // 仅对 COMPLETED 且输出文件真实存在（size > 0）且包含源清单的任务展示「清理源视频」按钮
                    if (res != null && res.outputSizeBytes > 0L && task.sourceUris.isNotEmpty()) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.End
                        ) {
                            if (task.sourceCleaned) {
                                OutlinedButton(
                                    onClick = {},
                                    enabled = false,
                                    shape = RoundedCornerShape(8.dp),
                                    contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp)
                                ) {
                                    Text(
                                        text = "✓ 已移入回收站",
                                        style = MaterialTheme.typography.labelSmall
                                    )
                                }
                            } else {
                                OutlinedButton(
                                    onClick = onCleanSourceVideos,
                                    shape = RoundedCornerShape(8.dp),
                                    contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp)
                                ) {
                                    Text(
                                        text = "清理源视频（${task.sourceUris.size} 个）",
                                        style = MaterialTheme.typography.labelSmall,
                                        color = MaterialTheme.colorScheme.error,
                                        fontWeight = FontWeight.SemiBold
                                    )
                                }
                            }
                        }
                    }
                }
            }

            ExportTaskStatus.FAILED, ExportTaskStatus.CANCELLED -> {
                val isCancelled = task.status == ExportTaskStatus.CANCELLED
                val badgeText = if (isCancelled) "已取消" else "导出失败"
                val badgeColor = if (isCancelled) {
                    MaterialTheme.colorScheme.onSurfaceVariant
                } else {
                    MaterialTheme.colorScheme.error
                }

                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 12.dp, vertical = 10.dp),
                    verticalArrangement = Arrangement.spacedBy(4.dp)
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            text = task.title,
                            style = MaterialTheme.typography.bodyMedium,
                            fontWeight = FontWeight.Medium,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            color = MaterialTheme.colorScheme.onSurface,
                            modifier = Modifier.weight(1f)
                        )
                        Text(
                            text = badgeText,
                            style = MaterialTheme.typography.labelSmall,
                            fontWeight = FontWeight.Bold,
                            color = badgeColor
                        )
                    }
                    if (!task.errorMessage.isNullOrBlank()) {
                        Text(
                            text = task.errorMessage,
                            style = MaterialTheme.typography.bodySmall,
                            color = badgeColor
                        )
                    }
                }
            }

            else -> Unit
        }
    }
}

@Composable
fun CoverPreviewDialog(
    coverBitmap: ImageBitmap?,
    coverKeyframeUs: Long?,
    currentEditedTimeText: String,
    onSetCurrentFrameAsCover: () -> Unit,
    onClearCover: () -> Unit,
    onDismiss: () -> Unit
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        shape = RoundedCornerShape(18.dp),
        title = {
            Text(
                text = "设置视频封面（无损）",
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.Bold
            )
        },
        text = {
            Column(
                modifier = Modifier.fillMaxWidth(),
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .aspectRatio(16f / 9f)
                        .clip(RoundedCornerShape(12.dp))
                        .background(Color.Black),
                    contentAlignment = Alignment.Center
                ) {
                    if (coverBitmap != null) {
                        Image(
                            bitmap = coverBitmap,
                            contentDescription = "已选视频封面",
                            contentScale = ContentScale.Fit,
                            modifier = Modifier.fillMaxWidth()
                        )
                    } else {
                        Text(
                            text = "尚未设置自定义封面\n（默认使用视频第 1 帧）",
                            style = MaterialTheme.typography.bodySmall,
                            color = Color(0xFF94A3B8)
                        )
                    }
                }

                if (coverKeyframeUs != null) {
                    Text(
                        text = "当前封面帧位置：${FormatUtils.formatTimePrecise(coverKeyframeUs / 1000L)}（纯比特流无损前置 1 帧，确保系统相册 100% 识别）",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.primary
                    )
                } else {
                    Text(
                        text = "可将当前指针画面（$currentEditedTimeText）设为封面，导出时纯流复制前置 1 帧关键帧，零重编码且不增加体积。",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }
        },
        confirmButton = {
            Button(
                onClick = {
                    onSetCurrentFrameAsCover()
                    onDismiss()
                },
                shape = RoundedCornerShape(10.dp)
            ) {
                Text(text = if (coverKeyframeUs != null) "更新为当前画面" else "设为当前画面")
            }
        },
        dismissButton = {
            Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                if (coverKeyframeUs != null) {
                    TextButton(
                        onClick = {
                            onClearCover()
                            onDismiss()
                        }
                    ) {
                        Text(text = "清除封面", color = MaterialTheme.colorScheme.error)
                    }
                }
                OutlinedButton(
                    onClick = onDismiss,
                    shape = RoundedCornerShape(10.dp)
                ) {
                    Text(text = "关闭")
                }
            }
        }
    )
}

@Composable
fun IncompatibilityAlertDialog(
    reports: List<VideoIncompatibilityReport>,
    extraErrorNotes: List<String> = emptyList(),
    onDismiss: () -> Unit
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        shape = RoundedCornerShape(18.dp),
        title = {
            Text(
                text = "参数不一致，无法无损合并",
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.Bold,
                color = MaterialTheme.colorScheme.error
            )
        },
        text = {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                Text(
                    text = "纯流复制（零重编码）要求合并视频的底层轨道参数一致，标红项为不匹配参数：",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )

                reports.forEach { report ->
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(12.dp))
                            .background(MaterialTheme.colorScheme.surfaceVariant)
                            .padding(10.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        Text(
                            text = "对比文件：${report.candidateVideoName}",
                            style = MaterialTheme.typography.labelLarge,
                            fontWeight = FontWeight.Bold,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            color = MaterialTheme.colorScheme.onSurface
                        )

                        // 表头：参数 | 当前基准视频 | 新选视频
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(6.dp)
                        ) {
                            Text(
                                text = "参数项",
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.weight(0.9f)
                            )
                            Text(
                                text = "当前基准视频",
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.weight(1.05f)
                            )
                            Text(
                                text = "新选视频",
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.weight(1.05f)
                            )
                        }

                        report.rows.forEach { row ->
                            ComparisonParamRow(row = row)
                        }
                    }
                }

                extraErrorNotes.forEach { note ->
                    Text(
                        text = note,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error
                    )
                }
            }
        },
        confirmButton = {
            Button(
                onClick = onDismiss,
                shape = RoundedCornerShape(10.dp)
            ) {
                Text(text = "知道了")
            }
        }
    )
}

@Composable
private fun ComparisonParamRow(row: CompatibilityItemRow) {
    val rowBg = if (row.isMatched) {
        Color.Transparent
    } else {
        MaterialTheme.colorScheme.error.copy(alpha = 0.16f)
    }
    val valueColor = if (row.isMatched) {
        MaterialTheme.colorScheme.onSurface
    } else {
        MaterialTheme.colorScheme.error
    }

    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(6.dp))
            .background(rowBg)
            .padding(horizontal = 6.dp, vertical = 4.dp),
        horizontalArrangement = Arrangement.spacedBy(6.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text(
            text = (if (row.isMatched) "✓ " else "✗ ") + row.paramName,
            style = MaterialTheme.typography.labelSmall,
            fontWeight = if (row.isMatched) FontWeight.Normal else FontWeight.Bold,
            color = valueColor,
            modifier = Modifier.weight(0.9f)
        )
        Text(
            text = row.baseValue,
            style = MaterialTheme.typography.labelSmall,
            fontWeight = if (row.isMatched) FontWeight.Normal else FontWeight.SemiBold,
            color = valueColor,
            modifier = Modifier.weight(1.05f)
        )
        Text(
            text = row.candidateValue,
            style = MaterialTheme.typography.labelSmall,
            fontWeight = if (row.isMatched) FontWeight.Normal else FontWeight.Bold,
            color = valueColor,
            modifier = Modifier.weight(1.05f)
        )
    }
}
