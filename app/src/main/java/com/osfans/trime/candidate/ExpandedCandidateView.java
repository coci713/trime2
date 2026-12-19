/*
 * SPDX-FileCopyrightText: 2015 - 2026 Rime community
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package com.osfans.trime.candidate;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Matrix;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.PorterDuff;
import android.graphics.PorterDuffColorFilter;
import android.graphics.PorterDuffXfermode;
import android.graphics.drawable.BitmapDrawable;
import android.text.Spannable;
import android.text.SpannableString;
import android.text.TextUtils;
import android.text.style.AbsoluteSizeSpan;
import android.text.style.DynamicDrawableSpan;
import android.text.style.ImageSpan;
import android.util.Log;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.LinearLayout;

import androidx.annotation.NonNull;
import androidx.recyclerview.widget.LinearLayoutManager;
import androidx.recyclerview.widget.LinearSmoothScroller;
import androidx.recyclerview.widget.RecyclerView;

import com.androlua.LuaBitmap;
import com.google.android.flexbox.AlignItems;
import com.google.android.flexbox.FlexDirection;
import com.google.android.flexbox.FlexWrap;
import com.google.android.flexbox.FlexboxLayoutManager;
import com.google.android.flexbox.JustifyContent;
import com.osfans.trime.Config;
import com.osfans.trime.Event;
import com.osfans.trime.Key;
import com.osfans.trime.TrimeService;
import com.osfans.trime.core.CandidateItem;
import com.osfans.trime.keyboard.KeyView;
import com.osfans.trime.theme.KeyStyle;
import com.osfans.trime.theme.Style;
import com.osfans.trime.theme.ThemeManager;

import org.luaj.LuaValue;

import java.util.ArrayList;

public class ExpandedCandidateView extends LinearLayout {

    private final TrimeService mTrime;
    private final Style mCandidateStyle;
    private final KeyStyle mKeyStyle;
    private RecyclerView mListView;
    private FlexboxCandidateAdapter mAdapter;
    private KeyView mChar;
    /** ★ 2026-12-05：右侧按钮栏（原来是构造函数里的局部变量，按权重布局需要提到字段）。 */
    private LinearLayout mButtonBar;
    /** ★ 2026-12-05：右侧按钮栏的「退格」键（方案 A：夹在翻页 ▼ 与 全/单 之间）。 */
    private KeyView mBackspace;

    public void invalidateAllKeys() {
        if (mListView.isComputingLayout()) mListView.post(mAdapter::notifyDataSetChanged);
        else mAdapter.notifyDataSetChanged();
    }

    public ExpandedCandidateView(@NonNull Context context) {
        super(context);
        Style candidateStyle = ThemeManager.getStyle().getStyle("candidate");
        mCandidateStyle = candidateStyle.getStyle("expanded", candidateStyle);
        mKeyStyle = mCandidateStyle.getKeyStyle("key", ThemeManager.getStyle().getKeyStyle("key"));
        mTrime = TrimeService.getInstance();
        setBackground(ThemeManager.getStyle().getBoolean("shared_background", false) ? null : mCandidateStyle.getBackground(0x00000000));
        com.osfans.trime.keyboard.LiquidGlassFrameLayout.configureBackdrop(this, mCandidateStyle);
        initView();
        //setClipChildren(false);
        //setClipToPadding(false);
    }

    private void initView() {
        mListView = new RecyclerView(getContext());
        mListView.setClipChildren(false);
        mListView.setClipToPadding(false);
        FlexboxLayoutManager flexManager = new FlexboxLayoutManager(getContext()) {
            @Override
            public void onLayoutChildren(RecyclerView.Recycler recycler, RecyclerView.State state) {
                try {
                    super.onLayoutChildren(recycler, state);
                } catch (IndexOutOfBoundsException e) {
                    // 仅记录日志，不让应用崩溃
                    android.util.Log.e("ExpandedCandidate", "Catching Flexbox layout crash", e);
                }
            }
        };
        // 1. 主轴设为横向 (ROW)
        flexManager.setFlexDirection(FlexDirection.ROW);
        flexManager.setFlexWrap(FlexWrap.WRAP);             // 开启换行（换列）
        // 4. 设置对齐方式
        // 1. 改为左对齐，配合 Adapter 里的 flexGrow 实现整齐填充
        flexManager.setJustifyContent(JustifyContent.FLEX_START);
        flexManager.setAlignItems(AlignItems.CENTER);
        mListView.setLayoutManager(flexManager);
        mListView.setItemViewCacheSize(40); // 增加缓存数量
        mListView.setItemAnimator(null);
        if (mCandidateStyle.getBoolean("glass_panel_styles", false)) {
            mListView.addOnScrollListener(new RecyclerView.OnScrollListener() {
                @Override public void onScrolled(@NonNull RecyclerView rv, int dx, int dy) {
                    com.osfans.trime.keyboard.LiquidGlassFrameLayout.invalidateGlassTree(rv);
                }
            });
        }
        //mListView.setInitialPrefetchItemCount(8); // 提前预取
        LinearLayout mButtons = new LinearLayout(getContext());
        mButtons.setOrientation(VERTICAL);
        mButtons.setClipChildren(false);
        mButtons.setClipToPadding(false);

        mButtonBar = new LinearLayout(getContext());
        mButtonBar.setOrientation(VERTICAL);
        mButtonBar.setClipChildren(false);
        mButtonBar.setClipToPadding(false);

        LinearLayout layout = new LinearLayout(getContext());

        switch (mCandidateStyle.getKeyStyle("filter_bar").getGravity(Gravity.LEFT)) {
            case Gravity.LEFT:
                mButtons.setOrientation(VERTICAL);
                layout.setOrientation(HORIZONTAL);
                layout.addView(mButtons, new LinearLayout.LayoutParams(ThemeManager.getCandidateHeight(), ViewGroup.LayoutParams.MATCH_PARENT));
                layout.addView(mListView, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT, 1));
                addView(layout, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT, 1));
                break;
            case Gravity.RIGHT:
                mButtons.setOrientation(VERTICAL);
                layout.setOrientation(HORIZONTAL);
                layout.addView(mListView, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT, 1));
                layout.addView(mButtons, new LinearLayout.LayoutParams(ThemeManager.getCandidateHeight(), ViewGroup.LayoutParams.MATCH_PARENT));
                addView(layout, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT, 1));
                break;
            case Gravity.TOP:
                mButtons.setOrientation(HORIZONTAL);
                layout.setOrientation(VERTICAL);
                layout.addView(mButtons, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ThemeManager.getCandidateHeight()));
                layout.addView(mListView, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT, 1));
                addView(layout, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT, 1));
                break;
            case Gravity.BOTTOM:
                mButtons.setOrientation(HORIZONTAL);
                layout.setOrientation(VERTICAL);
                layout.addView(mListView, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT, 1));
                layout.addView(mButtons, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ThemeManager.getCandidateHeight()));
                addView(layout, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT, 1));
                break;
        }
        if (!mCandidateStyle.getKeyStyle("filter_bar").getBoolean("show", true)) {
            mButtons.setVisibility(GONE);
        }
        switch (mCandidateStyle.getKeyStyle("tool_bar").getGravity(Gravity.RIGHT)) {
            case Gravity.LEFT:
                setOrientation(HORIZONTAL);
                mButtonBar.setOrientation(VERTICAL);
                addView(mButtonBar, 0, new LinearLayout.LayoutParams(ThemeManager.getCandidateHeight(), ViewGroup.LayoutParams.MATCH_PARENT));
                break;
            case Gravity.RIGHT:
                setOrientation(HORIZONTAL);
                mButtonBar.setOrientation(VERTICAL);
                addView(mButtonBar, new LinearLayout.LayoutParams(ThemeManager.getCandidateHeight(), ViewGroup.LayoutParams.MATCH_PARENT));
                break;
            case Gravity.TOP:
                setOrientation(VERTICAL);
                mButtonBar.setOrientation(HORIZONTAL);
                addView(mButtonBar, 0, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ThemeManager.getCandidateHeight()));
                break;
            case Gravity.BOTTOM:
                setOrientation(VERTICAL);
                mButtonBar.setOrientation(HORIZONTAL);
                addView(mButtonBar, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ThemeManager.getCandidateHeight()));
                break;
        }

        //addView(mButtons,new LinearLayout.LayoutParams(ThemeManager.getCandidateHeight(), ViewGroup.LayoutParams.MATCH_PARENT));
        //addView(mListView,new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT,ViewGroup.LayoutParams.MATCH_PARENT,1));
        //addView(mButtonBar,new LinearLayout.LayoutParams(ThemeManager.getCandidateHeight(), ViewGroup.LayoutParams.MATCH_PARENT));

        // 添加左侧六个笔画过滤/功能键
        addStrokeKey(mButtons, "h", "一", "横"); //
        addStrokeKey(mButtons, "s", "丨", "竖"); //
        addStrokeKey(mButtons, "p", "丿", "撇"); //
        addStrokeKey(mButtons, "n", "丶", "点/捺"); //
        addStrokeKey(mButtons, "z", "乙", "折"); //
        addStrokeKey(mButtons, null, "X", "清空过滤"); //  (对应你代码中的 x)

        mListView.setAdapter(mAdapter = new FlexboxCandidateAdapter(new ArrayList<>()));

        KeyView mHide = new KeyView(getContext(), mCandidateStyle.getBoolean("glass_panel_styles", false) ? mCandidateStyle.getKeyStyle("tool_bar").getKeyStyle("key", mKeyStyle) : mKeyStyle);
        // ★ 2026-10-11 本地定制：原为空心三角 "△"。用户要求换成**跟候选栏那个下拉尖角
        //   （candidate.key.text，通常 = "mdi_chevron_down"）相反方向**的图标。
        //   实现：直接把主题自己那张下拉尖角图旋转 180° 当作收起图标
        //   （尖角左右对称 ⇒ 旋转 180° 与垂直翻转等价，笔画粗细完全一致）。
        //   好处：不要求每个主题额外提供 mdi_chevron_up.png，任何主题都能显示。
        CharSequence collapseIcon = buildCollapseIcon();
        if (collapseIcon != null) {
            mHide.setTextSpan(collapseIcon);
        } else {
            // 兜底：主题没配下拉图（例如纯文本箭头）时，仍按图片名找一次
            mHide.setText("mdi_chevron_up");
        }
        mHide.setContentDescription("收起候选面板");
        mHide.setOnClickListener(new OnClickListener() {
            @Override
            public void onClick(View v) {
                mTrime.showExtractedCandidatesView(false);
            }
        });
        KeyView mPrev = new KeyView(getContext(), mCandidateStyle.getBoolean("glass_panel_styles", false) ? mCandidateStyle.getKeyStyle("tool_bar").getKeyStyle("key", mKeyStyle) : mKeyStyle);
        // ★ 2026-10-11 本地定制：翻页键 = MDI menu-up（实心扁三角）。
        //   原先是 Unicode "▲"，它是**字形**：墨迹只有约 0.6em，大小还被
        //   candidate.key.text_size 的字体度量间接决定（之前只好乘 1.35 硬补偿）。
        //   改成按 MDI 路径直接画三角 ⇒ 尺寸由代码明确给出，跟字体度量解耦。
        mPrev.setTextSpan(buildTriangleIcon(true));
        mPrev.setContentDescription("上一页");
        mPrev.setOnClickListener(new OnClickListener() {
            @Override
            public void onClick(View v) {
                pageUp();
            }
        });
        KeyView mNext = new KeyView(getContext(), mCandidateStyle.getBoolean("glass_panel_styles", false) ? mCandidateStyle.getKeyStyle("tool_bar").getKeyStyle("key", mKeyStyle) : mKeyStyle);
        // ★ 2026-10-11 本地定制：翻页键 = MDI menu-down（实心扁三角）。同上。
        mNext.setTextSpan(buildTriangleIcon(false));
        mNext.setContentDescription("下一页");
        mNext.setOnClickListener(new OnClickListener() {
            @Override
            public void onClick(View v) {
                pageDown();
            }
        });
        // ★ 2026-12-05 本地定制：「退格」键（方案 A 的位置 = 翻页 ▼ 与 全/单 之间）。
        //   用 (Context, Key, KeyStyle) 构造而不是裸 OnClickListener：
        //   ① Key 带 BackSpace 预设（repeatable = true）⇒ 长按能连续删；
        //   ② KeyStyle 取 tool_bar.key（透明底），跟三个箭头、全/单 同一观感，
        //      不会像 keys 里直接写 "BackSpace" 那样套一层键帽底色。
        mBackspace = new KeyView(getContext(), new Key(new Event("BackSpace")),
                mCandidateStyle.getBoolean("glass_panel_styles", false) ? mCandidateStyle.getKeyStyle("tool_bar").getKeyStyle("key", mKeyStyle) : mKeyStyle);
        CharSequence bsIcon = buildBackspaceIcon();
        if (bsIcon != null) mBackspace.setTextSpan(bsIcon);
        mBackspace.setContentDescription("退格");

        mChar = new KeyView(getContext(), mCandidateStyle.getBoolean("glass_panel_styles", false) ? mCandidateStyle.getKeyStyle("tool_bar").getKeyStyle("key", mKeyStyle) : mKeyStyle);
        // ★ 2026-10-11 本地定制：原为纯文本 "全/单"（两字同大、折成两行）。
        //   用户要求仿工具栏「中/En」：**当前项字大、非当前项字小**。
        updateCharFilterText();
        mChar.setOnClickListener(new OnClickListener() {
            @Override
            public void onClick(View v) {
                CandidatesManager.toggleFilterChar();
                updateCharFilterText();
                update();
            }
        });

        LuaValue keys = mCandidateStyle.getKeyStyle("tool_bar").get("keys");
        if (keys.istable()) {
            int len = keys.length();
            for (int i = 0; i < len; i++) {
                String k = keys.get(i + 1).tojstring();
                switch (k) {
                    case "hide":
                        addBarButton(mHide, barWeight(k));
                        break;
                    case "page_up":
                        addBarButton(mPrev, barWeight(k));
                        break;
                    case "page_down":
                        addBarButton(mNext, barWeight(k));
                        break;
                    // ★ 2026-12-05：退格键。写 "backspace"（推荐）或旧的 "BackSpace" 都走这里，
                    //   统一用透明键样式 + ⌫ 图标，不会套出键帽底色。
                    case "backspace":
                    case "BackSpace":
                        addBarButton(mBackspace, barWeight(k));
                        break;
                    case "char_filter":
                        addBarButton(mChar, barWeight(k));
                        break;
                    default:
                        KeyView key = new KeyView(getContext(), new Key(new Event(k)), mCandidateStyle.getBoolean("glass_panel_styles", false) ? mCandidateStyle.getKeyStyle("tool_bar").getKeyStyle("key", mKeyStyle) : mKeyStyle);
                        addBarButton(key, barWeight(k));
                }
            }
        } else {
            addBarButton(mHide, 1f);
            addBarButton(mPrev, barWeight("page_up"));
            addBarButton(mNext, barWeight("page_down"));
            // ★ 2026-12-05：兜底顺序改成「收起 / ▲ / ▼ / ⌫ / 全单」——
            //   纯色 23 套配色里 18 套没配 tool_bar.keys，全靠这条兜底，这样它们也自动有删除键。
            addBarButton(mBackspace, barWeight("backspace"));
            addBarButton(mChar, 1f);
        }
    }

    /**
     * ★ 2026-12-05：右侧按钮栏每个按钮的权重。
     *
     * <p>翻页键（▲/▼）多占一点空间，退格键小一点 —— 退格键排在下翻页之后，
     * 自己的格子变小 + 上面两个变大 ⇒ 视觉上自然往下沉，比等分好看。
     * 全/单 和收起保持 1。
     */
    private static float barWeight(String token) {
        switch (token) {
            case "page_up":
            case "page_down":
                return 1.35f;
            case "backspace":
            case "BackSpace":
                return 0.75f;
            default:
                return 1f;
        }
    }

    /**
     * 按权重把按钮加进右侧栏。
     *
     * <p>以前一律 {@code (MATCH_PARENT, MATCH_PARENT, 1)} 等分。但 LinearLayout 里
     * 「主轴 MATCH_PARENT + weight」分配的是**剩余**空间（这里是 0），权重形同虚设；
     * 要给按钮不同的相对大小，主轴必须是 0、由 weight 决定。
     */
    private void addBarButton(View v, float weight) {
        LinearLayout.LayoutParams lp = mButtonBar.getOrientation() == LinearLayout.VERTICAL
                ? new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, weight)
                : new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, weight);
        mButtonBar.addView(v, lp);
    }

    public boolean pageDown() {
        mListView.smoothScrollBy(0, mListView.getHeight());
        return true;
    }

    public boolean pageUp() {
        mListView.smoothScrollBy(0, -mListView.getHeight());
        return true;
    }

    private void addStrokeKey(LinearLayout parent, String stroke, String label, String cd) {
        KeyView key = new KeyView(getContext(), mCandidateStyle.getBoolean("glass_panel_styles", false) ? mCandidateStyle.getKeyStyle("filter_bar").getKeyStyle("key", mKeyStyle) : mKeyStyle);
        key.setText(label);
        key.setContentDescription(cd);
        key.setOnClickListener(v -> {
            CandidatesManager.filterStroke(stroke, label);
            update();
        });
        parent.addView(key, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT, 1));
    }

    /**
     * ★ 2026-10-11 本地定制：翻页键的实心三角，直接按 MDI 的 menu-up / menu-down 几何形状画出来。
     *
     * MDI 官方定义（viewBox 24×24）：
     * <pre>
     *   menu-up   = M7,15 L12,10 L17,15 Z   → 底边 y=15，顶点 y=10   （宽 10 × 高 5，2:1 扁三角）
     *   menu-down = M7,10 L12,15 L17,10 Z   → 顶边 y=10，顶点 y=15
     * </pre>
     *
     * 为什么不再用文字 "▲/▼"：那是**字形**，墨迹高度只有约 0.6em，而且实际大小由
     * candidate.key.text_size 的字体度量间接决定（所以之前不得不乘 1.35 去硬补偿）。
     * 改成自己画图后，尺寸由下面这个 0.72 系数明确给出，跟字体度量彻底解耦。
     *
     * 尺寸：高 = candidate.key.text_size × 0.72，宽 = 2 × 高（保持 MDI 的 2:1）。
     *
     * @param up true = menu-up（上一页），false = menu-down（下一页）
     */
    private CharSequence buildTriangleIcon(boolean up) {
        float base = mKeyStyle.getTextSize();
        int h = Math.max(1, ThemeManager.dp2px(base * 0.72f));
        int w = h * 2;
        // 多留 1px，避免顶点/底边正好压在位图边界上被抗锯齿裁掉
        Bitmap bmp = Bitmap.createBitmap(w + 1, h + 1, Bitmap.Config.ARGB_8888);
        Canvas canvas = new Canvas(bmp);
        Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
        int color = mKeyStyle.getTextColor();
        paint.setColor(color != 0 ? color : 0xFF000000);
        Path path = new Path();
        if (up) {
            path.moveTo(0, h);
            path.lineTo(w, h);
            path.lineTo(w / 2f, 0);
        } else {
            path.moveTo(0, 0);
            path.lineTo(w, 0);
            path.lineTo(w / 2f, h);
        }
        path.close();
        canvas.drawPath(path, paint);

        BitmapDrawable drawable = new BitmapDrawable(getResources(), bmp);
        drawable.setBounds(0, 0, w + 1, h + 1);
        SpannableString span = new SpannableString(up ? "mdi_menu_up" : "mdi_menu_down");
        span.setSpan(new ImageSpan(drawable, DynamicDrawableSpan.ALIGN_CENTER),
                0, span.length(), Spannable.SPAN_EXCLUSIVE_EXCLUSIVE);
        return span;
    }

    /**
     * ★ 2026-12-05 本地定制：右侧按钮栏「退格」键的 ⌫ 图标（**实心**，跟 ▲▼ 同一套观感）。
     *
     * <p>跟翻页三角同一套思路：**自己画，不用字体字形**。U+232B(⌫) 的墨迹高度只有约 0.6em，
     * 实际大小还会被 candidate.key.text_size 的字体度量间接决定，放在这一列里会跟三角对不齐。
     *
     * <p>画法：实心五边形 + `PorterDuff.CLEAR` 把中间的 × **挖空**（不是描边画出来），
     * 这样键帽底色会从 × 里透出来，跟实心三角是同一套语言；用背景色硬画的话，
     * 碰到透明/毛玻璃键帽就会露出一块不匹配的色块。
     *
     * <p>尺寸比三角大一号（1.0 vs 0.72）：⌫ 是 1.55:1 的窄形状，三角是 2:1 的扁形状，
     * 同样高度下 ⌫ 看起来明显更小，所以要按光学重量补一点。
     */
    private CharSequence buildBackspaceIcon() {
        float base = mKeyStyle.getTextSize();
        int h = Math.max(1, ThemeManager.dp2px(base * 1.0f));
        int w = Math.max(1, Math.round(h * 1.55f));
        Bitmap bmp = Bitmap.createBitmap(w + 2, h + 2, Bitmap.Config.ARGB_8888);
        Canvas canvas = new Canvas(bmp);
        int color = mKeyStyle.getTextColor();
        if (color == 0) color = 0xFF000000;

        // 内缩 1px：抗锯齿会让边缘向外溢，不缩会正好压在位图边界上被裁掉
        float o = 1f;
        float left = o, right = o + w, top = o, bottom = o + h, midY = o + h / 2f;
        float notch = w * 0.30f;   // 左尖角 → 矩形左边

        Path path = new Path();
        path.moveTo(left, midY);
        path.lineTo(left + notch, top);
        path.lineTo(right, top);
        path.lineTo(right, bottom);
        path.lineTo(left + notch, bottom);
        path.close();

        Paint fill = new Paint(Paint.ANTI_ALIAS_FLAG);
        fill.setStyle(Paint.Style.FILL);
        fill.setColor(color);
        canvas.drawPath(path, fill);

        Paint cut = new Paint(Paint.ANTI_ALIAS_FLAG);
        cut.setStyle(Paint.Style.STROKE);
        cut.setStrokeWidth(Math.max(1f, h * 0.13f));
        cut.setStrokeCap(Paint.Cap.ROUND);
        cut.setXfermode(new PorterDuffXfermode(PorterDuff.Mode.CLEAR));
        float cx = (left + notch + right) / 2f;
        float r = h * 0.19f;
        canvas.drawLine(cx - r, midY - r, cx + r, midY + r, cut);
        canvas.drawLine(cx + r, midY - r, cx - r, midY + r, cut);

        BitmapDrawable drawable = new BitmapDrawable(getResources(), bmp);
        drawable.setBounds(0, 0, w + 2, h + 2);
        SpannableString span = new SpannableString("mdi_backspace");
        span.setSpan(new ImageSpan(drawable, DynamicDrawableSpan.ALIGN_CENTER),
                0, span.length(), Spannable.SPAN_EXCLUSIVE_EXCLUSIVE);
        return span;
    }

    /**
     * ★ 2026-10-11 本地定制：「收起候选面板」按钮的图标。
     *
     * 拿主题自己给候选栏用的那张下拉尖角图（candidate.key.text，通常 = "mdi_chevron_down"），
     * 原地旋转 180° 得到朝上的箭头。尖角左右对称 ⇒ 旋转 180° 与垂直翻转完全等价，
     * 笔画粗细、圆角都和下拉那只一模一样，视觉上就是「同一个箭头的反面」。
     *
     * 为什么不用固定图片名（mdi_chevron_up）：那要求**每个主题**的 images/ 里都放一张新图，
     * 漏一个主题就退化成把文件名当文字渲染（真机已验证：Q40 主题下显示成 "mdi_ch evro"）。
     * 改成从主题已有资源推导后，只要主题配了下拉尖角，收起按钮就一定有图标。
     *
     * @return 可直接交给 KeyView.setTextSpan() 的 CharSequence；失败返回 null，由调用方兜底。
     */
    private CharSequence buildCollapseIcon() {
        try {
            String name = mKeyStyle.get("text").optjstring("mdi_chevron_down");
            if (TextUtils.isEmpty(name)) return null;
            String path = Config.findImagePath(name.endsWith(".png") ? name : name + ".png");
            if (TextUtils.isEmpty(path)) return null;

            Bitmap src = LuaBitmap.getLocalBitmap(path);
            if (src == null) return null;

            Matrix matrix = new Matrix();
            matrix.postRotate(180f);
            Bitmap flipped = Bitmap.createBitmap(src, 0, 0, src.getWidth(), src.getHeight(), matrix, true);

            BitmapDrawable drawable = new BitmapDrawable(getResources(), flipped);
            int color = mKeyStyle.getTextColor();
            if (color != 0)
                drawable.setColorFilter(new PorterDuffColorFilter(color, PorterDuff.Mode.SRC_IN));

            int size = ThemeManager.dp2px(mKeyStyle.getTextSize());
            drawable.setBounds(0, 0, size, size);

            SpannableString span = new SpannableString(name);
            span.setSpan(new ImageSpan(drawable, DynamicDrawableSpan.ALIGN_CENTER),
                    0, name.length(), Spannable.SPAN_EXCLUSIVE_EXCLUSIVE);
            return span;
        } catch (Exception e) {
            Log.w("ExpandedCandidate", "buildCollapseIcon failed", e);
            return null;
        }
    }

    /**
     * ★ 2026-10-11 本地定制：「全/单」按钮的文案与字号。
     * 仿工具栏「中/En」的观感 —— 当前生效的那一项字大，另一项字小，中间用 "/" 分隔。
     * 语义：CandidatesManager.isFilterChar() == true 表示「只留单字」，
     * 此时按钮显示「单/全」（单 = 当前状态，所以放大）。
     */
    private void updateCharFilterText() {
        boolean single = CandidatesManager.isFilterChar();
        String active = single ? "单" : "全";
        String idle = single ? "全" : "单";
        SpannableString ss = new SpannableString(active + "/" + idle);
        float base = mKeyStyle.getTextSize();   // 主题 candidate.key.text_size（单位 dp）
        int big = Math.round(base * 1.05f);
        int small = Math.round(base * 0.55f);
        // ⚠️ 三个字符必须**逐个**给字号。漏掉哪个，哪个就退回 TextView 默认字号（= base 19dp），
        //    整串被顶宽到 ~40.5dp > 按钮可用宽度 ~38dp ⇒ 折成两行。
        ss.setSpan(new AbsoluteSizeSpan(big, true), 0, 1, Spannable.SPAN_EXCLUSIVE_EXCLUSIVE);
        ss.setSpan(new AbsoluteSizeSpan(small, true), 1, 2, Spannable.SPAN_EXCLUSIVE_EXCLUSIVE);
        ss.setSpan(new AbsoluteSizeSpan(small, true), 2, 3, Spannable.SPAN_EXCLUSIVE_EXCLUSIVE);
        mChar.setTextSpan(ss);
    }

    public void update() {
        if (mListView.isComputingLayout()) {
            // 如果正在布局，延迟一帧更新，防止冲突
            mListView.post(this::update);
            return;
        }
        CandidatesManager.reset();
        mListView.stopScroll(); // 刷新数据前停止可能的滑动
        mAdapter.setData(CandidatesManager.next(40));
        mListView.scrollToPosition(0);
        //mListView.invalidateItemDecorations();
    }

    public void show() {
        if (mListView.isComputingLayout()) {
            // 如果正在布局，延迟一帧更新，防止冲突
            mListView.post(this::show);
            return;
        }
        CandidatesManager.reset();
        CandidatesManager.resetFilter();
        mAdapter.setData(CandidatesManager.next(40));
        mListView.scrollToPosition(0);
        updateCharFilterText();
        //mListView.invalidateItemDecorations();
        if (mAdapter.getItemCount() == 0) {
            mTrime.showExtractedCandidatesView(false);
        }
    }

    public ArrayList<CandidateItem> getData() {
        return mAdapter.getData();
    }

    public void setData(ArrayList<CandidateItem> data) {
        mAdapter.setData(data);
    }

    public int getIdx() {
        // 1. 获取 LayoutManager 并转型
        RecyclerView.LayoutManager layoutManager = mListView.getLayoutManager();

        if (layoutManager instanceof FlexboxLayoutManager) {
            FlexboxLayoutManager linearManager = (FlexboxLayoutManager) layoutManager;

            // 2. 获取第一个“可见”项的序号（只要露出一像素就算）
            int firstVisibleItemPosition = linearManager.findFirstVisibleItemPosition();

            // 3. 获取第一个“完全可见”项的序号（整个 Item 都在屏幕内）
            int firstCompletelyVisibleItemPosition = linearManager.findFirstCompletelyVisibleItemPosition();

            return firstCompletelyVisibleItemPosition;
        }
        return 0;
    }

    public void setIdx(int idx) {
        if (idx < 0 || idx >= mAdapter.getItemCount() - 1)
            return;
        FlexboxLayoutManager layoutManager = (FlexboxLayoutManager) mListView.getLayoutManager();
        if (layoutManager == null) return;


        layoutManager.scrollToPosition(idx);
        // 2. 延迟一点点进行平滑置顶
        mListView.post(() -> {
            // 1. 先瞬间移动到目标位置（虽然不保证置顶，但能把目标拉入预加载范围）
            LinearSmoothScroller smoothScroller = new LinearSmoothScroller(getContext()) {
                @Override
                protected int getVerticalSnapPreference() {
                    return SNAP_TO_START;
                }
            };
            smoothScroller.setTargetPosition(idx);
            layoutManager.startSmoothScroll(smoothScroller);
        });
    }
}
