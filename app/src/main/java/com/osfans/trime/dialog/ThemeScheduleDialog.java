/*
 * SPDX-FileCopyrightText: 2015 - 2026 Rime community
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package com.osfans.trime.dialog;

import android.app.AlertDialog;
import android.app.TimePickerDialog;
import android.content.Context;
import android.graphics.Typeface;
import android.text.TextUtils;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import com.osfans.trime.Config;
import com.osfans.trime.TrimeService;
import com.osfans.trime.theme.ThemeManager;
import com.osfans.trime.theme.ThemeSchedule;

import java.io.File;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/**
 * ★ 2026-10-28 本地定制：「定时换主题 / 配色」设置界面。
 *
 * <p>两个时段（浅色 / 深色），每个时段各选「主题 + 配色（样式）」。
 * 到点由 {@link ThemeSchedule} 负责真正切换。
 *
 * <p>做成「点一行改一项、改完立刻存」而不是「填完点确定」：这个对话框里的每一项
 * 都是独立偏好，没有「取消」语义，逐项保存反而不容易丢配置。
 */
public class ThemeScheduleDialog {
    private final Context mContext;
    private final AlertDialog.Builder mBuilder;
    private AlertDialog mDialog;
    private LinearLayout mContent;

    public ThemeScheduleDialog(Context context) {
        mContext = context;
        mBuilder = new AlertDialog.Builder(context, ThemeManager.getDialogTheme())
                .setTitle("定时换主题")
                .setNegativeButton(android.R.string.cancel, null);
    }

    public void show() {
        mContent = new LinearLayout(mContext);
        mContent.setOrientation(LinearLayout.VERTICAL);
        int pad = dp(16);
        mContent.setPadding(pad, dp(8), pad, dp(8));
        ScrollView sv = new ScrollView(mContext);
        sv.addView(mContent);
        mBuilder.setView(sv);
        mDialog = mBuilder.create();
        mDialog.show();
        refresh();
    }

    // ---------------- 界面构建 ----------------

    private void refresh() {
        if (mContent == null) return;
        mContent.removeAllViews();

        final boolean on = ThemeSchedule.isEnabled();
        addRow("定时切换", on ? "已开启" : "已关闭", v -> {
            if (!on && !ThemeSchedule.isConfigured()) {
                // 第一次开启：默认「当前主题的当前配色」当浅色，
                // 再自动挑一个带「深色」字样的配色当深色，省得用户从头配。
                presetDefaults();
            }
            ThemeSchedule.setEnabled(!on);
            refresh();
        });

        addRow("浅色时间", ThemeSchedule.getLightAt(), v -> pickTime(true));
        addRow("深色时间", ThemeSchedule.getDarkAt(), v -> pickTime(false));

        addRow("浅色主题", orDash(ThemeSchedule.getTheme(ThemeSchedule.SLOT_LIGHT)),
                v -> pickTheme(ThemeSchedule.SLOT_LIGHT));
        addRow("浅色配色", orDash(ThemeSchedule.getStyle(ThemeSchedule.SLOT_LIGHT)),
                v -> pickStyle(ThemeSchedule.SLOT_LIGHT));

        addRow("深色主题", orDash(ThemeSchedule.getTheme(ThemeSchedule.SLOT_DARK)),
                v -> pickTheme(ThemeSchedule.SLOT_DARK));
        addRow("深色配色", orDash(ThemeSchedule.getStyle(ThemeSchedule.SLOT_DARK)),
                v -> pickStyle(ThemeSchedule.SLOT_DARK));

        addRow("立即应用当前时段", "", v -> {
            if (!ThemeSchedule.isEnabled()) {
                toast("先打开「定时切换」");
                return;
            }
            if (!ThemeSchedule.isConfigured()) {
                toast("浅色/深色 的主题和配色都要选全");
                return;
            }
            TrimeService trime = TrimeService.getInstance();
            if (trime == null) {
                toast("输入法没在运行，弹出键盘后会自动生效");
                return;
            }
            ThemeSchedule.applyIfNeeded(trime, true);
            toast("已切到「" + slotLabel() + "」");
        });

        // 状态提示
        TextView status = new TextView(mContext);
        String slot = ThemeSchedule.slotNow();
        status.setText("当前时段：" + (slot == null ? "未启用" : slotLabel())
                + "\n下次切换：" + ThemeSchedule.nextBoundaryLabel()
                + "\n\n提示：深色区间是「深色时间 → 浅色时间」，支持跨零点"
                + "（如 22:00 深、06:00 浅）。");
        status.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
        status.setPadding(0, dp(12), 0, 0);
        mContent.addView(status);

        // ★ 改完任何一项都重排一次闹钟：不然刚把 20:00 改成 21:00，
        //   定时器还按旧时间挂着，到 20:00 白切一次。
        TrimeService trime = TrimeService.getInstance();
        if (trime != null) trime.scheduleThemeSwitch();
    }

    private String slotLabel() {
        return ThemeSchedule.SLOT_DARK.equals(ThemeSchedule.slotNow()) ? "深色" : "浅色";
    }

    private void addRow(String label, String value, View.OnClickListener l) {
        LinearLayout row = new LinearLayout(mContext);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setPadding(0, dp(14), 0, dp(14));
        row.setClickable(true);
        row.setOnClickListener(l);

        TextView tv = new TextView(mContext);
        tv.setText(label);
        tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 16);
        row.addView(tv, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        TextView vv = new TextView(mContext);
        vv.setText(value);
        vv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 16);
        vv.setTextColor(0xff2f7fff);
        vv.setMaxLines(1);
        vv.setEllipsize(TextUtils.TruncateAt.END);
        vv.setGravity(Gravity.END);
        LinearLayout.LayoutParams lp =
                new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.leftMargin = dp(12);
        row.addView(vv, lp);

        mContent.addView(row, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
    }

    // ---------------- 各行的编辑动作 ----------------

    private void pickTime(boolean light) {
        String cur = light ? ThemeSchedule.getLightAt() : ThemeSchedule.getDarkAt();
        int h = 9, m = 0;
        try {
            String[] a = cur.split(":");
            h = Integer.parseInt(a[0].trim());
            m = Integer.parseInt(a[1].trim());
        } catch (Throwable ignore) {
        }
        final boolean isLight = light;
        new TimePickerDialog(mContext, (view, hh, mm) -> {
            String v = String.format(java.util.Locale.US, "%02d:%02d", hh, mm);
            if (isLight) ThemeSchedule.setLightAt(v);
            else ThemeSchedule.setDarkAt(v);
            refresh();
        }, h, m, true).show();
    }

    private void pickTheme(String slot) {
        final String[] themes = Config.getThemes();
        if (themes == null || themes.length == 0) {
            toast("没有找到主题");
            return;
        }
        final String cur = ThemeSchedule.getTheme(slot);
        int checked = Arrays.asList(themes).indexOf(cur);
        new AlertDialog.Builder(mContext, ThemeManager.getDialogTheme())
                .setTitle("选择主题")
                .setSingleChoiceItems(themes, checked, (d, which) -> {
                    d.dismiss();
                    String t = themes[which];
                    ThemeSchedule.setTheme(slot, t);
                    // 换主题后原来的配色可能不存在 ⇒ 自动挑一个（深色优先带「深色」字样的）
                    if (!styleExists(t, ThemeSchedule.getStyle(slot))) {
                        ThemeSchedule.setStyle(slot, autoPickStyle(t, slot));
                    }
                    refresh();
                })
                .setNegativeButton(android.R.string.cancel, null)
                .show();
    }

    private void pickStyle(String slot) {
        String theme = ThemeSchedule.getTheme(slot);
        if (TextUtils.isEmpty(theme)) {
            toast("先选主题");
            return;
        }
        final String[] styles = stylesOf(theme);
        if (styles.length == 0) {
            toast("这个主题没有样式");
            return;
        }
        final String cur = ThemeSchedule.getStyle(slot);
        int checked = Arrays.asList(styles).indexOf(cur);
        new AlertDialog.Builder(mContext, ThemeManager.getDialogTheme())
                .setTitle("选择配色（" + theme + "）")
                .setSingleChoiceItems(styles, checked, (d, which) -> {
                    d.dismiss();
                    ThemeSchedule.setStyle(slot, styles[which]);
                    refresh();
                })
                .setNegativeButton(android.R.string.cancel, null)
                .show();
    }

    // ---------------- 工具 ----------------

    /** 首次开启时的默认值：浅色 = 当前主题+当前配色；深色 = 同主题下带「深色」的配色。 */
    private void presetDefaults() {
        String theme = Config.getTheme();
        String style = Config.getStyle();
        ThemeSchedule.setTheme(ThemeSchedule.SLOT_LIGHT, theme);
        ThemeSchedule.setStyle(ThemeSchedule.SLOT_LIGHT, style);

        ThemeSchedule.setTheme(ThemeSchedule.SLOT_DARK, theme);
        ThemeSchedule.setStyle(ThemeSchedule.SLOT_DARK, autoPickStyle(theme, ThemeSchedule.SLOT_DARK));
    }

    /**
     * 在主题里挑一个合适的配色。
     *
     * <p>深色时段优先挑「和浅色同名的深色版」—— 浅色是「默认」就找「默认  •  深色」。
     * 早期版本直接取第一个带「深色」的（按字母序是「Gboard  •  深色」），
     * 结果浅色深色长得完全不像，用户还得手动改一遍。
     */
    private String autoPickStyle(String theme, String slot) {
        String[] styles = stylesOf(theme);
        if (styles.length == 0) return "";
        if (ThemeSchedule.SLOT_DARK.equals(slot)) {
            String light = ThemeSchedule.getStyle(ThemeSchedule.SLOT_LIGHT);
            if (!TextUtils.isEmpty(light)) {
                for (String s : styles) {
                    if (!s.equals(light) && isDarkStyle(s) && baseOfStyle(s).equals(light)) {
                        return s;
                    }
                }
            }
            for (String s : styles) {
                if (isDarkStyle(s)) return s;
            }
        }
        return styles[0];
    }

    /** 这个配色是不是「深色版」。 */
    private static boolean isDarkStyle(String s) {
        if (TextUtils.isEmpty(s)) return false;
        String low = s.toLowerCase(java.util.Locale.US);
        return s.contains("深色") || s.contains("夜间") || low.contains("dark") || low.contains("night");
    }

    /** 「默认  •  深色」→「默认」；没有深色后缀就原样返回。 */
    private static String baseOfStyle(String s) {
        int i = s.indexOf('•');
        if (i > 0) return s.substring(0, i).trim();
        String low = s.toLowerCase(java.util.Locale.US);
        int j = low.indexOf("dark");
        if (j <= 0) j = low.indexOf("night");
        if (j > 0) return s.substring(0, j).replaceAll("[_\\-\\s]+$", "").trim();
        return s;
    }

    private boolean styleExists(String theme, String style) {
        if (TextUtils.isEmpty(style)) return false;
        return Arrays.asList(stylesOf(theme)).contains(style);
    }

    /** 列出某个主题下所有样式目录（必须含 main.lua）。 */
    public static String[] stylesOf(String theme) {
        if (TextUtils.isEmpty(theme)) return new String[0];
        File dir = new File(Config.getThemeDir(theme), "styles");
        String[] list = dir.list((d, name) -> new File(d, name + "/main.lua").exists());
        if (list == null) return new String[0];
        List<String> l = new ArrayList<>(Arrays.asList(list));
        java.util.Collections.sort(l);
        return l.toArray(new String[0]);
    }

    private static String orDash(String s) {
        return TextUtils.isEmpty(s) ? "未设置" : s;
    }

    private int dp(int v) {
        return (int) (v * mContext.getResources().getDisplayMetrics().density + 0.5f);
    }

    private void toast(String s) {
        Toast.makeText(mContext, s, Toast.LENGTH_SHORT).show();
    }
}
