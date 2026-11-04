/*
 * SPDX-FileCopyrightText: 2025 Rime community
 * SPDX-License-Identifier: GPL-3.0-or-later
 */
package com.osfans.trime;

import android.content.SharedPreferences;
import android.os.Bundle;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.preference.EditTextPreference;
import androidx.preference.ListPreference;
import androidx.preference.Preference;
import androidx.preference.PreferenceFragmentCompat;
import androidx.preference.SeekBarPreference;
import androidx.preference.SwitchPreference;

/**
 * 「虚拟键盘」设置页（搬自同文输入法的同名偏好页）。
 *
 * <p>控件直接读写 {@link KeyboardPrefs} 用的同一份 SharedPreferences（默认 preference store），
 * 因此设置即时生效（不涉及重建的项）或下次弹键盘时生效。</p>
 *
 * <p>长按延时 / 重复间隔这两项带「跟随主题」开关（默认开）：开着时读主题 key 样式里的
 * {@code long_click_time} / {@code repeat_click_time}，滑杆禁用并显示主题当前值；
 * 关掉开关后滑杆启用，起点就是主题的值，改的是自己的覆盖值。</p>
 */
public class KeyboardPrefFragment extends PreferenceFragmentCompat
        implements SharedPreferences.OnSharedPreferenceChangeListener {

    /**
     * 「同步状态」每秒刷新一次。
     *
     * <p>不这么做就得靠 logcat，而本机 vivo ROM 会把第三方应用日志整个滤掉 ——
     * 界面上这一行是唯一能看见「运行中 / 重试中 / 已暂停」的地方。
     */
    private final android.os.Handler mStatusHandler =
            new android.os.Handler(android.os.Looper.getMainLooper());
    private final Runnable mStatusTick = new Runnable() {
        @Override
        public void run() {
            refreshSyncStatus();
            mStatusHandler.postDelayed(this, 1000);
        }
    };

    private void refreshSyncStatus() {
        Preference p = findPreference("clip_sync_status");
        if (p == null) return;
        p.setSummary(ClipSyncManager.getStatusText());
    }

    @Override
    public void onCreatePreferences(@Nullable Bundle savedInstanceState, String rootKey) {
        // 先迁移旧布尔开关（振动/声音 → 三态），必须在 setPreferencesFromResource 之前
        KeyboardPrefs.migrateFeedbackModes();
        setPreferencesFromResource(R.xml.keyboard_prefs, rootKey);
        // ★ 2026-11-02：工具栏图标开关 —— 清单按「当前主题」动态生成（不同主题图标不同）
        setupToolbarIcons();

        // 滑杆的 0 值映射为「跟随」，其余显示实际值
        mapSeek(KeyboardPrefs.KEY_SOUND_VOLUME, "系统音量", 0);
        mapSeek(KeyboardPrefs.KEY_SWIPE_TRAVEL, "跟随默认（12dp）", 0);

        // 长按延时 / 重复间隔：跟随主题开关 + 读主题值的滑杆
        mapThemeSeek(KeyboardPrefs.KEY_LONG_PRESS_TIMEOUT, KeyboardPrefs.FOLLOW_LONG_PRESS_TIMEOUT);
        mapThemeSeek(KeyboardPrefs.KEY_REPEAT_INTERVAL, KeyboardPrefs.FOLLOW_REPEAT_INTERVAL);

        // ★ 2026-10-26 按键振动 / 声音：三态，摘要里直接写出「主题到底配没配」
        bindFeedbackMode(KeyboardPrefs.VIBRATE_MODE, KeyboardPrefs::vibrateMode,
                "振动", KeyboardPrefs::themeVibrateEnabled);
        bindFeedbackMode(KeyboardPrefs.SOUND_MODE, KeyboardPrefs::soundMode,
                "声音", KeyboardPrefs::themeSoundEnabled);

        // ★ 2026-10-22 剪贴板同步：轮询间隔摘要 + 配置回显 + 「立即同步」按钮
        setupClipSync();

        // ★ 2026-10-27 短信验证码：授权入口 + 关掉时立刻停监听
        setupSmsCode();
    }

    /**
     * ★ 2026-11-02：工具栏图标开关。
     *
     * <p>清单来自「当前主题」的 {@code toolbar.keys}（Q40 / 小鹤 各自不同），
     * 勾选结果按 {@code toolbar_icons_enabled_<主题>} 分别落库。这样小鹤主题不会再出现
     * 「设置里有、主题里却没有」的图标，主题自定义的图标（如小鹤的 TB_calc）也能正常开关。</p>
     */
    private void setupToolbarIcons() {
        androidx.preference.MultiSelectListPreference pref =
                findPreference("toolbar_icons_enabled");
        if (pref == null) return;
        final String theme = Config.getTheme();
        final java.util.List<String> ids = com.osfans.trime.candidate.ToolbarView.getToolbarIconIds();
        if (ids.isEmpty()) {
            pref.setEnabled(false);
            pref.setSummary("暂时读不到主题工具栏（请先弹一次键盘，再进这里）");
            return;
        }
        CharSequence[] entries = new CharSequence[ids.size()];
        CharSequence[] values = new CharSequence[ids.size()];
        for (int i = 0; i < ids.size(); i++) {
            entries[i] = KeyboardPrefs.toolbarIconName(ids.get(i));
            values[i] = ids.get(i);
        }
        pref.setKey(KeyboardPrefs.toolbarIconsKey(theme));
        pref.setEntries(entries);
        pref.setEntryValues(values);
        pref.setTitle("工具栏图标（" + theme + "）");
        // 首次：该主题现有的图标全部勾上（与默认「全显示」一致）
        KeyboardPrefs.ensureToolbarIconsDefault(theme, new java.util.HashSet<>(ids));
        java.util.Set<String> enabled = KeyboardPrefs.toolbarIconsEnabled(theme);
        pref.setValues(enabled != null ? new java.util.HashSet<>(enabled)
                : new java.util.HashSet<>(ids));

        // ★ 2026-11-02：排序入口 —— 进入拖动排序页（顺序按当前主题分别存）
        androidx.preference.Preference orderPref = findPreference("toolbar_icons_order");
        if (orderPref != null) {
            orderPref.setOnPreferenceClickListener(p -> {
                try {
                    startActivity(new android.content.Intent(requireContext(),
                            ToolbarIconOrderActivity.class));
                } catch (Throwable t) {
                    android.widget.Toast.makeText(requireContext(),
                            "无法打开排序页：" + t, android.widget.Toast.LENGTH_SHORT).show();
                }
                return true;
            });
        }
    }

    /**
     * ★ 2026-10-27 短信验证码设置项。
     *
     * <p>两件事：
     * <ol>
     *   <li>「授权读取短信」这一行点击 → 走 {@link SmsPermissionActivity} 弹系统权限框
     *       （输入法是 Service，没法自己 requestPermissions）；</li>
     *   <li>开关关掉时立刻停掉正在跑的 ContentObserver，不用等下次切输入框。</li>
     * </ol>
     */
    private void setupSmsCode() {
        Preference perm = findPreference("sms_code_permission");
        if (perm != null) {
            perm.setOnPreferenceClickListener(p -> {
                try {
                    startActivity(new android.content.Intent(requireContext(),
                            SmsPermissionActivity.class));
                } catch (Throwable t) {
                    android.widget.Toast.makeText(requireContext(),
                            "无法打开权限页：" + t, android.widget.Toast.LENGTH_SHORT).show();
                }
                return true;
            });
            refreshSmsPermissionSummary();
        }
        // ★ 2026-10-27：通知使用权 —— vivo 在 provider 层隐藏验证码短信，必须靠通知兜底
        Preference notif = findPreference("sms_notification_access");
        if (notif != null) {
            notif.setOnPreferenceClickListener(p -> {
                try {
                    startActivity(new android.content.Intent(
                            android.provider.Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS));
                } catch (Throwable t) {
                    android.widget.Toast.makeText(requireContext(),
                            "无法打开通知使用权页面：" + t, android.widget.Toast.LENGTH_SHORT).show();
                }
                return true;
            });
            refreshSmsNotifSummary();
        }
        SwitchPreference sw = findPreference(KeyboardPrefs.SMS_CODE_FILL);
        if (sw != null) {
            sw.setOnPreferenceChangeListener((preference, newValue) -> {
                if (!Boolean.TRUE.equals(newValue)) {
                    SmsCodeReader.get().stop();
                }
                return true;
            });
        }
    }

    /**
     * 剪贴板同步（{@link ClipSyncManager}）的设置项绑定。
     *
     * <p>这几项都是「下次轮询/下次同步时读 pref」的，不需要重建键盘，所以只做摘要回显。
     */
    private void setupClipSync() {
        // 轮询间隔：ms 换算成秒更直观（滑杆 1~60 秒）
        SeekBarPreference interval = findPreference(KeyboardPrefs.CLIP_SYNC_INTERVAL);
        if (interval != null) {
            interval.setMin(1000);
            interval.setSummaryProvider(p -> {
                int v = getPreferenceManager().getSharedPreferences()
                        .getInt(KeyboardPrefs.CLIP_SYNC_INTERVAL, KeyboardPrefs.DEF_CLIP_SYNC_INTERVAL);
                return String.format("每 %.1f 秒查一次服务器", v / 1000f);
            });
        }
        // 地址 / 用户名：摘要直接回显当前值（没配就提示）
        bindTextSummary(KeyboardPrefs.CLIP_SYNC_URL, "未配置");
        bindTextSummary(KeyboardPrefs.CLIP_SYNC_USER, "未设置");
        EditTextPreference pass = findPreference(KeyboardPrefs.CLIP_SYNC_PASSWORD);
        if (pass != null) {
            pass.setSummaryProvider(p -> {
                String v = getPreferenceManager().getSharedPreferences()
                        .getString(KeyboardPrefs.CLIP_SYNC_PASSWORD, "");
                return v == null || v.isEmpty() ? "未设置" : "已保存（" + v.length() + " 位）";
            });
        }
        // 立即同步：不等轮询，马上拉一次
        Preference now = findPreference("clip_sync_now");
        if (now != null) {
            now.setOnPreferenceClickListener(p -> {
                ClipSyncManager.init(requireContext());
                ClipSyncManager.syncNow();
                refreshSyncStatus();
                android.widget.Toast.makeText(requireContext(),
                        "已触发同步，看上方「同步状态」",
                        android.widget.Toast.LENGTH_SHORT).show();
                return true;
            });
        }
    }

    /**
     * 按键振动 / 声音的三态摘要。
     *
     * <p>关键是「跟随主题」这一档要把主题的真实状态写出来 —— 以前用户根本没法判断
     * 主题到底配没配声音（主题没配 sound_effect 时会回落到系统点击音，系统「触摸音效」
     * 关着就彻底没声，看起来像开关坏了）。
     *
     * @param modeKey    三态存值 key
     * @param modeGetter 读当前有效三态（含旧布尔开关的迁移推断）
     * @param what       「振动」/「声音」，拼句子用
     * @param themeHas   主题 key 样式里有没有开这项
     */
    private void bindFeedbackMode(String modeKey,
                                  java.util.function.Supplier<String> modeGetter,
                                  String what,
                                  java.util.function.BooleanSupplier themeHas) {
        ListPreference p = findPreference(modeKey);
        if (p == null) return;
        p.setSummaryProvider(pref -> {
            String m = modeGetter.get();
            if (KeyboardPrefs.FB_NEVER.equals(m)) {
                return "已关闭：任何按键都不" + (what.equals("振动") ? "振动" : "出声");
            }
            if (KeyboardPrefs.FB_ALWAYS.equals(m)) {
                return "所有按键都" + (what.equals("振动") ? "振动" : "出声") + "（无视主题样式）";
            }
            boolean has = themeHas.getAsBoolean();
            return has
                    ? "跟随主题：当前主题的 key 样式已开启" + what
                    : "跟随主题：当前主题的 key 样式没有配置" + what + "，按键不会"
                            + (what.equals("振动") ? "振动" : "出声");
        });
    }

    private void bindTextSummary(String key, String emptyText) {
        EditTextPreference p = findPreference(key);
        if (p == null) return;
        p.setSummaryProvider(pref -> {
            String v = getPreferenceManager().getSharedPreferences().getString(key, "");
            return v == null || v.trim().isEmpty() ? emptyText : v.trim();
        });
    }

    /** seekbar 存储值 <follow 时显示 followText，否则显示「值 + 单位」。 */
    private void mapSeek(String key, String followText, int followValue) {
        SeekBarPreference p = findPreference(key);
        if (p == null) return;
        p.setMin(0);
        p.setSummaryProvider(preference -> {
            int v = getPreferenceManager().getSharedPreferences().getInt(key, followValue);
            if (v <= followValue) return followText;
            String unit = key.equals(KeyboardPrefs.KEY_SOUND_VOLUME) ? "%"
                    : key.equals(KeyboardPrefs.KEY_SWIPE_TRAVEL) ? "dp" : "ms";
            return v + " " + unit;
        });
    }

    /**
     * 长按延时 / 重复间隔。
     *
     * <p>「跟随主题」开着（默认）⇒ 把滑杆的存值同步成主题当前值（这样滑杆位置=主题值，
     * 关掉开关时起点也正是主题值），滑杆禁用，摘要写「跟随主题（xxx ms）」。
     * 关掉 ⇒ 滑杆启用，摘要写「xxx ms（已覆盖主题 xxx ms）」。</p>
     */
    private void mapThemeSeek(String key, String followKey) {
        SeekBarPreference p = findPreference(key);
        if (p == null) return;
        final int themeValue = themeValueOf(key);
        // 同步滑杆存值（setValue 会落库；此时 listener 还没注册，不会触发重建）
        p.setValue(themeValue);
        p.setSummaryProvider(preference -> {
            boolean follow = getPreferenceManager().getSharedPreferences()
                    .getBoolean(followKey, true);
            int v = getPreferenceManager().getSharedPreferences().getInt(key, themeValue);
            return follow ? "跟随主题（当前 " + v + " ms）" : v + " ms（已覆盖主题 " + themeValue + " ms）";
        });
        // 跟随开关：拨动时同步滑杆可用性 + 摘要
        SwitchPreference sw = findPreference(followKey);
        if (sw != null) {
            sw.setOnPreferenceChangeListener((preference, newValue) -> {
                boolean follow = Boolean.TRUE.equals(newValue);
                p.setEnabled(!follow);
                return true;
            });
            p.setEnabled(!getPreferenceManager().getSharedPreferences()
                    .getBoolean(followKey, true));
        }
    }

    private int themeValueOf(String key) {
        return key.equals(KeyboardPrefs.KEY_LONG_PRESS_TIMEOUT)
                ? KeyboardPrefs.themeLongClickTime()
                : KeyboardPrefs.themeRepeatInterval();
    }

    @Override
    public void onResume() {
        super.onResume();
        getPreferenceManager().getSharedPreferences()
                .registerOnSharedPreferenceChangeListener(this);
        mStatusHandler.post(mStatusTick);
        // ★ 2026-10-27：从系统权限框回来时刷新「授权读取短信」那一行的摘要
        refreshSmsPermissionSummary();
        refreshSmsNotifSummary();
    }

    /** 通知使用权状态。 */
    private void refreshSmsNotifSummary() {
        Preference p = findPreference("sms_notification_access");
        if (p == null) return;
        android.content.Context c = getContext();
        if (c == null) return;
        p.setSummary(SmsNotificationListener.isEnabled(c)
                ? "已开启。读库拿不到验证码时（vivo 等机型），改从短信通知里取"
                : "未开启 —— 点这里去系统设置里勾选「中文兔」。vivo 等机型不开这个功能不工作");
    }

    /** 权限状态直接写进 summary（Preference.notifyChanged 是 protected，用不了 provider 那条路）。 */
    private void refreshSmsPermissionSummary() {
        Preference perm = findPreference("sms_code_permission");
        if (perm == null) return;
        android.content.Context c = getContext();
        if (c == null) return;
        perm.setSummary(SmsCodeReader.isPermitted(c)
                ? "已授权。只读最近 10 分钟内的验证码短信，纯本地解析，不联网、不保存"
                : "未授权 —— 点这里授予「读取短信」权限，否则本功能不会工作");
    }

    @Override
    public void onPause() {
        super.onPause();
        getPreferenceManager().getSharedPreferences()
                .unregisterOnSharedPreferenceChangeListener(this);
        mStatusHandler.removeCallbacks(mStatusTick);
    }

    @Override
    public void onSharedPreferenceChanged(SharedPreferences sp, String key) {
        // 需要重建输入视图的项：键盘没弹起来就跳过，下次弹键盘自然按新值生效
        boolean recreate = false;
        for (String k : KeyboardPrefs.RECREATE_KEYS) {
            if (k.equals(key)) {
                recreate = true;
                break;
            }
        }
        // ★ 2026-11-02：工具栏图标按主题动态键（toolbar_icons_enabled_<主题>），前缀匹配
        if (!recreate && key != null && key.startsWith(KeyboardPrefs.TOOLBAR_ICONS_PREFIX)) {
            recreate = true;
        }
        if (recreate) {
            TrimeService service = TrimeService.getInstance();
            if (service != null && service.getRootInputView() != null) {
                service.getRootInputView().setTheme(Config.getTheme());
            }
        }
    }
}
