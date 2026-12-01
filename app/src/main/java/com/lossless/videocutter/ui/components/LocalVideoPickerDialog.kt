package com.lossless.videocutter.ui.components

import android.content.Context
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.lossless.videocutter.engine.LocalVideoItem
import com.lossless.videocutter.engine.LocalVideoRepository
import com.lossless.videocutter.util.FormatUtils

private const val PREFS_NAME = "local_video_picker_prefs"
private const val KEY_ISOLATE_SPACE = "isolate_current_space"
private const val KEY_HIDDEN_FOLDER_KEYS = "hidden_folder_keys"
private const val KEY_LAST_SELECTED_FOLDER_KEY = "last_selected_folder_key"
private const val ALL_FOLDERS_SENTINEL = "__ALL__"

private data class FolderGroup(
    val key: String,
    val name: String,
    val relativePath: String,
    val count: Int,
    val displayLabel: String
)

@OptIn(ExperimentalFoundationApi::class)
@Composable
fun LocalVideoPickerDialog(
    isAppendMode: Boolean,
    hasPermission: Boolean,
    isPartialAccess: Boolean,
    permissionVersion: Int,
    onRequestPermission: () -> Unit,
    onConfirmSelection: (List<LocalVideoItem>) -> Unit,
    onFallbackSaf: () -> Unit,
    onDismiss: () -> Unit
) {
    val context = LocalContext.current
    val prefs = remember { context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE) }

    var isolateCurrentSpace by remember {
        mutableStateOf(prefs.getBoolean(KEY_ISOLATE_SPACE, true))
    }
    var hiddenFolderKeys by remember {
        mutableStateOf(prefs.getStringSet(KEY_HIDDEN_FOLDER_KEYS, emptySet())?.toSet() ?: emptySet())
    }
    // 自动恢复上次选中的文件夹（默认记住用户常用目录）
    var selectedFolderKey by remember {
        val saved = prefs.getString(KEY_LAST_SELECTED_FOLDER_KEY, ALL_FOLDERS_SENTINEL)
        mutableStateOf(if (saved.isNullOrBlank() || saved == ALL_FOLDERS_SENTINEL) null else saved)
    }

    var rawVideos by remember { mutableStateOf<List<LocalVideoItem>>(emptyList()) }
    var autoFilteredCount by remember { mutableIntStateOf(0) }
    var isSecondarySpace by remember { mutableStateOf(false) }
    var isLoading by remember { mutableStateOf(false) }
    var loadError by remember { mutableStateOf<String?>(null) }
    var refreshKey by remember { mutableIntStateOf(0) }

    var showFolderDropdown by remember { mutableStateOf(false) }
    var folderPendingHide by remember { mutableStateOf<FolderGroup?>(null) }

    // 多选已勾选的视频列表（保持勾选顺序）
    val selectedItems = remember { mutableStateListOf<LocalVideoItem>() }

    val saveSelectedFolder: (String?) -> Unit = { folderKey ->
        selectedFolderKey = folderKey
        prefs.edit()
            .putString(KEY_LAST_SELECTED_FOLDER_KEY, folderKey ?: ALL_FOLDERS_SENTINEL)
            .apply()
    }

    LaunchedEffect(hasPermission, permissionVersion, refreshKey, isolateCurrentSpace) {
        if (!hasPermission) return@LaunchedEffect
        isLoading = true
        loadError = null
        try {
            val queryResult = LocalVideoRepository.queryLocalVideos(
                context = context,
                excludeMainSystemWhenIsolated = isolateCurrentSpace
            )
            rawVideos = queryResult.videos
            autoFilteredCount = queryResult.filteredOutCount
            isSecondarySpace = queryResult.isRunningInSecondarySpace
        } catch (e: Exception) {
            loadError = e.localizedMessage ?: "读取本地视频列表失败"
        } finally {
            isLoading = false
        }
    }

    val visibleVideos = remember(rawVideos, hiddenFolderKeys) {
        if (hiddenFolderKeys.isEmpty()) {
            rawVideos
        } else {
            rawVideos.filter { it.folderKey !in hiddenFolderKeys }
        }
    }

    // 按 BUCKET_DISPLAY_NAME + RELATIVE_PATH 分组统计文件夹
    val folderGroups = remember(visibleVideos) {
        val grouped = visibleVideos.groupBy { it.folderKey }
        val duplicateNames = grouped.values
            .map { it.first().folderName }
            .groupingBy { it }
            .eachCount()
            .filterValues { it > 1 }
            .keys

        grouped.map { (key, list) ->
            val sample = list.first()
            val label = if (sample.folderName in duplicateNames && sample.relativePath.isNotBlank()) {
                "${sample.folderName} (${sample.relativePath})"
            } else {
                sample.folderName
            }
            FolderGroup(
                key = key,
                name = sample.folderName,
                relativePath = sample.relativePath,
                count = list.size,
                displayLabel = label
            )
        }
    }

    val effectiveFolderKey = remember(selectedFolderKey, folderGroups) {
        if (selectedFolderKey != null && folderGroups.any { it.key == selectedFolderKey }) {
            selectedFolderKey
        } else {
            null
        }
    }

    val filteredVideos = remember(visibleVideos, effectiveFolderKey) {
        if (effectiveFolderKey == null) {
            visibleVideos
        } else {
            visibleVideos.filter { it.folderKey == effectiveFolderKey }
        }
    }

    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false)
    ) {
        Surface(
            modifier = Modifier
                .fillMaxWidth(0.95f)
                .fillMaxHeight(0.88f),
            shape = RoundedCornerShape(20.dp),
            color = MaterialTheme.colorScheme.surface,
            tonalElevation = 6.dp
        ) {
            Column(modifier = Modifier.fillMaxSize()) {
                // 1. 顶部标题栏 + 文件夹下拉菜单入口
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp, vertical = 10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = if (isAppendMode) "添加合并视频（可多选）" else "选择本地视频（可多选）",
                            style = MaterialTheme.typography.titleMedium,
                            fontWeight = FontWeight.Bold,
                            color = MaterialTheme.colorScheme.onSurface
                        )
                        val subtitle = buildString {
                            if (!hasPermission) {
                                append("需要视频读取权限以扫描本地视频")
                            } else {
                                append("共 ${filteredVideos.size} 个视频")
                                if (autoFilteredCount > 0) {
                                    append(" · 已过滤 $autoFilteredCount 个外部视频")
                                }
                                if (hiddenFolderKeys.isNotEmpty()) {
                                    append(" · 已隐藏 ${hiddenFolderKeys.size} 个目录")
                                }
                            }
                        }
                        Text(
                            text = subtitle,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }

                    Row(horizontalArrangement = Arrangement.spacedBy(2.dp)) {
                        if (hasPermission && isSecondarySpace) {
                            TextButton(
                                onClick = {
                                    val next = !isolateCurrentSpace
                                    isolateCurrentSpace = next
                                    prefs.edit().putBoolean(KEY_ISOLATE_SPACE, next).apply()
                                }
                            ) {
                                Text(text = if (isolateCurrentSpace) "仅本空间" else "含外部")
                            }
                        }
                        if (hasPermission) {
                            Box {
                                TextButton(onClick = { showFolderDropdown = true }) {
                                    Text(text = "目录▾")
                                }
                                DropdownMenu(
                                    expanded = showFolderDropdown,
                                    onDismissRequest = { showFolderDropdown = false }
                                ) {
                                    DropdownMenuItem(
                                        text = { Text("全部视频 (${visibleVideos.size})") },
                                        onClick = {
                                            saveSelectedFolder(null)
                                            showFolderDropdown = false
                                        }
                                    )
                                    folderGroups.forEach { group ->
                                        DropdownMenuItem(
                                            text = {
                                                Column {
                                                    Text("${group.displayLabel} (${group.count})")
                                                    if (group.relativePath.isNotBlank()) {
                                                        Text(
                                                            text = group.relativePath,
                                                            style = MaterialTheme.typography.labelSmall,
                                                            color = MaterialTheme.colorScheme.onSurfaceVariant
                                                        )
                                                    }
                                                }
                                            },
                                            trailingIcon = {
                                                TextButton(
                                                    onClick = {
                                                        showFolderDropdown = false
                                                        folderPendingHide = group
                                                    }
                                                ) {
                                                    Text("隐藏", color = MaterialTheme.colorScheme.error)
                                                }
                                            },
                                            onClick = {
                                                saveSelectedFolder(group.key)
                                                showFolderDropdown = false
                                            }
                                        )
                                    }
                                    if (hiddenFolderKeys.isNotEmpty()) {
                                        HorizontalDivider()
                                        DropdownMenuItem(
                                            text = {
                                                Text(
                                                    "恢复全部已隐藏目录 (${hiddenFolderKeys.size})",
                                                    color = MaterialTheme.colorScheme.primary
                                                )
                                            },
                                            onClick = {
                                                hiddenFolderKeys = emptySet()
                                                prefs.edit().remove(KEY_HIDDEN_FOLDER_KEYS).apply()
                                                showFolderDropdown = false
                                            }
                                        )
                                    }
                                }
                            }
                            TextButton(onClick = { refreshKey++ }) {
                                Text(text = "刷新")
                            }
                        }
                        TextButton(onClick = onDismiss) {
                            Text(text = "关闭")
                        }
                    }
                }

                // Android 14+ 部分视频访问提示条
                if (hasPermission && isPartialAccess) {
                    Surface(
                        color = MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.5f),
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 16.dp, vertical = 4.dp),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Text(
                                text = "当前仅授予部分视频访问权",
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurface
                            )
                            TextButton(
                                onClick = onRequestPermission,
                                contentPadding = PaddingValues(horizontal = 8.dp, vertical = 0.dp),
                                modifier = Modifier.height(26.dp)
                            ) {
                                Text(text = "+ 添加允许的视频", style = MaterialTheme.typography.labelSmall)
                            }
                        }
                    }
                }

                // 2. 文件夹横向标签栏（单击选中并自动记忆目录；长按弹出隐藏该文件夹）
                if (hasPermission && (folderGroups.isNotEmpty() || hiddenFolderKeys.isNotEmpty())) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .horizontalScroll(rememberScrollState())
                            .padding(horizontal = 12.dp, vertical = 6.dp),
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        FolderTagChip(
                            label = "全部 (${visibleVideos.size})",
                            selected = effectiveFolderKey == null,
                            onClick = { saveSelectedFolder(null) },
                            onLongClick = null
                        )
                        folderGroups.forEach { group ->
                            FolderTagChip(
                                label = "${group.displayLabel} (${group.count})",
                                selected = effectiveFolderKey == group.key,
                                onClick = { saveSelectedFolder(group.key) },
                                onLongClick = { folderPendingHide = group }
                            )
                        }
                    }
                    Text(
                        text = "提示：点击标签切换并自动记住常用目录，长按目录标签可将其隐藏",
                        style = MaterialTheme.typography.labelSmall,
                        fontSize = 10.sp,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(horizontal = 16.dp, vertical = 2.dp)
                    )
                }

                HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.4f))

                // 3. 视频列表主区域
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .weight(1f)
                ) {
                    when {
                        !hasPermission -> {
                            Column(
                                modifier = Modifier
                                    .fillMaxSize()
                                    .padding(24.dp),
                                verticalArrangement = Arrangement.Center,
                                horizontalAlignment = Alignment.CenterHorizontally
                            ) {
                                Text(
                                    text = "尚未授权读取本地视频",
                                    style = MaterialTheme.typography.titleSmall,
                                    fontWeight = FontWeight.SemiBold,
                                    color = MaterialTheme.colorScheme.onSurface
                                )
                                Spacer(modifier = Modifier.height(8.dp))
                                Text(
                                    text = "授权后可直接在应用内扫描本地视频并按文件夹筛选。",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                                Spacer(modifier = Modifier.height(16.dp))
                                Button(
                                    onClick = onRequestPermission,
                                    shape = RoundedCornerShape(12.dp)
                                ) {
                                    Text(text = "立即授权读取视频")
                                }
                            }
                        }

                        isLoading -> {
                            Box(
                                modifier = Modifier.fillMaxSize(),
                                contentAlignment = Alignment.Center
                            ) {
                                CircularProgressIndicator()
                            }
                        }

                        loadError != null -> {
                            Column(
                                modifier = Modifier
                                    .fillMaxSize()
                                    .padding(24.dp),
                                verticalArrangement = Arrangement.Center,
                                horizontalAlignment = Alignment.CenterHorizontally
                            ) {
                                Text(
                                    text = loadError ?: "读取失败",
                                    style = MaterialTheme.typography.bodyMedium,
                                    color = MaterialTheme.colorScheme.error
                                )
                                Spacer(modifier = Modifier.height(12.dp))
                                OutlinedButton(onClick = { refreshKey++ }) {
                                    Text(text = "重试")
                                }
                            }
                        }

                        filteredVideos.isEmpty() -> {
                            Column(
                                modifier = Modifier
                                    .fillMaxSize()
                                    .padding(24.dp),
                                verticalArrangement = Arrangement.Center,
                                horizontalAlignment = Alignment.CenterHorizontally
                            ) {
                                Text(
                                    text = "当前目录下暂无视频",
                                    style = MaterialTheme.typography.titleSmall,
                                    fontWeight = FontWeight.SemiBold,
                                    color = MaterialTheme.colorScheme.onSurface
                                )
                                Spacer(modifier = Modifier.height(8.dp))
                                Text(
                                    text = if (autoFilteredCount > 0 || hiddenFolderKeys.isNotEmpty()) {
                                        "已过滤外部或已隐藏目录的视频，可在右上角「目录▾」中管理或恢复。"
                                    } else {
                                        "请确认视频已保存在本地目录中，或点击左下角通过系统文件选择。"
                                    },
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                        }

                        else -> {
                            LazyColumn(
                                modifier = Modifier.fillMaxSize(),
                                contentPadding = PaddingValues(12.dp),
                                verticalArrangement = Arrangement.spacedBy(8.dp)
                            ) {
                                items(filteredVideos, key = { it.id }) { item ->
                                    val selectedOrderIndex = selectedItems.indexOfFirst { it.id == item.id }
                                    LocalVideoRow(
                                        item = item,
                                        selectionOrder = if (selectedOrderIndex >= 0) selectedOrderIndex + 1 else null,
                                        onToggleSelect = {
                                            val existingIdx = selectedItems.indexOfFirst { it.id == item.id }
                                            if (existingIdx >= 0) {
                                                selectedItems.removeAt(existingIdx)
                                            } else {
                                                selectedItems.add(item)
                                            }
                                        },
                                        onQuickSingleImport = {
                                            onConfirmSelection(listOf(item))
                                        }
                                    )
                                }
                            }
                        }
                    }
                }

                HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.4f))

                // 4. 底部操作栏：备用 SAF 小按钮 + 多选确认导入主按钮
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 14.dp, vertical = 10.dp),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    OutlinedButton(
                        onClick = {
                            onDismiss()
                            onFallbackSaf()
                        },
                        shape = RoundedCornerShape(10.dp),
                        contentPadding = PaddingValues(horizontal = 10.dp, vertical = 6.dp)
                    ) {
                        Text(
                            text = "系统文件选择（SAF）",
                            style = MaterialTheme.typography.labelMedium
                        )
                    }

                    Button(
                        onClick = {
                            if (selectedItems.isNotEmpty()) {
                                onConfirmSelection(selectedItems.toList())
                            }
                        },
                        enabled = selectedItems.isNotEmpty(),
                        shape = RoundedCornerShape(10.dp),
                        contentPadding = PaddingValues(horizontal = 18.dp, vertical = 8.dp)
                    ) {
                        val label = if (selectedItems.isEmpty()) {
                            "勾选视频后导入"
                        } else {
                            "导入已选 (${selectedItems.size})"
                        }
                        Text(
                            text = label,
                            style = MaterialTheme.typography.labelLarge,
                            fontWeight = FontWeight.Bold
                        )
                    }
                }
            }
        }
    }

    // 长按文件夹隐藏确认弹窗
    val hideTarget = folderPendingHide
    if (hideTarget != null) {
        AlertDialog(
            onDismissRequest = { folderPendingHide = null },
            shape = RoundedCornerShape(16.dp),
            title = { Text("隐藏文件夹", fontWeight = FontWeight.Bold) },
            text = {
                val pathHint = if (hideTarget.relativePath.isNotBlank()) "\n路径：${hideTarget.relativePath}" else ""
                Text("确定在本地列表中隐藏「${hideTarget.displayLabel}」吗？$pathHint\n\n隐藏后随时可在右上角「目录▾」中恢复。")
            },
            confirmButton = {
                Button(
                    onClick = {
                        val updated = hiddenFolderKeys + hideTarget.key
                        hiddenFolderKeys = updated
                        prefs.edit().putStringSet(KEY_HIDDEN_FOLDER_KEYS, updated).apply()
                        selectedItems.removeAll { it.folderKey == hideTarget.key }
                        if (selectedFolderKey == hideTarget.key) {
                            saveSelectedFolder(null)
                        }
                        folderPendingHide = null
                    }
                ) {
                    Text("确认隐藏")
                }
            },
            dismissButton = {
                TextButton(onClick = { folderPendingHide = null }) {
                    Text("取消")
                }
            }
        )
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun FolderTagChip(
    label: String,
    selected: Boolean,
    onClick: () -> Unit,
    onLongClick: (() -> Unit)?
) {
    val bgColor = if (selected) {
        MaterialTheme.colorScheme.primaryContainer
    } else {
        MaterialTheme.colorScheme.surfaceVariant
    }
    val textColor = if (selected) {
        MaterialTheme.colorScheme.onPrimaryContainer
    } else {
        MaterialTheme.colorScheme.onSurfaceVariant
    }
    val borderColor = if (selected) {
        MaterialTheme.colorScheme.primary
    } else {
        Color.Transparent
    }

    Box(
        modifier = Modifier
            .clip(RoundedCornerShape(8.dp))
            .background(bgColor)
            .border(1.dp, borderColor, RoundedCornerShape(8.dp))
            .combinedClickable(
                onClick = onClick,
                onLongClick = onLongClick
            )
            .padding(horizontal = 10.dp, vertical = 6.dp)
    ) {
        Text(
            text = label,
            style = MaterialTheme.typography.labelSmall,
            fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal,
            color = textColor
        )
    }
}

@Composable
private fun LocalVideoRow(
    item: LocalVideoItem,
    selectionOrder: Int?,
    onToggleSelect: () -> Unit,
    onQuickSingleImport: () -> Unit
) {
    val context = LocalContext.current
    val cachedInitial = remember(item.id) {
        LocalVideoRepository.getCachedThumbnail(item.id)?.asImageBitmap()
    }
    val thumbnail by produceState<ImageBitmap?>(initialValue = cachedInitial, key1 = item.id) {
        if (value == null) {
            value = LocalVideoRepository.loadVideoThumbnail(context, item.id, item.contentUri)?.asImageBitmap()
        }
    }

    val isSelected = selectionOrder != null
    val borderColor = if (isSelected) MaterialTheme.colorScheme.primary else Color.Transparent

    Surface(
        shape = RoundedCornerShape(12.dp),
        color = MaterialTheme.colorScheme.surfaceVariant,
        modifier = Modifier
            .fillMaxWidth()
            .border(if (isSelected) 1.5.dp else 0.dp, borderColor, RoundedCornerShape(12.dp))
            .clickable(onClick = onToggleSelect)
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(8.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            // 多选序号圆圈
            Box(
                modifier = Modifier
                    .size(24.dp)
                    .clip(CircleShape)
                    .background(
                        if (isSelected) MaterialTheme.colorScheme.primary else Color.Transparent
                    )
                    .border(
                        1.5.dp,
                        if (isSelected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
                        CircleShape
                    ),
                contentAlignment = Alignment.Center
            ) {
                if (selectionOrder != null) {
                    Text(
                        text = selectionOrder.toString(),
                        style = MaterialTheme.typography.labelSmall,
                        fontWeight = FontWeight.Bold,
                        color = MaterialTheme.colorScheme.onPrimary
                    )
                }
            }

            Spacer(modifier = Modifier.width(8.dp))

            // 视频缩略图 + 时长角标
            Box(
                modifier = Modifier
                    .size(width = 92.dp, height = 56.dp)
                    .clip(RoundedCornerShape(8.dp))
                    .background(Color.Black),
                contentAlignment = Alignment.Center
            ) {
                val bmp = thumbnail
                if (bmp != null) {
                    Image(
                        bitmap = bmp,
                        contentDescription = item.displayName,
                        contentScale = ContentScale.Crop,
                        modifier = Modifier.fillMaxSize()
                    )
                } else {
                    Text(
                        text = "视频",
                        style = MaterialTheme.typography.labelSmall,
                        color = Color(0xFF64748B)
                    )
                }
                if (item.durationMs > 0L) {
                    Surface(
                        color = Color.Black.copy(alpha = 0.72f),
                        shape = RoundedCornerShape(4.dp),
                        modifier = Modifier
                            .align(Alignment.BottomEnd)
                            .padding(3.dp)
                    ) {
                        Text(
                            text = FormatUtils.formatTimePrecise(item.durationMs),
                            fontSize = 9.sp,
                            fontFamily = FontFamily.Monospace,
                            color = Color.White,
                            modifier = Modifier.padding(horizontal = 4.dp, vertical = 1.dp)
                        )
                    }
                }
            }

            Spacer(modifier = Modifier.width(10.dp))

            // 文件名、大小、所属目录
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = item.displayName,
                    style = MaterialTheme.typography.bodyMedium,
                    fontWeight = FontWeight.SemiBold,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    color = MaterialTheme.colorScheme.onSurface
                )
                Spacer(modifier = Modifier.height(3.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text(
                        text = FormatUtils.formatFileSizeMb(item.sizeBytes),
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.primary
                    )
                    val dirText = if (item.relativePath.isNotBlank()) item.relativePath else item.folderName
                    if (dirText.isNotBlank()) {
                        Text(
                            text = dirText,
                            style = MaterialTheme.typography.labelSmall,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }
            }

            // 单条秒进按钮（只剪 1 个视频时免两步点击）
            TextButton(
                onClick = onQuickSingleImport,
                contentPadding = PaddingValues(horizontal = 8.dp, vertical = 4.dp)
            ) {
                Text(text = "直进", style = MaterialTheme.typography.labelSmall)
            }
        }
    }
}
