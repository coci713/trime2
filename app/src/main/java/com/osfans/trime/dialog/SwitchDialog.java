/*
 * SPDX-FileCopyrightText: 2015 - 2026 Rime community
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package com.osfans.trime.dialog;

import android.app.AlertDialog;
import android.content.Context;
import android.content.res.Configuration;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.os.IBinder;
import android.util.Log;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.Window;
import android.view.WindowManager;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import com.osfans.trime.core.Rime;
import com.osfans.trime.core.RimeConfig;
import com.osfans.trime.core.RimeSchema;
import com.osfans.trime.theme.ThemeManager;
import com.osfans.trime.util.Function;

import java.util.ArrayList;
import java.util.List;

/**
 * ★★ 2026-10-12 本地定制：方案开关面板
 *
 * <p>原来 Windows 键（{@code TB_menu} → {@code send = "Menu"} → {@code KEYCODE_MENU}）
 * 直接弹出「选择方案」列表。用户要求这里换成**当前方案的开关**
 * （wubi092.schema.yaml 里由 OpenCC 实现的 简体/繁体、字典/释义、注/音 等）。
 *
 * <p>现在的行为：Windows 键 ⇒ 本面板。每个开关一行，行内把该开关的**所有状态**并排画出来，
 * 当前生效的那个高亮；点某一项直接切到该项，点行的空白处循环切换。
 * 底部「选择方案」按钮仍然可以打开原来的方案列表（功能没丢）。
 *
 * <p>开关清单来自 libRime 解析的 schema 配置（{@link RimeSchema#getSwitches()}），
 * 切换统一走 {@link Rime#setRimeOption}，与 rime 引擎原生行为一致，改完下一次输入即生效。
 */
public class SwitchDialog {
    private static final String TAG = "SwitchDialog";

    private AlertDialog mDialog;
    private IBinder mWindowToken;
    private final Context mContext;
    private LinearLayout mList;
    private final List<RimeSchema.Switch> mSwitches = new ArrayList<>();

    public SwitchDialog(Context context) {
        mContext = context;

        AlertDialog.Builder builder =
                new AlertDialog.Builder(context, ThemeManager.getDialogTheme())
                        .setTitle("方案开关")
                        .setPositiveButton("选择方案", (dialog, id) -> {
                            dialog.dismiss();
                            new OptionsDialog(context).show(mWindowToken);
                        })
                        .setNeutralButton("设置", (dialog, id) -> {
                            Function.showPrefDialog(context);
                            dialog.dismiss();
                        })
                        .setNegativeButton("关闭", null);

        String schemaId = Rime.getCurrentRimeSchema();
        if (schemaId == null || schemaId.isEmpty() || schemaId.equals(".default")) {
            builder.setMessage("请先启用方案");
            mDialog = builder.create();
            return;
        }

        // 1. 取当前方案的开关表
        loadSwitches(schemaId);
        Log.w(TAG, "schema=" + schemaId + " switches=" + mSwitches.size());

        if (mSwitches.isEmpty()) {
            builder.setMessage("当前方案没有可切换的开关");
            mDialog = builder.create();
            return;
        }

        // 2. 自定义列表视图
        mList = new LinearLayout(context);
        mList.setOrientation(LinearLayout.VERTICAL);
        int pad = dp(6);
        mList.setPadding(pad, pad, pad, pad);
        ScrollView scroll = new ScrollView(context);
        scroll.addView(mList);
        builder.setView(scroll);

        mDialog = builder.create();
        fillRows();
    }

    // ------------------------------------------------------------------ 视图

    private void fillRows() {
        if (mList == null) return;
        mList.removeAllViews();

        final boolean night = isNight();
        final int activeBg = night ? 0xFF3B6EA5 : 0xFF2F6FD0;
        final int idleColor = night ? 0xFF9AA0A6 : 0xFF7A8085;

        for (int i = 0; i < mSwitches.size(); i++) {
            final RimeSchema.Switch sw = mSwitches.get(i);
            final List<String> states = sw.getStates();
            final int active = activeIndex(sw);

            LinearLayout row = new LinearLayout(mContext);
            row.setOrientation(LinearLayout.HORIZONTAL);
            row.setGravity(Gravity.CENTER_VERTICAL);
            int vp = dp(8);
            row.setPadding(vp, vp, vp, vp);
            row.setClickable(true);
            // 点行的空白处 = 循环到下一个状态
            row.setOnClickListener(v -> {
                if (states.size() < 2) return;
                select(sw, (activeIndex(sw) + 1) % states.size());
                fillRows();
            });

            for (int s = 0; s < states.size(); s++) {
                final int idx = s;
                TextView tv = new TextView(mContext);
                tv.setText(states.get(s));
                tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 17);
                tv.setGravity(Gravity.CENTER);
                int hp = dp(15), vpad = dp(7);
                tv.setPadding(hp, vpad, hp, vpad);
                tv.setSingleLine(true);
                tv.setClickable(true);
                tv.setOnClickListener(v -> {
                    select(sw, idx);
                    fillRows();
                });

                GradientDrawable bg = new GradientDrawable();
                bg.setCornerRadius(dp(16));
                if (s == active) {
                    bg.setColor(activeBg);
                    tv.setTextColor(Color.WHITE);
                    tv.setTypeface(null, Typeface.BOLD);
                } else {
                    bg.setColor(Color.TRANSPARENT);
                    tv.setTextColor(idleColor);
                    tv.setTypeface(null, Typeface.NORMAL);
                }
                tv.setBackground(bg);

                LinearLayout.LayoutParams lp =
                        new LinearLayout.LayoutParams(
                                LinearLayout.LayoutParams.WRAP_CONTENT,
                                LinearLayout.LayoutParams.WRAP_CONTENT);
                if (s > 0) lp.leftMargin = dp(8);
                row.addView(tv, lp);
            }

            mList.addView(
                    row,
                    new LinearLayout.LayoutParams(
                            LinearLayout.LayoutParams.MATCH_PARENT,
                            LinearLayout.LayoutParams.WRAP_CONTENT));

            if (i < mSwitches.size() - 1) {
                View div = new View(mContext);
                div.setBackgroundColor(night ? 0x22FFFFFF : 0x14000000);
                mList.addView(
                        div,
                        new LinearLayout.LayoutParams(
                                LinearLayout.LayoutParams.MATCH_PARENT, Math.max(1, dp(1))));
            }
        }
    }

    // ------------------------------------------------------------------ 开关清单加载

    /**
     * 取当前方案的开关表。
     *
     * <p>★ 踩坑记录（2026-10-12）：不能只信 {@link RimeSchema}。它内部走的是
     * {@code RimeConfig.openSchema(id)} → {@code api->schema_open}，读的是 **build 目录里的编译产物**；
     * 而本机实测 shared 数据目录那份 {@code build/wubi092.schema.yaml} 里
     * <b>整个 switches 段被编译过程剥掉了</b>（用户目录那份 build 又保留着，两份不一致）
     * ⇒ 拿到的永远是空列表。
     *
     * <p>所以这里做三级兜底，只要有一级拿到就停：
     * <ol>
     *   <li>{@link RimeSchema}（标准 rime 布局下 switches 会保留，正常情况走这条）</li>
     *   <li>{@code openUserConfig(id + ".schema")} —— 用户数据目录里的 **源文件**，
     *       也就是用户自己编辑的那一份，switches 一定在</li>
     *   <li>{@code openConfig(id + ".schema")} —— 普通查找路径</li>
     * </ol>
     */
    private void loadSwitches(String schemaId) {
        try {
            addAll(new RimeSchema(schemaId).getSwitches());
            Log.w(TAG, "① RimeSchema(" + schemaId + ") -> " + mSwitches.size());
        } catch (Exception e) {
            Log.w(TAG, "① RimeSchema(" + schemaId + ") failed: " + e);
        }
        if (!mSwitches.isEmpty()) return;

        for (String id : new String[]{schemaId + ".schema", schemaId}) {
            try (RimeConfig cfg = RimeConfig.openUserConfig(id)) {
                addAll(readSwitchList(cfg));
                Log.w(TAG, "② openUserConfig(" + id + ") -> " + mSwitches.size());
            } catch (Exception e) {
                Log.w(TAG, "② openUserConfig(" + id + ") failed: " + e);
            }
            if (!mSwitches.isEmpty()) return;
        }

        for (String id : new String[]{schemaId + ".schema", schemaId}) {
            try (RimeConfig cfg = RimeConfig.openConfig(id)) {
                addAll(readSwitchList(cfg));
                Log.w(TAG, "③ openConfig(" + id + ") -> " + mSwitches.size());
            } catch (Exception e) {
                Log.w(TAG, "③ openConfig(" + id + ") failed: " + e);
            }
            if (!mSwitches.isEmpty()) return;
        }
    }

    /** 与 {@link RimeSchema} 构造里那段加载逻辑等价，但可以对任意 config 句柄复用。 */
    private static List<RimeSchema.Switch> readSwitchList(RimeConfig config) {
        RimeConfig.RimeConfigAction<String> strAction = (rc, path) -> rc.getString(path);
        RimeConfig.RimeConfigAction<RimeSchema.Switch> switchLoader = (rc, path) -> {
            String name = rc.getString(path + "/name");
            if (name == null) name = "";
            List<String> options = rc.getList(path + "/options", strAction);
            Integer resetInt = rc.getInt(path + "/reset");
            int reset = (resetInt != null) ? resetInt : 0;
            List<String> states = rc.getList(path + "/states", strAction);
            return new RimeSchema.Switch(name, options, reset, states);
        };
        return config.getList("switches", switchLoader);
    }

    /** 过滤掉「只有一个状态」的伪开关（如 {@code _key_clip_lua} / {@code _key_IME_switch}，那是按键触发）。 */
    private void addAll(List<RimeSchema.Switch> list) {
        if (list == null) return;
        for (RimeSchema.Switch sw : list) {
            if (sw.getStates().size() < 2 && sw.getOptions().size() < 2) continue;
            mSwitches.add(sw);
        }
    }

    // ------------------------------------------------------------------ 开关读写

    /** 当前生效的状态下标。命名开关读 rime 运行时选项；options 形式看哪个 option 是开的。 */
    private int activeIndex(RimeSchema.Switch sw) {
        List<String> opts = sw.getOptions();
        int idx = 0;
        if (!opts.isEmpty()) {
            for (int i = 0; i < opts.size(); i++) {
                if (Rime.getRimeOption(opts.get(i))) {
                    idx = i;
                    break;
                }
            }
        } else {
            idx = Rime.getRimeOption(sw.getName()) ? 1 : 0;
        }
        int max = Math.max(0, sw.getStates().size() - 1);
        return Math.min(idx, max);
    }

    /** 切到指定状态。 */
    private void select(RimeSchema.Switch sw, int idx) {
        List<String> opts = sw.getOptions();
        if (!opts.isEmpty()) {
            if (idx < 0 || idx >= opts.size()) return;
            for (String o : opts) Rime.setRimeOption(o, false);
            Rime.setRimeOption(opts.get(idx), true);
        } else {
            if (sw.getStates().size() != 2) return; // 命名开关只支持二态
            Rime.setRimeOption(sw.getName(), idx == 1);
        }
    }

    // ------------------------------------------------------------------ 工具

    private int dp(int v) {
        return (int) (v * mContext.getResources().getDisplayMetrics().density + 0.5f);
    }

    private boolean isNight() {
        return (mContext.getResources().getConfiguration().uiMode
                        & Configuration.UI_MODE_NIGHT_MASK)
                == Configuration.UI_MODE_NIGHT_YES;
    }

    // ------------------------------------------------------------------ 显示

    public void show() {
        if (mDialog == null) return;
        mDialog.show();
    }

    public void show(IBinder token) {
        if (mDialog == null) return;
        mWindowToken = token;

        if (mWindowToken == null) {
            show();
            return;
        }

        Window window = mDialog.getWindow();
        if (window != null) {
            WindowManager.LayoutParams attr = window.getAttributes();
            attr.type = WindowManager.LayoutParams.TYPE_APPLICATION_ATTACHED_DIALOG;
            window.addFlags(WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE);
            attr.token = token;
            window.setAttributes(attr);
        }
        mDialog.show();
    }
}
