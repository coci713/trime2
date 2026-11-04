/*
 * SPDX-FileCopyrightText: 2015 - 2026 Rime community
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package com.osfans.trime

import androidx.compose.runtime.Composable
import androidx.compose.runtime.compositionLocalOf

/**
 * 「偏好变化」广播：{@link KeyboardPrefPage} 里监听 SharedPreferences，任何一项变化就
 * {@code refresh++}，通过这个 CompositionLocal 下发。
 *
 * <p>★ 必须是 {@code inline} 函数（见 {@link #subscribePrefs()}）——否则状态读取归属到
 * 函数自己的作用域，调用方那一行不会重组，开关的 checked 永远不刷新（点开关没反应）。</p>
 */
internal val LocalPrefTick = compositionLocalOf { 0 }

/** 触发订阅重组：偏好变化时所在行会重读 prefs。 */
@Suppress("UNUSED_EXPRESSION")
@Composable
internal inline fun subscribePrefs() {
    LocalPrefTick.current
}
