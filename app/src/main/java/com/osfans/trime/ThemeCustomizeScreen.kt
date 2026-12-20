/*
 * SPDX-FileCopyrightText: 2015 - 2026 Rime community
 * SPDX-License-Identifier: GPL-3.0-or-later
 */
package com.osfans.trime

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.ArrowBack
import androidx.compose.material.icons.outlined.Check
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.drawIntoCanvas
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.osfans.trime.dialog.StyleDialog
import com.osfans.trime.dialog.ThemeDialog
import com.osfans.trime.theme.ThemeManager
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * ★ 2026-11-03：「主题与定制」页（主题 + 配色绑定，参照 Xime 形态但用 rime 真实配色）。
 *
 * <p><b>只有本机存在的主题</b>（小鹤 / Q40…）可选；选中主题后，<b>配色 = 该主题自带的样式</b>
 * （styles/ 目录，每个主题独立）。配色按<b>三列网格</b>展示（每张卡显示该样式 key 键的
 * 真实背景 9-patch / 纯色），下方是<b>真实键盘预览</b>（读当前键盘 rows 布局 + 已应用样式的
 * 逐键 KeyStyle，与真机键盘同一套数据）。</p>
 *
 * <p>不引入 Material You 调色板 —— 那些「落日橙光/沉稳石墨」本机没有，没有意义。</p>
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ThemeCustomizeScreen(onBack: () -> Unit) {
    val context = LocalContext.current
    var themeId by remember { mutableStateOf(Config.getTheme()) }
    var styleId by remember { mutableStateOf(Config.getStyle()) }
    var themes by remember { mutableStateOf<List<ThemeDialog.ThemeItem>>(emptyList()) }
    var styles by remember { mutableStateOf<List<StyleDialog.StyleItem>>(emptyList()) }
    var swatches by remember { mutableStateOf<Map<String, KeyboardPreview.StyleSwatch>>(emptyMap()) }
    var layoutSpec by remember { mutableStateOf<KeyboardPreview.LayoutSpec?>(null) }
    var previewModel by remember { mutableStateOf(KeyboardPreview.build(null)) }
    var loaded by remember { mutableStateOf(false) }
    // 配色列表单独一个「加载中」标志：它比主题列表慢得多（Q40 有几十套样式），
    // 不能让它拖住整页，也不能在它加载期间误显示「该主题暂无样式」。
    var stylesLoading by remember { mutableStateOf(true) }
    // 按键效果的两个全局开关（Canvas 自绘键帽机制已取消，只保留这两个）
    var animOn by remember { mutableStateOf(KeyEffects.isPressAnimEnabled(context)) }
    var glowOn by remember { mutableStateOf(KeyEffects.isGlowEnabled(context)) }
    val scope = rememberCoroutineScope()
    // ★ 2026-12-20：异步加载代际。快速连点主题/配色时，旧协程返回的结果不允许覆盖新选择
    val themeLoadGen = remember { java.util.concurrent.atomic.AtomicInteger(0) }
    val previewGen = remember { java.util.concurrent.atomic.AtomicInteger(0) }

    /** 样式 main.lua 顶层写 `effects = {...}` 时，选中即同步两个效果开关。 */
    fun syncAppearanceFromStyle() {
        if (KeyEffects.applyFromCurrentStyle(context)) {
            animOn = KeyEffects.isPressAnimEnabled(context)
            glowOn = KeyEffects.isGlowEnabled(context)
        }
    }

    fun rebuildPreview() {
        val spec = layoutSpec
        val gen = previewGen.incrementAndGet()
        scope.launch {
            val model = withContext(Dispatchers.IO) { KeyboardPreview.build(spec) }
            if (previewGen.get() == gen) previewModel = model
        }
    }

    /**
     * ★ 2026-11-04 用户要求「先用键盘现在的配色画出来，再慢慢加载配色」。
     *
     * 分四段，能出画面就立刻出画面：
     * ① 键盘布局 + 预览（当前主题/样式，毫秒级）；
     * ② 主题列表（快）；
     * ③ 配色列表（Q40 这种几十套，较慢）；
     * ④ 每张配色卡的缩略背景（最慢，逐个算、算一张刷一张）。
     */
    LaunchedEffect(Unit) {
        val myGen = themeLoadGen.incrementAndGet()
        // ① 先用当前配色把键盘画出来
        val spec = withContext(Dispatchers.IO) {
            runCatching { KeyboardPreview.loadLayout() }.getOrNull()
        }
        if (themeLoadGen.get() != myGen) return@LaunchedEffect
        layoutSpec = spec
        val pGen = previewGen.incrementAndGet()
        val model = withContext(Dispatchers.IO) { KeyboardPreview.build(spec) }
        if (previewGen.get() == pGen) previewModel = model

        // ② 主题列表
        if (ThemeDialog.isReady()) {
            val t = withContext(Dispatchers.IO) {
                runCatching { ThemeDialog.loadItems() }.getOrDefault(emptyList())
            }
            if (themeLoadGen.get() != myGen) return@LaunchedEffect
            themes = t
        }
        loaded = true

        // ③ 配色列表
        if (ThemeDialog.isReady()) {
            val list = withContext(Dispatchers.IO) {
                runCatching { StyleDialog.loadItems(themeId) }.getOrDefault(emptyList())
            }
            if (themeLoadGen.get() != myGen) return@LaunchedEffect
            styles = list
            stylesLoading = false
            // ④ 缩略图一次性取（命中缓存时几乎零耗时）；一次赋值，避免逐张刷新触发 N 次重组
            val sw = withContext(Dispatchers.IO) {
                val out = HashMap<String, KeyboardPreview.StyleSwatch>()
                for (st in list) {
                    if (themeLoadGen.get() != myGen) break
                    runCatching { KeyboardPreview.styleSwatch(st.id) }.getOrNull()?.let { out[st.id] = it }
                }
                out
            }
            if (themeLoadGen.get() != myGen) return@LaunchedEffect
            swatches = sw
        } else {
            stylesLoading = false
        }
    }

    // 选中主题：应用主题（含其默认样式）+ 重载该主题的配色列表 / 键盘布局 / swatch
    fun selectTheme(id: String) {
        themeId = id
        runCatching {
            // ★ 2026-12-19：只让 TrimeService.setTheme 做一次完整切换。
            //   原来这里先 ThemeManager.setTheme(id)（跑一遍主题+样式 lua），
            //   接着 TrimeService.setTheme(id) 内部**又**调 ThemeManager.setTheme（再跑一遍），
            //   主题 lua 执行两遍 + 视图重建两遍 ⇒ 设置页切主题明显卡顿。
            //   TrimeService.setTheme 已包含 clearCache + ThemeManager.setTheme + setTheme 视图重建。
            val svc = TrimeService.getInstance()
            if (svc != null) svc.setTheme(id) else ThemeManager.setTheme(id)
        }
        syncAppearanceFromStyle()
        val myGen = themeLoadGen.incrementAndGet()
        scope.launch {
            // 换主题：先把新布局画出来，再补配色列表与缩略图（同首屏策略）
            val spec = withContext(Dispatchers.IO) {
                runCatching { KeyboardPreview.loadLayout() }.getOrNull()
            }
            if (themeLoadGen.get() != myGen) return@launch
            layoutSpec = spec
            styleId = Config.getStyle()
            val pGen = previewGen.incrementAndGet()
            val model = withContext(Dispatchers.IO) { KeyboardPreview.build(spec) }
            if (previewGen.get() == pGen) previewModel = model

            stylesLoading = true
            swatches = emptyMap()
            val list = withContext(Dispatchers.IO) {
                runCatching { StyleDialog.loadItems(id) }.getOrDefault(emptyList())
            }
            if (themeLoadGen.get() != myGen) return@launch
            styles = list
            stylesLoading = false
            val sw = withContext(Dispatchers.IO) {
                val out = HashMap<String, KeyboardPreview.StyleSwatch>()
                for (st in list) {
                    if (themeLoadGen.get() != myGen) break
                    runCatching { KeyboardPreview.styleSwatch(st.id) }.getOrNull()?.let { out[st.id] = it }
                }
                out
            }
            if (themeLoadGen.get() != myGen) return@launch
            swatches = sw
        }
    }

    // 选中配色：应用样式 + 刷新预览（同一键盘布局，仅颜色/背景变化）
    fun selectStyle(id: String) {
        styleId = id
        runCatching {
            // ★ 2026-12-19：同 selectTheme，去掉重复的 ThemeManager.setStyle——
            //   TrimeService.setStyle 内部已调，避免配色 lua 执行两遍。
            val svc = TrimeService.getInstance()
            if (svc != null) svc.setStyle(id) else ThemeManager.setStyle(id)
        }
        syncAppearanceFromStyle()
        rebuildPreview()
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text("主题与定制") },
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Icon(Icons.AutoMirrored.Outlined.ArrowBack, contentDescription = "返回")
                    }
                },
            )
        },
    ) { padding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding),
        ) {
            // ★ 键盘预览固定在顶部：配色网格再长也始终能看到预览
            RealKeyboardPreview(model = previewModel)

            LazyColumn(
                modifier = Modifier
                    .fillMaxWidth()
                    .weight(1f),
            ) {
                item { SectionTitle("主题") }
                if (!loaded) {
                    item { Text("加载中…", modifier = Modifier.padding(16.dp)) }
                } else if (themes.isEmpty()) {
                    item { Text("请先正确配置", modifier = Modifier.padding(16.dp)) }
                } else {
                    // ★ 主题多列网格（2 列）
                    themes.chunked(2).forEach { chunk ->
                        item {
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(horizontal = 12.dp, vertical = 4.dp),
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                            ) {
                                chunk.forEach { t ->
                                    ThemeCard(
                                        name = t.displayName,
                                        selected = t.id == themeId,
                                        onSelect = { selectTheme(t.id) },
                                        modifier = Modifier.weight(1f),
                                    )
                                }
                                repeat(2 - chunk.size) { Spacer(Modifier.weight(1f)) }
                            }
                        }
                    }
                }

                item { Spacer(Modifier.height(8.dp)) }
                item { SectionTitle("配色") }
                item {
                    Text(
                        "当前主题「${themeNameOf(themes, themeId)}」的样式",
                        fontSize = 12.sp,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(horizontal = 16.dp),
                    )
                }
                if (stylesLoading) {
                    item { Text("正在加载配色…", modifier = Modifier.padding(16.dp)) }
                } else if (styles.isEmpty()) {
                    item { Text("该主题暂无样式", modifier = Modifier.padding(16.dp)) }
                } else {
                    // ★ 四列网格：每行 4 张紧凑配色卡（列表更短，预览不会被挤到看不见）
                    styles.chunked(4).forEach { chunk ->
                        item {
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(horizontal = 10.dp, vertical = 3.dp),
                                horizontalArrangement = Arrangement.spacedBy(6.dp),
                            ) {
                                chunk.forEach { s ->
                                    StyleCard(
                                        item = s,
                                        selected = s.id == styleId,
                                        swatch = swatches[s.id],
                                        onSelect = { selectStyle(s.id) },
                                        modifier = Modifier.weight(1f),
                                    )
                                }
                                repeat(4 - chunk.size) { Spacer(Modifier.weight(1f)) }
                            }
                        }
                    }
                }
                // ────────── ★ 按键效果（全局开关）──────────
                item { Spacer(Modifier.height(8.dp)) }
                item { SectionTitle("按键效果") }
                item {
                    Text(
                        "选中自带效果声明的配色时会自动开启；手动关掉以后不会被抢回去。",
                        fontSize = 12.sp,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(horizontal = 16.dp, vertical = 2.dp),
                    )
                }
                item {
                    EffectSwitchRow(
                        title = "按键动效",
                        summary = "按下时按压缩放回弹（235ms 真实按压曲线）",
                        checked = animOn,
                        onCheckedChange = { on ->
                            KeyEffects.set(context, KeyEffects.PREF_PRESS_ANIM, on)
                            animOn = on
                        },
                    )
                }
                item {
                    EffectSwitchRow(
                        title = "键内炫光",
                        summary = "按下时键帽内炸开彩色粒子与光晕（裁剪在圆角内）",
                        checked = glowOn,
                        onCheckedChange = { on ->
                            KeyEffects.set(context, KeyEffects.PREF_GLOW, on)
                            glowOn = on
                        },
                    )
                }
                item { Spacer(Modifier.height(24.dp)) }
            }
        }
    }
}

/** 效果开关行：标题与开关同一行垂直居中，说明文字下沉到下一行。 */
@Composable
private fun EffectSwitchRow(
    title: String,
    summary: String,
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit,
) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 6.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(
                title,
                fontSize = 15.sp,
                color = MaterialTheme.colorScheme.onSurface,
                modifier = Modifier.weight(1f),
            )
            Switch(checked = checked, onCheckedChange = onCheckedChange)
        }
        Text(
            summary,
            fontSize = 12.sp,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(top = 2.dp, end = 48.dp),
        )
    }
}

/** 主题网格卡片（2 列）：主题名，选中描边 + 对勾。 */
@Composable
private fun ThemeCard(
    name: String,
    selected: Boolean,
    onSelect: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val borderColor = if (selected) MaterialTheme.colorScheme.primary else Color.Transparent
    Row(
        modifier = modifier
            .clip(RoundedCornerShape(10.dp))
            .border(2.dp, borderColor, RoundedCornerShape(10.dp))
            .clickable { onSelect() }
            .padding(horizontal = 12.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween,
    ) {
        Text(name, fontSize = 14.sp, maxLines = 1, overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis)
        if (selected) {
            Icon(Icons.Outlined.Check, contentDescription = "已选中", tint = MaterialTheme.colorScheme.primary)
        }
    }
}

/** 配色网格卡片：真实 key 背景（9-patch / 纯色）+ 样式名，选中描边 + 对勾。 */
@Composable
private fun StyleCard(
    item: StyleDialog.StyleItem,
    selected: Boolean,
    swatch: KeyboardPreview.StyleSwatch?,
    onSelect: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val borderColor = if (selected) MaterialTheme.colorScheme.primary else Color.Transparent
    Column(
        modifier = modifier
            .clip(RoundedCornerShape(9.dp))
            .border(2.dp, borderColor, RoundedCornerShape(9.dp))
            .clickable { onSelect() }
            .padding(3.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Box(
            Modifier
                .fillMaxWidth()
                .height(28.dp)
                .clip(RoundedCornerShape(5.dp)),
        ) {
            DrawableBox(
                drawable = swatch?.bg,
                fallbackColor = swatch?.color ?: 0xFFCCCCCC.toInt(),
                modifier = Modifier.fillMaxSize(),
                corner = 5,
            )
            if (selected) {
                Icon(
                    Icons.Outlined.Check,
                    contentDescription = "已选中",
                    tint = Color.White,
                    modifier = Modifier
                        .align(Alignment.Center)
                        .background(Color(0x88000000), RoundedCornerShape(6.dp))
                        .padding(1.dp),
                )
            }
        }
        Text(
            item.displayName,
            fontSize = 10.sp,
            maxLines = 1,
            overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis,
            textAlign = TextAlign.Center,
            color = MaterialTheme.colorScheme.onSurface,
            modifier = Modifier.padding(top = 3.dp).fillMaxWidth(),
        )
    }
}

private fun themeNameOf(themes: List<ThemeDialog.ThemeItem>, id: String): String =
    themes.firstOrNull { it.id == id }?.displayName ?: id

@Composable
private fun SectionTitle(text: String) {
    Text(
        text = text,
        fontSize = 13.sp,
        fontWeight = FontWeight.Medium,
        color = MaterialTheme.colorScheme.primary,
        modifier = Modifier.padding(horizontal = 16.dp, vertical = 10.dp),
    )
}

/** 真实键盘预览：按 rows 布局渲染，每键用对应 KeyStyle 的背景 + 文字色。 */
@Composable
private fun RealKeyboardPreview(model: KeyboardPreview.Model) {
    val totalHeight = model.rows.sumOf { it.height }.coerceAtLeast(1.0)
    Box(
        Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp)
            .height(196.dp)
            .clip(RoundedCornerShape(14.dp)),
    ) {
        // 键盘面板背景（9-patch / 纯色）
        if (model.boardBg != null) {
            androidx.compose.foundation.Canvas(Modifier.fillMaxSize()) {
                drawIntoCanvasCompat(model.boardBg)
            }
        } else {
            Box(
                Modifier
                    .fillMaxSize()
                    .background(Color(model.boardColor))
            )
        }

        // 键区
        Column(
            Modifier
                .fillMaxSize()
                .padding(6.dp),
            verticalArrangement = Arrangement.spacedBy(3.dp),
        ) {
            model.rows.forEach { row ->
                val rowFrac = (row.height / totalHeight).toFloat()
                Row(
                    Modifier
                        .fillMaxWidth()
                        .weight(rowFrac),
                    horizontalArrangement = Arrangement.spacedBy(3.dp),
                ) {
                    val totalW = row.keys.sumOf { it.width }.coerceAtLeast(1.0)
                    row.keys.forEach { k ->
                        PreviewKeyBox(
                            k = k,
                            modifier = Modifier
                                .weight((k.width / totalW).toFloat())
                                .fillMaxHeight(),
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun PreviewKeyBox(k: KeyboardPreview.Key, modifier: Modifier = Modifier) {
    val radius = 6.dp
    Box(modifier, contentAlignment = Alignment.Center) {
        if (k.bg != null) {
            androidx.compose.foundation.Canvas(Modifier.fillMaxSize()) {
                drawIntoCanvasCompat(k.bg)
            }
        } else {
            Box(
                Modifier
                    .fillMaxSize()
                    .clip(RoundedCornerShape(radius))
                    .background(Color(k.bgColor))
            )
        }
        Text(
            k.label,
            color = Color(k.textColor),
            fontSize = 12.sp,
            maxLines = 1,
            textAlign = TextAlign.Center,
        )
    }
}

/** 把 Android Drawable 画到 Compose Canvas（保持 9-patch 真实缩放）。 */
private fun androidx.compose.ui.graphics.drawscope.DrawScope.drawIntoCanvasCompat(d: android.graphics.drawable.Drawable) {
    drawIntoCanvas { canvas ->
        val nc = canvas.nativeCanvas
        d.setBounds(0, 0, size.width.toInt(), size.height.toInt())
        d.draw(nc)
    }
}
