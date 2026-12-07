/*
 * SPDX-FileCopyrightText: 2015 - 2026 Rime community
 * SPDX-License-Identifier: GPL-3.0-or-later
 */
package com.osfans.trime

import android.app.TimePickerDialog
import android.widget.Toast
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.osfans.trime.theme.ThemeSchedule
import java.io.File
import java.util.Locale

/**
 * ★ 2026-11-26：定时换主题设置（原 Java [com.osfans.trime.dialog.ThemeScheduleDialog] 迁成 Compose）。
 *
 * <p>两个时段（浅色 / 深色），每个时段各选「主题 + 配色」。到点由
 * [ThemeSchedule] 负责真正切换。</p>
 *
 * <p>延续原版「点一行改一项、改完立刻存」的交互：每一项都是独立偏好，
 * 没有「取消」语义，逐项保存反而不容易丢配置。</p>
 */
@Composable
internal fun ThemeScheduleDialog(onDismiss: () -> Unit) {
    val context = LocalContext.current
    // 每次修改后 ++ 触发重组，重新从 ThemeSchedule 读当前值
    var ui by remember { mutableIntStateOf(0) }
    @Suppress("UNUSED_VARIABLE") val tick = ui

    // ── 单选对话框状态 ──────────────────────────────────────────────
    var single by remember { mutableStateOf<SinglePick?>(null) }

    // ── 各行的编辑动作 ──────────────────────────────────────────────

    fun reschedule() {
        val trime = TrimeService.getInstance()
        if (trime != null) trime.scheduleThemeSwitch()
    }

    fun pickTime(light: Boolean) {
        val cur = if (light) ThemeSchedule.getLightAt() else ThemeSchedule.getDarkAt()
        var h = 9
        var m = 0
        try {
            val a = cur.split(":")
            h = a[0].trim().toInt()
            m = a[1].trim().toInt()
        } catch (_: Throwable) {
        }
        TimePickerDialog(
            context,
            { _, hh, mm ->
                val v = String.format(Locale.US, "%02d:%02d", hh, mm)
                if (light) ThemeSchedule.setLightAt(v) else ThemeSchedule.setDarkAt(v)
                ui++
                reschedule()
            },
            h, m, true,
        ).show()
    }

    fun pickTheme(slot: String) {
        val themes = Config.getThemes()
        if (themes == null || themes.isEmpty()) {
            toast(context, "没有找到主题")
            return
        }
        val cur = ThemeSchedule.getTheme(slot)
        single = SinglePick(
            title = "选择主题",
            items = themes.toList(),
            checked = themes.indexOf(cur),
            onPick = { which ->
                val t = themes[which]
                ThemeSchedule.setTheme(slot, t)
                // 换主题后原配色可能不存在 ⇒ 自动挑一个（深色优先带「深色」字样）
                if (!styleExists(t, ThemeSchedule.getStyle(slot))) {
                    ThemeSchedule.setStyle(slot, autoPickStyle(t, slot))
                }
            },
        )
    }

    fun pickStyle(slot: String) {
        val theme = ThemeSchedule.getTheme(slot)
        if (theme.isEmpty()) {
            toast(context, "先选主题")
            return
        }
        val styles = stylesOf(theme)
        if (styles.isEmpty()) {
            toast(context, "这个主题没有样式")
            return
        }
        val cur = ThemeSchedule.getStyle(slot)
        single = SinglePick(
            title = "选择配色（$theme）",
            items = styles.toList(),
            checked = styles.indexOf(cur),
            onPick = { which -> ThemeSchedule.setStyle(slot, styles[which]) },
        )
    }

    /** ★ 2026-12-05：该时段切过来时，键内炫光开不开（三态，默认跟随主题）。 */
    fun pickGlow(slot: String) {
        val modes = listOf(ThemeSchedule.GLOW_AUTO, ThemeSchedule.GLOW_ON, ThemeSchedule.GLOW_OFF)
        val cur = ThemeSchedule.getGlow(slot)
        single = SinglePick(
            title = "键内炫光（" + (if (slot == ThemeSchedule.SLOT_DARK) "深色" else "浅色") + "时段）",
            items = modes.map { ThemeSchedule.glowLabel(it) },
            checked = modes.indexOf(cur).coerceAtLeast(0),
            onPick = { which -> ThemeSchedule.setGlow(slot, modes[which]) },
        )
    }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("定时换主题", fontSize = 18.sp) },
        text = {
            Column(
                Modifier
                    .fillMaxWidth()
                    .heightIn(max = 430.dp)
                    .verticalScroll(rememberScrollState()),
            ) {
                val on = ThemeSchedule.isEnabled()

                ScheduleRow("定时切换", if (on) "已开启" else "已关闭") {
                    if (!on && !ThemeSchedule.isConfigured()) presetDefaults()
                    ThemeSchedule.setEnabled(!on)
                    ui++
                    reschedule()
                }
                ScheduleRow("浅色时间", ThemeSchedule.getLightAt()) { pickTime(light = true) }
                ScheduleRow("深色时间", ThemeSchedule.getDarkAt()) { pickTime(light = false) }

                ScheduleRow("浅色主题", orDash(ThemeSchedule.getTheme(ThemeSchedule.SLOT_LIGHT))) {
                    pickTheme(ThemeSchedule.SLOT_LIGHT)
                }
                ScheduleRow("浅色配色", orDash(ThemeSchedule.getStyle(ThemeSchedule.SLOT_LIGHT))) {
                    pickStyle(ThemeSchedule.SLOT_LIGHT)
                }
                ScheduleRow(
                    "浅色炫光",
                    ThemeSchedule.glowLabel(ThemeSchedule.getGlow(ThemeSchedule.SLOT_LIGHT)),
                ) {
                    pickGlow(ThemeSchedule.SLOT_LIGHT)
                }

                ScheduleRow("深色主题", orDash(ThemeSchedule.getTheme(ThemeSchedule.SLOT_DARK))) {
                    pickTheme(ThemeSchedule.SLOT_DARK)
                }
                ScheduleRow("深色配色", orDash(ThemeSchedule.getStyle(ThemeSchedule.SLOT_DARK))) {
                    pickStyle(ThemeSchedule.SLOT_DARK)
                }
                ScheduleRow(
                    "深色炫光",
                    ThemeSchedule.glowLabel(ThemeSchedule.getGlow(ThemeSchedule.SLOT_DARK)),
                ) {
                    pickGlow(ThemeSchedule.SLOT_DARK)
                }

                ScheduleRow("立即应用当前时段", "") {
                    if (!ThemeSchedule.isEnabled()) {
                        toast(context, "先打开「定时切换」")
                    } else if (!ThemeSchedule.isConfigured()) {
                        toast(context, "浅色/深色 的主题和配色都要选全")
                    } else {
                        val trime = TrimeService.getInstance()
                        if (trime == null) {
                            toast(context, "输入法没在运行，弹出键盘后会自动生效")
                        } else {
                            ThemeSchedule.applyIfNeeded(trime, true)
                            toast(context, "已切到「" + slotLabel() + "」")
                            ui++
                        }
                    }
                }

                // 状态提示
                val slot = ThemeSchedule.slotNow()
                Text(
                    "当前时段：" + (if (slot == null) "未启用" else slotLabel())
                        + "\n下次切换：" + ThemeSchedule.nextBoundaryLabel()
                        + "\n\n提示：深色区间是「深色时间 → 浅色时间」，支持跨零点"
                        + "（如 22:00 深、06:00 浅）。"
                        + "\n炫光「跟随主题」= 不改总开关，由样式自己声明；"
                        + "选「开启/关闭」则切到该时段时强制写入。",
                    fontSize = 12.sp,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(top = 12.dp),
                )
            }
        },
        confirmButton = {
            TextButton(onClick = onDismiss) { Text("完成") }
        },
    )

    // 单选弹窗（主题 / 配色 共用）
    single?.let { s ->
        SinglePickDialog(
            title = s.title,
            items = s.items,
            checked = s.checked,
            onPick = { index ->
                val t = single
                single = null
                t?.let { s2 -> s2.onPick(index) }
                ui++
                reschedule()
            },
            onDismiss = { single = null },
        )
    }
}

// ════════════════════════════════════════════════════════════════════
// 数据 / 工具（原 Java 版搬移）
// ════════════════════════════════════════════════════════════════════

private data class SinglePick(
    val title: String,
    val items: List<String>,
    val checked: Int,
    val onPick: (Int) -> Unit,
)

/** 一行「标签 + 当前值（蓝色）」，点整行触发动作。 */
@Composable
private fun ScheduleRow(label: String, value: String, onClick: () -> Unit) {
    Row(
        Modifier
            .fillMaxWidth()
            .clickable(onClick = onClick)
            .padding(vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            label,
            fontSize = 16.sp,
            color = MaterialTheme.colorScheme.onSurface,
            modifier = Modifier.weight(1f),
        )
        Text(
            value,
            fontSize = 16.sp,
            color = Color(0xFF2F7FFF),
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

/** 单选列表弹窗（选主题 / 选配色共用）。 */
@Composable
private fun SinglePickDialog(
    title: String,
    items: List<String>,
    checked: Int,
    onPick: (Int) -> Unit,
    onDismiss: () -> Unit,
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(title, fontSize = 18.sp) },
        text = {
            LazyColumn(
                Modifier.heightIn(max = 400.dp),
                verticalArrangement = Arrangement.spacedBy(2.dp),
            ) {
                itemsIndexed(items) { index, item ->
                    val sel = index == checked
                    Row(
                        Modifier
                            .fillMaxWidth()
                            .clickable { onPick(index) }
                            .padding(horizontal = 4.dp, vertical = 12.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(
                            (if (sel) "✓ " else "  ") + item,
                            fontSize = 16.sp,
                            color = if (sel) MaterialTheme.colorScheme.primary
                            else MaterialTheme.colorScheme.onSurface,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
            }
        },
        confirmButton = {
            TextButton(onClick = onDismiss) { Text("取消") }
        },
    )
}

// ── 首次开启默认值 ──────────────────────────────────────────────────

private fun presetDefaults() {
    val theme = Config.getTheme()
    val style = Config.getStyle()
    ThemeSchedule.setTheme(ThemeSchedule.SLOT_LIGHT, theme)
    ThemeSchedule.setStyle(ThemeSchedule.SLOT_LIGHT, style)
    ThemeSchedule.setTheme(ThemeSchedule.SLOT_DARK, theme)
    ThemeSchedule.setStyle(ThemeSchedule.SLOT_DARK, autoPickStyle(theme, ThemeSchedule.SLOT_DARK))
}

private fun autoPickStyle(theme: String, slot: String): String {
    val styles = stylesOf(theme)
    if (styles.isEmpty()) return ""
    if (ThemeSchedule.SLOT_DARK == slot) {
        val light = ThemeSchedule.getStyle(ThemeSchedule.SLOT_LIGHT)
        if (light.isNotEmpty()) {
            for (s in styles) {
                if (s != light && isDarkStyle(s) && baseOfStyle(s) == light) return s
            }
        }
        for (s in styles) {
            if (isDarkStyle(s)) return s
        }
    }
    return styles[0]
}

private fun isDarkStyle(s: String): Boolean {
    if (s.isEmpty()) return false
    val low = s.lowercase(Locale.US)
    return s.contains("深色") || s.contains("夜间") || low.contains("dark") || low.contains("night")
}

private fun baseOfStyle(s: String): String {
    val i = s.indexOf('•')
    if (i > 0) return s.substring(0, i).trim()
    val low = s.lowercase(Locale.US)
    var j = low.indexOf("dark")
    if (j <= 0) j = low.indexOf("night")
    if (j > 0) return s.substring(0, j).replace(Regex("[_\\-\\s]+$"), "").trim()
    return s
}

private fun styleExists(theme: String, style: String): Boolean =
    style.isNotEmpty() && stylesOf(theme).contains(style)

private fun stylesOf(theme: String): List<String> {
    if (theme.isEmpty()) return emptyList()
    val dir = File(Config.getThemeDir(theme), "styles")
    val list = dir.list { d, name -> File(d, "$name/main.lua").exists() }
    if (list == null) return emptyList()
    return list.sorted()
}

private fun orDash(s: String) = if (s.isEmpty()) "未设置" else s

private fun slotLabel(): String =
    if (ThemeSchedule.SLOT_DARK == ThemeSchedule.slotNow()) "深色" else "浅色"

private fun toast(context: android.content.Context, msg: String) {
    Toast.makeText(context, msg, Toast.LENGTH_SHORT).show()
}
