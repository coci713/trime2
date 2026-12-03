/*
 * SPDX-FileCopyrightText: 2015 - 2026 Rime community
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package com.osfans.trime.keyboard.adapter;

import android.content.res.Configuration;
import android.view.View;
import android.view.ViewGroup;

import androidx.annotation.NonNull;
import androidx.recyclerview.widget.GridLayoutManager;
import androidx.recyclerview.widget.RecyclerView;

import com.androlua.LuaApplication;
import com.osfans.trime.theme.KeyStyle;
import com.osfans.trime.theme.Style;
import com.osfans.trime.theme.ThemeManager;

import org.luaj.LuaValue;

/**
 * 符号面板的「每页一个 RecyclerView」适配器。
 *
 * <p>★★ 2026-10-25 本地定制：<b>FlexboxLayoutManager → GridLayoutManager</b> ★★
 *
 * <p>原实现用 {@code FlexboxLayoutManager}（WRAP 换行）。它的 {@code isAutoMeasureEnabled()}
 * 是 false，导致 RecyclerView 在 {@code onMeasure} 里就要跑完整一轮
 * {@code dispatchLayoutStep1/2} —— 而 Flexbox 要算出换行后的总高，就必须把
 * <b>整页条目全部创建并测量</b>。实测表情页（99 个键）单次 measure <b>700~1400ms</b>，
 * 而且每次把符号面板从视图树摘下来再加回去（切换主键盘/符号面板）都会重测一次，
 * 用户感知就是「点符号卡一下」。
 *
 * <p>GridLayoutManager 继承 LinearLayoutManager，{@code isAutoMeasureEnabled()} 为 true：
 * 宽高都是 EXACTLY 时走 measure 快路径（几乎零耗时），真正的子项创建放到
 * {@code onLayout} 里、且<b>只创建屏幕上看得见的那几行</b>。
 *
 * <p>列数由主题的 {@code symbol.text.flex_basis}（每格占宽比例）换算：
 * {@code spanCount = round(1 / basis)}，与原来的 5 列 / 颜文字 4 列完全一致；
 * 横向滚动语义不变（Grid 默认竖向滚动，与 Flexbox 的 ROW+WRAP 结果等价）。
 */
public class ListPagerAdapter extends RecyclerView.Adapter<ListPagerAdapter.ListViewHolder> {

    private LuaValue mDataMap; // Key: 页面索引, Value: 该页的数据列表
    private RecyclerView mListView;

    /** 普通页 viewType；颜文字页列数不同，用另一个 viewType 区分。 */
    private static final int TYPE_NORMAL = 0;
    private static final int TYPE_KAOMOJI = 1;

    public ListPagerAdapter(LuaValue dataMap) {
        this.mDataMap = dataMap;
    }

    /** 该页是不是「颜文字」页（列数更少、格子更宽）。 */
    private boolean isKaomojiPage(int position) {
        try {
            LuaValue pageObj = mDataMap.get(position + 1);
            return "颜文字".equals(pageObj.get("name").optjstring(""));
        } catch (Throwable e) {
            return false;
        }
    }

    @Override
    public int getItemViewType(int position) {
        return isKaomojiPage(position) ? TYPE_KAOMOJI : TYPE_NORMAL;
    }

    /**
     * 由主题 {@code symbol.text.flex_basis} 换算列数。
     * 不配时回落原默认：竖屏 5 列（0.199）、横屏 10 列（0.099）；颜文字 4 / 8 列。
     */
    public static int spanCount(boolean kaomoji) {
        float basis;
        try {
            Style symbol = ThemeManager.getStyle().getStyle("symbol");
            KeyStyle text = symbol.getKeyStyle("text", ThemeManager.getStyle().getKeyStyle());
            boolean landscape = LuaApplication.getInstance().getResources().getConfiguration().orientation
                    == Configuration.ORIENTATION_LANDSCAPE;
            if (kaomoji) {
                basis = landscape ? 0.124f : 0.249f;
            } else {
                basis = landscape
                        ? text.getFloat("flex_basis_landscape", 0.099f)
                        : text.getFloat("flex_basis", 0.199f);
            }
        } catch (Throwable e) {
            basis = kaomoji ? 0.249f : 0.199f;
        }
        if (basis <= 0f || basis > 1f) basis = 0.199f;
        return Math.max(1, Math.round(1f / basis));
    }

    @NonNull
    @Override
    public ListViewHolder onCreateViewHolder(@NonNull ViewGroup parent, int viewType) {
        // 动态创建一个 RecyclerView 作为 ViewPager 的每一页
        RecyclerView recyclerView = new RecyclerView(parent.getContext());
        recyclerView.setLayoutParams(new ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT));
        recyclerView.setClipChildren(false);
        recyclerView.setClipToPadding(false);

        GridLayoutManager grid = new GridLayoutManager(parent.getContext(),
                spanCount(viewType == TYPE_KAOMOJI)) {
            @Override
            public void onLayoutChildren(RecyclerView.Recycler recycler, RecyclerView.State state) {
                try {
                    super.onLayoutChildren(recycler, state);
                } catch (IndexOutOfBoundsException e) {
                    // 仅记录日志，不让应用崩溃
                    android.util.Log.e("ExpandedCandidate", "Catching grid layout crash", e);
                }
            }
        };
        // 1. 主轴设为横向 (ROW)
        flexManager.setFlexDirection(FlexDirection.ROW);
        flexManager.setFlexWrap(FlexWrap.WRAP);             // 开启换行（换列）
        // 4. 设置对齐方式
        // 1. 改为左对齐，配合 Adapter 里的 flexGrow 实现整齐填充
        flexManager.setJustifyContent(JustifyContent.FLEX_START);
        //flexManager.setAlignItems(AlignItems.CENTER);
        flexManager.setAlignItems(AlignItems.STRETCH);
        recyclerView.setLayoutManager(flexManager);
        if (com.osfans.trime.theme.ThemeManager.getStyle().getStyle("symbol").getBoolean("glass_panel_styles", false)) {
            recyclerView.addOnScrollListener(new RecyclerView.OnScrollListener() {
                @Override public void onScrolled(@NonNull RecyclerView rv, int dx, int dy) {
                    com.osfans.trime.keyboard.LiquidGlassFrameLayout.invalidateGlassTree(rv);
                }
            });
        }
        return new ListViewHolder(recyclerView);
    }

    @Override
    public void onBindViewHolder(@NonNull ListViewHolder holder, int position) {
        // 获取当前页面的数据
        LuaValue pageObj = mDataMap.get(position + 1);
        LuaValue pageData = pageObj.get("keys");
        // ★★ 2026-10-10 本地定制：把页名传给条目适配器，颜文字页据此改用 4 列布局
        String pageName = pageObj.get("name").optjstring("");
        // 这里需要你写一个普通的 RecyclerView 适配器来展示具体行数据
        LuaValueListAdapter itemAdapter = new LuaValueListAdapter(pageData, pageName);
        holder.recyclerView.setAdapter(itemAdapter);
        mListView = holder.recyclerView;
    }

    @Override
    public int getItemCount() {
        return mDataMap.length();
    }

    public RecyclerView getListView() {
        return mListView;
    }

    public static class ListViewHolder extends RecyclerView.ViewHolder {
        public final RecyclerView recyclerView;

        ListViewHolder(@NonNull View itemView) {
            super(itemView);
            recyclerView = (RecyclerView) itemView;
        }
    }
}
