/*
 * SPDX-FileCopyrightText: 2015 - 2026 Rime community
 * SPDX-License-Identifier: GPL-3.0-or-later
 */
package com.osfans.trime

import android.os.Build
import android.os.Bundle
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.fragment.app.FragmentActivity

/**
 * ★ 2026-11-03：「虚拟键盘」页 —— 100% Compose 外壳（与设置首页 / 主题页统一风格）。
 *
 * <p>原版是 {@code AppCompatActivity + activity_keyboard_prefs.xml}（AppCompat ActionBar），
 * 后改为 Fragment + {@link KeyboardPrefFragment}；现整页迁成 {@link KeyboardPrefPage}（Compose），
 * 数据层仍走 `KeyboardPrefs.KEY_*`（与原 XML 键名一致），用户已有配置全部保留。</p>
 *
 * <p>功能零改动：点「虚拟键盘」仍 startActivity 到这里，返回箭头 finish()。</p>
 */
class KeyboardPrefActivity : FragmentActivity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.VANILLA_ICE_CREAM) {
            enableEdgeToEdge()
        }
        setContent {
            TrimeMaterialTheme {
                KeyboardPrefPage(onBack = { finish() })
            }
        }
    }
}
