/*
 * SPDX-FileCopyrightText: 2015 - 2026 Rime community
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package com.osfans.trime.keyboard;

import android.content.Context;
import android.util.Log;
import android.view.ContextThemeWrapper;
import android.view.Gravity;
import android.view.KeyEvent;
import android.view.View;
import android.view.ViewGroup;
import android.widget.LinearLayout;
import android.widget.TextView;

import androidx.annotation.NonNull;
import androidx.recyclerview.widget.RecyclerView;
import androidx.viewpager2.widget.ViewPager2;

import com.google.android.material.tabs.TabLayout;
import com.google.android.material.tabs.TabLayoutMediator;
import com.osfans.trime.Config;
import com.osfans.trime.Event;
import com.osfans.trime.Key;
import com.osfans.trime.TrimeService;
import com.osfans.trime.keyboard.adapter.ListPagerAdapter;
import com.osfans.trime.theme.KeyStyle;
import com.osfans.trime.theme.Style;
import com.osfans.trime.R;
import com.osfans.trime.theme.ThemeManager;

import org.luaj.Globals;
import org.luaj.LuaTable;
import org.luaj.LuaValue;
import org.luaj.lib.ResourceFinder;
import org.luaj.lib.jse.JsePlatform;

import java.io.File;
import java.io.FileInputStream;
import java.io.InputStream;

public class SymbolsKeyboardView extends LinearLayout implements ResourceFinder {
    private final LuaTable mKeyMap;
    private final KeyStyle mKeyStyle;
    private final TrimeService mTrime;
    private final Style mSymbolStyle;
    private final KeyStyle mTabStyle;
    private final KeyStyle mToolStyle;
    private ViewPager2 viewPager;
    private ListPagerAdapter mAdapter;

    public SymbolsKeyboardView(@NonNull Context context) {
        super(context);
        long time = System.currentTimeMillis();
        Globals globals = JsePlatform.standardGlobals();
        globals.finder = this;
        globals.loadfile("symbols.lua").call();
        mKeyMap = globals.get("key_maps").checktable();
        mSymbolStyle = ThemeManager.getStyle().getStyle("symbol");
        mKeyStyle = mSymbolStyle.getKeyStyle("key", ThemeManager.getStyle().getKeyStyle("key"));
        mTabStyle = mSymbolStyle.getKeyStyle("tab_bar", ThemeManager.getStyle().getKeyStyle("candidate"));
        mToolStyle = mSymbolStyle.getKeyStyle("tool_bar", ThemeManager.getStyle().getKeyStyle("candidate"));
        mTrime = TrimeService.getInstance();
        setBackground(ThemeManager.getStyle().getBoolean("shared_background", false) ? null : mSymbolStyle.getBackground(0x00000000));
        com.osfans.trime.keyboard.LiquidGlassFrameLayout.configureBackdrop(this, mSymbolStyle);
        initView();
        Log.w("SymbolsKeyboardView", "init time: " + (System.currentTimeMillis() - time));
    }

    public SymbolsKeyboardView(@NonNull Context context, Globals globals) {
        super(context);
        long time = System.currentTimeMillis();
        mKeyMap = globals.get("key_maps").checktable();
        mSymbolStyle = ThemeManager.getStyle().getStyle("symbol");
        mKeyStyle = mSymbolStyle.getKeyStyle("key", ThemeManager.getStyle().getKeyStyle("key"));
        mTabStyle = mSymbolStyle.getKeyStyle("tab_bar", ThemeManager.getStyle().getKeyStyle("candidate"));
        mToolStyle = mSymbolStyle.getKeyStyle("tool_bar", ThemeManager.getStyle().getKeyStyle("candidate"));
        mTrime = TrimeService.getInstance();
        setBackground(ThemeManager.getStyle().getBoolean("shared_background", false) ? null : mSymbolStyle.getBackground(0x00000000));
        com.osfans.trime.keyboard.LiquidGlassFrameLayout.configureBackdrop(this, mSymbolStyle);
        initView();
        Log.w("SymbolsKeyboardView", "init time: " + (System.currentTimeMillis() - time));
    }

    /**
     * ★ 2026-10-25 诊断：记录 measure 耗时（只在明显慢时打点，平时不刷日志）。
     *
     * <p>背景：符号面板原来用 FlexboxLayoutManager，它在 measure 阶段就要把整页
     * 条目（表情页 99 个）全部创建出来，实测单次 700~1400ms，而且每次把面板
     * 加回视图树都会重测一次 ⇒ 用户感知「点符号卡一下」。
     * 换成 GridLayoutManager 后降到 ~60~100ms（只建可见行），这个埋点留作回归监测。
     */
    @Override
    protected void onMeasure(int widthMeasureSpec, int heightMeasureSpec) {
        long t0 = System.currentTimeMillis();
        super.onMeasure(widthMeasureSpec, heightMeasureSpec);
        long d = System.currentTimeMillis() - t0;
        if (d > 200) {
            Log.w("SymbolsKeyboardView", "onMeasure took " + d + "ms (slow)");
        }
    }

    private void initView() {
        // 导入 android.view.ContextThemeWrapper
        // ★★ 2026-10-10 本地定制：用 SymbolsTabTheme 包裹上下文，
        //   让 TabLayout 构造时从样式读取 tabPaddingStart/End=2dp（默认 12dp），
        //   从而把类目标签间距收窄。Material 的 TabView.update() 每次都按这两个字段
        //   重设 padding，外部 setPadding / 反射改字段都会被重置，只有从样式改才稳。
        Context themedContext = new ContextThemeWrapper(getContext(), R.style.SymbolsTabTheme);
        // 使用 themedContext 来初始化 TabLayout 或 View
        TabLayout tabLayout = new TabLayout(themedContext);
        if (mSymbolStyle.getBoolean("glass_panel_styles", false)) {
            tabLayout.setBackground(mTabStyle.getBackground(0));
            tabLayout.setTabTextColors(mTabStyle.getTextColor(), mTabStyle.getKeyStyle("pressed", mTabStyle).getTextColor());
        } else {
            tabLayout.setTabTextColors(mKeyStyle.getTextColor(), mKeyStyle.getKeyStyle("pressed", mKeyStyle).getTextColor());
        }
        tabLayout.setSelectedTabIndicatorColor(mTabStyle.getColor("indicator_color", mSymbolStyle.getColor("indicator_color", mKeyStyle.getKeyStyle("pressed", mKeyStyle).getTextColor())));
        tabLayout.setTabMode(TabLayout.MODE_SCROLLABLE);
        // ★★ 2026-10-10 本地定制：标签聚拢（默认 fill 会把标签均匀铺满整行，
        //   间距由「铺开」决定，与 padding 无关 —— 这正是上一版收窄 padding 却「没变化」的原因）。
        //   改 CENTER 后标签紧凑成组，再配合上面的小 padding，类目间距才真正收紧。
        tabLayout.setTabGravity(TabLayout.GRAVITY_CENTER);
        viewPager = new ViewPager2(getContext());
        if (mSymbolStyle.getBoolean("glass_panel_styles", false)) {
            viewPager.registerOnPageChangeCallback(new ViewPager2.OnPageChangeCallback() {
                @Override public void onPageScrolled(int position, float offset, int pixels) {
                    LiquidGlassFrameLayout.invalidateGlassTree(viewPager);
                }
            });
        }
        // ★★ 2026-10-09 本地定制 ★★
        // 原结构：外层 HORIZONTAL [ root(页签行 + 内容区, weight 1) | 按钮栏(MATCH_PARENT 高) ]
        //   ⇒ 按钮栏与「整个面板」等高，它的第一个键（⌫）压在顶部页签行上，
        //      把页签行里靠右的类目（如「序号」）盖住。
        // 新结构：外层 VERTICAL [ 页签行(横跨全宽) , body ]
        //         body = HORIZONTAL/VERTICAL [ 内容区(weight 1) | 按钮栏 ]
        //   ⇒ 页签行横跨全宽不再被遮挡；按钮栏只与内容区等高 ⇒ ⌫ 与符号键第一行对齐。
        LinearLayout body = new LinearLayout(getContext());
        // ⚠️ 不要在这里 setClipChildren(false)：符号面板一屏几十个 KeyView，
        //    关闭裁剪会让它们全部参与绘制（GPU 负担），是卡顿的一个来源。
        //    上游原结构也没关裁剪，保持默认即可。
        final int tabHeight = mTabStyle.getHeight(ViewGroup.LayoutParams.WRAP_CONTENT);
        setOrientation(LinearLayout.VERTICAL);
        if (mTabStyle.getGravity() == Gravity.BOTTOM) {
            addView(body, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1));
            addView(tabLayout, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, tabHeight));
        } else {
            addView(tabLayout, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, tabHeight));
            addView(body, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1));
        }
        mAdapter = new ListPagerAdapter(mKeyMap);
        viewPager.setAdapter(mAdapter);
        // ★★ 2026-10-10 本地定制：预加载相邻 tab，避免切到「表情2」等大页面时卡顿
        //   ViewPager2 默认 offscreenPageLimit=0，只保留当前页，切换时实时构建
        //   设为 1 后，左右相邻页会预先 build，切 tab 时基本无延迟
        viewPager.setOffscreenPageLimit(1);
        // 2. 使用 TabLayoutMediator 连接 TabLayout 和 ViewPager2
        new TabLayoutMediator(tabLayout, viewPager, (tab, position) -> {
            tab.setText(mKeyMap.get(position + 1).get("name").optjstring(String.valueOf(position + 1)));
        }).attach();
        // ★★ 2026-10-10 本地定制：同文 LiquidTabsUi 用 minimumWidth=dp(40) + wrapContent。
        //   Material TabLayout 默认 tabMaxWidth=180dp + tabIndicatorFullWidth=true（强制拉伸）。
        //   关闭全宽拉伸，并在布局完成后强制设每个 tab 宽度为文字自然宽度。
        tabLayout.setTabIndicatorFullWidth(false);
        final int minW = Math.max(40, (int) (getContext().getResources().getDisplayMetrics().density * 40 + 0.5f));
        tabLayout.post(new Runnable() {
            @Override
            public void run() {
                for (int i = 0; i < tabLayout.getTabCount(); i++) {
                    TabLayout.Tab t = tabLayout.getTabAt(i);
                    if (t == null) continue;
                    View v = t.getCustomView();
                    if (v instanceof TextView) {
                        TextView tv = (TextView) v;
                        tv.setMaxWidth(minW);
                        tv.setMinWidth(minW);
                        tv.setEllipsize(null);
                    } else if (v != null) {
                        ViewGroup.LayoutParams lp = v.getLayoutParams();
                        if (lp != null) {
                            lp.width = minW;
                            v.setLayoutParams(lp);
                        }
                    }
                }
            }
        });
        LinearLayout mButtonBar = new LinearLayout(getContext());
        mButtonBar.setOrientation(LinearLayout.VERTICAL);

        KeyView mHide = new KeyView(getContext(), mSymbolStyle.getBoolean("glass_panel_styles", false) ? mToolStyle.getKeyStyle("key", mKeyStyle) : mKeyStyle);
        // ★★ 2026-10-09 本地定制：返回键图标换成键盘图标（mdi_keyboard_close，
        //   与主页工具栏「收起键盘」一致的图标；getSpan 会按图片名渲染成图标）
        mHide.setText("mdi_keyboard_close");
        mHide.setContentDescription("返回");
        mHide.setOnClickListener(new OnClickListener() {
            @Override
            public void onClick(View v) {
                mTrime.showSymbolsView(false);
            }
        });
        KeyView mPrev = new KeyView(getContext(), mSymbolStyle.getBoolean("glass_panel_styles", false) ? mToolStyle.getKeyStyle("key", mKeyStyle) : mKeyStyle);
        mPrev.setText("⇑");
        mPrev.setContentDescription("上一页");
        mPrev.setOnClickListener(new OnClickListener() {
            @Override
            public void onClick(View v) {
               pageUp();
            }
        });
        KeyView mNext = new KeyView(getContext(), mSymbolStyle.getBoolean("glass_panel_styles", false) ? mToolStyle.getKeyStyle("key", mKeyStyle) : mKeyStyle);
        mNext.setText("⇓");
        mNext.setContentDescription("下一页");
        mNext.setOnClickListener(new OnClickListener() {
            @Override
            public void onClick(View v) {
               pageDown();
            }
        });
        KeyView backSpace = new KeyView(getContext(), mSymbolStyle.getBoolean("glass_panel_styles", false) ? mToolStyle.getKeyStyle("key", mKeyStyle) : mKeyStyle);
        backSpace.setText(" ⌫");
        backSpace.setContentDescription("删除");
        backSpace.setOnClickListener(new OnClickListener() {
            @Override
            public void onClick(View v) {
                mTrime.onKey(KeyEvent.KEYCODE_DEL, 0);
            }
        });

        LuaValue keys = mToolStyle.get("keys");
        // ★ 本地定制：功能键的权重可配（symbol.tool_bar.key_weight）。
        //   原来写死 1 ⇒ 键数一变，每个键的高度就被均分改变（6 个变 4 个时 +50%）。
        //   给每个键单独配权重时可写成 key_weights = { 1, 2, 2, 1 }（与 keys 等长）。
        final LuaValue keyWeights = mToolStyle.get("key_weights");
        final float defaultWeight = mToolStyle.getFloat("key_weight", 1.0f);
        if (keys.istable()) {
            int len = keys.length();
            // ★★ 2026-10-09 本地定制：返回键(hide)永远置顶（用户要求），其余键保持
            //   symbol.tool_bar.keys 的顺序。
            boolean hasHide = false;
            for (int i = 0; i < len; i++) {
                if ("hide".equals(keys.get(i + 1).tojstring())) { hasHide = true; break; }
            }
            if (hasHide) {
                mButtonBar.addView(mHide, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT, defaultWeight));
            }
            for (int i = 0; i < len; i++) {
                String k = keys.get(i + 1).tojstring();
                if ("hide".equals(k)) continue;   // 已在顶部添加，避免重复
                float w = defaultWeight;
                if (keyWeights.istable() && keyWeights.length() >= i + 1) {
                    w = (float) keyWeights.get(i + 1).optdouble(defaultWeight);
                }
                switch (k) {
                    case "page_up":
                        mButtonBar.addView(mPrev, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT, w));
                        break;
                    case "page_down":
                        mButtonBar.addView(mNext, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT, w));
                        break;
                    default:
                        KeyView key = new KeyView(getContext(), new Key(new Event(k)), mSymbolStyle.getBoolean("glass_panel_styles", false) ? mToolStyle.getKeyStyle("key", mKeyStyle) : mKeyStyle);
                        mButtonBar.addView(key, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT, w));
                }
            }
        } else {
            mButtonBar.addView(mHide, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT, defaultWeight));
            mButtonBar.addView(mPrev, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT, defaultWeight));
            mButtonBar.addView(mNext, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT, defaultWeight));
            mButtonBar.addView(backSpace, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT, defaultWeight));
        }
        // ★ 本地定制：按钮栏挂到 body（只与内容区等高），页签行已单独占一行
        final int toolSize = mToolStyle.getHeight(ThemeManager.getCandidateHeight());
        switch (mToolStyle.getGravity(Gravity.RIGHT)) {
            case Gravity.LEFT:
                body.setOrientation(HORIZONTAL);
                mButtonBar.setOrientation(VERTICAL);
                body.addView(mButtonBar, 0, new LinearLayout.LayoutParams(toolSize, ViewGroup.LayoutParams.MATCH_PARENT));
                body.addView(viewPager, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1));
                break;
            case Gravity.RIGHT:
                body.setOrientation(HORIZONTAL);
                mButtonBar.setOrientation(VERTICAL);
                body.addView(viewPager, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1));
                body.addView(mButtonBar, new LinearLayout.LayoutParams(toolSize, ViewGroup.LayoutParams.MATCH_PARENT));
                break;
            case Gravity.TOP:
                body.setOrientation(VERTICAL);
                mButtonBar.setOrientation(HORIZONTAL);
                body.addView(mButtonBar, 0, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, toolSize));
                body.addView(viewPager, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1));
                break;
            case Gravity.BOTTOM:
                body.setOrientation(VERTICAL);
                mButtonBar.setOrientation(HORIZONTAL);
                body.addView(viewPager, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1));
                body.addView(mButtonBar, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, toolSize));
                break;
        }
    }

    public boolean pageDown() {
        RecyclerView list = getListView(viewPager, mAdapter);
        list.smoothScrollBy(0, list.getHeight());
        return true;
    }

    public boolean pageUp() {
        RecyclerView list = getListView(viewPager, mAdapter);
        list.smoothScrollBy(0, -list.getHeight());
        return true;
    }

    private RecyclerView getListView(ViewPager2 viewPager2, ListPagerAdapter mAdapter) {
        // 1. 获取当前页码
        int currentPos = viewPager2.getCurrentItem();

// 2. 访问 ViewPager2 内部的 RecyclerView
        RecyclerView internalRecyclerView = (RecyclerView) viewPager2.getChildAt(0);

// 3. 找到当前位置对应的 ViewHolder
        RecyclerView.ViewHolder viewHolder = internalRecyclerView.findViewHolderForAdapterPosition(currentPos);

        if (viewHolder instanceof ListPagerAdapter.ListViewHolder) {
            // 4. 获取你在 ViewHolder 中定义的 recyclerView
            return ((ListPagerAdapter.ListViewHolder) viewHolder).recyclerView;
            // 现在你可以对当前页的 RecyclerView 进行操作了
        }
        return mAdapter.getListView();
    }


    @Override
    public InputStream findResource(String name) {
        try {
            if (new File(name).exists())
                return new FileInputStream(name);
        } catch (Exception e) {
        }
        try {
            return new FileInputStream(new File(Config.getKeyboardDir(), name));
        } catch (Exception e) {
        }

        try {
            return getContext().getAssets().open("themes/default/keyboards/" + name);
        } catch (Exception ioe) {
           /*if (BuildConfig.DEBUG)
             e.printStackTrace();*/
        }
        try {
            return getContext().getAssets().open("themes/default/keyboards/symbols.lua");
        } catch (Exception ioe) {
           /*if (BuildConfig.DEBUG)
             e.printStackTrace();*/
        }
        return null;
    }

    @Override
    public String findFile(String filename) {
        if (filename.startsWith("/"))
            return filename;
        return new File(Config.getKeyboardDir(), filename).getAbsolutePath();
    }

}
