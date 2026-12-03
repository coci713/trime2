/*
 * SPDX-FileCopyrightText: 2015 - 2026 Rime community
 * SPDX-License-Identifier: GPL-3.0-or-later
 */
package com.osfans.trime

import android.widget.Toast
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Checkbox
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.osfans.trime.core.Rime
import com.osfans.trime.core.SchemaItem
import com.osfans.trime.dialog.DeployDialog
import com.osfans.trime.util.Function
import java.io.File
import java.text.Collator
import java.util.Locale

/**
 * ★ 2026-11-26：三个方案相关对话框迁成 Compose（原 Java 版仍在
 * {@code com.osfans.trime.dialog.*}，供键盘侧入口使用；设置页全部改用本文件）。
 *
 * <pre>
 *   SchemaOptionsDialog  选择方案（单选，当前方案高亮）
 *   SchemaManageDialog   管理方案（多选，确定后部署）
 *   SchemaGroupDialog    方案组管理（切换 / 新建 / 删除）
 * </pre>
 */

private val collator: Collator = Collator.getInstance(Locale.getDefault())

private fun sortedSchemas(list: Array<SchemaItem>?): List<SchemaItem> =
    list?.sortedWith { a, b ->
        val n1 = a.name
        val n2 = b.name
        if (n1 != null && n2 != null) collator.compare(n1, n2)
        else collator.compare(a.id, b.id)
    } ?: emptyList()

/** 选择方案（单选）。onManage → 打开「管理方案」。 */
@Composable
internal fun SchemaOptionsDialog(
    onManage: () -> Unit,
    onClose: () -> Unit,
) {
    val context = LocalContext.current
    val schemas = remember { sortedSchemas(Rime.getRimeSchemaList()) }
    val current = remember { Rime.getCurrentRimeSchema() }

    AlertDialog(
        onDismissRequest = onClose,
        title = { Text("选择方案", fontSize = 18.sp) },
        text = {
            if (schemas.isEmpty()) {
                Text("没有可用方案，请先在「管理方案」里启用。", fontSize = 14.sp)
            } else {
                LazyColumn(Modifier.heightIn(max = 400.dp)) {
                    itemsIndexed(schemas) { _, item ->
                        val sel = item.id == current
                        Row(
                            Modifier
                                .fillMaxWidth()
                                .clickable {
                                    if (!sel) {
                                        Rime.selectRimeSchema(item.id)
                                        Function.saveString(context, "select_schema_id", item.id)
                                    }
                                    onClose()
                                }
                                .padding(vertical = 12.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Text(
                                (if (sel) "✓ " else "  ") + item.name,
                                fontSize = 16.sp,
                                color = if (sel) MaterialTheme.colorScheme.primary
                                else MaterialTheme.colorScheme.onSurface,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                    }
                }
            }
        },
        confirmButton = {
            TextButton(onClick = onManage) { Text("管理方案") }
        },
        dismissButton = {
            TextButton(onClick = onClose) { Text("取消") }
        },
    )
}

/** 管理方案（多选）。确定后提交给引擎并弹出部署。 */
@Composable
internal fun SchemaManageDialog(onClose: () -> Unit) {
    val context = LocalContext.current
    val available = remember { sortedSchemas(Rime.getAvailableRimeSchemaList()) }
    val selected = remember {
        Rime.getSelectedRimeSchemaList().map { it.id }.toHashSet()
    }
    var checked by remember { mutableStateOf<Set<String>>(selected) }

    AlertDialog(
        onDismissRequest = onClose,
        title = { Text("管理方案", fontSize = 18.sp) },
        text = {
            if (available.isEmpty()) {
                Text("读不到方案列表，请先启用输入法并部署一次。", fontSize = 14.sp)
            } else {
                LazyColumn(Modifier.heightIn(max = 400.dp)) {
                    itemsIndexed(available) { _, item ->
                        val on = item.id in checked
                        Row(
                            Modifier
                                .fillMaxWidth()
                                .clickable {
                                    checked = if (on) checked - item.id else checked + item.id
                                }
                                .padding(vertical = 4.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Checkbox(checked = on, onCheckedChange = {
                                checked = if (on) checked - item.id else checked + item.id
                            })
                            Text(
                                item.name,
                                fontSize = 16.sp,
                                color = MaterialTheme.colorScheme.onSurface,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                    }
                }
            }
        },
        confirmButton = {
            TextButton(onClick = {
                if (TrimeService.getInstance() == null) {
                    Toast.makeText(context, "请先启用输入法", Toast.LENGTH_SHORT).show()
                } else {
                    Rime.selectRimeSchemas(checked.toTypedArray())
                    DeployDialog(context).show()
                }
                onClose()
            }) { Text("确定") }
        },
        dismissButton = {
            TextButton(onClick = onClose) { Text("取消") }
        },
    )
}

/** 方案组管理：切换 / 新建 / 删除。onPickSchema → 打开「选择方案」。 */
@Composable
internal fun SchemaGroupDialog(
    onPickSchema: () -> Unit,
    onClose: () -> Unit,
) {
    val context = LocalContext.current
    val groups = remember { Config.getGroups()?.sortedWith(collator) ?: emptyList() }
    val current = remember { mutableStateOf(Config.getGroup()) }
    var showCreate by remember { mutableStateOf(false) }
    var deleting by remember { mutableStateOf<String?>(null) }

    AlertDialog(
        onDismissRequest = onClose,
        title = { Text("方案组", fontSize = 18.sp) },
        text = {
            Column {
                if (groups.isEmpty()) {
                    Text("还没有方案组。点「新建方案组」创建一个。", fontSize = 14.sp)
                } else {
                    LazyColumn(Modifier.heightIn(max = 360.dp)) {
                        itemsIndexed(groups) { _, name ->
                            val isCurrent = name == current.value
                            Row(
                                Modifier
                                    .fillMaxWidth()
                                    .clickable {
                                        if (!isCurrent) {
                                            Config.setGroup(name)
                                            current.value = name
                                            TrimeService.getInstance()?.restart()
                                        }
                                        onClose()
                                    }
                                    .padding(vertical = 10.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Text(
                                    (if (isCurrent) "✓ " else "  ") + name,
                                    fontSize = 16.sp,
                                    color = if (isCurrent) MaterialTheme.colorScheme.primary
                                    else MaterialTheme.colorScheme.onSurface,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                    modifier = Modifier.weight(1f),
                                )
                                TextButton(onClick = { deleting = name }) {
                                    Text("删除", color = MaterialTheme.colorScheme.error)
                                }
                            }
                        }
                    }
                }
            }
        },
        confirmButton = {
            TextButton(onClick = { showCreate = true }) { Text("新建方案组") }
        },
        dismissButton = {
            TextButton(onClick = onPickSchema) { Text("选择方案") }
        },
    )

    // 新建方案组
    if (showCreate) {
        var name by remember { mutableStateOf("") }
        AlertDialog(
            onDismissRequest = { showCreate = false },
            title = { Text("新建方案组", fontSize = 18.sp) },
            text = {
                OutlinedTextField(
                    value = name,
                    onValueChange = { name = it },
                    singleLine = true,
                    placeholder = { Text("输入新方案组名称") },
                    modifier = Modifier.fillMaxWidth(),
                )
            },
            confirmButton = {
                TextButton(onClick = {
                    val n = name.trim()
                    if (n.isNotEmpty()) {
                        val dir = File(Config.getDataDir(), "schemas/$n")
                        if (!dir.exists() && !dir.mkdirs()) {
                            Toast.makeText(context, "创建失败：无法写入 ${dir.absolutePath}", Toast.LENGTH_LONG).show()
                        }
                    }
                    showCreate = false
                }) { Text("创建") }
            },
            dismissButton = {
                TextButton(onClick = { showCreate = false }) { Text("取消") }
            },
        )
    }

    // 删除二次确认
    deleting?.let { group ->
        val isCurrent = group == current.value
        AlertDialog(
            onDismissRequest = { deleting = null },
            title = { Text("删除方案组「$group」？", fontSize = 18.sp) },
            text = {
                Text(
                    "目录：${File(Config.getDataDir(), "schemas/$group").absolutePath}"
                        + "\n\n里面的方案（*.schema.yaml）、词库、build 产物会全部删掉，无法恢复。"
                        + (if (isCurrent) "\n\n这是当前正在使用的方案组，删除后会自动切到其它组。" else ""),
                    fontSize = 14.sp,
                )
            },
            confirmButton = {
                TextButton(onClick = {
                    deleteGroup(group, isCurrent)
                    deleting = null
                }) { Text("删除", color = MaterialTheme.colorScheme.error) }
            },
            dismissButton = {
                TextButton(onClick = { deleting = null }) { Text("取消") }
            },
        )
    }
}

/** 删除方案组目录；若删的是当前组，自动切到剩下第一个（没有就建 default）。 */
private fun deleteGroup(group: String, wasCurrent: Boolean) {
    val dir = File(Config.getDataDir(), "schemas/$group")
    if (!deleteRecursively(dir)) {
        Toast.makeText(
            LuaApplicationContext, "删除失败（部分文件可能删不掉）：${dir.absolutePath}",
            Toast.LENGTH_LONG,
        ).show()
    }
    if (wasCurrent) {
        val rest = Config.getGroups()
        val next = if (rest.isNotEmpty()) rest[0] else "default"
        Config.setGroup(next)
        File(Config.getDataDir(), "schemas/$next").mkdirs()
        TrimeService.getInstance()?.restart()
    }
}

private fun deleteRecursively(f: File): Boolean {
    if (f == null || !f.exists()) return true
    var ok = true
    if (f.isDirectory) {
        f.listFiles()?.forEach { ok = deleteRecursively(it) && ok }
    }
    ok = f.delete() && ok
    return ok
}

/** 删除提示需要一个 Context：取当前应用实例。 */
private val LuaApplicationContext: android.content.Context
    get() = com.androlua.LuaApplication.getInstance()
