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
import com.osfans.trime.TrimeService;

import java.util.ArrayList;
import java.util.List;

/**
 * ★★ 2026-10-12 本地定制：方案开关面板
 *
 * <p>原来 Windows 键（{@code TB_menu} → {@code send = "Menu"} → {@code KEYCODE_MENU}）
 * 直接弹出「选择方案」列表。用户要求这里换成**当前方案的开关**
 * （wubi092.schema.yaml 里由 OpenCC 实现的 简体/繁体、字典/释义、注/音 等）。
 *
 * <p>现在的行为：Windows 键 ⇒ 本面板。每个开关是一个**循环按钮**（按钮上显示当前状态，
 * 点一下切到下一个状态），一行放 {@link #PER_ROW} 个；单手键盘开关也并在这一列表里
 * （跟着「UTF-8」那一行走）。底部「选择方案」按钮仍然可以打开原来的方案列表。
 *
 * <p>开关清单来自 libRime 解析的 schema 配置（{@link RimeSchema#getSwitches()}），
 * 切换统一走 {@link Rime#setRimeOption}，与 rime 引擎原生行为一致，改完下一次输入即生效。
 */
public class SwitchDialog {
    private static final String TAG = "SwitchDialog";

    /** 开关面板每行放几个。2026-10-13 起每个开关只剩一个循环按钮，一行放 3 个，行数更少。 */
    private static final int PER_ROW = 3;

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

        // 2. 自定义列表视图（单手开关 + 本方案的开关，一行两个）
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
        final int idleColor = night ? 0xFF9AA0A6 : 0xFF7A8085;
        final int activeBg = night ? 0xFF3B6EA5 : 0xFF2F6FD0;

        // ★★ 2026-10-13 用户要求：单手开关只做一个，并到「UTF-8」那一行，
        //   不再顶部单独占一行、也不放「左手/右手」—— 换手点键盘空侧的箭头图标即可。
        final List<LinearLayout> cells = new ArrayList<>();
        final int ohAt = oneHandInsertIndex();
        for (int i = 0; i < mSwitches.size(); i++) {
            if (i == ohAt) cells.add(buildOneHandCell(activeBg, idleColor));
            cells.add(buildSwitchCell(mSwitches.get(i), activeBg, idleColor));
        }
        if (ohAt >= mSwitches.size()) cells.add(buildOneHandCell(activeBg, idleColor));

        // ★ 2026-10-13 用户要求：每个开关只剩一个「显示当前状态」的按钮（点一下切下一个
        //   状态，循环），不再并排显示全部状态 ⇒ 一行可以放 PER_ROW 个，行数更少。
        for (int i = 0; i < cells.size(); i += PER_ROW) {
            LinearLayout row = new LinearLayout(mContext);
            row.setOrientation(LinearLayout.HORIZONTAL);
            row.setPadding(0, dp(4), 0, dp(4));

            for (int j = 0; j < PER_ROW && i + j < cells.size(); j++) {
                row.addView(cells.get(i + j), new LinearLayout.LayoutParams(
                        0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));
            }

            mList.addView(row, new LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT));

            // 每行之间加分隔线
            if (i + PER_ROW < cells.size()) {
                View div = new View(mContext);
                div.setBackgroundColor(night ? 0x22FFFFFF : 0x14000000);
                mList.addView(div, new LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.MATCH_PARENT, Math.max(1, dp(1))));
            }
        }

        if (mSwitches.isEmpty()) {
            TextView note = new TextView(mContext);
            note.setText("（当前方案没有可切换的开关）");
            note.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
            note.setTextColor(idleColor);
            int np = dp(10);
            note.setPadding(np, np, np, np);
            mList.addView(note,
                    new LinearLayout.LayoutParams(
                            LinearLayout.LayoutParams.WRAP_CONTENT,
                            LinearLayout.LayoutParams.WRAP_CONTENT));
        }
    }

    /** 单手开关插到哪个开关的位置（用户要求：放到「UTF-8」那一行）。找不到 UTF-8 就排最后。 */
    private int oneHandInsertIndex() {
        for (int i = 0; i < mSwitches.size(); i++) {
            List<String> st = mSwitches.get(i).getStates();
            if (st == null) continue;
            for (String s : st) {
                if (s != null && s.equalsIgnoreCase("UTF-8")) {
                    // 若它后面在本行还有空位就插它后面（正好同一行）；已在行末就排最后
                    return (i % PER_ROW != PER_ROW - 1) ? i + 1 : mSwitches.size();
                }
            }
        }
        return mSwitches.size();
    }

    /** 状态 chip 选中回调（点 chip 或点单元格空白处）。 */
    private interface OnStatePick {
        void pick(int idx);
    }

    /** 单个开关格：小号开关名 + 一个显示「当前状态」的按钮，点一下切到下一个状态（循环）。 */
    private LinearLayout buildSwitchCell(RimeSchema.Switch sw, int activeBg, int idleColor) {
        final List<String> states = sw.getStates();
        return buildCell(niceSwitchName(sw), states, activeIndex(sw), activeBg, idleColor,
                idx -> select(sw, idx));
    }

    /** 单手键盘开关格（视觉与其它开关完全一致）：两态「关 / 单手」。 */
    private LinearLayout buildOneHandCell(int activeBg, int idleColor) {
        final boolean on = !"off".equals(currentOneHandState());
        return buildCell("单手键盘", java.util.Arrays.asList("关", "单手"), on ? 1 : 0,
                activeBg, idleColor,
                idx -> {
                    TrimeService svc = TrimeService.getInstance();
                    // 开启时沿用上次的手向（默认左手）；换手点键盘空侧的箭头图标
                    svc.setOneHand(idx == 1 ? svc.getOneHandLastHand() : "");
                });
    }

    /**
     * 开关格通用骨架：小号开关名 + 一个圆角按钮，按钮上显示**当前状态**的文字。
     *
     * <p>点按钮（或单元格空白）= 切到下一个状态，到头循环。第 0 态（关/默认）用描边空心
     * 样式，其余态用实底高亮 ⇒ 一眼能看出当前是开还是关。
     */
    private LinearLayout buildCell(String name, List<String> states, int active,
            int activeBg, int idleColor, OnStatePick pick) {
        final int cur = Math.min(Math.max(active, 0), Math.max(0, states.size() - 1));
        final int next = (cur + 1) % states.size();

        LinearLayout cell = new LinearLayout(mContext);
        cell.setOrientation(LinearLayout.VERTICAL);
        int pad = dp(6);
        cell.setPadding(pad, pad, pad, pad);
        // 点单元格空白处 = 同样切到下一个状态
        cell.setOnClickListener(v -> {
            pick.pick(next);
            fillRows();
        });

        TextView nameTv = new TextView(mContext);
        nameTv.setText(name);
        nameTv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
        nameTv.setTextColor(idleColor);
        nameTv.setSingleLine(true);
        nameTv.setEllipsize(android.text.TextUtils.TruncateAt.END);
        nameTv.setPadding(0, 0, 0, dp(3));
        cell.addView(nameTv, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT));

        TextView btn = new TextView(mContext);
        btn.setText(states.get(cur));
        btn.setTextSize(TypedValue.COMPLEX_UNIT_SP, 16);
        btn.setGravity(Gravity.CENTER);
        int hp = dp(10), vpad = dp(7);
        btn.setPadding(hp, vpad, hp, vpad);
        btn.setSingleLine(true);
        btn.setClickable(true);
        btn.setOnClickListener(v -> {
            pick.pick(next);
            fillRows();
        });

        GradientDrawable bg = new GradientDrawable();
        bg.setCornerRadius(dp(16));
        if (cur == 0) {
            // 第 0 态（关 / 默认）：空心描边
            bg.setColor(Color.TRANSPARENT);
            bg.setStroke(Math.max(1, dp(1)), idleColor);
            btn.setTextColor(idleColor);
            btn.setTypeface(null, Typeface.NORMAL);
        } else {
            bg.setColor(activeBg);
            btn.setTextColor(Color.WHITE);
            btn.setTypeface(null, Typeface.BOLD);
        }
        btn.setBackground(bg);
        cell.addView(btn, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT));
        return cell;
    }

    /** 开关名用 name；为空时退到 options 里的第一个 option 名。 */
    private String niceSwitchName(RimeSchema.Switch sw) {
        String n = sw.getName();
        if (n == null || n.isEmpty()) {
            List<String> opts = sw.getOptions();
            n = !opts.isEmpty() ? opts.get(0) : "";
        }
        return n;
    }

    // ------------------------------------------------------------------ 单手键盘开关

    /** 当前单手状态："left" / "right" / "off"（读 TrimeService 的程序侧状态）。 */
    private String currentOneHandState() {
        try {
            String m = TrimeService.getInstance().getOneHand();
            if ("left".equals(m) || "right".equals(m)) return m;
        } catch (Exception ignored) {
        }
        return "off";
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
