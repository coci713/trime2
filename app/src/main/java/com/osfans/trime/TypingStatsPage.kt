/*
 * SPDX-FileCopyrightText: 2026 nirenr
 * SPDX-License-Identifier: GPL-3.0-or-later
 */
package com.osfans.trime

import android.content.Intent
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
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
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.ArrowBack
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * ★ 2026-11-21：设置页内的「打字统计」详细页（对齐用户给的 Xime 版式）。
 *
 * <p>数据全部来自 {@link TypingStats}（本机计数，不联网、不记录输入内容）。
 * 版式：今天 / 每日字数 / 时段分布 / 效率 / 累计 / 设置（2026-11-22 按用户要求删掉「纠错」，
 * 并把「效率」卡里的长段说明文字去掉，数据行全部保留）。
 *
 * <p>为什么放在设置页而不是键盘浮层：键盘区可用高度只有 ~315dp，塞不下柱状图和
 * 七块内容；详细数据放设置页，键盘那边只留「速度」这一个即时数字。
 */

// ── 配色：完全跟随设置页的 Material 主题（原来自己搞了一套米白/砖红，跟其它页面不统一）──
private class StatsColors(
    val page: Color,
    val card: Color,
    val accent: Color,
    val accentSoft: Color,
    val onAccent: Color,
    val ink: Color,
    val muted: Color,
    val chip: Color,
    val onChip: Color,
    val track: Color,
)

@Composable
private fun statsColors(): StatsColors {
    val cs = MaterialTheme.colorScheme
    return StatsColors(
        page = cs.background,
        card = cs.surfaceContainerLow,
        accent = cs.primary,
        accentSoft = cs.primary.copy(alpha = 0.38f),
        onAccent = cs.onPrimary,
        ink = cs.onSurface,
        muted = cs.onSurfaceVariant,
        chip = cs.primaryContainer,
        onChip = cs.onPrimaryContainer,
        track = cs.surfaceVariant,
    )
}

@Composable
internal fun TypingStatsPage(onBack: () -> Unit) {
    val ctx = LocalContext.current
    val c = statsColors()
    val st = remember { TypingStats.get(ctx) }

    // 页面是静态的（用户在设置页里不会同时打字），进页面读一次就够；
    // 「记录开关」和「清空数据」会改变状态，所以各自用一个 state 驱动重组。
    var enabled by remember { mutableStateOf(st.isEnabled) }
    var range by remember { mutableIntStateOf(0) }   // 0 = 近 30 天，1 = 全年
    // ★ 2026-11-21：清空数据后必须强制刷新——下面所有 remember 缓存都以 revision 为 key，
    //   直接读的 st.xxx 也会因为 revision 变化触发重组而重新读取。
    var revision by remember { mutableIntStateOf(0) }
    var showClearDialog by remember { mutableStateOf(false) }

    // 显式声明读取 revision，确保清空后这些 st.xxx 会随重组刷新
    @Suppress("UNUSED_VARIABLE") val refresh = revision

    val today = st.todayChars
    val total = st.totalChars
    val streak = st.streakDays
    val speed = st.lastCpm
    val best = st.bestCpm
    val title = st.title
    val badge = st.badge
    val nextHint = st.nextHint
    val keystrokes = st.keystrokes
    val delPercent = st.deletePercent
    val avgLen = st.avgCodeLen
    val hasCodeSample = st.hasCodeLenSample()
    val sampleChars = st.codeLenSampleChars
    val keyCommits = st.keyCommits
    val nonFirst = st.nonFirstSelects
    val firstRate = st.firstRatePercent
    val pasted = st.pastedChars
    val deletes = st.deletes

    // ★ 2026-11-21：码表平均码长要解析 11 万行、1.5MB 的 <方案>.dict.yaml（150~300ms），
    //   必须放 IO 线程，否则进页面会明显卡一下。结果在 TypingStats 里带 mtime 缓存，
    //   第二次进页面直接命中，不再重复解析。
    val schemaId = remember { st.schemaId }
    var dictLen by remember { mutableStateOf<DoubleArray?>(null) }
    var dictLoading by remember { mutableStateOf(schemaId.isNotEmpty()) }
    LaunchedEffect(schemaId) {
        if (schemaId.isEmpty()) {
            dictLoading = false
            return@LaunchedEffect
        }
        dictLen = withContext(Dispatchers.IO) { TypingStats.getDictCodeLen(schemaId) }
        dictLoading = false
    }
    // 各输入方式字数：按方案分桶，从大到小
    val schemaStats = remember(revision) {
        runCatching {
            val o = st.schemaChars
            val it = o.keys()
            val list = ArrayList<Pair<String, Int>>()
            while (it.hasNext()) {
                val k = it.next()
                list.add(k to o.optInt(k, 0))
            }
            list.sortByDescending { it.second }
            list
        }.getOrElse { emptyList() }
    }
    val schemaTotal = schemaStats.sumOf { it.second }
    val topSchemaPercent =
        if (schemaTotal > 0) Math.round(100.0 * schemaStats[0].second / schemaTotal).toInt() else 0
    val inputMinutes = st.inputMinutes
    val essays = total / 800
    val hourly = remember(revision) { st.hourly }
    val peakHour = remember(revision) { st.peakHour }
    val days30 = remember(revision) { st.getLastDays(30) }
    val months = remember(revision) { st.monthsOfYear }
    val maxDay = remember(revision) { st.getMaxOfLastDays(30) }

    Box(Modifier.fillMaxSize().background(c.page)) {
        LazyColumn(
            modifier = Modifier.fillMaxSize().statusBarsPadding(),
            contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = 4.dp, bottom = 32.dp),
        ) {
            // ── 顶栏 ────────────────────────────────────────────────────────
            item {
                Row(
                    Modifier.fillMaxWidth().padding(vertical = 4.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    IconButton(onClick = onBack) {
                        Icon(Icons.AutoMirrored.Outlined.ArrowBack, "返回", tint = c.ink)
                    }
                    Text(
                        "打字统计",
                        fontSize = 20.sp,
                        fontWeight = FontWeight.Bold,
                        color = c.ink,
                        modifier = Modifier.padding(start = 2.dp),
                    )
                }
            }

            // ── 今天 ────────────────────────────────────────────────────────
            item {
                CardTitle("今天", c)
                StatsCard(c) {
                    Row(verticalAlignment = Alignment.Top) {
                        Row(verticalAlignment = Alignment.Bottom, modifier = Modifier.weight(1f)) {
                            Text(
                                "$today",
                                fontSize = 40.sp,
                                fontWeight = FontWeight.Bold,
                                color = c.accent,
                            )
                            Text(
                                "字",
                                fontSize = 14.sp,
                                color = c.muted,
                                modifier = Modifier.padding(start = 4.dp, bottom = 6.dp),
                            )
                        }
                        Chip("$badge $title", c)
                    }
                    if (nextHint != null) {
                        Text(
                            nextHint,
                            fontSize = 12.sp,
                            color = c.muted,
                            modifier = Modifier.padding(top = 2.dp),
                        )
                    }
                    Spacer(Modifier.height(14.dp))
                    Row(Modifier.fillMaxWidth()) {
                        MiniStat("速度 字/分", if (speed > 0) "$speed" else "—", c, Modifier.weight(1f))
                        MiniStat("最快 字/分", if (best > 0) "$best" else "—", c, Modifier.weight(1f))
                        MiniStat("连续天数", "$streak", c, Modifier.weight(1f))
                        MiniStat("累计字数", "$total", c, Modifier.weight(1f))
                    }
                }
            }

            // ── 每日字数 ────────────────────────────────────────────────────
            item {
                CardTitle("每日字数", c)
                StatsCard(c) {
                    Row {
                        Segment("近 30 天", range == 0, c) { range = 0 }
                        Spacer(Modifier.width(8.dp))
                        Segment("全年", range == 1, c) { range = 1 }
                    }
                    Spacer(Modifier.height(12.dp))
                    if (range == 0) {
                        BarChart(days30, c)
                        Row(Modifier.fillMaxWidth().padding(top = 6.dp)) {
                            Text("30 天前", fontSize = 11.sp, color = c.muted)
                            Text(
                                "单日最高 $maxDay 字",
                                fontSize = 11.sp,
                                color = c.muted,
                                textAlign = TextAlign.Center,
                                modifier = Modifier.weight(1f),
                            )
                            Text("今天", fontSize = 11.sp, color = c.muted)
                        }
                    } else {
                        BarChart(months, c)
                        Row(Modifier.fillMaxWidth().padding(top = 6.dp)) {
                            Text("1 月", fontSize = 11.sp, color = c.muted)
                            Text(
                                "单月最高 ${months.maxOrNull() ?: 0} 字",
                                fontSize = 11.sp,
                                color = c.muted,
                                textAlign = TextAlign.Center,
                                modifier = Modifier.weight(1f),
                            )
                            Text("12 月", fontSize = 11.sp, color = c.muted)
                        }
                    }
                }
            }

            // ── 时段分布 ────────────────────────────────────────────────────
            item {
                CardTitle("时段分布", c)
                StatsCard(c) {
                    BarChart(hourly, c, bars = 24, thin = true)
                    Row(Modifier.fillMaxWidth().padding(top = 6.dp)) {
                        Text("0 点", fontSize = 11.sp, color = c.muted)
                        Text("6", fontSize = 11.sp, color = c.muted, textAlign = TextAlign.Center, modifier = Modifier.weight(1f))
                        Text("12", fontSize = 11.sp, color = c.muted, textAlign = TextAlign.Center, modifier = Modifier.weight(1f))
                        Text("18", fontSize = 11.sp, color = c.muted, textAlign = TextAlign.Center, modifier = Modifier.weight(1f))
                        Text("23 点", fontSize = 11.sp, color = c.muted)
                    }
                    Text(
                        if (peakHour >= 0) "高峰 ${peakHour}:00-${peakHour + 1}:00" else "还没有时段数据",
                        fontSize = 11.sp,
                        color = c.muted,
                        modifier = Modifier.padding(top = 6.dp),
                    )
                }
            }

            // ── 效率 ────────────────────────────────────────────────────────
            // ★ 2026-11-22（用户澄清）：数据行全保留，只把下面那几段「码表是什么 /
            //   首选率怎么算 / 样本多少」的长说明删掉 —— 看数字就够了，不用讲原理。
            item {
                CardTitle("效率", c)
                StatsCard(c) {
                    // 码长有三个口径，必须分开标，不能笼统写「平均码长」——
                    // 之前一个 8.8 一个 0.5 就是因为口径混着算。
                    val d = dictLen
                    InfoRow(
                        "码表 · 单字",
                        when {
                            d != null && d[0] > 0 -> fmtLen(d[0])
                            dictLoading -> "计算中…"
                            else -> "—"
                        },
                        c,
                    )
                    InfoRow(
                        "码表 · 含词",
                        if (d != null && d[1] > 0) fmtLen(d[1]) else if (dictLoading) "计算中…" else "—",
                        c,
                    )
                    InfoRow(
                        "实际击键码长",
                        if (hasCodeSample && avgLen > 0) fmtLen(avgLen) else "—",
                        c,
                    )
                    InfoRow("首选率", if (firstRate >= 0) "$firstRate%" else "—", c)
                    InfoRow("粘贴", "$pasted 字", c)

                    if (schemaStats.isNotEmpty()) {
                        Spacer(Modifier.height(6.dp))
                        Text(
                            "${TypingStats.schemaDisplayName(schemaStats[0].first)} $topSchemaPercent%",
                            fontSize = 12.sp,
                            color = c.muted,
                        )
                        Spacer(Modifier.height(6.dp))
                        Box(
                            Modifier
                                .fillMaxWidth()
                                .height(6.dp)
                                .clip(RoundedCornerShape(3.dp))
                                .background(c.track),
                        ) {
                            Box(
                                Modifier
                                    .fillMaxWidth((topSchemaPercent / 100f).coerceIn(0.02f, 1f))
                                    .height(6.dp)
                                    .clip(RoundedCornerShape(3.dp))
                                    .background(c.accent),
                            )
                        }
                        Spacer(Modifier.height(12.dp))
                        Text("各输入方式", fontSize = 12.sp, color = c.muted)
                        Spacer(Modifier.height(6.dp))
                        schemaStats.forEach { (id, chars) ->
                            Row(
                                Modifier.fillMaxWidth().padding(vertical = 3.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Text(
                                    TypingStats.schemaDisplayName(id),
                                    fontSize = 13.sp,
                                    color = c.ink,
                                    modifier = Modifier.weight(1f),
                                )
                                Text(
                                    if (schemaTotal > 0) "$chars 字 · ${Math.round(100.0 * chars / schemaTotal)}%"
                                    else "$chars 字",
                                    fontSize = 12.sp,
                                    color = c.muted,
                                )
                            }
                        }
                    }

                    Spacer(Modifier.height(12.dp))
                    ShareButton(c) {
                        shareText(ctx, today, total, streak, speed, best, keystrokes, inputMinutes)
                    }
                }
            }

            // ★ 2026-11-22：原「纠错」卡片（删除键次数/占比）按用户要求整块删除。

            // ── 累计 ────────────────────────────────────────────────────────
            item {
                CardTitle("累计", c)
                StatsCard(c) {
                    InfoRow("按键次数", "$keystrokes", c)
                    InfoRow("输入时长", "$inputMinutes 分钟", c)
                    InfoRow("折合 800 字作文", "$essays 篇", c)
                }
            }

            // ── 设置 ────────────────────────────────────────────────────────
            item {
                CardTitle("设置", c)
                StatsCard(c) {
                    Row(
                        Modifier.fillMaxWidth().padding(vertical = 6.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Column(Modifier.weight(1f)) {
                            Text("记录打字统计", fontSize = 15.sp, color = c.ink)
                            Text(
                                if (enabled) "关闭后停止计数，已有数据保留" else "已关闭，不再计数",
                                fontSize = 12.sp,
                                color = c.muted,
                            )
                        }
                        Switch(
                            checked = enabled,
                            onCheckedChange = {
                                enabled = it
                                st.isEnabled = it
                            },
                        )
                    }
                    Text(
                        "只在本机计数，不记录输入内容，不联网。密码框和无痕模式不计数。",
                        fontSize = 11.sp,
                        color = c.muted,
                        modifier = Modifier.padding(top = 4.dp),
                    )
                    Spacer(Modifier.height(12.dp))
                    Box(
                        Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(50))
                            .background(c.track)
                            .clickable { showClearDialog = true }
                            .padding(vertical = 11.dp),
                        contentAlignment = Alignment.Center,
                    ) {
                        Text("清空码长统计", fontSize = 13.sp, color = c.ink)
                    }
                    Text(
                        "只清码长/首选率样本，累计字数和每日明细都保留。",
                        fontSize = 11.sp,
                        color = c.muted,
                        modifier = Modifier.padding(top = 6.dp),
                    )
                }
            }
        }

        // ── 清空确认框 ──────────────────────────────────────────────────────
        if (showClearDialog) {
            AlertDialog(
                onDismissRequest = { showClearDialog = false },
                title = { Text("清空码长统计？", color = c.ink) },
                text = {
                    Text(
                        "只清空码长、首选率的样本数据，接下来打字会重新统计。\n" +
                            "累计字数、每日明细、打字总量都保留不变。",
                        fontSize = 14.sp,
                        color = c.ink,
                    )
                },
                confirmButton = {
                    TextButton(onClick = {
                        st.resetCodeLenStats()
                        showClearDialog = false
                        revision++          // 触发整页重组，数字立刻归零
                    }) {
                        Text("清空", color = c.accent)
                    }
                },
                dismissButton = {
                    TextButton(onClick = { showClearDialog = false }) {
                        Text("取消", color = c.muted)
                    }
                },
                containerColor = c.card,
            )
        }
    }
}

// ── 小组件 ────────────────────────────────────────────────────────────────

/** 码长保留两位：2.94 / 3.9 —— 一位小数会把 2.94 和 3.0 抹平，看不出简码优化。 */
private fun fmtLen(v: Double): String = String.format(Locale.US, "%.2f", v)

@Composable
private fun CardTitle(text: String, c: StatsColors) {
    Text(
        text,
        fontSize = 13.sp,
        fontWeight = FontWeight.Medium,
        color = c.muted,
        modifier = Modifier.padding(start = 4.dp, top = 18.dp, bottom = 8.dp),
    )
}

@Composable
private fun StatsCard(c: StatsColors, content: @Composable androidx.compose.foundation.layout.ColumnScope.() -> Unit) {
    Column(
        Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(16.dp))
            .background(c.card)
            .padding(horizontal = 16.dp, vertical = 14.dp),
        content = content,
    )
}

@Composable
private fun Chip(text: String, c: StatsColors) {
    Box(
        Modifier
            .clip(RoundedCornerShape(50))
            .background(c.chip)
            .padding(horizontal = 10.dp, vertical = 5.dp),
    ) {
        Text(text, fontSize = 12.sp, color = c.onChip)
    }
}

@Composable
private fun MiniStat(label: String, value: String, c: StatsColors, modifier: Modifier = Modifier) {
    Column(modifier) {
        Text(label, fontSize = 11.sp, color = c.muted, maxLines = 1)
        Text(
            value,
            fontSize = 18.sp,
            fontWeight = FontWeight.SemiBold,
            color = c.ink,
            modifier = Modifier.padding(top = 2.dp),
        )
    }
}

@Composable
private fun InfoRow(label: String, value: String, c: StatsColors) {
    Row(
        Modifier.fillMaxWidth().padding(vertical = 7.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(label, fontSize = 13.sp, color = c.muted, modifier = Modifier.weight(1f))
        Text(value, fontSize = 14.sp, color = c.ink, fontWeight = FontWeight.Medium)
    }
}

@Composable
private fun Segment(text: String, selected: Boolean, c: StatsColors, onClick: () -> Unit) {
    Box(
        Modifier
            .clip(RoundedCornerShape(50))
            .background(if (selected) c.accent else c.track)
            .clickable(onClick = onClick)
            .padding(horizontal = 14.dp, vertical = 6.dp),
    ) {
        Text(
            text,
            fontSize = 12.sp,
            color = if (selected) c.onAccent else c.muted,
        )
    }
}

@Composable
private fun ShareButton(c: StatsColors, onClick: () -> Unit) {
    Box(
        Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(50))
            .background(c.chip)
            .clickable(onClick = onClick)
            .padding(vertical = 10.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text("分享文字", fontSize = 13.sp, color = c.accent)
    }
}

/**
 * 柱状图。values 按「旧 → 新」排列，最右一根是今天/当月，用实色强调。
 * 全 0 时不画柱子，只留一条底轨。
 */
@Composable
private fun BarChart(values: IntArray, c: StatsColors, bars: Int = 0, thin: Boolean = false) {
    val maxV = values.maxOrNull() ?: 0
    val n = if (bars > 0) bars else values.size
    Canvas(
        Modifier
            .fillMaxWidth()
            .height(if (thin) 90.dp else 110.dp),
    ) {
        val slot = size.width / n
        val w = (slot * if (thin) 0.55f else 0.45f).coerceAtLeast(2f)
        // 底轨
        drawLine(
            color = c.track,
            start = Offset(0f, size.height),
            end = Offset(size.width, size.height),
            strokeWidth = 1f,
        )
        for (i in 0 until n) {
            val v = values.getOrElse(i) { 0 }
            if (v <= 0) continue
            val ratio = if (maxV <= 0) 0f else v.toFloat() / maxV
            val h = (size.height * ratio).coerceAtLeast(3f)
            val x = slot * i + (slot - w) / 2f
            drawRoundRect(
                color = if (i == n - 1) c.accent else c.accentSoft,
                topLeft = Offset(x, size.height - h),
                size = Size(w, h),
                cornerRadius = CornerRadius(w / 2f, w / 2f),
            )
        }
    }
}

// ── 分享 ──────────────────────────────────────────────────────────────────

private fun shareText(
    ctx: android.content.Context,
    today: Int, total: Int, streak: Int, speed: Int, best: Int,
    keystrokes: Int, minutes: Int,
) {
    val date = SimpleDateFormat("yyyy-MM-dd", Locale.US).format(Date())
    val sb = StringBuilder()
    sb.append("我的打字统计（").append(date).append("）\n")
    sb.append("今天 ").append(today).append(" 字 · 累计 ").append(total).append(" 字\n")
    sb.append("连续 ").append(streak).append(" 天")
    if (speed > 0) sb.append(" · 速度 ").append(speed).append(" 字/分")
    if (best > 0) sb.append(" · 最快 ").append(best).append(" 字/分")
    sb.append("\n按键 ").append(keystrokes).append(" 次 · 输入 ").append(minutes).append(" 分钟\n")
    sb.append("—— 来自中文兔输入法")
    runCatching {
        val i = Intent(Intent.ACTION_SEND).apply {
            type = "text/plain"
            putExtra(Intent.EXTRA_TEXT, sb.toString())
        }
        ctx.startActivity(Intent.createChooser(i, "分享打字统计").addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
    }
}
