/*
 * SPDX-FileCopyrightText: 2015 - 2026 Rime community
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package com.osfans.trime.dialog;

import android.content.Context;
import android.graphics.PorterDuff;
import android.graphics.Typeface;
import android.graphics.drawable.Drawable;
import android.icu.text.BreakIterator;
import android.os.Build;
import android.util.Log;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.ViewParent;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import androidx.core.content.ContextCompat;

import com.osfans.trime.R;
import com.osfans.trime.RootInputView;
import com.osfans.trime.TrimeService;
import com.osfans.trime.core.Rime;
import com.osfans.trime.core.RimeConfig;
import com.osfans.trime.core.RimeSchema;
import com.osfans.trime.theme.KeyStyle;
import com.osfans.trime.theme.ThemeManager;
import com.osfans.trime.util.Function;

import java.util.ArrayList;
import java.util.List;

/**
 * ★★ 2026-10-12 本地定制：方案开关「板」（**完全照搬同文**）。
 *
 * <p>同文（osfans/trime）的 {@code SwitchOptionWindow} 继承 {@code BoardWindow.BarBoardWindow}：
 * 它是输入法窗口里的一块 <b>board</b>——**只占据键盘区域原地展开**，上面的候选栏（bar）照旧显示
 * （bar 里还有一颗设置按钮），所以同文再按一次工具栏那颗键就能收起。
 *
 * <p>中文2 的对应承载点：{@link RootInputView#getCenterLayout()}（{@code mCenterLayout}，
 * FrameLayout，内含「候选/工具栏行 + 键盘」）。这里把面板按
 * <b>高度 = 键盘高、gravity = BOTTOM</b> 挂进去 ⇒ 只盖住键盘、候选栏露着，
 * 与同文版式一致；展开时强制把工具栏显示出来（{@code showToolbarView(true)}），
 * 保证 ⊞ 键始终可按（再按一次 = 收起）。
 *
 * <p>版式/尺寸/配色**逐项照抄**同文 {@code SwitchOptionEntryUi.kt}：
 * <ul>
 *   <li>RecyclerView 4 列网格 → 每行 4 格，item 高 {@code 96dp}，宽度 = 行宽 / 4；</li>
 *   <li>方墩 {@code 48dp × 48dp}，距 item 顶 {@code 4dp}、水平居中，背景 =
 *       <b>主题的按键背景</b>（{@code theme.key.background}，可能是 .9.png 键帽，九宫格拉伸）；</li>
 *   <li>方墩内容二选一：MDI 图标（{@code 24dp}，tint = 主题键文字色）或
 *       **当前状态首字符**（{@code 20sp}，semi-bold 600）；</li>
 *   <li>方墩下方 {@code 6dp} 处一行 {@code 12sp} 标签，颜色 = 主题键文字色；
 *       标签文字规则照抄同文 {@code SwitchOptionEntry.fromSwitch}：
 *       命名开关（2 态）⇒「当前态 → 另一态」；options 形式 ⇒ 只写当前态；</li>
 *   <li>点格子任意处 = 切到下一个状态（循环），点完原地刷新；功能格点了先关面板再动作。</li>
 * </ul>
 */
public class SwitchBoard {
    private static final String TAG = "SwitchBoard";

    /** 同文是 {@code gridLayoutManager(4)}：一行 4 格。 */
    private static final int PER_ROW = 4;

    /** 同文 item 高：{@code layoutParams = LayoutParams(MATCH_PARENT, dp(96))}。 */
    private static final int ITEM_HEIGHT_DP = 96;
    /** 同文方墩：{@code lParams(dp(48), dp(48))}。 */
    private static final int BOX_SIZE_DP = 48;
    /** 同文方墩距 item 顶：{@code topOfParent(dp(4))}。 */
    private static final int BOX_TOP_DP = 4;
    /** 同文方墩与标签间距：{@code below(bkg, dp(6))}。 */
    private static final int LABEL_GAP_DP = 6;
    /** 同文标签字号：{@code textSize = 12f}。 */
    private static final int LABEL_SIZE_SP = 12;
    /** 同文首字符字号：{@code setTextSize(COMPLEX_UNIT_DIP, 20f)}。 */
    private static final int TEXT_ICON_SIZE_SP = 20;
    /** 同文图标尺寸（MDI vector 的固有 24dp）。 */
    private static final int ICON_SIZE_DP = 24;

    // ------------------------------------------------------------------ 暂时隐藏项
    // ★ 2026-10-12 用户要求「中英文 和 设置 这两个目前没有用，暂时删除」：
    //   - 中英文 = schema 的 ascii_mode 开关（键盘本身已有 中/En 键，面板里重复）；
    //   - 设置   = 第一行的「设置」功能格。
    //   要恢复：把对应常量改成 false 即可（其余代码无需改动）。
    /** 是否隐藏「中英文」开关格（ascii_mode）。 */
    private static final boolean HIDE_ASCII_MODE = true;
    /** 是否隐藏「设置」功能格。 */
    private static final boolean HIDE_SETTINGS_CELL = true;
    /** 判定「中英文」开关：名字是 ascii_mode，或状态恰为 中/英（含 En/英 等常见写法）。 */
    private static boolean isAsciiModeSwitch(RimeSchema.Switch sw) {
        String name = sw.getName();
        if (name != null && name.equalsIgnoreCase("ascii_mode")) return true;
        List<String> st = sw.getStates();
        if (st == null || st.size() != 2) return false;
        String a = st.get(0) == null ? "" : st.get(0).trim();
        String b = st.get(1) == null ? "" : st.get(1).trim();
        return (a.equals("中") && (b.equals("英") || b.equalsIgnoreCase("En") || b.equals("英数")))
                || (b.equals("中") && (a.equals("英") || a.equalsIgnoreCase("En") || a.equals("英数")));
    }

    private final TrimeService mService;
    private final Context mContext;
    private final RootInputView mHost;

    /** 面板根视图（挂载中 = 非 null 且 parent 非 null）。 */
    private LinearLayout mPanel;
    private LinearLayout mList;
    private final List<RimeSchema.Switch> mSwitches = new ArrayList<>();

    public SwitchBoard(TrimeService service) {
        mService = service;
        mContext = service;
        mHost = service.getRootInputView();
    }

    // ------------------------------------------------------------------ 挂载 / 卸载

    /** 面板是否正挂在键盘区域上。 */
    public boolean isAttached() {
        return mPanel != null && mPanel.getParent() != null;
    }

    /** ⊞ 键行为：开着就关，关着就开（同文：再按一次收起）。 */
    public void toggle() {
        if (isAttached()) dismiss();
        else show();
    }

    /** 在键盘位置原地展开（只盖键盘，候选栏留着）。 */
    public void show() {
        if (mHost == null || isAttached()) return;
        FrameLayout host = mHost.getCenterLayout();
        if (host == null) return;

        mSwitches.clear();
        String schemaId = Rime.getCurrentRimeSchema();
        if (schemaId != null && !schemaId.isEmpty() && !schemaId.equals(".default")) {
            loadSwitches(schemaId);
        }
        Log.w(TAG, "show schema=" + schemaId + " switches=" + mSwitches.size());

        mPanel = buildPanel();
        FrameLayout.LayoutParams lp = new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ThemeManager.getKeyboardHeight(),
                Gravity.BOTTOM);
        host.addView(mPanel, lp);

        // ★ 同文的 bar 上常驻一颗按钮；这里保证工具栏（含 ⊞）露在外面，
        //   用户再按一次 ⊞ 即可收起。
        try {
            mHost.showToolbarView(true);
        } catch (Exception ignore) {
            /* 忽略：不影响面板显示 */
        }
    }

    /** 收起面板，恢复键盘。 */
    public void dismiss() {
        if (mPanel == null) return;
        ViewParent parent = mPanel.getParent();
        if (parent instanceof ViewGroup) ((ViewGroup) parent).removeView(mPanel);
        mPanel = null;
        mList = null;
    }

    // ------------------------------------------------------------------ 面板骨架

    private LinearLayout buildPanel() {
        LinearLayout panel = new LinearLayout(mContext);
        panel.setOrientation(LinearLayout.VERTICAL);
        // 背景照抄键盘容器：RootInputView 里 mRoot 用的就是 ThemeManager.getStyle().getBackground()
        panel.setBackground(ThemeManager.getStyle().getBackground(0xffdddddd));
        // 面板必须吃掉点击，避免穿透到下面被盖住的键
        panel.setClickable(true);

        mList = new LinearLayout(mContext);
        mList.setOrientation(LinearLayout.VERTICAL);

        ScrollView scroll = new ScrollView(mContext);
        scroll.setFillViewport(true);
        scroll.addView(mList, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        panel.addView(scroll, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        fillRows();
        return panel;
    }

    private void fillRows() {
        if (mList == null) return;
        mList.removeAllViews();

        final List<View> cells = new ArrayList<>();

        // ★ 第一行固定 4 个功能格（照抄同文 staticEntries 的 4 项）：图标 + 功能名
        cells.add(buildStaticCell("键盘样式", R.drawable.ic_sw_palette,
                () -> {
                    dismiss();
                    new ThemeDialog(mContext).show(mService.getImeToken());
                }));
        cells.add(buildStaticCell("方案", R.drawable.ic_sw_schema,
                () -> {
                    dismiss();
                    new OptionsDialog(mContext).show(mService.getImeToken());
                }));
        cells.add(buildStaticCell("更新配置", R.drawable.ic_sw_refresh,
                () -> {
                    dismiss();
                    TrimeService svc = TrimeService.getInstance();
                    if (svc != null) {
                        svc.deploy();
                        svc.sendMsg("正在更新配置…");
                    }
                }));
        // ★「设置」格暂时隐藏（见 HIDE_SETTINGS_CELL）
        if (!HIDE_SETTINGS_CELL) {
            cells.add(buildStaticCell("设置", R.drawable.ic_sw_settings,
                    () -> {
                        dismiss();
                        Function.showPrefDialog(mContext);
                    }));
        }

        // ★★ 2026-10-13 用户要求：单手开关只做一个，并到「UTF-8」那一行，
        //   不再顶部单独占一行、也不放「左手/右手」—— 换手点键盘空侧的箭头图标即可。
        final int ohAt = oneHandInsertIndex();
        for (int i = 0; i < mSwitches.size(); i++) {
            if (i == ohAt) cells.add(buildOneHandCell());
            View c = buildSwitchCell(mSwitches.get(i));
            if (c != null) cells.add(c);
        }
        if (ohAt >= mSwitches.size()) cells.add(buildOneHandCell());

        // ★ 每行 PER_ROW 个（同文 4 列网格），行间无分隔线、无额外内边距
        for (int i = 0; i < cells.size(); i += PER_ROW) {
            LinearLayout row = new LinearLayout(mContext);
            row.setOrientation(LinearLayout.HORIZONTAL);
            int filled = 0;
            for (int j = 0; j < PER_ROW && i + j < cells.size(); j++) {
                row.addView(cells.get(i + j), new LinearLayout.LayoutParams(
                        0, dp(ITEM_HEIGHT_DP), 1f));
                filled++;
            }
            // ★ 补空槽到 PER_ROW 个：同文是固定 4 列网格，格子宽度必须恒为「行宽 / 4」
            //   （否则某行只有 3 格时会各自撑到 1/3，比同文的格子宽）。
            for (; filled < PER_ROW; filled++) {
                row.addView(new View(mContext), new LinearLayout.LayoutParams(
                        0, dp(ITEM_HEIGHT_DP), 1f));
            }
            mList.addView(row, new LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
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
                    return (i % PER_ROW != PER_ROW - 1) ? i + 1 : mSwitches.size();
                }
            }
        }
        return mSwitches.size();
    }

    /** 点击回调（点格子任意处触发）。 */
    private interface OnStatePick {
        void pick();
    }

    // ------------------------------------------------------------------ 单元格（照抄同文 SwitchOptionEntryUi）

    /**
     * 开关格。标签文字规则照抄同文 {@code SwitchOptionEntry.fromSwitch}：
     * 命名开关（2 态）⇒「当前态 → 另一态」；options 形式 ⇒ 只写当前态名。
     */
    private LinearLayout buildSwitchCell(RimeSchema.Switch sw) {
        final List<String> states = sw.getStates();
        final String name = sw.getName();
        final List<String> options = sw.getOptions();

        final String label;
        if (name != null && !name.isEmpty()) {
            if (states.size() != 2) return null;               // 同文：非 2 态不显示
            final boolean on = Rime.getRimeOption(name);
            label = on ? states.get(1) + " → " + states.get(0)
                       : states.get(0) + " → " + states.get(1);
        } else {
            if (options.size() != states.size()) return null;  // 同文：不匹配不显示
            int idx = 0;
            for (int i = 0; i < options.size(); i++) {
                if (Rime.getRimeOption(options.get(i))) { idx = i; break; }
            }
            label = states.get(idx);
        }

        return buildCell(label, firstChar(label), null, () -> toggle(sw));
    }

    /** 单手键盘开关格（视觉与其它开关完全一致）：两态「关 / 单手」。 */
    private LinearLayout buildOneHandCell() {
        final boolean on = !"off".equals(currentOneHandState());
        final List<String> st = java.util.Arrays.asList("关", "单手");
        final String label = on ? st.get(1) + " → " + st.get(0) : st.get(0) + " → " + st.get(1);
        return buildCell(label, firstChar(label), null, () -> {
            TrimeService svc = TrimeService.getInstance();
            // 开启时沿用上次的手向（默认左手）；换手点键盘空侧的箭头图标
            svc.setOneHand(!on ? svc.getOneHandLastHand() : "");
        });
    }

    /**
     * 功能格（第一行固定四个）：方墩里放 MDI 图标，标签放功能名。点了先关面板再动作。
     *
     * @param iconRes vector drawable 资源（如 {@code R.drawable.ic_sw_palette}）
     */
    private LinearLayout buildStaticCell(String name, int iconRes, OnStatePick pick) {
        return buildCell(name, null, ContextCompat.getDrawable(mContext, iconRes), pick);
    }

    /**
     * 大方格通用骨架（同文 {@code SwitchOptionEntryUi} 版式）：
     * 方墩 48dp（背景 = 主题按键背景）+ 图标 24dp 或 20sp 半粗首字符，
     * 下方 6dp 处 12sp 标签；所有文字/图标颜色 = 主题键文字色。
     */
    private LinearLayout buildCell(String label, String bigText, Drawable icon, OnStatePick pick) {
        final KeyStyle keyStyle = ThemeManager.getStyle().getKeyStyle();
        final int keyTextColor = keyStyle != null ? keyStyle.getTextColor() : 0xFF616161;
        final Drawable keyBg = keyStyle != null ? keyStyle.getBackground() : null;

        LinearLayout cell = new LinearLayout(mContext);
        cell.setOrientation(LinearLayout.VERTICAL);
        cell.setGravity(Gravity.CENTER_HORIZONTAL);
        cell.setPadding(dp(2), dp(BOX_TOP_DP), dp(2), 0);
        cell.setOnClickListener(v -> {
            pick.pick();
            if (icon == null) fillRows(); // 功能格点了就走（不需要原地刷新）
        });

        // ---- 48dp 方墩：背景直接用**主题的按键背景** ----
        FrameLayout box = new FrameLayout(mContext);
        if (keyBg != null) box.setBackground(keyBg);
        cell.addView(box, new LinearLayout.LayoutParams(dp(BOX_SIZE_DP), dp(BOX_SIZE_DP)));

        if (icon != null) {
            ImageView iv = new ImageView(mContext);
            iv.setScaleType(ImageView.ScaleType.CENTER_INSIDE);
            Drawable ic = icon.mutate();
            ic.setColorFilter(keyTextColor, PorterDuff.Mode.SRC_IN);
            iv.setImageDrawable(ic);
            FrameLayout.LayoutParams lp = new FrameLayout.LayoutParams(dp(ICON_SIZE_DP), dp(ICON_SIZE_DP));
            lp.gravity = Gravity.CENTER;
            box.addView(iv, lp);
        } else {
            TextView big = new TextView(mContext);
            big.setText(bigText == null ? "" : bigText);
            big.setTextSize(TypedValue.COMPLEX_UNIT_DIP, TEXT_ICON_SIZE_SP);
            big.setGravity(Gravity.CENTER);
            big.setTextColor(keyTextColor);
            big.setSingleLine(true);
            // 同文：600 = Semi Bold（700 太重）
            big.setTypeface(Typeface.create(big.getTypeface(),
                    Build.VERSION.SDK_INT >= Build.VERSION_CODES.P ? 600 : Typeface.BOLD));
            FrameLayout.LayoutParams lp = new FrameLayout.LayoutParams(
                    FrameLayout.LayoutParams.WRAP_CONTENT, FrameLayout.LayoutParams.WRAP_CONTENT);
            lp.gravity = Gravity.CENTER;
            box.addView(big, lp);
        }

        // ---- 标签：12sp，距方墩 6dp ----
        TextView labelTv = new TextView(mContext);
        labelTv.setText(label);
        labelTv.setTextSize(TypedValue.COMPLEX_UNIT_SP, LABEL_SIZE_SP);
        labelTv.setTextColor(keyTextColor);
        labelTv.setGravity(Gravity.CENTER);
        labelTv.setSingleLine(true);
        labelTv.setEllipsize(android.text.TextUtils.TruncateAt.END);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        lp.topMargin = dp(LABEL_GAP_DP);
        cell.addView(labelTv, lp);
        return cell;
    }

    /** 取首字符（按 code point，emoji/代理对安全）。 */
    private static String firstChar(String s) {
        if (s == null || s.isEmpty()) return "";
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
            BreakIterator it = BreakIterator.getCharacterInstance();
            it.setText(s);
            return s.substring(it.first(), it.next());
        }
        return s.substring(0, s.offsetByCodePoints(0, 1));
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

    /**
     * 过滤伪开关。照抄同文的准入条件（{@code fromSwitch} 返回 null 就不显示）：
     * 状态数 ≤ 1 不要；命名开关必须正好 2 态；options 形式必须 options 与 states 数量一致。
     */
    private void addAll(List<RimeSchema.Switch> list) {
        if (list == null) return;
        for (RimeSchema.Switch sw : list) {
            List<String> states = sw.getStates();
            if (states == null || states.size() <= 1) continue;
            // ★「中英文」开关暂时隐藏（见 HIDE_ASCII_MODE）
            if (HIDE_ASCII_MODE && isAsciiModeSwitch(sw)) continue;
            String name = sw.getName();
            if (name != null && !name.isEmpty()) {
                if (states.size() != 2) continue;
            } else {
                if (sw.getOptions().size() != states.size()) continue;
            }
            mSwitches.add(sw);
        }
    }

    // ------------------------------------------------------------------ 开关读写

    /** 切到下一个状态（循环）。命名开关 = 取反；options 形式 = 轮转到下一个 option。 */
    private void toggle(RimeSchema.Switch sw) {
        List<String> opts = sw.getOptions();
        String name = sw.getName();
        if (name != null && !name.isEmpty()) {
            Rime.setRimeOption(name, !Rime.getRimeOption(name));
            return;
        }
        if (opts.isEmpty()) return;
        int cur = 0;
        for (int i = 0; i < opts.size(); i++) {
            if (Rime.getRimeOption(opts.get(i))) { cur = i; break; }
        }
        int next = (cur + 1) % opts.size();
        for (String o : opts) Rime.setRimeOption(o, false);
        Rime.setRimeOption(opts.get(next), true);
    }

    // ------------------------------------------------------------------ 工具

    private int dp(int v) {
        return (int) (v * mContext.getResources().getDisplayMetrics().density + 0.5f);
    }
}
