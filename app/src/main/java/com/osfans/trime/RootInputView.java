/*
 * SPDX-FileCopyrightText: 2015 - 2026 Rime community
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package com.osfans.trime;

import android.annotation.SuppressLint;
import android.content.Context;
import android.graphics.RectF;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.text.TextUtils;
import android.util.Log;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewConfiguration;
import android.view.ViewGroup;
import android.view.Window;
import android.view.WindowInsets;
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
import com.osfans.trime.keyboard.SymbolsKeyboardView;
import com.osfans.trime.theme.Style;
import com.osfans.trime.theme.ThemeManager;
import com.osfans.trime.util.Function;

import java.util.ArrayList;
import java.util.List;

public class RootInputView extends FrameLayout {

    // 2. 成员变量 - UI 根布局与框架
    private LinearLayout mRoot;
    private LinearLayout mInputViewRoot;
    private FrameLayout mLeftLayout;
    private FrameLayout mRightLayout;
    private KeyView mLeftButton;
    private KeyView mRightButton;

    // 成员变量 - 核心组件视图
    private CandidateView mCandidateView;
    private InputView mInputView;
    private ExpandedCandidateView mExpandedCandidateView;
    private SymbolsKeyboardView mSymbolsKeyboardView;
    private Composition mPreedit;
    private TextView mCloud;
    private FrameLayout mCenterLayout;
    private View mCustomView;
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

    public RootInputView(@NonNull Context context) {
        super(context);
        initView(context);
        //setFitsSystemWindows(false);
    }

    @Override
    protected void onMeasure(int widthMeasureSpec, int heightMeasureSpec) {
        try {
            super.onMeasure(widthMeasureSpec, heightMeasureSpec);
        } catch (Exception e) {
            e.printStackTrace();
            //setMeasuredDimension(TrimeService.getInstance().getWidth(),TrimeService.getInstance().getHeight());
        }
    }

    @SuppressLint({"ClickableViewAccessibility", "AppCompatCustomView"})
    private void initView(@NonNull Context context) {
        mMaxWidth = TrimeService.getInstance().getMaxWidth();
        boolean floatMode = Config.isFloatMode();
        setClipChildren(false);
        setClipToPadding(false);
        mHasComposition = ThemeManager.getStyle().hasKey("composition");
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
        mRoot = floatMode ? new LinearLayout(context) {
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
        } : new LinearLayout(context);

        mRoot.setClipChildren(false);
        mRoot.setClipToPadding(false);
        mRoot.setOrientation(LinearLayout.HORIZONTAL);
        if (Config.isSmallMode()) {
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
                            break;
                        case MotionEvent.ACTION_MOVE:
                            if (isSelected()) {
                                float x = event.getRawX();
                                mWidth = (mLastW - (x - mLastX));
                                mCenterLayout.setScaleX(mWidth / mLastW);
                                mCenterLayout.setTranslationX(-(mWidth - mLastW) / 2);
                                mLeftButton.setTranslationX(-(mWidth - mLastW));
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
                            break;
                        case MotionEvent.ACTION_MOVE:
                            if (isSelected()) {
                                float x = event.getRawX();
                                mWidth = (mLastW + (x - mLastX));
                                mCenterLayout.setScaleX(mWidth / mLastW);
                                mCenterLayout.setTranslationX((mWidth - mLastW) / 2);
                                mRightButton.setTranslationX((mWidth - mLastW));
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


        mCenterLayout = new FrameLayout(context);
        mCenterLayout.setClipChildren(false);
        mCenterLayout.setClipToPadding(false);
        if (Config.isSmallMode())
            mRoot.addView(mLeftLayout, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ThemeManager.getContentHeight(), 1));
        mRoot.addView(mCenterLayout, new LinearLayout.LayoutParams(trime.getWidth(), ThemeManager.getContentHeight()));
        if (Config.isSmallMode())
            mRoot.addView(mRightLayout, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ThemeManager.getContentHeight(), 1));

        mInputViewRoot = new LinearLayout(context);
        mInputViewRoot.setClipChildren(false);
        mInputViewRoot.setClipToPadding(false);
        mInputViewRoot.setOrientation(LinearLayout.VERTICAL);
        mCenterLayout.addView(mInputViewRoot, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        mCandidateView = new CandidateView(context);
        mInputView = new InputView(context);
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
                    mPreedit.setTranslationX(mRoot.getX() + mCenterLayout.getX());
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
                                x = mCenterLayout.getWidth() - mPreedit.getWidth() + (int) mRoot.getX() + (int) mCenterLayout.getX();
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
                                x = (int) mRoot.getX();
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
                if (x > mMaxWidth - mPreedit.getWidth()) {
                    x = mMaxWidth - mPreedit.getWidth();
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
        Style preeditColor = ThemeManager.getStyle().getStyle("preedit");
        mPreedit.setTextColor(preeditColor.getTextColor(0xffaaaaaa));
        mPreedit.setBackground(preeditColor.getBackground(0xff888888));
        mPreedit.setTextSize(TypedValue.COMPLEX_UNIT_DIP, preeditColor.getTextSize(18));
        int pd = ThemeManager.dp2px(4);
        mPreedit.setPadding(pd, pd, pd, pd);
        mPreedit.setVisibility(View.INVISIBLE);
        //mPreedit.setText(" ");

        mCloud = new TextView(context);
        mCloud.setTextColor(preeditColor.getTextColor(0xffaaaaaa));
        mCloud.setBackground(preeditColor.getBackground(0xff888888));
        mCloud.setTextSize(TypedValue.COMPLEX_UNIT_DIP, preeditColor.getTextSize(18));
        mCloud.setPadding(pd, pd, pd, pd);
        mCloud.setVisibility(View.INVISIBLE);
        mCloud.setText(" ");
        addView(mRoot, new FrameLayout.LayoutParams(floatMode ? ViewGroup.LayoutParams.WRAP_CONTENT : ViewGroup.LayoutParams.MATCH_PARENT, ThemeManager.getHeight(), Gravity.BOTTOM));
        addView(mPreedit, new FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.TOP | Gravity.LEFT));
        addView(mCloud, new FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.TOP | Gravity.RIGHT));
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
        if (Config.isSmallMode()) {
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
                                    mWidth = (mLastW + (x - mLastX));
                                    mCenterLayout.setScaleX(mWidth / mLastW);
                                    mCenterLayout.setTranslationX((mWidth - mLastW) / 2);
                                    mRightButton.setTranslationX((mWidth - mLastW));
                                }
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
        if (Rime.getRimeOption("_hide_candidate"))
            mCandidateView.setVisibility(GONE);
        else
            mCandidateView.setVisibility(VISIBLE);
        Config.set_hide_comment(Rime.getRimeOption("_hide_comment"));
        Config.set_hide_key_hint(Rime.getRimeOption("_hide_key_hint"));

    }

    public View getRoot() {
        return mRoot;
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
        removeAllViews();
        initView(getContext());
    }

    public void setStyle(String theme) {
        // ★★ 2026-10-25：符号面板的样式字段是构造时固化的（final），换配色只能重建。
        //   置空后 removeAllViews() 会把它从 mCenterLayout 摘掉，随后 initView() 里的
        //   prewarmSymbolsView() 按新样式重新预热一份。
        //   （键盘区不重建：InputView 的视图缓存是静态的，重建时会命中缓存原地换肤。）
        mSymbolsKeyboardView = null;
        removeAllViews();
        initView(getContext());
    }

    public void showCustomView(View keyboardView) {
        showCustomView(keyboardView, false);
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
        if (removed > 0) {
            try {
                TrimeService s = TrimeService.getInstance();
                if (s != null) s.panelLog("[RIV] removeStrayCustomViews removed=" + removed
                        + " mCustomView=" + (mCustomView == null ? "null" : mCustomView.getClass().getSimpleName()));
            } catch (Throwable ignored) {
            }
        }
    }

    /**
     * ★ 2026-11-05：keepToolbar=true 时保留顶部 candidate/toolbar 行，仅用自定义视图替换键盘区
     * （编辑盘需要工具栏常显）。否则沿用旧行为：整块 mCenterLayout 覆盖。
     */
    public void showCustomView(View keyboardView, boolean keepToolbar) {
        if (mCustomView != null && mCustomView.getParent() instanceof ViewGroup) {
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
            return;
        }
        if (keepToolbar && mInputView != null) {
            // 保留工具栏（candidate 行），把编辑盘放进键盘区
            mInputViewRoot.setVisibility(View.VISIBLE);
            mCandidateView.setVisibility(View.VISIBLE);
            mInputView.setVisibility(View.GONE);
            mInputViewRoot.addView(mCustomView,
                    new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ThemeManager.getKeyboardHeight()));
        } else {
            mCenterLayout.addView(mCustomView, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
            mInputViewRoot.setVisibility(View.GONE);
        }
    }

    public void showExtractedCandidatesView(boolean b) {
        showCustomView(null);
        if (mExpandedCandidateView == null) {
            if (!b)
                return;
            mExpandedCandidateView = new ExpandedCandidateView(getContext());
            mExpandedCandidateView.setVisibility(View.GONE);
            mCenterLayout.addView(mExpandedCandidateView, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        }
        mExpandedCandidateView.setVisibility(b ? View.VISIBLE : View.GONE);
        mInputViewRoot.setVisibility(!b ? View.VISIBLE : View.GONE);
        mShowExtractedCandidatesView = b;
        if (b) {
            mExpandedCandidateView.setData(mCandidateView.getData());
            mExpandedCandidateView.setIdx(mCandidateView.getIdx());
        } else {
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
        long _t0 = android.os.SystemClock.elapsedRealtimeNanos();
        if (mShowExtractedCandidatesView) mExpandedCandidateView.show();
        else mCandidateView.show(mStartIdx);
        // ★ 仅 debug：测候选栏刷新本身的耗时（这是「出字」的最后一环）
        if (com.osfans.trime.BuildConfig.DEBUG)
            com.osfans.trime.core.RimeDispatcher.perfCandidate(
                    android.os.SystemClock.elapsedRealtimeNanos() - _t0);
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
                    mCloud.setTranslationX(-(TrimeService.getInstance().getMaxWidth() - mRoot.getX() - mRoot.getWidth()));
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
        mHandler.post(() -> {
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
        Config.set_hide_comment(Rime.getRimeOption("_hide_comment"));
        Config.set_hide_key_hint(Rime.getRimeOption("_hide_key_hint"));
        if (mInputView != null) mInputView.invalidateAllKeys();
        if (mCandidateView != null) {
            boolean _hide_candidate = Rime.getRimeOption("_hide_candidate");
            if ((_hide_candidate?GONE:VISIBLE) != (mCandidateView.getVisibility())) {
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
                setTheme(Config.getTheme());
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
                showToolbarView(items.isEmpty());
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
        Config.setFloatMode(value);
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
        if ((winPos == WindowsPositionType.LEFT || winPos == WindowsPositionType.LEFT_UP) && i >= 0) {
            mPopupRectF = cursorAnchorInfo.getCharacterBounds(i);
        } else {
            mPopupRectF.left = cursorAnchorInfo.getInsertionMarkerHorizontal();
            mPopupRectF.top = cursorAnchorInfo.getInsertionMarkerTop();
            mPopupRectF.right = mPopupRectF.left;
            mPopupRectF.bottom = cursorAnchorInfo.getInsertionMarkerBottom();
        }
        if (cursorAnchorInfo.getMatrix() != null)
            cursorAnchorInfo.getMatrix().mapRect(mPopupRectF);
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
