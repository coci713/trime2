package com.osfans.trime;

import android.animation.ValueAnimator;
import android.content.Context;
import android.graphics.Canvas;
import android.graphics.LinearGradient;
import android.graphics.Paint;
import android.graphics.RectF;
import android.graphics.Shader;
import android.os.SystemClock;
import android.view.Gravity;
import android.view.View;
import android.view.animation.LinearInterpolator;
import android.widget.FrameLayout;

/**
 * 录音中的波形指示条。
 *
 * <p>★ 2026-11-23：<b>按豆包输入法的真实实现重写</b>（不是自己发明的正弦波动画）。
 * 依据豆包 1.5.6 `classes2.dex` 里的
 * `com.bytedance.android.input.speech.view.AsrWaveView` +
 * `com.bytedance.android.input.speech.wave.AudioVisualizerOpt` 字节码：
 *
 * <pre>
 *   setAmplitude(v)          // v 由 PCM 算出：分段平均绝对值 → 取最大 → sin 曲线
 *       queue.offer(v); if (queue.size > 10) queue.poll();
 *
 *   onDraw():
 *       amp = queue.max(); queue.clear();          // 峰值保持
 *       for each bar i:
 *           height = maxHeight * amp * factor[i]   // factor 缓存在 map 里，不逐帧重算
 * </pre>
 *
 * <p>★★ 关键差别（这就是之前「震颤」的根因）：豆包的柱子<b>没有相位动画</b>，
 * 它是一组固定高低不一的轮廓，只有整体振幅随音量涨落；
 * 之前用「正弦波逐帧推进相位」，柱子错相滚动 ⇒ 视觉上就是高速抖动。
 *
 * <p>★ 2026-11-23 第三轮（用户实测反馈后）：在「固定轮廓 × 振幅」之上补三件事：
 * <ol>
 *   <li><b>静音时也有高低</b>：振幅底数不再从 0 起，而是 {@link #IDLE_AMP}（0.14），
 *       所以不说话的是一排<b>高低不一的短竖线</b>，不是完全一样高的点；</li>
 *   <li><b>横向流动</b>：轮廓整体按 {@link #SCROLL_SPEED} 逐帧<b>平移</b>
 *       （取模 + 相邻两格插值），所以像波浪在横向走，但柱子本身不会被重新摇值
 *       ⇒ 有流动感、没有抖动感。这是关键：<b>横向靠平移，不靠相位</b>。</li>
 *   <li><b>幅度加大</b>：最大高度 22dp → 34dp，轮廓对比度也拉开（0.12~1.0）。</li>
 * </ol>
 */
public final class VoiceWaveView extends View {
    /**
     * 柱子数量。
     *
     * <p>★ 2026-11-23：豆包用 45 根、铺满整行；但用户明确说「喜欢以前那个样子」，
     * 所以外观保持第一版的 <b>22 根、居中一组</b>。
     */
    private static final int BAR_COUNT = 22;
    /**
     * ★ 2026-11-22：4dp → 3dp。用户「那个波动的条稍微有点宽，调窄一点」。
     *
     * <p>只收宽度、不动间距（4dp）：胶囊变细后单根更轻盈，整排宽度也从 172dp
     * 收到 150dp，视觉上没那么「占地方」，但 22 根的总量不变、流动感还在。
     */
    private static final int BAR_WIDTH_DP = 3;
    private static final int BAR_GAP_DP = 4;
    /**
     * 最大柱高。
     *
     * <p>★ 2026-11-22：34dp → 28dp。用户「波浪的高度有点高，稍微调低一点」。
     * 那行可用高度约 46dp，34dp 时最高柱几乎顶到上下边缘，28dp 留出明显余量后
     * 起伏感还在，但整条不再「顶满」。
     */
    private static final int MAX_H_DP = 28;
    private static final int MIN_H_DP = 4;
    /**
     * 静音时的振幅底数（0..1）。
     *
     * <p>豆包不说话的是一排「高低不一的小竖线」而不是完全一样的点，就靠这个底数。
     * 0.14 ⇒ 静音时柱子高度落在 minH ~ minH + 14%·(maxH-minH) 之间，约 4~8dp。
     */
    private static final float IDLE_AMP = 0.14f;
    /**
     * 横向流动速度：每帧平移多少格。
     *
     * <p>0.045 × 60fps ≈ 2.7 格/秒，22 格一圈约 8 秒 —— 看得见在走，又不慌。
     */
    private static final float SCROLL_SPEED = 0.045f;
    /** 轮廓刷新周期：横向已经在流动了，纵向换形状可以慢一点，否则两种变化叠加会糊。 */
    private static final long PROFILE_REFRESH_MS = 900;
    /** 轮廓过渡速度（每帧向目标靠拢的比例）。 */
    private static final float PROFILE_LERP = 0.06f;

    private final Paint mPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final RectF mRect = new RectF();

    private final float[] mFactor = new float[BAR_COUNT];      // 当前轮廓
    private final float[] mFactorTo = new float[BAR_COUNT];    // 目标轮廓

    private final float mBarWidth, mBarGap, mMaxH, mMinH;
    private final java.util.Random mRnd = new java.util.Random();
    private long mLastProfileMs = 0;
    /** 横向滚动偏移（单位：格，可带小数）。 */
    private float mScroll = 0f;

    /** 目标振幅（0..1），由录音回调喂进来。 */
    private float mTarget = 0f;
    /** 平滑后的显示振幅。 */
    private float mLevel = 0f;

    private ValueAnimator mAnim;

    public VoiceWaveView(Context context) {
        super(context);
        float density = context.getResources().getDisplayMetrics().density;
        mBarWidth = BAR_WIDTH_DP * density;
        mBarGap = BAR_GAP_DP * density;
        mMaxH = MAX_H_DP * density;
        mMinH = MIN_H_DP * density;
        for (int i = 0; i < BAR_COUNT; i++) {
            mFactor[i] = mFactorTo[i] = randomFactor(i);
        }
    }

    /** 覆盖在候选栏/工具栏整行上的布局参数（具体位置由 RootInputView 按屏幕矩形现算）。 */
    public static FrameLayout.LayoutParams overlayParams() {
        return new FrameLayout.LayoutParams(0, 0, Gravity.TOP | Gravity.LEFT);
    }

    /**
     * 第 i 根柱子的轮廓系数（0.12..1）。
     *
     * <p>★ 2026-11-23：对比度从 0.25~1.0 拉到 <b>0.12~1.0</b> —— 用户反馈「说话时咱们的
     * 看着太平直」，就是相邻柱子高矮差别不够。中心偏置也从 0.72 收到 0.80，
     * 让两端也有高柱，整体更像真实波形而不是一个鼓包。
     */
    private float randomFactor(int i) {
        float centerBias = 0.80f + 0.20f * (float) Math.sin(Math.PI * i / (BAR_COUNT - 1));
        return (0.12f + 0.88f * mRnd.nextFloat()) * centerBias;
    }

    @Override
    protected void onMeasure(int widthMeasureSpec, int heightMeasureSpec) {
        int prefW = Math.round(BAR_COUNT * mBarWidth + (BAR_COUNT - 1) * mBarGap);
        int prefH = Math.round(mMaxH);
        // 外部（RootInputView）会用「候选栏整行」的精确宽高来摆放波形，
        // 这样整行都能点（点哪儿都算点波浪）。
        setMeasuredDimension(
                resolveSize(prefW, widthMeasureSpec),
                resolveSize(prefH, heightMeasureSpec));
    }

    /** 取轮廓在浮点位置 pos 处的值（pos 可带小数，相邻两格线性插值）。 */
    private float factorAt(float pos) {
        int n = BAR_COUNT;
        float p = pos % n;
        if (p < 0) p += n;
        int i0 = (int) p;
        int i1 = (i0 + 1) % n;
        float t = p - i0;
        return mFactor[i0] * (1f - t) + mFactor[i1] * t;
    }

    @Override
    protected void onDraw(Canvas canvas) {
        super.onDraw(canvas);
        int w = getWidth();
        int h = getHeight();
        if (w <= 0 || h <= 0) return;

        // 胶囊组整体居中（保持第一版外观），不铺满整行
        float groupW = BAR_COUNT * mBarWidth + (BAR_COUNT - 1) * mBarGap;
        float offsetX = (w - groupW) / 2f;
        float maxH = Math.min(mMaxH, h - 2f);
        float minH = Math.min(mMinH, maxH);
        float cy = h / 2f;

        // ★ 振幅底数 IDLE_AMP：静音时不是一条完全一样的点，而是一排高低不一的小竖线
        float amp = IDLE_AMP + (1f - IDLE_AMP) * mLevel;

        for (int i = 0; i < BAR_COUNT; i++) {
            // ★ 横向流动：取轮廓在 (i + mScroll) 处的值 ⇒ 整条轮廓在往一个方向平移。
            //   注意这里<b>没有 sin(phase)</b>：柱子本身不会被重新摇值，
            //   所以是「流动」而不是「抖动」。
            float f = factorAt(i + mScroll);
            float bh = minH + (maxH - minH) * amp * f;
            if (bh < minH) bh = minH;
            if (bh > maxH) bh = maxH;
            float left = offsetX + i * (mBarWidth + mBarGap);
            mRect.set(left, cy - bh / 2f, left + mBarWidth, cy + bh / 2f);
            canvas.drawRoundRect(mRect, mBarWidth / 2f, mBarWidth / 2f, mPaint);
        }
    }

    /** 设置音量等级（0..1）。只记目标值，平滑在动画帧里做。 */
    public void setLevel(float level) {
        mTarget = Math.max(0f, Math.min(1f, level));
    }

    @Override
    protected void onAttachedToWindow() {
        super.onAttachedToWindow();
        start();
    }

    @Override
    protected void onDetachedFromWindow() {
        super.onDetachedFromWindow();
        stop();
    }

    /** 每场录音都从「静音」起跳，别沿用上一场的高位。 */
    private void resetLevel() {
        mTarget = 0f;
        mLevel = 0f;
        mLastProfileMs = 0;
        mScroll = 0f;
        for (int i = 0; i < BAR_COUNT; i++) {
            mFactor[i] = mFactorTo[i] = randomFactor(i);
        }
    }

    /** 开始动画。★ 没有 sin(phase) —— 只有振幅平滑 + 轮廓横向平移 + 缓慢换形。 */
    public void start() {
        // 放在提前返回之前：视图复用时 anim 可能还在跑，但等级必须归零，
        // 否则点开语音键那一瞬是满幅。
        resetLevel();
        updateShader();
        if (mAnim != null && mAnim.isRunning()) return;

        mAnim = ValueAnimator.ofFloat(0f, 1f);
        mAnim.setDuration(1000);
        mAnim.setRepeatCount(ValueAnimator.INFINITE);
        mAnim.setRepeatMode(ValueAnimator.RESTART);
        mAnim.setInterpolator(new LinearInterpolator());
        mAnim.addUpdateListener(a -> {
            // 振幅平滑：起攻快、回落稍慢。豆包是峰值保持 + 立即响应，
            // 太慢会显得「不跟手」，太快又会跟着音节抽动，这两个系数是折中。
            float k = mTarget > mLevel ? 0.55f : 0.20f;
            mLevel += (mTarget - mLevel) * k;

            // ★ 横向流动：整条轮廓平移。这才是「流动」的正确做法 ——
            //   每根柱子拿到的是<b>相邻格子</b>的值，柱子本身不会被重新摇数，
            //   所以既有横向走动，又没有逐帧抖动。
            mScroll += SCROLL_SPEED;
            if (mScroll >= BAR_COUNT) mScroll -= BAR_COUNT;

            // 轮廓缓慢换一批（不是每帧重算，否则柱子会乱闪）
            long now = SystemClock.elapsedRealtime();
            if (mLastProfileMs == 0) mLastProfileMs = now;
            if (now - mLastProfileMs >= PROFILE_REFRESH_MS) {
                mLastProfileMs = now;
                for (int i = 0; i < BAR_COUNT; i++) mFactorTo[i] = randomFactor(i);
            }
            for (int i = 0; i < BAR_COUNT; i++) {
                mFactor[i] += (mFactorTo[i] - mFactor[i]) * PROFILE_LERP;
            }
            invalidate();
        });
        mAnim.start();
    }

    /**
     * 波形渐变两端色——<b>回到最早那一版的固定青→蓝</b>。
     *
     * <p>★ 2026-11-22 用户定案：「波浪的颜色你改回去吧，改成最早的那个颜色吧。」
     * 中间试过「跟随主题字色」「只借主题色相」「退到系统强调色」三种方案，
     * 用户都不满意（灰的不醒目、蓝紫的难看），所以彻底放弃跟随主题，写死这两个值。
     *
     * <p>#22D3C8 是豆包语音条的原色（青绿），#3B6BF5 收在蓝，两段线性渐变。
     */
    private static final int COLOR_FROM = 0xFF22D3C8;
    private static final int COLOR_TO = 0xFF3B6BF5;

    /**
     * 波形配色：固定的青→蓝两段渐变。
     *
     * <p>不再读主题、不再读系统强调色——用户明确要求回到最早的固定配色。
     */
    private void updateShader() {
        int w = getWidth() > 0 ? getWidth() : getResources().getDisplayMetrics().widthPixels;
        mPaint.setShader(new LinearGradient(0, 0, w, 0,
                COLOR_FROM, COLOR_TO, Shader.TileMode.CLAMP));
        com.osfans.trime.util.SpeechLog.i("wave color: fixed #" + String.format("%08X", COLOR_FROM)
                + " -> #" + String.format("%08X", COLOR_TO));
    }

    @Override
    protected void onSizeChanged(int w, int h, int oldw, int oldh) {
        super.onSizeChanged(w, h, oldw, oldh);
        updateShader();
    }

    /** 停止动画并隐藏。 */
    public void stop() {
        if (mAnim != null) {
            mAnim.cancel();
            mAnim = null;
        }
        setVisibility(GONE);
    }
}
