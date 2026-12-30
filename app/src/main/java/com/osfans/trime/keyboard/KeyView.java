/*
 * SPDX-FileCopyrightText: 2015 - 2025 Rime community
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package com.osfans.trime.keyboard;

import android.animation.Animator;
import android.animation.ValueAnimator;
import android.content.Context;
import android.content.res.ColorStateList;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.PorterDuff;
import android.graphics.PorterDuffColorFilter;
import android.graphics.PorterDuffXfermode;
import android.graphics.RadialGradient;
import android.graphics.Rect;
import android.graphics.Shader;
import android.graphics.drawable.AnimationDrawable;
import android.graphics.drawable.Animatable;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.RippleDrawable;
import android.graphics.drawable.TransitionDrawable;
import android.os.Build;
import android.os.Bundle;
import android.os.VibrationEffect;
import android.text.Spanned;
import android.text.TextUtils;
import android.util.Log;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.HapticFeedbackConstants;
import android.view.KeyEvent;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewGroup;
import android.view.ViewOutlineProvider;
import android.view.ViewParent;
import android.view.accessibility.AccessibilityNodeInfo;
import android.view.animation.Interpolator;
import android.widget.FrameLayout;
import android.widget.TextView;

import androidx.annotation.Keep;
import androidx.annotation.NonNull;
import androidx.interpolator.view.animation.FastOutSlowInInterpolator;

import com.androlua.LuaBitmapDrawable;
import com.osfans.trime.Config;
import com.osfans.trime.Event;
import com.osfans.trime.Key;
import com.osfans.trime.KeyEffects;
import com.osfans.trime.KeyboardPrefs;
import com.osfans.trime.RootInputView;
import com.osfans.trime.TrimeService;
import com.osfans.trime.candidate.ToolbarView;
import com.osfans.trime.core.Rime;
import com.osfans.trime.enums.KeyEventType;
import com.osfans.trime.theme.KeyStyle;
import com.osfans.trime.theme.Style;
import com.osfans.trime.theme.ThemeManager;

import java.util.ArrayList;
import java.util.List;
import java.util.Random;

public class KeyView extends FrameLayout implements View.OnClickListener {

    // --- 1. 静态常量 ---
    private static final Interpolator FAST_OUT_SLOW_IN = new FastOutSlowInInterpolator();

    /**
     * ★ 2026-10-22 涟漪（水波）总开关 —— 现在「mask 掉」：代码保留、不启用。
     *
     * <p>置 false 时，即使主题 {@code key.pressed.mask.ripple = true} 也一律走普通遮罩，
     * 不再创建 {@link RippleView}。想重新启用把这里改回 true 即可（无需改主题）。
     *
     * <p>为什么先关掉：涟漪在真机上观感不稳（浅色键面几乎看不见、深色键面又抢眼），
     * 而且每次按下都要跑一个自绘 View 的动画循环，键盘本身已够重，先不加进输入法。
     */
    private static final boolean MASK_RIPPLE_ENABLED = false;

    // --- 2. 成员变量 ---
    private final TrimeService mTrime;
    // ★★ 2026-10-25 本地定制：不再是 final —— 切换配色时要能原地换肤（refreshStyle）。
    //   原来颜色/字号/背景全在构造时按 ThemeManager 当前样式固化，换配色只能把整个
    //   RootInputView 拆了重建（几十个键 lua 重新解析 + 几百个 View 重造 ⇒ 明显卡一下）。
    private KeyStyle mKeyStyle;
    private KeyStyle mPressedStyle;
    /**
     * 样式来源①：{@code Key.getStyle()} 返回的样式名（null = 用默认 "key"）。
     * 与 {@link #mStyleBase} 一起记录"这个 KeyView 当初是怎么取到样式的"，
     * refreshStyle() 才能按同样的方式重新解析一遍。
     */
    private String mStyleName;
    /** 样式来源②：构造时显式传入的 KeyStyle 基线（ToolbarView / 符号面板这类）。 */
    private KeyStyle mStyleBase;
    private final Key mAsciiKey;
    private final Key mDefKey;
    private Key mKey;
    private OnClickListener mActionClickListener;
    private TextView mClick;
    private TextView mHint;
    private TextView mLongClick;
    private FrameLayout keyRoot;
    private String mClickText;
    /** 键面文字的原始 CharSequence（setTextSpan 传进来的，可能带 Span），换肤时用来重新渲染。 */
    private CharSequence mClickRawText;
    private String mRawLabel;
    private int mLabelMaxWidth;
    private TransitionDrawable transition;
    private boolean mPressed;
    private boolean mRectInvalidated;
    private boolean mSelected;
    /**
     * ★ 2026-10-28：锁定键面文字颜色。
     * <p>
     * 按下/抬起都会走 {@link #applyStateAnimation(boolean)} → {@code updateTextColor(mClick, ...)}，
     * 抬手时把文字色刷回样式默认色。工具栏语音键是**状态指示器**（空闲灰 / 录音中橙），
     * 一抬手就被刷回灰，于是「点了变橙又立刻变灰」。锁定后这里不再改它的颜色，
     * 由 ToolbarView.setVoiceState() 独家控制。
     */
    private boolean mLockTextColor;
    private TextView keyPreview;
    private KeyPreviewLayer previewLayer;
    private Animator.AnimatorListener mAnimatorListener;

    // --- ★ 2026-11-04：CyIME 式「键内炫光」（KeyGlow 同款：按下键面炸开粒子 + 渐变光晕）---
    private static final int GLOW_DURATION_MS = 500;
    private static final float GLOW_HOLD_ALPHA = 0.4f;
    private static final int GLOW_RELEASE_MS = 180;
    /** 非强调色主题（文字色近灰）用固定七彩池；强调色主题由文字色 HSV ±40° 派生 5 色相。 */
    private static final int[] GLOW_PALETTE = {
            0xFF83E8AC, 0xFFFFD58F, 0xFF9C9AEC, 0xFFB19BCC,
            0xFFEFACD2, 0xFFD9ED8B, 0xFF89E9D0};
    private ValueAnimator mGlowAnimator;
    private ValueAnimator mGlowReleaseAnimator;
    private float mGlowProgress = 1f;      // 0..1，1=动画结束
    private float mGlowHold = 0f;          // 按住保持亮度（重复键/长按）
    private int mGlowColor = 0;
    private GlowSquare[] mGlowSquares;
    private boolean mGlowActive = false;
    private final Paint mGlowPaint = new Paint();
    private final Paint mGlowHaloPaint = new Paint();
    private final Paint mGlowSquarePaint = new Paint();
    private final Path mGlowClipPath = new Path();

    /** 炫光方形粒子。 */
    private static class GlowSquare {
        float x, y, side, angle, spin;
    }

    // --- ★ 2026-11-04：CyIME 式「按键按压缩放回弹」（keyGlowScale 同款，235ms 真实按压曲线）---
    private static final int PRESS_CURVE_MS = 235;
    private ValueAnimator mPressAnim;

    //private TextView mHintUp;
    //private TextView mHintDown;
    //private TextView mHintLeft;
    //private TextView mHintRight;
    private TextView[] mHints = new TextView[8];
    private boolean _hide_key_hint;
    private final float mMinPx = ThemeManager.dp2px(12);
    // --- 新增遮罩相关变量 ---
    private View mMaskView;
    private KeyStyle mMaskStyle;
    // --- 水波涟漪（mask.ripple）---
    private RippleView mRippleView;
    private float mDownX = -1f;
    private float mDownY = -1f;
    private boolean mInKeyboard;

    // --- 3. 构造函数 ---
    public KeyView(@NonNull Context context) {
        super(context);
        mDefKey = null;
        mAsciiKey = null;
        mTrime = TrimeService.getInstance();
        mStyleName = null;
        mStyleBase = null;
        mKeyStyle = ThemeManager.getStyle().getKeyStyle("key");
        mPressedStyle = mKeyStyle.getKeyStyle("pressed", mKeyStyle);
        initView();
    }

    public KeyView(@NonNull Context context, Key v) {
        super(context);
        mTrime = TrimeService.getInstance();
        mKey = v;
        mDefKey = v;
        mAsciiKey = mKey.getAsciiKey();
        mStyleName = v.getStyle();
        mStyleBase = null;
        mKeyStyle = ThemeManager.getStyle().getKeyStyle(v.getStyle(), ThemeManager.getStyle().getKeyStyle("key"));
        mPressedStyle = mKeyStyle.getKeyStyle("pressed", mKeyStyle);
        initView();
        initKey();
    }

    public KeyView(@NonNull Context context, KeyStyle v) {
        super(context);
        mDefKey = null;
        mAsciiKey = null;
        mTrime = TrimeService.getInstance();
        mStyleName = null;
        mStyleBase = v;
        mKeyStyle = v;
        mPressedStyle = mKeyStyle.getKeyStyle("pressed", mKeyStyle);
        initView();
    }

    public KeyView(@NonNull Context context, Key v, KeyStyle s) {
        super(context);
        mTrime = TrimeService.getInstance();
        mKey = v;
        mDefKey = v;
        mAsciiKey = mKey.getAsciiKey();
        mStyleName = v.getStyle();
        mStyleBase = s;
        mKeyStyle = ThemeManager.getStyle().getKeyStyle(v.getStyle(), s);
        mPressedStyle = mKeyStyle.getKeyStyle("pressed", mKeyStyle);
        initView();
        initKey();
    }

    /** 键面文字大小（dp），直接使用样式声明，不再叠加任何全局缩放。 */
    private float keyTextSizeDp() {
        return mKeyStyle.getTextSize();
    }

    /**
     * 键帽两层 Drawable（常态 / 按下态），供 {@link TransitionDrawable} 交叉淡入。
     * 统一走主题原生的「图片键帽 + 按下态着色」逻辑。
     */
    private Drawable[] buildKeyLayers() {
        Drawable[] layers = new Drawable[2];
        layers[0] = mKeyStyle.getBackground();
        layers[1] = mPressedStyle.getBackground();
        if (layers[0] instanceof LuaBitmapDrawable && layers[1] instanceof GradientDrawable) {
            PorterDuffColorFilter cf = new PorterDuffColorFilter(
                    mPressedStyle.getBackgroundColor(), PorterDuff.Mode.MULTIPLY);
            LuaBitmapDrawable bg = (LuaBitmapDrawable) layers[0];
            bg.setColorFilter(cf);
            layers[1] = bg;
        }
        return layers;
    }

    // --- 3.5 切换配色后原地换肤 ---------------------------------------------

    /**
     * 按当前 {@link ThemeManager} 的样式重新解析本键的 KeyStyle 并重刷外观。
     *
     * <p><b>不重建 KeyView 实例、不动外部布局参数</b> —— 这样切换配色时键盘不用重跑
     * lua、不用重新 measure 整个键区，只重建每个键内部那几个 TextView。
     *
     * <p>覆盖范围：Key / Key+KeyStyle 构造的键（主键盘、数字键盘、符号面板里的条目键）
     * 全部生效。仅用 KeyStyle 直接构造的键（工具栏「中/En」这类，样式由调用方传死）
     * 重新解析后仍是同一个对象，等于不变 —— 那些按钮随 RootInputView 重建一起刷新。
     */
    public void refreshStyle() {
        long t0 = System.currentTimeMillis();
        KeyStyle ns = resolveStyle();
        long t1 = System.currentTimeMillis();
        sResolveCost += t1 - t0;
        if (ns == null || ns == mKeyStyle) return;
        mKeyStyle = ns;
        mPressedStyle = ns.getKeyStyle("pressed", ns);
        long t2 = System.currentTimeMillis();
        sPressedCost += t2 - t1;
        // 优先走快路径：只把新颜色「涂」到已有 View 上，一个 View 都不新建。
        // 只有结构变了（比如新样式新增/去掉了 preview 或 mask）才退回重建。
        // 实测重建 40 个键要 ~480ms（vivo 的 TextView 构造 + setTypeface 很贵），
        // 快路径基本只剩几次属性赋值。
        if (!applyStyleToExisting()) {
            rebuildChildren();
        }
        sRebuildCost += System.currentTimeMillis() - t2;
    }

    // 换肤耗时诊断（切一次配色后由 InputView 读取并清零）
    public static long sResolveCost = 0;
    public static long sPressedCost = 0;
    public static long sRebuildCost = 0;

    /**
     * 快路径：把当前 {@link #mKeyStyle}/{@link #mPressedStyle} 的视觉属性全部写回已有子 View。
     *
     * <p>返回 false 表示「结构对不上」（新样式要 preview / mask，而当前实例没有，或反之），
     * 此时调用方改用 {@link #rebuildChildren()} 重建 —— 宁可慢一次也不显示错。
     *
     * <p>这里刻意与 {@link #initView()} 保持相同的赋值顺序和默认值，只是不新建 View。
     */
    private boolean applyStyleToExisting() {
        if (keyRoot == null || mClick == null) return false;

        // ★ 2026-12-03：液体玻璃状态变化必须重建容器（普通 FrameLayout ↔ LiquidGlassFrameLayout）。
        //   快路径只把颜色「涂」到已有 View 上、从不换容器 —— 所以「普通样式 → 玻璃样式」切换时
        //   keyRoot 仍是普通 FrameLayout，玻璃不生效。用户反馈「首次切液态玻璃只有空格键对、
        //   切走再切回才对」：空格键因 preview/mask 条件不同走了 rebuildChildren 重建成玻璃，
        //   其它键走快路径没换容器 ⇒ 不玻璃。这里检测到玻璃状态与容器不符就返回 false 强制重建。
        final boolean needGlass = mKeyStyle.get("liquid_glass").optboolean(false);
        final boolean isGlass = keyRoot instanceof LiquidGlassFrameLayout;
        if (needGlass != isGlass) return false;

        final boolean needPreview = mKeyStyle.hasKey("preview");
        if (needPreview != (keyPreview != null)) return false;
        KeyStyle maskStyle = mPressedStyle.getKeyStyle("mask");
        final boolean needMask = maskStyle != null && maskStyle.isShow();
        if (needMask != (mMaskView != null)) return false;

        // ---- keyRoot：阴影 / 背景 / elevation / 外边距 / 内边距 ----
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            int sc = mKeyStyle.getShadowColor();
            keyRoot.setOutlineAmbientShadowColor(sc);
            keyRoot.setOutlineSpotShadowColor(sc);
        }
        transition = new TransitionDrawable(buildKeyLayers());
        keyRoot.setBackground(transition);

        int elevation = mKeyStyle.getElevation();
        keyRoot.setElevation(elevation);
        ViewGroup.LayoutParams klp = keyRoot.getLayoutParams();
        if (klp instanceof MarginLayoutParams) {
            Style margins = mKeyStyle.getStyle("margins");
            ((MarginLayoutParams) klp).setMargins(
                    margins.getSize("left", elevation / 3),
                    margins.getSize("top", elevation / 3),
                    margins.getSize("right", elevation / 3),
                    margins.getSize("bottom", elevation / 3 * 2));
            keyRoot.setLayoutParams(klp);
        }
        Style padding = mKeyStyle.getStyle("padding");
        keyRoot.setPadding(padding.getSize("left", 0), padding.getSize("top", 0),
                padding.getSize("right", 0), padding.getSize("bottom", 0));

        // ---- 主文字 ----
        mClick.setTextSize(TypedValue.COMPLEX_UNIT_DIP, keyTextSizeDp());
        mClick.setTextColor(mKeyStyle.getTextColor());
        mClick.setTypeface(mKeyStyle.getFont());
        mClick.setTranslationX(mKeyStyle.getSize("offset_x", 0));
        mClick.setTranslationY(mKeyStyle.getSize("offset_y", 0));
        ViewGroup.LayoutParams clp = mClick.getLayoutParams();
        if (clp instanceof FrameLayout.LayoutParams) {
            ((FrameLayout.LayoutParams) clp).gravity = mKeyStyle.getGravity(Gravity.CENTER);
            mClick.setLayoutParams(clp);
        }
        // 文字要重新渲染一遍：getSpan() 会把字色/字体/图片按新样式重新编码进 Span
        if (mClickText != null) {
            mClick.setText(mKeyStyle.getSpan(mClickText));
            if (mClickText != null) mClick.setSingleLine(!mClickText.contains("/n"));
        } else if (mClickRawText != null) {
            mClick.setText(mClickRawText);
        }

        // ---- 按键预览 ----
        if (keyPreview != null) {
            KeyStyle ps = mKeyStyle.getKeyStyle("preview", mKeyStyle);
            keyPreview.setBackground(ps.getBackground());
            keyPreview.setElevation(ps.getElevation());
            keyPreview.setTextSize(TypedValue.COMPLEX_UNIT_DIP, ps.getTextSize());
            keyPreview.setTextColor(ps.getTextColor());
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                int sc = ps.getShadowColor();
                if (sc != 0) {
                    keyPreview.setOutlineAmbientShadowColor(sc);
                    keyPreview.setOutlineSpotShadowColor(sc);
                }
            }
            ViewGroup.LayoutParams plp = keyPreview.getLayoutParams();
            if (plp instanceof FrameLayout.LayoutParams) {
                plp.width = ps.getWidth(ViewGroup.LayoutParams.MATCH_PARENT);
                plp.height = ps.getHeight(ViewGroup.LayoutParams.MATCH_PARENT);
                keyPreview.setLayoutParams(plp);
            }
        }

        // ---- 按下遮罩 ----
        if (mMaskView != null && maskStyle != null) {
            mMaskStyle = maskStyle;
            Drawable maskBg = maskStyle.getBackground(0);
            if (maskBg != null) mMaskView.setBackground(maskBg);
            else mMaskView.setBackgroundColor(0x33000000);
        }

        // ---- 提示符（长按符 / 上标 / 四方向滑动符）----
        applyHintStyle(mLongClick, HINT_LONG,
                mKey != null ? mKey.getLongClickLabel() : null, true);
        applyHintStyle(mHint, HINT,
                mKey != null ? mKey.getHint() : null, false);
        if (mKey != null) {
            applyHintStyle(mHints[SWIPE_UP], SWIPE_UP, mKey.getHint(SWIPE_UP), false);
            applyHintStyle(mHints[SWIPE_DOWN], SWIPE_DOWN, mKey.getHint(SWIPE_DOWN), false);
            applyHintStyle(mHints[SWIPE_LEFT], SWIPE_LEFT, mKey.getHint(SWIPE_LEFT), false);
            applyHintStyle(mHints[SWIPE_RIGHT], SWIPE_RIGHT, mKey.getHint(SWIPE_RIGHT), false);
        }

        invalidate();
        return true;
    }

    /**
     * 更新一个提示符 TextView 的样式与文字。
     *
     * @param isLongClick true = 长按符（走 long_click 样式），false = hint / 方向符
     */
    private void applyHintStyle(TextView v, int slot, String text, boolean isLongClick) {
        if (v == null) return;
        KeyStyle hs;
        if (isLongClick) {
            hs = mKeyStyle.getLongClickKeyStyle();
            mHintStyles[slot] = hs;
            v.setText(hs.getSpan(text));
        } else if (slot == HINT) {
            hs = mKeyStyle.getHintKeyStyle();
            mHintStyles[slot] = hs;
            v.setText(hs.getSpan(text));
        } else {
            KeyStyle base = mKeyStyle.getHintKeyStyle();
            String dir = slot == SWIPE_UP ? "up" : slot == SWIPE_DOWN ? "down"
                    : slot == SWIPE_LEFT ? "left" : "right";
            hs = base.hasKey(dir) ? base.getKeyStyle(dir, base) : base;
            mHintStyles[slot] = hs;
            v.setText(hs.getSpan(text));
        }
        v.setTextSize(TypedValue.COMPLEX_UNIT_DIP, hs.getTextSize(8));
        v.setTextColor(hs.getTextColor());
        v.setTypeface(hs.getFont());
        v.setTranslationX(hs.getSize("offset_x", 0));
        v.setTranslationY(hs.getSize("offset_y", 0));
    }

    /** 按构造时的来源重新取一次 KeyStyle；取不到（或来源不可解析）返回 null。 */
    private KeyStyle resolveStyle() {
        try {
            Style all = ThemeManager.getStyle();
            KeyStyle def = all.getKeyStyle("key");
            if (mStyleBase != null) {
                return mStyleName != null ? all.getKeyStyle(mStyleName, mStyleBase) : mStyleBase;
            }
            return mStyleName != null ? all.getKeyStyle(mStyleName, def) : def;
        } catch (Throwable e) {
            return null;
        }
    }

    /**
     * 重建 keyRoot 及其内部子 View（mClick / keyPreview / 遮罩 / hint / long_click）。
     *
     * <p>之所以整体重建而不是逐个 setTextColor：{@link #initView()} 里创建与赋值是混在
     * 一起的（preview、mask 是否创建取决于样式），逐个改容易漏；而这里只有 2~5 个
     * 小 View，比整块键盘重建便宜两个数量级。
     */
    private void rebuildChildren() {
        final int vis = getVisibility();
        removeAllViews();
        keyRoot = null;
        mClick = null;
        mHint = null;
        mLongClick = null;
        keyPreview = null;
        mMaskView = null;
        mRippleView = null;
        mMaskStyle = null;
        transition = null;
        // 旧 hint 已随 keyRoot 一起移除，必须清空引用，否则 initKey 会往已移除的
        // TextView 上 setText，新样式反而显示不出来。
        java.util.Arrays.fill(mHints, null);
        java.util.Arrays.fill(mHintStyles, null);
        initView();
        if (mKey != null) {
            initKey();
        } else if (mClickText != null) {
            setClickText(mClickText);
        }
        setVisibility(vis);
        invalidate();
    }

    // --- 4. 生命周期与重写方法 (Overrides) ---

    @Override
    public void playSoundEffect(int soundConstant) {
        // View.performClick() also requests a system click, independently of style feedback.
        if (!Config.isSoundDisabled()) super.playSoundEffect(soundConstant);
    }

    @Override
    public void onClick(View v) {
        if (mLongClicked) {
            mLongClicked = false;
            return;
        }
        // Custom consumers (for example the handwriting panel) still need to
        // receive repeatable key callbacks, which invoke this method directly.
        if (mActionClickListener != null) {
            mActionClickListener.onClick(this);
            return;
        }
        if (mKey != null) {
            if (mKey.isShift()) {
                if (ModifierState.isShiftLock()) {
                    ModifierState.setShiftLock(false);
                    mTrime.setShifted(false);
                    //if(mKeyStyle.isVibrationEnabled()) {
                    //    performHapticFeedback(
                    //            HapticFeedbackConstants.KEYBOARD_TAP,
                    //            HapticFeedbackConstants.FLAG_IGNORE_GLOBAL_SETTING
                    //    );
                    //}
                } else {
                    // ★ 2026-10-15：hook_shift_lock（默认 **true** = 允许双击 Shift 锁定大写，
                    //   与中文2 既有行为一致；关掉后禁用它）。注意主判定仍是主题键的
                    //   shift_lock=="double"（同文 KeyView.kt:243 同款语义）。
                    if (mKey.getClick().getShiftLock().equals("double") && KeyboardPrefs.hookShiftLock()) {
                        if (ModifierState.isShifted()) {
                            ModifierState.setShiftLock(true);
                        } else {
                            mTrime.setShifted(true);
                        }
                    } else {
                        boolean shifted = !ModifierState.isShifted();
                        if (mKey.isShiftLock())
                            ModifierState.setShiftLock(shifted);
                        mTrime.setShifted(shifted);
                    }
                }
                setSelected(ModifierState.isShifted());
                updateTextColor(mClick, ModifierState.isShiftLock(), mKeyStyle);
            } else {
                // ★★ 2026-10-15：同文 hook_shift_space / hook_shift_num / hook_shift_symbol。
                //   开关开启时，这些类别的按键在 Shift（含锁定）状态下「忽略 Shift 直接发无修饰事件」。
                //   中文2 的 shift 是 Event 发送时读取 ModifierState 的 ⇒ 发送前临时清掉即可；
                //   锁定状态保留（只是这一次点击忽略它）。
                int code = mKey.getEvent().getCode();
                boolean hook =
                        (KeyboardPrefs.hookShiftSpace() && code == KeyEvent.KEYCODE_SPACE) ||
                        (KeyboardPrefs.hookShiftNum()
                                && code >= KeyEvent.KEYCODE_0 && code <= KeyEvent.KEYCODE_9) ||
                        (KeyboardPrefs.hookShiftSymbol()
                                && (code >= KeyEvent.KEYCODE_GRAVE && code <= KeyEvent.KEYCODE_SLASH
                                        || code == KeyEvent.KEYCODE_COMMA
                                        || code == KeyEvent.KEYCODE_PERIOD));
                // hook_shift_arrow（默认 true）：点方向键保持 Shift 锁定；关掉=点方向键解除锁定
                boolean arrow = code == KeyEvent.KEYCODE_DPAD_LEFT || code == KeyEvent.KEYCODE_DPAD_RIGHT
                        || code == KeyEvent.KEYCODE_DPAD_UP || code == KeyEvent.KEYCODE_DPAD_DOWN;
                if (!KeyboardPrefs.hookShiftArrow() && arrow) {
                    ModifierState.setShiftLock(false);
                }
                if (hook) {
                    boolean lock = ModifierState.isShiftLock();
                    ModifierState.setShiftLock(false);
                    ModifierState.setShifted(false);
                    mTrime.onEvent(mKey.getEvent());
                    ModifierState.setShiftLock(lock);
                } else {
                    mTrime.onEvent(mKey.getEvent());
                    if (ModifierState.isShifted() && !ModifierState.isShiftLock())
                        mTrime.setShifted(false);
                }
            }
            return;
        }
        if (TextUtils.isEmpty(mClickText)) return;
        mTrime.onEvent(new Event(mClickText));
    }

    //@Override
    //public void setBackgroundColor(int color) {
    //    //super.setBackgroundColor(color);
    //    keyRoot.setBackground(createButtonBackground(color, 24f));
    //}

    public void setBackgroundColor(int color, float radius) {
        //super.setBackgroundColor(color);
        keyRoot.setBackground(createButtonBackground(color, radius));
    }
    // --- 4. 生命周期管理 (重点优化部分) ---

    @Override
    public void setPressed(boolean pressed) {
        boolean changed = mPressed != pressed;
        mPressed = pressed;
        super.setPressed(pressed);
        showMask(pressed);
        if (keyRoot instanceof LiquidGlassFrameLayout)
            ((LiquidGlassFrameLayout) keyRoot).setGlassPressed(pressed);

        if (changed) {
            if (direction == SWIPE_NONE)
                showPreview(pressed, mClick.getText(), mRawLabel);
        }


        if (mKey != null && changed) {
            if (pressed) {
                updateClickListener();
                if (mKey.getLongClick() != null || mKey.hasPopup() || mKey.getEvent().isRepeatable() || (mKey.isShift())) {
                    postDelayed(mLongClickRunnable, mKeyStyle.getLongClickTime());
                }
            } else {
                removeCallbacks(mLongClickRunnable);
                removeCallbacks(mRepeatableRunnable);
            }
        }
        if (mSelected && !pressed) {
            mPressed = true;
            // ★ 2026-12-04：粘滞键（Shift 等）回弹时也把「键内炫光」底色调淡出，
            //   否则炫光停在 0.4 alpha 不消失，键面颜色回不到原来的状态（用户反馈）。
            //   保持 mPressed=true 是为了让选中态（Shift 已锁定）继续显示按压外观。
            if (changed) stopGlow();
            return;
        }
        // 触发重构后的轻量级动画
        if (changed) {
            if (pressed) startGlow();
            else stopGlow();
            applyStateAnimation(pressed);
        }
    }

    /**
     * ★ 2026-11-05：供 Lua 自定义触摸接管（如「空格滑光标」）驱动按下视觉。
     *
     * <p>与 {@link #setPressed(boolean)} 的唯一区别：<b>不 post 长按定时器</b>
     * （{@code mLongClickRunnable}）也不管 repeatable —— 这类键的触摸已被 Lua 完全
     * 接管，长按由 Lua 自己发（按住空格 400ms 发 Mode_switch）。若这里再 post 原生
     * 长按，会与 Lua 重复发 Mode_switch（连发两次=切换两次，等于没切）。
     *
     * <p>视觉部分（按下态背景过渡 / 按键动效 / 键内炫光 / 遮罩 / 文字与阴影色）
     * 与原生 {@link #setPressed(boolean)} 完全一致，因此被 Lua 接管的空格键按下
     * 也有颜色变化（key.pressed 高亮键帽）。
     *
     * <p>调用点：Q40 / 小鹤 / 落日余晖 主题 keyboards/*.lua 的 space.setOnTouchListener，
     * 用 {@code v.setPressedVisual(true/false)} 替代原来的 {@code v.setAlpha(0.7/1.0)}。
     */
    public void setPressedVisual(boolean pressed) {
        boolean changed = mPressed != pressed;
        mPressed = pressed;
        super.setPressed(pressed);
        showMask(pressed);
        if (changed) {
            if (pressed) startGlow();
            else stopGlow();
            applyStateAnimation(pressed);
        }
    }

    private void showMask(boolean pressed) {
        if (!mInKeyboard)
            return;
        // ====== 2. 新增：遮罩特效动画处理 ======
        if (mMaskView == null)
            return;
        // 1. 计算/获取 Z 轴提升值
        // 如果 PressedStyle 没有设置 translationZ，按下时默认给予一个较大的 Z 轴偏移量（例如 20dp 对应的 px）
        float pressedZ = mPressedStyle.getTranslationZ();
        if (pressedZ == 0 && pressed) {
            pressedZ = ThemeManager.dp2px(32); // 提升 Z 轴，确保覆盖周围按键
        }
        mMaskView.animate().cancel(); // 取消正在进行的遮罩动画

        if (pressed) {
            // 2. 将此 KeyView 自身在父容器中的 Z 轴提升（防止自身及子 View/遮罩被后刷新的 View 遮挡）
            float z = mMaskStyle.getTranslationZ();
            // Keep the key and its popup preview above neighboring keys. The
            // mask's Z value is relative to the key contents; applying a
            // negative value to this outer view also lowers keyPreview, which
            // makes the preview render behind neighboring keys.
            setTranslationZ(pressedZ + Math.max(0f, z));
            mMaskView.setTranslationZ(z);
            mMaskView.setVisibility(VISIBLE);
            // 按下特效：透明度淡入，配合微小的缩放效果
            mMaskView.setAlpha(0f);
            mMaskView.setScaleX(1f);
            mMaskView.setScaleY(1f);
            mMaskView.setTranslationX(mMaskStyle.getTranslationX());
            mMaskView.setTranslationY(mMaskStyle.getTranslationY());

            mMaskView.animate()
                    .alpha(1.0f)
                    .scaleX(mMaskStyle.getScaleX())
                    .scaleY(mMaskStyle.getScaleY())
                    .setDuration(mMaskStyle.getAnimationDuration("press_animation_duration",
                            mKeyStyle.getAnimationDuration("press_animation_duration", 100)))
                    .setInterpolator(FAST_OUT_SLOW_IN)
                    .start();
            // GIF playback restarts for every press; static masks keep their existing behavior.
            Drawable bg = mMaskView.getBackground();
            if (mRippleView != null) {
                // 水波涟漪：从触点炸开（无触摸事件时退回按键中心）
                float rcx = mDownX >= 0 ? mDownX : getWidth() / 2f;
                float rcy = mDownY >= 0 ? mDownY : getHeight() / 2f;
                mRippleView.start(rcx, rcy,
                        mMaskStyle.getRippleColor(0x40FFFFFF),
                        mMaskStyle.getRippleDuration(600),
                        mMaskStyle.getRippleRings(2));
            } else if (bg instanceof AnimationDrawable) {
                ((AnimationDrawable) bg).start();
            } else if (bg instanceof com.androlua.LuaBitmapDrawable) {
                // GIF/视频遮罩：每次按下都从第一帧重播（按下即"炸开"，不跟全局时钟跳相位）
                ((com.androlua.LuaBitmapDrawable) bg).restartAnimation();
            } else if (bg instanceof Animatable) {
                ((Animatable) bg).start();
            }
        } else {
            // 抬起特效：淡出并隐藏
            mMaskView.animate()
                    .alpha(0f)
                    .setDuration(mMaskStyle.getAnimationDuration("release_animation_duration",
                            mKeyStyle.getAnimationDuration("release_animation_duration", 150)))
                    .withEndAction(new Runnable() {
                        @Override
                        public void run() {
                            setTranslationZ(0);
                            mMaskView.setVisibility(GONE);
                            // 停止帧动画
                            Drawable bg = mMaskView.getBackground();
                            if (bg instanceof Animatable) {
                                ((Animatable) bg).stop();
                            }
                        }
                    })
                    .start();
        }
    }

    @Override
    public void setSelected(boolean selected) {
        mSelected = selected;
        mPressed = selected;
        super.setSelected(selected);
        // 外层 KeyView 的选中状态需要显式同步到玻璃绘制层。
        if (keyRoot instanceof LiquidGlassFrameLayout
                && mKeyStyle.get("glass_highlight_only").optboolean(false)) {
            keyRoot.setSelected(selected);
        }
        applyStateAnimation(selected);
        if (!selected && transition != null)
            transition.resetTransition();
    }

    // --- ★ 2026-11-04：CyIME 式「键内炫光」实现 ---

    private void startGlow() {
        // ★ 2026-11-05：toolbar 按钮（parent 是 ToolbarView，mInKeyboard=false）不做键内炫光
        if (!mInKeyboard) return;
        // ★ 2026-11-04：全局「键内炫光」开关是总闸，样式 key.pressed.glow 是第二道闸。
        if (!com.osfans.trime.KeyEffects.isGlowEnabled(getContext())) return;
        if (!mPressedStyle.isGlowEnabled()) return;
        if (mGlowAnimator != null) mGlowAnimator.cancel();
        if (mGlowReleaseAnimator != null) { mGlowReleaseAnimator.cancel(); mGlowReleaseAnimator = null; }
        int[] cols = themedGlowPalette(mKeyStyle.getTextColor());
        if (cols == null) cols = GLOW_PALETTE;
        mGlowColor = cols[new Random().nextInt(cols.length)];
        mGlowSquares = new GlowSquare[4];
        Random r = new Random();
        for (int i = 0; i < 4; i++) {
            GlowSquare s = new GlowSquare();
            s.x = 0.2f + (i % 2) * 0.6f + (r.nextFloat() - 0.5f) * 0.25f;
            s.y = 0.15f + (i / 2) * 0.7f + (r.nextFloat() - 0.5f) * 0.25f;
            s.side = 0.85f + r.nextFloat() * 0.50f;
            s.angle = r.nextFloat() * 60f - 30f;
            s.spin = r.nextFloat() * 100f - 50f;
            mGlowSquares[i] = s;
        }
        mGlowHold = GLOW_HOLD_ALPHA;
        mGlowProgress = 0f;
        mGlowActive = true;
        mGlowAnimator = ValueAnimator.ofFloat(0f, 1f);
        mGlowAnimator.setDuration(GLOW_DURATION_MS);
        mGlowAnimator.addUpdateListener(a -> {
            mGlowProgress = (float) a.getAnimatedValue();
            keyRoot.invalidate();
        });
        mGlowAnimator.start();
        keyRoot.invalidate();
    }

    private void stopGlow() {
        // 粒子动画自然衰减；只把「按住保持」的底色淡出（180ms），与 CyIME 一致。
        if (!mGlowActive) return;
        if (mGlowReleaseAnimator != null) mGlowReleaseAnimator.cancel();
        float from = mGlowHold;
        mGlowReleaseAnimator = ValueAnimator.ofFloat(from, 0f);
        mGlowReleaseAnimator.setDuration(GLOW_RELEASE_MS);
        mGlowReleaseAnimator.addUpdateListener(a -> {
            mGlowHold = (float) a.getAnimatedValue();
            keyRoot.invalidate();
        });
        mGlowReleaseAnimator.addListener(new Animator.AnimatorListener() {
            @Override public void onAnimationStart(Animator a) {}
            @Override public void onAnimationEnd(Animator a) {
                if (mGlowProgress >= 1f) mGlowActive = false;
                keyRoot.invalidate();
            }
            @Override public void onAnimationCancel(Animator a) {}
            @Override public void onAnimationRepeat(Animator a) {}
        });
        mGlowReleaseAnimator.start();
    }

    /** 画键面炫光：底色泛光 + 径向渐变光晕 + 4 个旋转方形粒子（全部裁剪进键帽圆角内、文字之下）。 */
    private void drawGlow(Canvas canvas) {
        if (!mGlowActive || mGlowSquares == null) return;
        float t = mGlowProgress;
        float w = keyRoot.getWidth();
        float h = keyRoot.getHeight();
        if (w <= 0 || h <= 0) return;
        float fade = glowRemaining(t);
        float hold = mGlowHold;
        if (t >= 1f && hold <= 0f) { mGlowActive = false; return; }

        // ★ 2026-11-04：裁剪到键帽圆角内（用户反馈炫光「在外面」——之前画满整个矩形，溢到圆角外）。
        //   圆角按主题 corner_radius，未配时退回键高 12%。
        int corner = mPressedStyle.getCornerRadius();
        float radius = corner > 0 ? corner : h * 0.12f;
        canvas.save();
        mGlowClipPath.reset();
        mGlowClipPath.addRoundRect(0f, 0f, w, h, radius, radius, Path.Direction.CW);
        canvas.clipPath(mGlowClipPath);

        // 1. 底色泛光（整个键面被炫光色罩一层，随时间衰减；按住时保持）
        mGlowPaint.setColor(mGlowColor);
        float baseAlpha = (t < 1f) ? Math.max(fade * 0.75f, hold) : hold;
        if (baseAlpha > 0f) {
            mGlowPaint.setAlpha((int) (baseAlpha * 255));
            canvas.drawRect(0, 0, w, h, mGlowPaint);
        }
        // 2. 径向渐变光晕（Screen 混合，中心 25% 亮 → 透明）
        if (t < 1f) {
            mGlowHaloPaint.setShader(haloShader(w, h));
            mGlowHaloPaint.setXfermode(XFER_SCREEN);
            mGlowHaloPaint.setAlpha((int) (fade * 255));
            canvas.drawRect(0, 0, w, h, mGlowHaloPaint);
        }
        // 3. 4 个方形粒子（自旋 + 向外扩散 + 缩小，3 层羽化保持直角）
        if (t < 1f) {
            float travel = glowTravel(t);
            mGlowSquarePaint.setColor(mGlowColor);
            mGlowSquarePaint.setXfermode(XFER_SCREEN);
            float minDim = Math.min(w, h);
            for (GlowSquare s : mGlowSquares) {
                float side = minDim * s.side * glowSquareSize(t);
                float px = w * s.x;
                float py = h * (s.y - travel * 0.06f);
                canvas.save();
                canvas.rotate(s.angle + s.spin * travel, px, py);
                for (int layer = 2; layer >= 0; layer--) {
                    float edge = side * layer * 0.015f;
                    float ext = side + edge * 2f;
                    mGlowSquarePaint.setAlpha((int) (fade * (layer == 0 ? 0.22f : 0.035f) * 255));
                    float corner2 = side * 0.09f + edge;
                    canvas.drawRoundRect(px - ext / 2f, py - ext / 2f,
                            px + ext / 2f, py + ext / 2f, corner2, corner2, mGlowSquarePaint);
                }
                canvas.restore();
            }
        }
        canvas.restore();
    }

    /**
     * ★ 2026-11-09：Screen 混合模式复用同一个 Xfermode 实例。
     * 原代码在 drawGlow 里每帧 {@code new PorterDuffXfermode(SCREEN)} × 2 —— 按住键时
     * 60fps 持续分配，叠加 RadialGradient 会造成明显的 GC 抖动/掉帧。Xfermode 是不可变对象，
     * 全程共用一个就够了。
     */
    private static final PorterDuffXfermode XFER_SCREEN =
            new PorterDuffXfermode(PorterDuff.Mode.SCREEN);

    // 径向渐变缓存：动画期间键宽高与炫光色都不变，没必要每帧重建（RadialGradient 构造较重）
    private RadialGradient mHaloShader;
    private float mHaloW, mHaloH;
    private int mHaloColor;

    private RadialGradient haloShader(float w, float h) {
        if (mHaloShader != null && mHaloW == w && mHaloH == h && mHaloColor == mGlowColor) {
            return mHaloShader;
        }
        mHaloW = w;
        mHaloH = h;
        mHaloColor = mGlowColor;
        mHaloShader = new RadialGradient(w * 0.5f, h * 0.55f, Math.max(w, h) * 0.8f,
                new int[]{ (mGlowColor & 0x00FFFFFF) | 0x40000000, 0x00000000 },
                new float[]{ 0f, 1f }, Shader.TileMode.CLAMP);
        return mHaloShader;
    }

    /** 光色：强调色两侧 ±40° 的五个色相（同 CyIME themedGlowPalette）；强调色近灰返回 null 用七彩池。 */
    private static int[] themedGlowPalette(int accent) {
        if (accent == 0) return null;
        float[] hsv = new float[3];
        android.graphics.Color.colorToHSV(accent, hsv);
        if (hsv[1] < .15f) return null;
        float saturation = Math.max(.35f, Math.min(.55f, hsv[1]));
        int[] out = new int[5];
        float[] shifts = {0f, -20f, 20f, -40f, 40f};
        for (int i = 0; i < 5; i++) {
            out[i] = android.graphics.Color.HSVToColor(new float[]{
                    (hsv[0] + shifts[i] + 360f) % 360f, saturation, .96f});
        }
        return out;
    }

    private static float glowRemaining(float t) {
        float r = 1f - Math.max(0f, Math.min(1f, t));
        return r * r * (3f - 2f * r);
    }

    private static float glowSquareSize(float t) {
        return 0.3f + 0.7f * (1f - Math.max(0f, Math.min(1f, t)));
    }

    private static float glowTravel(float t) {
        float r = 1f - Math.max(0f, Math.min(1f, t));
        return 1f - r * r * r * r;
    }

    // --- ★ 2026-11-04：CyIME 式「按键按压缩放回弹」——235ms 真实按压曲线（15 采样点 Hermite）---

    private static final float[] PRESS_CAP_TIMES = {
            0f, 17f, 33f, 50f, 67f, 83f, 100f, 117f, 133f, 150f, 167f, 183f, 200f, 217f, 235f};
    private static final float[] PRESS_CAP_SCALES = {
            1f, .952f, .852f, .752f, .686f, .667f, .743f, .867f, .967f, 1.029f, 1.052f, 1.052f, 1.033f, 1.014f, 1f};

    private void startPressCurve() {
        if (mPressAnim != null) mPressAnim.cancel();
        mPressAnim = ValueAnimator.ofFloat(0f, 1f);
        mPressAnim.setDuration(PRESS_CURVE_MS);
        mPressAnim.addUpdateListener(a -> {
            float scale = pressCurveScale((float) a.getAnimatedValue());
            keyRoot.setScaleX(scale);
            keyRoot.setScaleY(scale);
        });
        mPressAnim.start();
    }

    /** 0..1 进度 → 按压缩放值（Cubic Hermite 插值，同 CyIME keyGlowScale）。 */
    private static float pressCurveScale(float t) {
        float ms = Math.max(0f, Math.min(1f, t)) * PRESS_CURVE_MS;
        if (ms >= PRESS_CAP_TIMES[PRESS_CAP_TIMES.length - 1]) return 1f;
        int i = 0;
        while (i < PRESS_CAP_TIMES.length - 2 && ms >= PRESS_CAP_TIMES[i + 1]) i++;
        float span = PRESS_CAP_TIMES[i + 1] - PRESS_CAP_TIMES[i];
        float x = (ms - PRESS_CAP_TIMES[i]) / span;
        float x2 = x * x, x3 = x2 * x;
        return (2f * x3 - 3f * x2 + 1f) * PRESS_CAP_SCALES[i]
                + (x3 - 2f * x2 + x) * span * pressCurveSlope(i)
                + (-2f * x3 + 3f * x2) * PRESS_CAP_SCALES[i + 1]
                + (x3 - x2) * span * pressCurveSlope(i + 1);
    }

    /** Hermite 切线斜率（中心差分；边界为 0）。 */
    private static float pressCurveSlope(int j) {
        if (j <= 0 || j >= PRESS_CAP_TIMES.length - 1) return 0f;
        return (PRESS_CAP_SCALES[j + 1] - PRESS_CAP_SCALES[j - 1])
                / (PRESS_CAP_TIMES[j + 1] - PRESS_CAP_TIMES[j - 1]);
    }

    private void applyStateAnimation(boolean isPressed) {
        int duration = mKeyStyle.getAnimationDuration(
                isPressed ? "press_animation_duration" : "release_animation_duration", 50);

        // ★ 2026-11-05：toolbar 按钮（mInKeyboard=false）只保留背景过渡/文字色反馈，不做缩放动效
        if (mInKeyboard) {
            // ★ 2026-11-04：主题没配 scale_x/scale_y 且允许动效时，按 CyIME 的 235ms 真实按压曲线
            //   （压下→过冲回弹），否则走原有主题配置逻辑（2026-10-22 撤销默认动效后的行为）。
            boolean usePressCurve = isPressed
                    && com.osfans.trime.KeyEffects.isPressAnimEnabled(getContext())
                    && mPressedStyle.isPressAnimEnabled()
                    && !mPressedStyle.hasScale();

            if (usePressCurve) {
                startPressCurve();
            } else {
                // 1. 缩放与位移动画 (ViewPropertyAnimator 自动管理)
                float scaleX = isPressed ? mPressedStyle.getScaleX() : 1.0f;
                float scaleY = isPressed ? mPressedStyle.getScaleY() : 1.0f;
                float translationZ = isPressed ? mPressedStyle.getTranslationZ() : 0;
                float translationY = isPressed ? mPressedStyle.getTranslationY() : 0;
                float translationX = isPressed ? mPressedStyle.getTranslationX() : 0;

                // ★ 2026-10-22 撤销动效：不再补默认缩放/过冲回弹，完全按主题 key.pressed 的
                //   scaleX/scaleY/translation 走（主题没配 = 不动），回到「只有遮罩/底色变化」的干净手感。
                keyRoot.animate()
                        .scaleX(scaleX)
                        .scaleY(scaleY)
                        .translationZ(translationZ)
                        .translationY(translationY)
                        .translationX(translationX)
                        .setDuration(duration)
                        .setInterpolator(FAST_OUT_SLOW_IN)
                        .start();
            }
        }


        // 2. 背景过渡动画
        if (transition != null) {
            if (isPressed) {
                transition.startTransition(duration);
            } else {
                transition.reverseTransition(duration);
            }
        } else {
            Drawable bg = keyRoot.getBackground();
            if (bg instanceof GradientDrawable) {
                int dColor = isPressed ? mPressedStyle.getBackgroundColor(0xffaaaaaa)
                        : mKeyStyle.getBackgroundColor();
                ((GradientDrawable) bg).setColor(dColor);
            }
        }
        if (!mLockTextColor) updateTextColor(mClick, isPressed, mKeyStyle);
        for (int i = 0; i < mHints.length; i++) {
            TextView hint = mHints[i];
            if (hint == null)
                continue;
            updateTextColor(hint, isPressed, mHintStyles[i]);
        }

        /*KeyStyle mHintKeyStyle = mKeyStyle.getHintKeyStyle();
        if (mHint != null)
            updateTextColor(mHint, isPressed, mHintKeyStyle);
        if (mLongClick != null)
            updateTextColor(mLongClick, isPressed, mKeyStyle.getLongClickKeyStyle());
        if (mHintUp != null)
            updateTextColor(mHintUp, isPressed, mHintKeyStyle.getKeyStyle("up"));
        if (mHintDown != null)
            updateTextColor(mHintDown, isPressed, mHintKeyStyle.getKeyStyle("down"));
        if (mHintLeft != null)
            updateTextColor(mHintLeft, isPressed, mHintKeyStyle.getKeyStyle("left"));
        if (mHintRight != null)
            updateTextColor(mHintRight, isPressed, mHintKeyStyle.getKeyStyle("right"));*/
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            int dShadowColor = mKeyStyle.getShadowColor();
            if (dShadowColor != 0) {
                if (isPressed) {
                    int pShadowColor = mPressedStyle.getShadowColor();
                    if (pShadowColor != 0) {
                        keyRoot.setOutlineAmbientShadowColor(pShadowColor);
                        keyRoot.setOutlineSpotShadowColor(pShadowColor);
                    }
                } else {
                    keyRoot.setOutlineAmbientShadowColor(dShadowColor);
                    keyRoot.setOutlineSpotShadowColor(dShadowColor);
                }
            }
        }
    }

    private void showPreview(boolean isPressed, CharSequence text) {
        showPreview(isPressed, text, text);
    }

    private void showPreview(boolean isPressed, CharSequence text, CharSequence rawLabel) {
        if (!mInKeyboard)
            return;
        if (mKey == null)
            return;
        if (!isPressed) {
            hidePreview();
            return;
        }
        ensurePreview();
        if (keyPreview == null) return;
        KeyStyle previewStyle = mKeyStyle.getKeyStyle("preview", mKeyStyle);
        if (text != null) {
            if (previewStyle.get("show_raw_label").optboolean(false)) {
                // Strip image spans and bypass icon lookup only for the preview.
                keyPreview.setText((rawLabel != null ? rawLabel : text).toString());
            } else {
                keyPreview.setText(text instanceof Spanned ? text : previewStyle.getSpan(text.toString()));
            }
        } else {
            hidePreview();
            return;
        }
        KeyPreviewLayer layer = KeyPreviewLayer.find(this);
        if (previewLayer != layer && previewLayer != null) previewLayer.remove(this);
        previewLayer = layer;
        if (layer != null) {
            layer.show(this, keyPreview, previewStyle.getWidth(ViewGroup.LayoutParams.MATCH_PARENT),
                    previewStyle.getHeight(ViewGroup.LayoutParams.MATCH_PARENT));
        } else if (keyPreview.getParent() == null) {
            // Standalone/custom keyboard previews can still use their local parent.
            addView(keyPreview, new LayoutParams(previewStyle.getWidth(ViewGroup.LayoutParams.MATCH_PARENT),
                    previewStyle.getHeight(ViewGroup.LayoutParams.MATCH_PARENT), Gravity.CENTER));
        }
        /*if (mAnimatorListener == null) {
            mAnimatorListener = new Animator.AnimatorListener() {
                @Override
                public void onAnimationStart(@NonNull Animator animation) {
                    if (isPressed)
                        keyPreview.setVisibility(VISIBLE);
                }

                @Override
                public void onAnimationEnd(@NonNull Animator animation) {
                    if (!isPressed)
                        keyPreview.setVisibility(GONE);
                }

                @Override
                public void onAnimationCancel(@NonNull Animator animation) {
                    keyPreview.setVisibility(GONE);
                }

                @Override
                public void onAnimationRepeat(@NonNull Animator animation) {

                }
            };
        }*/
        if (isPressed) {
            keyPreview.setAlpha(0);
            keyPreview.setScaleX(0.5f);
            keyPreview.setScaleY(0.5f);
            keyPreview.setTranslationY(0);
            keyPreview.setTranslationZ(1);
            keyPreview.setVisibility(VISIBLE);
        }
        keyPreview.animate()
                .scaleX(previewStyle.getScaleX())
                .scaleY(previewStyle.getScaleY())
                .translationZ(1)
                .translationY(-previewStyle.getHeight(getHeight()) * previewStyle.getScaleY() * 1.01f)
                .translationX(0)
                .setDuration(previewStyle.getAnimationDuration("animation_duration", 100))
                .alpha(1.f)
                .setInterpolator(FAST_OUT_SLOW_IN)
                //.setListener(mAnimatorListener)
                .start();
    }

    private void hidePreview() {
        if (keyPreview == null) return;
        keyPreview.animate().cancel(); keyPreview.setVisibility(INVISIBLE);
        if (previewLayer != null) previewLayer.hide(this, keyPreview);
    }

    private void updateTextColor(TextView view, boolean isPressed, KeyStyle style) {
        if (view == null)
            return;
        view.setTextColor(isPressed ? style.getPressedStyle().getTextColor() : style.getTextColor());
    }

    @Override
    protected void onAttachedToWindow() {
        super.onAttachedToWindow();
        invalidateKey();
        // 确保 View 重新进入窗口时状态正确
        if (keyRoot != null) {
            keyRoot.setScaleX(1.0f);
            keyRoot.setScaleY(1.0f);
            keyRoot.setTranslationZ(0);
            keyRoot.setTranslationY(0);
            keyRoot.setTranslationX(0);
        }
        if (mSelected) {
            mPressed = false;
            setPressed(true);
        }
        hidePreview();
        if (mInKeyboard)
            return;
        ViewParent parent = getParent();
        while (parent instanceof View) {
            if (parent instanceof KeyboardView) {
                mInKeyboard = true;
                break;
            }
            parent = ((View) parent).getParent();
        }
    }


    @Override
    protected void onDetachedFromWindow() {
        // ★ 2026-10-16：本键被移除（主题/方案切换会重建工具栏）时，别把静态的弹窗引用留成脏数据
        if (sPopupOwner == this) dismissActivePopup();
        // ====== 新增：取消遮罩动画 ======
        if (mMaskView != null) {
            mMaskView.animate().cancel();
            Drawable bg = mMaskView.getBackground();
            if (bg instanceof Animatable) {
                ((Animatable) bg).stop();
            }
            mMaskView.setVisibility(GONE);
            mMaskView.setAlpha(0f);
        }
        // 1. 停止并取消所有正在运行的属性动画，释放引用
        if (keyRoot != null) {
            keyRoot.animate().cancel();
        }
        hidePreview();
        if (previewLayer != null) { previewLayer.remove(this); previewLayer = null; }
        popupKeyboard = null;
        // 2. 彻底移除所有 Callback，防止销毁后执行 Runnable 导致的内存泄漏
        removeCallbacks(mLongClickRunnable);
        removeCallbacks(mRepeatableRunnable);
        removeCallbacks(mSwipRepeatableRunnable);

        // 3. 重置 Transition 状态，释放 Drawable 资源
        if (transition != null) {
            transition.resetTransition();
        }

        // 4. 清除监听器，断开与 Service 的强关联
        if (mKey != null)
            setOnClickListener(null);
        if (mPressed)
            setPressed(false);
        // setPressed(false) can start the release transition; do not leave it on a detached view.
        if (mMaskView != null) {
            mMaskView.animate().cancel();
            Drawable bg = mMaskView.getBackground();
            if (bg instanceof Animatable) ((Animatable) bg).stop();
            mMaskView.setVisibility(GONE);
            setTranslationZ(0);
        }
        // 视图销毁时释放内存
        if (maskBitmap != null) {
            maskBitmap.recycle();
            maskBitmap = null;
        }
        if (keyRoot instanceof LiquidGlassFrameLayout)
            ((LiquidGlassFrameLayout) keyRoot).resetGlass();
        super.onDetachedFromWindow();
    }


    @Override
    public boolean performAccessibilityAction(int action, Bundle arguments) {
        switch (action) {
            case AccessibilityNodeInfo.ACTION_CLICK:
                performClick();
                return true;
        }
        return super.performAccessibilityAction(action, arguments);
    }

    // 预先分配内存，整个生命周期只创建这一次
    private final Rect mHitRect = new Rect();

    @Override
    protected void onLayout(boolean changed, int l, int t, int r, int b) {
        super.onLayout(changed, l, t, r, b);
        // 布局变动时，仅标记失效，不立即计算（因为父容器可能还在变）
        if (changed)
            mRectInvalidated = true;
    }

    public boolean contains(int x, int y) {
        // 只有在真正需要判定点击时，才计算绝对坐标
        if (mRectInvalidated) {
            updateHitRect();
            mRectInvalidated = false;
        }
        return mHitRect.contains(x, y);
    }

    private void updateHitRect() {
        int left = getLeft();
        int top = getTop();

        ViewParent parent = getParent();
        // 1. 检查 parent 是否为 View 类型
        // 2. 检查 parent 是否已经是 KeyboardView（目标根容器）
        // 3. 只有 parent 是 View 且不是我们想要的根容器时，才继续累加
        while (parent instanceof View && !(parent instanceof KeyboardView)) {
            View parentView = (View) parent;
            left += parentView.getLeft();
            top += parentView.getTop();
            // 继续向上寻找
            parent = parentView.getParent();
        }

        // 最后更新 Rect 缓存
        mHitRect.set(left, top, left + getWidth(), top + getHeight());
    }

    // --- 5. 公开 API 方法 (Setters & Getters) ---
    public void setText(String text) {
        mRawLabel = text;
        setVisibility(text != null ? VISIBLE : INVISIBLE);
        mClick.setText(mKeyStyle.getSpan(text));
        mClick.setSingleLine(false);
        mClick.setMaxLines(4);
        mClick.setEllipsize(TextUtils.TruncateAt.END);
        constrainLabel();
        setContentDescription(text);
    }

    /**
     * ★ 2026-10-11 本地定制：直接传入 CharSequence（可携带 Span）。
     * 用途：候选面板右侧的「全/单」按钮要仿工具栏「中/En」的观感 —— 当前项字大、非当前项字小，
     * 一个 TextView 里出现两种字号只能靠 SpannableString；而 setText(String) 会走
     * KeyStyle.getSpan() 把 Span 丢掉，所以另开一个入口。
     */
    public void setTextSpan(CharSequence text) {
        setVisibility(text != null ? VISIBLE : INVISIBLE);
        mClickRawText = text;
        mClick.setText(text);
        mClick.setSingleLine(false);
        mClick.setMaxLines(4);
        mClick.setEllipsize(TextUtils.TruncateAt.END);
        setContentDescription(text == null ? "" : text.toString());
    }

    public void setLabel(String text) {
        if (TextUtils.isEmpty(text)) return;
        mRawLabel = text;
        setVisibility(VISIBLE);
        mClick.setText(mKeyStyle.getSpan(text));
        mClick.setSingleLine(false);
        constrainLabel();
        setContentDescription(text);
    }

    public void setClickText(String text) {
        mClickText = text;
        mRawLabel = text;
        setVisibility(text != null ? VISIBLE : INVISIBLE);
        mClick.setText(mKeyStyle.getSpan(text));
        if (text != null)
            mClick.setSingleLine(!text.contains("/n"));
        constrainLabel();
        updateClickListener();
        setContentDescription(text);
    }

    /** Bounds compact toolbar labels without changing keyboard key layout. */
    public void setLabelMaxWidth(int pixels) {
        mLabelMaxWidth = Math.max(0, pixels);
        mClick.setMaxWidth(mLabelMaxWidth > 0 ? mLabelMaxWidth : Integer.MAX_VALUE);
        constrainLabel();
    }

    private void constrainLabel() {
        if (mLabelMaxWidth <= 0) return;
        mClick.setSingleLine(true);
        mClick.setEllipsize(TextUtils.TruncateAt.END);
    }

    /** Changes only the icon presentation; the key's action and gestures stay intact. */
    public void setButtonIcon(String image, String fallback, String label) {
        mRawLabel = label;
        setVisibility(VISIBLE);
        ButtonIcon.bind(mClick, image, fallback, label, mKeyStyle.getTextColor(),
                ThemeManager.dp2px(mKeyStyle.getTextSize()), (target, name, color, pixels) -> {
                    CharSequence themed = mKeyStyle.getSpan(name);
                    if (themed instanceof Spanned) target.setText(themed);
                });
        constrainLabel();
        setContentDescription(label);
    }

    /** Uses the normal key appearance while routing activation to a custom action. */
    public void setActionClickListener(OnClickListener listener) {
        mActionClickListener = listener;
        updateClickListener();
    }

    private void updateClickListener() {
        super.setOnClickListener(mActionClickListener != null ? mActionClickListener : this);
    }


    public void setLongClickText(String text) {
        if (mLongClick == null) {
            if (TextUtils.isEmpty(text)) return;
            // 初始化 LongClick TextView
            if (!Config.isForceRimeStateManagement() && !mKeyStyle.hasKey("long_click"))
                return;
            KeyStyle mLongClickStyle = mKeyStyle.getLongClickKeyStyle();
            mHintStyles[HINT_LONG] = mLongClickStyle;
            if (!Config.isForceRimeStateManagement() && !mLongClickStyle.isShow())
                return;
            mLongClick = new TightTextView(getContext());
            mLongClick.setImportantForAccessibility(IMPORTANT_FOR_ACCESSIBILITY_NO);
            //mLongClick.setBackgroundColor(0xff0000ff);
            mHints[HINT_LONG] = mLongClick;

            mLongClick.setIncludeFontPadding(true);
            mLongClick.setSingleLine(true);
            mLongClick.setTextSize(TypedValue.COMPLEX_UNIT_DIP, mLongClickStyle.getTextSize(8));
            //if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            //    mLongClick.setLineHeight((int) mLongClickStyle.getTextSize(12));
            //}
            mLongClick.setTextColor(mLongClickStyle.getTextColor());
            mLongClick.setTypeface(mLongClickStyle.getFont());
            mLongClick.setTranslationX(mLongClickStyle.getSize("offset_x", 0));
            mLongClick.setTranslationY(mLongClickStyle.getSize("offset_y", 0));
            keyRoot.addView(mLongClick, new FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, mLongClickStyle.getGravity(Gravity.TOP | Gravity.CENTER)));
            mLongClick.setGravity(mLongClickStyle.getGravity(Gravity.TOP | Gravity.CENTER));
            //Paint paint = mLongClick.getPaint();
            //Rect bounds = new Rect();
            //paint.getTextBounds(text, 0, text.length(), bounds);
            //int actualHeight = bounds.height(); // 符号真实的像素高度
            //int actualWidth = bounds.width();
            //mLongClick.setFirstBaselineToTopHeight(actualHeight);
        }

        mLongClick.setText(mKeyStyle.getLongClickKeyStyle().getSpan(text));
        updateHintVisibility();
        //mLongClick.postInvalidate();
    }

    public void setHintText(String text) {
        if (mHint == null) {
            if (TextUtils.isEmpty(text)) return;
            // 初始化 Hint TextView
            if (!Config.isForceRimeStateManagement() && !mKeyStyle.hasKey("hint"))
                return;
            KeyStyle mHintStyle = mKeyStyle.getHintKeyStyle();
            mHintStyles[HINT] = mHintStyle;
            if (!Config.isForceRimeStateManagement() && !mHintStyle.isShow())
                return;
            mHint = new TightTextView(getContext());
            mHint.setImportantForAccessibility(IMPORTANT_FOR_ACCESSIBILITY_NO);
            mHints[HINT] = mHint;
            mHint.setIncludeFontPadding(true);
            mHint.setSingleLine(true);
            mHint.setTextSize(TypedValue.COMPLEX_UNIT_DIP, mHintStyle.getTextSize(8));
            mHint.setTextColor(mHintStyle.getTextColor());
            mHint.setTypeface(mHintStyle.getFont());
            mHint.setTranslationX(mHintStyle.getSize("offset_x", 0));
            mHint.setTranslationY(mHintStyle.getSize("offset_y", 0));
            keyRoot.addView(mHint, new FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, mHintStyle.getGravity(Gravity.BOTTOM | Gravity.CENTER)));
            mHint.setGravity(mHintStyle.getGravity(Gravity.BOTTOM | Gravity.CENTER));
        }

        mHint.setText(mKeyStyle.getHintKeyStyle().getSpan(text));
        updateHintVisibility();
        //mHint.postInvalidate();
    }

    @Keep
    public void setTextColor(int color) {
        mClick.setTextColor(color);
    }

    /** ★ 2026-10-28：锁定键面文字颜色（语音键当状态指示灯用，见字段注释）。 */
    public void setLockTextColor(boolean lock) {
        mLockTextColor = lock;
    }


    public void setTextPadding(int left, int top, int right, int bottom) {
        keyRoot.setPadding(left, top, right, bottom);
    }

    public void invalidateKey() {
        if (mKey != null) {
            if (mAsciiKey != null) {
                mKey = Rime.isAsciiMode() ? mAsciiKey : mDefKey;
                initKey();
            } else {
                initKey();
                //String click = mKey.getLabel();
                //if (!TextUtils.isEmpty(click)) {
                //    setClickText(click);
                //    setContentDescription(mKey.getDescription());
                //}
                //String longClick = mKey.getSymbolLabel();
                //if (!TextUtils.isEmpty(longClick)) setLongClickText(longClick);
            }

            if (mKey.isShift()) {
                setSelected(ModifierState.isShifted());
            }
        }
        updateHintVisibility();
    }

    private void updateHintVisibility() {
        for (int i = 0; i < mHints.length; i++) {
            TextView hint = mHints[i];
            if (hint == null) continue;
            boolean configured;
            if (i == HINT_LONG) configured = mKeyStyle.hasKey("long_click");
            else {
                KeyStyle hintStyle = mKeyStyle.getHintKeyStyle();
                String direction = i == SWIPE_UP ? "up" : i == SWIPE_DOWN ? "down"
                        : i == SWIPE_LEFT ? "left" : i == SWIPE_RIGHT ? "right" : null;
                configured = mKeyStyle.hasKey("hint") && (direction == null || hintStyle.hasKey(direction));
            }
            boolean show = Config.isStyleStateEnabled(configured && mHintStyles[i].isShow(), Config.is_hide_key_hint());
            updateHintVisibility(hint, show);
        }
    }

    private void updateHintVisibility(TextView hint, boolean show) {
        if (hint == null) return;
        // Updating text can happen again without the option changing (e.g. reopening a cached keyboard).
        int visibility = !show || TextUtils.isEmpty(hint.getText()) ? GONE : VISIBLE;
        if (hint.getVisibility() != visibility) hint.setVisibility(visibility);
    }

    public boolean isComposingKey() {
        return mKey != null && mKey.isComposingKey();
    }

    public boolean isShift() {
        return mKey != null && mKey.isShift();
    }

    // --- 6. 私有初始化与辅助方法 ---
    private void initView() {
        //setBackgroundColor(0);
        setClipChildren(false);
        setClipToPadding(false);
        setClickable(true);
        setFocusable(true);
        //if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
        //    setScreenReaderFocusable(true); // API 28+
        //    setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_YES);
        //}
        // 液体玻璃为可选样式，普通按键保持原布局及背景处理。
        if (mKeyStyle.get("liquid_glass").optboolean(false)) {
            LiquidGlassFrameLayout glass = new LiquidGlassFrameLayout(getContext());
            glass.configure(mKeyStyle);
            glass.setHighlightOnly(mKeyStyle.get("glass_highlight_only").optboolean(false));
            keyRoot = glass;
        } else {
            // ★ 2026-11-04：炫光画在键帽背景之上、文字之下（View.draw 顺序：background → onDraw → 子 View）
            keyRoot = new FrameLayout(getContext()) {
                @Override
                protected void onDraw(Canvas canvas) {
                    super.onDraw(canvas);
                    drawGlow(canvas);
                }
            };
        }
        keyRoot.setClipChildren(false);
        keyRoot.setClipToPadding(false);

        // 阴影颜色 (P+)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            int dShadowColor = mKeyStyle.getShadowColor();
            if (dShadowColor != 0) {
                keyRoot.setOutlineAmbientShadowColor(dShadowColor);
                keyRoot.setOutlineSpotShadowColor(dShadowColor);
            }
        }
        // 背景
        //Drawable background = mKeyStyle.getBackground();
        //if (background instanceof GradientDrawable) {
        //    if (!mPressedStyle.hasKey("background"))
        //        keyRoot.setBackground(createButtonBackground(background));
        //    else
        //        keyRoot.setBackground(background);
        //    transition = null;
        //} else {
        Drawable[] layers = new Drawable[2];
        // 高亮专用按钮的普通背景必须透明（含低版本降级层）。
        boolean highlightOnly = keyRoot instanceof LiquidGlassFrameLayout
                && mKeyStyle.get("glass_highlight_only").optboolean(false);
        layers[0] = highlightOnly
                ? new android.graphics.drawable.ColorDrawable(Color.TRANSPARENT)
                : mKeyStyle.getBackground();
        layers[1] = mPressedStyle.getBackground();
        if (layers[0] instanceof LuaBitmapDrawable) {
            if (layers[1] instanceof GradientDrawable) {
                /*int targetColor = mPressedStyle.getBackgroundColor(); // 你的目标颜色（例如 Trime 主题色）
                float r = Color.red(targetColor) / 255f;
                float g = Color.green(targetColor) / 255f;
                float b = Color.blue(targetColor) / 255f;
                float a = Color.alpha(targetColor) / 255f;

                // 灰度转换系数（标准生理亮度公式）
                float lr = 0.213f;
                float lg = 0.715f;
                float lb = 0.072f;

                ColorMatrix cm = new ColorMatrix(new float[] {
                        lr * r, lg * r, lb * r, 0, 0,  // 新的 R = (原R*lr + 原G*lg + 原B*lb) * 目标R
                        lr * g, lg * g, lb * g, 0, 0,  // 新s G = (原R*lr + 原G*lg + 原B*lb) * 目标G
                        lr * b, lg * b, lb * b, 0, 0,  // 新的 B = (原R*lr + 原G*lg + 原B*lb) * 目标B
                        0,      0,      0,      a, 0   // 保持原图透明度并乘以目标Alpha
                });

                ColorFilter filter = new ColorMatrixColorFilter(cm);*/
                PorterDuffColorFilter colorFilter = new PorterDuffColorFilter(mPressedStyle.getBackgroundColor(), PorterDuff.Mode.MULTIPLY);
                LuaBitmapDrawable bg = ((LuaBitmapDrawable) mKeyStyle.getBackground());
                bg.setColorFilter(colorFilter);
                layers[1] = bg;
            }
        }
        transition = new TransitionDrawable(layers);
        keyRoot.setBackground(transition);


        // 初始化 Click TextView
        mClick = new TextView(getContext());
        mClick.setImportantForAccessibility(IMPORTANT_FOR_ACCESSIBILITY_NO);
        mClick.setIncludeFontPadding(false);
        mClick.setSingleLine(true);
        mClick.setTextSize(TypedValue.COMPLEX_UNIT_DIP, keyTextSizeDp());
        mClick.setTextColor(mKeyStyle.getTextColor());
        mClick.setTypeface(mKeyStyle.getFont());

        setVisibility(View.INVISIBLE);

        // 布局添加
        keyRoot.addView(mClick, new FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, mKeyStyle.getGravity(Gravity.CENTER)));

        mClick.setTranslationX(mKeyStyle.getSize("offset_x", 0));
        mClick.setTranslationY(mKeyStyle.getSize("offset_y", 0));


        //createAnimator(keyRoot);

        int elevation = mKeyStyle.getElevation();
        keyRoot.setElevation(elevation);

        Style margins = mKeyStyle.getStyle("margins");
        LayoutParams params = new LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT);
        params.setMargins(margins.getSize("left", elevation / 3), margins.getSize("top", elevation / 3), margins.getSize("right", elevation / 3), margins.getSize("bottom", elevation / 3 * 2));
        Style padding = mKeyStyle.getStyle("padding");
        keyRoot.setPadding(padding.getSize("left", 0), padding.getSize("top", 0), padding.getSize("right", 0), padding.getSize("bottom", 0));
        addView(keyRoot, params);
        // Preview views are created on first use and hosted outside the clipped panel.
        initMask();
    }

    private void ensurePreview() {
        if (keyPreview == null && mKeyStyle.hasKey("preview")) {
            KeyStyle previewStyle = mKeyStyle.getKeyStyle("preview", mKeyStyle);
            // 可选玻璃材质：仍然使用原有 TextView 的位置、尺寸及动画。
            if (previewStyle.get("glass_preview").optboolean(false)) {
                keyPreview = new LiquidGlassFrameLayout.GlassPreview(getContext(), previewStyle);
                // 属性动画通常复用显示列表，折射必须随实际位移/缩放重新采样。
            } else {
                keyPreview = new TextView(getContext());
            }
            keyPreview.setIncludeFontPadding(true);
            keyPreview.animate().setUpdateListener(animation -> {
                if (keyPreview instanceof LiquidGlassFrameLayout.GlassPreview) keyPreview.invalidate();
                if (previewLayer != null) previewLayer.invalidate();
            });

            // 关键修复 2：如果背景是自定义绘制的，强制设置轮廓提供者以产生阴影
            keyPreview.setOutlineProvider(ViewOutlineProvider.BACKGROUND);
            keyPreview.setClipToOutline(false); // 允许阴影溢出边界绘制
            keyPreview.setBackground(previewStyle.getBackground());
            keyPreview.setVisibility(INVISIBLE);
            keyPreview.setGravity(Gravity.CENTER);
            keyPreview.setElevation(previewStyle.getElevation());
            keyPreview.setTextSize(TypedValue.COMPLEX_UNIT_DIP, previewStyle.getTextSize());
            keyPreview.setTextColor(previewStyle.getTextColor());
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                int dShadowColor = previewStyle.getShadowColor();
                if (dShadowColor != 0) {
                    keyPreview.setOutlineAmbientShadowColor(dShadowColor);
                    keyPreview.setOutlineSpotShadowColor(dShadowColor);
                }
            }
        }
    }

    private void initMask() {
        // ====== 新增：初始化按下遮罩 View ======
        mMaskStyle = mPressedStyle.getKeyStyle("mask"); // 支持在配色/主题样式中单独配置 mask 属性
        if (mMaskStyle != null && mMaskStyle.isShow()) {
            if (MASK_RIPPLE_ENABLED && mMaskStyle.isRippleEnabled()) {
                // 水波涟漪：自定义绘制视图（柔边+渐隐，GIF 做不到），从触点炸开。
                // 复用 mMaskView 的显示/隐藏与 alpha 渐入/淡出逻辑。
                mRippleView = new RippleView(getContext());
                mMaskView = mRippleView;
                mMaskView.setClipToOutline(false);
                mMaskView.setAlpha(0f);
                mMaskView.setVisibility(GONE);
                FrameLayout.LayoutParams rp = new FrameLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        Gravity.CENTER
                );
                keyRoot.addView(mRippleView, rp);
            } else {
            mMaskView = new View(getContext());
            mMaskView.setClipToOutline(false); // 允许阴影溢出边界绘制

            // 1. 设置遮罩背景：可以是 ColorDrawable, GradientDrawable, LuaBitmapDrawable (GIF/视频), 或 AnimationDrawable
            Drawable maskBg = null;
            String maskImage = mMaskStyle.get("background").type() == org.luaj.LuaValue.TSTRING
                    ? mMaskStyle.getString("background") : "";
            if (maskImage.toLowerCase(java.util.Locale.ROOT).endsWith(".gif"))
                maskBg = GifMaskDrawable.load(Config.findStyleMedia(maskImage, "images"));
            if (maskBg == null) maskBg = mMaskStyle.getBackground(0);
            if (maskBg != null) {
                mMaskView.setBackground(maskBg);
            } else {
                // 默认兜底：半透明黑色遮罩
                mMaskView.setBackgroundColor(0x33000000);
            }

            // 默认隐藏
            mMaskView.setAlpha(0f);
            mMaskView.setVisibility(GONE);

            // 2. 添加到 keyRoot 中，铺满整个按键
            FrameLayout.LayoutParams maskParams = new FrameLayout.LayoutParams(
                    mMaskStyle.getWidth(ViewGroup.LayoutParams.MATCH_PARENT),
                    mMaskStyle.getHeight(ViewGroup.LayoutParams.MATCH_PARENT),
                    Gravity.CENTER
            );
            keyRoot.addView(mMaskView, maskParams);
            }
        }

        keyRoot.setOutlineProvider(ViewOutlineProvider.BACKGROUND);
        keyRoot.setClipToOutline(false); // 允许阴影溢出边界绘制
    }

    private void initKey() {
        if (mKey == null) return;
        String click = mKey.getLabel();
        if (!TextUtils.isEmpty(click)) setClickText(click);

        String longClick = mKey.getLongClickLabel();
        setLongClickText(longClick);

        String hint = mKey.getHint();
        setHintText(hint);
        setContentDescription(mKey.getDescription());
        updateSwipeHint(SWIPE_UP, "up", Gravity.TOP);
        updateSwipeHint(SWIPE_DOWN, "down", Gravity.BOTTOM);
        updateSwipeHint(SWIPE_LEFT, "left", Gravity.LEFT);
        updateSwipeHint(SWIPE_RIGHT, "right", Gravity.RIGHT);
        updateHintVisibility();
    }

    private void updateSwipeHint(int direction, String name, int gravity) {
        KeyStyle hintStyle = mKeyStyle.getHintKeyStyle();
        KeyStyle style = hintStyle.getKeyStyle(name, hintStyle);
        mHintStyles[direction] = style;
        String label = mKey.getHint(direction);
        if (mHints[direction] != null) mHints[direction].setText(style.getSpan(label));
        else if (!TextUtils.isEmpty(label) && (Config.isForceRimeStateManagement() || hintStyle.hasKey(name))) {
            mHints[direction] = addHint(label, gravity, style);
        }
    }

    private TextView addHint(String label, int g, KeyStyle mHintStyle) {
        if (!Config.isForceRimeStateManagement() && !mHintStyle.isShow())
            return null;
        TextView hint = (g == Gravity.TOP || g == Gravity.BOTTOM) ? new TightTextView(getContext()) : new TextView(getContext());
        hint.setImportantForAccessibility(IMPORTANT_FOR_ACCESSIBILITY_NO);
        hint.setIncludeFontPadding(true);
        hint.setText(mHintStyle.getSpan(label));
        hint.setSingleLine(true);
        updateHintVisibility(hint, Config.isStyleStateEnabled(mHintStyle.isShow(), Config.is_hide_key_hint()));
        hint.setTextSize(TypedValue.COMPLEX_UNIT_DIP, mHintStyle.getTextSize(8));
        hint.setTextColor(mHintStyle.getTextColor());
        hint.setTypeface(mHintStyle.getFont());
        keyRoot.addView(hint, new FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, g | Gravity.CENTER));
        hint.setTypeface(mHintStyle.getFont());
        hint.setTranslationX(mHintStyle.getSize("offset_x", 0));
        hint.setTranslationY(mHintStyle.getSize("offset_y", 0));
        if (mLongClick != null && hint.getGravity() == mLongClick.getGravity())
            mLongClick.setVisibility(GONE);
        if (mHint != null && hint.getGravity() == mHint.getGravity())
            mHint.setVisibility(GONE);
        return hint;
    }

    private Drawable createButtonBackground(int color, float radius) {
        GradientDrawable content = new GradientDrawable();
        content.setShape(GradientDrawable.RECTANGLE);
        content.setColor(color);
        content.setCornerRadius(radius);
        return new RippleDrawable(ColorStateList.valueOf(Color.parseColor("#40000000")), content, content);
    }


    private Drawable createButtonBackground(Drawable content) {
        return new RippleDrawable(ColorStateList.valueOf(Color.parseColor("#40000000")), content, content);
    }

    private boolean mLongClicked;
    private FloatKeyboard popupKeyboard;

    // ══════════════════════════════════════════════════════════════════════════
    // ★ 2026-10-16 本地定制：长按弹窗 = 「驻留 N 毫秒 + 点按选择 + 超时消失」
    //
    //   上游实现的三处硬伤（工具栏场景下全暴露）：
    //     1) 用 setTranslationX/Y 把弹窗画到键上方 —— **ViewGroup 的命中测试
    //        （isTransformedTouchPointInView → transformPointToViewLocal，只按 mLeft/mTop）
    //        和事件坐标换算（dispatchTransformedTouchEvent，只按 mScrollX - mLeft/mTop）
    //        都不认 translation**（translation 只进 RenderNode 的绘制变换）。
    //        ⇒ 弹窗「看得见、点不着」：点在画出来的位置上会穿透到下面的键；
    //          点在原键位置上又会莫名选中弹窗某一格。
    //     2) 弹窗是长按 200ms 后才 addView 的，触发它的那次手势的后续事件仍绑在原键上，
    //        MOVE/UP 转发过去时坐标系已经错位。
    //     3) UP 一到就 removeView ⇒ 手指一抬弹窗就没了，只能「按住不放再滑」。
    //
    //   现在改成：
    //     · 弹窗挂在 **RootInputView.getCenterLayout()**（mCenterLayout）下，用真实 margin 摆位
    //       —— 它是 mInputViewRoot 的**兄弟且后加入**，绘制天然在所有键盘/工具栏之上，
    //         不需要任何 elevation/translationZ 的花招；
    //     · 抬手不关，常驻 popup.timeout 毫秒（默认 3000），用户用**新手势**点某一格选中；
    //     · 选中 / 超时 / 点别的键 / 键盘收起 ⇒ 关闭。
    //
    //   ⚠️ 弹窗**绝不能**画到内容区上方：TrimeService.onComputeInsets() 里
    //      touchableRegion 被设成 mRoot 的矩形，内容区之外的像素收不到任何触摸事件。
    //      而工具栏（ToolbarView）是 CandidateView 的子 View、占满候选栏那一行，
    //      候选栏又是内容区的**最顶行** ⇒ 工具栏键的弹窗只能**向下**覆盖工具栏那一行。
    // ══════════════════════════════════════════════════════════════════════════
    /** 当前正在显示弹窗的那个键（同一时刻只允许一个）。 */
    private static KeyView sPopupOwner;
    private Runnable mPopupTimeoutRunnable;

    /** 弹窗的宿主：IME 内容区（候选栏 + 键盘）那一层 FrameLayout。 */
    private static FrameLayout popupHost() {
        TrimeService trime = TrimeService.getInstance();
        if (trime == null) return null;
        RootInputView root = trime.getRootInputView();
        return root == null ? null : root.getCenterLayout();
    }

    /** 本键是不是长在工具栏（候选栏那一行）里 —— 决定弹窗该往哪边摆。 */
    private boolean isInToolbar() {
        ViewParent p = getParent();
        while (p != null) {
            if (p instanceof ToolbarView) return true;
            p = (p instanceof View) ? ((View) p).getParent() : null;
        }
        return false;
    }

    /**
     * 本键是不是长在**长按弹窗**（{@link FloatKeyboard}）里。
     *
     * <p>★ 2026-10-20：弹窗格子也是 KeyView，必须能和普通键区分开 ——
     * 普通键按下要收起弹窗，弹窗格子按下**不能**收起（否则按下的瞬间弹窗就没了，
     * 见 {@link #onTouchEvent} 里的说明）。
     */
    private boolean isInPopup() {
        ViewParent p = getParent();
        while (p != null) {
            if (p instanceof FloatKeyboard) return true;
            p = (p instanceof View) ? ((View) p).getParent() : null;
        }
        return false;
    }

    /**
     * 关闭当前显示的弹窗。
     *
     * <p>调用点：① 普通键（非弹窗格子）的 {@code ACTION_DOWN} ⇒ 点别处收起；
     * ② 弹窗格子的 UP（经 {@code FloatKeyboard.mOnPicked}）⇒ 选完收起；
     * ③ 超时 / 键盘重建（{@code onDetachedFromWindow}）。
     */
    public static void dismissActivePopup() {
        KeyView owner = sPopupOwner;
        sPopupOwner = null;
        if (owner == null) return;
        // ★ 必须复位 mLongClicked：触发长按的那次手势的 UP 被吞掉了（见 onTouchEvent），
        //   onClick() 从没跑过 ⇒ 标志位会一直留在 true，导致「下一次点麦克风没反应」
        //   （onClick 进来第一件事就是 if (mLongClicked) return）。
        owner.mLongClicked = false;
        if (owner.mPopupTimeoutRunnable != null) {
            owner.removeCallbacks(owner.mPopupTimeoutRunnable);
            owner.mPopupTimeoutRunnable = null;
        }
        if (owner.popupKeyboard != null) {
            // 宿主是 mCenterLayout（RootInputView.getCenterLayout()），
            // 统一从它当前的父容器里摘掉。
            ViewParent parent = owner.popupKeyboard.getParent();
            if (parent instanceof ViewGroup) {
                ((ViewGroup) parent).removeView(owner.popupKeyboard);
            }
            owner.popupKeyboard = null;
        }
    }

    // --- 7. 内部类与 Runnables ---

    /**
     * 按键振动统一入口（★ 2026-10-26）。
     *
     * <p>以前每个调用点自己写 {@code KeyboardPrefs.vibrateOnKeyPress() || style.isVibrationEnabled()}，
     * 于是「设置里关掉」只是不再**强制**开启，主题样式里配的那一份照样执行 —— 用户把
     * 「按键振动」关掉后键盘依旧振，开关形同失效。现在全部过 {@link KeyboardPrefs} 的三态总闸
     * （follow / always / never），never 就是真的一个都不振。
     *
     * @param repeat 长按重复 / 滑动重复时为 true（重复振动有独立开关）
     */
    private void doVibrate(KeyStyle style, int haptic, boolean repeat) {
        boolean on = repeat
                ? KeyboardPrefs.shouldVibrateOnRepeat(style)
                : KeyboardPrefs.shouldVibrate(style);
        if (!on) return;
        VibrationEffect ve = style == null ? null : style.getVibrationEffect();
        if (ve != null) {
            ThemeManager.vibrate(ve);
        } else {
            performHapticFeedback(haptic, HapticFeedbackConstants.FLAG_IGNORE_GLOBAL_SETTING);
        }
    }

    /** 按键声音统一入口，语义同 {@link #doVibrate}。 */
    private void doSound(KeyStyle style) {
        if (!KeyboardPrefs.shouldSound(style)) return;
        int sound = style == null ? -1 : style.getSoundEffect();
        if (sound > 0) {
            ThemeManager.play(sound);
        } else {
            // ★ 2026-11-09：主题没配 sound_effect 时，旧回落 View.playSoundEffect(CLICK)
            //   依赖系统「触摸音效」开关（国产 ROM 默认关）⇒ 用户开了键盘音也完全没声。
            //   改用 APK 内置默认按键音（SoundPool 直播），不受系统开关影响，音量走 sound_volume。
            ThemeManager.playDefault(getContext());
        }
    }

    private final Runnable mLongClickRunnable = new Runnable() {
        @Override
        public void run() {
            if (!isPressed()) return;
            List<String> popup = mKey.getPopupKeys();
            if (popup != null) {
                dismissActivePopup();
                FrameLayout host = popupHost();
                if (host == null) return;
                // 工具栏键的弹窗：行高优先取主题的 popup.row_height（dp）；
                // 不写则 = 候选栏行高（正好盖住工具栏那一行）。
                //（工具栏上方就是窗口边缘 / touchableRegion 之外，画过去点不着 —— 见类内长注释）
                int forcedRow = 0;
                if (isInToolbar()) {
                    int rowDp = ThemeManager.getStyle().getStyle("popup").getInt("row_height", 0);
                    forcedRow = rowDp > 0
                            ? Math.round(rowDp * getResources().getDisplayMetrics().density)
                            : ThemeManager.getCandidateHeight();
                }
                popupKeyboard = new FloatKeyboard(getContext(), ThemeManager.getGlobals(), popup, forcedRow);
                popupKeyboard.setOnPicked(new Runnable() {
                    @Override
                    public void run() {
                        // 子键的点击是在它自己的 dispatchTouchEvent 里触发的，此刻还处在
                        // ViewGroup 的分发过程中，直接 removeView 有风险 ⇒ 挪到下一帧收尾。
                        post(new Runnable() {
                            @Override
                            public void run() {
                                dismissActivePopup();
                            }
                        });
                    }
                });
                if (!showPopup(host)) {
                    popupKeyboard = null;
                    return;
                }
                // 长按已被弹窗消费 ⇒ 抬手不要再触发 click（否则会顺带把语音/原动作也发一次）
                mLongClicked = true;
                sPopupOwner = KeyView.this;
                int timeout = ThemeManager.getStyle().getStyle("popup").getInt("timeout", 3000);
                mPopupTimeoutRunnable = new Runnable() {
                    @Override
                    public void run() {
                        dismissActivePopup();
                    }
                };
                postDelayed(mPopupTimeoutRunnable, Math.max(1000, timeout));
                setPressed(false);
                return;
            }
            doVibrate(mKeyStyle.getLongClickKeyStyle(), HapticFeedbackConstants.LONG_PRESS, false);
            doSound(mKeyStyle.getLongClickKeyStyle());
            mLongClicked = true;
            if (mKey.isShift()) {
                ModifierState.setShiftLock(true);
                mTrime.setShifted(true);
                return;
            }

            if (mKey.getLongClick() != null) {
                showPreview(true, mKey.getLongClick().getLabel());
                TrimeService.getInstance().onEvent(mKey.getLongClick());
                return;
            }
            postDelayed(mRepeatableRunnable, 200);
        }
    };

    /**
     * ★★ 2026-10-16 本地定制：把弹窗摆进宿主（{@code RootInputView.getCenterLayout()}）。
     * <p>
     * 两条铁律（都由上游的 bug 换来的）：
     * <ol>
     *   <li>用**真实 margin** 摆位，绝不用 {@code setTranslationX/Y} —— ViewGroup 的命中测试
     *       （{@code transformPointToViewLocal} 只按 mLeft/mTop）和事件坐标换算
     *       （{@code dispatchTransformedTouchEvent} 只按 mScroll - mLeft/mTop）都不认 translation。
     *       负 margin 能让 {@code child.mLeft/mTop} 变成真实位置，命中测试与坐标换算同时正确，
     *       弹窗里也不用再手动补偿偏移。</li>
     *   <li>弹窗**不得超出内容区**：{@code TrimeService.onComputeInsets()} 把 touchableRegion
     *       设成 mRoot 的矩形，内容区之外的像素收不到任何触摸事件。</li>
     * </ol>
     * 宿主是 mCenterLayout（FrameLayout，且本 View 是 mInputViewRoot 的兄弟并后加入）
     * ⇒ 绘制天然盖在所有键盘/工具栏之上，不需要 elevation / translationZ 的任何花招。
     *
     * @return 是否成功挂上
     */
    private boolean showPopup(FrameLayout host) {
        int pw = popupKeyboard.getRawWidth();
        int ph = popupKeyboard.getRawHeight();
        if (pw <= 0 || ph <= 0) return false;

        int[] kp = new int[2];
        getLocationOnScreen(kp);
        int[] hp = new int[2];
        host.getLocationOnScreen(hp);

        // 本键在宿主坐标系里的位置
        int keyLeft = kp[0] - hp[0];
        int keyTop = kp[1] - hp[1];
        int keyWidth = getWidth();

        // 水平：与触发键中心对齐，再夹进宿主宽度
        int left = keyLeft + keyWidth / 2 - pw / 2;
        int maxLeft = host.getWidth() - pw;
        if (maxLeft < 0) maxLeft = 0;
        if (left > maxLeft) left = maxLeft;
        if (left < 0) left = 0;

        // 垂直：
        //   · 键盘内按键 —— 浮在键的**上方**（标准行为），上方不够就贴内容区顶部；
        //   · 工具栏键 —— **原地替换工具栏那一行**，并在那一行里**垂直居中**。
        //     工具栏就是内容区最顶行，上方在 touchableRegion 之外（画过去点不着），
        //     所以只能往下走；而盖住自己那一行，比压在下面那排数字键上好看得多。
        //     高度由 popup.row_height 决定（见 mLongClickRunnable）：
        //       · 不写 = 候选栏行高 ⇒ ph == 行高 ⇒ top = 0，正好整行盖住；
        //       · 写了更矮的值 ⇒ 上下留白均匀，视觉上正好对齐工具栏那排按钮。
        int top;
        if (isInToolbar()) {
            top = (ThemeManager.getCandidateHeight() - ph) / 2;
            if (top < 0) top = 0;
        } else {
            top = keyTop - ph;
            if (top < 0) top = 0;
        }
        int maxTop = host.getHeight() - ph;
        if (maxTop < 0) maxTop = 0;
        if (top > maxTop) top = maxTop;

        FrameLayout.LayoutParams lp = new FrameLayout.LayoutParams(pw, ph, Gravity.TOP | Gravity.LEFT);
        lp.leftMargin = left;
        lp.topMargin = top;
        host.addView(popupKeyboard, lp);
        popupKeyboard.bringToFront(); // 兜底：确保它排在 mInputViewRoot 之后
        return true;
    }

    private final Runnable mRepeatableRunnable = new Runnable() {
        @Override
        public void run() {
            if (!isPressed()) return;
            // ★ 2026-10-26：重复时振动走独立开关，但同样受三态总闸约束（选「关闭」就一律不振）
            doVibrate(mKeyStyle.getLongClickKeyStyle(), HapticFeedbackConstants.LONG_PRESS, true);
            doSound(mKeyStyle.getLongClickKeyStyle());
            //performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP, HapticFeedbackConstants.FLAG_IGNORE_GLOBAL_SETTING);
            onClick(KeyView.this);
            postDelayed(this, mKeyStyle.getRepeatClickTime());
        }
    };

    private final Runnable mSwipRepeatableRunnable = new Runnable() {
        @Override
        public void run() {
            removeCallbacks(this);
            doVibrate(mKeyStyle.getLongClickKeyStyle(), HapticFeedbackConstants.LONG_PRESS, true);
            doSound(mKeyStyle.getLongClickKeyStyle());
            //performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP, HapticFeedbackConstants.FLAG_IGNORE_GLOBAL_SETTING);
            if (direction != SWIPE_NONE) {
                Event ev = mKey.getEvent(direction);
                if (ev != null) mTrime.onEvent(ev);
            }
            postDelayed(this, mKeyStyle.getRepeatClickTime());
        }
    };

    public void setClickPadding(int left, int top, int right, int bottom) {
        mClick.setPadding(left, top, right, bottom);
    }


    private Bitmap maskBitmap;
    private int lastWidth, lastHeight;
    private boolean isShapeDetectionEnabled = false; // 默认关闭，提升性能

    /**
     * 设置是否开启异形形状触摸检测
     *
     * @param enabled true: 只有点在不透明区域才响应; false: 点击矩形区域均响应
     */
    public void setShapeDetectionEnabled(boolean enabled) {
        this.isShapeDetectionEnabled = enabled;
        // 如果关闭开关，建议释放内存
        if (!enabled && maskBitmap != null) {
            maskBitmap.recycle();
            maskBitmap = null;
        }
    }


    @Override
    public void setMinimumWidth(int minWidth) {
        super.setMinimumWidth(minWidth);
        keyRoot.setMinimumWidth(minWidth);
    }

    /** 仅更新玻璃触点，不拦截原有触摸事件。 */
    boolean hasLiquidGlass() {
        return keyRoot instanceof LiquidGlassFrameLayout;
    }

    void updateGlassHotspot(float x, float y) {
        if (keyRoot instanceof LiquidGlassFrameLayout) {
            ((LiquidGlassFrameLayout) keyRoot).setGlassHotspot(
                    x - keyRoot.getLeft(), y - keyRoot.getTop());
        }
    }

    @Override
    public boolean onTouchEvent(MotionEvent event) {
        if (event.getActionMasked() == MotionEvent.ACTION_DOWN
                || event.getActionMasked() == MotionEvent.ACTION_MOVE) {
            updateGlassHotspot(event.getX(), event.getY());
        }

        if (event.getAction() == MotionEvent.ACTION_DOWN) {
            // ★ 2026-10-16：任何键被按下都先收起还挂着的长按弹窗 ⇒ 等价于「点外面收起」。
            //
            // ★ 2026-10-20 修：**弹窗内部的格子**必须排除在外。
            //   弹窗格子本身也是 KeyView（见 FloatKeyboard.loadKey），以前它们按下时
            //   同样会走这里 ⇒ DOWN 的瞬间就把整个 FloatKeyboard 从宿主 removeView 掉，
            //   表现为「手指一按弹窗就没了」，而不是「点完才收」。
            //   更糟的是选中依赖「View 已移除、但 ViewGroup 的 touch target 仍指向格子对象
            //   所以 UP 还会派发」这个隐含框架行为，并不稳。
            //   现在弹窗内的格子不在这里收起，交给 FloatKeyboard.mOnPicked 在 UP 后收。
            //   （sPopupOwner == null 表示当前没有弹窗，直接跳过，正常打字零额外开销。）
            if (sPopupOwner != null && !isInPopup()) dismissActivePopup();
            // 记录触点，供按下水波涟漪用（涟漪从手指点的地方炸开）
            mDownX = event.getX();
            mDownY = event.getY();
            // ★ 2026-10-26：振动 / 声音全部走三态总闸（follow=看主题 / always=全有 / never=全关）
            doSound(mKeyStyle);
            doVibrate(mKeyStyle, HapticFeedbackConstants.KEYBOARD_TAP, false);
        }

        // A. 异形按键检测 (ACTION_DOWN)
        if (isShapeDetectionEnabled && event.getAction() == MotionEvent.ACTION_DOWN) {
            if (isPixelTransparent(event)) return false;
        }
        if (popupKeyboard != null) {
            // ★ 2026-10-16：弹窗改成「驻留 + 点按选择」后，触发它的那次手势的后续事件
            //   （MOVE/UP/CANCEL）一律吞掉 —— 既不选也不关。抬手后弹窗还在，
            //   下一次点按是**新手势**，ACTION_DOWN 会被 ViewGroup 正常派发给弹窗子 View。
            //   保留 MOVE 转发只会让「手指压在下沿的那一格」被误选（旧版就是这个毛病）。
            return true;
        }
        // ★ 2026-12-23：删除键横向滑动 = 右滑恢复被删字符 / 左滑再删（见 handleDeleteSwipe）。
        //   不依赖主题里是否配了 swipe_left/right（默认删除键只配了 send=BackSpace）。
        if (isDeleteKey() && handleDeleteSwipe(event)) return true;
        if (mKey == null || !mKey.hasSwipeEvent())
            return super.onTouchEvent(event);

        if (event.getAction() == MotionEvent.ACTION_DOWN) {
            // 请求父容器不要拦截后续的 MOVE 事件，哪怕我滑出了边界
            ViewParent parent = getParent();
            if (parent != null) {
                parent.requestDisallowInterceptTouchEvent(true);
            }
        }
        // B. 处理滑动逻辑
        if (event.getAction() == MotionEvent.ACTION_MOVE) {
            handleSwipeEvent(event);
        } else if (event.getAction() == MotionEvent.ACTION_UP || event.getAction() == MotionEvent.ACTION_CANCEL) {
            // C. 处理滑动后的上屏逻辑
            if (direction != SWIPE_NONE) {
                if (mKey.isSwipeRepeatable()) {
                    removeCallbacks(mSwipRepeatableRunnable);
                } else {
                    Event ev = mKey.getEvent(direction);
                    if (ev != null) mTrime.onEvent(ev);
                }
                // 重要：重置状态
                showPreview(false, null);
                direction = SWIPE_NONE;
                lastDirection = SWIPE_NONE;
                setPressed(false); // 手指是在外部抬起的，取消按键按下状态
                return true; // 拦截事件，防止 super 触发 onClick
            }
            // 重置状态
            lastDirection = SWIPE_NONE;
            showPreview(false, null);
            // ★★ 2026-11-22：语音键**不能**走 onUp() —— 那是「按住说话」时代的逻辑
            //   （抬手就 stop）。语音键现在是**开关式**：click 负责 start/stop 切换。
            //   以前抬手先 onUp→stop（状态变 DONE），紧接着 click 看到 isBusy()=false
            //   又 start() ⇒ 用户点一下想停止，实际却「停掉上一段 + 开新一段」，
            //   上一段的字还没定稿就被丢弃。用户实测反馈的正是这个现象。
            if (!isVoiceKey()) {
                mTrime.onUp(0);
            }
        }
        return super.onTouchEvent(event);
    }

    // 1. 定义方向常量
    public static final int SWIPE_NONE = 0;
    public static final int HINT = KeyEventType.CLICK.ordinal();
    public static final int HINT_LONG = KeyEventType.LONG_CLICK.ordinal();
    public static final int SWIPE_UP = KeyEventType.SWIPE_UP.ordinal();
    public static final int SWIPE_DOWN = KeyEventType.SWIPE_DOWN.ordinal();
    public static final int SWIPE_LEFT = KeyEventType.SWIPE_LEFT.ordinal();
    public static final int SWIPE_RIGHT = KeyEventType.SWIPE_RIGHT.ordinal();
    private int direction = 0;
    private int lastDirection = 0;
    private final KeyStyle[] mHintStyles = new KeyStyle[8];

    // ★ 2026-10-15：滑动手势触发距离（像素）。原为固定 12dp 常量 mMinPx，现支持
    //   key_swipe_travel 全局覆盖（-1=跟随代码默认 12dp）。
    private float swipeTravelPx() {
        int t = KeyboardPrefs.keySwipeTravel();
        return ThemeManager.dp2px(t >= 0 ? t : 12);
    }

    /**
     * ★ 2026-11-22：本键是不是语音键（click 是 VOICE_ASSIST）。
     * 语音键是开关式语义，抬手时不能走 onUp() 的「松手即停」。
     */
    private boolean isVoiceKey() {
        try {
            if (mKey == null) return false;
            Event click = mKey.getClick();
            return click != null && click.getCode() == android.view.KeyEvent.KEYCODE_VOICE_ASSIST;
        } catch (Throwable t) {
            return false;
        }
    }

    private void handleSwipeEvent(MotionEvent event) {
        float x = event.getX();
        float y = event.getY();
        float w = getWidth();
        float h = getHeight();

        // 1. 使用偏移量绝对值判断方向，解决“斜向滑动”的判定冲突
        float dx = (x < 0) ? -x : (x > w ? x - w : 0);
        float dy = (y < 0) ? -y : (y > h ? y - h : 0);

        // ★ 2026-10-15：key_swipe_travel（dp，-1=跟随代码默认 12dp）
        float travelPx = swipeTravelPx();
        if (dx < travelPx && dy < travelPx) {
            direction = SWIPE_NONE;
        } else if (dx > dy) {
            direction = (x < 0) ? SWIPE_LEFT : SWIPE_RIGHT;
        } else {
            direction = (y < 0) ? SWIPE_UP : SWIPE_DOWN;
        }
        // ★ 2026-12-23：删除键的左右滑留给 handleDeleteSwipe（恢复/再删），
        //   不再触发主题里原先配的 swipe_left/right（Q40 默认是 Escape/Delete）。
        //   上下滑（swipe_up/down）照旧。
        if (isDeleteKey() && (direction == SWIPE_LEFT || direction == SWIPE_RIGHT)) {
            direction = SWIPE_NONE;
        }

        if (direction != lastDirection) {
            if (direction != SWIPE_NONE) {
                // 只要进入滑动状态，就移除长按和重复按键的回调，防止误触发
                removeCallbacks(mLongClickRunnable);
                removeCallbacks(mRepeatableRunnable);

                Event ev = mKey.getEvent(direction);
                if (ev != null) {
                    showPreview(true, mHintStyles[direction] != null ? mHintStyles[direction].getSpan(ev.getLabel()) : ev.getLabel());
                    if (mKey.isSwipeRepeatable())
                        postDelayed(mSwipRepeatableRunnable, mKeyStyle.getRepeatClickTime());
                } else {
                    showPreview(false, null);
                    removeCallbacks(mSwipRepeatableRunnable);
                }
            } else {
                // 回到按键中心，恢复普通预览
                showPreview(true, mKeyStyle.getPressedStyle().getSpan(mKey.getLabel()));
                removeCallbacks(mSwipRepeatableRunnable);
            }
            lastDirection = direction;
        }
    }

    // ★ 2026-12-23：删除键横向滑动（右滑恢复被删字 / 左滑再删）。
    private boolean mDeleteSwipeActive;
    private float mDeleteSwipeAnchorX;

    /** 本键是不是删除键（click/send 解析到 KEYCODE_DEL）。 */
    private boolean isDeleteKey() {
        try {
            return mKey != null && mKey.getEvent() != null
                    && mKey.getEvent().getCode() == KeyEvent.KEYCODE_DEL;
        } catch (Throwable t) {
            return false;
        }
    }

    /**
     * 删除键横向滑动：按住删除键左右滑，按步长逐字「右滑恢复 / 左滑再删」。
     *
     * <p>规则：
     * <ul>
     *   <li>普通点按、长按连发删除完全不变（不进入本分支）。</li>
     *   <li>MOVE 横向越过一步（约 14dp）⇒ 进入滑动模式，取消长按/连发，吞掉抬手时的 click，
     *       不会额外删字；此时长按已触发的 mLongClicked 也要清掉，否则下一次点删除键会没反应。</li>
     *   <li>之后手指每向右跨一步调用 {@link TrimeService#deleteHistoryRestore()} 恢复一个字，
     *       每向左跨一步调用 {@link TrimeService#deleteHistoryRedo()} 再删一个字（可来回滑）。</li>
     * </ul>
     *
     * @return true = 本事件已被滑动逻辑消费（调用方直接 return true）
     */
    private boolean handleDeleteSwipe(MotionEvent event) {
        int action = event.getActionMasked();
        if (action == MotionEvent.ACTION_DOWN) {
            mDeleteSwipeActive = false;
            mDeleteSwipeAnchorX = event.getX();
            return false;
        }
        if (action == MotionEvent.ACTION_MOVE) {
            float x = event.getX();
            float step = Math.max(ThemeManager.dp2px(14), swipeTravelPx());
            if (!mDeleteSwipeActive) {
                if (Math.abs(x - mDeleteSwipeAnchorX) < step) return false;
                mDeleteSwipeActive = true;
                mLongClicked = false;
                removeCallbacks(mLongClickRunnable);
                removeCallbacks(mRepeatableRunnable);
                removeCallbacks(mSwipRepeatableRunnable);
                showPreview(false, null);
            }
            while (x - mDeleteSwipeAnchorX >= step) {
                mDeleteSwipeAnchorX += step;
                if (mTrime.deleteHistoryRestore()) {
                    doVibrate(mKeyStyle, HapticFeedbackConstants.KEYBOARD_TAP, true);
                    doSound(mKeyStyle);
                }
            }
            while (mDeleteSwipeAnchorX - x >= step) {
                mDeleteSwipeAnchorX -= step;
                if (mTrime.deleteHistoryRedo()) {
                    doVibrate(mKeyStyle, HapticFeedbackConstants.KEYBOARD_TAP, true);
                    doSound(mKeyStyle);
                }
            }
            return true;
        }
        if (action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL) {
            if (!mDeleteSwipeActive) return false;
            mDeleteSwipeActive = false;
            mLongClicked = false;
            removeCallbacks(mLongClickRunnable);
            removeCallbacks(mRepeatableRunnable);
            removeCallbacks(mSwipRepeatableRunnable);
            showPreview(false, null);
            setPressed(false);
            return true;   // 吞掉抬手：绝不再触发一次删除 click
        }
        return false;
    }

    private boolean isPixelTransparent(MotionEvent event) {        int x = (int) event.getX() - keyRoot.getLeft();
        int y = (int) event.getY() - keyRoot.getTop();
        int w = keyRoot.getWidth();
        int h = keyRoot.getHeight();

        // 1. 边界防御：如果触摸点在矩形外，或者 View 还没加载完，视为透明
        if (x < 0 || x >= w || y < 0 || y >= h || w <= 0 || h <= 0) {
            return true;
        }

        // 2. 只有尺寸变化时才重新绘制 Mask，节省性能
        if (maskBitmap == null || w != lastWidth || h != lastHeight) {
            // 释放旧资源
            if (maskBitmap != null) maskBitmap.recycle();

            lastWidth = w;
            lastHeight = h;

            // ALPHA_8 格式最省内存，每个像素仅占 1 字节
            maskBitmap = Bitmap.createBitmap(w, h, Bitmap.Config.ALPHA_8);
            Canvas maskCanvas = new Canvas(maskBitmap);

            Drawable bg = keyRoot.getBackground();
            if (bg instanceof TransitionDrawable) {
                Drawable tempBg = ((TransitionDrawable) bg).getDrawable(0).mutate();
                tempBg.setBounds(0, 0, w, h);
                tempBg.draw(maskCanvas);
            } else if (bg != null) {
                // 复制一份背景，防止修改原背景的 Bounds
                Drawable tempBg = bg.mutate();
                tempBg.setBounds(0, 0, w, h);
                tempBg.draw(maskCanvas);
            }
        }

        // 3. 检测像素。对于 ALPHA_8，getPixel 返回的是位移后的 Alpha 值
        // 允许一点点微弱的阴影/羽化边缘（阈值设为 10）
        return (maskBitmap.getPixel(x, y) >> 24 & 0xff) < 0x40;
    }

    public void setTextSize(int i, float size) {
        mClick.setTextSize(i, size);
    }

    public CharSequence getText() {
        return mClick.getText();
    }

    @Override
    public void setPadding(int left, int top, int right, int bottom) {
        keyRoot.setPadding(left, top, right, bottom);
    }

    public void setSingleLine(boolean b) {
        mClick.setSingleLine(b);
    }
}
