package com.lossless.videocutter.ui.components

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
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
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.lossless.videocutter.engine.ValidatedEditorDraft
import com.lossless.videocutter.model.SpecAnalysisResult
import com.lossless.videocutter.model.SpecGroupItem
import com.lossless.videocutter.model.StoragePrecheckResult
import com.lossless.videocutter.util.AppPreferences
import com.lossless.videocutter.util.CrashLogger
import com.lossless.videocutter.util.FormatUtils
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 规格差异处理底部抽屉（ModalBottomSheet）：
 * 展示主力规格组与异类规格组，提供「一键移出异类，改走极速无损」与「按规格自动拆分为多个无损任务」。
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SpecOutlierBottomSheet(
    analysis: SpecAnalysisResult,
    onRemoveOutliers: () -> Unit,
    onSplitBySpecToQueue: () -> Unit,
    onDismiss: () -> Unit
) {
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)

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
                .padding(bottom = 16.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            Text(
                text = "视频规格差异分析",
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.Bold,
                color = MaterialTheme.colorScheme.onSurface
            )
            Text(
                text = "当前时间轴包含 ${analysis.groups.size} 组不同视频规格，直接合并需走后台硬件转码。你可以移出异类片段或按规格自动拆分，全程走极速无损直拷：",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )

            LazyColumn(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(max = 320.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                items(analysis.groups, key = { it.specKey.toString() }) { group ->
                    SpecGroupCard(group = group)
                }
            }

            Spacer(modifier = Modifier.height(2.dp))

            Button(
                onClick = onRemoveOutliers,
                enabled = analysis.hasOutliers,
                shape = RoundedCornerShape(12.dp),
                contentPadding = PaddingValues(vertical = 12.dp),
                colors = ButtonDefaults.buttonColors(
                    containerColor = Color(0xFF15803D),
                    contentColor = Color.White
                ),
                modifier = Modifier.fillMaxWidth()
            ) {
                Text(
                    text = "一键移出异类（${analysis.outlierSegmentCount} 段），改走极速无损",
                    style = MaterialTheme.typography.labelLarge,
                    fontWeight = FontWeight.Bold
                )
            }

            FilledTonalButton(
                onClick = onSplitBySpecToQueue,
                enabled = analysis.groups.size > 1,
                shape = RoundedCornerShape(12.dp),
                contentPadding = PaddingValues(vertical = 12.dp),
                modifier = Modifier.fillMaxWidth()
            ) {
                Text(
                    text = "按规格自动拆分为 ${analysis.groups.size} 个无损任务入队",
                    style = MaterialTheme.typography.labelLarge,
                    fontWeight = FontWeight.Bold
                )
            }

            OutlinedButton(
                onClick = onDismiss,
                shape = RoundedCornerShape(12.dp),
                modifier = Modifier.fillMaxWidth()
            ) {
                Text(
                    text = "保持现状（继续兼容合并）",
                    style = MaterialTheme.typography.labelMedium
                )
            }
        }
    }
}

@Composable
private fun SpecGroupCard(group: SpecGroupItem) {
    val badgeBg = if (group.isPrimary) Color(0xFF14532D) else Color(0xFF7C2D12)
    val badgeText = if (group.isPrimary) Color(0xFF4ADE80) else Color(0xFFFDBA74)
    val roleLabel = if (group.isPrimary) "主力规格组" else "异类规格组"

    Surface(
        shape = RoundedCornerShape(12.dp),
        color = MaterialTheme.colorScheme.surfaceVariant,
        modifier = Modifier.fillMaxWidth()
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(12.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Row(
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Surface(
                        shape = RoundedCornerShape(6.dp),
                        color = badgeBg
                    ) {
                        Text(
                            text = roleLabel,
                            style = MaterialTheme.typography.labelSmall,
                            fontWeight = FontWeight.Bold,
                            color = badgeText,
                            modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp)
                        )
                    }
                    Text(
                        text = group.specKey.displayLabel,
                        style = MaterialTheme.typography.labelMedium,
                        fontWeight = FontWeight.Bold,
                        color = MaterialTheme.colorScheme.onSurface
                    )
                }

                Text(
                    text = "${group.segments.size} 段 · ${FormatUtils.formatDurationChinese(group.totalDurationMs)}",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }

            val filesPreview = group.sourceNames.take(3).joinToString("、") +
                if (group.sourceNames.size > 3) " 等 ${group.sourceNames.size} 个文件" else ""
            Text(
                text = "文件：$filesPreview",
                style = MaterialTheme.typography.bodySmall,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
    }
}

/**
 * 入队前存储空间不足拦截弹窗。
 */
@Composable
fun StorageInsufficientDialog(
    result: StoragePrecheckResult,
    onDismiss: () -> Unit
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        shape = RoundedCornerShape(18.dp),
        title = {
            Text(
                text = "存储空间不足，已暂停入队",
                fontWeight = FontWeight.Bold,
                color = MaterialTheme.colorScheme.error
            )
        },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text(
                    text = "为避免导出到最后阶段因空间写满而失败，已拦截本次入队。",
                    style = MaterialTheme.typography.bodyMedium
                )
                Text(
                    text = "• 预计需要空间（含临时缓冲）：${FormatUtils.formatFileSizeMb(result.requiredBytes)}",
                    style = MaterialTheme.typography.bodySmall,
                    fontWeight = FontWeight.SemiBold,
                    color = MaterialTheme.colorScheme.onSurface
                )
                Text(
                    text = "• 当前可用空间：${FormatUtils.formatFileSizeMb(result.availableBytes)}",
                    style = MaterialTheme.typography.bodySmall,
                    fontWeight = FontWeight.SemiBold,
                    color = MaterialTheme.colorScheme.error
                )
                Text(
                    text = "请先清理手机存储空间，或在「导出任务列表」中将已完成任务的源视频移入回收站后再试。",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        },
        confirmButton = {
            Button(
                onClick = onDismiss,
                shape = RoundedCornerShape(10.dp)
            ) {
                Text("知道了")
            }
        }
    )
}

/**
 * 冷启动未完成剪辑草稿恢复弹窗。
 */
@Composable
fun DraftRecoveryDialog(
    draft: ValidatedEditorDraft,
    onRestore: () -> Unit,
    onDiscard: () -> Unit
) {
    val timeText = SimpleDateFormat("MM-dd HH:mm", Locale.getDefault()).format(Date(draft.savedAtMs))
    val totalDurMs = draft.segments.sumOf { it.durationMs }

    AlertDialog(
        onDismissRequest = onDiscard,
        shape = RoundedCornerShape(18.dp),
        title = {
            Text(
                text = "检测到上次未完成的剪辑",
                fontWeight = FontWeight.Bold
            )
        },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text(
                    text = "上次保存于 $timeText，共 ${draft.segments.size} 段视频（预计总长 ${FormatUtils.formatTimePrecise(totalDurMs)}），是否立即恢复？",
                    style = MaterialTheme.typography.bodyMedium
                )
                if (draft.droppedMissingCount > 0) {
                    Text(
                        text = "注：已自动剔除 ${draft.droppedMissingCount} 个在相册中被删除或移动的失效片段。",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }
        },
        confirmButton = {
            Button(
                onClick = onRestore,
                shape = RoundedCornerShape(10.dp)
            ) {
                Text("恢复草稿", fontWeight = FontWeight.Bold)
            }
        },
        dismissButton = {
            TextButton(onClick = onDiscard) {
                Text("丢弃", color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
    )
}

/**
 * Android 10 (API 29) 及以下清理源视频前的 App 内二次确认弹窗。
 */
@Composable
fun LegacyDeleteSourceConfirmDialog(
    fileCount: Int,
    onConfirmDelete: () -> Unit,
    onDismiss: () -> Unit
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        shape = RoundedCornerShape(18.dp),
        title = {
            Text(
                text = "确认删除 $fileCount 个原视频？",
                fontWeight = FontWeight.Bold,
                color = MaterialTheme.colorScheme.error
            )
        },
        text = {
            Text(
                text = "当前系统版本不支持原生回收站，确认后将直接删除这 $fileCount 个源视频原片（已导出的成品视频已独立保存在您设定的导出目录中，不受影响）。",
                style = MaterialTheme.typography.bodyMedium
            )
        },
        confirmButton = {
            Button(
                onClick = onConfirmDelete,
                shape = RoundedCornerShape(10.dp),
                colors = ButtonDefaults.buttonColors(
                    containerColor = MaterialTheme.colorScheme.error,
                    contentColor = Color.White
                )
            ) {
                Text("确认删除原片", fontWeight = FontWeight.Bold)
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text("取消")
            }
        }
    )
}

/**
 * 设置与隐私清痕底部抽屉（ModalBottomSheet）：
 * 1. 视频导出位置：支持通过 SAF 选择任意独立文件夹（彻底解绑 App 沙盒）或恢复默认相册目录；
 * 2. 隐私与缓存清理：一键清理缩略图/临时缓存/草稿/已完成记录，以及「退出时自动清理」开关。
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SettingsBottomSheet(
    customExportDisplayPath: String?,
    privateCacheSizeBytes: Long,
    isCleaningCache: Boolean,
    autoCleanOnExit: Boolean,
    autoCleanSourceAfterExport: Boolean,
    hdrToSdrEnabled: Boolean,
    onPickCustomExportFolder: () -> Unit,
    onResetDefaultExportFolder: () -> Unit,
    onCleanCachesAndRecords: () -> Unit,
    onToggleAutoCleanOnExit: (Boolean) -> Unit,
    onToggleAutoCleanSourceAfterExport: (Boolean) -> Unit,
    onToggleHdrToSdr: (Boolean) -> Unit,
    onViewLastCrashLog: () -> Unit,
    onDismiss: () -> Unit
) {
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
        shape = RoundedCornerShape(topStart = 20.dp, topEnd = 20.dp),
        containerColor = MaterialTheme.colorScheme.surface
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .navigationBarsPadding()
                .padding(horizontal = 16.dp)
                .padding(bottom = 18.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            Text(
                text = "导出与隐私设置",
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.Bold,
                color = MaterialTheme.colorScheme.onSurface
            )

            // 1. 视频导出位置
            Surface(
                shape = RoundedCornerShape(14.dp),
                color = MaterialTheme.colorScheme.surfaceVariant,
                modifier = Modifier.fillMaxWidth()
            ) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(14.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Text(
                        text = "视频导出位置",
                        style = MaterialTheme.typography.labelLarge,
                        fontWeight = FontWeight.Bold,
                        color = MaterialTheme.colorScheme.primary
                    )
                    Text(
                        text = customExportDisplayPath?.let { "独立文件夹 · $it" }
                            ?: AppPreferences.DEFAULT_EXPORT_DISPLAY_LABEL,
                        style = MaterialTheme.typography.bodyMedium,
                        fontWeight = FontWeight.SemiBold,
                        color = MaterialTheme.colorScheme.onSurface
                    )
                    Text(
                        text = "导出成品直接写入公共目录或您选定的独立文件夹，与 App 沙盒彻底解绑，卸载或移动 App 不会丢失视频。",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Button(
                            onClick = onPickCustomExportFolder,
                            shape = RoundedCornerShape(10.dp),
                            contentPadding = PaddingValues(horizontal = 12.dp, vertical = 8.dp),
                            modifier = Modifier.weight(1.2f)
                        ) {
                            Text(
                                text = "选择独立文件夹",
                                style = MaterialTheme.typography.labelMedium,
                                fontWeight = FontWeight.Bold
                            )
                        }
                        if (customExportDisplayPath != null) {
                            OutlinedButton(
                                onClick = onResetDefaultExportFolder,
                                shape = RoundedCornerShape(10.dp),
                                contentPadding = PaddingValues(horizontal = 10.dp, vertical = 8.dp),
                                modifier = Modifier.weight(1f)
                            ) {
                                Text(
                                    text = "恢复默认相册目录",
                                    style = MaterialTheme.typography.labelSmall,
                                    fontWeight = FontWeight.SemiBold
                                )
                            }
                        }
                    }
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        Column(
                            modifier = Modifier
                                .weight(1f)
                                .padding(end = 10.dp)
                        ) {
                            Text(
                                text = "兼容转码时自动 HDR 转 SDR",
                                style = MaterialTheme.typography.bodyMedium,
                                fontWeight = FontWeight.Medium,
                                color = MaterialTheme.colorScheme.onSurface
                            )
                            Text(
                                text = "仅对异规格硬件转码生效，防止 HDR 视频发社交平台发灰过曝",
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                        Switch(
                            checked = hdrToSdrEnabled,
                            onCheckedChange = onToggleHdrToSdr
                        )
                    }
                }
            }

            // 2. 隐私与缓存清理
            Surface(
                shape = RoundedCornerShape(14.dp),
                color = MaterialTheme.colorScheme.surfaceVariant,
                modifier = Modifier.fillMaxWidth()
            ) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(14.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            text = "隐私与缓存清理",
                            style = MaterialTheme.typography.labelLarge,
                            fontWeight = FontWeight.Bold,
                            color = MaterialTheme.colorScheme.primary
                        )
                        Text(
                            text = "当前占用 ${FormatUtils.formatFileSizeMb(privateCacheSizeBytes)}",
                            style = MaterialTheme.typography.labelSmall,
                            fontWeight = FontWeight.SemiBold,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }

                    FilledTonalButton(
                        onClick = onCleanCachesAndRecords,
                        enabled = !isCleaningCache,
                        shape = RoundedCornerShape(10.dp),
                        contentPadding = PaddingValues(vertical = 10.dp),
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Text(
                            text = if (isCleaningCache) "正在清理缓存与记录…" else "立即清理缓存与记录",
                            style = MaterialTheme.typography.labelLarge,
                            fontWeight = FontWeight.Bold
                        )
                    }

                    Text(
                        text = "清空缩略图缓存、非活跃导出临时文件、剪辑草稿及已完成任务记录；绝不删除已导出视频，不影响正在进行的后台任务。",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        Column(
                            modifier = Modifier
                                .weight(1f)
                                .padding(end = 10.dp)
                        ) {
                            Text(
                                text = "导出完成后自动清理源视频",
                                style = MaterialTheme.typography.bodyMedium,
                                fontWeight = FontWeight.Medium,
                                color = MaterialTheme.colorScheme.onSurface
                            )
                            Text(
                                text = "新视频导出校验无误后，自动唤起系统确认将源视频移入回收站（30天内可恢复）",
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                        Switch(
                            checked = autoCleanSourceAfterExport,
                            onCheckedChange = onToggleAutoCleanSourceAfterExport
                        )
                    }

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        Column(
                            modifier = Modifier
                                .weight(1f)
                                .padding(end = 10.dp)
                        ) {
                            Text(
                                text = "退出时自动清理缩略图与任务记录",
                                style = MaterialTheme.typography.bodyMedium,
                                fontWeight = FontWeight.Medium,
                                color = MaterialTheme.colorScheme.onSurface
                            )
                            Text(
                                text = "无活跃后台任务且退到后台或退出时自动清痕",
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                        Switch(
                            checked = autoCleanOnExit,
                            onCheckedChange = onToggleAutoCleanOnExit
                        )
                    }
                }
            }

            // 3. 诊断与崩溃日志排查入口
            OutlinedButton(
                onClick = onViewLastCrashLog,
                shape = RoundedCornerShape(10.dp),
                contentPadding = PaddingValues(vertical = 10.dp),
                modifier = Modifier.fillMaxWidth()
            ) {
                Text(
                    text = "查看最近崩溃日志",
                    style = MaterialTheme.typography.labelLarge,
                    fontWeight = FontWeight.SemiBold
                )
            }
        }
    }
}

/**
 * 崩溃日志展示与复制弹窗（下次启动自动检测未读崩溃或设置页手动查看）：
 * 仅展示前几十行关键堆栈，支持一键复制完整堆栈或清除日志，防超长文本卡顿。
 */
@Composable
fun CrashReportDialog(
    title: String,
    fullLog: String,
    onCopyFullLog: () -> Unit,
    onClearLog: () -> Unit,
    onDismiss: () -> Unit
) {
    val previewText = CrashLogger.extractPreviewLines(fullLog, maxLines = 36)

    AlertDialog(
        onDismissRequest = onDismiss,
        shape = RoundedCornerShape(18.dp),
        title = {
            Text(
                text = title,
                fontWeight = FontWeight.Bold,
                color = MaterialTheme.colorScheme.error
            )
        },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(
                    text = "以下为关键诊断信息与崩溃堆栈预览，请点击「一键复制完整日志」发送给开发者定位修复：",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                Surface(
                    shape = RoundedCornerShape(10.dp),
                    color = Color(0xFF0B1120),
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(min = 120.dp, max = 300.dp)
                ) {
                    Text(
                        text = previewText,
                        style = MaterialTheme.typography.bodySmall,
                        fontFamily = FontFamily.Monospace,
                        fontSize = 11.sp,
                        lineHeight = 15.sp,
                        color = Color(0xFFE2E8F0),
                        modifier = Modifier
                            .fillMaxWidth()
                            .verticalScroll(rememberScrollState())
                            .padding(10.dp)
                    )
                }
            }
        },
        confirmButton = {
            Button(
                onClick = onCopyFullLog,
                shape = RoundedCornerShape(10.dp)
            ) {
                Text("一键复制完整日志", fontWeight = FontWeight.Bold)
            }
        },
        dismissButton = {
            Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                TextButton(onClick = onClearLog) {
                    Text("清除日志", color = MaterialTheme.colorScheme.error)
                }
                TextButton(onClick = onDismiss) {
                    Text("关闭")
                }
            }
        }
    )
}
