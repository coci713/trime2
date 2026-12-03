/*
 * SPDX-FileCopyrightText: 2015 - 2026 Rime community
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package com.osfans.trime.keyboard;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.view.View;
import android.view.ViewParent;
import android.view.animation.AnimationUtils;

/**
 * 按键按下时的「水滴入水」涟漪特效。
 *
 * <p>从触点炸开两圈错峰的波纹（柔边填充 + 细亮外环），边扩散边淡出，
 * 开头 150ms 还有一个中心亮点，像水滴砸下去那一下。
 *
 * <p><b>颜色</b>由主题 {@code key.pressed.mask.ripple.color} 决定
 * （没配就退化成半透明白），见 {@code mMaskStyle.getRippleColor(...)} 的调用处。
 *
 * <p><b>为什么不用 RadialGradient</b>：真机（vivo）上 {@code setShader} 的圆画不出来，
 * 同样位置同样半径的纯色圆却正常 ⇒ 柔边改成「多层同心圆、alpha 由外向内递增」，
 * 视觉上等价且不依赖 shader 渲染路径。
 *
 * <p><b>布局注意</b>：本 View 是 MATCH_PARENT 盖在 keyRoot 上的覆盖层，
 * 必须 {@code onMeasure} 报 0×0 + {@code layout()} 里按父的实际尺寸铺开，
 * 否则 AT_MOST 约束下会取满可用宽、把 WRAP_CONTENT 的工具栏键撑成整行
 * （整条工具栏只剩一个图标的那个 bug）。
 */
public class RippleView extends View {
    /** 环与环之间的间隔（ms） */
    private static final long RING_GAP_MS = 120;
    /** 中心亮点时长（ms） */
    private static final long DOT_MS = 150;
    /** 柔边填充由外到内叠几层圆。 */
    private static final int FILL_STEPS = 10;

    private final Paint mFillPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint mRingPaint = new Paint(Paint.ANTI_ALIAS_FLAG);

    private long mStartTime;
    private boolean mRunning = false;
    private float mCx, mCy;
    private int mColor = 0x5CFFFFFF;
    private long mDuration = 620;
    private int mRings = 2;

    public RippleView(Context context) {
        super(context);
        mFillPaint.setStyle(Paint.Style.FILL);
        mRingPaint.setStyle(Paint.Style.STROKE);
        // 纯装饰层：压在键面最上层也不能抢触摸（返回 false ⇒ 事件继续交给 KeyView）
        setClickable(false);
        setFocusable(false);
    }

    // ══════════════════════════════════════════════════════════════════════════
    // ★ 覆盖层不参与父布局尺寸推导（同 KeyView 里光雾的老问题，见类注释）。
    //   MATCH_PARENT 的覆盖层在 AT_MOST 下会取满可用宽度，把 keyRoot / WRAP_CONTENT
    //   的 KeyView 撑成整行宽 ⇒ 工具栏那排键会被挤到只剩第一个。测量报 0×0，
    //   layout() 时按父的实际尺寸铺满即可（getWidth() 在绘制/start() 里仍然正确）。
    // ══════════════════════════════════════════════════════════════════════════
    @Override
    protected void onMeasure(int widthMeasureSpec, int heightMeasureSpec) {
        setMeasuredDimension(0, 0);
    }

    @Override
    public void layout(int l, int t, int r, int b) {
        ViewParent p = getParent();
        if (p instanceof View) {
            View pv = (View) p;
            super.layout(0, 0, pv.getWidth(), pv.getHeight());
        } else {
            super.layout(l, t, r, b);
        }
    }

    /**
     * 开始一次涟漪。
     *
     * @param cx       触点 x（本视图坐标）
     * @param cy       触点 y（本视图坐标）
     * @param color    水波颜色（含 alpha，如 0x5CFFFFFF）
     * @param duration 单环寿命（ms）
     * @param rings    环数（错峰）
     */
    public void start(float cx, float cy, int color, int duration, int rings) {
        mCx = cx;
        mCy = cy;
        mColor = color;
        mDuration = duration > 0 ? duration : 620;
        mRings = Math.max(1, rings);
        mStartTime = AnimationUtils.currentAnimationTimeMillis();
        mRunning = true;
        invalidate();
    }

    /**
     * 最大半径：到最远角的距离 × 0.8，保证铺满按键又保留边界感。
     *
     * <p>⚠️ 每次绘制时现算，不能在 {@link #start()} 里算一次存起来 ——
     * start() 那一刻 View 可能还没量过尺寸（getWidth()=0），
     * 算出来的半径会是 0 ⇒ 第一下按键什么都看不见。
     */
    private float maxRadius() {
        final float dx = Math.max(mCx, getWidth() - mCx);
        final float dy = Math.max(mCy, getHeight() - mCy);
        return (float) Math.sqrt(dx * dx + dy * dy) * 0.8f;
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
        final float maxR = maxRadius();
        // 涟漪只画在键内（父容器是 clipChildren=false，不裁的话水波会爬到邻键上）
        canvas.clipRect(0, 0, getWidth(), getHeight());

        for (int i = 0; i < mRings; i++) {
            final long ts = t - i * RING_GAP_MS;
            if (ts < 0) continue;
            final float rt = ts / (float) mDuration; // 0..1
            if (rt > 1f) continue;
            final float e = 1f - (1f - rt) * (1f - rt); // ease-out：先快后慢
            final float radius = maxR * e;
            if (radius <= 0.5f) continue;
            final float alpha = (1f - rt) * a0 / 255f; // 渐隐

            // 1) 尾迹：波峰扫过之后被推开的那片水，极淡的一层（光球同款多层同心圆）
            drawSoftDisc(canvas, radius, rgb, alpha * 0.13f);

            // 2) 波峰：多层描边叠出「中间实、两侧虚」的柔边，像真的水面隆起
            //    越往外扩散越扁越宽（水波能量散开会"摊"开），同时越来越淡
            final float coreW = dp(1.9f) * (1f + rt * 0.9f);
            drawSoftRing(canvas, radius, rgb, alpha, coreW);
        }

        // 3) 中心亮点：前 150ms，像水滴砸下那一下
        if (t < DOT_MS) {
            final float p = t / (float) DOT_MS;
            final float r = dp(6f) * (1f - p) + dp(2f);
            final int dotA = (int) ((1f - p) * 0.55f * a0);
            if (dotA > 2) {
                mFillPaint.setColor((dotA << 24) | rgb);
                canvas.drawCircle(mCx, mCy, r, mFillPaint);
            }
        }

        invalidate(); // 续帧
    }

    /**
     * 画「柔边波峰」—— 和光球一样用多层叠加，只是这里叠的是**描边**而不是实心圆。
     *
     * <p>由外到内叠 5 层同心描边：外层宽而淡（波的裙边），内层细而亮（波脊）。
     * 合起来等效于一条中间实、两侧虚的高斯型亮带，比单画一圈硬边圆环像水。
     *
     * <p>不用 {@link android.graphics.BlurMaskFilter} / {@code RadialGradient}：
     * 真机（vivo）上这两条渲染路径都不出图，多层叠加是唯一稳的办法。
     */
    private void drawSoftRing(Canvas canvas, float radius, int rgb, float alpha, float coreW) {
        // 从外到内：宽度倍率 / 亮度倍率
        final float[] wScale = {5.2f, 3.0f, 1.7f, 0.9f, 0.42f};
        final float[] aScale = {0.08f, 0.16f, 0.30f, 0.52f, 0.80f};
        for (int i = 0; i < wScale.length; i++) {
            final float w = Math.max(1f, coreW * wScale[i]);
            final int a = (int) Math.min(255f, alpha * aScale[i] * 255f);
            if (a < 2) continue;
            mRingPaint.setStrokeWidth(w);
            mRingPaint.setColor((a << 24) | rgb);
            canvas.drawCircle(mCx, mCy, Math.max(0.5f, radius), mRingPaint);
        }
    }

    /**
     * 画一个柔边圆盘：由外到内叠 {@value #FILL_STEPS} 层同心圆，alpha 逐层递增。
     *
     * <p>等同于径向渐变（外淡内浓），但走的是普通纯色填充路径 —— 真机上
     * {@link android.graphics.RadialGradient} 的 shader 画不出来，这里绕开它。
     *
     * @param peak 最内层的峰值 alpha（0..1）
     */
    private void drawSoftDisc(Canvas canvas, float radius, int rgb, float peak) {
        if (radius <= 1f || peak <= 0.004f) return;
        for (int i = 0; i < FILL_STEPS; i++) {
            final float r = radius * (1f - (float) i / FILL_STEPS * 0.88f);
            final int a = (int) (peak * 255f * (0.08f + 0.92f * (i + 1) / FILL_STEPS));
            if (a < 2) continue;
            mFillPaint.setColor((Math.min(a, 255) << 24) | rgb);
            canvas.drawCircle(mCx, mCy, r, mFillPaint);
        }
    }
}
