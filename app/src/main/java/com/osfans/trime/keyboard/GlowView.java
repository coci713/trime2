/*
 * SPDX-FileCopyrightText: 2015 - 2026 Rime community
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package com.osfans.trime.keyboard;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.RectF;
import android.view.View;
import android.view.animation.DecelerateInterpolator;

/**
 * 按键按下时的「贴边光晕」特效（对标百度输入法：按住按键时四周泛出一圈彩色光）。
 *
 * <p>做法：沿按键圆角矩形画多层由内到外、逐渐变淡的粗描边，叠加成柔和的泛光。
 * 不用 {@link Paint#setShadowLayer}（那需要软件层，会把绘制裁到 View 边界内），
 * 这样在硬件加速下也能正常渲染，且光晕可以溢出按键边界。
 *
 * <p>为了光晕不被裁掉，本 View 在布局上比按键大一圈（负 margin 外扩），
 * 绘制时用 {@link #setBleed(float)} 把内缩量补回来，保证描边仍贴着键的边缘。
 *
 * <p>颜色与涟漪共用 {@code key.pressed.mask.ripple} 的 color（没配则默认白 40%）。
 */
public class GlowView extends View {
    private final Paint mPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final RectF mRect = new RectF();
    private final float mDensity;
    /** 本 View 比按键外扩的像素数（= 布局上的负 margin）。 */
    private float mBleed;
    private int mColor = 0x66FFFFFF;
    private float mCornerDp = 10f;
    private float mStrokeDp = 3f;
    private float mBloomDp = 16f;

    public GlowView(Context context) {
        super(context);
        mDensity = context.getResources().getDisplayMetrics().density;
        mPaint.setStyle(Paint.Style.STROKE);
    }

    /** 布局外扩量（px）：绘制时要把这部分内缩回去，才能贴着按键边缘画。 */
    public void setBleed(float px) {
        mBleed = px;
    }

    /** 按住：淡入光晕。 */
    public void start(int color, long fadeInMs) {
        mColor = color;
        animate().cancel();
        setVisibility(VISIBLE);
        setAlpha(0f);
        animate()
                .alpha(1f)
                .setDuration(fadeInMs > 0 ? fadeInMs : 140)
                .setInterpolator(new DecelerateInterpolator(1.5f))
                .start();
        invalidate();
    }

    /** 松开：淡出并隐藏。 */
    public void stop(long fadeOutMs) {
        animate().cancel();
        animate()
                .alpha(0f)
                .setDuration(fadeOutMs > 0 ? fadeOutMs : 180)
                .withEndAction(() -> setVisibility(GONE))
                .start();
    }

    @Override
    protected void onDraw(Canvas canvas) {
        final int w = getWidth();
        final int h = getHeight();
        if (w <= 0 || h <= 0) return;

        final float inset = mBleed;
        final float corner = mCornerDp * mDensity;
        final int rgb = mColor & 0x00FFFFFF;
        final int baseA = (mColor >>> 24) & 0xFF;
        final float stroke = mStrokeDp * mDensity;
        final float bloom = mBloomDp * mDensity;

        // 6 层由内到外：宽度递增、alpha 递减 ⇒ 柔和的边缘泛光
        final int steps = 6;
        for (int i = 0; i < steps; i++) {
            final float grow = bloom * (i + 1) / steps; // 0..bloom
            final float a = baseA * (1f - (float) i / steps) * 0.55f;
            if (a < 2f) continue;
            mPaint.setStrokeWidth(stroke + grow);
            mPaint.setColor((((int) a) << 24) | rgb);
            mRect.set(
                    inset - grow * 0.5f,
                    inset - grow * 0.5f,
                    w - inset + grow * 0.5f,
                    h - inset + grow * 0.5f
            );
            canvas.drawRoundRect(mRect, corner + grow * 0.4f, corner + grow * 0.4f, mPaint);
        }
    }
}
