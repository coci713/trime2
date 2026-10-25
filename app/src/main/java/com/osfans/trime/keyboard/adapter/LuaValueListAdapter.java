/*
 * SPDX-FileCopyrightText: 2015 - 2026 Rime community
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package com.osfans.trime.keyboard.adapter;

import android.content.res.Configuration;
import android.graphics.drawable.Drawable;
import android.os.Build;
import android.view.View;
import android.view.ViewGroup;
import android.widget.TextView;

import androidx.annotation.NonNull;
import androidx.recyclerview.widget.GridLayoutManager;
import androidx.recyclerview.widget.RecyclerView;

import com.androlua.LuaApplication;
import com.osfans.trime.TrimeService;
import com.osfans.trime.keyboard.SymbolKeyView;
import com.osfans.trime.theme.KeyStyle;
import com.osfans.trime.theme.Style;
import com.osfans.trime.theme.ThemeManager;

import org.luaj.LuaValue;

public class LuaValueListAdapter extends RecyclerView.Adapter<LuaValueListAdapter.ListViewHolder> {
    private final LuaValue mData;
    private final Style mSymbolStyle;
    private final KeyStyle mTextStyle;
    private final KeyStyle mTextPressedStyle;
    // ★★ 2026-10-09 本地定制（性能）★★
    // 背景 Drawable 在 KeyStyle 里不长期缓存（见 KeyStyle.getBackground），
    // 若不在此预先取一次，99 个键会各自调一次 getBackground()
    // ⇒ 198 次 File.exists + 198 次 NineBitmapDrawable 构造
    // （即便 NineBitmapDrawable 按路径缓存了 bitmap，仍要跑一遍像素扫描 ~0.7ms/次）。
    // mTextStyle / mTextPressedStyle 是全面板共享的同一个实例，
    // 所以背景也只需解析一次，之后所有键复用同一对 Drawable。
    private final Drawable mNormalBg;
    private final Drawable mPressedBg;

    /**
     * 固定键高（{@code symbol.text.height}，dp→px）；0 = 跟着字号走（WRAP_CONTENT）。
     *
     * <p>★ 2026-10-25：原来还有 {@code flex_grow} / {@code flex_basis} /
     * {@code flex_basis_landscape} 三个字段，用来喂 FlexboxLayoutManager。
     * 布局换成 GridLayoutManager 后，列数由 {@link ListPagerAdapter#spanCount(boolean)}
     * 统一换算、格子宽度由 span 均分，这三个参数已无用（默认 flex_grow=0 即「不拉伸」，
     * 与 Grid 左对齐一致），故删除。
     */
    private final int mItemHeight;

    public LuaValueListAdapter(LuaValue data, String pageName) {
        mData = data;
        mSymbolStyle = ThemeManager.getStyle().getStyle("symbol");
        mTextStyle = mSymbolStyle.getKeyStyle("text", ThemeManager.getStyle().getKeyStyle());
        // ★ 本地定制（性能）：pressed 样式在 KeyStyle 里本来就是按 key 缓存的，
        //   这里显式取一次，避免每个键都走一遍 getKeyStyle()。
        mTextPressedStyle = mTextStyle.getKeyStyle("pressed", mTextStyle);
        mNormalBg = mTextStyle.getBackground();
        mPressedBg = mTextPressedStyle.getBackground();
        mItemHeight = mTextStyle.getHeight(0);
    }

    @NonNull
    @Override
    public ListViewHolder onCreateViewHolder(@NonNull ViewGroup parent, int viewType) {
        // ★★ 2026-10-09 本地定制（性能，ANR 修复）★★
        // 原为 new KeyView(parent.getContext(), mTextStyle)：主键盘级的重量级控件
        // （多层 FrameLayout + 上/下/长按符 + mask + preview + 2 张背景），
        // 一页 99 个 ⇒ 主线程 >5s ⇒ ANR。改用符号面板专用轻量键 SymbolKeyView。
        SymbolKeyView tv = new SymbolKeyView(parent.getContext(), mTextStyle, mNormalBg, mPressedBg);
        // ★★ 2026-10-25 本地定制：Flexbox → Grid（见 ListPagerAdapter 类注释）。
        //   宽度由 Grid 的 span 均分，所以这里用 MATCH_PARENT 填满格子；
        //   原来的 flex_grow / flex_basis_percent 已不再需要（mFlexGrow 默认就是 0，
        //   即「最后一行不拉伸」，与 Grid 左对齐的行为一致）。
        GridLayoutManager.LayoutParams params = new GridLayoutManager.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT);
        tv.setLayoutParams(params);
        ListViewHolder holder = new ListViewHolder(tv, tv);
        // 在这里只设置一次监听器
        holder.itemView.setOnClickListener(v -> {
            int position = holder.getBindingAdapterPosition(); // 获取当前实时位置
            if (position != RecyclerView.NO_POSITION && mData != null) {
                String item = mData.get(position + 1).optjstring(String.valueOf(position + 1));
                // ★ 2026-10-20：lua 值列表项是整段提交，不进词组词流
                TrimeService.getInstance().commitText(item, false);
            }
        });
        return holder;
    }

    @Override
    public void onBindViewHolder(@NonNull ListViewHolder holder, int position) {
        String text = mData.get(position + 1).optjstring(String.valueOf(position + 1));
        holder.tv.setText(text);
        holder.itemView.setContentDescription(text);
        // ★★ 2026-10-09 本地定制（性能）★★
        // 原代码每次绑定都无条件写回 LayoutParams：setLayoutParams() 会 requestLayout()，
        // 而换行布局每收到一次 requestLayout 就要把**整行**重新折行测量
        // ⇒ 符号面板翻页/滚动时明显掉帧（用户反馈「调出符号键盘开始卡」）。
        // 这里只保留「固定键高」（symbol.text.height）这一项，且变了才写回。
        GridLayoutManager.LayoutParams params = (GridLayoutManager.LayoutParams) holder.tv.getLayoutParams();
        int wantHeight = mItemHeight > 0 ? mItemHeight : ViewGroup.LayoutParams.WRAP_CONTENT;
        if (params.height != wantHeight) {
            params.height = wantHeight;
            holder.tv.setLayoutParams(params);
        }
    }

    @Override
    public int getItemCount() {
        return mData.length();
    }

    // ★★ 2026-10-09 本地定制（性能）★★
    // 符号键的 View 构造一次要解 2 张背景图，很重。默认缓存池只留 2 个，
    // 滚动/翻页时反复重建 ⇒ 卡。这里把缓存池放大到一屏的量，并关掉条目动画
    //（动画对符号面板没有意义，只是额外开销）。
    @Override
    public void onAttachedToRecyclerView(@NonNull RecyclerView recyclerView) {
        super.onAttachedToRecyclerView(recyclerView);
        recyclerView.setItemAnimator(null);
        recyclerView.setItemViewCacheSize(40);
    }

    public static class ListViewHolder extends RecyclerView.ViewHolder {
        public final TextView tv;

        public ListViewHolder(@NonNull View itemView, TextView tv) {
            super(itemView);
            this.tv = tv;
        }
    }
}
