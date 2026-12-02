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
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.FilledTonalButton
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
private const val KEY_SORT_BY_NAME = "sort_by_name"
private const val KEY_SORT_DESCENDING = "sort_descending"

private const val ALL_FOLDERS_SENTINEL = "__ALL__"
private const val EXPORTED_FOLDER_SENTINEL = "__APP_EXPORTED__"

private data class FolderGroup(
    val key: String,
    val name: String,
    val relativePath: String,
    val count: Int,
    val displayLabel: String
)

/**
 * 自然文件名比较器（使 Ep1, Ep2, Ep10 按数字大小正序排列，而非字典序 Ep1, Ep10, Ep2）。
 */
private fun compareNaturalName(a: String, b: String): Int {
    var ia = 0
    var ib = 0
    val na = a.length
    val nb = b.length
    while (ia < na && ib < nb) {
        val ca = a[ia]
        val cb = b[ib]
        if (ca.isDigit() && cb.isDigit()) {
            var za = ia
            while (za < na && a[za] == '0') za++
            var zb = ib
            while (zb < nb && b[zb] == '0') zb++
            var ea = za
            while (ea < na && a[ea].isDigit()) ea++
            var eb = zb
            while (eb < nb && b[eb].isDigit()) eb++

            val lenDiff = (ea - za) - (eb - zb)
            if (lenDiff != 0) return lenDiff
            for (k in 0 until (ea - za)) {
                val d = a[za + k].compareTo(b[zb + k])
                if (d != 0) return d
            }
            val zeroDiff = (za - ia) - (zb - ib)
            if (zeroDiff != 0) return zeroDiff
            ia = ea
            ib = eb
        } else {
            val d = ca.lowercaseChar().compareTo(cb.lowercaseChar())
            if (d != 0) return d
            ia++
            ib++
        }
    }
    return (na - ia) - (nb - ib)
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
fun LocalVideoPickerDialog(
    openSessionId: Int,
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
    var selectedFolderKey by remember {
        val saved = prefs.getString(KEY_LAST_SELECTED_FOLDER_KEY, ALL_FOLDERS_SENTINEL)
        mutableStateOf(if (saved.isNullOrBlank() || saved == ALL_FOLDERS_SENTINEL) null else saved)
    }
    // 持久化记忆排序字段（默认 false=按修改时间，true=按文件名）与正倒序（默认 true=倒序最新在前）
    var sortByName by remember {
        mutableStateOf(prefs.getBoolean(KEY_SORT_BY_NAME, false))
    }
    var sortDescending by remember {
        mutableStateOf(prefs.getBoolean(KEY_SORT_DESCENDING, true))
    }

    var rawVideos by remember { mutableStateOf<List<LocalVideoItem>>(emptyList()) }
    var autoFilteredCount by remember { mutableIntStateOf(0) }
    var isSecondarySpace by remember { mutableStateOf(false) }
    var isLoading by remember { mutableStateOf(false) }
    var loadError by remember { mutableStateOf<String?>(null) }
    var refreshKey by remember { mutableIntStateOf(0) }

    var showFolderDropdown by remember { mutableStateOf(false) }
    var folderPendingHide by remember { mutableStateOf<FolderGroup?>(null) }

    val selectedItems = remember { mutableStateListOf<LocalVideoItem>() }

    val saveSelectedFolder: (String?) -> Unit = { folderKey ->
        selectedFolderKey = folderKey
        prefs.edit()
            .putString(KEY_LAST_SELECTED_FOLDER_KEY, folderKey ?: ALL_FOLDERS_SENTINEL)
            .apply()
    }

    // 每次打开弹窗（openSessionId 递增）均强制重新查询 MediaStore，绝不使用导出前的旧缓存
    LaunchedEffect(hasPermission, permissionVersion, openSessionId, refreshKey, isolateCurrentSpace) {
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

    // 本应用导出的「无损剪辑」目录始终可见，不受隐藏目录影响
    val visibleVideos = remember(rawVideos, hiddenFolderKeys) {
        if (hiddenFolderKeys.isEmpty()) {
            rawVideos
        } else {
            rawVideos.filter { it.isAppExportedVideo || it.folderKey !in hiddenFolderKeys }
        }
    }

    val exportedVideosCount = remember(visibleVideos) {
        visibleVideos.count { it.isAppExportedVideo || it.folderName == LocalVideoRepository.APP_EXPORT_FOLDER_NAME }
    }

    // 其他普通目录分组（剔除已单独置顶的「无损剪辑」目录避免重复标签）
    val folderGroups = remember(visibleVideos) {
        val nonExportVideos = visibleVideos.filterNot {
            it.isAppExportedVideo || it.folderName == LocalVideoRepository.APP_EXPORT_FOLDER_NAME
        }
        val grouped = nonExportVideos.groupBy { it.folderKey }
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
        when {
            selectedFolderKey == EXPORTED_FOLDER_SENTINEL -> EXPORTED_FOLDER_SENTINEL
            selectedFolderKey != null && folderGroups.any { it.key == selectedFolderKey } -> selectedFolderKey
            else -> null
        }
    }

    // 文件夹过滤 + 顺序/倒序 & 按时间/按名称排序
    val filteredAndSortedVideos = remember(visibleVideos, effectiveFolderKey, sortByName, sortDescending) {
        val baseList = when (effectiveFolderKey) {
            null -> visibleVideos
            EXPORTED_FOLDER_SENTINEL -> visibleVideos.filter {
                it.isAppExportedVideo || it.folderName == LocalVideoRepository.APP_EXPORT_FOLDER_NAME
            }
            else -> visibleVideos.filter { it.folderKey == effectiveFolderKey }
        }

        val comparator = if (sortByName) {
            Comparator<LocalVideoItem> { a, b ->
                val cmp = compareNaturalName(a.displayName, b.displayName)
                if (cmp != 0) cmp else a.id.compareTo(b.id)
            }
        } else {
            Comparator<LocalVideoItem> { a, b ->
                val cmp = a.dateModifiedSec.compareTo(b.dateModifiedSec)
                if (cmp != 0) cmp else a.id.compareTo(b.id)
            }
        }

        if (sortDescending) {
            baseList.sortedWith(comparator.reversed())
        } else {
            baseList.sortedWith(comparator)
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
                // 1. 顶部标题栏
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 14.dp, vertical = 10.dp),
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
                                append("共 ${filteredAndSortedVideos.size} 个视频")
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
                                    DropdownMenuItem(
                                        text = { Text("无损剪辑 ($exportedVideosCount)") },
                                        onClick = {
                                            saveSelectedFolder(EXPORTED_FOLDER_SENTINEL)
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

                // 2. 醒目的排序控制栏（按时间/按文件名 + 倒序/顺序 一键切换，自动记住状态）
                if (hasPermission) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 12.dp, vertical = 4.dp),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Row(
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            FilledTonalButton(
                                onClick = {
                                    val next = !sortByName
                                    sortByName = next
                                    prefs.edit().putBoolean(KEY_SORT_BY_NAME, next).apply()
                                },
                                shape = RoundedCornerShape(8.dp),
                                contentPadding = PaddingValues(horizontal = 10.dp, vertical = 0.dp),
                                modifier = Modifier.height(30.dp)
                            ) {
                                Text(
                                    text = if (sortByName) "排序：按文件名" else "排序：按修改时间",
                                    style = MaterialTheme.typography.labelSmall,
                                    fontWeight = FontWeight.SemiBold
                                )
                            }

                            FilledTonalButton(
                                onClick = {
                                    val next = !sortDescending
                                    sortDescending = next
                                    prefs.edit().putBoolean(KEY_SORT_DESCENDING, next).apply()
                                },
                                shape = RoundedCornerShape(8.dp),
                                contentPadding = PaddingValues(horizontal = 10.dp, vertical = 0.dp),
                                colors = ButtonDefaults.filledTonalButtonColors(
                                    containerColor = MaterialTheme.colorScheme.primaryContainer,
                                    contentColor = MaterialTheme.colorScheme.onPrimaryContainer
                                ),
                                modifier = Modifier.height(30.dp)
                            ) {
                                val orderLabel = when {
                                    sortByName && !sortDescending -> "↑ 顺序 (A→Z / 1→9)"
                                    sortByName && sortDescending -> "↓ 倒序 (Z→A / 9→1)"
                                    !sortByName && !sortDescending -> "↑ 顺序 (最早在前)"
                                    else -> "↓ 倒序 (最新在前)"
                                }
                                Text(
                                    text = orderLabel,
                                    style = MaterialTheme.typography.labelSmall,
                                    fontWeight = FontWeight.Bold
                                )
                            }
                        }
                    }

                    // 3. 顶部固定文件夹标签栏（首屏清晰固定展示「全部」和「无损剪辑」，后跟其余文件夹）
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .horizontalScroll(rememberScrollState())
                            .padding(horizontal = 12.dp, vertical = 4.dp),
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        FolderTagChip(
                            label = "全部 (${visibleVideos.size})",
                            selected = effectiveFolderKey == null,
                            onClick = { saveSelectedFolder(null) },
                            onLongClick = null
                        )
                        FolderTagChip(
                            label = "无损剪辑 ($exportedVideosCount)",
                            selected = effectiveFolderKey == EXPORTED_FOLDER_SENTINEL,
                            onClick = { saveSelectedFolder(EXPORTED_FOLDER_SENTINEL) },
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
                }

                HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.4f))

                // 4. 视频列表主区域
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

                        filteredAndSortedVideos.isEmpty() -> {
                            Column(
                                modifier = Modifier
                                    .fillMaxSize()
                                    .padding(24.dp),
                                verticalArrangement = Arrangement.Center,
                                horizontalAlignment = Alignment.CenterHorizontally
                            ) {
                                Text(
                                    text = if (effectiveFolderKey == EXPORTED_FOLDER_SENTINEL) {
                                        "「无损剪辑」目录暂无已导出的视频"
                                    } else {
                                        "当前目录下暂无视频"
                                    },
                                    style = MaterialTheme.typography.titleSmall,
                                    fontWeight = FontWeight.SemiBold,
                                    color = MaterialTheme.colorScheme.onSurface
                                )
                                Spacer(modifier = Modifier.height(8.dp))
                                Text(
                                    text = if (effectiveFolderKey != null) {
                                        "可点击上方「全部」标签查看其他目录中的视频，或点击右上角「刷新」。"
                                    } else if (autoFilteredCount > 0 || hiddenFolderKeys.isNotEmpty()) {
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
                                items(filteredAndSortedVideos, key = { it.id }) { item ->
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

                // 5. 底部操作栏：备用 SAF 小按钮 + 多选确认导入主按钮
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

            TextButton(
                onClick = onQuickSingleImport,
                contentPadding = PaddingValues(horizontal = 8.dp, vertical = 4.dp)
            ) {
                Text(text = "直进", style = MaterialTheme.typography.labelSmall)
            }
        }
    }
}
