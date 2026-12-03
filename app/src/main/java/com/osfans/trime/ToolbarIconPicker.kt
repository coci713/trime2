/*
 * SPDX-FileCopyrightText: 2015 - 2026 Rime community
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package com.osfans.trime

import android.content.Context
import android.content.SharedPreferences
import android.graphics.Typeface
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.Redo
import androidx.compose.material.icons.automirrored.outlined.Undo
import androidx.compose.material.icons.outlined.Apps
import androidx.compose.material.icons.outlined.Calculate
import androidx.compose.material.icons.outlined.ChevronRight
import androidx.compose.material.icons.outlined.ContentPaste
import androidx.compose.material.icons.outlined.EditNote
import androidx.compose.material.icons.outlined.EmojiEmotions
import androidx.compose.material.icons.outlined.Extension
import androidx.compose.material.icons.outlined.MenuBook
import androidx.compose.material.icons.outlined.Mic
import androidx.compose.material.icons.outlined.Public
import androidx.compose.material.icons.outlined.Speed
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.BlendMode
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.androlua.LuaBitmap
import com.osfans.trime.theme.KeyStyle
import com.osfans.trime.theme.ThemeManager
import java.io.File
import org.luaj.LuaTable
import org.luaj.LuaValue

// ══════════════════════════════════════════════════════════════════════════════
// 工具栏图标（入口行 → 二级菜单网格）
// ══════════════════════════════════════════════════════════════════════════════

/** 弹窗里图标的统一边长：固定值，不随格子大小缩放（缩放会把名字挤出卡片）。 */
private val IconSize = 24.dp
// ══════════════════════════════════════════════════════════════════════════════

/**
 * 工具栏图标入口行：点开二级菜单，每个图标以图标方式显示，点一下切换显示/隐藏。
 *
 * @param icons 当前主题的<b>全部</b>工具栏图标（由页面侧用 {@link loadToolbarIcons} 算好传入）。
 *              弹窗的格子数只认这个清单，不再依赖任何「id 列表」——两路解析结果取并集后
 *              有几张就显示几格，绝不会只剩 4 个。
 */
@Composable
internal fun ToolbarIconsPref(
    title: String,
    theme: String,
    icons: List<ToolbarIconData>,
    prefs: SharedPreferences,
    onPref: (String?) -> Unit,
) {
    subscribePrefs()
    var show by remember { mutableStateOf(false) }
    val key = KeyboardPrefs.toolbarIconsKey(theme)
    // 首次进入：把「当前主题现有的全部图标」落库，使弹窗初始全勾。
    // ★ 必须用 icons 的完整清单（不是 ToolbarView 那套 id 列表，它可能只解析出一部分）。
    KeyboardPrefs.ensureToolbarIconsDefault(theme, icons.mapTo(HashSet()) { it.id })
    Row(
        Modifier
            .fillMaxWidth()
            .clickable { show = true }
            .padding(horizontal = 16.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween,
    ) {
        Text(title, fontSize = 15.sp, color = MaterialTheme.colorScheme.onSurface, modifier = Modifier.weight(1f))
        Icon(Icons.Outlined.ChevronRight, contentDescription = null, tint = MaterialTheme.colorScheme.onSurfaceVariant)
    }
    if (show) {
        ToolbarIconPicker(
            title = title,
            theme = theme,
            icons = icons,
            key = key,
            prefs = prefs,
            onPref = onPref,
            onDismiss = { show = false },
        )
    }
}

/** 二级菜单：网格展示工具栏图标（真实渲染），点图标即切换显示/隐藏。 */
@Composable
private fun ToolbarIconPicker(
    title: String,
    theme: String,
    icons: List<ToolbarIconData>,
    key: String,
    prefs: SharedPreferences,
    onPref: (String?) -> Unit,
    onDismiss: () -> Unit,
) {
    subscribePrefs()
    // 未存过 ⇒ 主题里的图标默认全部显示（用 icons 的完整清单，不用可能残缺的 id 列表）
    val enabled = KeyboardPrefs.toolbarIconsEnabled(theme) ?: icons.mapTo(HashSet()) { it.id }
    // ★ 不用平台默认弹窗宽度（Material 默认只有 ~280dp，4 列 + 中文名会挤成一团、
    //   文字互相压住）。改成占屏宽 94%，列数再按可用宽度自适应。
    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false),
    ) {
        Surface(
            modifier = Modifier
                .fillMaxWidth(0.94f)
                .padding(vertical = 24.dp),
            shape = RoundedCornerShape(20.dp),
            color = MaterialTheme.colorScheme.surface,
            tonalElevation = 6.dp,
        ) {
            Column(
                Modifier
                    .padding(20.dp)
                    .verticalScroll(rememberScrollState()),
            ) {
                Text(title, fontSize = 17.sp, fontWeight = FontWeight.SemiBold, color = MaterialTheme.colorScheme.onSurface)
                Row(
                    Modifier
                        .fillMaxWidth()
                        .padding(top = 2.dp, bottom = 8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        "共 ${icons.size} 个 · 点一下 = 显示 / 隐藏",
                        fontSize = 12.sp,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.weight(1f),
                    )
                    // ★ 一键恢复：万一之前只存了几个图标（老版本默认值残缺），点这里全部显示。
                    TextButton(onClick = {
                        prefs.edit()
                            .putStringSet(key, icons.mapTo(HashSet()) { it.id })
                            .apply()
                        onPref(key)
                    }) {
                        Text("全部显示", fontSize = 12.sp)
                    }
                }
                if (icons.isEmpty()) {
                    Text(
                        "暂时读不到主题工具栏（请先弹一次键盘再进来）",
                        fontSize = 13.sp,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                } else {
                    // ★★★ 必须用 Column 把各行包起来：BoxWithConstraints 的内容是 BoxScope，
                    //   子项会全部叠在同一个原点。之前把 forEach { Row(...) } 直接塞进去，
                    //   三行完全重叠在一起 —— 看上去就是「只有 3 个格子、文字叠字」的真凶。
                    BoxWithConstraints(Modifier.fillMaxWidth()) {
                        val gap = 10.dp
                        // 固定 4 列：格子宽度 = 可用宽度均分，宽度定死后文字不可能越界
                        val cell = (maxWidth - gap * 3f) / 4
                        Column(
                            Modifier.fillMaxWidth(),
                            verticalArrangement = Arrangement.spacedBy(gap),
                        ) {
                            icons.chunked(4).forEach { rowIcons ->
                                Row(
                                    Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.spacedBy(gap),
                                ) {
                                    rowIcons.forEach { d ->
                                        ToolbarIconCell(
                                            data = d,
                                            isEnabled = d.id in enabled,
                                            size = cell,
                                            onToggle = { id, on ->
                                                val cur = (KeyboardPrefs.toolbarIconsEnabled(theme)
                                                    ?: icons.mapTo(HashSet()) { it.id }).toMutableSet()
                                                if (on) cur.add(id) else cur.remove(id)
                                                prefs.edit().putStringSet(key, cur).apply()
                                                onPref(key)
                                            },
                                        )
                                    }
                                    // 末行不满 4 个：补空位，格子尺寸不变、左对齐、不拉伸
                                    repeat(4 - rowIcons.size) {
                                        Spacer(Modifier.width(cell))
                                    }
                                }
                            }
                        }
                    }
                }
                Spacer(Modifier.height(4.dp))
            }
        }
    }
}

/**
 * 单个图标格子：一张圆角卡片，<b>图标在上、中文名在下，都画在卡片内部</b>。
 *
 * <p>★ 名字放进卡片里（而不是卡片下方单独一行）是关键：卡片本身是固定尺寸 + clip 的，
 * 文字被卡片边界裁住，**物理上不可能压到旁边的格子**（用户反馈过「字体重叠」）。
 * 格子高度 = 宽度 + 18dp，图标区占满剩余空间。</p>
 *
 * <p>★ 三种图标来源按优先级降级，任何一种都不会留空白：主题 PNG → iconfont 字形 →
 * 内置 Material 图标。</p>
 */
@Composable
private fun ToolbarIconCell(
    data: ToolbarIconData,
    isEnabled: Boolean,
    size: Dp,
    onToggle: (String, Boolean) -> Unit,
) {
    // 图标用 Material onSurface，不用主题 text_color —— 主题色可能与瓦片底同色导致「隐身」。
    val iconColor = MaterialTheme.colorScheme.onSurface
    Column(
        Modifier
            .width(size)
            .height(size + 18.dp)
            .clip(RoundedCornerShape(14.dp))
            .background(
                if (isEnabled) MaterialTheme.colorScheme.surfaceContainerLow
                else MaterialTheme.colorScheme.surfaceVariant
            )
            // 已显示 = 主色描边（不用右上角对勾：对勾会压在图标上，正是「重叠」的来源之一）
            .then(
                if (isEnabled) Modifier.border(
                    1.5.dp, MaterialTheme.colorScheme.primary, RoundedCornerShape(14.dp)
                ) else Modifier
            )
            .clickable { onToggle(data.id, !isEnabled) }
            .padding(start = 3.dp, end = 3.dp, top = 7.dp, bottom = 5.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        // 图标区：吃掉除名字外的全部高度，图标居中
        Box(Modifier.weight(1f).fillMaxWidth(), contentAlignment = Alignment.Center) {
            when {
                // ★ 图标一律「固定 24dp」而不是按格子比例：格子会随屏宽变，按比例会让
                //   大屏上的图标涨到 40dp+、把名字挤到卡片外（用户反馈「图标太大、文字叠」）。
                // ① 主题 PNG：纯 Compose Image + 统一染色（SRC_IN），FIT 居中
                data.bitmap != null -> Image(
                    bitmap = data.bitmap,
                    contentDescription = data.name,
                    modifier = Modifier.size(IconSize),
                    contentScale = ContentScale.Fit,
                    colorFilter = ColorFilter.tint(iconColor, BlendMode.SrcIn),
                )
                // ② iconfont 字形（PUA 码位）
                data.glyph != null -> Text(
                    text = data.glyph,
                    color = iconColor,
                    fontSize = 20.sp,
                    lineHeight = 20.sp,
                    fontFamily = data.typeface?.let { FontFamily(it) } ?: FontFamily.Default,
                    maxLines = 1,
                )
                // ③ 内置 Material 图标兜底
                else -> Icon(
                    imageVector = data.fallback,
                    contentDescription = data.name,
                    tint = iconColor,
                    modifier = Modifier.size(IconSize),
                )
            }
        }
        Text(
            data.name,
            modifier = Modifier.fillMaxWidth(),
            fontSize = 10.sp,
            lineHeight = 12.sp,
            maxLines = 1,
            // ⚠️ 绝不能加 softWrap = false：那会让文字按「无界宽度」排版、直接画出格子外，
            //    压住隔壁的图标（用户看到的「字体重叠 + 只剩 3 个图标」就是它造成的）。
            //    单行 + 省略号即可，卡片本身还有 clip 兜底。
            overflow = TextOverflow.Ellipsis,
            textAlign = TextAlign.Center,
            color = if (isEnabled) MaterialTheme.colorScheme.onSurface
            else MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

/**
 * 一个可渲染的工具栏图标。
 *
 * @param bitmap   主题 PNG（原图未染色，渲染时 {@code ColorFilter.tint}）
 * @param glyph    iconfont 字形（PUA 单码位）
 * @param typeface 字形字体（主题 iconfont）
 * @param fallback 兜底 Material 图标（PNG / 字形都拿不到时用）
 */
internal data class ToolbarIconData(
    val id: String,
    val name: String,
    val bitmap: ImageBitmap?,
    val glyph: String?,
    val typeface: Typeface?,
    val fallback: ImageVector,
)

/** 只有 id、解析不出主题图标的占位（用内置 Material 图标顶上，保证格子不空）。 */
internal fun placeholderIcon(id: String) = ToolbarIconData(
    id = id,
    name = KeyboardPrefs.toolbarIconName(id),
    bitmap = null,
    glyph = null,
    typeface = null,
    fallback = materialIconFor(id),
)

/** 复刻 {@link ToolbarView#toolbarKeyId}：从 toolbar key 表项取 id（click.send）。 */
private fun toolbarKeyId(o: LuaValue): String {
    if (o.istable()) {
        val click = o.get("click")
        return if (click.istable()) click.get("send").optjstring("") else click.optjstring("")
    } else if (o.isstring()) {
        return o.tojstring()
    }
    return ""
}

/**
 * 读当前主题 toolbar.keys，把每个图标解析成可渲染对象。
 *
 * <p>★ 每个图标用<b>独立的</b> try/catch：一个图标解析失败只影响它自己，绝不拖垮其余
 * （此前把整个循环包在一个 runCatching 里，第 N 个抛异常会丢弃 N+1 之后的所有图标 ⇒
 * 主题里第 6 个是表项 TB_word，一旦它在旧代码里抛异常，后面 word/stats/语音 全部消失，
 * 界面上就只剩前 4 个 —— 正是「只有 4 个图标」的成因）。</p>
 *
 * <p>★ 解析顺序：主题 PNG → iconfont 字形 → 内置 Material 图标。三级兜底保证 8 个格子
 * 全部有内容，不会再出现「有框没图」。</p>
 */
internal fun loadToolbarIcons(context: Context): List<ToolbarIconData> {
    val out = ArrayList<ToolbarIconData>(8)
    val log = StringBuilder()
    try {
        val style = ThemeManager.getStyle()
        val toolbar = style.getStyle("toolbar")
        val keys = toolbar.get("keys").opttable(LuaTable())
        val base = toolbar.getKeyStyle("key", style.getKeyStyle("key"))
        val len = keys.length()
        log.appendLine("theme=${Config.getTheme()} len=$len")
        for (i in 1..len) {
            val o = keys.get(i)
            val id = runCatching { toolbarKeyId(o) }.getOrDefault("")
            if (id.isEmpty() || id == "TB_menu") continue
            try {
                // ★ 字符串表项（如 "TB_redo"）必须走 Key(String)：它经 preset_keys 解析出真实
                //   label（"mdi_redo"）；Key(LuaValue) 对字符串表项读不到 label。
                val k = if (o.isstring()) Key(o.tojstring()) else Key(o)
                val st = style.getKeyStyle(k.getStyle(), base)
                val label = resolveIconLabel(k, id)
                val data = buildIconData(id, label, st)
                out.add(data)
                log.appendLine(
                    when {
                        data.bitmap != null -> "PNG   id=$id label=$label"
                        data.glyph != null -> "GLYPH id=$id label=$label font=${data.typeface != null}"
                        else -> "MATERIAL id=$id label=$label"
                    }
                )
            } catch (t: Throwable) {
                // 单项失败：用内置图标占位，保证格子不空
                out.add(ToolbarIconData(id, KeyboardPrefs.toolbarIconName(id), null, null, null, materialIconFor(id)))
                log.appendLine("FAIL id=$id ${t.javaClass.simpleName}: ${t.message}")
            }
        }
    } catch (t: Throwable) {
        log.appendLine("OUTER FAIL ${t.javaClass.simpleName}: ${t.message}")
    }
    // 落盘调试（vivo 吞 logcat，只能写文件取证）。
    // ★ 2026-11-09：只在真的解析失败时才写 —— 这个函数在「虚拟键盘」页是 remember(theme)
    //   触发的，正常路径每次进设置都要跑一遍，无条件写文件纯属浪费主线程 I/O。
    val logText = log.toString()
    if (logText.contains("FAIL")) {
        runCatching {
            File(context.getExternalFilesDir(null), "tb_debug.txt").writeText(logText)
        }
    }
    return out
}

/** 取图标 label：先问 {@link Key#getLabel()}，为空再直查主题 preset_keys，最后退化成 id。 */
private fun resolveIconLabel(key: Key, id: String): String {
    val fromKey = runCatching { key.getLabel() }.getOrNull().orEmpty()
    if (fromKey.isNotEmpty()) return fromKey
    val fromPreset = runCatching {
        ThemeManager.getPresetKeys().get(id).get("label").optjstring("")
    }.getOrNull().orEmpty()
    return if (fromPreset.isNotEmpty()) fromPreset else id
}

/** 按「PNG → 字形 → Material」三级解析一个图标。 */
private fun buildIconData(id: String, label: String, st: KeyStyle): ToolbarIconData {
    val name = KeyboardPrefs.toolbarIconName(id)
    val fallback = materialIconFor(id)
    // ① 主题 PNG
    val path = runCatching {
        Config.findImagePath(if (label.endsWith(".png")) label else "$label.png")
    }.getOrNull().orEmpty()
    if (path.isNotEmpty()) {
        val bmp = runCatching { LuaBitmap.getLocalBitmap(path)?.asImageBitmap() }.getOrNull()
        if (bmp != null) return ToolbarIconData(id, name, bmp, null, null, fallback)
    }
    // ② iconfont 字形（只认单个 PUA 码位，普通文字交给 ③）
    if (label.isNotEmpty() && label.codePointCount(0, label.length) == 1 && isPrivateUse(label.codePointAt(0))) {
        // getFont() 拿不到字体时返回 Typeface.DEFAULT ⇒ PUA 码位只会画成豆腐块，
        // 这种情况宁可用内置 Material 图标，也不要一个「方框」。
        val font = runCatching { st.getFont() }.getOrNull()
        if (font != null && font !== Typeface.DEFAULT) {
            return ToolbarIconData(id, name, null, label, font, fallback)
        }
    }
    // ③ 内置 Material 图标
    return ToolbarIconData(id, name, null, null, null, fallback)
}

/** 是否 iconfont 私有区码位（PUA / 补充私有区 A、B）。 */
private fun isPrivateUse(cp: Int): Boolean =
    cp in 0xE000..0xF8FF || cp in 0xF0000..0xFFFFD || cp in 0x100000..0x10FFFD

/**
 * id → 内置 Material 图标。用途有二：主题缺图时兜底；也让「同文/其它主题」里
 * 本机没有 PNG 的键（TB_calc / TB_emoji…）也能有个像样的图标。
 */
private fun materialIconFor(id: String): ImageVector = when (id) {
    "TB_undo" -> Icons.AutoMirrored.Outlined.Undo
    "TB_redo" -> Icons.AutoMirrored.Outlined.Redo
    "TB_editor" -> Icons.Outlined.EditNote
    "TB_clipboard" -> Icons.Outlined.ContentPaste
    "TB_word" -> Icons.Outlined.MenuBook
    "TB_calc" -> Icons.Outlined.Calculate
    "TB_emoji" -> Icons.Outlined.EmojiEmotions
    "TB_IME_switch" -> Icons.Outlined.Public
    "TB_stats", "TB_speed" -> Icons.Outlined.Speed
    "VOICE_ASSIST" -> Icons.Outlined.Mic
    "TB_menu" -> Icons.Outlined.Apps
    else -> Icons.Outlined.Extension
}
