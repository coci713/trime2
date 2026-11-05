/*
 * SPDX-FileCopyrightText: 2015 - 2026 Rime community
 * SPDX-License-Identifier: GPL-3.0-or-later
 */
package com.osfans.trime

import android.content.Context
import com.osfans.trime.theme.ThemeManager
import com.osfans.trime.util.Function

/**
 * ★ 2026-11-04：CyIME 式按键效果的两个全局开关。
 *
 * 「按键动效」= 按下时按压缩放回弹（235ms 真实按压曲线）；
 * 「键内炫光」= 按下时键帽内炸开粒子 + 渐变光晕（裁剪在圆角内）。
 *
 * 两者默认 **关闭**，由「主题与定制」页底部两个开关控制；样式 main.lua 可声明
 * `effects = { anim = true, glow = true }`，用户**主动选中**该样式时由
 * [applyFromCurrentStyle] 把声明写入偏好（切换主题/重建键盘不会重复写入，
 * 因此用户手动关掉以后不会被抢回去）。
 *
 * 样式自身的 `key.pressed.anim` / `key.pressed.glow` 仍是第二道闸：
 * 只有「全局开关开」且「样式允许」时效果才生效。
 */
object KeyEffects {
    const val PREF_PRESS_ANIM = "key_press_anim"
    const val PREF_GLOW = "key_glow"

    @JvmStatic
    fun isPressAnimEnabled(context: Context): Boolean =
        runCatching { Function.getPref(context).getBoolean(PREF_PRESS_ANIM, false) }.getOrDefault(false)

    @JvmStatic
    fun isGlowEnabled(context: Context): Boolean =
        runCatching { Function.getPref(context).getBoolean(PREF_GLOW, false) }.getOrDefault(false)

    @JvmStatic
    fun set(context: Context, key: String, on: Boolean) {
        runCatching { Function.getPref(context).edit().putBoolean(key, on).apply() }
    }

    /**
     * 读取当前样式顶层 `effects` 表并写入全局偏好。
     * 只在「用户主动选主题/选配色」时调用；返回是否真的改动过。
     */
    @JvmStatic
    fun applyFromCurrentStyle(context: Context): Boolean {
        val table = runCatching { ThemeManager.getStyle().getTable().get("effects") }.getOrNull()
            ?: return false
        if (!table.istable()) return false
        val prefs = runCatching { Function.getPref(context) }.getOrNull() ?: return false
        val anim = table.get("anim")
        val glow = table.get("glow")
        val edit = prefs.edit()
        var changed = false
        if (!anim.isnil() && anim.isboolean() && prefs.getBoolean(PREF_PRESS_ANIM, false) != anim.toboolean()) {
            edit.putBoolean(PREF_PRESS_ANIM, anim.toboolean())
            changed = true
        }
        if (!glow.isnil() && glow.isboolean() && prefs.getBoolean(PREF_GLOW, false) != glow.toboolean()) {
            edit.putBoolean(PREF_GLOW, glow.toboolean())
            changed = true
        }
        if (changed) edit.apply()
        return changed
    }
}
