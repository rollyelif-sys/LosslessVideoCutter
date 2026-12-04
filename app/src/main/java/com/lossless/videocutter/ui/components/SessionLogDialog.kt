package com.lossless.videocutter.ui.components

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.widget.Toast
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.lossless.videocutter.util.SessionLogInfo
import com.lossless.videocutter.util.SessionLogger
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * 剪辑与导出诊断日志查看弹窗：
 * - 自动按每轮剪辑保存最近 5 轮日志，顶部可切换查看任意一轮；
 * - 支持「转发 .log 文件（微信/QQ/系统分享）」「一键复制全文」与「清空日志」，方便直接转发排错。
 */
@Composable
fun SessionLogDialog(
    onDismiss: () -> Unit
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var sessions by remember { mutableStateOf<List<SessionLogInfo>>(emptyList()) }
    var selectedIdx by remember { mutableIntStateOf(0) }
    var logContent by remember { mutableStateOf("正在读取日志…") }
    var refreshTrigger by remember { mutableIntStateOf(0) }

    LaunchedEffect(refreshTrigger) {
        val loaded = withContext(Dispatchers.IO) {
            SessionLogger.listSessions(context)
        }
        sessions = loaded
        selectedIdx = 0
        logContent = if (loaded.isNotEmpty()) {
            withContext(Dispatchers.IO) { SessionLogger.readSession(loaded[0].file) }
        } else {
            "暂无剪辑与导出日志"
        }
    }

    LaunchedEffect(sessions, selectedIdx) {
        val item = sessions.getOrNull(selectedIdx) ?: return@LaunchedEffect
        logContent = withContext(Dispatchers.IO) { SessionLogger.readSession(item.file) }
    }

    val activeSession = sessions.getOrNull(selectedIdx)

    AlertDialog(
        onDismissRequest = onDismiss,
        title = {
            Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(
                    text = "📋 剪辑与导出诊断日志",
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.Bold
                )
                Text(
                    text = "每轮自动保存（保留最近 5 轮），可直接转发文件或复制排错",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        },
        text = {
            Column(
                modifier = Modifier.fillMaxWidth(),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                if (sessions.isNotEmpty()) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .horizontalScroll(rememberScrollState()),
                        horizontalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        sessions.forEachIndexed { idx, item ->
                            val selected = idx == selectedIdx
                            Surface(
                                shape = RoundedCornerShape(8.dp),
                                color = if (selected) Color(0xFF0284C7) else MaterialTheme.colorScheme.surfaceVariant,
                                modifier = Modifier
                                    .clip(RoundedCornerShape(8.dp))
                                    .clickable { selectedIdx = idx }
                            ) {
                                val sizeText = if (item.sizeBytes < 1024L) {
                                    "${item.sizeBytes}B"
                                } else {
                                    String.format(java.util.Locale.US, "%.1fKB", item.sizeBytes / 1024.0)
                                }
                                Text(
                                    text = "${item.displayTitle} ($sizeText)",
                                    style = MaterialTheme.typography.labelSmall,
                                    fontSize = 10.sp,
                                    fontWeight = if (selected) FontWeight.Bold else FontWeight.Medium,
                                    color = if (selected) Color.White else MaterialTheme.colorScheme.onSurfaceVariant,
                                    modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp)
                                )
                            }
                        }
                    }
                }

                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(min = 160.dp, max = 300.dp)
                        .clip(RoundedCornerShape(10.dp))
                        .background(Color(0xFF0F172A))
                        .verticalScroll(rememberScrollState())
                        .padding(10.dp)
                ) {
                    Text(
                        text = logContent,
                        fontFamily = FontFamily.Monospace,
                        fontSize = 10.sp,
                        lineHeight = 14.sp,
                        color = Color(0xFFE2E8F0)
                    )
                }

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Button(
                        onClick = {
                            val file = activeSession?.file ?: return@Button
                            scope.launch {
                                val shareIntent = withContext(Dispatchers.IO) {
                                    SessionLogger.buildShareIntent(context, file)
                                }
                                if (shareIntent != null) {
                                    runCatching {
                                        context.startActivity(Intent.createChooser(shareIntent, "转发剪辑导出日志"))
                                    }.onFailure {
                                        Toast.makeText(context, "无法唤起系统分享，请使用一键复制", Toast.LENGTH_SHORT).show()
                                    }
                                } else {
                                    Toast.makeText(context, "当前日志文件为空", Toast.LENGTH_SHORT).show()
                                }
                            }
                        },
                        enabled = activeSession != null,
                        shape = RoundedCornerShape(8.dp),
                        contentPadding = PaddingValues(horizontal = 10.dp, vertical = 6.dp),
                        colors = ButtonDefaults.buttonColors(
                            containerColor = Color(0xFF0284C7),
                            contentColor = Color.White
                        ),
                        modifier = Modifier.weight(1f)
                    ) {
                        Text("📤 转发文件", style = MaterialTheme.typography.labelMedium, fontWeight = FontWeight.Bold)
                    }

                    FilledTonalButton(
                        onClick = {
                            runCatching {
                                val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                                cm?.setPrimaryClip(ClipData.newPlainText("LosslessVideoCutterLog", logContent))
                                Toast.makeText(context, "已复制本轮完整日志，可直接粘贴发送", Toast.LENGTH_SHORT).show()
                            }
                        },
                        enabled = logContent.isNotBlank(),
                        shape = RoundedCornerShape(8.dp),
                        contentPadding = PaddingValues(horizontal = 10.dp, vertical = 6.dp),
                        modifier = Modifier.weight(1f)
                    ) {
                        Text("📋 一键复制", style = MaterialTheme.typography.labelMedium, fontWeight = FontWeight.SemiBold)
                    }
                }
            }
        },
        dismissButton = {
            TextButton(
                onClick = {
                    SessionLogger.clearAll(context)
                    refreshTrigger++
                    Toast.makeText(context, "已清空历史日志并开启新一轮记录", Toast.LENGTH_SHORT).show()
                }
            ) {
                Text("清空日志", color = MaterialTheme.colorScheme.error)
            }
        },
        confirmButton = {
            TextButton(onClick = onDismiss) {
                Text("关闭", fontWeight = FontWeight.Bold)
            }
        }
    )
}
