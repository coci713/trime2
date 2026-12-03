/*
 * SPDX-FileCopyrightText: 2026 Rime community
 * SPDX-License-Identifier: GPL-3.0-or-later
 */
package com.osfans.trime

import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.gestures.detectDragGesturesAfterLongPress
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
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
import androidx.compose.material.icons.automirrored.outlined.ArrowBack
import androidx.compose.material.icons.outlined.DragIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshots.SnapshotStateList
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.BlendMode
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.zIndex
import com.osfans.trime.candidate.ToolbarView
import kotlin.math.roundToInt

/**
 * ★ 2026-11-04：工具栏图标排序页（重做）。
 *
 * <p>原来是一列「≡ + 纯文字」的列表，观感与设置页里的图标卡片完全不搭。现在改成
 * <b>图标卡片</b>：每张卡 = 圆角底 + 图标瓦片 + 名称 + 拖拽手柄，长按整张卡片即可上下拖动，
 * 拖起时放大 + 主色描边。顺序仍按主题分别存（[KeyboardPrefs.toolbarOrderKey]），
 * 不影响其它主题。⊞ 菜单与收起键固定不动，不在本列表。</p>
 *
 * <p>拖动实现：列表条目高度固定（[CardHeight] + [CardGap]），手指位移超过半个步长就与
 * 相邻项交换，同时把累计位移减去一个步长，视觉上连续、不会跳。条目用 [key] 绑定 id，
 * 交换位置时 Composable 身份不变，手势不会被中断。</p>
 */
class ToolbarIconOrderActivity : ComponentActivity() {

    /** 当前编辑中的顺序。放在 Activity 上，onPause 时才能保存。 */
    private val ids = mutableStateListOf<String>()
    private var themeName: String = ""

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.VANILLA_ICE_CREAM) {
            enableEdgeToEdge()
        }
        themeName = Config.getTheme()
        ids.addAll(
            runCatching { ToolbarView.getToolbarVisibleOrderedIds() }
                .getOrNull().orEmpty()
        )
        setContent {
            TrimeMaterialTheme {
                ToolbarOrderScreen(
                    ids = ids,
                    onDone = {
                        save()
                        finish()
                    },
                )
            }
        }
    }

    override fun onPause() {
        super.onPause()
        save()
    }

    /** 保存当前顺序（列表为空时不动，避免误清空用户配置），并让正在显示的键盘立即重排。 */
    private fun save() {
        if (ids.isEmpty()) return
        KeyboardPrefs.setToolbarIconOrder(themeName, ids.toList())
        TrimeService.getInstance()?.rootInputView?.setTheme(themeName)
    }
}

/** 卡片高度与间距固定 —— 拖动换位靠它们算步长。 */
private val CardHeight = 68.dp
private val CardGap = 10.dp

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun ToolbarOrderScreen(
    ids: SnapshotStateList<String>,
    onDone: () -> Unit,
) {
    val context = LocalContext.current
    // 图标只解析一次（含主题 PNG / iconfont / Material 三级兜底）
    val icons = remember {
        runCatching { loadToolbarIcons(context) }
            .getOrDefault(emptyList())
            .associateBy { it.id }
    }
    val stepPx = with(LocalDensity.current) { (CardHeight + CardGap).toPx() }

    var draggingId by remember { mutableStateOf<String?>(null) }
    var dragOffset by remember { mutableStateOf(0f) }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text("工具栏图标排序") },
                navigationIcon = {
                    IconButton(onClick = onDone) {
                        Icon(Icons.AutoMirrored.Outlined.ArrowBack, contentDescription = "返回")
                    }
                },
                actions = {
                    TextButton(onClick = onDone) { Text("完成") }
                },
            )
        },
    ) { padding ->
        if (ids.isEmpty()) {
            Box(
                Modifier
                    .fillMaxSize()
                    .padding(padding),
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    "当前主题没有可排序的图标",
                    fontSize = 14.sp,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        } else {
            Column(
                Modifier
                    .fillMaxSize()
                    .padding(padding)
                    .verticalScroll(rememberScrollState())
                    .padding(horizontal = 16.dp, vertical = 12.dp),
                verticalArrangement = Arrangement.spacedBy(CardGap),
            ) {
                ids.forEach { id ->
                    // ★ key(id) 必须加：交换位置时保持 Composable 身份，否则 pointerInput
                    //   会因 key 变化被重启，长按拖到一半就断。
                    key(id) {
                        val dragging = draggingId == id
                        OrderCard(
                            data = icons[id] ?: placeholderIcon(id),
                            dragging = dragging,
                            modifier = Modifier
                                .fillMaxWidth()
                                .zIndex(if (dragging) 1f else 0f)
                                .graphicsLayer {
                                    if (dragging) {
                                        translationY = dragOffset
                                        scaleX = 1.03f
                                        scaleY = 1.03f
                                    }
                                }
                                .pointerInput(id) {
                                    detectDragGesturesAfterLongPress(
                                        onDragStart = {
                                            draggingId = id
                                            dragOffset = 0f
                                        },
                                        onDrag = { change, amount ->
                                            change.consume()
                                            dragOffset += amount.y
                                            val from = ids.indexOf(id)
                                            if (from >= 0) {
                                                val shift = (dragOffset / stepPx).roundToInt()
                                                val to = (from + shift).coerceIn(0, ids.lastIndex)
                                                if (to != from) {
                                                    ids.removeAt(from)
                                                    ids.add(to, id)
                                                    // 位置已经跳了一步，位移要扣掉，视觉上才连续
                                                    dragOffset -= (to - from) * stepPx
                                                }
                                            }
                                        },
                                        onDragEnd = {
                                            draggingId = null
                                            dragOffset = 0f
                                        },
                                        onDragCancel = {
                                            draggingId = null
                                            dragOffset = 0f
                                        },
                                    )
                                },
                        )
                    }
                }
            }
        }
    }
}

/** 一张可拖动的图标卡片：圆角底 + 图标瓦片 + 名称 + 拖拽手柄。 */
@Composable
private fun OrderCard(
    data: ToolbarIconData,
    dragging: Boolean,
    modifier: Modifier = Modifier,
) {
    val shape = RoundedCornerShape(16.dp)
    val iconColor = MaterialTheme.colorScheme.onSurface
    Row(
        modifier
            .height(CardHeight)
            .clip(shape)
            .background(
                if (dragging) MaterialTheme.colorScheme.surfaceContainerHigh
                else MaterialTheme.colorScheme.surfaceContainerLow
            )
            .then(
                if (dragging) {
                    Modifier.border(1.5.dp, MaterialTheme.colorScheme.primary, shape)
                } else {
                    Modifier.border(
                        1.dp,
                        MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f),
                        shape,
                    )
                }
            )
            .padding(horizontal = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        // 图标瓦片：和设置页的图标卡片同一套观感（浅底 + 深色图标）
        Box(
            Modifier
                .size(40.dp)
                .clip(RoundedCornerShape(12.dp))
                .background(MaterialTheme.colorScheme.surfaceContainerHigh),
            contentAlignment = Alignment.Center,
        ) {
            OrderIcon(data, iconColor)
        }
        Spacer(Modifier.width(14.dp))
        Text(
            data.name,
            fontSize = 15.sp,
            fontWeight = FontWeight.Medium,
            color = MaterialTheme.colorScheme.onSurface,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f),
        )
        Icon(
            Icons.Outlined.DragIndicator,
            contentDescription = null,
            tint = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.size(22.dp),
        )
    }
}

/** 三级图标渲染：主题 PNG → iconfont 字形 → 内置 Material 图标。 */
@Composable
private fun OrderIcon(data: ToolbarIconData, tint: Color) {
    when {
        data.bitmap != null -> Image(
            bitmap = data.bitmap,
            contentDescription = data.name,
            modifier = Modifier.size(24.dp),
            contentScale = ContentScale.Fit,
            colorFilter = ColorFilter.tint(tint, BlendMode.SrcIn),
        )

        data.glyph != null -> Text(
            text = data.glyph,
            color = tint,
            fontSize = 20.sp,
            lineHeight = 20.sp,
            fontFamily = data.typeface?.let { FontFamily(it) } ?: FontFamily.Default,
            maxLines = 1,
        )

        else -> Icon(
            imageVector = data.fallback,
            contentDescription = data.name,
            tint = tint,
            modifier = Modifier.size(24.dp),
        )
    }
}
