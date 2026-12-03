/*
 * SPDX-FileCopyrightText: 2026 nirenr
 * SPDX-License-Identifier: GPL-3.0-or-later
 */
package com.osfans.trime

import android.widget.Toast
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.ArrowBack
import androidx.compose.material.icons.outlined.ChevronRight
import androidx.compose.material.icons.outlined.FolderOpen
import androidx.compose.material.icons.outlined.MoreVert
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.osfans.trime.core.Rime
import com.osfans.trime.dialog.DeployDialog
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow

/** 一条方案。 */
internal data class SchemaRow(
    val id: String,
    val name: String,
    var enabled: Boolean,
)

/**
 * ★ 2026-11-04：输入方案页（照曦码 / Xime 的形态重做）。
 *
 * <p>结构：</p>
 * <pre>
 *   当前方案集   系统内置方案            >
 *   已启用
 *   ┌ 五笔092                    [开关] ┐
 *   │ 已编译 · wubi092                 │
 *   └──────────────────────────────────┘
 *   ...
 *   [      部署方案      ]   ← 底部固定按钮
 * </pre>
 *
 * <p>三个原入口合一：<b>方案组</b> = 顶部「当前方案集」卡片（点开仍是原方案组对话框，
 * 支持新建/删除）；<b>管理方案</b> = 这里的开关列表；<b>输入方案</b> = 右上角 ⋮
 * 「输入方案选项」。开关只改本地勾选，点「部署方案」才提交给引擎并部署。</p>
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun SchemaPage(onBack: () -> Unit) {
    val context = LocalContext.current
    var rows by remember { mutableStateOf<List<SchemaRow>?>(null) }
    var group by remember { mutableStateOf("") }
    // 当前正在使用的方案（Rime 的 current schema），与「已启用」是两件事：
    // 已启用 = 可以在方案选单里切到，current = 现在实际在用的那个。
    var currentId by remember { mutableStateOf("") }
    // ★ 2026-11-26：方案相关对话框 Compose 化，由本页统一管理显隐
    var schemaDlg by remember { mutableStateOf<SchemaDlg?>(null) }

    LaunchedEffect(Unit) {
        group = runCatching { Config.getGroup() }.getOrDefault("default")
        rows = withContext(Dispatchers.IO) {
            runCatching {
                val selected = Rime.getSelectedRimeSchemaList().map { it.id }.toHashSet()
                Rime.getAvailableRimeSchemaList()
                    .sortedBy { it.name }
                    .map { SchemaRow(it.id, it.name.ifEmpty { it.id }, it.id in selected) }
            }.getOrNull()
        }
        currentId = withContext(Dispatchers.IO) {
            runCatching { Rime.getCurrentRimeSchema() }.getOrDefault("")
        }
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text("输入方案") },
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Icon(Icons.AutoMirrored.Outlined.ArrowBack, contentDescription = "返回")
                    }
                },
                actions = {
                    var menu by remember { mutableStateOf(false) }
                    IconButton(onClick = { menu = true }) {
                        Icon(Icons.Outlined.MoreVert, contentDescription = "更多")
                    }
                    DropdownMenu(expanded = menu, onDismissRequest = { menu = false }) {
                        DropdownMenuItem(
                            text = { Text("输入方案选项") },
                            onClick = {
                                menu = false
                                schemaDlg = SchemaDlg.OPTIONS
                            },
                        )
                        DropdownMenuItem(
                            text = { Text("方案组管理") },
                            onClick = {
                                menu = false
                                schemaDlg = SchemaDlg.GROUP
                            },
                        )
                    }
                },
            )
        },
        bottomBar = {
            Surface(color = MaterialTheme.colorScheme.background) {
                Column(Modifier.padding(horizontal = 16.dp, vertical = 10.dp)) {
                    Surface(
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(50.dp)
                            .clickable {
                                val ids = rows.orEmpty().filter { it.enabled }.map { it.id }.toTypedArray()
                                if (TrimeService.getInstance() == null) {
                                    Toast.makeText(context, "请先启用输入法", Toast.LENGTH_SHORT).show()
                                } else {
                                    Rime.selectRimeSchemas(ids)
                                    DeployDialog(context).show()
                                }
                            },
                        shape = RoundedCornerShape(25.dp),
                        color = MaterialTheme.colorScheme.primary,
                    ) {
                        Box(contentAlignment = Alignment.Center) {
                            Text(
                                "部署方案",
                                fontSize = 16.sp,
                                fontWeight = FontWeight.Medium,
                                color = MaterialTheme.colorScheme.onPrimary,
                            )
                        }
                    }
                }
            }
        },
    ) { padding ->
        val list = rows
        if (list == null) {
            Box(
                Modifier.fillMaxSize().padding(padding),
                contentAlignment = Alignment.Center,
            ) { CircularProgressIndicator() }
            return@Scaffold
        }
        LazyColumn(
            modifier = Modifier.fillMaxSize().padding(padding),
            contentPadding = PaddingValues(start = 16.dp, end = 16.dp, bottom = 16.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            // ── 当前方案（正在使用哪一个）+ 一键切换 ────────────────────
            item {
                Spacer(Modifier.height(6.dp))
                CurrentSchemaCard(
                    rows = list,
                    currentId = currentId,
                    onPick = { id ->
                        runCatching { Rime.selectRimeSchema(id) }
                        currentId = id
                    },
                )
            }

            // ── 当前方案集 ──────────────────────────────────────────────
            item {
                Spacer(Modifier.height(4.dp))
                Surface(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clickable { schemaDlg = SchemaDlg.GROUP },
                    shape = RoundedCornerShape(18.dp),
                    color = MaterialTheme.colorScheme.surfaceContainerLow,
                ) {
                    Row(
                        Modifier.padding(horizontal = 14.dp, vertical = 14.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        IconChip(Icons.Outlined.FolderOpen)
                        Spacer(Modifier.width(12.dp))
                        Column(Modifier.weight(1f)) {
                            Text(
                                "当前方案集",
                                fontSize = 12.sp,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                            Text(
                                group,
                                fontSize = 16.sp,
                                fontWeight = FontWeight.Medium,
                                color = MaterialTheme.colorScheme.onSurface,
                            )
                            Text(
                                "查看已下载或导入的方案包",
                                fontSize = 12.sp,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                        Icon(
                            Icons.Outlined.ChevronRight,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.size(20.dp),
                        )
                    }
                }
            }

            item { SectionHeader("已启用", topPadding = 8) }

            if (list.isEmpty()) {
                item {
                    Text(
                        "读不到方案列表（请先启用输入法并部署一次）",
                        fontSize = 13.sp,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(start = 6.dp, top = 4.dp),
                    )
                }
            }

            items(list, key = { it.id }) { row ->
                SchemaCard(
                    row = row,
                    onToggle = { on ->
                        rows = rows?.map {
                            if (it.id == row.id) it.copy(enabled = on) else it
                        }
                    },
                )
            }
        }
    }

    when (schemaDlg) {
        SchemaDlg.OPTIONS -> SchemaOptionsDialog(
            onManage = { schemaDlg = SchemaDlg.MANAGE },
            onClose = { schemaDlg = null },
        )
        SchemaDlg.MANAGE -> SchemaManageDialog(onClose = { schemaDlg = null })
        SchemaDlg.GROUP -> SchemaGroupDialog(
            onPickSchema = { schemaDlg = SchemaDlg.OPTIONS },
            onClose = { schemaDlg = null },
        )
        null -> Unit
    }
}

/** 方案相关对话框枚举（Compose 化后由 SchemaPage 统一管理）。 */
private enum class SchemaDlg { OPTIONS, MANAGE, GROUP }

/** 单个方案卡片：名字 + 状态说明 + 右侧开关。 */
@Composable
private fun SchemaCard(row: SchemaRow, onToggle: (Boolean) -> Unit) {
    Surface(
        modifier = Modifier
            .fillMaxWidth()
            .clickable { onToggle(!row.enabled) },
        shape = RoundedCornerShape(18.dp),
        color = if (row.enabled) MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.45f)
        else MaterialTheme.colorScheme.surfaceContainerLow,
    ) {
        Row(
            Modifier.padding(horizontal = 16.dp, vertical = 14.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(Modifier.weight(1f)) {
                Text(
                    row.name,
                    fontSize = 17.sp,
                    fontWeight = FontWeight.Medium,
                    color = MaterialTheme.colorScheme.onSurface,
                )
                Text(
                    row.id,
                    fontSize = 12.sp,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(top = 2.dp),
                )
            }
            Switch(checked = row.enabled, onCheckedChange = onToggle)
        }
    }
}


/**
 * 当前方案卡片：显示「现在在用哪个方案」，并在下面给出可切换的方案 chip。
 *
 * <p>对应曦码「语言与方案」页里那张卡（中文 / 五笔86 · 26键 / 布局 / 方案）。
 * 这里只做方案部分：点 chip 立刻 {@link Rime#selectRimeSchema(String)} 切过去，
 * 不需要部署。</p>
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun CurrentSchemaCard(
    rows: List<SchemaRow>,
    currentId: String,
    onPick: (String) -> Unit,
) {
    val enabled = rows.filter { it.enabled }
    val currentName = rows.firstOrNull { it.id == currentId }?.name
        ?: currentId.ifEmpty { "未选择" }
    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(18.dp),
        color = MaterialTheme.colorScheme.surfaceContainerLow,
    ) {
        Column(Modifier.padding(horizontal = 16.dp, vertical = 14.dp)) {
            Text(
                "当前方案",
                fontSize = 12.sp,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Text(
                currentName,
                fontSize = 20.sp,
                fontWeight = FontWeight.SemiBold,
                color = MaterialTheme.colorScheme.onSurface,
                modifier = Modifier.padding(top = 2.dp),
            )
            Text(
                if (enabled.isEmpty()) "先在下面启用至少一个方案"
                else "点下面的方案直接切换（无需部署）",
                fontSize = 12.sp,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(top = 2.dp),
            )
            if (enabled.isNotEmpty()) {
                FlowRow(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(top = 12.dp),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    enabled.forEach { row ->
                        val on = row.id == currentId
                        Surface(
                            modifier = Modifier.clickable { onPick(row.id) },
                            shape = RoundedCornerShape(20.dp),
                            color = if (on) MaterialTheme.colorScheme.primaryContainer
                            else MaterialTheme.colorScheme.surfaceContainerHighest,
                            border = if (on) BorderStroke(
                                1.5.dp, MaterialTheme.colorScheme.primary,
                            ) else null,
                        ) {
                            Text(
                                row.name,
                                fontSize = 14.sp,
                                fontWeight = if (on) FontWeight.Medium else FontWeight.Normal,
                                color = if (on) MaterialTheme.colorScheme.onPrimaryContainer
                                else MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.padding(horizontal = 14.dp, vertical = 7.dp),
                            )
                        }
                    }
                }
            }
        }
    }
}
