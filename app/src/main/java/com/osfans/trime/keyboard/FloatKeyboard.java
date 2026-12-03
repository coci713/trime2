/*
 * SPDX-FileCopyrightText: 2015 - 2026 Rime community
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package com.osfans.trime.keyboard;

import android.content.Context;
import android.os.Build;
import android.util.Log;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewGroup;
import android.widget.FrameLayout;
import android.widget.GridLayout;

import androidx.annotation.NonNull;

import com.osfans.trime.Key;
import com.osfans.trime.TrimeService;
import com.osfans.trime.theme.KeyStyle;
import com.osfans.trime.theme.Style;
import com.osfans.trime.theme.ThemeManager;

import org.luaj.Globals;
import org.luaj.LuaTable;

import java.util.ArrayList;
import java.util.List;

public class FloatKeyboard extends KeyboardView {

    private final List<String> mKeys;
    private final Style mPopupStyle;
    private final KeyStyle mKeyStyle;
    private double mHeight;
    private double mWidth;

    private double mKeyWidth;
    private LuaTable mLayout;
    private double mLeft;
    private int mKeyHeight;
    private int mOffsetX;

    /**
     * ★★ 2026-10-16 本地定制：强制「每行高度」（px）。{@code > 0} 时忽略 style 里
     * {@code popup.key.height} 的百分比，直接按这个像素值铺一行。
     * <p>
     * 专给「工具栏键的弹窗」用：工具栏（ToolbarView）是 CandidateView 的子 View，
     * 占满**候选栏那一行**，而候选栏就是 IME 内容区的最顶行 —— 键的「上方」已经在
     * {@code onComputeInsets()} 的 touchableRegion 之外，画过去也点不着。
     * 所以工具栏键的弹窗只能**就地覆盖工具栏那一行**，高度必须正好等于候选栏行高；
     * 而各主题的 candidate.height 百分比不一（Q40 是 46/250，别的主题不一样），
     * 没法在 style 里写死 ⇒ 运行时把 {@code ThemeManager.getCandidateHeight()} 传进来。
     */
    private final int mForcedRowHeight;

    public FloatKeyboard(@NonNull Context context, Globals globals, List<String> keys) {
        this(context, globals, keys, 0);
    }

    public FloatKeyboard(@NonNull Context context, Globals globals, List<String> keys, int forcedRowHeightPx) {
        super(context, globals);
        setClipChildren(false);
        setClipToPadding(false);
        mKeys = keys;
        mForcedRowHeight = forcedRowHeightPx;
        long time = System.currentTimeMillis();
        mPopupStyle=ThemeManager.getStyle().getStyle("popup",ThemeManager.getStyle().getStyle("keyboard"));
        mKeyStyle=mPopupStyle.getKeyStyle("key",ThemeManager.getStyle().getKeyStyle());
        setBackground(mPopupStyle.getBackground(0xffdddddd));
        loadRows();
        Log.w("FloatKeyboard", "init time: " + (System.currentTimeMillis() - time));
        setKeySwipe(true);
        setElevation(mPopupStyle.getInt("elevation"));
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            int dShadowColor = mPopupStyle.getColor("shadow_color");
            if (dShadowColor != 0) {
                setOutlineAmbientShadowColor(dShadowColor);
                setOutlineSpotShadowColor(dShadowColor);
            }
        }
    }

    private void loadRows() {
        GridLayout grid = new GridLayout(getContext());
        grid.setClipChildren(false);
        grid.setClipToPadding(false);
        grid.setColumnCount(mPopupStyle.getInt("column_count",5));
        TrimeService mTrime = TrimeService.getInstance();
        mHeight = ThemeManager.getKeyboardHeight();
        mWidth = mTrime.getWidth();
        int len = mKeys.size();
        mKeyWidth = mKeyStyle.getInt("width",10);
        mKeyHeight = mKeyStyle.getInt("height",15);
        for (int i = 0; i < len; i++) {
            loadKey(grid, mKeys.get(i), mKeyWidth, mKeyHeight);
        }
        addView(grid, new ViewGroup.LayoutParams(getRawWidth(), getRawHeight()));
    }


    private void loadKey(GridLayout grid, String key, double width, double height) {
        width = (mWidth * width / 100);
        // ★ 2026-10-16：工具栏键的弹窗按「强制行高」铺（见 mForcedRowHeight 注释）
        height = mForcedRowHeight > 0 ? mForcedRowHeight : (mHeight * height / 100);
        KeyView keyView = new KeyView(getContext(), new Key(key), mKeyStyle);
        FrameLayout.LayoutParams layoutParams = new FrameLayout.LayoutParams((int) width, (int) height, Gravity.TOP | Gravity.LEFT);
        grid.addView(keyView, layoutParams);
    }

    public int getRawHeight() {
        int rowHeight = mForcedRowHeight > 0 ? mForcedRowHeight : (int) (mHeight * mKeyHeight / 100);
        return rowHeight * ((mKeys.size() - 1) / 5 + 1);
    }

    public int getRawWidth() {
        return (int) (mWidth * mKeyWidth / 100) * Math.min(mKeys.size(), 5);
    }

    /**
     * ⚠️ 2026-10-16：这个水平偏移补偿**已废弃**（保留空实现以防外部调用）。
     * 上游把弹窗用 translationX/Y 画到键上方，命中测试不认 translation，只好在这里
     * 手动把坐标平移回去。现在 KeyView.showPopup() 改用负 margin 摆位，
     * ViewGroup 会自动完成坐标换算，这里不需要再做任何事。
     */
    @Deprecated
    public void setOffsetX(int x) {
        mOffsetX = x;
    }

    // ★ 2026-10-16：弹窗改成「驻留 + 点按选择 + 超时消失」后，需要知道「用户点完了」以便收起。
    private Runnable mOnPicked;

    public void setOnPicked(Runnable r) {
        mOnPicked = r;
    }

    @Override
    public boolean dispatchTouchEvent(MotionEvent ev) {
        boolean handled = super.dispatchTouchEvent(ev);
        int action = ev.getActionMasked();
        if (mOnPicked != null && (action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL)) {
            // 注意：子键的 onClick（⇒ TrimeService.onEvent）在 super 里就已经发完了，这里只是收尾
            mOnPicked.run();
        }
        return handled;
    }
}
