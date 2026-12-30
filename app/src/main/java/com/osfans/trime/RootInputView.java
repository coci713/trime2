/*
 * SPDX-FileCopyrightText: 2015 - 2026 Rime community
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package com.osfans.trime;

import android.annotation.SuppressLint;
import android.content.Context;
import android.graphics.RectF;
import android.graphics.Matrix;
import android.graphics.drawable.Drawable;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.text.TextUtils;
import android.util.Log;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewConfiguration;
import android.view.ViewGroup;
import android.view.ViewParent;
import android.view.Window;
import android.view.WindowInsets;
import android.view.animation.AccelerateInterpolator;
import android.view.animation.DecelerateInterpolator;
import android.view.animation.OvershootInterpolator;
import android.view.inputmethod.CursorAnchorInfo;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.TextView;

import androidx.annotation.NonNull;
import androidx.core.view.ViewCompat;
import androidx.core.view.WindowInsetsCompat;

import com.osfans.trime.candidate.CandidateView;
import com.osfans.trime.candidate.CandidatesManager;
import com.osfans.trime.candidate.ExpandedCandidateView;
import com.osfans.trime.core.CandidateItem;
import com.osfans.trime.core.Rime;
import com.osfans.trime.enums.WindowsPositionType;
import com.osfans.trime.keyboard.ClipboardKeyboardView;
import com.osfans.trime.keyboard.FloatKeyboard;
import com.osfans.trime.keyboard.KeyView;
import com.osfans.trime.keyboard.KeyboardView;
import com.osfans.trime.keyboard.LiquidGlassFrameLayout;
import com.osfans.trime.keyboard.KeyPreviewLayer;
import com.osfans.trime.keyboard.KeyboardEffectsView;
import com.osfans.trime.keyboard.MenuKeyboardView;
import com.osfans.trime.keyboard.AiHandwritingView;
import com.osfans.trime.keyboard.SymbolsKeyboardView;
import com.osfans.trime.theme.Style;
import com.osfans.trime.theme.ThemeManager;
import com.osfans.trime.util.Function;
import com.osfans.trime.ui.ImeNavigationBackground;
import com.osfans.trime.ui.ImeBackgroundBlur;
import com.osfans.trime.ui.RoundedLayout;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;

public class RootInputView extends FrameLayout implements KeyPreviewLayer.Host {

    // 2. 成员变量 - UI 根布局与框架
    private RoundedLayout.Linear mRoot;
    private KeyPreviewLayer mPreviewLayer;
    private KeyboardEffectsView mKeyboardEffects;
    private LinearLayout mInputViewRoot;
    private FrameLayout mLeftLayout;
    private FrameLayout mRightLayout;
    private KeyView mLeftButton;
    private KeyView mRightButton;

    // 成员变量 - 核心组件视图
    private CandidateView mCandidateView;
    private InputView mInputView;
    /** ★ 2026-12-06：缓存键盘键区宽高（键盘根容器 GONE 期间 getWidth/getHeight 会归零，弹出动画靠缓存值）。 */
    private int mKbW = 0;
    private int mKbH = 0;
    /** ★ 2026-12-06：当前是否有一个 toolbar 面板挂在 mCenterLayout 下层（关闭时需等键盘弹出动画结束再移除）。 */
    private boolean mPanelInCenter = false;
    /** ★ 2026-12-06：正在跑的键盘 clip 动画（切换方向时先 cancel，避免 onAnimationEnd 互相打架）。 */
    private android.animation.ValueAnimator mKbAnim;
    /** ★ 2026-12-08：计算器「悬浮显示屏」的 tag，由主题脚本 {@code scripts/calc_open.lua} 设置。
     *  <p>它是 {@code mCenterLayout} 里的**常驻悬浮层**（不是面板，靠负 translationY 浮在键盘上方），
     *  由 calc_key.lua 按键时 setText、退出时主动 removeView。
     *  <p>⚠️ {@link #removeStrayCustomViews()} 的 mCenterLayout 清扫必须放行它，否则计算器
     *  一打开显示屏就被当成「残留面板」删掉 ⇒ 用户看到的「计算器看不到输出」。 */
    private static final String TAG_CALC_DISPLAY = "calc_disp_float";
    /** ★ 2026-12-06：关闭动画进行中、尚未从视图树摘掉的面板（动画结束或下次 showCustomView 时摘）。 */
    private View mClosingPanel;
    private ExpandedCandidateView mExpandedCandidateView;
    private SymbolsKeyboardView mSymbolsKeyboardView;
    private Composition mPreedit;
    private RoundedLayout.Text mCloud;
    /** ★ 2026-11-22：录音中的波形指示（键盘顶部居中的一排胶囊）。 */
    private VoiceWaveView mVoiceWave;
    private com.osfans.trime.cloud.CloudCandidateView mOnlineCandidates;
    private final android.view.ViewTreeObserver.OnPreDrawListener mPositionOnline = () -> { positionOnlineCandidates(); return true; };
    private RoundedLayout.Frame mCenterLayout;
    private final RectF mResizeCenter = new RectF(), mResizeRoot = new RectF();
    private final Matrix mResizeMatrix = new Matrix();
    private View mCustomView;
    private MenuKeyboardView mMenuView;
    private AiHandwritingView mAiHandwritingView;
    private final TrimeService mService;
    private volatile boolean mDisposed;
    private boolean mShowExtractedCandidatesView;
    private final Handler mHandler = new Handler(Looper.getMainLooper());
    private ClipboardKeyboardView mClipboardKeyboardView;
    private int mStartIdx = 0;
    private int mCompositionMinLength;
    private RectF mPopupRectF = new RectF();
    private WindowsPositionType winPos = WindowsPositionType.FIXED;
    private int winX;
    private int winY;
    private int mMaxWidth;

    // ===== ★ 2026-12-01：实体键盘候选栏模式（移植自上游 1cd15d3，精简）=====
    // 实体键盘连接时只显示候选栏+工具栏，不弹虚拟键盘；候选控件从键盘容器搬到 mHardwareBar。
    private boolean mCandidatesOnly;
    private boolean mSoftNavigationActive;
    private int mOriginalNavigationBarColor;
    private ImeNavigationBackground mNavigationBackground;
    private ImeBackgroundBlur mBackgroundBlur;
    private FrameLayout mHardwareBar;
    private int mSoftCandidateVisibility = View.VISIBLE;
    private int mBottomInset;
    private boolean mCursorAnchorValid;
    private boolean mRepositionAfterLayout;
    private final int[] mScreenLocation = new int[2];
    private Runnable mRepositionPreedit;
    /** 候选栏跟随输入框时的额外间距（dp），正值表示候选栏离输入框更远。 */
    private int mHardwareBarOffsetY;
    /** ★ 2026-12-02：定位重入保护。onLayout / 光标回调互相触发时避免无限递归。 */
    private boolean mPositioning;
    /** ★ 2026-12-02：光标回调合并开关，同一帧内多次 CursorAnchorInfo 只定位一次。 */
    private boolean mPositionPending;
    private final Runnable mPositionRunnable = new Runnable() {
        @Override
        public void run() {
            mPositionPending = false;
            positionHardwareBar();
        }
    };
    // ===== ★ 2026-12-02：候选栏定位的调用合并 =====
    // onLayout / 光标回调都会触发定位，同一帧内合并成一次，避免逐帧重排。

    public RootInputView(@NonNull Context context) {
        super(context);
        mService = context instanceof TrimeService ? (TrimeService) context : TrimeService.getInstance();
        initView(context);
        //setFitsSystemWindows(false);
    }

    private boolean isActive() {
        return !mDisposed && mService != null && TrimeService.getInstance() == mService;
    }

    /** 服务销毁不等同于 View 暂时离开窗口；这里只在服务真正销毁时调用。 */
    public void dispose() {
        if (mAiHandwritingView != null) { mAiHandwritingView.dispose(); mAiHandwritingView = null; }
        if (mKeyboardEffects != null) { mKeyboardEffects.dispose(); mKeyboardEffects = null; }
        if (mBackgroundBlur != null) { mBackgroundBlur.dispose(); mBackgroundBlur = null; }
        if (mPreedit != null) mPreedit.disposeBackgroundBlur();
        if (mCloud != null) mCloud.disposeBackgroundBlur();
        if (mOnlineCandidates != null) mOnlineCandidates.disposeBackgroundBlur();
        if (mPreviewLayer != null) {
            mPreviewLayer.clear();
            if (mPreviewLayer.getParent() instanceof ViewGroup)
                ((ViewGroup) mPreviewLayer.getParent()).removeView(mPreviewLayer);
            mPreviewLayer = null;
        }
        if(mMenuView!=null)mMenuView.dispose();
        updateNavigationBar(false);
        mDisposed = true;
        mHandler.removeCallbacksAndMessages(null);
    }

    @Override
    protected void onMeasure(int widthMeasureSpec, int heightMeasureSpec) {
        // Window metrics can still describe the previous rotation while this view is rebuilt.
        // The host's measure is authoritative, including split-screen and side system insets.
        if(MeasureSpec.getMode(widthMeasureSpec)!=MeasureSpec.UNSPECIFIED&&mCenterLayout!=null){
            int available=Math.max(0,MeasureSpec.getSize(widthMeasureSpec)-getPaddingLeft()-getPaddingRight());
            if(available>0){
                mMaxWidth=available;
                int width=mService.getWidth(available);
                ViewGroup.LayoutParams lp=mCenterLayout.getLayoutParams();
                if(lp.width!=width){lp.width=width;mCenterLayout.setLayoutParams(lp);}
                // ★ 本地悬浮模式用 setX/setY + 缩放，位置边界由 initView 的 scale 感知逻辑负责。
                if(!Config.isFloatMode()) mCenterLayout.setTranslationX(0);
            }
        }
        try {
            super.onMeasure(widthMeasureSpec, heightMeasureSpec);
        } catch (Exception e) {
            e.printStackTrace();
            //setMeasuredDimension(TrimeService.getInstance().getWidth(),TrimeService.getInstance().getHeight());
        }
    }

    @SuppressLint({"ClickableViewAccessibility", "AppCompatCustomView"})
    private void initView(@NonNull Context context) {
        if (!isActive()) return;
        if (mAiHandwritingView != null) { mAiHandwritingView.dispose(); mAiHandwritingView = null; }
        if (mKeyboardEffects != null) { mKeyboardEffects.dispose(); mKeyboardEffects = null; }
        if (mBackgroundBlur != null) { mBackgroundBlur.dispose(); mBackgroundBlur = null; }
        if (mPreedit != null) mPreedit.disposeBackgroundBlur();
        if (mCloud != null) mCloud.disposeBackgroundBlur();
        if (mOnlineCandidates != null) mOnlineCandidates.disposeBackgroundBlur();
        if (mPreviewLayer != null) {
            mPreviewLayer.clear();
            if (mPreviewLayer.getParent() instanceof ViewGroup)
                ((ViewGroup) mPreviewLayer.getParent()).removeView(mPreviewLayer);
        }
        setSelected(false);
        if(mMenuView!=null)mMenuView.dispose();
        mMenuView=null;
        boolean candidatesOnly = mCandidatesOnly;
        mCandidatesOnly = false;
        mHardwareBar = null;
        mMaxWidth = mService.getMaxWidth();
        boolean floatMode = Config.isFloatMode();
        setClipChildren(false);
        setClipToPadding(false);
        // Style.hasKey checks only this table's raw fields. Composition can be
        // inherited from the theme main.lua, so inspect the resolved value.
        mHasComposition = ThemeManager.getStyle().get("composition").istable();
        mCompositionMinLength = ThemeManager.getStyle().getStyle("composition").getInt("min_length");

        mShowExtractedCandidatesView = false;
        mExpandedCandidateView = null;
        mClipboardKeyboardView = null;
        mCustomView = null;
        // ★★ 2026-10-10 本地定制：保留符号面板缓存，不被主题切换清掉。
        //   同文用 ResidentWindow 实现这个效果；中文2 用"常驻视图"模拟——
        //   首次构建后一直留在 mCenterLayout 里，主题切换只重建 InputView 部分，
        //   符号面板复用已有的实例，不再重复 build。
        // if (mSymbolsKeyboardView == null) { /* 保留已有实例 */ } else { mSymbolsKeyboardView = null; }
        TrimeService trime = TrimeService.getInstance();

        // ★ 2026-11-04：浮动态下候选栏整条可拖（用户：只有收起键能拖，其他地方不行）。
        //   用 onInterceptTouchEvent 在候选栏区域（顶部 candidateHeight）检测：按下移动超过
        //   touch slop 才拦截（拖动），否则不拦截（候选词选词/按钮点击正常）。
        //   按键区（y > candidateHeight）一律不拦截 ⇒ 滑动上符/打字不受影响。
        //   ⚠️ 收起键自己的 onTouch 在 floatMode 下已让路（onTouch 开头 return false），
        //     拖动统一由这里接管，避免两套拖动逻辑打架。
        mRoot = floatMode ? new RoundedLayout.Linear(context) {
            private float mDownX, mDownY, mLastX, mLastY, mStartTX, mStartTY;
            private boolean mDragging = false;
            private final int mSlop = ViewConfiguration.get(context).getScaledTouchSlop();

            @Override
            public boolean onInterceptTouchEvent(MotionEvent ev) {
                if (!Config.isFloatMode()) return super.onInterceptTouchEvent(ev);
                switch (ev.getActionMasked()) {
                    case MotionEvent.ACTION_DOWN:
                        mDragging = false;
                        mDownX = ev.getRawX();
                        mDownY = ev.getRawY();
                        if (ev.getY() <= ThemeManager.getCandidateHeight()) {
                            mLastX = mDownX;
                            mLastY = mDownY;
                            mStartTX = getTranslationX();
                            mStartTY = getTranslationY();
                        } else {
                            mDownY = -1; // 非候选栏区域：不参与拖动
                        }
                        return false;
                    case MotionEvent.ACTION_MOVE:
                        if (mDownY < 0) return false;
                        if (!mDragging) {
                            float dx = ev.getRawX() - mDownX;
                            float dy = ev.getRawY() - mDownY;
                            if (Math.abs(dx) > mSlop || Math.abs(dy) > mSlop) {
                                mDragging = true;
                                mLastX = ev.getRawX();
                                mLastY = ev.getRawY();
                                return true; // 开始拦截，交给 onTouchEvent 拖动
                            }
                            return false;
                        }
                        return true;
                }
                return super.onInterceptTouchEvent(ev);
            }

            @Override
            public boolean onTouchEvent(MotionEvent ev) {
                if (mDragging) {
                    switch (ev.getActionMasked()) {
                        case MotionEvent.ACTION_MOVE:
                            setTranslationX(mStartTX + ev.getRawX() - mLastX);
                            setTranslationY(mStartTY + ev.getRawY() - mLastY);
                            return true;
                        case MotionEvent.ACTION_UP:
                        case MotionEvent.ACTION_CANCEL:
                            Config.setFloatModeX((int) getTranslationX());
                            Config.setFloatModeY((int) getTranslationY());
                            mDragging = false;
                            mDownY = -1;
                            return true;
                    }
                }
                return super.onTouchEvent(ev);
            }
        } : new RoundedLayout.Linear(context);
        mRoot.roundedClip().configure(ThemeManager.getStyle());

        mRoot.setClipChildren(false);
        mRoot.setClipToPadding(false);
        mRoot.setOrientation(LinearLayout.HORIZONTAL);
        // 悬浮优先：单手 + 悬浮同时开时不挂单手左右布局（否则 mRoot 里多两个 0 宽子视图、宽度也按单手算）。
        if (Config.isSmallMode() && !floatMode) {
            mLeftLayout = new FrameLayout(context);
            mLeftLayout.setVisibility(View.GONE);
            mRightLayout = new FrameLayout(context);
            mRightLayout.setVisibility(View.GONE);

            mLeftButton = new KeyView(context, ThemeManager.getStyle().getStyle("toolbar").getKeyStyle());
            mLeftButton.setText("◀");
            mLeftButton.setContentDescription("显示在左侧");
            mLeftLayout.addView(mLeftButton, new FrameLayout.LayoutParams(ThemeManager.getCandidateHeight(), ThemeManager.getCandidateHeight(), Gravity.CENTER | Gravity.RIGHT));
            mLeftButton.setOnClickListener(new OnClickListener() {
                @Override
                public void onClick(View v) {
                    mLeftLayout.setVisibility(GONE);
                    mRightLayout.setVisibility(VISIBLE);
                    Config.setSmallModeGravity(Gravity.LEFT);
                }
            });
            mLeftButton.setOnLongClickListener(new OnLongClickListener() {
                @Override
                public boolean onLongClick(View v) {
                    setSelected(true);
                    return true;
                }
            });
            mLeftButton.setOnTouchListener(new OnTouchListener() {
                private float mWidth;
                private int mLastW;
                private float mLastX;

                @Override
                public boolean onTouch(View v, MotionEvent event) {
                    switch (event.getActionMasked()) {
                        case MotionEvent.ACTION_DOWN:
                            mLastX = event.getRawX();
                            mLastW = mCenterLayout.getWidth();
                            mWidth = mLastW;
                            break;
                        case MotionEvent.ACTION_MOVE:
                            if (isSelected()) {
                                float x = event.getRawX();
                                mWidth = clampKeyboardWidth(mLastW - (x - mLastX), mMaxWidth);
                                mCenterLayout.setScaleX(mWidth / mLastW);
                                mCenterLayout.setTranslationX(-(mWidth - mLastW) / 2);
                                mLeftButton.setTranslationX(-(mWidth - mLastW));
                                updateResizeClipping(0);
                            }
                            break;
                        case MotionEvent.ACTION_UP:
                        case MotionEvent.ACTION_CANCEL:
                            if (isSelected()) {
                                Config.setSmallModeWidth((int) mWidth);
                                setSelected(false);
                                setTheme(Config.getTheme());
                            }
                            break;
                    }
                    return false;
                }
            });

            mRightButton = new KeyView(context, ThemeManager.getStyle().getStyle("toolbar").getKeyStyle());
            mRightButton.setText("▶");
            mRightButton.setContentDescription("显示在右侧");
            mRightLayout.addView(mRightButton, new FrameLayout.LayoutParams(ThemeManager.getCandidateHeight(), ThemeManager.getCandidateHeight(), Gravity.CENTER | Gravity.LEFT));
            mRightButton.setOnClickListener(new OnClickListener() {
                @Override
                public void onClick(View v) {
                    mRightLayout.setVisibility(GONE);
                    mLeftLayout.setVisibility(VISIBLE);
                    Config.setSmallModeGravity(Gravity.RIGHT);
                }
            });

            mRightButton.setOnLongClickListener(new OnLongClickListener() {
                @Override
                public boolean onLongClick(View v) {
                    setSelected(true);
                    return true;
                }
            });
            mRightButton.setOnTouchListener(new OnTouchListener() {
                private float mWidth;
                private int mLastW;
                private float mLastX;

                @Override
                public boolean onTouch(View v, MotionEvent event) {
                    switch (event.getActionMasked()) {
                        case MotionEvent.ACTION_DOWN:
                            mLastX = event.getRawX();
                            mLastW = mCenterLayout.getWidth();
                            mWidth = mLastW;
                            break;
                        case MotionEvent.ACTION_MOVE:
                            if (isSelected()) {
                                float x = event.getRawX();
                                mWidth = clampKeyboardWidth(mLastW + (x - mLastX), mMaxWidth);
                                mCenterLayout.setScaleX(mWidth / mLastW);
                                mCenterLayout.setTranslationX((mWidth - mLastW) / 2);
                                mRightButton.setTranslationX((mWidth - mLastW));
                                updateResizeClipping(0);
                            }
                            break;
                        case MotionEvent.ACTION_UP:
                        case MotionEvent.ACTION_CANCEL:
                            if (isSelected()) {
                                Config.setSmallModeWidth((int) mWidth);
                                setSelected(false);
                                setTheme(Config.getTheme());
                            }
                            break;
                    }
                    return false;
                }
            });
        }


        mCenterLayout = new RoundedLayout.Frame(context);
        boolean singleHand = Config.isSmallMode() && !floatMode;
        if (singleHand) mCenterLayout.roundedClip().configure(ThemeManager.getStyle());
        mCenterLayout.setClipChildren(false);
        mCenterLayout.setClipToPadding(false);
        if (singleHand)
            mRoot.addView(mLeftLayout, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ThemeManager.getContentHeight(), 1));
        mRoot.addView(mCenterLayout, new LinearLayout.LayoutParams(trime.getWidth(), ThemeManager.getContentHeight()));
        if (singleHand)
            mRoot.addView(mRightLayout, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ThemeManager.getContentHeight(), 1));

        mInputViewRoot = new LinearLayout(context);
        mInputViewRoot.setClipChildren(false);
        mInputViewRoot.setClipToPadding(false);
        mInputViewRoot.setOrientation(LinearLayout.VERTICAL);
        mCenterLayout.addView(mInputViewRoot, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        mCandidateView = new CandidateView(context);
        Boolean normalAsciiMode = mInputView == null ? null : mInputView.getNormalAsciiMode();
        mInputView = new InputView(context, mService.getInitialKeyboard(), normalAsciiMode);
        // ★★ 2026-10-10 本地定制：每次主题切换重建 InputView 后，自动预建符号面板，
        //   保证首次打开「更多/☻」时直接走 cache-hit，不闪卡顿。
        //   ★★ 2026-10-25：改成 **post 到主线程空闲** 再建。实测符号面板的首次
        //   measure/layout 要 ~1.4s（20 个 tab 的 ViewPager2 + 首屏/相邻页几十个符号键），
        //   同步执行等于把这段时间直接压在「键盘首次弹出」上 —— 用户看到的就是卡一下。
        //   放到 post 之后，键盘先正常显示，预建在后续帧里完成。
        {
            final InputView iv = mInputView;
            // 再延 400ms：键盘弹出的头几帧优先保证「秒出」，预建放到之后。
            postDelayed(() -> {
                try {
                    iv.prewarmSymbolsView();
                } catch (Exception ignore) {
                    /* 忽略预建失败 */
                }
            }, 400);
        }
        mInputViewRoot.addView(mCandidateView, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ThemeManager.getCandidateHeight()));
        mInputViewRoot.addView(mInputView, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ThemeManager.getKeyboardHeight()));
        if (mSymbolsKeyboardView != null) {
            // ★★ 2026-10-10 本地定制：符号面板是常驻视图，主题切换后需重新加入 mCenterLayout。
            //   removeAllViews() 会把它从 hierarchy 移除，但 Java 引用还在；这里把它加回去。
            //   注意：只能加一次，否则会出现重复视图。
            if (mSymbolsKeyboardView.getParent() == null) {
                mCenterLayout.addView(mSymbolsKeyboardView, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
            }
            // 保持当前可见性状态：如果之前符号面板是可见的，继续隐藏主键盘区
            if (mSymbolsKeyboardView.getVisibility() == View.VISIBLE) {
                mInputViewRoot.setVisibility(View.GONE);
            }
        }
        Style color = ThemeManager.getStyle();
        mRoot.setBackground(color.getBackground(0xffdddddd));
        // ★★ 2026-12-19：恢复本地定制——这里**不设置共享背景**。
        //   上游 1.0.7 有 `if(shared_background) mCenterLayout.setBackground(shared_background_image)`
        //   + configureSharedBackdrop()，合并时带进来后「纯色·毛玻璃暖砂」突然变成了整块
        //   shared_background.png，和之前（每个面板各自渲染背景、出液体玻璃效果）不一样。
        //   本地在 e131ebda「增加液体玻璃样式效果」时就是刻意删掉这段的——液体玻璃要按
        //   每个面板独立渲染，整块共享背景会盖掉它。其他视图仍按 shared_background 把
        //   自己的背景设 null，这里保持不设，就露出 mRoot 的纯色底，和老版本一致。

        mPreedit = new Composition(context) {
            private int candSpacing = 0;
            private int[] mParentLocation = new int[2];

            @Override
            protected void onSizeChanged(int w, int h, int oldw, int oldh) {
                super.onSizeChanged(w, h, oldw, oldh);
                if (isSelected())
                    return;
                if (winPos != WindowsPositionType.FIXED) {
                    run();
                } else if (floatMode) {
                    float targetY = mRoot.getY() - mPreedit.getHeight();
                    mPreedit.setTranslationY(targetY);
                    mPreedit.setTranslationX(floatVisualLeft() + mCenterLayout.getX());
                } else {
                    float targetY = mRoot.getTop() - mPreedit.getHeight();
                    mPreedit.setTranslationY(targetY);
                    mPreedit.setTranslationX(mCenterLayout.getX());
                }
            }

            public void run() {
                int x = 0, y = 0;
                mCandidateView.getLocationOnScreen(mParentLocation);
                if (isWinFixed()/* || !cursorUpdated*/) {
                    //setCandidatesViewShown(true);
                    switch (winPos) {
                        case TOP_RIGHT:
                            x = mRoot.getWidth() - mPreedit.getWidth();
                            y = candSpacing;
                            break;
                        case TOP_LEFT:
                            x = mParentLocation[0];
                            y = candSpacing;
                            break;
                        case BOTTOM_RIGHT:
                            if (floatMode)
                                x = Math.round(floatVisualLeft() + floatVisualWidth() - mPreedit.getWidth() + mCenterLayout.getX());
                            else
                                x = mCenterLayout.getWidth() - mPreedit.getWidth() + (int) mCenterLayout.getX();
                            y = mParentLocation[1] - mPreedit.getHeight() - candSpacing;
                            break;
                        case DRAG:
                            x = winX;
                            y = winY;
                            break;
                        case FIXED:
                        case BOTTOM_LEFT:
                        default:
                            if (floatMode)
                                x = Math.round(floatVisualLeft());
                            else
                                x = (int) mCenterLayout.getX();
                            y = mParentLocation[1] - mPreedit.getHeight() - candSpacing;
                            break;
                    }
                } else {
                    x = (int) mPopupRectF.left;
                    if (winPos == WindowsPositionType.RIGHT
                            || winPos == WindowsPositionType.RIGHT_UP) {
                        x = (int) mPopupRectF.right;
                    }
                    y = (int) mPopupRectF.bottom + candSpacing;
                    if (winPos == WindowsPositionType.LEFT_UP
                            || winPos == WindowsPositionType.RIGHT_UP) {
                        y =
                                (int) mPopupRectF.top
                                        - mPreedit.getHeight()
                                        - candSpacing;
                    }
                }
                int preeditRight = floatMode ? Math.round(floatVisualLeft() + floatVisualWidth()) : mMaxWidth;
                if (x > preeditRight - mPreedit.getWidth()) {
                    x = preeditRight - mPreedit.getWidth();
                }
                if (x < 0) x = 0;
                if (y < 0) y = 0;
                if (y > mParentLocation[1] - mPreedit.getHeight() - candSpacing) { //candSpacing爲負時，可覆蓋部分鍵盤
                    y = mParentLocation[1] - mPreedit.getHeight() - candSpacing;
                }
                mPreedit.setTranslationY(y);
                mPreedit.setTranslationX(x);
            }
        };
        winPos = mPreedit.getWindowsPosition();
        Style preeditColor = ThemeManager.getStyle().getStyle("composition", ThemeManager.getStyle().getStyle("preedit"));
        mPreedit.setTextColor(preeditColor.getTextColor(0xffaaaaaa));
        mPreedit.setBackground(preeditColor.getBackground(0xff888888));
        mPreedit.roundedClip().configure(preeditColor);
        mPreedit.setTextSize(TypedValue.COMPLEX_UNIT_DIP, preeditColor.getTextSize(18));
        int pd = ThemeManager.dp2px(4);
        mPreedit.setPadding(pd, pd, pd, pd);
        mPreedit.setVisibility(View.INVISIBLE);
        //mPreedit.setText(" ");

        mCloud = new RoundedLayout.Text(context);
        mCloud.setTextColor(preeditColor.getTextColor(0xffaaaaaa));
        mCloud.setBackground(preeditColor.getBackground(0xff888888));
        mCloud.roundedClip().configure(preeditColor);
        mCloud.setTextSize(TypedValue.COMPLEX_UNIT_DIP, preeditColor.getTextSize(18));
        mCloud.setPadding(pd, pd, pd, pd);
        mCloud.setVisibility(View.INVISIBLE);
        mCloud.setText(" ");
        mPreviewLayer = new KeyPreviewLayer(context);
        addView(mRoot, new FrameLayout.LayoutParams(floatMode ? ViewGroup.LayoutParams.WRAP_CONTENT : ViewGroup.LayoutParams.MATCH_PARENT, ThemeManager.getHeight(), Gravity.BOTTOM));
        // This layer fills the IME window. Its regular mode clips to the
        // keyboard; fullscreen mode uses the whole input-method viewport.
        mKeyboardEffects = new KeyboardEffectsView(context);
        mKeyboardEffects.setViewport(mCenterLayout);
        mKeyboardEffects.setAvailable(!candidatesOnly);
        addView(mKeyboardEffects, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        Window serviceWindow = mService.getWindow() == null ? null : mService.getWindow().getWindow();
        mBackgroundBlur = new ImeBackgroundBlur(serviceWindow, mRoot, color);
        mPreedit.configureBackgroundBlur(serviceWindow, preeditColor);
        mCloud.configureBackgroundBlur(serviceWindow, preeditColor);
        mOnlineCandidates = new com.osfans.trime.cloud.CloudCandidateView(context, preeditColor,
                serviceWindow, mService::pickOnlineCandidate);
        View decor = serviceWindow == null ? null : serviceWindow.getDecorView();
        if (decor instanceof ViewGroup) {
            ViewGroup host = (ViewGroup) decor;
            if (mPreviewLayer.getParent() instanceof ViewGroup)
                ((ViewGroup) mPreviewLayer.getParent()).removeView(mPreviewLayer);
            host.addView(mPreviewLayer, new ViewGroup.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        } else addView(mPreviewLayer, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        addView(mPreedit, new FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.TOP | Gravity.LEFT));
        addView(mCloud, new FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.TOP | Gravity.RIGHT));
        // ★★ 2026-11-22（用户第二次纠正）：波形要**占据 toolbar 那一行** ——
        //   录音时那一行的图标全部隐藏，同一位置只显示波浪；点波浪 = 停止录音。
        //   位置不写死，showVoiceWave(true) 时按候选栏的实际屏幕矩形现算
        //   （候选栏会被隐藏/位移/浮动模式改动，写死 topMargin 一定会错位）。
        try {
            boolean waveOn = Function.getPref(context).getBoolean("voice_wave", true);
            com.osfans.trime.util.SpeechLog.i("wave create: pref=" + waveOn);
            if (waveOn) {
                mVoiceWave = new VoiceWaveView(context);
                mVoiceWave.setVisibility(View.GONE);
                mVoiceWave.setElevation(ThemeManager.dp2px(12));
                // 抬高只为压住候选栏（它 elevation=2）；但波形现在自带底色，
                // 有轮廓就会投出一圈阴影 ⇒ 明确去掉 outline，只保 z 序不画影子。
                mVoiceWave.setOutlineProvider(null);
                mVoiceWave.setClickable(true);
                // 别让它抢输入焦点（点一下只是「停止录音」，不该让输入框失焦）
                mVoiceWave.setFocusable(false);
                mVoiceWave.setFocusableInTouchMode(false);
                mVoiceWave.setOnClickListener(v -> {
                    TrimeService svc = TrimeService.getInstance();
                    if (svc != null) svc.toggleVoiceFromWave();
                });
                addView(mVoiceWave, VoiceWaveView.overlayParams());
            }
        } catch (Throwable t) {
            com.osfans.trime.util.SpeechLog.i("wave create FAILED: " + t);
        }
        addView(mOnlineCandidates, new FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.TOP | Gravity.LEFT));
        showToolbarView(true);

        mRoot.setOnApplyWindowInsetsListener(new View.OnApplyWindowInsetsListener() {
            @NonNull
            @Override
            public WindowInsets onApplyWindowInsets(@NonNull View v, @NonNull WindowInsets insets) {
                // 将系统栏占用的空间转化为 ListView 的 Padding
                /*v.setPadding(
                        insets.getSystemWindowInsetLeft(),
                        insets.getSystemWindowInsetTop(),
                        insets.getSystemWindowInsetRight(),
                        insets.getSystemWindowInsetBottom()
                );*/
                if (!floatMode && mRoot != null) {
                    ViewGroup.LayoutParams lp = mRoot.getLayoutParams();
                    lp.height = ThemeManager.getHeight() + insets.getSystemWindowInsetBottom();
                    mRoot.setLayoutParams(lp);
                }
                if (insets.getSystemWindowInsetBottom() > 1) {
                    Window win = trime.getWindow().getWindow();
                    if (win != null) {
                        //win.addFlags(WindowManager.LayoutParams.FLAG_TRANSLUCENT_NAVIGATION);
                        //win.setDecorFitsSystemWindows(false);

                        win.setNavigationBarColor(ThemeManager.getStyle().getBackgroundColor(0));
                    }
                } else {
                    Window win = trime.getWindow().getWindow();
                    if (win != null) {
                        //win.addFlags(WindowManager.LayoutParams.FLAG_TRANSLUCENT_NAVIGATION);
                        //win.setDecorFitsSystemWindows(false);
                        win.setNavigationBarColor(ThemeManager.getStyle().getBackgroundColor(0));
                    }
                }
                return insets.consumeSystemWindowInsets();
            }
        });
        mRoot.requestApplyInsets();
        Window win = trime.getWindow().getWindow();
        if (win != null) {
            //win.addFlags(WindowManager.LayoutParams.FLAG_TRANSLUCENT_NAVIGATION);
            //win.setDecorFitsSystemWindows(false);
            win.setNavigationBarColor(ThemeManager.getStyle().getBackgroundColor(0));
        }
        if (Config.isSmallMode() && !floatMode) {
            if (Config.getSmallModeGravity() == Gravity.LEFT) {
                mLeftLayout.setVisibility(GONE);
                mRightLayout.setVisibility(VISIBLE);
            } else {
                mLeftLayout.setVisibility(VISIBLE);
                mRightLayout.setVisibility(GONE);
            }
        } else {
            if (mLeftLayout != null)
                mLeftLayout.setVisibility(GONE);
            if (mRightLayout != null)
                mRightLayout.setVisibility(GONE);
        }
        if (floatMode) {
            KeyView hide = mCandidateView.getToolbar().getHide();
            hide.setOnLongClickListener(new OnLongClickListener() {
                @Override
                public boolean onLongClick(View v) {
                    // ★ 2026-11-04：拖动已由 mRoot 的 onInterceptTouchEvent 接管（候选栏整条可拖），
                    //   这里只保留长按选中态（mPreedit 的 isSelected 判断会用到）。
                    //   原 `if (!floatMode) { 显示"默认高度" }` 分支在 floatMode 分支内恒不成立，已删。
                    setSelected(true);
                    return true;
                }
            });
            // ★ 2026-11-04：悬浮键盘整体等比缩小（像单手模式那样键盘变小）。
            //   floatMode 之前只改了 WRAP_CONTENT + 位置拖动，键盘主体没缩放 ⇒
            //   用户反馈"只有 toolbar 变小，键盘没有"。这里对 mRoot 整体缩放：
            //   pivot 顶部中心（pivotY=0），缩放后键盘从顶部向下收窄、宽度居中收窄，
            //   底部浮起，视觉上就是一整块变小悬浮的键盘，可继续按住收起键拖动。
            {
                float scale = Config.getFloatScale();
                mRoot.setPivotX(trime.getWidth() / 2f);
                mRoot.setPivotY(0);
                mRoot.setScaleX(scale);
                mRoot.setScaleY(scale);
            }
            mRoot.setX(Config.getFloatModeX());
            // ★ 2026-11-04：位置限制改用**视觉尺寸**（缩放后）并补偿 pivot 偏移。
            //   之前用 trime.getWidth()（floatMode 下 = maxWidth 未缩放）做限制，而缩放 pivot
            //   是顶部中心 ⇒ 任何非零 getX 都被压回 0，键盘只能居中 ⇒ 用户拖到靠边又弹回中间。
            //   pivot 顶部中心时视觉左上角 x = maxWidth/2*(1-scale) + tx，视觉宽 = maxWidth*scale；
            //   允许 tx ∈ [-halfX, +halfX]，视觉键盘正好可左右贴边，不再弹回。
            {
                float scale = Config.getFloatScale();
                int maxW = trime.getMaxWidth();
                float halfX = (maxW * (1 - scale)) / 2f;
                if (mRoot.getX() < -halfX) mRoot.setX(-halfX);
                if (mRoot.getX() > halfX) mRoot.setX(halfX);
            }
            mRoot.setY(Config.getFloatModeY());
            // Y 同理：pivotY=0 ⇒ 视觉左上 y = ty（相对 mRoot 顶，mRoot 顶位于屏幕底 - kbH 处）。
            //   视觉键盘高 = kbH*scale。允许上浮（ty<0）到屏幕 25% 处，下限防键盘底超屏底。
            {
                float scale = Config.getFloatScale();
                float kbH = ThemeManager.getHeight();
                float screenH = trime.getHeight();
                float minY = kbH - screenH * 0.75f;   // 视觉顶部最上：屏幕 25% 处
                float maxY = kbH * (1 - scale);        // 视觉底部最下：贴屏底
                if (mRoot.getY() < minY) mRoot.setY(minY);
                if (mRoot.getY() > maxY) mRoot.setY(maxY);
            }
        } else {
            KeyView hide = mCandidateView.getToolbar().getHide();
            hide.setOnLongClickListener(new OnLongClickListener() {
                @Override
                public boolean onLongClick(View v) {
                    setSelected(true);
                    if (!floatMode) {
                        mPreedit.setVisibility(View.VISIBLE);
                        mPreedit.setText("默认高度");
                        mPreedit.setTranslationX(0);
                        mPreedit.setTranslationY(0);
                        mPreedit.setY(getHeight() - ThemeManager.getRawContentHeight() - mPreedit.getHeight());
                    }
                    return true;
                }
            });
            hide.setOnTouchListener(new OnTouchListener() {
                private float mLastX;
                private float mWidth;
                private int mLastW;
                private int mLastH;
                private float mLastY;

                @Override
                public boolean onTouch(View v, MotionEvent event) {
                    switch (event.getActionMasked()) {
                        case MotionEvent.ACTION_DOWN:
                            mLastX = event.getRawX();
                            mLastY = event.getRawY();
                            mLastH = mInputView.getHeight();
                            mLastW = mCenterLayout.getWidth();
                            break;
                        case MotionEvent.ACTION_MOVE:
                            if (isSelected()) {
                                float y = event.getRawY();
                                float mHeight = (mLastH + (mLastY - y));
                                mInputView.setScaleY(mHeight / mLastH);
                                mInputView.setTranslationY((mLastH - mHeight) / 2);
                                mCandidateView.setTranslationY((mLastH - mHeight));
                                if (Config.isSmallMode()) {
                                    float x = event.getRawX();
                                    mWidth = clampKeyboardWidth(mLastW + (x - mLastX), mMaxWidth);
                                    mCenterLayout.setScaleX(mWidth / mLastW);
                                    mCenterLayout.setTranslationX((mWidth - mLastW) / 2);
                                    mRightButton.setTranslationX((mWidth - mLastW));
                                }
                                updateResizeClipping(mLastH - mHeight);
                            }
                            break;
                        case MotionEvent.ACTION_UP:
                        case MotionEvent.ACTION_CANCEL:
                            if (isSelected()) {
                                if (Config.isSmallMode()) {
                                    Config.setSmallModeWidth((int) mWidth);
                                }
                                Config.setKeyboardHeightScale(mInputView.getScaleY());
                                setSelected(false);
                                setTheme(Config.getTheme());
                            }
                            break;
                    }
                    return false;
                }
            });
        }
        if (ThemeManager.isCandidateHidden())
            mCandidateView.setVisibility(GONE);
        else
            mCandidateView.setVisibility(VISIBLE);
        refreshRuntimeOptions();
        if (candidatesOnly) setCandidatesOnly(true);
        mRepositionAfterLayout = true;
        requestLayout();
    }

    public View getRoot() {
        return mCandidatesOnly ? mHardwareBar : mRoot;
    }

    /** float 模式：mRoot 以 pivotX 顶部中心缩放后，视觉左边缘在 RootInputView 内的 x。 */
    private float floatVisualLeft() {
        if (mRoot == null) return 0;
        return mRoot.getX() + mRoot.getPivotX() * (1 - mRoot.getScaleX());
    }

    /** float 模式：缩放后的视觉宽度。 */
    private float floatVisualWidth() {
        return mRoot == null ? 0 : mRoot.getWidth() * mRoot.getScaleX();
    }

    private static float clampKeyboardWidth(float width, int available) {
        if (available <= 0) return Math.max(1, width);
        float minimum = Math.max(1, available * 0.2f);
        return Math.max(minimum, Math.min(available, width));
    }

    private void updateResizeClipping(float contentTop) {
        float clipTop = Math.min(0, contentTop);
        // Height previews keep the keyboard's bottom anchored while moving its top.
        mResizeCenter.set(0, clipTop, mCenterLayout.getWidth(), mCenterLayout.getHeight());
        mCenterLayout.roundedClip().setPreviewBounds(mResizeCenter);
        mResizeMatrix.set(mCenterLayout.getMatrix());
        mResizeMatrix.postTranslate(mCenterLayout.getLeft(), mCenterLayout.getTop());
        mResizeMatrix.mapRect(mResizeCenter);
        mResizeRoot.set(0, 0, mRoot.getWidth(), mRoot.getHeight());
        mResizeRoot.union(mResizeCenter);
        mRoot.roundedClip().setPreviewBounds(mResizeRoot);
    }

    @Override public KeyPreviewLayer keyPreviewLayer() { return mPreviewLayer; }

    private void clampFloatPosition() {
        if (mRoot == null || mCenterLayout == null) return;
        int availableWidth = mMaxWidth > 0 ? mMaxWidth : mService.getMaxWidth();
        int keyboardWidth = Math.min(mCenterLayout.getWidth(), availableWidth);
        float x = Math.max(0, Math.min(mRoot.getTranslationX(), Math.max(0, availableWidth - keyboardWidth)));
        if (Float.compare(mRoot.getTranslationX(), x) != 0) mRoot.setTranslationX(x);

        int availableHeight = getHeight();
        int keyboardHeight = mRoot.getHeight();
        if (availableHeight <= 0 || keyboardHeight <= 0) return;
        float minY = Math.min(0, keyboardHeight - availableHeight);
        float y = Math.max(minY, Math.min(0, mRoot.getTranslationY()));
        if (Float.compare(mRoot.getTranslationY(), y) != 0) mRoot.setTranslationY(y);
    }

    /** 仅虚拟键盘可见时使用主题导航栏色；进入候选模式时还原此前的颜色。 */
    void updateNavigationBar(boolean softKeyboard) {
        if (mBackgroundBlur != null) mBackgroundBlur.setActive(softKeyboard && !mCandidatesOnly);
        Window win = mService == null || mService.getWindow() == null
                ? null : mService.getWindow().getWindow();
        if (win == null) return;
        if (softKeyboard && !mCandidatesOnly) {
            if (!mSoftNavigationActive) mOriginalNavigationBarColor = win.getNavigationBarColor();
            mSoftNavigationActive = true;
            int color = ThemeManager.getStyle().getBackgroundColor(0);
            if (win.getNavigationBarColor() != color) win.setNavigationBarColor(color);
            if(mNavigationBackground==null)mNavigationBackground=new ImeNavigationBackground(win);
            mNavigationBackground.show(color);
        } else if (mSoftNavigationActive) {
            mSoftNavigationActive = false;
            if(mNavigationBackground!=null)mNavigationBackground.hide();
            if (win.getNavigationBarColor() != mOriginalNavigationBarColor)
                win.setNavigationBarColor(mOriginalNavigationBarColor);
        }
    }

    /** ★ 2026-12-02：软键盘容器（透明背景处理用）。 */
    public View getInputViewRoot() {
        return mInputViewRoot;
    }

    // ===== ★ 2026-12-01 实体键盘候选栏模式 =====

    /** 仅移动现有候选控件，不复制 Adapter，也不修改主题的虚拟键盘尺寸。 */
    public void setCandidatesOnly(boolean candidatesOnly) {
        if (!isActive() || mCandidatesOnly == candidatesOnly) return;
        if (mPreviewLayer != null) mPreviewLayer.clear();
        hideMenu();
        // 先关闭展开面板，确保候选数据和父容器一致。
        if (mShowExtractedCandidatesView) showExtractedCandidatesView(false);
        if (candidatesOnly) {
            showCustomView(null);
            showSymbolsView(false);
            mSoftCandidateVisibility = mCandidateView.getVisibility();
            mHardwareBar = new FrameLayout(getContext());
            mHardwareBar.setClipChildren(false);
            mHardwareBar.setClipToPadding(false);
            mHardwareBar.setPadding(0, 0, 0, mBottomInset);
            addView(mHardwareBar, 1, new FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.BOTTOM));
            mInputViewRoot.removeView(mCandidateView);
            mHardwareBar.addView(mCandidateView, new FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ThemeManager.getCandidateHeight()));
            // 即使虚拟键盘样式隐藏候选栏，实体模式仍需要一个可选词的入口。
            mCandidateView.setVisibility(View.VISIBLE);
            mRoot.setVisibility(View.GONE);
        } else {
            if (mHardwareBar != null) {
                mHardwareBar.removeView(mCandidateView);
                mInputViewRoot.addView(mCandidateView, 0, new LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT, ThemeManager.getCandidateHeight()));
                removeView(mHardwareBar);
                mHardwareBar = null;
            }
            mCandidateView.setVisibility(mSoftCandidateVisibility);
            mRoot.setVisibility(View.VISIBLE);
        }
        mCandidatesOnly = candidatesOnly;
        if (mKeyboardEffects != null) mKeyboardEffects.setAvailable(!candidatesOnly);
        showToolbarView(!Rime.isComposing() && !Rime.hasMenu());
        requestLayout();
        requestApplyInsets();
    }

    public boolean isCandidatesOnly() {
        return mCandidatesOnly;
    }

    /**
     * ★ 2026-12-01：把候选栏从屏幕底部抬到输入框正上方，preedit / 云候选再浮在候选栏上方。
     *
     * <p>{@code mHardwareBar} 初始 {@code Gravity.BOTTOM} 贴底；光标锚点 {@link #mPopupRectF}
     * 是屏幕坐标，减掉本 View 的屏幕位置得到 View 内坐标，即得候选栏目标 top。
     * 光标坐标无效时回退到贴底（translationY=0）。
     *
     * <p>★ 2026-12-02 防「整屏闪动」：
     * <ol>
     *   <li>重入保护 {@code mPositioning}：onLayout 定位 → 重绘 → 再 onLayout 的环必须先掐断；</li>
     *   <li>6dp 位移阈值：光标锚点每帧上报的微小抖动直接忽略，不做 setTranslationY；</li>
     * </ol>
     * <p>按 CyIME 的做法，{@code onComputeInsets} 在浮条不贴底时上报「不占地方」，
     * 应用不平移，因此不存在「候选栏上移 → 应用平移 → 光标变 → 候选栏再上移」的追跑，
     * 不再需要失控刹车。
     */
    private void positionHardwareBar() {
        if (mPositioning) return;
        if (mHardwareBar == null || getHeight() == 0) return;
        mPositioning = true;
        try {
            int barH = mHardwareBar.getHeight();
            if (barH <= 0) barH = ThemeManager.getCandidateHeight();
            int initialTop = getHeight() - barH - mBottomInset;   // Gravity.BOTTOM 的原始 top

            // ★ 2026-12-02：改成「屏幕坐标相对修正」。
            //   之前用 (光标屏幕y - View屏幕y) 换算，一旦 getLocationOnScreen 与 insets
            //   用的坐标系有偏差（实测差 49px），候选栏就整体错位。
            //   这里直接比较「候选栏当前屏幕 top」和「期望屏幕 top」，只做增量修正，
            //   任何窗口偏移都会自动收敛，不依赖绝对坐标系。
            //
            //   因为 onComputeInsets 已经按 CyIME 的做法「浮条不贴底就不上报占用」，
            //   应用不会再被 insets 拖着平移，所以不需要任何失控刹车了。
            float threshold = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, 6,
                    getResources().getDisplayMetrics());
            // ★ 2026-12-02：候选栏与输入框的间隙。用户反馈 16dp 太宽、没贴住输入框，
            //   收窄到 6dp。0 表示完全贴着（可能盖住输入框边缘），需要时可在此微调。
            float gap = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, 6,
                    getResources().getDisplayMetrics());
            int[] barLoc = new int[2];
            mHardwareBar.getLocationOnScreen(barLoc);
            float currentTy = mHardwareBar.getTranslationY();
            // translationY=0（贴底）时候选栏的屏幕 top
            float bottomScreenTop = barLoc[1] - currentTy;

            if (mCursorAnchorValid && mPopupRectF.height() > 0f) {
                float cursorTop = mPopupRectF.top;
                float cursorBottom = mPopupRectF.bottom;
                float screenH = getResources().getDisplayMetrics().heightPixels;
                // ★ 2026-12-02 百度输入法做法：候选栏**紧贴输入框**，根据输入框在屏幕中的
                //   位置决定放上还是放下——输入框在下半屏放上方，在上半屏放下方。
                //   之前只在「上方」一侧浮动、没空间就落回屏幕底部，用户觉得不够贴。
                float aboveTop = cursorTop - gap - barH;       // 候选栏底边贴输入框上沿
                float belowTop = cursorBottom + gap;           // 候选栏顶边贴输入框下沿
                float desiredTop;
                boolean inputInLowerHalf = cursorTop > screenH / 2f;
                if (inputInLowerHalf && aboveTop > 0f) {
                    desiredTop = aboveTop;
                } else if (belowTop + barH < screenH) {
                    desiredTop = belowTop;
                } else if (aboveTop > 0f) {
                    desiredTop = aboveTop;
                } else {
                    desiredTop = 0f;
                }
                // 只接受落在「屏幕顶部到贴底位置」之间的目标，避免算出屏幕外的位置。
                if (desiredTop > 0f && desiredTop < bottomScreenTop) {
                    float delta = desiredTop - barLoc[1];
                    if (Math.abs(delta) >= threshold) {
                        mHardwareBar.setTranslationY(currentTy + delta);
                    }
                }
            } else {
                // 光标不可用：回退贴底。
                if (Math.abs(currentTy) >= threshold) mHardwareBar.setTranslationY(0f);
            }

            int barTop = (int) (initialTop + mHardwareBar.getTranslationY());
            if (mPreedit != null && mPreedit.getVisibility() == View.VISIBLE) {
                float tyPre = Math.max(0, barTop - mPreedit.getHeight());
                if (Math.abs(mPreedit.getTranslationY() - tyPre) >= threshold)
                    mPreedit.setTranslationY(tyPre);
            }
            if (mCloud != null && mCloud.getVisibility() == View.VISIBLE) {
                float tyCloud = Math.max(0, barTop - mCloud.getHeight());
                if (Math.abs(mCloud.getTranslationY() - tyCloud) >= threshold)
                    mCloud.setTranslationY(tyCloud);
            }
        } finally {
            mPositioning = false;
        }
    }

    /** ★ 2026-12-02：光标回调高频触发，合并到下一帧只定位一次。 */
    private void requestHardwareBarPosition() {
        if (mPositionPending) return;
        mPositionPending = true;
        post(mPositionRunnable);
    }

    public void refreshKeyboardEffects() {
        if (mKeyboardEffects == null) return;
        mKeyboardEffects.refreshStyle();
        mKeyboardEffects.setAvailable(!mCandidatesOnly);
        mKeyboardEffects.bringToFront();
        if (mPreviewLayer != null) mPreviewLayer.bringToFront();
        if (mPreedit != null) mPreedit.bringToFront();
        if (mCloud != null) mCloud.bringToFront();
        if (mOnlineCandidates != null) mOnlineCandidates.bringToFront();
    }

    /** Observe input without consuming it; ripple effects cannot change hit testing. */
    @Override public boolean dispatchTouchEvent(MotionEvent event) {
        if (mKeyboardEffects != null) mKeyboardEffects.observeTouch(event);
        return super.dispatchTouchEvent(event);
    }

    @Override
    public WindowInsets onApplyWindowInsets(WindowInsets insets) {
        mBottomInset = insets.getSystemWindowInsetBottom();
        if (mHardwareBar != null && mHardwareBar.getPaddingBottom() != mBottomInset)
            mHardwareBar.setPadding(0, 0, 0, mBottomInset);
        return super.onApplyWindowInsets(insets);
    }

    @Override
    protected void onLayout(boolean changed, int left, int top, int right, int bottom) {
        super.onLayout(changed, left, top, right, bottom);
        // ★ 2026-12-01 实体键盘：候选栏跟随输入框，preedit / 云候选在候选栏上方。
        if (mCandidatesOnly && mHardwareBar != null) positionHardwareBar();
        if (mCandidatesOnly || mRepositionAfterLayout) {
            if (mRepositionPreedit != null) mRepositionPreedit.run();
            if (mCandidatesOnly) positionHardwareCloud();
            else if (mCloud != null && mCloud.getVisibility() == VISIBLE) mCloudRunnable.run();
            mRepositionAfterLayout = false;
        }
    }

    @Override protected void onAttachedToWindow() {
        super.onAttachedToWindow();
        getViewTreeObserver().addOnPreDrawListener(mPositionOnline);
    }
    @Override protected void onDetachedFromWindow() {
        if (getViewTreeObserver().isAlive()) getViewTreeObserver().removeOnPreDrawListener(mPositionOnline);
        super.onDetachedFromWindow();
    }
    private final RectF mOnlineBounds = new RectF();
    private final Matrix mOnlineMatrix = new Matrix();
    private final Matrix mOnlineAnchorMatrix = new Matrix();
    private void positionOnlineCandidates() {
        if (!isActive() || mOnlineCandidates == null || mOnlineCandidates.getVisibility() != VISIBLE) return;
        if (isMenuVisible() || isAiHandwritingVisible()) { mOnlineCandidates.showResults(false); return; }
        View anchor = mCandidatesOnly ? mHardwareBar : mCenterLayout;
        if (anchor == null) return;
        com.osfans.trime.ui.ViewCoordinates.toGlobal(this, mOnlineMatrix);
        if (!mOnlineMatrix.invert(mOnlineMatrix)) return;
        com.osfans.trime.ui.ViewCoordinates.toGlobal(anchor, mOnlineAnchorMatrix);
        mOnlineAnchorMatrix.postConcat(mOnlineMatrix);
        mOnlineBounds.set(0, 0, anchor.getWidth(), anchor.getHeight()); mOnlineAnchorMatrix.mapRect(mOnlineBounds);
        int maxWidth = Math.max(1, Math.round(mOnlineBounds.width()));
        if (mOnlineCandidates.getMaxWidth() != maxWidth) mOnlineCandidates.setMaxWidth(maxWidth);
        float top = mOnlineBounds.top;
        if (mPreedit.getVisibility() == VISIBLE) top = Math.min(top, mPreedit.getY());
        if (mCloud.getVisibility() == VISIBLE) top = Math.min(top, mCloud.getY());
        mOnlineCandidates.setX(Math.max(0, Math.min(getWidth() - mOnlineCandidates.getWidth(), mOnlineBounds.left)));
        mOnlineCandidates.setY(Math.max(0, top - mOnlineCandidates.getHeight() - ThemeManager.dp2px(2)));
    }
    public View getOnlineCandidates() { return mOnlineCandidates; }
    public void setCloudCandidates(String key, java.util.List<String> words) {
        if (!isActive() || mOnlineCandidates == null) return;
        mOnlineCandidates.setCandidates(key, words);
        mOnlineCandidates.showResults(!isMenuVisible()&&!isAiHandwritingVisible());
    }
    public void setAiCloudCandidates(String key, java.util.List<String> words) {
        if (!isActive() || mOnlineCandidates == null) return;
        mOnlineCandidates.setAiCandidates(key, words);
        mOnlineCandidates.showResults(!isMenuVisible()&&!isAiHandwritingVisible());
    }

    private void positionHardwarePreedit() {
        if (mHardwareBar == null || mPreedit == null || getWidth() == 0) return;
        int maxX = Math.max(0, getWidth() - mPreedit.getWidth());
        int maxY = Math.max(0, mHardwareBar.getTop() - mPreedit.getHeight());
        float x = 0, y = maxY;
        // 光标坐标由应用以屏幕坐标提供，转换为当前 IME 根布局坐标。
        if (!isWinFixed() && mCursorAnchorValid) {
            getLocationOnScreen(mScreenLocation);
            x = (winPos == WindowsPositionType.RIGHT || winPos == WindowsPositionType.RIGHT_UP
                    ? mPopupRectF.right : mPopupRectF.left) - mScreenLocation[0];
            float above = mPopupRectF.top - mScreenLocation[1] - mPreedit.getHeight();
            float below = mPopupRectF.bottom - mScreenLocation[1];
            y = winPos == WindowsPositionType.LEFT_UP || winPos == WindowsPositionType.RIGHT_UP
                    || below > maxY ? above : below;
        } else {
            switch (winPos) {
                case TOP_RIGHT: x = maxX; y = 0; break;
                case TOP_LEFT: y = 0; break;
                case BOTTOM_RIGHT: x = maxX; break;
                case DRAG: x = winX; y = winY; break;
                default: break; // 光标位置不可用时，回退到候选栏上方。
            }
        }
        mPreedit.setTranslationX(Math.max(0, Math.min(maxX, x)));
        mPreedit.setTranslationY(Math.max(0, Math.min(maxY, y)));
    }

    private void positionHardwareCloud() {
        if (mHardwareBar == null || mCloud == null || mCloud.getVisibility() != VISIBLE) return;
        mCloud.setTranslationX(0);
        mCloud.setTranslationY(Math.max(0, mHardwareBar.getTop() - mCloud.getHeight()));
    }

    public void resetCursorAnchor() {
        mCursorAnchorValid = false;
        mPopupRectF.setEmpty();
    }

    /** 切换编辑目标或隐藏窗口时，清理旧的候选显示任务。 */
    public void clearHardwarePreedit() {
        if (!mCandidatesOnly) return;
        mHandler.removeCallbacks(mComposingRunnable);
        mHandler.removeCallbacks(mUpdateCandidateRunnable);
        mHandler.removeCallbacks(mFilterCandidateRunnable);
        mHandler.removeCallbacks(mCloudRunnable);
        mLastComposingText = "";
        mLastCloudText = "";
        if (mOnlineCandidates != null) mOnlineCandidates.setCandidates("", java.util.Collections.emptyList());
        if (mOnlineCandidates != null) mOnlineCandidates.setAiCandidates("", java.util.Collections.emptyList());
        mStartIdx = 0;
        mPreedit.setVisibility(INVISIBLE);
        mCloud.setVisibility(INVISIBLE);
        mCandidateView.setData(new ArrayList<>());
        mCursorAnchorValid = false;
        mPopupRectF.setEmpty();
        if (mHardwareBar != null) mHardwareBar.setTranslationY(0);
    }

    /** 供 TrimeService 的光标锚点回调使用，标记光标坐标是否有效。 */
    public void setCursorAnchorValid(boolean valid) {
        mCursorAnchorValid = valid;
    }

    public View getPreedit() {
        return mPreedit;
    }

    public TextView getCloud() {
        return mCloud;
    }

    public void invalidateComposingKeys() {
        if (mInputView != null)
            mInputView.invalidateComposingKeys();
    }

    public void setTheme(String theme) {
        // 换主题 ⇒ 符号面板的样式（key_maps / symbol 段）可能完全不同，只能重建
        mSymbolsKeyboardView = null;
        if (!isActive()) return;
        boolean menu=isMenuVisible();
        removeAllViews();
        initView(getContext());
        if(menu)showMenu(false);
    }

    public void setStyle(String theme) {
        // ★★ 2026-10-25：符号面板的样式字段是构造时固化的（final），换配色只能重建。
        //   置空后 removeAllViews() 会把它从 mCenterLayout 摘掉，随后 initView() 里的
        //   prewarmSymbolsView() 按新样式重新预热一份。
        //   （键盘区不重建：InputView 的视图缓存是静态的，重建时会命中缓存原地换肤。）
        mSymbolsKeyboardView = null;
        if (!isActive()) return;
        boolean menu=isMenuVisible();
        removeAllViews();
        initView(getContext());
        if(menu)showMenu(false);
    }

    public boolean isMenuVisible(){return mMenuView!=null&&mMenuView.getParent()!=null&&mMenuView.getVisibility()==VISIBLE;}

    public void showMenu(boolean schemes){
        if(!isActive())return;
        if(isMenuVisible()){if(schemes)mMenuView.showSchemes();else mMenuView.back();return;}
        showExtractedCandidatesView(false);showSymbolsView(false);showClipboardView(false);showCustomView(null);
        mMenuView=new MenuKeyboardView(getContext(),mService,this::hideMenu);
        if(mCandidatesOnly){
            mHardwareBar.addView(mMenuView,new FrameLayout.LayoutParams(-1,ThemeManager.getContentHeight()));
            mCandidateView.setVisibility(GONE);
        }else showCustomView(mMenuView);
        mPreedit.setVisibility(INVISIBLE);mCloud.setVisibility(INVISIBLE);
        if (mOnlineCandidates != null) mOnlineCandidates.showResults(false);
        if(schemes)mMenuView.showSchemes();
    }

    public boolean menuBack(){if(isAiHandwritingVisible()){hideAiHandwritingView();return true;}if(!isMenuVisible())return false;mMenuView.back();return true;}

    public void hideMenu(){
        if(mMenuView==null)return;
        MenuKeyboardView view=mMenuView;mMenuView=null;view.dispose();
        if(view.getParent() instanceof ViewGroup)((ViewGroup)view.getParent()).removeView(view);
        if(mCustomView==view){mCustomView=null;mInputViewRoot.setVisibility(VISIBLE);}
        if(mCandidatesOnly&&mCandidateView!=null)mCandidateView.setVisibility(VISIBLE);
        if(mPreedit!=null){mHandler.post(mComposingRunnable);mHandler.post(mCloudRunnable);}
        if (mOnlineCandidates != null) mOnlineCandidates.showResults(!isAiHandwritingVisible());
    }

    public void refreshMenu(){if(isMenuVisible())mMenuView.requestRefresh();}

    public void showKeyboardEffectsMenu(){
        if(!isActive())return;
        if(!isMenuVisible())showMenu(false);
        if(isMenuVisible())mMenuView.showEffects();
    }

    /** ★ 2026-12-28：从 ⊞ 开关板进入特效页，返回直接回主键盘（不经过菜单页）。 */
    public void showKeyboardEffectsMenuDirect(){
        if(!isActive())return;
        if(!isMenuVisible())showMenu(false);
        if(isMenuVisible())mMenuView.showEffects(true);
    }

    /** Opens the opt-in AI handwriting test keyboard inside the IME window. */
    public void showAiHandwritingView(){
        if(!isActive())return;
        if(isAiHandwritingVisible())return;
        if(mCandidatesOnly){android.widget.Toast.makeText(getContext(),"请先展开软键盘再使用手写识别",android.widget.Toast.LENGTH_SHORT).show();return;}
        showExtractedCandidatesView(false);showSymbolsView(false);showClipboardView(false);showCustomView(null);
        if(mAiHandwritingView==null)
            mAiHandwritingView=new AiHandwritingView(mService,this::returnToMainKeyboard,mCandidateView);
        showCustomView(mAiHandwritingView);
        mAiHandwritingView.resume();
        mPreedit.setVisibility(INVISIBLE);mCloud.setVisibility(INVISIBLE);
        if(mOnlineCandidates!=null)mOnlineCandidates.showResults(false);
    }

    public boolean isAiHandwritingVisible(){return mAiHandwritingView!=null&&mCustomView==mAiHandwritingView;}

    public void hideAiHandwritingView(){
        if(!isAiHandwritingVisible())return;
        AiHandwritingView view=mAiHandwritingView;view.pause();
        if(view.getParent() instanceof ViewGroup)((ViewGroup)view.getParent()).removeView(view);
        mCustomView=null;
        mInputView.setVisibility(VISIBLE);
        mInputViewRoot.setVisibility(VISIBLE);
        if(mPreedit!=null){mHandler.post(mComposingRunnable);mHandler.post(mCloudRunnable);}
        if(mOnlineCandidates!=null)mOnlineCandidates.showResults(!isMenuVisible());
        updateCandidate();
    }

    /** Return from the handwriting keyboard to this schema's normal keyboard without hiding the IME. */
    private void returnToMainKeyboard(){
        hideAiHandwritingView();
        if(!isActive())return;
        if(mCustomView!=null){
            if(mCustomView.getParent()==mCenterLayout)mCenterLayout.removeView(mCustomView);
            mCustomView=null;
        }
        if(mInputView!=null)mInputView.setVisibility(VISIBLE);
        if(mInputViewRoot!=null)mInputViewRoot.setVisibility(VISIBLE);
        if(mCandidateView!=null)showToolbarView(!Rime.isComposing()&&!Rime.hasMenu());
        requestLayout();
        invalidate();
    }

    public void showCustomView(View keyboardView) {
        // ★ 2026-12-01 实体键盘候选模式：不挂自定义面板到隐藏的键盘容器。
        if (mCandidatesOnly && keyboardView != null) return;
        showCustomView(keyboardView, false, true);
    }

    /**
     * ★★ 2026-11-07：把 {@code mInputViewRoot} 里「不属于常驻键盘」的视图全部摘掉。
     *
     * <p><b>为什么需要这个</b>：之前只靠 {@code mCustomView} 这一个引用去 removeView。
     * 一旦某个面板被加进 mInputViewRoot 后 mCustomView 又被置空/指向别的视图，
     * 这块面板就永远留在树里了。又因为 {@code mInputViewRoot.setClipChildren(false)}，
     * 它会**画到父容器外面**：编辑盘被 mInputView 顶到下方，只在屏幕最底下露出顶部一截
     * （用户看到的「两个色块」= 编辑盘左上「撤销」+ 右上「删除」两个键），
     * 之后点剪贴板/统计，新面板只能排在它后面、继续被挤出屏幕 ⇒ 看到的还是编辑盘。
     *
     * <p>所以这里做一次兜底清扫：除 candidate 行和 mInputView 之外，其余子视图一律移除。
     */
    private void removeStrayCustomViews() {
        if (mInputViewRoot == null) return;
        int removed = 0;
        for (int i = mInputViewRoot.getChildCount() - 1; i >= 0; i--) {
            View c = mInputViewRoot.getChildAt(i);
            if (c == mCandidateView || c == mInputView) continue;
            mInputViewRoot.removeViewAt(i);
            removed++;
        }
        // ★ 2026-12-06：面板改挂 mCenterLayout（键盘之下）后，这里一并扫，防残留空壳。
        //   白名单 = 常驻容器/内置面板/当前及待关闭的面板，其余一律视为残留面板。
        //   ★ 2026-12-08：再加上计算器悬浮显示屏 —— 它是常驻悬浮层不是面板，扫掉就没输出了。
        if (mCenterLayout != null) {
            for (int i = mCenterLayout.getChildCount() - 1; i >= 0; i--) {
                View c = mCenterLayout.getChildAt(i);
                if (c == mInputViewRoot || c == mExpandedCandidateView || c == mSymbolsKeyboardView
                        || c == mClipboardKeyboardView || c == mCustomView || c == mClosingPanel)
                    continue;
                if (isCalcDisplay(c)) continue;
                mCenterLayout.removeViewAt(i);
                removed++;
            }
        }
        if (removed > 0) {
            try {
                TrimeService s = TrimeService.getInstance();
                if (s != null) s.panelLog("[RIV] removeStrayCustomViews removed=" + removed
                        + " mCustomView=" + (mCustomView == null ? "null" : mCustomView.getClass().getSimpleName()));
            } catch (Throwable ignored) {
            }
        }
    }

    /** ★ 2026-12-08：判断某个子 View 是不是计算器悬浮显示屏（tag = {@link #TAG_CALC_DISPLAY}）。 */
    private static boolean isCalcDisplay(View v) {
        if (v == null) return false;
        try {
            Object tag = v.getTag();
            return tag instanceof CharSequence
                    && TAG_CALC_DISPLAY.contentEquals((CharSequence) tag);
        } catch (Throwable ignored) {
            return false;
        }
    }

    /**
     * ★ 2026-11-05：keepToolbar=true 时保留顶部 candidate/toolbar 行，仅用自定义视图替换键盘区
     * （编辑盘需要工具栏常显）。否则沿用旧行为：整块 mCenterLayout 覆盖。
     * <p>★★ 2026-12-06 面板进出都播键盘 clip 动画；{@code animateClose=false} 用于候选展开等
     * 已有自己动画的路径（避免两路动画争抢同一个 clipBounds）。
     */
    public void showCustomView(View keyboardView, boolean keepToolbar) {
        showCustomView(keyboardView, keepToolbar, true);
    }

    public void showCustomView(View keyboardView, boolean keepToolbar, boolean animateClose) {
        if (mPreviewLayer != null) mPreviewLayer.clear();
        if(keyboardView!=mAiHandwritingView)hideAiHandwritingView();
        if(keyboardView!=mMenuView)hideMenu();
        // ★ 2026-12-06：捕获「即将关闭的 toolbar 面板」。它挂在 mCenterLayout 下层，必须**等键盘
        //   弹出动画结束后**再移除，否则关闭瞬间面板先闪没、键盘后冒出，没有过渡。
        final View closingPanel = (keyboardView == null && animateClose && mPanelInCenter && mCustomView != null)
                ? mCustomView : null;
        // ★ 2026-12-06：上一轮「关闭动画未跑完就再次切换」时残留的面板，趁现在摘掉，别留空壳。
        if (mClosingPanel != null && mClosingPanel.getParent() instanceof ViewGroup) {
            ((ViewGroup) mClosingPanel.getParent()).removeView(mClosingPanel);
            mClosingPanel = null;
        }
        if (mCustomView != null && mCustomView != closingPanel && mCustomView.getParent() instanceof ViewGroup) {
            ((ViewGroup) mCustomView.getParent()).removeView(mCustomView);
        }
        // ★ 2026-11-07：不管上面按引用删没删掉，这里再兜底清扫一次，杜绝残留面板
        removeStrayCustomViews();
        // 目标视图若还挂在别的父容器上（例如上一轮以 keepToolbar=false 挂在 mCenterLayout），
        // 先摘下来，否则 addView 会抛「already has a parent」。
        if (keyboardView != null && keyboardView.getParent() instanceof ViewGroup) {
            ((ViewGroup) keyboardView.getParent()).removeView(keyboardView);
        }
        mCustomView = keyboardView;
        if (keyboardView == null) {
            mInputViewRoot.setVisibility(View.VISIBLE);
            if (mInputView != null) mInputView.setVisibility(View.VISIBLE);
            // ★ 2026-11-07：面板撤掉后强制重排一次。否则窗口高度还按「面板在」时算的，
            //   收缩不同步会在键盘下方残留面板的两条边（微信里表现为两个色块）。
            mInputViewRoot.requestLayout();
            mCenterLayout.requestLayout();
            requestLayout();
            // ★ 2026-11-07：面板显示期间被延后的键盘切换（见 setKeyboard），现在补做。
            if (mPendingKeyboardId != null) {
                String pending = mPendingKeyboardId;
                mPendingKeyboardId = null;
                setKeyboard(pending);
            }
            if (closingPanel != null) {
                // ★ 2026-12-06：面板让位回键盘 —— 键盘**从下往上逐栏盖回**（与候选收起同款弹出动画），
                //   动画结束再摘面板，避免面板闪没。
                final View panel = closingPanel;
                mPanelInCenter = false;
                mClosingPanel = panel;
                animateKeyboardIn(() -> {
                    if (mClosingPanel == panel) mClosingPanel = null;
                    if (panel.getParent() instanceof ViewGroup)
                        ((ViewGroup) panel.getParent()).removeView(panel);
                });
            } else {
                mPanelInCenter = false;
            }
            return;
        }
        if (keyboardView == mAiHandwritingView) {
            // 1.1.1：手写面板保留候选/工具栏行，只替换键盘主体
            cancelKbAnim();
            mInputView.setVisibility(GONE);
            mInputViewRoot.addView(keyboardView, new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, 0, 1));
            mInputViewRoot.setVisibility(VISIBLE);
            return;
        }
        if (keepToolbar && mInputView != null) {
            // 保留工具栏（candidate 行）。
            // ★ 2026-12-06：面板改挂 **mCenterLayout 最底层**（index 0，键盘区位置 = 候选行高 + 键盘区高），
            //   键盘**不直接 GONE**，而是从上往下逐栏"撕掉"（clip top 0→h），露出下层面板 ——
            //   与候选展开同款撕纸动画（用户："撕掉数字这一栏，这一栏就显示下面的内容"）。
            mInputViewRoot.setVisibility(View.VISIBLE);
            mCandidateView.setVisibility(View.VISIBLE);
            android.widget.FrameLayout.LayoutParams lp =
                    new android.widget.FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ThemeManager.getKeyboardHeight());
            lp.topMargin = ThemeManager.getCandidateHeight();
            mCenterLayout.addView(mCustomView, 0, lp);
            mPanelInCenter = true;
            if (mInputView.getVisibility() == View.VISIBLE && mInputView.getHeight() > 0) {
                animateKeyboardOut();
            } else {
                // 面板 → 另一面板的切换：键盘本就 GONE，直接换内容，不做撕纸。
                mInputView.setVisibility(View.GONE);
            }
        } else {
            mPanelInCenter = false;
            mCenterLayout.addView(mCustomView, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
            mInputViewRoot.setVisibility(View.GONE);
        }
    }

    /**
     * ★ 2026-12-07 取消键盘 clip 动画并清干净残留的裁剪框。
     *
     * <p>修「快速连点展开/收起 ⇒ 键盘卡死只剩输入码」：
     * <ol>
     *   <li>展开/收起的 ValueAnimator 以前**没存进 {@code mKbAnim}**，谁也 cancel 不掉；
     *       连点时多个动画器同时往 {@code mInputView.setClipBounds} 写，最后谁赢看运气。</li>
     *   <li>展开动画的收尾回调 {@code kb.setVisibility(GONE)} 是**延后 280ms** 才跑的 ——
     *       用户在这期间点了「收起」，这个迟到回调就会在收起之后把键盘根容器藏掉，
     *       于是键盘区一片空白、只剩 preedit 输入码。</li>
     * </ol>
     * 所以：切状态前先把动画取消、把 clip 清回 null，别让它带着裁剪框活到下一状态。
     */
    private void cancelKbAnim() {
        if (mKbAnim != null) {
            mKbAnim.cancel();
            mKbAnim = null;
        }
        if (mInputView != null) mInputView.setClipBounds(null);
    }

    /**
     * ★ 2026-12-06 键盘「撕纸」逐栏消失（clip top 0→h，顶部先没），结束后 mInputView GONE。
     * <p>面板/候选面板挂在 mCenterLayout 下层，键盘被逐栏裁掉后自然露出，故键盘全程保持不透明。
     */
    private void animateKeyboardOut() {
        if (mInputView == null) return;
        int w = mInputView.getWidth(), h = mInputView.getHeight();
        mKbW = w;
        mKbH = h;
        if (h <= 0) {
            mInputView.setVisibility(View.GONE);
            return;
        }
        if (mKbAnim != null) mKbAnim.cancel();
        android.animation.ValueAnimator va = android.animation.ValueAnimator.ofInt(0, h);
        va.setDuration(200);
        va.setInterpolator(new AccelerateInterpolator());
        va.addUpdateListener(a -> mInputView.setClipBounds(
                new android.graphics.Rect(0, (int) a.getAnimatedValue(), w, h)));
        va.addListener(new android.animation.AnimatorListenerAdapter() {
            private boolean cancelled;

            @Override public void onAnimationCancel(android.animation.Animator a) {
                // ★ 2026-12-07：被取消就**立刻**清裁剪框并恢复可见 —— 之前这里只置个标志，
                //   clipBounds 会停在半截，下一次切换若没走到 end 回调，键盘就残留成"看不到"。
                cancelled = true;
                mInputView.setClipBounds(null);
                mInputView.setVisibility(View.VISIBLE);
            }

            @Override public void onAnimationEnd(android.animation.Animator a) {
                mInputView.setClipBounds(null);
                if (!cancelled) mInputView.setVisibility(View.GONE);
            }
        });
        mKbAnim = va;
        va.start();
    }

    /**
     * ★ 2026-12-06 键盘「弹出」逐栏盖回（clip top h→0，底部先回），结束后执行 {@code onEnd}。
     */
    private void animateKeyboardIn(Runnable onEnd) {
        if (mInputView == null) {
            if (onEnd != null) onEnd.run();
            return;
        }
        int w = mKbW > 0 ? mKbW : mInputView.getWidth();
        int h = mKbH > 0 ? mKbH : mInputView.getHeight();
        if (h <= 0) {
            if (onEnd != null) onEnd.run();
            return;
        }
        if (mKbAnim != null) mKbAnim.cancel();
        mInputView.setClipBounds(new android.graphics.Rect(0, h, w, h));
        android.animation.ValueAnimator va = android.animation.ValueAnimator.ofInt(h, 0);
        va.setDuration(200);
        va.setInterpolator(new DecelerateInterpolator());
        va.addUpdateListener(a -> mInputView.setClipBounds(
                new android.graphics.Rect(0, (int) a.getAnimatedValue(), w, h)));
        va.addListener(new android.animation.AnimatorListenerAdapter() {
            @Override public void onAnimationEnd(android.animation.Animator a) {
                mInputView.setClipBounds(null);
                if (onEnd != null) onEnd.run();
            }

            @Override public void onAnimationCancel(android.animation.Animator a) {
                // ★ 2026-12-07：入口一开始就把 clip 设成「完全裁掉」，被取消时必须立刻清回，
                //   否则键盘会一直留在 0 高裁剪态 = 整块空白。
                mInputView.setClipBounds(null);
            }
        });
        mKbAnim = va;
        va.start();
    }

    public void showExtractedCandidatesView(boolean b) {
        // ★★ 2026-12-06（修「弹出无动画」的真正根因）：必须先于 showCustomView(null) 捕获两个状态——
        //   ① 收起前是否处于展开态 wasExpanded；
        //   ② 键盘根容器此刻是否 GONE kbWasGone。
        // 原因：showCustomView(null) 的 null 分支会把 mInputViewRoot 设回 VISIBLE 并 requestLayout，
        //   旧代码在**之后**才读 kb.getVisibility() ⇒ rootWasGone 恒为 false ⇒ 弹出分支永远被跳过。
        //   （展开分支不依赖它，用的是当时可见的 getHeight()，所以撕纸动画一直正常。）
        final boolean wasExpanded = mShowExtractedCandidatesView;
        final boolean kbWasGone = mInputViewRoot != null && mInputViewRoot.getVisibility() != View.VISIBLE;
        // ★★ 2026-12-07 修「快速连点展开/收起 ⇒ 键盘卡死」：切状态前先取消上一轮还没跑完的
        //   clip 动画并清掉裁剪框。否则多个动画器同时写 clipBounds，最后一个可能把键盘裁成 0 高，
        //   或者它迟到的收尾回调在「收起」之后把键盘根容器设成 GONE。
        cancelKbAnim();
        // ★ 2026-12-01 实体键盘候选模式：不展开全屏候选面板（会操作已隐藏的键盘容器）。
        if (mCandidatesOnly && b) return;
        // ★ 2026-12-06：候选展开/收起有自己的 clip 动画，这里关掉面板的关闭动画（animateClose=false），
        //   否则两路动画会同时抢 mInputView 的 clipBounds。
        showCustomView(null, false, false);
        if (mExpandedCandidateView == null) {
            if (!b)
                return;
            mExpandedCandidateView = new ExpandedCandidateView(getContext());
            mExpandedCandidateView.setVisibility(View.GONE);
            // ★ 2026-12-07：候选面板放**最底层**（index 0，键盘之下）——展开时提前渲染在下层，
            //   键盘下沉/淡出让位时它**自然揭幕露出**（对齐 cyime KeyboardPanelReveal），而非键盘消失完才弹。
            mCenterLayout.addView(mExpandedCandidateView, 0,
                    new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        }
        mShowExtractedCandidatesView = b;
        if (mCandidateView != null) mCandidateView.setExpanded(b);   // ★ 2026-12-06：同步候选栏箭头旋转
        // ★ 2026-12-07（用户最终确认）：候选面板**提前渲染在键盘下层**（index 0，被不透明键盘盖住）。
        //   展开：键盘**不动**、保持不透明盖住候选，但**从上往下逐栏裁剪**（setClipBounds top 0→h）——
        //   数字排先被"撕掉"，那排露出下层候选，再 QWER…→空格排（用户："撕掉数字这一栏，数字这一栏就显示候选栏"）。
        //   收起：反向 clip top h→0（键盘从**下往上**逐栏盖回，即撕掉的逆过程：空格排先回、数字排最后回）——**弹出动画**。
        final View kb = mInputViewRoot;
        if (b) {
            mExpandedCandidateView.setData(mCandidateView.getData());
            mExpandedCandidateView.setIdx(mCandidateView.getIdx());
            mExpandedCandidateView.setVisibility(View.VISIBLE);
            if (mInputView != null && mInputView.getHeight() > 0) {
                mKbW = mInputView.getWidth();
                mKbH = mInputView.getHeight();
                final int w = mKbW, h = mKbH;
                kb.animate().cancel();
                if (mKbAnim != null) mKbAnim.cancel();   // ★ 2026-12-07：清掉残留 clip，别两个动画器打架
                android.animation.ValueAnimator va = android.animation.ValueAnimator.ofInt(0, h);
                va.setDuration(200);
                va.setInterpolator(new AccelerateInterpolator());
                va.addUpdateListener(a -> mInputView.setClipBounds(
                        new android.graphics.Rect(0, (int) a.getAnimatedValue(), w, h)));
                va.addListener(new android.animation.AnimatorListenerAdapter() {
                    @Override public void onAnimationEnd(android.animation.Animator a) {
                        mInputView.setClipBounds(null);
                        // ★★ 2026-12-07 修「卡死」：只有**仍处于展开态**才隐藏键盘根容器。
                        //   这个回调是延后 280ms 跑的，用户在这期间点「收起」之后，它照样会触发；
                        //   不加判断就会在收起之后把键盘藏掉 ⇒ 键盘区空白、只剩输入码。
                        if (mShowExtractedCandidatesView) kb.setVisibility(View.GONE);
                    }
                });
                mKbAnim = va;   // ★ 存起来，下一轮切换时才能 cancel 掉它
                va.start();
            } else {
                kb.setVisibility(View.GONE);
            }
        } else {
            mExpandedCandidateView.setVisibility(View.GONE);
            kb.animate().cancel();
            kb.setVisibility(View.VISIBLE);
            // ★ 用方法开头捕获的状态判断（showCustomView(null) 已把 kb 设回 VISIBLE，之后再读可见性无意义）。
            boolean animPopIn = (kbWasGone || wasExpanded);
            if (animPopIn && mInputView != null) {
                // ★ 2026-12-06：键盘**弹出动画**——clip top h→0，从下往上逐栏盖回（撕掉逆过程）。
                //   用缓存宽高（GONE 时 getHeight 为 0 会跳过动画）；缓存无效时兜底取当前值。
                final int w = mKbW > 0 ? mKbW : mInputView.getWidth();
                final int h = mKbH > 0 ? mKbH : mInputView.getHeight();
                if (h > 0) {
                    if (mKbAnim != null) mKbAnim.cancel();   // ★ 2026-12-07：先停掉展开那次动画
                    mInputView.setClipBounds(new android.graphics.Rect(0, h, w, h));
                    android.animation.ValueAnimator va = android.animation.ValueAnimator.ofInt(h, 0);
                    va.setDuration(200);
                    va.setInterpolator(new DecelerateInterpolator());
                    va.addUpdateListener(a -> mInputView.setClipBounds(
                            new android.graphics.Rect(0, (int) a.getAnimatedValue(), w, h)));
                    va.addListener(new android.animation.AnimatorListenerAdapter() {
                        @Override public void onAnimationEnd(android.animation.Animator a) { mInputView.setClipBounds(null); }
                        @Override public void onAnimationCancel(android.animation.Animator a) { mInputView.setClipBounds(null); }
                    });
                    mKbAnim = va;   // ★ 2026-12-07：存起来才能在下一次切换时 cancel
                    va.start();
                }
            }
            if (mExpandedCandidateView != null) {
                mCandidateView.setData(mExpandedCandidateView.getData());
                mCandidateView.setIdx(mExpandedCandidateView.getIdx());
            }
        }
    }

    public void showSymbolsView(boolean b) {
        showCustomView(null);
        if (mSymbolsKeyboardView == null) {
            if (!b)
                return;
            mSymbolsKeyboardView = new SymbolsKeyboardView(getContext());
            mSymbolsKeyboardView.setVisibility(View.GONE);
            mCenterLayout.addView(mSymbolsKeyboardView, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        }
        mInputViewRoot.setVisibility(!b ? View.VISIBLE : View.GONE);
        mSymbolsKeyboardView.setVisibility(b ? View.VISIBLE : View.GONE);
    }

    private final Runnable mUpdateCandidateRunnable = () -> {
        if (mShowExtractedCandidatesView) mExpandedCandidateView.show();
        else mCandidateView.show(mStartIdx);
    };

    public void updateCandidate() {
        // ★ 2026-10-25：原来是 postDelayed(..., 10)。
        //   去重靠的是「removeCallbacks + 只留一个 Runnable」，**不依赖那 10ms 延迟** ——
        //   post(0) 一样会把同一帧内的多次调用合并成一次（旧的被 remove 掉），
        //   但那 10ms 是实打实加在每一次候选刷新上的固定延迟：
        //   按一个键 → 引擎算完 → 再等 10ms 才 show ⇒ 60fps 下接近一整帧，肉眼就是「候选出得慢」。
        //   去掉后语义完全不变，只是早 10ms 出字。
        mHandler.removeCallbacks(mUpdateCandidateRunnable);
        mHandler.post(mUpdateCandidateRunnable);
    }

    private final Runnable mFilterCandidateRunnable = () -> {
        if (mShowExtractedCandidatesView) mExpandedCandidateView.update();
        else mCandidateView.update();
    };

    public void filterCandidate() {
        // 必须有延迟（如 10-20ms），才能在 Handler 队列中起到去重效果
        mHandler.removeCallbacks(mFilterCandidateRunnable);
        mHandler.postDelayed(mFilterCandidateRunnable, 10);
    }

    // 1. 定义一个成员变量保存上一次的内容，用于比对去重
    private String mLastComposingText = "";

    private boolean mHasComposition;
    // 2. 复用 Runnable，避免频繁 GC 产生内存抖动
    private final Runnable mComposingRunnable = new Runnable() {
        @Override
        public void run() {
            String s = mLastComposingText;

            if(isMenuVisible()||isAiHandwritingVisible()){mPreedit.setVisibility(INVISIBLE);return;}

            if (TextUtils.isEmpty(s)) {
                mPreedit.setVisibility(View.INVISIBLE);
            } else {
                mPreedit.setVisibility(View.VISIBLE);

                // 核心优化：使用 setTranslationY 代替 LayoutParams
                // 这只会触发重绘（Repaint），不会触发重布局（Relayout），性能提升巨大
                 /*if(floatMode) {
                    float targetY = mRoot.getY() - mPreedit.getHeight();
                    mPreedit.setTranslationY(targetY);
                    mPreedit.setTranslationX(mRoot.getX());
                } else {
                     float targetY = mRoot.getTop() - mPreedit.getHeight();
                     mPreedit.setTranslationY(targetY);
                     mPreedit.setTranslationX(mCenterLayout.getX());
                 }*/
            }
            mStartIdx = 0;
            if (mHasComposition)
                mStartIdx = mPreedit.setWindow(mCompositionMinLength);
            else
                mPreedit.setText(s);
        }
    };

    public void setComposingText(String s) {
        // 3. 在非 UI 线程预判：如果内容没变，直接拦截，不向主线程发消息
        if (s == null) s = "";
        //if (s.equals(mLastComposingText)) return;

        mLastComposingText = s;

        // 4. 防抖处理：移除旧任务，确保主线程只处理最后一次更新
        mHandler.removeCallbacks(mComposingRunnable);
        mHandler.post(mComposingRunnable);
    }

    // 1. 成员变量复用，减少 GC 压力
    private String mLastCloudText = "";

    private final Runnable mCloudRunnable = new Runnable() {
        @Override
        public void run() {
            // 这里的 s 直接取最新的 mLastCloudText
            String s = mLastCloudText;
            if(isMenuVisible()||isAiHandwritingVisible()){mCloud.setVisibility(INVISIBLE);return;}
            mCloud.setText(s);

            if (TextUtils.isEmpty(s)) {
                mCloud.setVisibility(View.INVISIBLE);
            } else {
                mCloud.setVisibility(View.VISIBLE);

                // 2. 性能核心：使用 TranslationY 避开 RequestLayout
                // 这样只会触发重绘（Invalidate），不会导致主线程计算整棵布局树
                if (Config.isFloatMode()) {
                    float targetY = mRoot.getTop() - mRoot.getY() - mCloud.getHeight();
                    mCloud.setTranslationY(targetY);
                    mCloud.setTranslationX(-(TrimeService.getInstance().getMaxWidth() - floatVisualLeft() - floatVisualWidth()));
                } else {
                    float targetY = mRoot.getTop() - mCloud.getHeight();
                    mCloud.setTranslationY(targetY);
                    mCloud.setTranslationX(-(TrimeService.getInstance().getMaxWidth() - mCenterLayout.getX() - mCenterLayout.getWidth()));
                }
            }
        }
    };

    public void setCloudText(String s) {
        // 3. 内容一致性拦截
        if (s == null) s = "";
        if (s.equals(mLastCloudText)) return;

        mLastCloudText = s;

        // 4. 防抖：撤回尚未执行的任务，确保消息队列始终只有一个最新任务
        mHandler.removeCallbacks(mCloudRunnable);
        mHandler.post(mCloudRunnable);
    }

    /** 面板显示期间收到的键盘切换请求，等面板关闭后再补做（避免「按方向键就把编辑盘拆掉」）。 */
    private String mPendingKeyboardId = null;

    public void setKeyboard(String id) {
        if (!isActive() || id == null) return;
        mHandler.post(() -> {
            if (!isActive()) return;
            // ★ 2026-12-19：菜单 id 也走本地老菜单（SwitchBoard），不用上游 MenuKeyboardView
            if("menu".equals(id)){if(mService!=null)mService.toggleSwitchBoard();return;}
            if(AiHandwritingView.KEYBOARD_ID.equals(id)){showAiHandwritingView();return;}
            hideAiHandwritingView();
            hideMenu();
            // ★★ 2026-11-07 修复「编辑盘按方向键就退出 + 底部残留两块色块 + 之后所有面板都变编辑盘」：
            //   ① 为什么按 ↑ 会退出：微信里移动光标会重连输入会话 ⇒ onStartInput ⇒ setKeyboard，
            //      而 setKeyboard 的 default 分支会 showSymbolsView(false) → showCustomView(null)，
            //      顺手把编辑盘摘掉、并把 mInputView 设回 VISIBLE。
            //   ② 为什么屏幕下方剩两块色块：keepToolbar 模式下编辑盘挂在 **mInputViewRoot** 里，
            //      但旧代码只从 mCenterLayout 上 removeView ⇒ 删了个寂寞；mInputView 恢复可见后
            //      把残留的编辑盘顶出屏幕，只剩它顶部「撤销 / 删除」两个键露在外面
            //      （用户看到的两个色块）。mInputViewRoot 设了 clipChildren=false，所以能画到容器外。
            //   ③ 为什么之后点剪贴板/统计还是编辑盘：残留视图排在 mInputViewRoot 末尾，
            //      新面板只能加在它后面，一起被挤出屏幕。
            //   正确做法：面板显示期间**完全不动面板**，只记下待切换的键盘 id；
            //   等用户主动关面板时（showCustomView(null)）再把这次切换补做掉。
            if (mCustomView != null) {
                mPendingKeyboardId = id;
                try {
                    TrimeService ts = TrimeService.getInstance();
                    if (ts != null) ts.panelLog("[RIV] setKeyboard " + id + " 延后（面板 "
                            + mCustomView.getClass().getSimpleName() + " 正在显示）");
                } catch (Throwable ignored) {
                }
                return;
            }
            removeStrayCustomViews();
            switch (id) {
                //case "symbols_ext":
                //    showSymbolsView(true);
                //    return;
                case "candidate":
                    showExtractedCandidatesView(true);
                    return;
                case "clipboard":
                    showClipboardView(true);
                    return;
                case "phrase":
                    showClipboardView(true);
                    mClipboardKeyboardView.showPhrase();
                    return;
                default:
                    showSymbolsView(false);
                    mInputView.setKeyboard(id);
                    return;
            }
        });
    }

    public boolean isShifted() {
        return mInputView.isShifted();
    }

    public void setShifted(boolean shifted) {
        mInputView.setShifted(shifted);
    }

    public void invalidateAllKeys() {
        if (!isActive()) return;
        refreshMenu();
        refreshRuntimeOptions();
        if (isAiHandwritingVisible()) mAiHandwritingView.refreshCandidateCodes();
        if (mInputView != null) mInputView.invalidateAllKeys();
        if (mCandidateView != null) {
            boolean _hide_candidate = ThemeManager.isCandidateHidden();
            int visibility = _hide_candidate ? GONE : VISIBLE;
            int previous = mCandidatesOnly ? mSoftCandidateVisibility : mCandidateView.getVisibility();
            // 实体键盘模式下只记录软键盘的可见性，不能隐藏独立工具栏或候选栏。
            if (visibility != previous) {
                ViewGroup.LayoutParams lp = mRoot.getLayoutParams();
                if (_hide_candidate) {
                    mCandidateView.setVisibility(GONE);
                    lp.height -= ThemeManager.getCandidateHeight();
                } else {
                    mCandidateView.setVisibility(VISIBLE);
                    lp.height += ThemeManager.getCandidateHeight();
                }
                mRoot.setLayoutParams(lp);
            }
            mCandidateView.invalidateAllKeys();
            mRoot.requestApplyInsets();
        }
        if (mExpandedCandidateView != null) mExpandedCandidateView.invalidateAllKeys();
        if (mPreedit != null) {
            mHandler.removeCallbacks(mComposingRunnable);
            mHandler.post(mComposingRunnable);
        }
    }

    private void refreshRuntimeOptions() {
        Config.set_hide_comment(Rime.getRimeOption("_hide_comment"));
        Config.set_hide_key_hint(Rime.getRimeOption("_hide_key_hint"));
        Config.setFeedbackDisabled(Rime.getRimeOption("_disable_vibration"),
                Rime.getRimeOption("_disable_sound"));
    }

    public static int getNavigationBarHeight(View view) {
        // 获取当前 View 挂载窗口的 Insets
        WindowInsetsCompat insets = ViewCompat.getRootWindowInsets(view);
        if (insets != null) {
            // 直接读取底部导航栏高度 (px)
            return insets.getInsets(WindowInsetsCompat.Type.navigationBars()).bottom;
        }
        return 0;
    }

    public void showClipboardView(boolean b) {
        // ★ 2026-12-01 实体键盘候选模式：剪贴板面板在隐藏的键盘容器里，不打开。
        if (mCandidatesOnly && b) return;
        if (!b && mCandidatesOnly) return;
        showCustomView(null);
        if (mClipboardKeyboardView == null) {
            if (!b)
                return;
            mClipboardKeyboardView = new ClipboardKeyboardView(getContext());
            mClipboardKeyboardView.setVisibility(View.GONE);
            mCenterLayout.addView(mClipboardKeyboardView, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        }
        mClipboardKeyboardView.setVisibility(b ? View.VISIBLE : View.GONE);
        mInputViewRoot.setVisibility(!b ? View.VISIBLE : View.GONE);
        if (!b)
            return;
        mClipboardKeyboardView.show();

    }

    public void showToolbarView(boolean b) {
        mCandidateView.showToolbarView(b);
    }

    /** ★ 2026-10-12：语音输入状态转发给候选栏/工具栏（语音键变色） */
    public void setVoiceState(int state) {
        if (mCandidateView != null) {
            mCandidateView.setVoiceState(state);
        }
        if (mVoiceWave != null) {
            showVoiceWave(state == TrimeService.VOICE_LISTENING);
        }
    }

    /**
     * ★ 2026-11-22：显示/隐藏波形，并同步遮住工具栏那一行的图标。
     *
     * <p>用户要求：录音时 toolbar 位置**全部图标都不显示**，只显示波浪；点波浪停止收音。
     */
    private void showVoiceWave(boolean on) {
        if (on) {
            layoutVoiceWaveOverCandidateRow();
            if (mVoiceWave.getVisibility() != View.VISIBLE) {
                mVoiceWave.setVisibility(View.VISIBLE);
                mVoiceWave.start();
            }
            if (mCandidateView != null) mCandidateView.setVoiceOverlay(true);
        } else {
            if (mVoiceWave.getVisibility() == View.VISIBLE) mVoiceWave.stop();
            if (mCandidateView != null) mCandidateView.setVoiceOverlay(false);
        }
    }

    /** 把波形铺在候选栏/工具栏那一行上（同一屏幕矩形，整行可点）。 */
    private void layoutVoiceWaveOverCandidateRow() {
        if (mCandidateView == null || mVoiceWave == null) return;
        ViewGroup.LayoutParams p = mVoiceWave.getLayoutParams();
        if (!(p instanceof FrameLayout.LayoutParams)) return;
        int[] cv = new int[2];
        int[] rv = new int[2];
        mCandidateView.getLocationInWindow(cv);
        getLocationInWindow(rv);
        FrameLayout.LayoutParams lp = (FrameLayout.LayoutParams) p;
        lp.gravity = Gravity.TOP | Gravity.LEFT;
        lp.leftMargin = cv[0] - rv[0];
        lp.topMargin = cv[1] - rv[1];
        lp.width = mCandidateView.getWidth();
        lp.height = mCandidateView.getHeight();
        mVoiceWave.setLayoutParams(lp);
    }

    /** ★ 2026-11-22：把音量等级喂给波形（0..1，由 ASR 的 onRmsChanged 传来）。 */
    public void setVoiceLevel(float level) {
        if (mVoiceWave != null && mVoiceWave.getVisibility() == View.VISIBLE) {
            mVoiceWave.setLevel(level);
        }
    }

    /**
     * ★ 2026-10-17：打字速度转发给工具栏（显示在收起键 ▽ 上）。
     * speed=0 ⇒ 恢复成纯 ▽。
     */
    public void setTypingSpeed(int speed) {
        if (mCandidateView != null) {
            mCandidateView.getToolbar().setSpeed(speed);
        }
    }

    /** ★ 2026-10-19：词组提醒 —— 逐字上屏的字可组成词库词组时，工具栏浮动提示（纯提示）。 */
    public void showDictHint(List<String> words) {
        if (mCandidateView == null || mCandidateView.getToolbar() == null) {
            android.util.Log.w("DictHintUi", "root: candidateView=" + (mCandidateView == null ? "null" : "ok")
                    + " toolbar=" + (mCandidateView == null || mCandidateView.getToolbar() == null ? "null" : "ok"));
            return;
        }
        mCandidateView.getToolbar().showDictHint(words);
    }

    /**
     * ★ 2026-10-27：短信验证码条。
     *
     * @param code 已解析出的验证码；null / 空 ⇒ 显示「去授权」引导态
     */
    public void showSmsCode(String code) {
        if (mCandidateView == null || mCandidateView.getToolbar() == null) return;
        mCandidateView.getToolbar().showSmsCode(code);
    }

    /** 通知监听被系统杀掉时的恢复引导（转发到 ToolbarView）。 */
    public void showListenerGuide() {
        if (mCandidateView == null || mCandidateView.getToolbar() == null) return;
        mCandidateView.getToolbar().showListenerGuide();
    }

    public void dismissSmsCode() {
        if (mCandidateView == null || mCandidateView.getToolbar() == null) return;
        mCandidateView.getToolbar().dismissSmsCode();
    }

    /** ★ 2026-10-12：复制到剪贴板后，把内容显示到工具栏上（同文行为）。 */
    public void showClipboardSuggestion(CharSequence text) {
        if (mCandidateView != null) {
            mCandidateView.showClipboardSuggestion(text);
        }
    }

    /** ★ 2026-10-22：图片剪贴板（同步拉下来 / 本地复制图片）显示到工具栏上。 */
    public void showClipboardFileSuggestion(android.net.Uri uri, String mime, String name) {
        if (mCandidateView != null) {
            mCandidateView.showClipboardFileSuggestion(uri, mime, name);
        }
    }

    /** ★ 2026-10-12：收起工具栏上的剪贴板建议条。 */
    public void dismissClipboardSuggestion() {
        if (mCandidateView != null) {
            mCandidateView.dismissClipboardSuggestion();
        }
    }

    public void setAsciiMode(boolean asciiMode) {
        mInputView.setAsciiMode(asciiMode);
    }

    public void setSchema(String id) {
        mHandler.post(new Runnable() {
            @Override
            public void run() {
                Function.saveString(getContext(), "select_schema_id", id);
                String soft_cursor_key = "soft_cursor";
                Rime.setRimeOption(soft_cursor_key, true); //軟光標
                mService.reloadTheme();
                //mInputView.setKeyboard(id);
                //mCandidateView.setSchema(id);
            }
        });
    }

    public boolean prevCandidate() {
        return mCandidateView.prevCandidate();
    }

    public boolean nextCandidate() {
        return mCandidateView.nextCandidate();
    }

    public void setCandidates(final ArrayList<CandidateItem> items) {
        mHandler.post(new Runnable() {
            @Override
            public void run() {
                mCandidateView.setData(items);
                // ★ 2026-12-01：组字/有菜单时保留工具栏（实体键盘候选栏需要常驻操作入口）。
                showToolbarView(items.isEmpty() && !Rime.isComposing() && !Rime.hasMenu());
            }
        });
    }

    public void setSmallMode(boolean value) {
        Config.setSmallMode(value);
        mHandler.post(new Runnable() {
            @Override
            public void run() {
                setTheme(Config.getTheme());
            }
        });
    }

    public void setFloatMode(boolean value) {
        boolean changed = Config.isFloatMode() != value;
        Config.setFloatMode(value);
        // ★ 每次切进悬浮都从居中开始：旧版 mRoot 宽度错成 0.8 倍时拖动存下的
        //   float_mode_x 在新满宽缩放下会让键盘明显偏右（左空 180px、右贴边）。
        //   悬浮中拖动仍会保存位置，主题重建不丢；重新开启则重置居中。
        if (value && changed) {
            Config.setFloatModeX(0);
            Config.setFloatModeY(0);
        }
        mHandler.post(new Runnable() {
            @Override
            public void run() {
                setTheme(Config.getTheme());
            }
        });
    }

    public void setComposition(CharSequence c) {
        mHandler.post(new Runnable() {
            @Override
            public void run() {
                mPreedit.setText(c);
                if(isMenuVisible())mPreedit.setVisibility(INVISIBLE);
            }
        });
    }

    public void addCompositions(ArrayList<String> list) {
        mHandler.post(new Runnable() {
            @Override
            public void run() {
                mPreedit.addCompositions(list);
            }
        });
    }

    public InputView getInputView() {
        return mInputView;
    }

    /**
     * ★★ 2026-10-22：按「当前键盘」重算键盘区 / 内容区高度并重排。
     *
     * <p>主题样式的 keyboard.height 对所有键盘一律生效，但 keyboards/*.lua 可以自己声明
     * 总高（{@link ThemeManager#setKeyboardHeightDp}）—— 26 键只有 4 行，声明 200dp，
     * 比 5 行的 40 键（250dp）矮一行。切换键盘后必须同步这里的 LayoutParams，
     * 否则要么键区被拉高、要么底部空出一截。
     *
     * <p>幂等：高度没变化时只是 requestLayout，不会重建视图。
     */
    public void applyKeyboardHeight() {
        if (mInputView == null || mCenterLayout == null) return;
        int kh = ThemeManager.getKeyboardHeight();
        ViewGroup.LayoutParams lp = mInputView.getLayoutParams();
        boolean changed = false;
        if (lp != null && lp.height != kh) {
            lp.height = kh;
            mInputView.setLayoutParams(lp);
            changed = true;
        }
        int ch = ThemeManager.getContentHeight();
        ViewGroup.LayoutParams clp = mCenterLayout.getLayoutParams();
        if (clp != null && clp.height != ch) {
            clp.height = ch;
            mCenterLayout.setLayoutParams(clp);
            changed = true;
        }
        if (changed) {
            requestLayout();
            Log.w("RootInputView", "applyKeyboardHeight: kb=" + kh + " content=" + ch);
        }
    }

    public CandidateView getCandidateView() {
        return mCandidateView;
    }

    /**
     * ★ 2026-10-12 本地定制：键盘区域容器（FrameLayout，内含 候选/工具栏行 + 键盘）。
     * 供「方案开关板」（{@code SwitchBoard}）作为浮层挂进来，实现同文那样
     * **在键盘位置原地展开**的效果（而不是弹出悬浮对话框）。
     */
    public FrameLayout getCenterLayout() {
        return mCenterLayout;
    }


    public void onUpdateCursorAnchorInfo(CursorAnchorInfo cursorAnchorInfo) {
        if (cursorAnchorInfo == null)
            return;
        int i = cursorAnchorInfo.getComposingTextStart();
        RectF bounds = null;
        if ((winPos == WindowsPositionType.LEFT || winPos == WindowsPositionType.LEFT_UP) && i >= 0)
            bounds = cursorAnchorInfo.getCharacterBounds(i);
        if (bounds != null) {
            mPopupRectF.set(bounds);
        } else {
            float x = cursorAnchorInfo.getInsertionMarkerHorizontal();
            mPopupRectF.set(x, cursorAnchorInfo.getInsertionMarkerTop(),
                    x, cursorAnchorInfo.getInsertionMarkerBottom());
        }
        if (cursorAnchorInfo.getMatrix() != null)
            cursorAnchorInfo.getMatrix().mapRect(mPopupRectF);
        // ★ 2026-12-01：过滤无效坐标（部分系统 insertion marker 为 NaN/Infinity）。
        mCursorAnchorValid = finite(mPopupRectF.left) && finite(mPopupRectF.top)
                && finite(mPopupRectF.right) && finite(mPopupRectF.bottom);
        if (!mCursorAnchorValid) mPopupRectF.setEmpty();
        // ★ 2026-12-01 实体键盘：光标移动时让候选栏跟随。
        // ★ 2026-12-02：CURSOR_UPDATE_MONITOR 下这里可能每帧回调，改为合并到下一帧再定位，
        //   否则 setTranslationY 每帧触发整窗重绘，屏幕会持续闪动。
        if (mCandidatesOnly) {
            if (mHardwareBar != null) requestHardwareBarPosition();
            else requestLayout();
        }
    }

    private static boolean finite(float value) {
        return !Float.isNaN(value) && !Float.isInfinite(value);
    }

    private boolean isWinFixed() {
        return winPos != WindowsPositionType.LEFT && winPos != WindowsPositionType.RIGHT && winPos != WindowsPositionType.LEFT_UP && winPos != WindowsPositionType.RIGHT_UP;
    }

    public void updateWindow(int offsetX, int offsetY) {
        winPos = WindowsPositionType.DRAG;
        winX = offsetX;
        winY = offsetY;
        mPreedit.setTranslationX(winX);
        mPreedit.setTranslationY(winY);
    }


}
