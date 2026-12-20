/*
 * SPDX-FileCopyrightText: 2015 - 2026 Rime community
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package com.osfans.trime

import android.graphics.drawable.Drawable
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.drawIntoCanvas
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.unit.dp
import com.osfans.trime.theme.ThemeManager
import org.luaj.Globals
import org.luaj.LuaTable
import org.luaj.LuaValue
import org.luaj.lib.ResourceFinder
import org.luaj.lib.jse.JsePlatform
import java.io.File
import java.io.FileInputStream
import java.io.InputStream

/**
 * ★ 2026-11-03：「主题与定制」页的真实键盘预览。
 *
 * <p>数据来源与真实键盘一致：读当前主题 <theme>/keyboards/<当前键盘>.lua 的 {@code rows}
 * 布局，解析每个键的 label / width / height / style；颜色与背景用已应用的主题+样式
 * （{@link ThemeManager#getStyle()}）解析每个键的 {@code KeyStyle} —— 背景可能是 9-patch
 * 图或纯色，文字用 {@code text_color}。这样预览与真机键盘用同一套数据，所见即所得。</p>
 */
object KeyboardPreview {

    /** 一个键的静态布局（label / 宽高百分比 / 样式名），不随配色变化。 */
    data class KeySpec(
        val label: String,
        val width: Double,   // 键宽（占屏宽 %）
        val height: Double,  // 键高（占键盘高 %）
        val styleName: String,
    )

    data class RowSpec(val keys: List<KeySpec>, val height: Double)

    /** 解析后的键盘布局（每主题缓存一份）。 */
    data class LayoutSpec(val rows: List<RowSpec>)

    /** 渲染用：键带已解析的背景 Drawable + 颜色。 */
    data class Key(
        val label: String,
        val width: Double,
        val height: Double,
        val bg: Drawable?,   // 9-patch / 位图 / 纯色；null = 用 bgColor 纯色
        val bgColor: Int,
        val textColor: Int,
    )

    data class Row(val keys: List<Key>, val height: Double)

    data class Model(val rows: List<Row>, val boardBg: Drawable?, val boardColor: Int)

    /** 一个配色的 swatch（3 列网格卡片用）。 */
    data class StyleSwatch(val bg: Drawable?, val color: Int)

    // 与 InputView.setKeyboard 一致：键盘 .lua 按 <theme>/keyboards/ 目录解析
    private val KB_FINDER = object : ResourceFinder {
        override fun findResource(name: String): InputStream? {
            if (name.isEmpty()) return null
            try {
                if (File(name).exists()) return FileInputStream(name)
            } catch (_: Exception) {}
            try {
                return FileInputStream(File(Config.getKeyboardDir(), name))
            } catch (_: Exception) {}
            return null
        }

        override fun findFile(filename: String): String? {
            if (filename.isEmpty()) return null
            if (filename.startsWith("/")) return filename
            return File(Config.getKeyboardDir(), filename).absolutePath
        }
    }

    private val mCache = HashMap<String, Drawable?>()

    /** 缓存 Drawable：同一张图只解一次（Style.getDrawable 每次 new LuaBitmapDrawable）。 */
    private fun cached(path: String): Drawable? = synchronized(mCache) {
        mCache.getOrPut(path) {
            runCatching<Drawable?> { com.androlua.LuaBitmapDrawable(path) }.getOrNull()
        }
    }

    /** 解析当前主题当前键盘的布局（不含颜色）。每主题缓存一次。 */
    fun loadLayout(): LayoutSpec? {
        val id = resolveKeyboardId() ?: return null
        return try {
            val globals = JsePlatform.standardGlobals()
            globals.finder = KB_FINDER
            val func = globals.loadfilex(id + ".lua")
            if (!func.isfunction()) return null
            // ★ 2026-12-20：有些键盘 lua（如纯色 default.lua）顶层会 luajava.newInstance
            //   造 RowKeyboardView 挂手势，在预览的临时 Globals 里会抛错；rows 在报错前
            //   已经定义好，所以这里只隔离 call() 的异常，仍继续读 rows，预览不再空白。
            try {
                func.call()
            } catch (t: Throwable) {
                android.util.Log.w("KeyboardPreview", "keyboard lua threw (rows kept): $t")
            }
            val rowsV = globals.get("rows")
            if (!rowsV.istable()) return null
            parseRows(globals, rowsV.checktable())
        } catch (t: Throwable) {
            android.util.Log.w("KeyboardPreview", "loadLayout failed: $t")
            null
        }
    }

    private fun resolveKeyboardId(): String? {
        val def = Config.getKeyboard(".default")
        if (def.isNotEmpty() && File(Config.getKeyboardPath(def)).exists()) return def
        val schema = runCatching { com.osfans.trime.core.Rime.getRimeStatus().getSchemaId() }.getOrNull().orEmpty()
        if (schema.isNotEmpty() && File(Config.getKeyboardPath(schema)).exists()) return schema
        val kb = runCatching { Config.getKeyboard() }.getOrNull().orEmpty()
        if (kb.isNotEmpty() && File(Config.getKeyboardPath(kb)).exists()) return kb
        return when {
            File(Config.getKeyboardPath("default")).exists() -> "default"
            File(Config.getKeyboardPath("qwerty36")).exists() -> "qwerty36"
            else -> null
        }
    }

    private fun parseRows(globals: Globals, rows: LuaTable): LayoutSpec {
        val len = rows.length()
        val defaultRowHeight = globals.get("key_height").optdouble(100.0 / len)
        val firstRow = if (len > 0) rows.get(1).checktable() else null
        val defaultKeyWidth = globals.get("key_width").optdouble(
            if (firstRow != null) 100.0 / firstRow.get("keys").checktable().length() else 100.0
        )
        val out = ArrayList<RowSpec>(len)
        for (r in 1..len) {
            val row = rows.get(r).checktable()
            val rowHeight = row.get("height").optdouble(defaultRowHeight)
            val rowWidth = row.get("width").optdouble(defaultKeyWidth)
            val keys = row.get("keys").checktable()
            val kLen = keys.length()
            val ks = ArrayList<KeySpec>(kLen)
            for (k in 1..kLen) {
                val key = keys.get(k)
                if (!key.istable()) continue
                val kt = key.checktable()
                val width = kt.get("width").optdouble(rowWidth)
                val height = kt.get("height").optdouble(rowHeight)
                val styleName = kt.get("style").optjstring(kt.get("click").optjstring("key"))
                ks.add(KeySpec(previewLabel(kt), width, height, styleName))
            }
            if (ks.isNotEmpty()) out.add(RowSpec(ks, rowHeight))
        }
        return LayoutSpec(out)
    }

    /** 预览用的键标签：优先 label 字段，否则给常见特殊键一个友好显示。 */
    private fun previewLabel(key: LuaTable): String {
        val label = key.get("label").optjstring("")
        if (label.isNotEmpty()) return label
        val click = key.get("click").optjstring("")
        return when (click) {
            "space", "space2", "space3" -> "空格"
            "Return", "\n", "enter" -> "回车"
            "BackSpace" -> "⌫"
            "Shift_L", "Shift_R" -> "⇧"
            "Keyboard_number" -> "12#"
            "Tab" -> "⇥"
            "Escape" -> "Esc"
            "Delete" -> "Del"
            "Mode_switch" -> "中"
            else -> click
        }
    }

    /** 把布局 + 当前已应用样式（ThemeManager.getStyle()）合成渲染模型。 */
    fun build(layout: LayoutSpec?): Model {
        val style = runCatching { ThemeManager.getStyle() }.getOrNull()
        if (layout == null || style == null) return emptyModel()
        val keyDef = style.getKeyStyle("key")
        val rows = ArrayList<Row>(layout.rows.size)
        for (rs in layout.rows) {
            val ks = ArrayList<Key>(rs.keys.size)
            for (spec in rs.keys) {
                val ksStyle = style.getKeyStyle(spec.styleName, keyDef)
                val bgName = runCatching { ksStyle.getTable().get("background") }.getOrNull()
                val bg = resolveBg(ksStyle, bgName)
                ks.add(
                    Key(
                        label = spec.label,
                        width = spec.width,
                        height = spec.height,
                        bg = bg,
                        bgColor = ksStyle.getBackgroundColor(),
                        textColor = ksStyle.getTextColor(),
                    )
                )
            }
            rows.add(Row(ks, rs.height))
        }
        val board = style.getStyle("keyboard")
        val boardBgName = runCatching { board.getTable().get("background") }.getOrNull()
        val boardBg = resolveBg(board, boardBgName)
        val boardColor = board.getBackgroundColor(keyDef.getBackgroundColor())
        return Model(rows, boardBg, boardColor)
    }

    /** 解析背景：字符串=图片路径 → Drawable；数字 → null（走 bgColor 纯色）；否则 null。 */
    private fun resolveBg(style: com.osfans.trime.theme.Style, bgName: LuaValue?): Drawable? {
        if (bgName == null) return null
        return try {
            if (bgName.isstring()) {
                val name = bgName.tojstring()
                val p = Config.findImagePath(name)
                if (p.isNotEmpty()) cached(p) else null
            } else null
        } catch (_: Exception) {
            null
        }
    }

    private fun emptyModel() = Model(emptyList(), null, 0xFFDDDDDD.toInt())

    /**
     * ★ 2026-12-20：配色缩略图缓存（内存 + SharedPreferences）。
     *
     * <p>原来每进一次「主题与定制」都要为每个配色执行一遍 main.lua（Q40 有 20+ 套、
     * 每套 1300+ 行）只为取 key 的背景/颜色，每次打开都重新算，配色越多越慢。
     * 缓存 key 带上文件修改时间，改了样式 lua 会自动失效；缓存的是「背景图路径 + 颜色」，
     * Drawable 仍由 {@link #mCache} 按路径复用，进程重启后也能直接命中。
     */
    private val swatchCache = java.util.concurrent.ConcurrentHashMap<String, StyleSwatch>()

    private data class SwatchData(val bgPath: String?, val color: Int)

    private fun computeSwatchData(styleId: String): SwatchData {
        return try {
            val themeGlobals = ThemeManager.getGlobals()
            val env = LuaTable()
            val mt = LuaTable()
            mt.set("__index", themeGlobals)
            env.setmetatable(mt)
            val func = themeGlobals.loadfilex("styles/$styleId/main.lua", env)
            if (func.isfunction()) func.call()
            val style = com.osfans.trime.theme.Style(env)
            val keyStyle = style.getKeyStyle("key")
            val bgName = runCatching { keyStyle.getTable().get("background") }.getOrNull()
            var bgPath: String? = null
            if (bgName != null && bgName.isstring()) {
                val p = Config.findImagePath(bgName.tojstring())
                if (p.isNotEmpty()) bgPath = p
            }
            SwatchData(bgPath, keyStyle.getBackgroundColor())
        } catch (_: Exception) {
            SwatchData(null, 0xFFCCCCCC.toInt())
        }
    }

    /** 读一个配色的 swatch：该样式 key 键的背景（9-patch/纯色）。带内存 + 磁盘缓存。 */
    fun styleSwatch(styleId: String): StyleSwatch {
        val theme = Config.getTheme()
        val file = File(Config.getThemeDir(theme), "styles/$styleId/main.lua")
        val cacheKey = file.absolutePath + "@" + file.lastModified()
        swatchCache[cacheKey]?.let { return it }
        // ① 复用名称解析那次 lua 顺带产出的 swatch（见 MenuAppearanceChoices.cacheSwatchFromEnv）
        try {
            val packed = com.osfans.trime.dialog.MenuAppearanceChoices.cachedSwatch(theme, styleId)
            if (packed != null) {
                val color = packed[1].toIntOrNull()
                if (color != null) {
                    val sw = StyleSwatch(if (packed[0].isNotEmpty()) cached(packed[0]) else null, color)
                    swatchCache[cacheKey] = sw
                    return sw
                }
            }
        } catch (_: Throwable) {
        }
        // ② 没有现成的：自己跑 lua 并写回磁盘（key 格式与 MenuAppearanceChoices 一致）
        val prefKey = "style_swatch:" + cacheKey
        val data = computeSwatchData(styleId)
        val sw = StyleSwatch(data.bgPath?.let { cached(it) }, data.color)
        swatchCache[cacheKey] = sw
        try {
            com.osfans.trime.util.Function.saveString(
                com.androlua.LuaApplication.getInstance(), prefKey,
                (data.bgPath ?: "") + "\u0000" + data.color)
        } catch (_: Throwable) {
        }
        return sw
    }
}

/** 在 Compose Canvas 里画一个 Android Drawable（9-patch/位图/纯色），保持真实缩放。 */
@Composable
fun DrawableBox(drawable: Drawable?, fallbackColor: Int, modifier: Modifier, corner: Int = 6) {
    if (drawable != null) {
        Canvas(modifier) {
            drawIntoCanvas { canvas ->
                val nc = canvas.nativeCanvas
                drawable.setBounds(0, 0, size.width.toInt(), size.height.toInt())
                drawable.draw(nc)
            }
        }
    } else {
        Box(
            modifier
                .clip(RoundedCornerShape(corner.dp))
                .background(Color(fallbackColor))
        )
    }
}
