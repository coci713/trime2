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
import androidx.recyclerview.widget.RecyclerView;

import com.androlua.LuaApplication;
import com.google.android.flexbox.FlexboxLayoutManager;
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
    private final boolean mLandscape;

    /*
     * ★★ 2026-10-09 本地定制（中文2 自编译版）★★
     * 以下四项原本在代码里写死，现改为从主题 `symbol.text` 段读取：
     *
     *   flex_grow            原写死 1.0f。它把「一行里剩下的宽度」均分给该行的格子，
     *                        于是最后一行不足 5 个时，这几个键会被拉宽填满整行
     *                         —— 即用户说的「最后不足5个的时候会拉升」。
     *                        默认改成 0f：格子按基准宽排，不足一行就左对齐、不拉伸。
     *   flex_basis           原写死 0.199f（竖屏）/ 0.099f（横屏），即每行 5 格 / 10 格。
     *                        改小 ⇒ 每行放更多格、每格更窄。
     *   flex_basis_landscape 横屏用的比例。
     *   height               原写死 WRAP_CONTENT ⇒ 键高跟着字号走
     *                        （用户说的「颜文字键盘随文字的大小改变」）。
     *                        给一个 > 0 的 dp 值 ⇒ 键高固定。
     *
     * 不配也能跑：全部回落到与原版一致的行为（flex_grow 除外，默认已改为 0）。
     */
    private final float mFlexGrow;
    private final float mBasisPortrait;
    private final float mBasisLandscape;
    private final int mItemHeight;
    // ★★ 2026-10-10 本地定制：颜文字页用更少的列（更宽的格子、更大的字）。
    //   默认 5 列（竖屏 flex_basis 0.199）；颜文字页改 4 列（0.249）。
    private final boolean mIsKaomoji;
    private static final float KAOMOJI_BASIS_PORTRAIT = 0.249f; // 4 列
    private static final float KAOMOJI_BASIS_LANDSCAPE = 0.124f; // 8 列

    public LuaValueListAdapter(LuaValue data, String pageName) {
        mData = data;
        mSymbolStyle = ThemeManager.getStyle().getStyle("symbol");
        mTextStyle = mSymbolStyle.getKeyStyle("text", ThemeManager.getStyle().getKeyStyle());
        // ★ 本地定制（性能）：pressed 样式在 KeyStyle 里本来就是按 key 缓存的，
        //   这里显式取一次，避免每个键都走一遍 getKeyStyle()。
        mTextPressedStyle = mTextStyle.getKeyStyle("pressed", mTextStyle);
        mNormalBg = mTextStyle.getBackground();
        mPressedBg = mTextPressedStyle.getBackground();
        mFlexGrow = mTextStyle.getFloat("flex_grow", 0.0f);
        mBasisPortrait = mTextStyle.getFloat("flex_basis", 0.199f);
        mBasisLandscape = mTextStyle.getFloat("flex_basis_landscape", 0.099f);
        mItemHeight = mTextStyle.getHeight(0);
        mIsKaomoji = "颜文字".equals(pageName);
        int orientation = LuaApplication.getInstance().getResources().getConfiguration().orientation;

        if (orientation == Configuration.ORIENTATION_LANDSCAPE) {
            // 横屏 (Landscape)
            mLandscape = true;
        } else {
            // 竖屏 (Portrait)
            mLandscape = false;
        }
    }

    @NonNull
    @Override
    public ListViewHolder onCreateViewHolder(@NonNull ViewGroup parent, int viewType) {
        // ★★ 2026-10-09 本地定制（性能，ANR 修复）★★
        // 原为 new KeyView(parent.getContext(), mTextStyle)：主键盘级的重量级控件
        // （多层 FrameLayout + 上/下/长按符 + mask + preview + 2 张背景），
        // 一页 99 个 ⇒ 主线程 >5s ⇒ ANR。改用符号面板专用轻量键 SymbolKeyView。
        SymbolKeyView tv = new SymbolKeyView(parent.getContext(), mTextStyle, mNormalBg, mPressedBg);
        FlexboxLayoutManager.LayoutParams params = new FlexboxLayoutManager.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT);
        // ★ 本地定制：原为 setFlexGrow(1.0f)
        params.setFlexGrow(mFlexGrow);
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
        // 而 FlexboxLayoutManager 每收到一次 requestLayout 就要把**整行**重新折行测量
        // ⇒ 符号面板翻页/滚动时明显掉帧（用户反馈「调出符号键盘开始卡」）。
        // 这些属性在一次会话里几乎不变（只跟文字长度和屏幕方向有关），
        // 所以先比一遍，只有真的变了才写回。
        FlexboxLayoutManager.LayoutParams params = (FlexboxLayoutManager.LayoutParams) holder.tv.getLayoutParams();
        int wantHeight = mItemHeight > 0 ? mItemHeight : ViewGroup.LayoutParams.WRAP_CONTENT;
        // ★★ 2026-10-09 本地定制（颜文字页修复）★★
        // 所有条目统一用主题 symbol.text.flex_basis 的宽度（与短键同宽），
        // 长文本（颜文字）由 SymbolKeyView 的自动缩放字号适配；
        // 原先 >3 字走 WRAP_CONTENT 撑开宽度 ⇒ 键宽参差，现已取消该特例。
        float wantBasis = mIsKaomoji
                ? (mLandscape ? KAOMOJI_BASIS_LANDSCAPE : KAOMOJI_BASIS_PORTRAIT)
                : (mLandscape ? mBasisLandscape : mBasisPortrait);
        if (params.width != ViewGroup.LayoutParams.WRAP_CONTENT
                || params.height != wantHeight
                || params.getFlexBasisPercent() != wantBasis) {
            params.width = ViewGroup.LayoutParams.WRAP_CONTENT;
            params.height = wantHeight;
            params.setFlexBasisPercent(wantBasis);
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
