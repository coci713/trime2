/*
 * SPDX-FileCopyrightText: 2025 Rime community
 * SPDX-License-Identifier: GPL-3.0-or-later
 */
package com.osfans.trime;

import android.content.SharedPreferences;
import android.os.Bundle;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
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

    @Override
    public void onCreatePreferences(@Nullable Bundle savedInstanceState, String rootKey) {
        setPreferencesFromResource(R.xml.keyboard_prefs, rootKey);

        // 滑杆的 0 值映射为「跟随」，其余显示实际值
        mapSeek(KeyboardPrefs.KEY_SOUND_VOLUME, "系统音量", 0);
        mapSeek(KeyboardPrefs.KEY_SWIPE_TRAVEL, "跟随默认（12dp）", 0);

        // 长按延时 / 重复间隔：跟随主题开关 + 读主题值的滑杆
        mapThemeSeek(KeyboardPrefs.KEY_LONG_PRESS_TIMEOUT, KeyboardPrefs.FOLLOW_LONG_PRESS_TIMEOUT);
        mapThemeSeek(KeyboardPrefs.KEY_REPEAT_INTERVAL, KeyboardPrefs.FOLLOW_REPEAT_INTERVAL);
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
    }

    @Override
    public void onPause() {
        super.onPause();
        getPreferenceManager().getSharedPreferences()
                .unregisterOnSharedPreferenceChangeListener(this);
    }

    @Override
    public void onSharedPreferenceChanged(SharedPreferences sp, String key) {
        // 需要重建输入视图的项：键盘没弹起来就跳过，下次弹键盘自然按新值生效
        for (String k : KeyboardPrefs.RECREATE_KEYS) {
            if (k.equals(key)) {
                TrimeService service = TrimeService.getInstance();
                if (service != null && service.getRootInputView() != null) {
                    service.getRootInputView().setTheme(Config.getTheme());
                }
                break;
            }
        }
    }
}
