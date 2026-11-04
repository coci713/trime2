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
import androidx.compose.material.icons.outlined.Build
import androidx.compose.material.icons.outlined.Keyboard
import androidx.compose.material.icons.outlined.KeyboardAlt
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
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.androlua.LuaUtil
import com.osfans.trime.core.DataManager
import com.osfans.trime.dialog.DeployDialog
import com.osfans.trime.dialog.ThemeScheduleDialog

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
                    onSchedule = { ThemeScheduleDialog(this).show() },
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
    Home, Theme, Schema
}

@Composable
private fun SettingsApp(
    onEnableIme: () -> Unit,
    onPickIme: () -> Unit,
    onVirtualKeyboard: () -> Unit,
    onSchedule: () -> Unit,
    onDeploy: () -> Unit,
    onTool: () -> Unit,
) {
    var screen by remember { mutableStateOf(Screen.Home) }
    when (screen) {
        Screen.Home -> SettingsHomeScreen(
            onEnableIme = onEnableIme,
            onPickIme = onPickIme,
            onTheme = { screen = Screen.Theme },
            onVirtualKeyboard = onVirtualKeyboard,
            onSchedule = onSchedule,
            onSchemaMenu = { screen = Screen.Schema },
            onDeploy = onDeploy,
            onTool = onTool,
        )
        Screen.Theme -> ThemeCustomizeScreen(onBack = { screen = Screen.Home })
        Screen.Schema -> SchemaPage(onBack = { screen = Screen.Home })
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
                }
            }

            // ── 方案与词库 ────────────────────────────────────────────────────
            item { SectionHeader("方案与词库") }
            item {
                SettingsCard {
                    SettingsRow(
                        icon = Icons.Outlined.TextSnippet,
                        label = "输入方案",
                        summary = "方案组 / 管理方案 / 输入方案",
                        onClick = onSchemaMenu,
                    )
                }
            }
        }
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
