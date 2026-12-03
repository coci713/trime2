/*
 * SPDX-FileCopyrightText: 2015 - 2026 Rime community
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package com.osfans.trime

import android.content.SharedPreferences
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.ArrowBack
import androidx.compose.material.icons.outlined.ArrowUpward
import androidx.compose.material.icons.outlined.ChevronRight
import androidx.compose.material.icons.outlined.Gesture
import androidx.compose.material.icons.outlined.GraphicEq
import androidx.compose.material.icons.outlined.Keyboard
import androidx.compose.material.icons.outlined.KeyboardAlt
import androidx.compose.material.icons.outlined.Lightbulb
import androidx.compose.material.icons.outlined.ScreenRotation
import androidx.compose.material.icons.outlined.SmartToy
import androidx.compose.material.icons.outlined.Sms
import androidx.compose.material.icons.outlined.Sync
import androidx.compose.material.icons.outlined.ViewHeadline
import androidx.compose.material.icons.outlined.VolumeUp
import androidx.compose.material.icons.outlined.VolumeOff
import androidx.compose.material.icons.outlined.Notifications
import androidx.compose.material.icons.outlined.Vibration
import androidx.compose.material.icons.outlined.DoNotDisturb
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Slider
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.osfans.trime.candidate.ToolbarView
import com.osfans.trime.util.Function
import kotlinx.coroutines.delay
import androidx.compose.foundation.layout.heightIn
import com.osfans.trime.dialog.KeyboardDialog
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * ★ 2026-11-03：「虚拟键盘」设置页 —— 100% Jetpack Compose（参照 Xime 形态）。
 *
 * <p>把原 {@code KeyboardPrefFragment}（androidx.preference）整页迁成 Compose。数据层不换：
 * 读写仍走 {@link Function#getPref} 的默认 SharedPreferences、键名与原 {@code keyboard_prefs.xml}
 * 完全一致（`KeyboardPrefs.KEY_*`），因此用户已有配置全部保留、即时生效。</p>
 *
 * <p>版式：10 个分类各自成一张<b>分组卡片</b>（圆角 + 图标标题），组内行直接堆叠、行间以淡
 * 分隔线隔开，组与组之间留 12dp 呼吸；顶部一张 hero 卡片显示当前主题，明确「改动即时生效」。
 * 不再是一条条平铺到底 —— 那在 40+ 条目下会显得杂乱难扫视。</p>
 *
 * <p>原 Fragment 里的动态逻辑（跟随主题滑杆 / 反馈三态摘要 / 工具栏图标按主题 / 剪贴板同步 /
 * 短信验证码授权 / 改键后重建输入视图）全部按原样移植。</p>
 *
 * <p>偏好订阅用的 {@code LocalPrefTick} / {@code subscribePrefs()} 放在 {@link PrefTick} 里
 * （{@link ToolbarIconPicker} 也要用）；工具栏图标网格拆在 {@link ToolbarIconPicker}。</p>
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun KeyboardPrefPage(onBack: () -> Unit) {
    val context = LocalContext.current
    val prefs = remember { Function.getPref(context) }
    var refresh by remember { mutableIntStateOf(0) }

    // ★ 2026-11-24：低频组做成二级子页，缩短主页列表。
    //   null=主页，"feedback"=按键反馈，"keys"=键盘行为设置（Shift 行为 + 物理键盘快捷键）。
    var subPage by remember { mutableStateOf<String?>(null) }
    BackHandler(enabled = subPage != null) { subPage = null }

    // 任何偏好变化 → 广播 tick，所有订阅行重读（与 PreferenceFragment 的 summary 更新等价）
    DisposableEffect(Unit) {
        val listener = SharedPreferences.OnSharedPreferenceChangeListener { _, _ -> refresh++ }
        prefs.registerOnSharedPreferenceChangeListener(listener)
        onDispose { prefs.unregisterOnSharedPreferenceChangeListener(listener) }
    }

    // 改键后重建输入视图（原 Fragment.onSharedPreferenceChanged）
    fun onPref(key: String?) {
        val recreate = key != null && (
            KeyboardPrefs.RECREATE_KEYS.contains(key) ||
                key.startsWith(KeyboardPrefs.TOOLBAR_ICONS_PREFIX)
            )
        if (recreate) {
            val svc = TrimeService.getInstance()
            if (svc != null && svc.getRootInputView() != null) {
                svc.getRootInputView().setTheme(Config.getTheme())
            }
        }
    }

    // 旧布尔开关迁移（必须在读取反馈模式之前）
    remember { KeyboardPrefs.migrateFeedbackModes() }

    CompositionLocalProvider(LocalPrefTick provides refresh) {
        Scaffold(
            topBar = {
                TopAppBar(
                    title = {
                        Text(
                            when (subPage) {
                                "feedback" -> "按键反馈"
                                "keys" -> "键盘行为设置"
                                else -> "虚拟键盘"
                            }
                        )
                    },
                    navigationIcon = {
                        IconButton(onClick = { if (subPage != null) subPage = null else onBack() }) {
                            Icon(Icons.AutoMirrored.Outlined.ArrowBack, contentDescription = "返回")
                        }
                    },
                )
            },
        ) { padding ->
          if (subPage == null) {
            LazyColumn(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(padding),
                contentPadding = androidx.compose.foundation.layout.PaddingValues(
                    start = 12.dp, end = 12.dp, top = 8.dp, bottom = 24.dp,
                ),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                // ────────── 顶部 hero：当前主题 ──────────
                item { HeroCard(theme = Config.getTheme()) }

                // ────────── 默认键盘（原首页独立入口，并入本页）──────────
                item {
                    PrefGroupCard("默认键盘", Icons.Outlined.Keyboard) {
                        DefaultKeyboardRow()
                    }
                }

                // ────────── 按键反馈（二级子页）──────────
                item {
                    SubPageEntry("按键反馈", Icons.Outlined.GraphicEq) { subPage = "feedback" }
                }

                // ────────── 手势与延时 ──────────
                item {
                    PrefGroupCard("手势与延时", Icons.Outlined.Gesture) {
                        subscribePrefs()  // 让 follow/followRep 随开关切换响应式更新
                        val follow = prefs.getBoolean(KeyboardPrefs.FOLLOW_LONG_PRESS_TIMEOUT, true)
                        val themeVal = KeyboardPrefs.themeLongClickTime()
                        PrefSwitchRow(
                            title = "长按延时跟随主题",
                            key = KeyboardPrefs.FOLLOW_LONG_PRESS_TIMEOUT,
                            def = true,
                            prefs = prefs,
                            onPref = { key ->
                                // 关掉跟随 → 把滑杆起点同步成主题值
                                if (key == KeyboardPrefs.FOLLOW_LONG_PRESS_TIMEOUT &&
                                    !prefs.getBoolean(key, true)
                                ) {
                                    prefs.edit().putInt(KeyboardPrefs.KEY_LONG_PRESS_TIMEOUT, themeVal).apply()
                                }
                                onPref(key)
                            },
                        )
                        // 只有「跟随主题」关闭时才显示滑杆
                        if (!follow) {
                            DividerLine()
                            PrefSliderRow(
                                title = "长按触发延时（毫秒）",
                                key = KeyboardPrefs.KEY_LONG_PRESS_TIMEOUT,
                                min = 100, max = 1000, def = themeVal,
                                valueText = { v -> "$v ms" },
                                prefs = prefs,
                                onPref = ::onPref,
                            )
                        }
                        DividerLine()
                        val followRep = prefs.getBoolean(KeyboardPrefs.FOLLOW_REPEAT_INTERVAL, true)
                        val themeRep = KeyboardPrefs.themeRepeatInterval()
                        PrefSwitchRow(
                            title = "重复间隔跟随主题",
                            key = KeyboardPrefs.FOLLOW_REPEAT_INTERVAL,
                            def = true,
                            prefs = prefs,
                            onPref = { key ->
                                if (key == KeyboardPrefs.FOLLOW_REPEAT_INTERVAL &&
                                    !prefs.getBoolean(key, true)
                                ) {
                                    prefs.edit().putInt(KeyboardPrefs.KEY_REPEAT_INTERVAL, themeRep).apply()
                                }
                                onPref(key)
                            },
                        )
                        // 只有「跟随主题」关闭时才显示滑杆
                        if (!followRep) {
                            DividerLine()
                            PrefSliderRow(
                                title = "重复按键间隔（毫秒）",
                                key = KeyboardPrefs.KEY_REPEAT_INTERVAL,
                                min = 30, max = 500, def = themeRep,
                                valueText = { v -> "$v ms" },
                                prefs = prefs,
                                onPref = ::onPref,
                            )
                        }
                        DividerLine()
                        PrefSliderRow(
                            title = "滑动手势触发距离（dp）",
                            key = KeyboardPrefs.KEY_SWIPE_TRAVEL,
                            min = 0, max = 60, def = -1,
                            valueText = { v -> if (v <= 0) "跟随默认（12dp）" else "$v dp" },
                            prefs = prefs,
                            onPref = ::onPref,
                        )
                    }
                }

                // ────────── 横屏键盘 ──────────
                item {
                    PrefGroupCard("横屏键盘", Icons.Outlined.ScreenRotation) {
                        PrefChoiceRow(
                            title = "横屏模式",
                            key = KeyboardPrefs.LANDSCAPE_MODE,
                            def = "1",
                            entries = arrayOf("Never", "Only in landscape mode", "Auto (In wide screen or landscape mode)", "Always"),
                            values = arrayOf("0", "1", "2", "3"),
                            prefs = prefs,
                            onPref = ::onPref,
                        )
                        DividerLine()
                        PrefSliderRow(
                            title = "自动分割键盘比例",
                            key = KeyboardPrefs.SPLIT_SPACE_PERCENT,
                            min = 0, max = 300, def = 100,
                            valueText = { v -> "中缝宽度 ${v}dp（0=不分体）" },
                            prefs = prefs,
                            onPref = ::onPref,
                        )
                    }
                }

                // ────────── 工具栏 ──────────
                item {
                    subscribePrefs()
                    val theme = Config.getTheme()
                    // ★ 按 theme 记忆：冷启动直接进设置页时主题可能还没加载完，
                    //   只 remember{} 一次会把空列表永久缓存下来（永远显示「读不到」）。
                    // ★ 图标清单 = 「直接解析 toolbar.keys」∪「ToolbarView 的 id 清单」：
                    //   两者都可能只拿到一部分（ToolbarView 那路在真机上曾只返回 4 个），
                    //   取并集才能保证弹窗里 8 个格子一个不少。
                    val toolbarIcons = remember(theme) {
                        val loaded = loadToolbarIcons(context)
                        val fromTheme = runCatching { ToolbarView.getToolbarIconIds() }
                            .getOrNull().orEmpty()
                        if (loaded.isEmpty()) {
                            fromTheme.map { placeholderIcon(it) }
                        } else {
                            val seen = loaded.mapTo(HashSet()) { it.id }
                            loaded + fromTheme.filter { it !in seen }.map { placeholderIcon(it) }
                        }
                    }
                    PrefGroupCard("顶部工具栏", Icons.Outlined.ViewHeadline) {
                        if (toolbarIcons.isEmpty()) {
                            PrefInfoRow(
                                "工具栏",
                                "暂时读不到主题工具栏（请先弹一次键盘，再进这里）",
                            )
                        } else {
                            ToolbarIconsPref(
                                title = "工具栏",
                                theme = theme,
                                icons = toolbarIcons,
                                prefs = prefs,
                                onPref = ::onPref,
                            )
                        }
                        DividerLine()
                        PrefActionRow(
                            title = "工具栏图标排序",
                            onClick = {
                                runCatching {
                                    context.startActivity(
                                        android.content.Intent(context, ToolbarIconOrderActivity::class.java)
                                    )
                                }.onFailure {
                                    android.widget.Toast.makeText(context, "无法打开排序页：$it", android.widget.Toast.LENGTH_SHORT).show()
                                }
                            },
                        )
                    }
                }

                // ────────── 键盘行为设置（二级子页，含 Shift + 物理快捷键）──────────
                item {
                    SubPageEntry("键盘行为设置", Icons.Outlined.Keyboard) { subPage = "keys" }
                }

                // ────────── 词组提醒 ──────────
                item {
                    PrefGroupCard("词组提醒", Icons.Outlined.Lightbulb) {
                        PrefSwitchRow(
                            "上屏字可成词时提醒",
                            null,
                            "dict_hint", true, prefs, ::onPref,
                        )
                        DividerLine()
                        PrefSwitchRow(
                            "提示里显示词的编码",
                            null,
                            "dict_hint_code", false, prefs, ::onPref,
                        )
                    }
                }

                // ────────── 短信验证码 ──────────
                item {
                    PrefGroupCard("短信验证码", Icons.Outlined.Sms) {
                        PrefSwitchRow(
                            "验证码一键填入",
                            null,
                            KeyboardPrefs.SMS_CODE_FILL, true, prefs, ::onPref,
                        )
                        DividerLine()
                        PrefActionRow(
                            "授权读取短信",
                            null,
                            onClick = {
                                runCatching {
                                    context.startActivity(android.content.Intent(context, SmsPermissionActivity::class.java))
                                }.onFailure {
                                    android.widget.Toast.makeText(context, "无法打开权限页：$it", android.widget.Toast.LENGTH_SHORT).show()
                                }
                            },
                        )
                        DividerLine()
                        PrefActionRow(
                            "通知使用权（vivo 等机型必开）",
                            null,
                            onClick = {
                                runCatching {
                                    context.startActivity(
                                        android.content.Intent(android.provider.Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS)
                                    )
                                }.onFailure {
                                    android.widget.Toast.makeText(context, "无法打开通知使用权页面：$it", android.widget.Toast.LENGTH_SHORT).show()
                                }
                            },
                        )
                    }
                }

                // ────────── AI 接口 ──────────
                item {
                    subscribePrefs()
                    val aiCustom = prefs.getBoolean("ai_custom_enabled", false)
                    PrefGroupCard("AI 接口", Icons.Outlined.SmartToy) {
                        PrefSwitchRow(
                            title = "接口自定义",
                            key = "ai_custom_enabled",
                            def = false,
                            prefs = prefs,
                            onPref = ::onPref,
                        )
                        // 开关关闭 → 下面字段全部不显示
                        if (aiCustom) {
                            DividerLine()
                            PrefTextRow("API 地址", "ai_base_url", "", null, prefs, ::onPref)
                            DividerLine()
                            PrefTextRow("模型名称", "ai_model", "", null, prefs, ::onPref)
                            DividerLine()
                            PrefTextRow("鉴权 Key", "ai_key", "", null, prefs, ::onPref)
                            DividerLine()
                            PrefTextRow("系统提示词", "ai_system_prompt", "", null, prefs, ::onPref)
                            DividerLine()
                            PrefTextRow("扩展参数", "ai_extra_params", "", null, prefs, ::onPref)
                        }
                    }
                }

                // ────────── 剪贴板同步 ──────────
                item {
                    PrefGroupCard("剪贴板同步", Icons.Outlined.Sync) {
                        ClipSyncStatusRow()
                        DividerLine()
                        PrefSwitchRow(
                            "启用剪贴板同步",
                            null,
                            KeyboardPrefs.CLIP_SYNC_ENABLED, false, prefs, ::onPref,
                        )
                        DividerLine()
                        PrefTextRow("服务器地址", KeyboardPrefs.CLIP_SYNC_URL, "", null, prefs, ::onPref)
                        DividerLine()
                        PrefTextRow("用户名", KeyboardPrefs.CLIP_SYNC_USER, "", null, prefs, ::onPref)
                        DividerLine()
                        PrefTextRow("密码", KeyboardPrefs.CLIP_SYNC_PASSWORD, "", null, prefs, ::onPref, password = true)
                    }
                }


                item { Spacer(Modifier.height(4.dp)) }
            }
          } else {
            // ══════════ 二级子页：Shift 行为 / 物理键盘快捷键 ══════════
            subscribePrefs()
            LazyColumn(
                modifier = Modifier.fillMaxSize().padding(padding),
                contentPadding = androidx.compose.foundation.layout.PaddingValues(
                    start = 12.dp, end = 12.dp, top = 8.dp, bottom = 24.dp,
                ),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                when (subPage) {
                    "feedback" -> {
                        item {
                            Text("按键声音", fontSize = 15.sp, fontWeight = FontWeight.SemiBold,
                                color = MaterialTheme.colorScheme.primary,
                                modifier = Modifier.padding(start = 6.dp, top = 4.dp, bottom = 2.dp))
                        }
                        item {
                            // ★ 2026-11-27：必须在 item 的 Composable 作用域内订阅 + 读取。
                            //   原来在 LazyColumn content(DSL) 层读取后当参数传入，LazyColumn
                            //   懒加载判定 item 未变 → 点击后不重组，高亮要退出重进才变。
                            subscribePrefs()
                            val soundMode = prefs.getString(KeyboardPrefs.SOUND_MODE, KeyboardPrefs.FB_FOLLOW)
                            Card(
                                shape = RoundedCornerShape(14.dp),
                                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerLow),
                            ) {
                                Text("换一种按键声音，选好立即生效", fontSize = 12.sp,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    modifier = Modifier.padding(start = 16.dp, top = 14.dp))
                                ChoiceCards(
                                    items = listOf(
                                        Triple(Icons.Outlined.Notifications, "跟随主题", KeyboardPrefs.FB_FOLLOW),
                                        Triple(Icons.Outlined.VolumeUp, "总是出声", KeyboardPrefs.FB_ALWAYS),
                                        Triple(Icons.Outlined.VolumeOff, "关闭声音", KeyboardPrefs.FB_NEVER),
                                    ),
                                    current = soundMode ?: KeyboardPrefs.FB_FOLLOW,
                                    onSelect = { prefs.edit().putString(KeyboardPrefs.SOUND_MODE, it).apply(); onPref(KeyboardPrefs.SOUND_MODE) },
                                )
                                if (soundMode != KeyboardPrefs.FB_NEVER) {
                                    DividerLine()
                                    PrefSliderRow(
                                        title = "音量大小",
                                        key = KeyboardPrefs.KEY_SOUND_VOLUME,
                                        min = 0, max = 100, def = -1,
                                        valueText = { v -> if (v <= 0) "系统默认" else "$v%" },
                                        prefs = prefs,
                                        onPref = ::onPref,
                                    )
                                }
                            }
                        }
                        item {
                            Text("振动反馈", fontSize = 15.sp, fontWeight = FontWeight.SemiBold,
                                color = MaterialTheme.colorScheme.primary,
                                modifier = Modifier.padding(start = 6.dp, top = 8.dp, bottom = 2.dp))
                        }
                        item {
                            subscribePrefs()
                            val vibrateMode = prefs.getString(KeyboardPrefs.VIBRATE_MODE, KeyboardPrefs.FB_FOLLOW)
                            Card(
                                shape = RoundedCornerShape(14.dp),
                                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerLow),
                            ) {
                                Text("触觉反馈模式", fontSize = 12.sp,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    modifier = Modifier.padding(start = 16.dp, top = 14.dp))
                                ChoiceCards(
                                    items = listOf(
                                        Triple(Icons.Outlined.Notifications, "跟随主题", KeyboardPrefs.FB_FOLLOW),
                                        Triple(Icons.Outlined.Vibration, "启用", KeyboardPrefs.FB_ALWAYS),
                                        Triple(Icons.Outlined.DoNotDisturb, "关闭", KeyboardPrefs.FB_NEVER),
                                    ),
                                    current = vibrateMode ?: KeyboardPrefs.FB_FOLLOW,
                                    onSelect = { prefs.edit().putString(KeyboardPrefs.VIBRATE_MODE, it).apply(); onPref(KeyboardPrefs.VIBRATE_MODE) },
                                )
                                if (vibrateMode != KeyboardPrefs.FB_NEVER) {
                                    DividerLine()
                                    PrefSwitchRow(
                                        title = "长按重复时振动",
                                        key = KeyboardPrefs.VIBRATE_ON_KEY_REPEAT,
                                        def = false,
                                        prefs = prefs,
                                        onPref = ::onPref,
                                    )
                                }
                            }
                        }
                    }
                    "keys" -> {
                        item {
                            PrefGroupCard("Shift 行为", Icons.Outlined.ArrowUpward) {
                                PrefSwitchRow("点空格时忽略 Shift 状态", null, KeyboardPrefs.HOOK_SHIFT_SPACE, false, prefs, ::onPref)
                                DividerLine()
                                PrefSwitchRow("点 0-9 时忽略 Shift 状态", null, KeyboardPrefs.HOOK_SHIFT_NUM, false, prefs, ::onPref)
                                DividerLine()
                                PrefSwitchRow("点符号键时忽略 Shift 状态", null, KeyboardPrefs.HOOK_SHIFT_SYMBOL, false, prefs, ::onPref)
                                DividerLine()
                                PrefSwitchRow("点方向键时保持 Shift 锁定", null, KeyboardPrefs.HOOK_SHIFT_ARROW, true, prefs, ::onPref)
                                DividerLine()
                                PrefSwitchRow("双击 Shift 锁定大写", null, KeyboardPrefs.HOOK_SHIFT_LOCK, false, prefs, ::onPref)
                            }
                        }
                        item {
                            PrefGroupCard("物理键盘快捷键", Icons.Outlined.Keyboard) {
                                PrefSwitchRow("拦截 Ctrl+A（全选）", null, KeyboardPrefs.HOOK_CTRL_A, true, prefs, ::onPref)
                                DividerLine()
                                PrefSwitchRow("拦截 Ctrl+C / X / V（复制/剪切/粘贴）", null, KeyboardPrefs.HOOK_CTRL_CV, true, prefs, ::onPref)
                                DividerLine()
                                PrefSwitchRow("拦截 Ctrl+Z / Y（撤销/重做）", null, KeyboardPrefs.HOOK_CTRL_ZY, true, prefs, ::onPref)
                            }
                        }
                    }
                }
            }
          }
        }
    }
}

// ═══════════════════════════ 布局组件 ═══════════════════════════

/** 顶部 hero：当前主题 + 「即时生效」说明。 */
@Composable
private fun HeroCard(theme: String) {
    Card(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(16.dp),
        colors = CardDefaults.cardColors(
            containerColor = MaterialTheme.colorScheme.primaryContainer,
        ),
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 16.dp, vertical = 14.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Box(
                modifier = Modifier
                    .size(42.dp)
                    .clip(RoundedCornerShape(12.dp))
                    .background(MaterialTheme.colorScheme.primary),
                contentAlignment = Alignment.Center,
            ) {
                Icon(
                    Icons.Outlined.KeyboardAlt,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.onPrimary,
                    modifier = Modifier.size(24.dp),
                )
            }
            Spacer(Modifier.width(12.dp))
            Text(
                theme,
                fontSize = 17.sp,
                fontWeight = FontWeight.SemiBold,
                color = MaterialTheme.colorScheme.onPrimaryContainer,
            )
        }
    }
}

/** 分组卡片：图标 + 标题 + 摘要，组内内容逐行堆叠。 */
@Composable
private fun PrefGroupCard(
    title: String,
    icon: ImageVector,
    content: @Composable ColumnScope.() -> Unit,
) {
    Card(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(14.dp),
        colors = CardDefaults.cardColors(
            containerColor = MaterialTheme.colorScheme.surfaceContainerLow,
        ),
    ) {
        Column(Modifier.padding(vertical = 4.dp)) {
            Row(
                modifier = Modifier.padding(horizontal = 16.dp, vertical = 10.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Icon(
                    icon,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.size(20.dp),
                )
                Spacer(Modifier.width(10.dp))
                Text(title, fontSize = 15.sp, fontWeight = FontWeight.SemiBold, color = MaterialTheme.colorScheme.onSurface)
            }
            content()
            Spacer(Modifier.height(4.dp))
        }
    }
}

/** 二级子页入口行：图标 + 标题 + 右箭头，整行可点。 */
@Composable
private fun SubPageEntry(title: String, icon: androidx.compose.ui.graphics.vector.ImageVector, onClick: () -> Unit) {
    Card(
        modifier = Modifier.fillMaxWidth().clickable(onClick = onClick),
        shape = RoundedCornerShape(14.dp),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerLow),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 14.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Icon(icon, contentDescription = null, tint = MaterialTheme.colorScheme.primary, modifier = Modifier.size(20.dp))
            Spacer(Modifier.width(10.dp))
            Text(title, fontSize = 15.sp, fontWeight = FontWeight.SemiBold, color = MaterialTheme.colorScheme.onSurface, modifier = Modifier.weight(1f))
            Icon(Icons.Outlined.ChevronRight, contentDescription = null, tint = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}

/**
 * 大卡片三选一（照截图的按键音色样式）：三张等宽卡片横排，每张一个图标 + 文字，
 * 选中的用主色描边 + 主色淡底 + 主色文字。点一下即选中并写回偏好。
 */
@Composable
private fun ChoiceCards(
    items: List<Triple<androidx.compose.ui.graphics.vector.ImageVector, String, String>>,
    current: String,
    onSelect: (String) -> Unit,
) {
    Row(
        modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 8.dp),
        horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        items.forEach { (icon, label, value) ->
            val selected = current == value
            Card(
                modifier = Modifier
                    .weight(1f)
                    .clickable { onSelect(value) },
                shape = RoundedCornerShape(14.dp),
                colors = CardDefaults.cardColors(
                    containerColor = if (selected) MaterialTheme.colorScheme.primaryContainer
                    else MaterialTheme.colorScheme.surfaceContainerLow,
                ),
                border = androidx.compose.foundation.BorderStroke(
                    width = if (selected) 2.dp else 1.dp,
                    color = if (selected) MaterialTheme.colorScheme.primary
                    else MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f),
                ),
            ) {
                Column(
                    modifier = Modifier.fillMaxWidth().padding(vertical = 18.dp, horizontal = 6.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                ) {
                    Icon(
                        icon,
                        contentDescription = null,
                        tint = if (selected) MaterialTheme.colorScheme.primary
                        else MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.size(26.dp),
                    )
                    Spacer(Modifier.height(10.dp))
                    Text(
                        label,
                        fontSize = 13.sp,
                        fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal,
                        color = if (selected) MaterialTheme.colorScheme.primary
                        else MaterialTheme.colorScheme.onSurface,
                    )
                }
            }
        }
    }
}

/** 组内淡分隔线（缩进 16dp）。 */
@Composable
private fun DividerLine() {
    HorizontalDivider(
        modifier = Modifier.padding(horizontal = 16.dp),
        thickness = 0.6.dp,
        color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.6f),
    )
}

// ═══════════════════════════ 通用行组件 ═══════════════════════════

@Composable
private fun PrefRowTitle(title: String, summary: String?, modifier: Modifier = Modifier) {
    Column(modifier) {
        Text(title, fontSize = 15.sp, color = MaterialTheme.colorScheme.onSurface)
        if (!summary.isNullOrEmpty()) {
            Text(
                summary,
                fontSize = 12.sp,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(top = 2.dp),
            )
        }
    }
}

@Composable
private fun PrefSwitchRow(
    title: String,
    summary: String? = null,
    key: String,
    def: Boolean,
    prefs: SharedPreferences,
    onPref: (String?) -> Unit,
) {
    subscribePrefs()
    val value = prefs.getBoolean(key, def)
    // ★ 结构：标题+开关在同一行内垂直居中（开关贴着标题那一行），
    //    说明文字放到这一行下方，不再把开关挤到行中间。
    Column(
        Modifier
            .fillMaxWidth()
            .clickable { prefs.edit().putBoolean(key, !value).apply(); onPref(key) }
            .padding(horizontal = 16.dp),
    ) {
        Row(
            Modifier
                .fillMaxWidth()
                .padding(vertical = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            // 标题占满剩余宽度：长标题也不会把右侧 Switch 挤小/挤出屏幕
            Text(title, fontSize = 15.sp, color = MaterialTheme.colorScheme.onSurface, modifier = Modifier.weight(1f))
            Spacer(Modifier.width(8.dp))
            Switch(
                checked = value,
                onCheckedChange = {
                    prefs.edit().putBoolean(key, it).apply(); onPref(key)
                },
                modifier = Modifier.width(52.dp),
            )
        }
        if (!summary.isNullOrEmpty()) {
            Text(
                summary,
                fontSize = 12.sp,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(top = 2.dp, bottom = 12.dp),
            )
        }
    }
}

@Composable
private fun PrefSliderRow(
    title: String,
    key: String,
    min: Int,
    max: Int,
    def: Int,
    valueText: (Int) -> String,
    prefs: SharedPreferences,
    onPref: (String?) -> Unit,
    enabled: Boolean = true,
) {
    subscribePrefs()
    val raw = prefs.getInt(key, def)
    val value = raw.coerceIn(min, max)
    Column(
        Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 8.dp),
    ) {
        Row(
            Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            // ★ 标题占满剩余宽度，右侧数值固定不被挤压
            Text(title, fontSize = 15.sp, color = MaterialTheme.colorScheme.onSurface, modifier = Modifier.weight(1f))
            Text(
                valueText(raw),
                fontSize = 12.sp,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                textAlign = TextAlign.End,
                maxLines = 1,
                modifier = Modifier.padding(start = 8.dp),
            )
        }
        Slider(
            value = value.toFloat(),
            onValueChange = { v ->
                prefs.edit().putInt(key, v.toInt()).apply(); onPref(key)
            },
            valueRange = min.toFloat()..max.toFloat(),
            enabled = enabled,
            modifier = Modifier.padding(top = 4.dp),
        )
    }
}

@Composable
private fun PrefChoiceRow(
    title: String,
    key: String,
    def: String,
    entries: Array<String>,
    values: Array<String>,
    prefs: SharedPreferences,
    onPref: (String?) -> Unit,
) {
    subscribePrefs()
    var show by remember { mutableStateOf(false) }
    val current = prefs.getString(key, def) ?: def
    val currentLabel = entries.getOrElse(values.indexOf(current)) { current }
    Row(
        Modifier
            .fillMaxWidth()
            .clickable { show = true }
            .padding(horizontal = 16.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween,
    ) {
        Column(Modifier.weight(1f)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(title, fontSize = 15.sp, color = MaterialTheme.colorScheme.onSurface)
                Spacer(Modifier.width(6.dp))
                Text(
                    currentLabel,
                    fontSize = 12.sp,
                    color = MaterialTheme.colorScheme.primary,
                )
            }
        }
        Icon(Icons.Outlined.ChevronRight, contentDescription = null, tint = MaterialTheme.colorScheme.onSurfaceVariant)
    }
    if (show) {
        AlertDialog(
            onDismissRequest = { show = false },
            title = { Text(title) },
            text = {
                Column(Modifier.verticalScroll(rememberScrollState())) {
                    entries.indices.forEach { i ->
                        Row(
                            Modifier
                                .fillMaxWidth()
                                .clickable {
                                    prefs.edit().putString(key, values[i]).apply()
                                    show = false
                                    onPref(key)
                                }
                                .padding(vertical = 8.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            RadioButton(
                                selected = values[i] == current,
                                onClick = {
                                    prefs.edit().putString(key, values[i]).apply()
                                    show = false
                                    onPref(key)
                                },
                            )
                            Text(entries[i], fontSize = 14.sp)
                        }
                    }
                }
            },
            confirmButton = {
                TextButton(onClick = { show = false }) { Text("取消") }
            },
        )
    }
}

@Composable
private fun PrefTextRow(
    title: String,
    key: String,
    def: String,
    summary: String?,
    prefs: SharedPreferences,
    onPref: (String?) -> Unit,
    password: Boolean = false,
) {
    subscribePrefs()
    var show by remember { mutableStateOf(false) }
    var text by remember { mutableStateOf(prefs.getString(key, def) ?: def) }
    val current = prefs.getString(key, def) ?: def
    Row(
        Modifier
            .fillMaxWidth()
            .clickable { text = current; show = true }
            .padding(horizontal = 16.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween,
    ) {
        Column(Modifier.weight(1f)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(title, fontSize = 15.sp, color = MaterialTheme.colorScheme.onSurface)
                if (current.isNotEmpty()) {
                    Spacer(Modifier.width(6.dp))
                    Text(
                        if (password) "已设置（${current.length} 位）" else current,
                        fontSize = 12.sp,
                        color = MaterialTheme.colorScheme.primary,
                        maxLines = 1,
                    )
                }
            }
            if (!summary.isNullOrEmpty()) {
                Text(
                    summary,
                    fontSize = 12.sp,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(top = 2.dp),
                )
            }
        }
        Icon(Icons.Outlined.ChevronRight, contentDescription = null, tint = MaterialTheme.colorScheme.onSurfaceVariant)
    }
    if (show) {
        AlertDialog(
            onDismissRequest = { show = false },
            title = { Text(title) },
            text = {
                OutlinedTextField(
                    value = text,
                    onValueChange = { text = it },
                    singleLine = true,
                    visualTransformation = if (password) PasswordVisualTransformation() else androidx.compose.ui.text.input.VisualTransformation.None,
                    modifier = Modifier.fillMaxWidth(),
                )
            },
            confirmButton = {
                TextButton(onClick = {
                    prefs.edit().putString(key, text).apply()
                    show = false
                    onPref(key)
                }) { Text("保存") }
            },
            dismissButton = {
                TextButton(onClick = { show = false }) { Text("取消") }
            },
        )
    }
}

@Composable
private fun PrefActionRow(title: String, summary: String? = null, onClick: () -> Unit) {
    subscribePrefs()
    Row(
        Modifier
            .fillMaxWidth()
            .clickable { onClick() }
            .padding(horizontal = 16.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween,
    ) {
        PrefRowTitle(title, summary)
        Icon(Icons.Outlined.ChevronRight, contentDescription = null, tint = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

@Composable
private fun PrefInfoRow(title: String, summary: String) {
    subscribePrefs()
    Column(
        Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 12.dp),
    ) {
        Text(title, fontSize = 15.sp, color = MaterialTheme.colorScheme.onSurface)
        Text(
            summary,
            fontSize = 12.sp,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(top = 2.dp),
        )
    }
}

/**
 * 剪贴板同步状态：每秒刷新。
 *
 * <p>★ {@code tick} 必须在 Composable 作用域里被<b>读取</b>（这里是 remember(tick) 的 key）
 * 才会订阅重组；只在协程里 {@code tick++} 是「写」不触发重组，状态文字会一直停在首次的值。</p>
 */
@Composable
private fun ClipSyncStatusRow() {
    var tick by remember { mutableIntStateOf(0) }
    LaunchedEffect(Unit) {
        while (true) {
            delay(1000)
            tick++
        }
    }
    val status = remember(tick) { ClipSyncManager.getStatusText() }
    PrefInfoRow("同步状态", status)
}


/**
 * ★ 2026-11-04：默认键盘选择（原设置首页的「默认键盘」入口，按用户要求并入虚拟键盘页）。
 *
 * <p>点开弹出单选列表；选中即 {@link KeyboardDialog#apply(String)} 生效并关闭弹窗。</p>
 */
@Composable
private fun DefaultKeyboardRow() {
    var show by remember { mutableStateOf(false) }
    var items by remember { mutableStateOf<List<Pair<String, String>>?>(null) }
    var selected by remember { mutableStateOf("") }
    val current = items?.firstOrNull { it.first == selected }?.second
    PrefActionRow("默认键盘", current ?: "选择键盘布局") { show = true }
    if (show) {
        LaunchedEffect(Unit) {
            if (items == null) {
                items = withContext(Dispatchers.IO) {
                    runCatching { KeyboardDialog.loadItems().map { it.id to it.displayName } }
                        .getOrNull() ?: emptyList()
                }
                selected = runCatching { KeyboardDialog.getSelected() }.getOrDefault("")
            }
        }
        val list = items
        AlertDialog(
            onDismissRequest = { show = false },
            title = { Text("默认键盘") },
            text = {
                when {
                    list == null -> Box(
                        Modifier.fillMaxWidth().height(80.dp),
                        contentAlignment = Alignment.Center,
                    ) { Text("加载中…", fontSize = 14.sp) }
                    list.isEmpty() -> Text("读不到键盘列表（请先部署一次）", fontSize = 14.sp)
                    else -> Column(
                        Modifier
                            .heightIn(max = 360.dp)
                            .verticalScroll(rememberScrollState()),
                    ) {
                        list.forEach { (id, name) ->
                            Row(
                                Modifier
                                    .fillMaxWidth()
                                    .clickable {
                                        runCatching { KeyboardDialog.apply(id) }
                                        selected = id
                                        show = false
                                    }
                                    .padding(vertical = 4.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                RadioButton(
                                    selected = id == selected,
                                    onClick = {
                                        runCatching { KeyboardDialog.apply(id) }
                                        selected = id
                                        show = false
                                    },
                                )
                                Text(name, fontSize = 15.sp, modifier = Modifier.padding(start = 4.dp))
                            }
                        }
                    }
                }
            },
            confirmButton = {
                TextButton(onClick = { show = false }) { Text("关闭") }
            },
        )
    }
}
