/*
 * SPDX-FileCopyrightText: 2015 - 2026 Rime community
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package com.osfans.trime.keyboard;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.RadialGradient;
import android.graphics.Shader;
import android.view.View;
import android.view.animation.AnimationUtils;

/**
 * 按键按下时的「水滴入水」涟漪特效。
 *
 * <p>从触点炸开 N 个错峰圆环：柔边径向渐变填充（由亮渐透明）+ 细亮外环 + 逐帧渐隐，
 * 最后收尾一个中心亮点（像水滴砸下那一下）。GIF 遮罩做不到渐隐/柔边（GIF alpha 只有 1-bit），
 * 故用自定义 View 画。
 *
 * <p>主题配置（{@code key.pressed.mask} 子样式）：
 *
 * <pre>
 * mask = {
 *     ripple = true,                                  -- 默认白 25%、600ms、2 环
 *     -- 或可调：
 *     ripple = { color = 0x66FFFFFF, duration = 600, rings = 2 },
 * }
 * </pre>
 */
public class RippleView extends View {
    /** 环与环之间的间隔（ms） */
    private static final long RING_GAP_MS = 120;
    /** 中心亮点时长（ms） */
    private static final long DOT_MS = 150;

    private final Paint mFillPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint mRingPaint = new Paint(Paint.ANTI_ALIAS_FLAG);

    private long mStartTime;
    private boolean mRunning = false;
    private float mCx, mCy;
    private float mMaxRadius;
    private int mColor = 0x40FFFFFF;
    private long mDuration = 600;
    private int mRings = 2;

    public RippleView(Context context) {
        super(context);
        mFillPaint.setStyle(Paint.Style.FILL);
        mRingPaint.setStyle(Paint.Style.STROKE);
    }

    /**
     * 开始一次涟漪。
     *
     * @param cx       触点 x（本视图坐标）
     * @param cy       触点 y（本视图坐标）
     * @param color    水波颜色（含 alpha，如 0x66FFFFFF）
     * @param duration 单环寿命（ms）
     * @param rings    环数（错峰）
     */
    public void start(float cx, float cy, int color, int duration, int rings) {
        mCx = cx;
        mCy = cy;
        mColor = color;
        mDuration = duration > 0 ? duration : 600;
        mRings = Math.max(1, rings);
        // 最大半径：到最远角的距离 × 0.8，保证铺满按键又保留边界感
        float dx = Math.max(mCx, getWidth() - mCx);
        float dy = Math.max(mCy, getHeight() - mCy);
        mMaxRadius = (float) Math.sqrt(dx * dx + dy * dy) * 0.8f;
        mStartTime = AnimationUtils.currentAnimationTimeMillis();
        mRunning = true;
        invalidate();
    }

    private float dp(float n) {
        return n * getResources().getDisplayMetrics().density;
    }

    @Override
    protected void onDraw(Canvas canvas) {
        if (!mRunning) return;
        final long t = AnimationUtils.currentAnimationTimeMillis() - mStartTime;
        final long total = mDuration + (long) (mRings - 1) * RING_GAP_MS;
        if (t > total || getWidth() == 0 || getHeight() == 0) {
            mRunning = false;
            return;
        }
        final int a0 = (mColor >>> 24) & 0xFF; // 峰值 alpha
        final int rgb = mColor & 0x00FFFFFF;

        for (int i = 0; i < mRings; i++) {
            final long ts = t - i * RING_GAP_MS;
            if (ts < 0) continue;
            final float rt = ts / (float) mDuration; // 0..1
            if (rt > 1f) continue;
            final float e = 1f - (1f - rt) * (1f - rt); // ease-out：先快后慢
            final float radius = mMaxRadius * e;
            if (radius <= 0.5f) continue;
            final float alpha = (1f - rt) * a0 / 255f; // 渐隐

            // 1) 柔边填充：中心 alpha*0.45 -> 边缘透明（径向渐变）
            final int fillA = (int) (alpha * 0.45f * 255f);
            mFillPaint.setShader(new RadialGradient(mCx, mCy, radius,
                    (fillA << 24) | rgb, rgb, Shader.TileMode.CLAMP));
            canvas.drawCircle(mCx, mCy, radius, mFillPaint);

            // 2) 细亮外环：水波那一圈（随扩散变细）
            final float strokeW = Math.max(1.5f, dp(3f) * (1f - rt * 0.6f));
            mRingPaint.setShader(null);
            mRingPaint.setStrokeWidth(strokeW);
            mRingPaint.setColor((((int) (alpha * 0.9f * 255f)) << 24) | rgb);
            canvas.drawCircle(mCx, mCy, Math.max(0.5f, radius - strokeW * 0.5f), mRingPaint);
        }

        // 3) 中心亮点：前 150ms，像水滴砸下那一下
        if (t < DOT_MS) {
            final float p = t / (float) DOT_MS;
            final float r = dp(7f) * (1f - p) + dp(2f);
            final int dotA = (int) ((1f - p) * 0.5f * 255f);
            mFillPaint.setShader(null);
            mFillPaint.setColor((dotA << 24) | rgb);
            canvas.drawCircle(mCx, mCy, r, mFillPaint);
        }

        invalidate(); // 续帧
    }
}
