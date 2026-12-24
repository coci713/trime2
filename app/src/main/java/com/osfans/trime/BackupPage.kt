/*
 * SPDX-FileCopyrightText: 2026 nirenr
 * SPDX-License-Identifier: GPL-3.0-or-later
 */
package com.osfans.trime

import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import android.util.Log
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.ArrowBack
import androidx.compose.material.icons.outlined.Backup
import androidx.compose.material.icons.outlined.ChevronRight
import androidx.compose.material.icons.outlined.Delete
import androidx.compose.material.icons.outlined.Description
import androidx.compose.material.icons.outlined.FolderOpen
import androidx.compose.material.icons.outlined.Restore
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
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
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.DialogProperties
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * ★ 2026-12-24：「备份与恢复」页。
 *
 * <p>备份：勾选要备份的内容（配置 / 词库 / 主题 / 脚本），把 SharedPreferences 和
 * /sdcard/Documents/rime 下对应类别打包成 zip 存到 Download/中文2备份_yyyyMMdd_HHmmss.zip。</p>
 *
 * <p>恢复：列出 Download 里的备份，也可以从任意位置选 zip；每项可删除（只删备份文件，不动当前数据）。
 * 恢复按备份里的类别覆盖对应文件，备份里没有的内容保持不变，然后让输入法重新加载主题并重新部署。</p>
 */
private const val TAG = "TrimeBackupUi"

private data class RestoreTarget(
    val name: String,
    val uri: Uri,
    val size: Long,
    /** 备份里记录的类别；空表示未知（按「全部内容」处理）。 */
    val categories: List<String>,
)

@Composable
internal fun BackupPage(onBack: () -> Unit) {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()

    var backups by remember { mutableStateOf(emptyList<BackupManager.BackupInfo>()) }
    var refreshTick by remember { mutableIntStateOf(0) }

    // 备份内容勾选（默认全选）
    var catConfig by remember { mutableStateOf(true) }
    var catDict by remember { mutableStateOf(true) }
    var catTheme by remember { mutableStateOf(true) }
    var catScript by remember { mutableStateOf(true) }
    val selectedCategories = buildList {
        if (catConfig) add(BackupManager.CAT_CONFIG)
        if (catDict) add(BackupManager.CAT_DICT)
        if (catTheme) add(BackupManager.CAT_THEME)
        if (catScript) add(BackupManager.CAT_SCRIPT)
    }

    var busy by remember { mutableStateOf(false) }
    var busyTitle by remember { mutableStateOf("") }
    var progress by remember { mutableStateOf(-1) }
    var progressText by remember { mutableStateOf("") }

    var resultTitle by remember { mutableStateOf<String?>(null) }
    var resultMessage by remember { mutableStateOf("") }

    var pending by remember { mutableStateOf<RestoreTarget?>(null) }
    var pendingDelete by remember { mutableStateOf<BackupManager.BackupInfo?>(null) }
    var autoBackup by remember { mutableStateOf(true) }

    LaunchedEffect(refreshTick) {
        backups = withContext(Dispatchers.IO) { BackupManager.listBackups() }
    }

    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) {
            pending = RestoreTarget(displayName(ctx, uri), uri, -1L, emptyList())
        }
    }

    fun startBackup() {
        if (busy) return
        if (selectedCategories.isEmpty()) {
            Toast.makeText(ctx, "请至少勾选一项要备份的内容", Toast.LENGTH_SHORT).show()
            return
        }
        val cats = selectedCategories.toList()
        busy = true
        busyTitle = "正在备份"
        progress = 0
        progressText = "准备备份…"
        scope.launch {
            try {
                val res = withContext(Dispatchers.IO) {
                    BackupManager.createBackup(ctx, BackupManager.newBackupFile(), cats.toSet()) { p, m ->
                        scope.launch {
                            progress = p
                            progressText = m
                        }
                    }
                }
                Log.d(TAG, "backup done: ${res.file.name}, ${res.files} files, cats=${res.categories}")
                busy = false
                refreshTick++
                resultTitle = "备份完成"
                resultMessage = buildString {
                    append("已保存到：\n${res.file.absolutePath}\n\n")
                    append("内容：${BackupManager.categoriesText(res.categories)}\n")
                    append("大小：${formatSize(res.bytes)}（${res.files} 个数据文件）\n\n")
                    append("重装或换机后，打开「设置 → 备份与恢复 → 从备份恢复」选择这个文件即可还原。")
                }
                Log.d(TAG, "backup result dialog set: $resultTitle")
            } catch (e: Throwable) {
                Log.w(TAG, "backup failed", e)
                busy = false
                resultTitle = "备份失败"
                resultMessage = e.message ?: e.toString()
            }
        }
    }

    fun startRestore(target: RestoreTarget) {
        if (busy) return
        busy = true
        busyTitle = "正在恢复"
        progress = -1
        progressText = "准备恢复…"
        scope.launch {
            var autoFile: File? = null
            var autoError: String? = null
            try {
                if (autoBackup) {
                    progress = 0
                    progressText = "先备份当前数据…"
                    autoFile = withContext(Dispatchers.IO) {
                        try {
                            val f = BackupManager.newBackupFile(BackupManager.AUTO_PREFIX)
                            BackupManager.createBackup(
                                ctx,
                                f,
                                BackupManager.ALL_CATEGORIES.toSet(),
                            ) { p, m ->
                                scope.launch {
                                    progress = p
                                    progressText = "备份当前数据：$m"
                                }
                            }.file
                        } catch (e: Throwable) {
                            autoError = e.message ?: e.toString()
                            null
                        }
                    }
                }
                progress = -1
                progressText = "正在恢复…"
                val res = withContext(Dispatchers.IO) {
                    BackupManager.restore(ctx, target.uri) { p, m ->
                        scope.launch {
                            progress = p
                            progressText = m
                        }
                    }
                }
                // 清掉 Config 的方案组静态缓存，让后续读取到恢复后的值
                Config.reloadGroup()
                progressText = "正在应用设置并重新部署…"
                val svc = TrimeService.getInstance()
                val deployStarted = if (svc != null) {
                    try {
                        svc.applyRestoredData()
                    } catch (t: Throwable) {
                        Log.w(TAG, "applyRestoredData failed", t)
                        false
                    }
                } else {
                    false
                }
                Log.d(TAG, "restore done: ${res.files} files, prefs=${res.prefsCount}, cats=${res.categories}")
                busy = false
                refreshTick++
                resultTitle = "恢复完成"
                resultMessage = buildString {
                    append("已导入：${BackupManager.categoriesText(res.categories)}\n")
                    append("数据文件 ${res.files} 个、设置 ${res.prefsCount} 组。\n")
                    if (svc == null) {
                        append("当前输入法尚未运行：启用并打开输入法时会自动编译恢复的方案与词库。\n")
                    } else if (deployStarted) {
                        append("已开始重新部署，完成后新配置与词库即生效。\n")
                    } else {
                        append("已重启输入引擎，稍候会自动重新编译恢复的方案与词库。\n")
                    }
                    if (autoFile != null) {
                        append("\n恢复前的数据已自动备份到：\n${autoFile.absolutePath}\n")
                    } else if (autoError != null) {
                        append("\n（恢复前的自动备份失败：$autoError）\n")
                    }
                    append("\n注意：无障碍、通知使用权、电池优化白名单等系统权限不在备份范围内，重装后需重新授予。")
                }
            } catch (e: Throwable) {
                Log.w(TAG, "restore failed", e)
                busy = false
                resultTitle = "恢复失败"
                resultMessage = e.message ?: e.toString()
            }
        }
    }

    fun deleteBackup(info: BackupManager.BackupInfo) {
        scope.launch {
            val ok = withContext(Dispatchers.IO) {
                try {
                    !info.file.exists() || info.file.delete()
                } catch (_: Throwable) {
                    false
                }
            }
            if (ok) {
                Toast.makeText(ctx, "已删除备份", Toast.LENGTH_SHORT).show()
            } else {
                Toast.makeText(ctx, "删除失败，请检查文件是否被占用", Toast.LENGTH_SHORT).show()
            }
            refreshTick++
        }
    }

    Scaffold { padding ->
        LazyColumn(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding)
                .statusBarsPadding(),
            contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = 4.dp, bottom = 28.dp),
        ) {
            // 标题栏
            item {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(vertical = 6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    IconButton(onClick = onBack) {
                        Icon(Icons.AutoMirrored.Outlined.ArrowBack, contentDescription = "返回")
                    }
                    Text(
                        "备份与恢复",
                        fontSize = 20.sp,
                        fontWeight = FontWeight.Bold,
                        color = MaterialTheme.colorScheme.onBackground,
                    )
                }
            }

            // ── 备份 ────────────────────────────────────────────────────────
            item { SectionHeader("备份当前数据") }
            item {
                SettingsCard {
                    Column(Modifier.padding(horizontal = 16.dp, vertical = 10.dp)) {
                        Text(
                            "选择要备份的内容（可多选）：",
                            fontSize = 13.sp,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        CategoryCheckRow(
                            checked = catConfig,
                            title = "配置",
                            summary = "应用设置、输入方案配置、打字统计（最重要）",
                            onCheckedChange = { catConfig = it },
                        )
                        CategoryCheckRow(
                            checked = catDict,
                            title = "词库",
                            summary = "用户词典、词库文件、OpenCC 词典",
                            onCheckedChange = { catDict = it },
                        )
                        CategoryCheckRow(
                            checked = catTheme,
                            title = "主题",
                            summary = "主题样式、图片与字体（不含主题内脚本）",
                            onCheckedChange = { catTheme = it },
                        )
                        CategoryCheckRow(
                            checked = catScript,
                            title = "脚本",
                            summary = "主题脚本、全局脚本与工具",
                            onCheckedChange = { catScript = it },
                        )
                        Spacer(Modifier.height(6.dp))
                        Button(
                            onClick = { startBackup() },
                            enabled = !busy && selectedCategories.isNotEmpty(),
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Icon(Icons.Outlined.Backup, contentDescription = null)
                            Spacer(Modifier.width(8.dp))
                            Text("立即备份（${BackupManager.categoriesText(selectedCategories)}）")
                        }
                        Spacer(Modifier.height(8.dp))
                        Text(
                            "备份保存到 Download 文件夹；编译缓存和日志不会打进备份。",
                            fontSize = 12.sp,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
            }

            // ── 恢复与备份管理 ──────────────────────────────────────────────
            item { SectionHeader("从备份恢复") }
            item {
                SettingsCard {
                    Column(Modifier.padding(horizontal = 16.dp, vertical = 12.dp)) {
                        Text(
                            "恢复会覆盖备份里包含的设置与数据，备份里没有的内容保持不变，然后自动重新部署。" +
                                "点右侧垃圾桶可删除不需要的备份（只删备份文件，不会动当前词库与配置）。",
                            fontSize = 13.sp,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        Spacer(Modifier.height(8.dp))
                        if (backups.isEmpty()) {
                            Text(
                                "Download 里还没有备份文件",
                                fontSize = 13.sp,
                                color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.8f),
                                modifier = Modifier.padding(vertical = 8.dp),
                            )
                        } else {
                            backups.forEach { info ->
                                Row(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .clickable(enabled = !busy) {
                                            pending = RestoreTarget(
                                                info.file.name,
                                                Uri.fromFile(info.file),
                                                info.size,
                                                info.categories,
                                            )
                                        }
                                        .padding(vertical = 8.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                ) {
                                    Icon(
                                        Icons.Outlined.Description,
                                        contentDescription = null,
                                        tint = MaterialTheme.colorScheme.primary,
                                    )
                                    Spacer(Modifier.width(10.dp))
                                    Column(Modifier.weight(1f)) {
                                        Text(
                                            info.file.name,
                                            fontSize = 14.sp,
                                            fontWeight = FontWeight.Medium,
                                            color = MaterialTheme.colorScheme.onSurface,
                                        )
                                        Text(
                                            "${BackupManager.categoriesText(info.categories)} · " +
                                                "${formatTime(info.time)} · ${formatSize(info.size)}",
                                            fontSize = 12.sp,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        )
                                    }
                                    Icon(
                                        Icons.Outlined.ChevronRight,
                                        contentDescription = null,
                                        tint = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.7f),
                                    )
                                    IconButton(
                                        onClick = { pendingDelete = info },
                                        enabled = !busy,
                                    ) {
                                        Icon(
                                            Icons.Outlined.Delete,
                                            contentDescription = "删除备份",
                                            tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                        )
                                    }
                                }
                            }
                        }
                        Spacer(Modifier.height(4.dp))
                        OutlinedButton(
                            onClick = { picker.launch(arrayOf("application/zip", "application/octet-stream", "*/*")) },
                            enabled = !busy,
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Icon(Icons.Outlined.FolderOpen, contentDescription = null)
                            Spacer(Modifier.width(8.dp))
                            Text("选择其他备份文件…")
                        }
                    }
                }
            }

            item {
                Text(
                    "提示：无障碍、通知使用权、电池优化白名单等系统权限不在备份范围内，重装后需要重新授予。" +
                        "备份文件里可能包含你的个人词库与账号配置（如语音/同步服务地址），分享前请注意隐私。",
                    fontSize = 12.sp,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(start = 6.dp, end = 6.dp, top = 14.dp),
                )
            }
        }
    }

    // ── 恢复确认 ───────────────────────────────────────────────────────────
    val target = pending
    if (target != null) {
        val catText = BackupManager.categoriesText(target.categories)
        AlertDialog(
            onDismissRequest = { if (!busy) pending = null },
            icon = { Icon(Icons.Outlined.Restore, contentDescription = null) },
            title = { Text("恢复备份") },
            text = {
                Column {
                    Text(
                        "将用「${target.name}」恢复：$catText。",
                        fontSize = 14.sp,
                    )
                    Spacer(Modifier.height(8.dp))
                    Text(
                        "备份里包含的设置与数据会覆盖当前对应内容，备份里没有的内容保持不变。" +
                            "导入完成后会自动重新部署；如果界面没有变化，切换一次输入法即可。",
                        fontSize = 13.sp,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Spacer(Modifier.height(10.dp))
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable { autoBackup = !autoBackup }
                            .padding(vertical = 4.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Checkbox(
                            checked = autoBackup,
                            onCheckedChange = { autoBackup = it },
                        )
                        Text("恢复前自动备份当前数据", fontSize = 14.sp)
                    }
                }
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        pending = null
                        startRestore(target)
                    },
                ) {
                    Text("恢复", color = MaterialTheme.colorScheme.error)
                }
            },
            dismissButton = {
                TextButton(onClick = { pending = null }) { Text("取消") }
            },
        )
    }

    // ── 删除备份确认 ───────────────────────────────────────────────────────
    val delTarget = pendingDelete
    if (delTarget != null) {
        AlertDialog(
            onDismissRequest = { pendingDelete = null },
            icon = { Icon(Icons.Outlined.Delete, contentDescription = null) },
            title = { Text("删除备份") },
            text = {
                Column {
                    Text("确定删除「${delTarget.file.name}」吗？", fontSize = 14.sp)
                    Spacer(Modifier.height(8.dp))
                    Text(
                        "只删除这个备份文件，不会影响当前使用的词库、主题和配置。",
                        fontSize = 13.sp,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        pendingDelete = null
                        deleteBackup(delTarget)
                    },
                ) {
                    Text("删除", color = MaterialTheme.colorScheme.error)
                }
            },
            dismissButton = {
                TextButton(onClick = { pendingDelete = null }) { Text("取消") }
            },
        )
    }

    // ── 进度 ───────────────────────────────────────────────────────────────
    if (busy) {
        AlertDialog(
            onDismissRequest = {},
            properties = DialogProperties(dismissOnBackPress = false, dismissOnClickOutside = false),
            title = { Text(busyTitle) },
            text = {
                Column {
                    if (progress in 0..100) {
                        LinearProgressIndicator(
                            progress = { progress / 100f },
                            modifier = Modifier.fillMaxWidth(),
                        )
                        Spacer(Modifier.height(8.dp))
                        Text("$progress%", fontSize = 13.sp)
                    } else {
                        LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                        Spacer(Modifier.height(8.dp))
                    }
                    Text(
                        progressText,
                        fontSize = 13.sp,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            },
            confirmButton = {},
        )
    }

    // ── 结果 ───────────────────────────────────────────────────────────────
    val title = resultTitle
    if (title != null) {
        Log.d(TAG, "compose result dialog: $title")
        AlertDialog(
            onDismissRequest = { resultTitle = null },
            title = { Text(title) },
            text = {
                Column(Modifier.verticalScroll(rememberScrollState())) {
                    Text(resultMessage, fontSize = 13.sp, lineHeight = 19.sp)
                }
            },
            confirmButton = {
                TextButton(onClick = { resultTitle = null }) { Text("知道了") }
            },
        )
    }
}

@Composable
private fun CategoryCheckRow(
    checked: Boolean,
    title: String,
    summary: String,
    onCheckedChange: (Boolean) -> Unit,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable { onCheckedChange(!checked) }
            .padding(vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Checkbox(checked = checked, onCheckedChange = onCheckedChange)
        Spacer(Modifier.width(4.dp))
        Column(Modifier.weight(1f)) {
            Text(
                title,
                fontSize = 15.sp,
                fontWeight = FontWeight.Medium,
                color = MaterialTheme.colorScheme.onSurface,
            )
            Text(
                summary,
                fontSize = 12.sp,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

private fun displayName(ctx: Context, uri: Uri): String {
    return try {
        ctx.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
            if (c.moveToFirst()) c.getString(0) else null
        } ?: uri.lastPathSegment ?: "所选备份文件"
    } catch (_: Throwable) {
        uri.lastPathSegment ?: "所选备份文件"
    }
}

private fun formatSize(bytes: Long): String {
    if (bytes < 1024) return "$bytes B"
    val kb = bytes / 1024.0
    if (kb < 1024) return String.format(Locale.US, "%.1f KB", kb)
    val mb = kb / 1024.0
    if (mb < 1024) return String.format(Locale.US, "%.1f MB", mb)
    return String.format(Locale.US, "%.2f GB", mb / 1024.0)
}

private fun formatTime(time: Long): String {
    return SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.US).format(Date(time))
}
