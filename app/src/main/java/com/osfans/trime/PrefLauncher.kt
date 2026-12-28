/*
 * SPDX-FileCopyrightText: 2015 - 2026 Rime community
 * SPDX-License-Identifier: GPL-3.0-or-later
 */
package com.osfans.trime

import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.os.IBinder
import android.provider.Settings
import android.view.inputmethod.InputMethodManager
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.AutoFixHigh
import androidx.compose.material.icons.outlined.Backup
import androidx.compose.material.icons.outlined.BarChart
import androidx.compose.material.icons.outlined.Build
import androidx.compose.material.icons.outlined.Edit
import androidx.compose.material.icons.outlined.Keyboard
import androidx.compose.material.icons.outlined.KeyboardAlt
import androidx.compose.material.icons.outlined.Mic
import androidx.compose.material.icons.outlined.Palette
import androidx.compose.material.icons.outlined.Refresh
import androidx.compose.material.icons.outlined.Schedule
import androidx.compose.material.icons.outlined.SwapHoriz
import androidx.compose.material.icons.outlined.TextSnippet
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.androlua.LuaUtil
import com.osfans.trime.core.DataManager
import com.osfans.trime.dialog.DeployDialog
import com.osfans.trime.util.Function

/**
 * ★ 2026-11-04：设置首页改为「曦码（Xime）」式的分组菜单。
 *
 * <pre>
 *   输入法      启用输入法 / 选择输入法 / 输入测试框
 *   外观与交互  主题与定制 / 虚拟键盘（含默认键盘、按键效果、布局、工具栏） / 定时换主题
 *   方案与词库  输入方案（方案组 + 管理方案 + 输入方案 三合一页面）
 * </pre>
 *
 * <p>原来「方案组 / 管理方案 / 输入方案 / 默认键盘」四个同级入口全部收进二级页面：
 * 前三个合成 {@link SchemaPage}，默认键盘并入「虚拟键盘」页。</p>
 *
 * <p>保留 {@link #getToken()}（TrimeService 用来给弹窗绑定窗口 token）。</p>
 */
class PrefLauncher : ComponentActivity() {

    companion object {
        private var mToken: IBinder? = null

        @JvmStatic
        fun getToken(): IBinder? = mToken
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.VANILLA_ICE_CREAM) {
            enableEdgeToEdge()
        }
        DataManager.sync()
        setContent {
            TrimeMaterialTheme {
                SettingsApp(
                    onEnableIme = ::openImeSettings,
                    onPickIme = ::showImePicker,
                    onVirtualKeyboard = {
                        startActivity(Intent(this, KeyboardPrefActivity::class.java))
                    },
                    onDeploy = ::doDeploy,
                    onTool = { startActivity(Intent(this, ToolActivity::class.java)) },
                )
            }
        }
    }

    override fun onResume() {
        super.onResume()
        LuaUtil.checkStorage(this)
    }

    override fun onStart() {
        super.onStart()
        mToken = window.decorView.windowToken
    }

    override fun onStop() {
        mToken = null
        super.onStop()
    }

    /** 打开系统「输入法」设置页，让用户启用/停用输入法。 */
    private fun openImeSettings() {
        runCatching {
            startActivity(Intent(Settings.ACTION_INPUT_METHOD_SETTINGS))
        }.onFailure {
            Toast.makeText(this, "打不开系统输入法设置", Toast.LENGTH_SHORT).show()
        }
    }

    private fun showImePicker() {
        (getSystemService(INPUT_METHOD_SERVICE) as InputMethodManager).showInputMethodPicker()
    }

    private fun doDeploy() {
        if (TrimeService.getInstance() == null) {
            Toast.makeText(this, "请先启用输入法", Toast.LENGTH_SHORT).show()
            return
        }
        DeployDialog(this).show()
    }
}

/** 导航目的地。 */
private enum class Screen {
    Home, Theme, Schema, Backup, Stats, Speech
}

@Composable
private fun SettingsApp(
    onEnableIme: () -> Unit,
    onPickIme: () -> Unit,
    onVirtualKeyboard: () -> Unit,
    onDeploy: () -> Unit,
    onTool: () -> Unit,
) {
    // ★ 2026-11-09：子页导航 + 返回键    //   「主题与定制 / 输入方案」是同一个 Activity 内的 Compose 页面切换，原来没注册返回回调，
    //   按返回键/返回手势直接落到 Activity 上 ⇒ 整个设置被 finish（用户看到的就是「直接退出」）。
    //   这里统一接管：子页返回先回首页，首页才退出。
    //   状态用 ordinal 存（rememberSaveable）：旋转屏幕 / 切深浅色导致 Activity 重建后
    //   仍停在原来的子页，而不是被弹回首页。
    var screenOrdinal by rememberSaveable { mutableIntStateOf(Screen.Home.ordinal) }
    // ★ 2026-11-26：定时换主题改为 Compose 对话框，由 SettingsApp 自己控制显隐
    var showSchedule by rememberSaveable { mutableStateOf(false) }
    // getOrElse：万一将来枚举顺序变了、旧进程恢复了越界序号，也别崩，退回首页
    val screen = Screen.entries.getOrElse(screenOrdinal) { Screen.Home }

    BackHandler(enabled = screen != Screen.Home) {
        screenOrdinal = Screen.Home.ordinal
    }

    when (screen) {
        Screen.Home -> SettingsHomeScreen(
            onEnableIme = onEnableIme,
            onPickIme = onPickIme,
            onTheme = { screenOrdinal = Screen.Theme.ordinal },
            onVirtualKeyboard = onVirtualKeyboard,
            onSchedule = { showSchedule = true },
            onSchemaMenu = { screenOrdinal = Screen.Schema.ordinal },
            onBackup = { screenOrdinal = Screen.Backup.ordinal },
            onStats = { screenOrdinal = Screen.Stats.ordinal },
            onSpeech = { screenOrdinal = Screen.Speech.ordinal },
            onDeploy = onDeploy,
            onTool = onTool,
        )
        Screen.Theme -> ThemeCustomizeScreen(onBack = { screenOrdinal = Screen.Home.ordinal })
        Screen.Schema -> SchemaPage(onBack = { screenOrdinal = Screen.Home.ordinal })
        Screen.Backup -> BackupPage(onBack = { screenOrdinal = Screen.Home.ordinal })
        Screen.Stats -> TypingStatsPage(onBack = { screenOrdinal = Screen.Home.ordinal })
        Screen.Speech -> SpeechSettingsPage(onBack = { screenOrdinal = Screen.Home.ordinal })
    }

    if (showSchedule) {
        ThemeScheduleDialog(onDismiss = { showSchedule = false })
    }
}

// ══════════════════════════════════════════════════════════════════════════════
// 首页
// ══════════════════════════════════════════════════════════════════════════════

@Composable
private fun SettingsHomeScreen(
    onEnableIme: () -> Unit,
    onPickIme: () -> Unit,
    onTheme: () -> Unit,
    onVirtualKeyboard: () -> Unit,
    onSchedule: () -> Unit,
    onSchemaMenu: () -> Unit,
    onBackup: () -> Unit,
    onStats: () -> Unit,
    onSpeech: () -> Unit,
    onDeploy: () -> Unit,
    onTool: () -> Unit,
) {
    Scaffold { padding ->
        LazyColumn(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding)
                // Scaffold 没给顶栏时顶部的安全区不一定生效，这里显式避让状态栏，
                // 否则大标题会被状态栏切掉上半截。
                .statusBarsPadding(),
            contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = 4.dp, bottom = 28.dp),
        ) {
            item {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(vertical = 6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        "中文兔 输入法设置",
                        fontSize = 24.sp,
                        fontWeight = FontWeight.Bold,
                        color = MaterialTheme.colorScheme.onBackground,
                        modifier = Modifier.weight(1f),
                    )
                    IconButton(onClick = onDeploy) {
                        Icon(Icons.Outlined.Refresh, contentDescription = "部署")
                    }
                    IconButton(onClick = onTool) {
                        Icon(Icons.Outlined.Build, contentDescription = "工具")
                    }
                }
            }

            // ── 输入法 ────────────────────────────────────────────────────────
            item { SectionHeader("输入法") }
            item {
                SettingsCard {
                    SettingsRow(
                        icon = Icons.Outlined.Keyboard,
                        label = "启用输入法",
                        summary = "在系统设置中启用中文兔",
                        onClick = onEnableIme,
                    )
                    RowDivider()
                    SettingsRow(
                        icon = Icons.Outlined.SwapHoriz,
                        label = "选择输入法",
                        summary = "把中文兔 设为当前输入法",
                        onClick = onPickIme,
                    )
                    RowDivider()
                    InputTestField()
                }
            }

            // ── 外观与交互 ────────────────────────────────────────────────────
            item { SectionHeader("外观与交互") }
            item {
                SettingsCard {
                    SettingsRow(
                        icon = Icons.Outlined.Palette,
                        label = "主题与定制",
                        summary = "主题、配色与外观",
                        onClick = onTheme,
                    )
                    RowDivider()
                    SettingsRow(
                        icon = Icons.Outlined.KeyboardAlt,
                        label = "虚拟键盘",
                        summary = "默认键盘、按键效果、布局与工具栏",
                        onClick = onVirtualKeyboard,
                    )
                    RowDivider()
                    SettingsRow(
                        icon = Icons.Outlined.Schedule,
                        label = "定时换主题",
                        summary = "按时间段自动切换深浅主题",
                        onClick = onSchedule,
                    )
                    // ★ 2026-12-03：从官方 0.9.5（上游 e131ebda/0fc2cf1a/5025587b）移植的可视化
                    // 样式编辑器。直接在设置页 startActivity，不穿透 SettingsApp 的回调参数链。
                    // 注意：SettingsRow.onClick 是非 Composable 的 () -> Unit，LocalContext.current
                    // 必须在 composable 作用域内先取出（不能写在 lambda 里）。
                    val editorContext = LocalContext.current
                    RowDivider()
                    SettingsRow(
                        icon = Icons.Outlined.AutoFixHigh,
                        label = "样式编辑器",
                        summary = "可视化编辑键盘样式与主题",
                        onClick = {
                            // ★ 2026-12-03：官方 e131ebda 的 openEditor(1) 给「样式编辑器」传 MODE=1（配色），
                            //   本地 Compose 化时漏传 MODE extra ⇒ getIntExtra(MODE,0)=0 ⇒ 打开成「主题编辑器」。
                            //   用户反馈「样式编辑器打开的不是配色、是主题」→ 补传 MODE=1 对齐原版。
                            editorContext.startActivity(
                                Intent(
                                    editorContext,
                                    com.osfans.trime.editor.EditorActivity::class.java,
                                ).putExtra(com.osfans.trime.editor.EditorActivity.MODE, 1)
                            )
                        },
                    )
                    // ★ 2026-12-19：1.0.7 上游新增的日志查看页（崩溃/部署/同步日志）。
                    //   上游入口在 PrefLauncher.java，我们用的是 Compose 版 PrefLauncher.kt，
                    //   合并时漏了入口 ⇒ 功能存在但设置里看不到。这里补上。
                    RowDivider()
                    SettingsRow(
                        icon = Icons.Outlined.TextSnippet,
                        label = "日志",
                        summary = "查看崩溃、部署与同步日志",
                        onClick = {
                            editorContext.startActivity(
                                Intent(editorContext, com.osfans.trime.logs.LogActivity::class.java)
                            )
                        },
                    )
                }
            }

            // ── 方案与词库 ────────────────────────────────────────────────────
            item { SectionHeader("方案与词库") }
            item {
                SettingsCard {
                    val dictContext = LocalContext.current
                    SettingsRow(
                        icon = Icons.Outlined.TextSnippet,
                        label = "输入方案",
                        summary = "方案组 / 管理方案 / 输入方案",
                        onClick = onSchemaMenu,
                    )
                    // ★ 2026-12-28：1.1.1 上游在 PrefLauncher.java 加了「用户词库管理」入口，
                    //   本地用的是 Compose 版 PrefLauncher.kt，合并时同步补上。
                    RowDivider()
                    SettingsRow(
                        icon = Icons.Outlined.Edit,
                        label = "用户词库管理",
                        summary = "查看与编辑用户词典",
                        onClick = {
                            dictContext.startActivity(
                                Intent(dictContext, com.osfans.trime.data.userdict.UserDictionaryActivity::class.java)
                            )
                        },
                    )
                }
            }

            // ── 备份与恢复 ────────────────────────────────────────────────────
            // ★ 2026-12-24：整机备份/恢复（设置 + /sdcard/Documents/rime 用户数据），
            //   重装或换机后导入一个 zip 即可还原。
            item { SectionHeader("备份与恢复") }
            item {
                SettingsCard {
                    SettingsRow(
                        icon = Icons.Outlined.Backup,
                        label = "备份与恢复",
                        summary = "导出 / 导入设置、词库、主题与配置",
                        onClick = onBackup,
                    )
                }
            }

            // ── 语音输入 ──────────────────────────────────────────────────────
            // ★ 2026-11-22：豆包同款语音增强（智能整理 / 结束方式 / 波形）独立子页。
            item { SectionHeader("语音输入") }
            item {
                SettingsCard {
                    SettingsRow(
                        icon = Icons.Outlined.Mic,
                        label = "语音转文字",
                        summary = "智能文字整理 / 分段标点 / 结束方式",
                        onClick = onSpeech,
                    )
                }
            }

            // ── 使用统计 ──────────────────────────────────────────────────────
            // ★ 2026-11-21：打字统计从键盘浮层搬到设置页（键盘区只有 ~315dp，放不下
            //   柱状图和七块内容），这里只留入口，详细数据在子页看。
            item { SectionHeader("使用统计") }
            item {
                SettingsCard {
                    SettingsRow(
                        icon = Icons.Outlined.BarChart,
                        label = "打字统计",
                        summary = "今天 / 每日字数 / 时段分布 / 效率与累计",
                        onClick = onStats,
                    )
                }
            }
        }
    }
}

/**
 * ★ 2026-11-22：偏好开关行（直接读写 SharedPreferences）。
 * 标题与开关同一行垂直居中，说明文字下沉到下一行（和设置页其它行一致）。
 */
@Composable
internal fun PrefSwitch(key: String, title: String, summary: String, default: Boolean) {
    val ctx = LocalContext.current
    var checked by remember(key) { mutableStateOf(Function.loadBoolean(ctx, key, default)) }
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 8.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(
                title,
                fontSize = 15.sp,
                color = MaterialTheme.colorScheme.onSurface,
                modifier = Modifier.weight(1f),
            )
            Switch(
                checked = checked,
                onCheckedChange = {
                    checked = it
                    Function.saveBoolean(ctx, key, it)
                },
            )
        }
        Text(
            summary,
            fontSize = 12.sp,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(top = 2.dp, end = 48.dp),
        )
    }
}

/** 输入测试框：点一下就能在当前页面试打字（曦码同款）。 */
@Composable
private fun InputTestField() {
    var text by remember { mutableStateOf("") }
    Surface(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 12.dp, vertical = 10.dp),
        shape = RoundedCornerShape(22.dp),
        color = MaterialTheme.colorScheme.surfaceContainerHighest,
    ) {
        BasicTextField(
            value = text,
            onValueChange = { text = it },
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp, vertical = 13.dp),
            textStyle = TextStyle(
                fontSize = 15.sp,
                color = MaterialTheme.colorScheme.onSurface,
            ),
            cursorBrush = SolidColor(MaterialTheme.colorScheme.primary),
            maxLines = 1,
            decorationBox = { inner ->
                if (text.isEmpty()) {
                    Text(
                        "点击此处开始输入测试…",
                        fontSize = 15.sp,
                        color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.8f),
                    )
                }
                inner()
            },
        )
    }
}
