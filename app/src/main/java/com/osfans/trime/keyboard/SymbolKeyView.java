/*
 * SPDX-FileCopyrightText: 2015 - 2026 Rime community
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package com.osfans.trime.keyboard;

import android.content.Context;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.TransitionDrawable;
import androidx.annotation.Nullable;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.MotionEvent;
import android.widget.TextView;

import androidx.annotation.NonNull;

import com.osfans.trime.theme.KeyStyle;
import com.osfans.trime.theme.ThemeManager;

/**
 * ★★ 2026-10-09 本地定制（中文2 自编译版）★★
 *
 * 符号面板（SymbolsKeyboardView → ListPagerAdapter → LuaValueListAdapter）专用的**轻量键**。
 *
 * <p>为什么不用 {@link KeyView}：
 * <ul>
 *   <li>符号面板一页最多 <b>99 个</b>条目（表情页），而 FlexboxLayoutManager 在
 *       {@code onMeasure} 里会把整页条目 <b>全部</b>同步创建出来（要算出换行后的总高）；</li>
 *   <li>{@code KeyView} 是给主键盘设计的重量级控件：外层 FrameLayout + keyRoot FrameLayout
 *       + 点击 TextView + 上符/下符/长按符各一个 TextView + mask + preview，
 *       每个还要建 2 张背景（normal/pressed，内部各走一次 {@code File.exists} 磁盘 IO
 *       和一次 Drawable 构造），并对每个 TextView 调一次 {@code setTypeface}；</li>
 *   <li>Vivo ROM 的 {@code TextView.setTypeface} 会重建字体回退表
 *       （{@code VivoTextViewImpl.isUsedVivoSansFont → Typeface.checkIfVivoSansSCVF
 *       → Typeface.getFallback}），每个 TextView 一次；</li>
 * </ul>
 * 于是 99 × 数十毫秒 ⇒ 主线程阻塞 &gt; 5s ⇒ ANR。
 * 真机 dropbox 里的 {@code data_app_anr} 主线程栈正是：
 * <pre>
 *   at android.graphics.Typeface.getFallback
 *   at android.widget.VivoTextViewImpl.isUsedVivoSansFont
 *   at android.widget.TextView.setTypeface
 *   at com.osfans.trime.keyboard.KeyView.initView(KeyView.java:791)
 *   at com.osfans.trime.keyboard.KeyView.&lt;init&gt;(KeyView.java:123)
 *   at com.osfans.trime.keyboard.adapter.LuaValueListAdapter.onCreateViewHolder
 *   at com.google.android.flexbox.FlexboxHelper.calculateFlexLines
 * </pre>
 *
 * <p>本类只做符号面板真正需要的事：一张背景（普通/按下两态）+ 一段文字。
 * 视觉规格与原来完全一致 —— 背景仍取自主题 {@code symbol.text.background} /
 * {@code symbol.text.pressed.background}（不自造图片），字色/字号/对齐/内边距同源。
 */
public class SymbolKeyView extends TextView {

    /** 普通/按下两态背景。两态不同色时才建 TransitionDrawable。 */
    private TransitionDrawable mTransition;

    /** 主题基准字号（px），onMeasure 里按格子内容宽度据此等比缩放长文本。 */
    private float mBaseTextSizePx;

    /** 颜文字缩放下限（dp）：再长也最多缩到这么小，避免缩到看不见。 */
    private static final float MIN_TEXT_DP = 7f;

    /**
     * @param style      文字样式（字号/字色/对齐），来自符号面板的共享样式实例
     * @param normalBg   普通态背景，已由上层（LuaValueListAdapter）只解析一次后传入，
     *                   全面板复用同一对 Drawable，避免每个键各走一遍
     *                   KeyStyle.getBackground()（198 次 File.exists + 像素扫描）。
     * @param pressedBg  按下态背景，同上；可等于 normalBg 或为 null。
     */
    public SymbolKeyView(@NonNull Context context,
                         @NonNull KeyStyle style,
                         @Nullable Drawable normalBg,
                         @Nullable Drawable pressedBg) {
        super(context);
        setIncludeFontPadding(false);
        setSingleLine(true);
        setGravity(style.getGravity(Gravity.CENTER));
        setTextSize(TypedValue.COMPLEX_UNIT_DIP, style.getTextSize());
        setTextColor(style.getTextColor());

        // ★★ 2026-10-09 本地定制（颜文字页修复）★★
        // 不依赖 Android 原生自动缩放：在 Flexbox 测量下它不稳定，且与 setSingleLine 同用时
        // 经常失效（实测颜文字不缩放、被截断）。改为在 onMeasure 里按「格子内容宽度」手动把
        // 字号缩到能塞进统一键宽的最大值 —— 短文本保持主题字号、长文本自动缩小，
        // 即「键大小统一、文字随内容缩放」。
        mBaseTextSizePx = getTextSize(); // setTextSize 之后取当前 px 字号

        // 符号面板的键是 emoji / 标点 / 字符，用系统默认字体即可正确渲染。
        // 绝不在这里 setTypeface：Vivo ROM 的 TextView.setTypeface 会触发
        // checkIfVivoSansSCVF / Typeface.getFallback 的慢路径（见类注释 ANR 栈），
        // 一页 99 个键同步建出时，99 次慢调用 ⇒ 主线程阻塞 ⇒ 卡死。
        // 同文（osfans/trime）之所以流畅，正是符号键走轻量 View、不逐键设字体。

        // 内边距：与原 LuaValueListAdapter 里 dp2px(8) 一致
        int pad = ThemeManager.dp2px(8);
        setPadding(pad, pad, pad, pad);

        Drawable normal = normalBg;
        Drawable pressed = pressedBg;
        if (normal != null) {
            if (pressed != null && pressed != normal) {
                mTransition = new TransitionDrawable(new Drawable[]{normal, pressed});
                mTransition.setCrossFadeEnabled(true);
                setBackground(mTransition);
            } else {
                setBackground(normal);
            }
        }

        setClickable(true);
    }

    /*
     * ★★ 2026-10-09 本地定制（颜文字页修复）★★
     * 符号键统一宽度（Flexbox flexBasisPercent），但颜文字长短不一。这里在测量阶段
     * 按「格子可用内容宽度」把字号等比缩到能放下的最大值：
     *   - 短文本（普通符号/标点）放得下 ⇒ 保持主题基准字号（视觉统一）；
     *   - 长文本（颜文字）放不下 ⇒ 缩小字号塞进统一键宽，不再撑破格子、不再被截断。
     * 实测原生 setAutoSizeTextTypeUniformWithConfiguration 在此场景下失效，故手动实现。
     */
    @Override
    protected void onMeasure(int widthMeasureSpec, int heightMeasureSpec) {
        int widthMode = MeasureSpec.getMode(widthMeasureSpec);
        int widthSize = MeasureSpec.getSize(widthMeasureSpec);
        if (widthMode != MeasureSpec.UNSPECIFIED && widthSize > 0) {
            int contentWidth = widthSize - getPaddingLeft() - getPaddingRight();
            CharSequence text = getText();
            if (contentWidth > 0 && text != null && text.length() > 0) {
                float minPx = MIN_TEXT_DP * getResources().getDisplayMetrics().density;
                // 先在基准字号下量文本宽度
                getPaint().setTextSize(mBaseTextSizePx);
                float textWidth = getPaint().measureText(text.toString());
                float sizePx = mBaseTextSizePx;
                if (textWidth > contentWidth) {
                    sizePx = mBaseTextSizePx * contentWidth / textWidth;
                    if (sizePx < minPx) sizePx = minPx;
                }
                if (Math.abs(getTextSize() - sizePx) > 0.5f) {
                    setTextSize(TypedValue.COMPLEX_UNIT_PX, sizePx);
                }
            }
        }
        super.onMeasure(widthMeasureSpec, heightMeasureSpec);
    }

    @Override
    public boolean onTouchEvent(MotionEvent event) {
        if (mTransition != null) {
            switch (event.getActionMasked()) {
                case MotionEvent.ACTION_DOWN:
                    mTransition.startTransition(0);
                    break;
                case MotionEvent.ACTION_UP:
                case MotionEvent.ACTION_CANCEL:
                    mTransition.reverseTransition(0);
                    break;
                default:
                    break;
            }
        }
        return super.onTouchEvent(event);
    }
}
