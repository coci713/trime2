/*
 * SPDX-FileCopyrightText: 2015 - 2025 Rime community
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package com.osfans.trime.keyboard;

import android.animation.Animator;
import android.content.Context;
import android.content.res.ColorStateList;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.PorterDuff;
import android.graphics.PorterDuffColorFilter;
import android.graphics.Rect;
import android.graphics.drawable.AnimationDrawable;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.RippleDrawable;
import android.graphics.drawable.TransitionDrawable;
import android.os.Build;
import android.os.Bundle;
import android.os.VibrationEffect;
import android.text.TextUtils;
import android.util.Log;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.HapticFeedbackConstants;
import android.view.KeyEvent;
import android.view.MotionEvent;
import android.view.SoundEffectConstants;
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
    private TextView mClick;
    private TextView mHint;
    private TextView mLongClick;
    private FrameLayout keyRoot;
    private String mClickText;
    /** 键面文字的原始 CharSequence（setTextSpan 传进来的，可能带 Span），换肤时用来重新渲染。 */
    private CharSequence mClickRawText;
    private TransitionDrawable transition;
    private boolean mPressed;
    private boolean mRectInvalidated;
    private boolean mSelected;
    private TextView keyPreview;
    private Animator.AnimatorListener mAnimatorListener;
    //private TextView mHintUp;
    //private TextView mHintDown;
    //private TextView mHintLeft;
    //private TextView mHintRight;
    private TextView[] mHints = new TextView[8];
    private boolean _hide_key_hint;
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
        transition = new TransitionDrawable(layers);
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
        mClick.setTextSize(TypedValue.COMPLEX_UNIT_DIP, mKeyStyle.getTextSize());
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
    public void onClick(View v) {
        if (mLongClicked) {
            mLongClicked = false;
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

        if (changed) {
            if (direction == SWIPE_NONE)
                showPreview(pressed, mClick.getText());
        }


        if (mKey != null && changed) {
            if (pressed) {
                setOnClickListener(this);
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
            return;
        }
        // 触发重构后的轻量级动画
        if (changed) {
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
            setTranslationZ(z >= 0 ? pressedZ + z : -pressedZ + z);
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
                    .setDuration(100)
                    .setInterpolator(FAST_OUT_SLOW_IN)
                    .start();
            // 如果遮罩背景是可播放的动画 (如 Frame Animation)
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
            }
        } else {
            // 抬起特效：淡出并隐藏
            mMaskView.animate()
                    .alpha(0f)
                    .setDuration(150)
                    .withEndAction(new Runnable() {
                        @Override
                        public void run() {
                            setTranslationZ(0);
                            mMaskView.setVisibility(GONE);
                            // 停止帧动画
                            Drawable bg = mMaskView.getBackground();
                            if (bg instanceof AnimationDrawable) {
                                ((AnimationDrawable) bg).stop();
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
        applyStateAnimation(selected);
        if (!selected && transition != null)
            transition.resetTransition();
    }

    private void applyStateAnimation(boolean isPressed) {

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
                .setDuration(isPressed ? 55 : 50)
                .setInterpolator(FAST_OUT_SLOW_IN)
                .start();


        // 2. 背景过渡动画
        if (transition != null) {
            if (isPressed) {
                transition.startTransition(50);
            } else {
                transition.reverseTransition(50);
            }
        } else {
            Drawable bg = keyRoot.getBackground();
            if (bg instanceof GradientDrawable) {
                int dColor = isPressed ? mPressedStyle.getBackgroundColor(0xffaaaaaa)
                        : mKeyStyle.getBackgroundColor();
                ((GradientDrawable) bg).setColor(dColor);
            }
        }
        updateTextColor(mClick, isPressed, mKeyStyle);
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
        if (!mInKeyboard)
            return;
        if (mKey == null)
            return;
        if (keyPreview == null)
            return;
        if (!isPressed) {
            keyPreview.animate().cancel();
            keyPreview.setVisibility(GONE);
            return;
        }
        if (text != null) {
            keyPreview.setText(text);
        } else {
            keyPreview.setVisibility(GONE);
            return;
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
        KeyStyle previewStyle = mKeyStyle.getKeyStyle("preview", mKeyStyle);
        keyPreview.animate()
                .scaleX(previewStyle.getScaleX())
                .scaleY(previewStyle.getScaleY())
                .translationZ(1)
                .translationY(-previewStyle.getHeight(getHeight()) * previewStyle.getScaleY() * 1.01f)
                .translationX(0)
                .setDuration(100)
                .alpha(1.f)
                .setInterpolator(FAST_OUT_SLOW_IN)
                //.setListener(mAnimatorListener)
                .start();
    }

    private void updateTextColor(TextView view, boolean isPressed, KeyStyle style) {
        if (view == null)
            return;
        view.setTextColor(isPressed ? style.getPressedStyle().getTextColor() : style.getTextColor());
    }

    @Override
    protected void onAttachedToWindow() {
        super.onAttachedToWindow();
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
        if (keyPreview != null) {
            keyPreview.animate().cancel();
            keyPreview.setVisibility(GONE);
        }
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
            if (bg instanceof android.graphics.drawable.AnimationDrawable) {
                ((android.graphics.drawable.AnimationDrawable) bg).stop();
            }
        }
        // 1. 停止并取消所有正在运行的属性动画，释放引用
        if (keyRoot != null) {
            keyRoot.animate().cancel();
        }
        if (keyPreview != null) {
            keyPreview.animate().cancel();
            keyPreview.setVisibility(GONE);
        }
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
        // 视图销毁时释放内存
        if (maskBitmap != null) {
            maskBitmap.recycle();
            maskBitmap = null;
        }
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
        setVisibility(text != null ? VISIBLE : INVISIBLE);
        mClick.setText(mKeyStyle.getSpan(text));
        mClick.setSingleLine(false);
        mClick.setMaxLines(4);
        mClick.setEllipsize(TextUtils.TruncateAt.END);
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
        setVisibility(VISIBLE);
        mClick.setText(mKeyStyle.getSpan(text));
        mClick.setSingleLine(false);
        setContentDescription(text);
    }

    public void setClickText(String text) {
        mClickText = text;
        setVisibility(text != null ? VISIBLE : INVISIBLE);
        mClick.setText(mKeyStyle.getSpan(text));
        if (text != null)
            mClick.setSingleLine(!text.contains("/n"));
        setOnClickListener(this);
        setContentDescription(text);
    }


    public void setLongClickText(String text) {
        if (mLongClick == null) {
            // 初始化 LongClick TextView
            if (!mKeyStyle.hasKey("long_click"))
                return;
            KeyStyle mLongClickStyle = mKeyStyle.getLongClickKeyStyle();
            mHintStyles[HINT_LONG] = mLongClickStyle;
            if (!mLongClickStyle.isShow())
                return;
            mLongClick = new TightTextView(getContext());
            //mLongClick.setBackgroundColor(0xff0000ff);
            mHints[HINT_LONG] = mLongClick;

            mLongClick.setIncludeFontPadding(true);
            mLongClick.setSingleLine(true);
            mLongClick.setVisibility(View.VISIBLE);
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

        mLongClick.setVisibility(text != null ? VISIBLE : GONE);
        mLongClick.setText(mKeyStyle.getLongClickKeyStyle().getSpan(text));
        //mLongClick.postInvalidate();
    }

    public void setHintText(String text) {
        if (mHint == null) {
            // 初始化 Hint TextView
            if (!mKeyStyle.hasKey("hint"))
                return;
            KeyStyle mHintStyle = mKeyStyle.getHintKeyStyle();
            mHintStyles[HINT] = mHintStyle;
            if (!mHintStyle.isShow())
                return;
            if (!mHintStyle.isShow())
                return;
            mHint = new TightTextView(getContext());
            mHints[HINT] = mHint;
            mHint.setIncludeFontPadding(true);
            mHint.setSingleLine(true);
            mHint.setVisibility(View.VISIBLE);
            mHint.setTextSize(TypedValue.COMPLEX_UNIT_DIP, mHintStyle.getTextSize(8));
            mHint.setTextColor(mHintStyle.getTextColor());
            mHint.setTypeface(mHintStyle.getFont());
            mHint.setTranslationX(mHintStyle.getSize("offset_x", 0));
            mHint.setTranslationY(mHintStyle.getSize("offset_y", 0));
            keyRoot.addView(mHint, new FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, mHintStyle.getGravity(Gravity.BOTTOM | Gravity.CENTER)));
            mHint.setGravity(mHintStyle.getGravity(Gravity.BOTTOM | Gravity.CENTER));
        }

        mHint.setVisibility(text != null ? VISIBLE : GONE);
        mHint.setText(mKeyStyle.getHintKeyStyle().getSpan(text));
        //mHint.postInvalidate();
    }

    @Keep
    public void setTextColor(int color) {
        mClick.setTextColor(color);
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
        if (Config.is_hide_key_hint() == _hide_key_hint)
            return;
        _hide_key_hint = Config.is_hide_key_hint();
        if (Config.is_hide_key_hint()) {
            for (TextView hint : mHints) {
                if (hint != null)
                    hint.setVisibility(GONE);
            }
        } else {
            for (TextView hint : mHints) {
                if (hint != null)
                    hint.setVisibility(VISIBLE);
            }
        }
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
        keyRoot = new FrameLayout(getContext());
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
        layers[0] = mKeyStyle.getBackground();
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
        //}


        // 初始化 Click TextView
        mClick = new TextView(getContext());
        mClick.setIncludeFontPadding(false);
        mClick.setSingleLine(true);
        mClick.setTextSize(TypedValue.COMPLEX_UNIT_DIP, mKeyStyle.getTextSize());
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
        if (mKeyStyle.hasKey("preview")) {
            KeyStyle previewStyle = mKeyStyle.getKeyStyle("preview", mKeyStyle);
            keyPreview = new TextView(getContext());
            keyPreview.setIncludeFontPadding(true);

            // 关键修复 2：如果背景是自定义绘制的，强制设置轮廓提供者以产生阴影
            keyPreview.setOutlineProvider(ViewOutlineProvider.BACKGROUND);
            keyPreview.setClipToOutline(false); // 允许阴影溢出边界绘制
            keyPreview.setBackground(previewStyle.getBackground());
            keyPreview.setVisibility(GONE);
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
            addView(keyPreview, new LayoutParams(previewStyle.getWidth(ViewGroup.LayoutParams.MATCH_PARENT), previewStyle.getHeight(ViewGroup.LayoutParams.MATCH_PARENT), Gravity.CENTER));
        }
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
            Drawable maskBg = mMaskStyle.getBackground(0);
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
        if (!TextUtils.isEmpty(longClick)) setLongClickText(longClick);

        String hint = mKey.getHint();
        if (!TextUtils.isEmpty(hint)) setHintText(hint);
        setContentDescription(mKey.getDescription());
        KeyStyle mHintKeyStyle = mKeyStyle.getHintKeyStyle();

        String ev = mKey.getHint(SWIPE_UP);
        if (ev != null) {
            if (mHintKeyStyle.hasKey("up")) {
                KeyStyle ht = mHintKeyStyle.getKeyStyle("up", mHintKeyStyle);
                mHintStyles[SWIPE_UP] = ht;
                if (mHints[SWIPE_UP] != null)
                    mHints[SWIPE_UP].setText(ht.getSpan(ev));
                else
                    mHints[SWIPE_UP] = addHint(ev, Gravity.TOP, ht);
            } else {
                mHintStyles[SWIPE_UP] = mHintKeyStyle;
            }
        }
        ev = mKey.getHint(SWIPE_DOWN);
        if (ev != null) {
            if (mHintKeyStyle.hasKey("down")) {
                KeyStyle ht = mHintKeyStyle.getKeyStyle("down", mHintKeyStyle);
                mHintStyles[SWIPE_DOWN] = ht;
                if (mHints[SWIPE_DOWN] != null)
                    mHints[SWIPE_DOWN].setText(ht.getSpan(ev));
                else
                    mHints[SWIPE_DOWN] = addHint(ev, Gravity.BOTTOM, ht);
            } else {
                mHintStyles[SWIPE_DOWN] = mHintKeyStyle;
            }
        }
        ev = mKey.getHint(SWIPE_LEFT);
        if (ev != null) {
            if (mHintKeyStyle.hasKey("left")) {
                KeyStyle ht = mHintKeyStyle.getKeyStyle("left", mHintKeyStyle);
                mHintStyles[SWIPE_LEFT] = ht;
                if (mHints[SWIPE_LEFT] != null)
                    mHints[SWIPE_LEFT].setText(ht.getSpan(ev));
                else
                    mHints[SWIPE_LEFT] = addHint(ev, Gravity.LEFT, ht);
            } else {
                mHintStyles[SWIPE_LEFT] = mHintKeyStyle;
            }
        }
        ev = mKey.getHint(SWIPE_RIGHT);
        if (ev != null) {
            if (mHintKeyStyle.hasKey("right")) {
                KeyStyle ht = mHintKeyStyle.getKeyStyle("right", mHintKeyStyle);
                mHintStyles[SWIPE_RIGHT] = ht;
                if (mHints[SWIPE_RIGHT] != null)
                    mHints[SWIPE_RIGHT].setText(ht.getSpan(ev));
                else
                    mHints[SWIPE_RIGHT] = addHint(ev, Gravity.RIGHT, ht);
            } else {
                mHintStyles[SWIPE_RIGHT] = mHintKeyStyle;
            }
        }
    }

    private TextView addHint(String label, int g, KeyStyle mHintStyle) {
        if (!mHintStyle.isShow())
            return null;
        TextView hint = (g == Gravity.TOP || g == Gravity.BOTTOM) ? new TightTextView(getContext()) : new TextView(getContext());
        hint.setIncludeFontPadding(true);
        hint.setText(mHintStyle.getSpan(label));
        hint.setSingleLine(true);
        hint.setVisibility(View.VISIBLE);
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
            if (mKeyStyle.getLongClickKeyStyle().isVibrationEnabled()) {
                VibrationEffect ve = mKeyStyle.getLongClickKeyStyle().getVibrationEffect();
                if (ve != null) {
                    ThemeManager.vibrate(ve);
                } else {
                    boolean ret = performHapticFeedback(
                            HapticFeedbackConstants.LONG_PRESS,
                            HapticFeedbackConstants.FLAG_IGNORE_GLOBAL_SETTING
                    );
                }
            }
            if (mKeyStyle.getLongClickKeyStyle().isSoundEnabled()) {
                int sound = mKeyStyle.getLongClickKeyStyle().getSoundEffect();
                if (sound > 0) {
                    ThemeManager.play(sound);
                } else {
                    playSoundEffect(SoundEffectConstants.CLICK);
                }
            }
            //performHapticFeedback(
            //        HapticFeedbackConstants.LONG_PRESS,
            //        HapticFeedbackConstants.FLAG_IGNORE_GLOBAL_SETTING
            //);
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
            // ★ 2026-10-15：vibrate_on_key_repeat 全局开关（开=强制启用）
            boolean vib = KeyboardPrefs.vibrateOnKeyRepeat()
                    || mKeyStyle.getLongClickKeyStyle().isVibrationEnabled();
            boolean snd = KeyboardPrefs.soundOnKeyPress()
                    || mKeyStyle.getLongClickKeyStyle().isSoundEnabled();
            if (vib) {
                VibrationEffect ve = mKeyStyle.getLongClickKeyStyle().getVibrationEffect();
                if (ve != null) {
                    ThemeManager.vibrate(ve);
                } else {
                    boolean ret = performHapticFeedback(
                            HapticFeedbackConstants.LONG_PRESS,
                            HapticFeedbackConstants.FLAG_IGNORE_GLOBAL_SETTING
                    );
                }
            }
            if (snd) {
                int sound = mKeyStyle.getLongClickKeyStyle().getSoundEffect();
                if (sound > 0) {
                    ThemeManager.play(sound);
                } else {
                    playSoundEffect(SoundEffectConstants.CLICK);
                }
            }
            //performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP, HapticFeedbackConstants.FLAG_IGNORE_GLOBAL_SETTING);
            onClick(KeyView.this);
            postDelayed(this, mKeyStyle.getRepeatClickTime());
        }
    };

    private final Runnable mSwipRepeatableRunnable = new Runnable() {
        @Override
        public void run() {
            removeCallbacks(this);
            if (mKeyStyle.getLongClickKeyStyle().isVibrationEnabled()) {
                VibrationEffect ve = mKeyStyle.getLongClickKeyStyle().getVibrationEffect();
                if (ve != null) {
                    ThemeManager.vibrate(ve);
                } else {
                    boolean ret = performHapticFeedback(
                            HapticFeedbackConstants.LONG_PRESS,
                            HapticFeedbackConstants.FLAG_IGNORE_GLOBAL_SETTING
                    );
                }
            }
            if (mKeyStyle.getLongClickKeyStyle().isSoundEnabled()) {
                int sound = mKeyStyle.getLongClickKeyStyle().getSoundEffect();
                if (sound > 0) {
                    ThemeManager.play(sound);
                } else {
                    playSoundEffect(SoundEffectConstants.CLICK);
                }
            }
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

    @Override
    public boolean onTouchEvent(MotionEvent event) {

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
            // ★ 2026-10-15：sound_on_keypress / vibrate_on_key_press 全局开关 = 强制启用（开=无视样式强制有）
            if (KeyboardPrefs.soundOnKeyPress() || mKeyStyle.isSoundEnabled()) {
                int sound = mKeyStyle.getSoundEffect();
                if (sound > 0) {
                    ThemeManager.play(sound);
                } else {
                    playSoundEffect(SoundEffectConstants.CLICK);
                }
            }
            boolean vibrate = KeyboardPrefs.vibrateOnKeyPress() || mKeyStyle.isVibrationEnabled();
            if (vibrate) {
                VibrationEffect ve = mKeyStyle.getVibrationEffect();
                if (ve != null) {
                    ThemeManager.vibrate(ve);
                } else {
                    boolean ret = performHapticFeedback(
                            HapticFeedbackConstants.KEYBOARD_TAP,
                            HapticFeedbackConstants.FLAG_IGNORE_GLOBAL_SETTING
                    );
                }
            }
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
            mTrime.onUp(0);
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

    private boolean isPixelTransparent(MotionEvent event) {
        int x = (int) event.getX() - keyRoot.getLeft();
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
