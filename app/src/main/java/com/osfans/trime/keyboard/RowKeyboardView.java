/*
 * SPDX-FileCopyrightText: 2015 - 2025 Rime community
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package com.osfans.trime.keyboard;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.PorterDuff;
import android.graphics.PorterDuffColorFilter;
import android.graphics.RectF;
import android.graphics.drawable.Drawable;
import android.util.Log;
import android.view.Gravity;
import android.view.View;
import android.widget.FrameLayout;

import androidx.annotation.NonNull;

import com.osfans.trime.Config;
import com.osfans.trime.Key;
import com.osfans.trime.KeyboardPrefs;
import com.osfans.trime.TrimeService;
import com.osfans.trime.theme.ThemeManager;

import org.luaj.Globals;
import org.luaj.LuaTable;
import org.luaj.LuaValue;

import java.util.ArrayList;
import java.util.List;

public class RowKeyboardView extends KeyboardView implements View.OnClickListener, View.OnLongClickListener {

    private final Globals globals;
    private double mHeight;
    private double mWidth;
    private LuaTable mRows;
    private double mRowHeight;
    private double mTop;
    private double mKeyWidth;
    private LuaTable mLayout;
    private double mLeft;

    // ═══════════════════════════════════════════════════════════════
    // ★★ 单手模式（程序侧实现，主题零配置、任何主题通用）
    //
    // 状态存在 TrimeService.setOneHand(""/"left"/"right")：
    //   ""     = 普通键盘
    //   left   = 键区压到屏幕左侧（右手拇指用），空侧在右
    //   right  = 键区压到屏幕右侧（左手拇指用），空侧在左
    //
    // 键区有效宽度 = 屏宽 × ONE_HAND_PCT%（10 键键盘 = 减一个键宽），
    // 空出来的一竖条挂一个浮动把手：显示指向目标方向的箭头图标
    // （左手模式显示 mdi_menu_right ⇒ 点它切到右手），点一下即换手；
    // 退出单手走 ⊞ 菜单里的开关（用户 2026-10-13 要求：键盘上不放关闭按钮）。
    //
    // 图标走主题 images/ 下的 mdi_menu_left.png / mdi_menu_right.png
    // （白底 PNG，按主题键文字色染色，与键面 label 用图的机制一致）；
    // 主题没带这两个图时退化成手画双箭头，功能不受影响。
    // ═══════════════════════════════════════════════════════════════
    private static final double ONE_HAND_PCT = 90.0;

    private String mOneHand = "";          // "" / "left" / "right"
    private double mEffWidth;              // 键区有效宽度（px）
    private double mOffsetX;               // 键区左偏移（右手模式 > 0）
    private Drawable mKbBg;                // 主题键盘面板背景（退出单手时恢复）
    private final List<double[]> mGeoms = new ArrayList<>(); // 每键基准几何 {left,width,top,height}（未缩放 px）
    private OneHandHandle mOhSwitch;       // 空侧浮动把手：换手

    // ═══════════════════════════════════════════════════════════════
    // ★★ 横屏分体键盘（Gboard 式）：横屏时每行中间留一条中缝，左右两半各靠一边。
    // 与单手模式正交：单手压到一侧、分体在中间挖空，两者可叠加（分体基准几何先缩，
    // 再由 relayoutKeys 按单手比例二次缩放）。判据走 TrimeService.shouldSplitKeyboard()。
    // ═══════════════════════════════════════════════════════════════
    private boolean mSplit;
    private double mGapPx;                 // 中缝宽度（px）
    private double mSplitScale;            // 键宽缩放系数 = (mWidth - mGapPx) / mWidth

    public RowKeyboardView(@NonNull Context context, Globals globals) {
        super(context, globals);
        this.globals = globals;
        String style = globals.get("style").optjstring("keyboard");
        mKbBg = ThemeManager.getStyle().getStyle(style).getBackground(0xffdddddd);
        mOneHand = normalize(TrimeService.getInstance() == null ? "" : TrimeService.getInstance().getOneHand());
        applyPanelBg();
        LiquidGlassFrameLayout.configureBackdrop(this, ThemeManager.getStyle().getStyle(style));
        loadRows();
        updateHandle();
    }

    /**
     * ★★ 2026-10-25 本地定制：切换配色时重刷键盘面板背景 + 所有键。
     * 面板背景是构造时按样式取的，不刷会留下上一套配色的底色。
     */
    @Override
    public void refreshStyle() {
        try {
            String style = globals.get("style").optjstring("keyboard");
            mKbBg = ThemeManager.getStyle().getStyle(style).getBackground(0xffdddddd);
            applyPanelBg();
        } catch (Throwable ignore) {
        }
        super.refreshStyle();
    }

    /** 构建这个键盘时用的键盘总高（px）。切换配色后若新样式的总高不同，缓存视图就不能复用。 */
    public int getBuiltHeight() {
        return (int) mHeight;
    }

    /** 构建时的横屏分体状态，供 setKeyboard 判断是否需因横竖屏切换而重建缓存视图。 */
    @Override
    public boolean isSplit() {
        return mSplit;
    }

    private void loadRows() {
        TrimeService mTrime = TrimeService.getInstance();
        mHeight = ThemeManager.getKeyboardHeight();
        mWidth = mTrime.getWidth();

        // 横屏分体：决定要不要挖中缝，以及中缝宽与键宽缩放系数
        // ★ 缝宽=0 视为「不分体」（与设置项文案「0=不分体」一致）
        mSplit = TrimeService.shouldSplitKeyboard() && KeyboardPrefs.splitSpacePercent() > 0;
        mGapPx = mSplit ? (double) dp((float) KeyboardPrefs.splitSpacePercent()) : 0.0;
        // 夹取上限：ALWAYS 分体 + 大缝 + 窄屏时，缝可能接近甚至超过屏宽 ⇒ 键宽趋近 0/负数
        if (mGapPx > mWidth * 0.6) mGapPx = mWidth * 0.6;
        mSplitScale = mSplit ? (mWidth - mGapPx) / mWidth : 1.0;

        mLayout = globals.get("layout").opttable(null);
        mRows = globals.get("rows").checktable();
        int len = mRows.length();
        mRowHeight = 100.0 / Math.max(1, len);
        mRowHeight = globals.get("key_height").optdouble(mRowHeight);
        int firstKeyCount = len > 0 && mRows.get(1).istable() && mRows.get(1).get("keys").istable() ? mRows.get(1).get("keys").length() : 0;
        mKeyWidth = globals.get("key_width").optdouble(100.0 / Math.max(1, firstKeyCount));
        mTop=0;
        for (int i = 0; i < len; i++) {
            loadRow(mRows.get(i + 1).checktable());
        }
        relayoutKeys();
    }

    private static boolean isSpaceClick(LuaValue click) {
        String c = click.optjstring("");
        return "space".equals(c) || "space2".equals(c) || "space3".equals(c) || " ".equals(c);
    }

    private void loadRow(LuaTable row) {
        double height = row.get("height").optdouble(mRowHeight);
        double width = row.get("width").optdouble(mKeyWidth);
        LuaTable keys = row.get("keys").checktable();
        int len = keys.length();
        mLeft=0;
        // Row style is a container background, independent of individual Key styles.
        if (row.get("style").type() == org.luaj.LuaValue.TSTRING) {
            View background = new View(getContext());
            background.setBackground(ThemeManager.getStyle().getStyle(row.get("style").tojstring()).getBackground(0));
            FrameLayout.LayoutParams params = new FrameLayout.LayoutParams((int)mWidth, Math.max(0,(int)(mHeight*height/100)), Gravity.TOP|Gravity.LEFT);
            params.topMargin = (int)mTop;
            background.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
            addView(background, 0, params);
        }
        // 分体时：优先把「空格」键从中缝一分为二（左右拇指各一个空格，Gboard 式）；
        // 找不到空格的行（字母行等）则在 len/2 处留普通中缝。
        int spaceIdx = -1;
        if (mSplit) {
            for (int i = 0; i < len; i++) {
                LuaValue k = keys.get(i + 1);
                if (k.istable() && isSpaceClick(k.get("click"))) { spaceIdx = i; break; }
            }
        }
        int mid = (mSplit && spaceIdx < 0 && len >= 2) ? len / 2 : -1;
        // ★ 只有「真的插了中缝」的行才按 mSplitScale 收窄；单键行（len==1 且无空格）
        //   不插缝，若也收窄会整行变窄、右侧留空。
        double rowScale = (mSplit && (spaceIdx >= 0 || len >= 2)) ? mSplitScale : 1.0;
        mLeft = 0;
        for (int i = 0; i < len; i++) {
            LuaTable key = keys.get(i + 1).checktable();
            if (mSplit && i == spaceIdx) {
                // 空格一分为二：左半空格 → 中缝 → 右半空格
                double sw = key.get("width").optdouble(width) / 2.0;
                loadKeyPct(key, sw, height, rowScale);   // 左半空格
                mLeft += mGapPx;                         // 中缝
                loadKeyPct(key, sw, height, rowScale);   // 右半空格
                continue;
            }
            if (i == mid) mLeft += mGapPx;     // 普通中缝：只推左边界，不建视图
            loadKey(key, width, height, rowScale);
        }
        mTop += mHeight * height / 100;
    }

    private void loadKey(LuaTable key, double width, double height, double scale) {
        // width 是本行默认键宽（兜底）；键自己写了 width 就用它。
        loadKeyPct(key, key.get("width").optdouble(width), height, scale);
    }

    /** 用显式百分比宽度构建一个键（分体把空格一分为二时用，强制半宽，不走 key 自带 width）。 */
    private void loadKeyPct(LuaTable key, double widthPct, double height, double scale) {
        // 基准几何一律按**整屏宽**算（与原生行为一致），单手缩放只在 relayoutKeys 里做。
        // 分体时先把键宽按 scale 收窄（只有插了中缝的行才传 mSplitScale），中缝由 loadRow 空出来。
        double w = (mWidth * widthPct / 100) * scale;
        double h = (mHeight * key.get("height").optdouble(height) / 100);
        KeyView keyView = new KeyView(getContext(), new Key(key));

        mGeoms.add(new double[]{mLeft, w, mTop, h});
        FrameLayout.LayoutParams layoutParams = new FrameLayout.LayoutParams((int) w, (int) h, Gravity.TOP | Gravity.LEFT);
        layoutParams.leftMargin = (int) mLeft;
        layoutParams.topMargin = (int) mTop;
        mLeft += w;
        addView(keyView, layoutParams);
    }

    // ------------------------------------------------------------------ 单手模式

    private static String normalize(String mode) {
        return ("left".equals(mode) || "right".equals(mode)) ? mode : "";
    }

    public String getOneHand() {
        return mOneHand;
    }

    /** 程序侧切换单手模式：""=普通 / "left" / "right"。即时重排，不重建键盘。 */
    public void setOneHand(String mode) {
        String m = normalize(mode);
        if (m.equals(mOneHand)) return;
        mOneHand = m;
        Log.w("RowKeyboardView", "setOneHand: " + m);
        applyPanelBg();
        relayoutKeys();
        updateHandle();
    }

    private void applyPanelBg() {
        // 单手模式取消整条面板背景：半边空着的面板会拉成一条长条，很难看
        setBackground(mOneHand.isEmpty() ? mKbBg : null);
    }

    /** 按当前单手状态重排全部键（基准几何 × 缩放 + 偏移）。 */
    private void relayoutKeys() {
        if (!mOneHand.isEmpty()) {
            mEffWidth = mWidth * ONE_HAND_PCT / 100.0;
            mOffsetX = "right".equals(mOneHand) ? (mWidth - mEffWidth) : 0.0;
        } else {
            mEffWidth = mWidth;
            mOffsetX = 0.0;
        }
        double k = mEffWidth / mWidth;
        for (int i = 0; i < mGeoms.size() && i < getChildCount(); i++) {
            double[] g = mGeoms.get(i);
            View child = getChildAt(i);
            if (!(child instanceof KeyView)) continue; // 把手是后加进来的，不在 mGeoms 里
            FrameLayout.LayoutParams lp = (FrameLayout.LayoutParams) child.getLayoutParams();
            if (lp == null) continue;
            lp.width = (int) (g[1] * k);
            lp.height = (int) g[3];
            lp.leftMargin = (int) (mOffsetX + g[0] * k);
            lp.topMargin = (int) g[2];
            child.setLayoutParams(lp);
        }
        requestLayout();
        invalidate();
    }

    /** 空侧竖条上的浮动把手（换手）。退出单手走 ⊞ 菜单，键盘上不放关闭按钮。 */
    private void updateHandle() {
        if (mOneHand.isEmpty()) {
            if (mOhSwitch != null) {
                removeView(mOhSwitch);
                mOhSwitch = null;
            }
            return;
        }
        int stripW = (int) Math.max(mWidth - mEffWidth, dp(28));
        int stripL = "right".equals(mOneHand) ? 0 : (int) mEffWidth;
        if (mOhSwitch == null) {
            mOhSwitch = new OneHandHandle(getContext());
            mOhSwitch.setOnClickListener(v -> TrimeService.getInstance()
                    .setOneHand("right".equals(mOneHand) ? "left" : "right"));
        }
        // 把手在两个方向之间来回切时要更新位置：已挂载的用 setLayoutParams（别重复 addView，
        // ViewGroup 对「已有 parent 的 child」再 addView 会抛 IllegalStateException）
        FrameLayout.LayoutParams p =
                new FrameLayout.LayoutParams(stripW, (int) mHeight, Gravity.TOP | Gravity.LEFT);
        p.leftMargin = stripL;
        mOhSwitch.setLayoutParams(p);
        if (mOhSwitch.getParent() == null) addView(mOhSwitch);
        mOhSwitch.invalidate();
    }

    private int dp(float v) {
        return (int) (v * getResources().getDisplayMetrics().density + 0.5f);
    }

    /** 浮动把手：画一个指向目标方向的箭头（换手用）。 */
    private class OneHandHandle extends View {
        private final Paint mPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final int mColor;
        private String mIconName;   // 已加载的图标名（方向变了要重载）
        private Bitmap mIcon;

        OneHandHandle(Context c) {
            super(c);
            setClickable(true);
            setFocusable(false);
            int color;
            try {
                color = ThemeManager.getStyle().getKeyStyle().getTextColor();
            } catch (Exception e) {
                color = 0x66000000;
            }
            // 半透明，别抢键面的视觉
            mColor = (color & 0x00FFFFFF) | 0x99000000;
        }

        /** 左手模式把手在右侧 ⇒ 用 mdi_menu_right（点它去右手）；右手模式反之。 */
        private String iconName() {
            return "right".equals(mOneHand) ? "mdi_menu_left.png" : "mdi_menu_right.png";
        }

        private void ensureIcon() {
            String name = iconName();
            if (name.equals(mIconName)) return;
            mIconName = name;
            mIcon = null;
            try {
                String p = Config.findImagePath(name);
                if (p != null && !p.isEmpty()) mIcon = BitmapFactory.decodeFile(p);
            } catch (Exception ignored) {
                mIcon = null;
            }
        }

        @Override
        protected void onDraw(Canvas canvas) {
            super.onDraw(canvas);
            float w = getWidth(), h = getHeight();
            if (w <= 0 || h <= 0) return;
            ensureIcon();
            if (mIcon != null) {
                // 白底 PNG 按主题键文字色染色（与 KeyView 处理 label 图片一致），居中裁放
                float side = Math.min(w, h) * 0.62f;
                RectF dst = new RectF((w - side) / 2f, (h - side) / 2f,
                        (w + side) / 2f, (h + side) / 2f);
                mPaint.setColorFilter(new PorterDuffColorFilter(mColor, PorterDuff.Mode.SRC_IN));
                canvas.drawBitmap(mIcon, null, dst, mPaint);
                mPaint.setColorFilter(null);
                return;
            }
            // 兜底：主题没带 mdi_menu_left/right.png 时手画双箭头
            mPaint.setColor(mColor);
            mPaint.setStyle(Paint.Style.STROKE);
            mPaint.setStrokeCap(Paint.Cap.ROUND);
            float unit = Math.min(w, h);
            mPaint.setStrokeWidth(Math.max(unit * 0.09f, dp(1.5f)));
            float cx = w / 2f;
            boolean toRight = "left".equals(mOneHand);
            float cy = h * 0.5f, r = unit * 0.22f, gap = unit * 0.12f;
            for (int i = 0; i < 2; i++) {
                float x = cx + (i == 0 ? -gap : gap);
                if (toRight) {
                    canvas.drawLine(x - r * 0.6f, cy - r, x + r * 0.5f, cy, mPaint);
                    canvas.drawLine(x + r * 0.5f, cy, x - r * 0.6f, cy + r, mPaint);
                } else {
                    canvas.drawLine(x + r * 0.6f, cy - r, x - r * 0.5f, cy, mPaint);
                    canvas.drawLine(x - r * 0.5f, cy, x + r * 0.6f, cy + r, mPaint);
                }
            }
        }
    }

    @Override
    public void onClick(View v) {

    }

    @Override
    public boolean onLongClick(View v) {
        return false;
    }
}
