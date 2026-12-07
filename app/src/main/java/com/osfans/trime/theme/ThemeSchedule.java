/*
 * SPDX-FileCopyrightText: 2015 - 2026 Rime community
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package com.osfans.trime.theme;

import android.content.Context;
import android.text.TextUtils;
import android.util.Log;

import com.androlua.LuaApplication;
import com.osfans.trime.Config;
import com.osfans.trime.TrimeService;
import com.osfans.trime.util.Function;

import java.util.Calendar;

/**
 * ★ 2026-10-28 本地定制：**按时间自动换主题 / 配色**。
 *
 * <p>中文2 原本只有「跟随系统深色模式」一条路（{@link Config#getStyle()} 看 {@code uiMode}，
 * 夜间读 {@code <主题>_style_night}）。但系统深色模式是整机开关，很多人不设、或者
 * 设的时段和键盘想的不一样。这里给键盘自己一套独立的时段：
 *
 * <pre>
 *   09:00 → 浅色（主题A + 配色A）
 *   20:00 → 深色（主题B + 配色B）
 * </pre>
 *
 * 深色区间是「从 darkAt 开始、绕一圈到 lightAt 结束」，所以支持跨零点
 * （如 22:00 深、06:00 浅）。
 *
 * <p>触发时机：
 * <ol>
 *   <li>IME 启动（{@link TrimeService#onCreate()}）—— 先用 {@link #applyPrefsOnly()}
 *       把该用的主题/配色写进偏好，再加载主题，避免先闪一下旧配色；</li>
 *   <li>每次弹出键盘（{@link TrimeService#onStartInputView}）—— 便宜的一次比较；</li>
 *   <li>键盘开着跨过切换点时，由 {@link TrimeService} 里的定时器到点触发。</li>
 * </ol>
 *
 * <p>进程被杀期间不需要做什么：下次弹键盘时 {@link #applyIfNeeded} 会发现时段变了并切过来。
 */
public final class ThemeSchedule {
    private static final String TAG = "ThemeSchedule";

    private static final String P_ENABLED = "theme_sched_enabled";
    private static final String P_LIGHT_AT = "theme_sched_light_at";
    private static final String P_DARK_AT = "theme_sched_dark_at";
    private static final String P_LIGHT_THEME = "theme_sched_light_theme";
    private static final String P_LIGHT_STYLE = "theme_sched_light_style";
    private static final String P_DARK_THEME = "theme_sched_dark_theme";
    private static final String P_DARK_STYLE = "theme_sched_dark_style";
    /** ★ 2026-12-05：每个时段各自决定「切过来时键内炫光开不开」。 */
    private static final String P_LIGHT_GLOW = "theme_sched_light_glow";
    private static final String P_DARK_GLOW = "theme_sched_dark_glow";
    /** 上一次真正应用过的时段（light/dark），避免每次弹键盘都重载主题。 */
    private static final String P_APPLIED = "theme_sched_applied";

    public static final String SLOT_LIGHT = "light";
    public static final String SLOT_DARK = "dark";
    public static final String DEFAULT_LIGHT_AT = "09:00";
    public static final String DEFAULT_DARK_AT = "20:00";

    /** 炫光三态：跟随主题（不动全局开关）/ 强制开 / 强制关。 */
    public static final String GLOW_AUTO = "auto";
    public static final String GLOW_ON = "on";
    public static final String GLOW_OFF = "off";

    private ThemeSchedule() {
    }

    private static Context ctx() {
        return LuaApplication.getInstance();
    }

    // ---------------- 偏好读写 ----------------

    public static boolean isEnabled() {
        return Function.loadBoolean(ctx(), P_ENABLED, false);
    }

    public static void setEnabled(boolean b) {
        Function.saveBoolean(ctx(), P_ENABLED, b);
        if (!b) Function.saveString(ctx(), P_APPLIED, "");
    }

    public static String getLightAt() {
        return Function.loadString(ctx(), P_LIGHT_AT, DEFAULT_LIGHT_AT);
    }

    public static void setLightAt(String hhmm) {
        Function.saveString(ctx(), P_LIGHT_AT, hhmm);
    }

    public static String getDarkAt() {
        return Function.loadString(ctx(), P_DARK_AT, DEFAULT_DARK_AT);
    }

    public static void setDarkAt(String hhmm) {
        Function.saveString(ctx(), P_DARK_AT, hhmm);
    }

    public static String getTheme(String slot) {
        return Function.loadString(ctx(), SLOT_DARK.equals(slot) ? P_DARK_THEME : P_LIGHT_THEME, "");
    }

    public static void setTheme(String slot, String theme) {
        Function.saveString(ctx(), SLOT_DARK.equals(slot) ? P_DARK_THEME : P_LIGHT_THEME, theme);
        Function.saveString(ctx(), P_APPLIED, "");
    }

    public static String getStyle(String slot) {
        return Function.loadString(ctx(), SLOT_DARK.equals(slot) ? P_DARK_STYLE : P_LIGHT_STYLE, "");
    }

    public static void setStyle(String slot, String style) {
        Function.saveString(ctx(), SLOT_DARK.equals(slot) ? P_DARK_STYLE : P_LIGHT_STYLE, style);
        Function.saveString(ctx(), P_APPLIED, "");
    }

    /** 该时段的炫光设置：{@link #GLOW_AUTO}（默认，不干预）/ {@link #GLOW_ON} / {@link #GLOW_OFF}。 */
    public static String getGlow(String slot) {
        return Function.loadString(ctx(), SLOT_DARK.equals(slot) ? P_DARK_GLOW : P_LIGHT_GLOW, GLOW_AUTO);
    }

    public static void setGlow(String slot, String mode) {
        String m = (GLOW_ON.equals(mode) || GLOW_OFF.equals(mode)) ? mode : GLOW_AUTO;
        Function.saveString(ctx(), SLOT_DARK.equals(slot) ? P_DARK_GLOW : P_LIGHT_GLOW, m);
        // 清掉「已应用」标记 ⇒ 下次检查会按当前时段重新应用一次（含炫光）
        Function.saveString(ctx(), P_APPLIED, "");
    }

    /** 给界面看的中文名。 */
    public static String glowLabel(String mode) {
        if (GLOW_ON.equals(mode)) return "开启";
        if (GLOW_OFF.equals(mode)) return "关闭";
        return "跟随主题";
    }

    /**
     * 当前时段的炫光是否被**显式**指定（不是「跟随主题」）。
     * <p>为 true 时主题 `main.lua` 里的 {@code effects.glow} 声明不再覆盖它 ——
     * 优先级：定时时段的显式设置 &gt; 主题声明 &gt; 用户手动开关。
     */
    public static boolean hasExplicitGlow() {
        String slot = slotNow();
        if (slot == null) return false;
        return !GLOW_AUTO.equals(getGlow(slot));
    }

    /**
     * 把该时段的炫光设置写进全局开关 {@link com.osfans.trime.KeyEffects#PREF_GLOW}。
     *
     * <p>{@link #GLOW_AUTO} 时**不动**：留给样式 {@code effects.glow} 声明与用户手选，
     * 这样不配置的人行为完全不变。炫光是在按键按下时读偏好（KeyView.startGlow），
     * 改完立即生效，不需要重建键盘。
     */
    private static void applyGlow(String slot) {
        String mode = getGlow(slot);
        if (GLOW_AUTO.equals(mode)) return;
        boolean on = GLOW_ON.equals(mode);
        if (com.osfans.trime.KeyEffects.isGlowEnabled(ctx()) == on) return;
        com.osfans.trime.KeyEffects.set(ctx(), com.osfans.trime.KeyEffects.PREF_GLOW, on);
        Log.i(TAG, "applyGlow " + slot + " glow=" + on);
    }

    /** 两套配置是否都填全了（没填全就不启用，免得切到空主题）。 */
    public static boolean isConfigured() {
        return !TextUtils.isEmpty(getTheme(SLOT_LIGHT)) && !TextUtils.isEmpty(getStyle(SLOT_LIGHT))
                && !TextUtils.isEmpty(getTheme(SLOT_DARK)) && !TextUtils.isEmpty(getStyle(SLOT_DARK));
    }

    // ---------------- 时间计算 ----------------

    private static int minutes(String hhmm, int def) {
        if (TextUtils.isEmpty(hhmm)) return def;
        try {
            String[] a = hhmm.trim().split(":");
            int h = Integer.parseInt(a[0].trim());
            int m = a.length > 1 ? Integer.parseInt(a[1].trim()) : 0;
            if (h < 0 || h > 23 || m < 0 || m > 59) return def;
            return h * 60 + m;
        } catch (Throwable e) {
            return def;
        }
    }

    private static int nowMinutes() {
        Calendar c = Calendar.getInstance();
        return c.get(Calendar.HOUR_OF_DAY) * 60 + c.get(Calendar.MINUTE);
    }

    /** 现在该用哪一套：{@link #SLOT_LIGHT} / {@link #SLOT_DARK}；未启用返回 null。 */
    public static String slotNow() {
        if (!isEnabled()) return null;
        int now = nowMinutes();
        int light = minutes(getLightAt(), 9 * 60);
        int dark = minutes(getDarkAt(), 20 * 60);
        if (light == dark) return SLOT_LIGHT;
        // 深色区间 = [dark, light)，跨零点时绕一圈
        boolean inDark = dark <= light
                ? (now >= dark && now < light)
                : (now >= dark || now < light);
        return inDark ? SLOT_DARK : SLOT_LIGHT;
    }

    /**
     * 距离下一个切换点还有多少毫秒（用于定时器）。
     * 未启用或两个时间点相同时返回 -1。
     */
    public static long millisToNextBoundary() {
        if (!isEnabled()) return -1;
        int light = minutes(getLightAt(), 9 * 60);
        int dark = minutes(getDarkAt(), 20 * 60);
        if (light == dark) return -1;
        Calendar c = Calendar.getInstance();
        int now = c.get(Calendar.HOUR_OF_DAY) * 60 + c.get(Calendar.MINUTE);
        int sec = c.get(Calendar.SECOND);
        int best = -1;
        for (int t : new int[]{light, dark}) {
            int delta = t - now;
            if (delta <= 0) delta += 24 * 60;   // 今天已过 ⇒ 明天这个点
            if (best < 0 || delta < best) best = delta;
        }
        if (best <= 0) return -1;
        return best * 60_000L - sec * 1000L;
    }

    /** 给界面看的「下次切换」文案，如「20:00（还有 3 小时 12 分）」。 */
    public static String nextBoundaryLabel() {
        if (!isEnabled()) return "未启用";
        int light = minutes(getLightAt(), 9 * 60);
        int dark = minutes(getDarkAt(), 20 * 60);
        if (light == dark) return "两套时间相同，不会切换";
        long ms = millisToNextBoundary();
        if (ms <= 0) return "—";
        long min = ms / 60_000L;
        String at;
        int now = nowMinutes();
        // 找出最近的那个点，显示成 HH:mm
        int best = -1;
        for (int t : new int[]{light, dark}) {
            int delta = t - now;
            if (delta <= 0) delta += 24 * 60;
            if (best < 0 || delta < best) best = delta;
        }
        int target = (now + best) % (24 * 60);
        at = String.format(java.util.Locale.US, "%02d:%02d", target / 60, target % 60);
        if (min >= 60) return at + "（还有 " + (min / 60) + " 小时 " + (min % 60) + " 分）";
        return at + "（还有 " + min + " 分）";
    }

    // ---------------- 应用 ----------------

    /**
     * 启动前用：只把「现在该用哪套」写进偏好，**不碰任何视图**。
     * 必须在 {@link ThemeManager#setTheme(String)} 之前调用，这样主题一加载就是对的，
     * 不会先闪一下旧配色。
     */
    public static void applyPrefsOnly() {
        if (!isEnabled()) return;
        String slot = slotNow();
        if (slot == null) return;
        // ★★ 2026-11-01 修复：**同一时段已经应用过就不再覆盖**。
        //   以前这里无条件把定时配置写进偏好，导致「手动切到小鹤 → 进程被杀/重启
        //   → onCreate 又写回 Q40」。用户原话：「本来用的是小鹤，但是又会换到 Q40」。
        //   P_APPLIED 是持久化的，进程重启后仍在；它等于当前时段 ⇒ 说明这个时段
        //   早就应用过了，之后用户手动换的主题/配色应当保留，等跨到下一个切换点再接管。
        if (slot.equals(Function.loadString(ctx(), P_APPLIED, ""))) return;
        String theme = getTheme(slot);
        String style = getStyle(slot);
        if (TextUtils.isEmpty(theme) || TextUtils.isEmpty(style)) return;
        Config.setTheme(theme);
        // ThemeManager.setTheme() 随后会按 uiMode 读 "<主题>_style[_night]"，
        // 这里先写进那个键，等于把它要读的值改成我们指定的配色。
        Config.setStyle(style);
        applyGlow(slot);
    }

    /**
     * 运行期检查并切换。
     *
     * @param force true=不管上次应用过哪一套，都按当前时段重新应用一次
     * @return true 表示这次真的切换了（调用方可以据此记日志/重排定时器）
     */
    public static boolean applyIfNeeded(TrimeService svc, boolean force) {
        if (svc == null || !isEnabled()) return false;
        String slot = slotNow();
        if (slot == null) return false;
        String theme = getTheme(slot);
        String style = getStyle(slot);
        if (TextUtils.isEmpty(theme) || TextUtils.isEmpty(style)) return false;
        // ★★ 2026-11-01 修复：判据从「三重」简化为「只看时段」。
        //   以前还要比「当前主题 == 定时配置的主题」，本意是把手动改过的纠回来，
        //   实际效果是**每次弹键盘都把用户手选的主题抢走**：
        //   用户切到小鹤，一收键盘再打字，onStartInputView 立刻 setTheme(Q40)。
        //   现在定时只在**跨过切换点**（slot 变化）时接管，同一时段内手动改的说了算。
        //   改定时配置本身仍然生效：setTheme(slot)/setStyle(slot) 会把 P_APPLIED 清空，
        //   下一次检查发现 slot 不匹配就会重新应用。
        if (!force && slot.equals(Function.loadString(ctx(), P_APPLIED, ""))) {
            return false;
        }
        boolean themeChanged = !theme.equals(Config.getTheme());
        if (themeChanged) {
            svc.setTheme(theme);   // 整块重建（键盘文件都换了）
        }
        svc.setStyle(style);       // 配色：轻量换肤
        applyGlow(slot);           // 该时段要求的炫光开关（auto 则不动）
        Function.saveString(ctx(), P_APPLIED, slot);
        Log.i(TAG, "apply " + slot + " theme=" + theme + " style=" + style
                + " glow=" + getGlow(slot)
                + (themeChanged ? " (theme changed)" : ""));
        return true;
    }
}
