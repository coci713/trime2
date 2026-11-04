/*
 * SPDX-FileCopyrightText: 2025 Rime community
 * SPDX-License-Identifier: GPL-3.0-or-later
 */
package com.osfans.trime;

import android.content.SharedPreferences;

import com.osfans.trime.theme.ThemeManager;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import com.osfans.trime.util.Function;

/**
 * 「虚拟键盘」设置页的后端存储。
 *
 * <p>键名与默认值全部对齐同文输入法（osfans/trime）develop 分支的
 * {@code data/prefs/AppPrefs.kt → Keyboard}，方便两边对照，也方便以后把同文的其他偏好项继续搬过来。
 *
 * <p>用法：
 *
 * <pre>
 *   if (KeyboardPrefs.hideInputBar()) ...
 * </pre>
 *
 * 修改开关后，界面上会按 {@link #RECREATE_KEYS} 决定要不要重建输入视图（同文称之为
 * recreateInputViewPrefs）。
 */
public class KeyboardPrefs {

    // ---- 键名（对齐同文 AppPrefs.kt Keyboard 常量区）----
    public static final String LANDSCAPE_MODE = "keyboard_landscape_mode";
    public static final String SPLIT_SPACE_PERCENT = "keyboard_split_space";
    public static final String USE_SOFT_CURSOR = "use_soft_cursor";
    public static final String HIDE_INPUT_BAR = "hide_input_bar";
    public static final String HIDE_KEY_SYMBOL = "hide_key_symbol";
    public static final String HIDE_KEY_HINT = "hide_key_hint";

    public static final String SOUND_ON_KEYPRESS = "sound_on_keypress";
    public static final String KEY_SOUND_VOLUME = "sound_volume";
    public static final String USE_CUSTOM_SOUND_EFFECT = "custom_sound_effect_enabled";
    public static final String CUSTOM_SOUND_EFFECT_NAME = "custom_sound_effect_name";

    public static final String VIBRATE_ON_KEY_PRESS = "vibrate_on_key_press";
    public static final String VIBRATE_ON_KEY_RELEASE = "vibrate_on_key_release";
    public static final String VIBRATE_ON_KEY_REPEAT = "vibrate_on_key_repeat";

    // ---- ★ 2026-10-26 按键反馈三态 ----
    // 旧版只有一个布尔开关，语义是「开=无视主题强制有，关=跟随主题」。
    // 结果就是用户把「按键振动」关掉之后，只要主题样式里写了 vibration_enabled=true 照样振，
    // 看起来像开关失效。现在改成显式三态，让「关闭」真的能关死：
    //   follow = 主题样式说了算（默认，保持既有手感）
    //   always = 所有按键都振 / 都有声（无视主题）
    //   never  = 彻底关掉（连主题配置的也不执行）
    public static final String VIBRATE_MODE = "vibrate_mode";
    public static final String SOUND_MODE = "sound_mode";
    public static final String FB_FOLLOW = "follow";
    public static final String FB_ALWAYS = "always";
    public static final String FB_NEVER = "never";
    public static final String VIBRATION_DURATION = "vibrate_duration";
    public static final String VIBRATION_AMPLITUDE = "vibrate_amplitude";

    public static final String SPEAK_ON_KEYPRESS = "speak_on_keypress";
    public static final String SPEAK_ON_COMMIT = "speak_on_commit";
    public static final String POPUP_ON_KEY_PRESS = "popup_on_key_press";
    public static final String EXPAND_KEYPRESS_AREA = "expand_keypress_area_to_edge";

    public static final String KEY_SWIPE_TRAVEL = "key_swipe_travel";
    public static final String KEY_SWIPE_VELOCITY = "key_swipe_velocity";

    /** ★ 2026-10-22 剪贴板同步（SyncClipboard 协议，第一期纯文本）。 */
    public static final String CLIP_SYNC_ENABLED = "clip_sync_enabled";
    public static final String CLIP_SYNC_URL = "clip_sync_url";
    public static final String CLIP_SYNC_USER = "clip_sync_user";
    public static final String CLIP_SYNC_PASSWORD = "clip_sync_password";
    public static final String CLIP_SYNC_INTERVAL = "clip_sync_interval";

    /** ★ 2026-10-27 短信验证码一键填入。 */
    public static final String SMS_CODE_FILL = "sms_code_fill";
    /** 「去开启」引导是否已经提示过（只打扰一次）。 */
    public static final String SMS_GUIDE_SHOWN = "sms_guide_shown";

    public static final String KEY_LONG_PRESS_TIMEOUT = "key_long_press_timeout";
    public static final String KEY_REPEAT_INTERVAL = "key_repeat_interval";
    public static final String KEY_DOUBLE_TAP_TIMEOUT = "key_double_tap_timeout";
    public static final String KEY_SLIDE_STEP_SIZE = "key_slide_step_size";

    /** 「跟随主题」开关：开着=用主题 key 样式里的 long_click_time / repeat_click_time。 */
    public static final String FOLLOW_LONG_PRESS_TIMEOUT = "follow_long_press_timeout";
    public static final String FOLLOW_REPEAT_INTERVAL = "follow_repeat_interval";

    public static final String HORIZONTAL_CANDIDATE_MODE = "horizontal_candidate_style";
    public static final String MAX_SPAN_COUNT = "max_span_count";
    public static final String MAX_SPAN_COUNT_LANDSCAPE = "max_span_count_landscape";

    /**
     * ★ 2026-11-02 工具栏图标可开关（**按主题分别存**）。
     * 不同主题的 toolbar.keys 不一样（Q40 有 TB_word/TB_undo…，小鹤有 TB_calc…），
     * 所以不能写死一份全局清单 —— 清单由「当前主题」的 toolbar.keys 动态得出，
     * 勾选结果按 {@code toolbar_icons_enabled_<主题名>} 分别落库。
     */
    public static final String TOOLBAR_ICONS_PREFIX = "toolbar_icons_enabled_";
    /** ★ 2026-11-02 工具栏图标顺序：逗号分隔的 id 串，按主题存（toolbar_icons_order_<主题>）。 */
    public static final String TOOLBAR_ORDER_PREFIX = "toolbar_icons_order_";

    /** 图标 id → 中文显示名（设置页多选列表用）。未知 id 回退显示 id 本身。 */
    private static final java.util.Map<String, String> TOOLBAR_ICON_NAMES = new java.util.HashMap<>();
    static {
        TOOLBAR_ICON_NAMES.put("TB_undo", "撤销");
        TOOLBAR_ICON_NAMES.put("TB_redo", "重做");
        TOOLBAR_ICON_NAMES.put("TB_editor", "编辑");
        TOOLBAR_ICON_NAMES.put("TB_clipboard", "剪贴板");
        TOOLBAR_ICON_NAMES.put("TB_word", "词库");
        TOOLBAR_ICON_NAMES.put("TB_calc", "计算器");
        TOOLBAR_ICON_NAMES.put("TB_emoji", "表情");
        TOOLBAR_ICON_NAMES.put("TB_IME_switch", "输入法切换");
        TOOLBAR_ICON_NAMES.put("TB_stats", "打字统计");
        TOOLBAR_ICON_NAMES.put("VOICE_ASSIST", "语音");
        TOOLBAR_ICON_NAMES.put("TB_speed", "打字速度");
    }

    public static final String HOOK_CTRL_A = "hook_ctrl_a";
    public static final String HOOK_CTRL_CV = "hook_ctrl_cv";
    public static final String HOOK_CTRL_LR = "hook_ctrl_lr";
    public static final String HOOK_CTRL_ZY = "hook_ctrl_zy";
    public static final String HOOK_SHIFT_SPACE = "hook_shift_space";
    public static final String HOOK_SHIFT_NUM = "hook_shift_num";
    public static final String HOOK_SHIFT_SYMBOL = "hook_shift_symbol";
    public static final String HOOK_SHIFT_ARROW = "hook_shift_arrow";
    public static final String HOOK_SHIFT_LOCK = "hook_shift_lock";

    /** 默认值（与同文一致）。同文用「系统默认」占位的项在这里给 -1。 */
    public static final int DEF_VOLUME = -1;
    public static final int DEF_VIBRATION_DURATION = -1;
    public static final int DEF_VIBRATION_AMPLITUDE = -1;
    /**
     * 默认值。同文给的是固定值（如长按 300ms），但中文兔 的主题样式本身已带一套参数
     * （样式级 long_click_time=1000 / repeat_click_time=200 / 滑动手势阈值 12dp），
     * 无脑改成同文的固定值会改变既有手感 ⇒ 这些项默认 **-1 = 跟随主题样式**，
     * 用户在设置页显式调整后才覆盖。布尔开关（声音/振动）同理：关=跟随样式，开=强制启用。
     */
    public static final int DEF_LONG_PRESS_TIMEOUT = -1; // 跟随样式
    public static final int DEF_REPEAT_INTERVAL = -1; // 跟随样式
    public static final int DEF_SWIPE_TRAVEL = -1; // 跟随代码默认 12dp
    public static final int DEF_SWIPE_VELOCITY = -1; // 禁用（中文兔 无速度判定）
    public static final int DEF_DOUBLE_TAP_TIMEOUT = -1; // 无落点
    public static final int DEF_SLIDE_STEP_SIZE = -1; // 无落点
    public static final int DEF_MAX_SPAN_COUNT = 6;
    public static final int DEF_MAX_SPAN_COUNT_LANDSCAPE = 8;

    /** 剪贴板同步默认轮询间隔 5 秒（fcitx5 插件默认 3s，略放宽省点电）。 */
    public static final int DEF_CLIP_SYNC_INTERVAL = 5000;

    /** 这些开关改了之后必须重建输入视图才生效（同文 recreateInputViewPrefs 同款）。 */
    public static final String[] RECREATE_KEYS = {
        HIDE_INPUT_BAR,
        HIDE_KEY_SYMBOL,
        HIDE_KEY_HINT,
        SOUND_ON_KEYPRESS,
        VIBRATE_ON_KEY_PRESS,
        VIBRATE_ON_KEY_RELEASE,
        VIBRATE_ON_KEY_REPEAT,
        SOUND_MODE,
        VIBRATE_MODE,
        SPEAK_ON_KEYPRESS,
        SPEAK_ON_COMMIT,
        POPUP_ON_KEY_PRESS,
        EXPAND_KEYPRESS_AREA,
        HORIZONTAL_CANDIDATE_MODE,
        MAX_SPAN_COUNT,
        KEY_SWIPE_TRAVEL,
        KEY_SWIPE_VELOCITY,
        KEY_LONG_PRESS_TIMEOUT,
        FOLLOW_LONG_PRESS_TIMEOUT,
        KEY_REPEAT_INTERVAL,
        FOLLOW_REPEAT_INTERVAL,
        KEY_DOUBLE_TAP_TIMEOUT,
        KEY_SLIDE_STEP_SIZE,
        LANDSCAPE_MODE,
        SPLIT_SPACE_PERCENT,
        // ★ 2026-11-02：工具栏图标按主题动态键（toolbar_icons_enabled_<主题>），
        //   由 KeyboardPrefFragment.onSharedPreferenceChanged 里 startsWith 判断触发重建，
        //   故不放进这个精确匹配数组。
    };

    // ---- ★ 2026-11-02 工具栏图标开关（按主题） ----
    public static String toolbarIconsKey(String theme) {
        return TOOLBAR_ICONS_PREFIX + theme;
    }

    /** 该主题下勾选要显示的图标 id 集合；返回 null 表示「该主题还没配过 → 全部显示」。 */
    public static Set<String> toolbarIconsEnabled(String theme) {
        return pref().getStringSet(toolbarIconsKey(theme), null);
    }

    /** 首次进入设置页时把「该主题现有的全部图标」落库，使多选列表初始全勾。 */
    public static void ensureToolbarIconsDefault(String theme, Set<String> allIds) {
        if (!pref().contains(toolbarIconsKey(theme))) {
            pref().edit().putStringSet(toolbarIconsKey(theme), new HashSet<>(allIds)).apply();
        }
    }

    /** 图标 id 的中文显示名（设置页多选列表用）。 */
    public static String toolbarIconName(String id) {
        String n = TOOLBAR_ICON_NAMES.get(id);
        return n != null ? n : id;
    }

    // ---- ★ 2026-11-02 工具栏图标顺序（按主题，逗号分隔的有序 id 串） ----
    public static String toolbarOrderKey(String theme) {
        return TOOLBAR_ORDER_PREFIX + theme;
    }

    /** 该主题下用户设置的图标顺序；空列表表示未设置（→ 用主题原顺序）。 */
    public static List<String> toolbarIconOrder(String theme) {
        String s = pref().getString(toolbarOrderKey(theme), null);
        List<String> list = new ArrayList<>();
        if (s == null || s.isEmpty()) return list;
        for (String id : s.split(",")) {
            id = id.trim();
            if (!id.isEmpty()) list.add(id);
        }
        return list;
    }

    /** 保存该主题下的图标顺序（逗号分隔）。 */
    public static void setToolbarIconOrder(String theme, List<String> ids) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < ids.size(); i++) {
            if (i > 0) sb.append(',');
            sb.append(ids.get(i));
        }
        pref().edit().putString(toolbarOrderKey(theme), sb.toString()).apply();
    }

    private KeyboardPrefs() {}

    private static SharedPreferences pref() {
        return Function.getPref(com.androlua.LuaApplication.getInstance());
    }

    // ---- 布尔 ----
    private static boolean getBool(String key, boolean def) {
        return pref().getBoolean(key, def);
    }

    private static void putBool(String key, boolean value) {
        pref().edit().putBoolean(key, value).apply();
    }

    // ---- 整数 ----
    private static int getInt(String key, int def) {
        return pref().getInt(key, def);
    }

    private static void putInt(String key, int value) {
        pref().edit().putInt(key, value).apply();
    }

    // ---- 字符串 ----
    private static String getString(String key, String def) {
        return pref().getString(key, def);
    }

    private static void putString(String key, String value) {
        pref().edit().putString(key, value).apply();
    }

    // ============================ 访问器 ============================

    // 启用横屏模式 / 自动分割键盘比例 暂由字符串存（同文是枚举）。
    // ListPreference 只能存字符串，所以这里按字符串读写再转 int，避免 getInt 在已写入后抛 ClassCastException。
    public static int landscapeMode() {
        // ★ 2026-11-02：兼容旧的 int 存值 —— 若历史版本用 putInt 存过，getString 会抛
        //   ClassCastException（连 ListPreference 都可能因此崩）。这里读原始值并按需迁移成字符串。
        Object raw = pref().getAll().get(LANDSCAPE_MODE);
        if (raw instanceof Integer) {
            int v = (Integer) raw;
            pref().edit().putString(LANDSCAPE_MODE, String.valueOf(v)).apply();
            return v;
        }
        if (raw instanceof String) {
            try {
                return Integer.parseInt((String) raw);
            } catch (Exception ignored) {
            }
        }
        return 1; // 默认「只在横屏时」分体
    }

    public static void landscapeMode(int v) {
        pref().edit().putString(LANDSCAPE_MODE, String.valueOf(v)).apply();
    }

    public static int splitSpacePercent() {
        return getInt(SPLIT_SPACE_PERCENT, 100);
    }

    public static void splitSpacePercent(int v) {
        putInt(SPLIT_SPACE_PERCENT, v);
    }

    public static boolean useSoftCursor() {
        return getBool(USE_SOFT_CURSOR, false);
    }

    // ---- 剪贴板同步（ClipSyncManager）----
    public static boolean clipSyncEnabled() {
        return getBool(CLIP_SYNC_ENABLED, false);
    }

    /** 服务器地址，如 {@code http://192.168.1.50:5033}；为空视为未配置。 */
    public static String clipSyncUrl() {
        return getString(CLIP_SYNC_URL, "");
    }

    public static String clipSyncUser() {
        return getString(CLIP_SYNC_USER, "");
    }

    public static String clipSyncPassword() {
        return getString(CLIP_SYNC_PASSWORD, "");
    }

    /** 轮询间隔（毫秒）。只读一次配置即可，不用重建键盘。 */
    public static int clipSyncInterval() {
        return getInt(CLIP_SYNC_INTERVAL, DEF_CLIP_SYNC_INTERVAL);
    }

    // ---- ★ 2026-10-27 短信验证码 ----

    /** 默认开 —— 但没授予 READ_SMS 时内部整体静默不工作。 */
    public static boolean smsCodeFill() {
        return getBool(SMS_CODE_FILL, true);
    }

    public static void smsCodeFill(boolean v) {
        putBool(SMS_CODE_FILL, v);
    }

    /** 引导只提示一次：置位后即便用户没授权也不再弹，想开可以去设置页。 */
    public static boolean smsGuideShown() {
        return getBool(SMS_GUIDE_SHOWN, false);
    }

    public static void markSmsGuideShown() {
        putBool(SMS_GUIDE_SHOWN, true);
    }

    /** 通知监听被 vivo 静默杀掉后，会顺带申请一次电池白名单（降低再被杀概率）。只问一次。 */
    public static final String BATTERY_EXEMPT_REQUESTED = "sms_battery_exempt_requested";

    public static boolean batteryExemptRequested() {
        return getBool(BATTERY_EXEMPT_REQUESTED, false);
    }

    public static void markBatteryExemptRequested() {
        putBool(BATTERY_EXEMPT_REQUESTED, true);
    }

    public static void useSoftCursor(boolean v) {
        putBool(USE_SOFT_CURSOR, v);
    }

    public static boolean hideInputBar() {
        return getBool(HIDE_INPUT_BAR, false);
    }

    public static void hideInputBar(boolean v) {
        putBool(HIDE_INPUT_BAR, v);
    }

    public static boolean hideKeySymbol() {
        return getBool(HIDE_KEY_SYMBOL, false);
    }

    public static void hideKeySymbol(boolean v) {
        putBool(HIDE_KEY_SYMBOL, v);
    }

    public static boolean hideKeyHint() {
        return getBool(HIDE_KEY_HINT, false);
    }

    public static void hideKeyHint(boolean v) {
        putBool(HIDE_KEY_HINT, v);
    }

    public static boolean soundOnKeyPress() {
        return getBool(SOUND_ON_KEYPRESS, false);
    }

    public static void soundOnKeyPress(boolean v) {
        putBool(SOUND_ON_KEYPRESS, v);
    }

    // ---- ★ 2026-10-26 按键反馈三态（替代上面那两个布尔的判断语义）----

    /**
     * 读三态；老版本只有布尔开关时做一次迁移。
     *
     * <p>迁移规则：用户**显式**关掉过（key 存在且为 false）⇒ never，
     * 这样「我明明关了还在振」的老问题不会在升级后继续存在；
     * 没动过（key 不存在）⇒ follow，保持主题原有的手感。
     */
    private static String readMode(String modeKey, String legacyBoolKey) {
        SharedPreferences p = pref();
        String v = p.getString(modeKey, null);
        if (v != null) return v;
        String migrated = (p.contains(legacyBoolKey) && !p.getBoolean(legacyBoolKey, false))
                ? FB_NEVER : FB_FOLLOW;
        // 顺手落库：否则设置页的 ListPreference 会显示自己的 defaultValue，
        // 和摘要里算出来的有效值对不上（一个显示「跟随主题」，一个说「已关闭」）。
        p.edit().putString(modeKey, migrated).apply();
        return migrated;
    }

    /**
     * 把旧布尔开关一次性迁移成三态。
     *
     * <p>必须在 {@code setPreferencesFromResource} **之前**调用：ListPreference 在 bind 时
     * 就把当前值缓存进 {@code mValue} 了，迁移晚了会让单选项和摘要各说一套。
     */
    public static void migrateFeedbackModes() {
        readMode(VIBRATE_MODE, VIBRATE_ON_KEY_PRESS);
        readMode(SOUND_MODE, SOUND_ON_KEYPRESS);
    }

    public static String vibrateMode() {
        return readMode(VIBRATE_MODE, VIBRATE_ON_KEY_PRESS);
    }

    public static void vibrateMode(String v) {
        putString(VIBRATE_MODE, v);
    }

    public static String soundMode() {
        return readMode(SOUND_MODE, SOUND_ON_KEYPRESS);
    }

    public static void soundMode(String v) {
        putString(SOUND_MODE, v);
    }

    /**
     * 振动总闸。{@code style} 传当前按键的 KeyStyle（可为 null ⇒ 只按三态判断）。
     *
     * <p>所有会振动的路径（按下 / 长按 / 重复 / 滑动重复）都必须过这一道，
     * 否则「关闭振动」又会漏出主题样式里配的那一份。
     */
    public static boolean shouldVibrate(com.osfans.trime.theme.KeyStyle style) {
        String m = vibrateMode();
        if (FB_NEVER.equals(m)) return false;
        if (FB_ALWAYS.equals(m)) return true;
        return style != null && style.isVibrationEnabled();
    }

    /** 长按重复时是否振动：主闸通过，或「没被彻底关掉 且 勾了重复振动」。 */
    public static boolean shouldVibrateOnRepeat(com.osfans.trime.theme.KeyStyle style) {
        if (shouldVibrate(style)) return true;
        return !FB_NEVER.equals(vibrateMode()) && vibrateOnKeyRepeat();
    }

    /** 声音总闸，语义同 {@link #shouldVibrate}。重复时也走这一个（声音没有单独的重复开关）。 */
    public static boolean shouldSound(com.osfans.trime.theme.KeyStyle style) {
        String m = soundMode();
        if (FB_NEVER.equals(m)) return false;
        if (FB_ALWAYS.equals(m)) return true;
        return style != null && style.isSoundEnabled();
    }

    public static int soundVolume() {
        return getInt(KEY_SOUND_VOLUME, DEF_VOLUME);
    }

    public static void soundVolume(int v) {
        putInt(KEY_SOUND_VOLUME, v);
    }

    public static boolean useCustomSoundEffect() {
        return getBool(USE_CUSTOM_SOUND_EFFECT, false);
    }

    public static void useCustomSoundEffect(boolean v) {
        putBool(USE_CUSTOM_SOUND_EFFECT, v);
    }

    public static String customSoundEffectName() {
        return getString(CUSTOM_SOUND_EFFECT_NAME, "");
    }

    public static void customSoundEffectName(String v) {
        putString(CUSTOM_SOUND_EFFECT_NAME, v);
    }

    public static boolean vibrateOnKeyPress() {
        return getBool(VIBRATE_ON_KEY_PRESS, false);
    }

    public static void vibrateOnKeyPress(boolean v) {
        putBool(VIBRATE_ON_KEY_PRESS, v);
    }

    public static boolean vibrateOnKeyRelease() {
        return getBool(VIBRATE_ON_KEY_RELEASE, false);
    }

    public static void vibrateOnKeyRelease(boolean v) {
        putBool(VIBRATE_ON_KEY_RELEASE, v);
    }

    public static boolean vibrateOnKeyRepeat() {
        return getBool(VIBRATE_ON_KEY_REPEAT, false);
    }

    public static void vibrateOnKeyRepeat(boolean v) {
        putBool(VIBRATE_ON_KEY_REPEAT, v);
    }

    /** 系统默认 = -1 */
    public static int vibrationDuration() {
        return getInt(VIBRATION_DURATION, DEF_VIBRATION_DURATION);
    }

    public static void vibrationDuration(int v) {
        putInt(VIBRATION_DURATION, v);
    }

    /** 系统默认 = -1 */
    public static int vibrationAmplitude() {
        return getInt(VIBRATION_AMPLITUDE, DEF_VIBRATION_AMPLITUDE);
    }

    public static void vibrationAmplitude(int v) {
        putInt(VIBRATION_AMPLITUDE, v);
    }

    public static boolean speakOnKeyPress() {
        return getBool(SPEAK_ON_KEYPRESS, false);
    }

    public static void speakOnKeyPress(boolean v) {
        putBool(SPEAK_ON_KEYPRESS, v);
    }

    public static boolean speakOnCommit() {
        return getBool(SPEAK_ON_COMMIT, false);
    }

    public static void speakOnCommit(boolean v) {
        putBool(SPEAK_ON_COMMIT, v);
    }

    public static boolean popupOnKeyPress() {
        return getBool(POPUP_ON_KEY_PRESS, false);
    }

    public static void popupOnKeyPress(boolean v) {
        putBool(POPUP_ON_KEY_PRESS, v);
    }

    public static boolean expandKeypressArea() {
        return getBool(EXPAND_KEYPRESS_AREA, false);
    }

    public static void expandKeypressArea(boolean v) {
        putBool(EXPAND_KEYPRESS_AREA, v);
    }

    /** dp */
    public static int keySwipeTravel() {
        return getInt(KEY_SWIPE_TRAVEL, DEF_SWIPE_TRAVEL);
    }

    public static void keySwipeTravel(int v) {
        putInt(KEY_SWIPE_TRAVEL, v);
    }

    /** 禁用 = -1 */
    public static int keySwipeVelocity() {
        return getInt(KEY_SWIPE_VELOCITY, DEF_SWIPE_VELOCITY);
    }

    public static void keySwipeVelocity(int v) {
        putInt(KEY_SWIPE_VELOCITY, v);
    }

    /**
     * 主题 key 样式里配的长按延时（毫秒）。读不到回 KeyStyle 自己的默认 1000。
     * 设置页用它给滑杆做初始值，也用于「跟随主题」时的显示。
     */
    public static int themeLongClickTime() {
        try {
            return ThemeManager.getStyle().getStyle("key").getInt("long_click_time", 1000);
        } catch (Throwable t) {
            return 1000;
        }
    }

    /** 主题 key 样式里配的重复按键间隔（毫秒）。读不到回 KeyStyle 默认 200。 */
    public static int themeRepeatInterval() {
        try {
            return ThemeManager.getStyle().getStyle("key").getInt("repeat_click_time", 200);
        } catch (Throwable t) {
            return 200;
        }
    }

    /**
     * 主题 key 样式里到底有没有开振动 / 声音。
     *
     * <p>设置页把它写进摘要里 —— 「声音」以前最大的问题就是看不出到底生效没有：
     * 主题没配 sound_effect 时回落到系统点击音，而系统「触摸音效」关着就完全没声，
     * 用户无从判断。现在摘要直接告诉他是「主题配了」还是「主题没配」。
     */
    public static boolean themeVibrateEnabled() {
        try {
            return ThemeManager.getStyle().getStyle("key").get("vibration_enabled").toboolean();
        } catch (Throwable t) {
            return false;
        }
    }

    public static boolean themeSoundEnabled() {
        try {
            return ThemeManager.getStyle().getStyle("key").get("sound_enabled").toboolean();
        } catch (Throwable t) {
            return false;
        }
    }

    /** ms */
    public static int keyLongPressTimeout() {
        // 跟随主题 ⇒ -1（KeyStyle 见 -1 就去读样式本身的值）
        if (followLongPressTimeout()) return -1;
        return getInt(KEY_LONG_PRESS_TIMEOUT, themeLongClickTime());
    }

    public static void keyLongPressTimeout(int v) {
        putInt(KEY_LONG_PRESS_TIMEOUT, v);
    }

    /** ms */
    public static int keyRepeatInterval() {
        if (followRepeatInterval()) return -1;
        return getInt(KEY_REPEAT_INTERVAL, themeRepeatInterval());
    }

    public static boolean followLongPressTimeout() {
        return getBool(FOLLOW_LONG_PRESS_TIMEOUT, true);
    }

    public static void followLongPressTimeout(boolean v) {
        putBool(FOLLOW_LONG_PRESS_TIMEOUT, v);
    }

    public static boolean followRepeatInterval() {
        return getBool(FOLLOW_REPEAT_INTERVAL, true);
    }

    public static void followRepeatInterval(boolean v) {
        putBool(FOLLOW_REPEAT_INTERVAL, v);
    }

    public static void keyRepeatInterval(int v) {
        putInt(KEY_REPEAT_INTERVAL, v);
    }

    /** ms */
    public static int keyDoubleTapTimeout() {
        return getInt(KEY_DOUBLE_TAP_TIMEOUT, DEF_DOUBLE_TAP_TIMEOUT);
    }

    public static void keyDoubleTapTimeout(int v) {
        putInt(KEY_DOUBLE_TAP_TIMEOUT, v);
    }

    /** dp */
    public static int keySlideStepSize() {
        return getInt(KEY_SLIDE_STEP_SIZE, DEF_SLIDE_STEP_SIZE);
    }

    public static void keySlideStepSize(int v) {
        putInt(KEY_SLIDE_STEP_SIZE, v);
    }

    /** 0=从不 1=横向 2=总是 */
    public static int horizontalCandidateMode() {
        return getInt(HORIZONTAL_CANDIDATE_MODE, 0);
    }

    public static void horizontalCandidateMode(int v) {
        putInt(HORIZONTAL_CANDIDATE_MODE, v);
    }

    public static int maxSpanCount() {
        return getInt(MAX_SPAN_COUNT, DEF_MAX_SPAN_COUNT);
    }

    public static void maxSpanCount(int v) {
        putInt(MAX_SPAN_COUNT, v);
    }

    public static int maxSpanCountLandscape() {
        return getInt(MAX_SPAN_COUNT_LANDSCAPE, DEF_MAX_SPAN_COUNT_LANDSCAPE);
    }

    public static void maxSpanCountLandscape(int v) {
        putInt(MAX_SPAN_COUNT_LANDSCAPE, v);
    }

    public static boolean hookCtrlA() {
        return getBool(HOOK_CTRL_A, false);
    }

    public static void hookCtrlA(boolean v) {
        putBool(HOOK_CTRL_A, v);
    }

    public static boolean hookCtrlCV() {
        return getBool(HOOK_CTRL_CV, false);
    }

    public static void hookCtrlCV(boolean v) {
        putBool(HOOK_CTRL_CV, v);
    }

    public static boolean hookCtrlLR() {
        return getBool(HOOK_CTRL_LR, false);
    }

    public static void hookCtrlLR(boolean v) {
        putBool(HOOK_CTRL_LR, v);
    }

    public static boolean hookCtrlZY() {
        return getBool(HOOK_CTRL_ZY, false);
    }

    public static void hookCtrlZY(boolean v) {
        putBool(HOOK_CTRL_ZY, v);
    }

    public static boolean hookShiftSpace() {
        return getBool(HOOK_SHIFT_SPACE, false);
    }

    public static void hookShiftSpace(boolean v) {
        putBool(HOOK_SHIFT_SPACE, v);
    }

    public static boolean hookShiftNum() {
        return getBool(HOOK_SHIFT_NUM, false);
    }

    public static void hookShiftNum(boolean v) {
        putBool(HOOK_SHIFT_NUM, v);
    }

    public static boolean hookShiftSymbol() {
        return getBool(HOOK_SHIFT_SYMBOL, false);
    }

    public static void hookShiftSymbol(boolean v) {
        putBool(HOOK_SHIFT_SYMBOL, v);
    }

    public static boolean hookShiftArrow() {
        return getBool(HOOK_SHIFT_ARROW, true);
    }

    public static void hookShiftArrow(boolean v) {
        putBool(HOOK_SHIFT_ARROW, v);
    }

    /**
     * 同文 hookShiftLock：true=**允许**双击 Shift 锁定大写；false=禁用双击锁定。
     * 中文兔 里 Shift 的双击锁定本就由主题键的 {@code shift_lock: "double"} 驱动
     * （同文 KeyView.kt:243 的语义同样如此），所以这里默认 true 以保持既有行为不变。
     */
    public static boolean hookShiftLock() {
        return getBool(HOOK_SHIFT_LOCK, true);
    }

    public static void hookShiftLock(boolean v) {
        putBool(HOOK_SHIFT_LOCK, v);
    }
}
