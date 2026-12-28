package com.osfans.trime;

import android.graphics.Color;
import android.graphics.drawable.GradientDrawable;
import android.os.Handler;
import android.os.Looper;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.LinearLayout;
import android.widget.PopupWindow;
import android.widget.ScrollView;
import android.widget.TextView;

import com.osfans.trime.core.CandidateItem;
import com.osfans.trime.core.Rime;
import com.osfans.trime.theme.KeyStyle;
import com.osfans.trime.theme.Style;

import org.luaj.LuaValue;
import com.osfans.trime.theme.ThemeManager;

/**
 * ★ 2026-11-21：候选释义浮层。
 *
 * <p>用户诉求（原话）：「目前我有一个释义的 opencc，但是在候选栏的时候显示不太方便，
 * 可以让开关释义的时候就自动打开悬浮窗来显示，关掉的时候也关掉悬浮窗么」。
 *
 * <p>释义来自 Rime 的 {@code zidian} 开关（schema 里 {@code states: [字典, 释义]}，
 * 通过 {@code hanzi_dic.json} + {@code show_in_comment} 把释义塞进候选的 comment）。
 * 候选栏宽度有限，长释义会被截断；这里把【当前高亮候选】的完整 comment 显示在
 * 候选栏上方的浮层里，打字时实时跟随。
 *
 * <p>挂接点：{@code SwitchBoard.toggle()} 切 {@code zidian} 后调用
 * {@link TrimeService#setDefOverlay(boolean)}。
 *
 * <p>为什么用 PopupWindow(focusable=false)：同 word.lua 的结论 ——
 * showCustomView 会把键盘整个 GONE、Dialog 在 vivo 的 IME 分层里不合成，
 * 只有非 focusable 的 PopupWindow 能浮在上面且不影响打字。
 */
public class DefOverlay {

    /** 轮询间隔：候选高亮变化没有回调，只能轻量轮询。150ms 肉眼跟手，开销可忽略。 */
    private static final long POLL_MS = 150L;

    private final TrimeService mService;
    private final Handler mHandler = new Handler(Looper.getMainLooper());

    private PopupWindow mPopup;
    private LinearLayout mRoot;
    private TextView mHead;
    private TextView mBody;
    private MaxScrollView mScroll;
    private String mLastKey;
    /** ★ 2026-12-06：上次 applyColors() 应用的配色版本号。主题/配色切换后浮层发灰，靠它检测重取。 */
    private long mAppliedEpoch = -1;

    /**
     * ★ 2026-11-21：带最大高度的 ScrollView。
     * 释义长度差别极大（「一」一行、「需」十几行）。高度本身由
     * {@link #applyContentHeight()} 按内容算，这里只是兜底：万一父布局给的
     * 测量规格比上限还松，也不允许它超过上限。
     */
    private static class MaxScrollView extends ScrollView {
        private int maxHeight;

        MaxScrollView(android.content.Context c) {
            super(c);
        }

        void setMaxHeight(int h) {
            maxHeight = h;
        }

        @Override
        protected void onMeasure(int widthMeasureSpec, int heightMeasureSpec) {
            try {
                super.onMeasure(widthMeasureSpec, heightMeasureSpec);
                if (maxHeight > 0 && getMeasuredHeight() > maxHeight) {
                    setMeasuredDimension(getMeasuredWidth(), maxHeight);
                }
            } catch (Throwable ignored) {
            }
        }
    }

    private final Runnable mPoll = new Runnable() {
        @Override
        public void run() {
            if (mPopup == null) return;
            try {
                // 开关被别处关掉（例如再点一次开关板）→ 自动收起
                if (!Rime.getRimeOption(OPTION)) {
                    hide();
                    return;
                }
                applyColors();   // ★ 2026-12-06：配色变了（定时夜间切换）立即重取色
                refresh();
            } catch (Throwable ignored) {
            }
            mHandler.postDelayed(this, POLL_MS);
        }
    };

    /** Rime 里释义开关的 option 名（wubi092.schema.yaml 的 switches[].name）。 */
    public static final String OPTION = "zidian";

    public DefOverlay(TrimeService service) {
        mService = service;
    }

    public boolean isShowing() {
        return mPopup != null && mPopup.isShowing();
    }

    public void show() {
        if (mPopup != null) {
            // 已建过：按当前释义决定显隐，并恢复轮询
            applyColors();   // ★ 2026-12-06：若配色已变（定时切换），立即重取色
            refresh();
            mHandler.removeCallbacks(mPoll);
            mHandler.postDelayed(mPoll, POLL_MS);
            return;
        }

        // ★ 2026-12-06：颜色先给默认值，真正取色统一放 applyColors()（可随配色切换刷新）。
        //   原实现在这里一次性快照：定时切夜间配色时浮层不刷新，灰字灰底看不清。
        int bgColor = 0xCCFFFFFF;
        int textColor = 0xFF222222;
        int subColor = 0xFF888888;

        LinearLayout root = new LinearLayout(mService);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setPadding(dp(12), dp(6), dp(12), dp(8));

        GradientDrawable bg = new GradientDrawable();
        bg.setShape(GradientDrawable.RECTANGLE);
        bg.setCornerRadius(dp(10));
        bg.setColor(bgColor);
        root.setBackground(bg);

        mHead = new TextView(mService);
        mHead.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 12);
        mHead.setTextColor(subColor);
        mHead.setPadding(0, 0, 0, dp(3));
        root.addView(mHead, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        mBody = new TextView(mService);
        mBody.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 16);
        mBody.setTextColor(textColor);
        mBody.setLineSpacing(dp(2), 1f);
        mBody.setPadding(0, 0, 0, dp(2));

        // ★ 2026-11-21（第二轮）：高度**跟着内容走**。
        //   用户原话：「它只有两行，那么你悬浮窗的话就应该只有两行吧？不应该设得太高吧？」
        //   ⇒ 短释义贴内容（两行就两行），超过上限（1/3 屏）才固定高度、内部上下滑。
        //   实现要点：ScrollView 用 WRAP_CONTENT 且**不能挂 weight**（weight 会强制填满剩余空间，
        //   之前正是这个原因导致「WRAP_CONTENT 限高」失效、只能退回固定高度）；
        //   然后在 applyContentHeight() 里手动 measure 一次，把量出来的高度写回 PopupWindow。
        mScroll = new MaxScrollView(mService);
        mScroll.setMaxHeight(maxPopupHeight());
        mScroll.setVerticalScrollBarEnabled(true);
        mScroll.addView(mBody, new ScrollView.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        root.addView(mScroll, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        mRoot = root;
        mPopup = new PopupWindow(mService);
        mPopup.setContentView(root);
        mPopup.setWidth(ViewGroup.LayoutParams.MATCH_PARENT);
        mPopup.setHeight(ViewGroup.LayoutParams.WRAP_CONTENT);   // 先给 WRAP，refresh() 里再按内容定高
        mPopup.setFocusable(false);          // 不抢焦点：照常打字
        mPopup.setOutsideTouchable(false);   // 敲键盘不关它
        mPopup.setTouchable(true);
        mPopup.setBackgroundDrawable(null);  // 背景由 root 自己画，避免系统默认阴影矩形

        mLastKey = null;
        applyColors();   // ★ 2026-12-06：创建时按当前配色取色（此后配色变了靠轮询重取）
        refresh();   // ★ 有释义才显示（内部 setVisible），避免先弹一个空壳再收起

        mHandler.removeCallbacks(mPoll);
        mHandler.postDelayed(mPoll, POLL_MS);
    }

    /**
     * ★ 2026-12-06：按当前主题配色重设浮层三色（标题/正文/背景）。
     * 定时切夜间配色时键盘会换样式，但浮层是创建时一次性快照，导致灰字灰底看不清。
     * 这里在每次轮询比对 {@link ThemeManager#styleEpoch}，变了就重取。标题色不再写死，
     * 从正文色与背景色按比例派生。
     */
    private void applyColors() {
        if (mPopup == null || mHead == null || mBody == null || mRoot == null) return;
        long epoch = ThemeManager.styleEpoch;
        if (epoch == mAppliedEpoch) return;   // 配色没变，不重复设
        mAppliedEpoch = epoch;
        try {
            Style style = ThemeManager.getStyle();
            KeyStyle ks = style.getKeyStyle();
            int textColor = 0xFF222222;
            int bgColor = 0xCCFFFFFF;
            if (ks != null) {
                textColor = ks.getTextColor();
                // ★ 2026-12-28：键帽背景若的图片/9-patch（如 Q40「代号09·深色」的 zj.9.png），
                //   getBackgroundColor() 会退回 DEFAULT_BG_COLOR=白色 ⇒ 浮层变成白底白块。
                //   这种情况改用主题根 background 色（深色主题即深灰），保持半透明。
                LuaValue kb = ks.get("background");
                int base = kb.isnumber() ? ks.getBackgroundColor()
                        : style.getColor("background", 0xFF242426);
                bgColor = (base & 0x00FFFFFF) | 0xCC000000;
            }
            int subColor = blend(textColor, bgColor, 0.30f);   // 标题从正文+背景派生，不再固定灰
            mBody.setTextColor(textColor);
            mHead.setTextColor(subColor);
            GradientDrawable bg = (GradientDrawable) mRoot.getBackground();
            if (bg == null) {
                bg = new GradientDrawable();
                bg.setCornerRadius(dp(10));
                mRoot.setBackground(bg);
            }
            bg.setColor(bgColor);
        } catch (Throwable ignored) {
        }
    }

    /** 按比例把 fg 混到 bg 上（0=全 bg，1=全 fg），得到中间色。 */
    private int blend(int fg, int bg, float f) {
        int a = (int) (0xff * f + 0.5f);
        int r = (Color.red(fg) * a + Color.red(bg) * (255 - a)) / 255;
        int g = (Color.green(fg) * a + Color.green(bg) * (255 - a)) / 255;
        int b = (Color.blue(fg) * a + Color.blue(bg) * (255 - a)) / 255;
        return Color.rgb(r, g, b);
    }

    /** 浮层高度上限：1/3 屏高。超过这个高度就固定住、内容在框内上下滑。 */
    private int maxPopupHeight() {
        return (int) (mService.getResources().getDisplayMetrics().heightPixels * 0.33f);
    }

    /**
     * ★ 2026-11-21（第二轮）：按当前内容重新算浮层高度。
     *
     * <p>PopupWindow 自己不会「高度跟着内容走」，所以这里手动量一次：
     * 宽度按屏宽 EXACTLY、高度按上限 AT_MOST 去 measure 根布局，
     * 量出来多少就用多少（超上限时 LinearLayout 自然会把高度截在上限，
     * ScrollView 在框内滚动）。短释义就只有两行高，不再留一大片空白。
     */
    private void applyContentHeight() {
        if (mPopup == null || mRoot == null) return;
        try {
            int maxH = maxPopupHeight();
            int width = mService.getResources().getDisplayMetrics().widthPixels;
            mRoot.measure(
                    View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY),
                    View.MeasureSpec.makeMeasureSpec(maxH, View.MeasureSpec.AT_MOST));
            int h = mRoot.getMeasuredHeight();
            if (h <= 0) return;
            if (h > maxH) h = maxH;
            if (h < dp(30)) h = dp(30);      // 兜底：至少一行 + 内边距
            mPopup.setHeight(h);
            if (mPopup.isShowing()) {
                // 底边锚在候选栏上方 ⇒ 高度变了要重新贴一次，否则会飘
                mPopup.update(ViewGroup.LayoutParams.MATCH_PARENT, h);
            }
        } catch (Throwable ignored) {
        }
    }

    /** 贴在候选栏顶部上方。 */
    private void showAtAnchor() {
        if (mPopup == null) return;
        try {
            View anchor = mService.getCandidateView();
            if (anchor == null) anchor = mService.getRootInputView();
            if (anchor == null) return;
            int[] loc = new int[2];
            anchor.getLocationOnScreen(loc);
            int screenH = mService.getResources().getDisplayMetrics().heightPixels;
            // 以「屏幕底部」为基准向上偏移：浮层底边 = 候选栏顶边
            int offsetFromBottom = screenH - loc[1];
            if (offsetFromBottom <= 0) offsetFromBottom = mService.getResources().getDisplayMetrics().heightPixels / 3;
            mPopup.showAtLocation(anchor, Gravity.BOTTOM, 0, offsetFromBottom);
        } catch (Throwable ignored) {
        }
    }

    /** 读当前高亮候选的释义并刷新文本。没有释义就整体不显示（不留占位）。 */
    private void refresh() {
        String text = "";
        String comment = "";
        try {
            com.osfans.trime.core.Rime rime = mService.getRime();
            if (rime != null) {
                CandidateItem[] arr = rime.getCandidates(0, 16);
                int idx = Rime.getHighlightRimeCandidate();
                if (arr != null && arr.length > 0) {
                    if (idx < 0 || idx >= arr.length) idx = 0;
                    CandidateItem it = arr[idx];
                    if (it != null) {
                        text = it.getText() == null ? "" : it.getText();
                        comment = it.getComment() == null ? "" : it.getComment();
                    }
                }
            }
        } catch (Throwable ignored) {
        }

        // ★ 用户要求：没有候选 / 候选没有释义时，**不要**弹「当前候选无释义」占位 ——
        //   直接不显示浮层。有释义才出现。
        if (comment.isEmpty()) {
            setVisible(false);
            mLastKey = null;
            return;
        }

        String key = text + "\u0001" + comment;
        if (!key.equals(mLastKey)) {
            mLastKey = key;
            if (mHead != null) mHead.setText(text.isEmpty() ? "释义" : "释义 · " + text);
            if (mBody != null) {
                // schema 里 comment_format 已把 <br> 换成 \n；这里再兜一层
                mBody.setText(comment.replace("<br>", "\n").replace("&nbsp;", " "));
                if (mScroll != null) {
                    try {
                        mScroll.scrollTo(0, 0);   // 换候选后回到顶部
                    } catch (Throwable ignored) {
                    }
                }
            }
            // ★ 先按新文本定好高度，再显示 —— 否则会先闪一下旧高度/满高
            applyContentHeight();
        }

        setVisible(true);
    }

    /** 显示/隐藏浮层，但不停止轮询（没有候选时藏起来，一有释义立刻再出现）。 */
    private void setVisible(boolean visible) {
        if (mPopup == null) return;
        try {
            boolean showing = mPopup.isShowing();
            if (visible && !showing) {
                showAtAnchor();
            } else if (!visible && showing) {
                mPopup.dismiss();
            }
        } catch (Throwable ignored) {
        }
    }

    public void hide() {
        mHandler.removeCallbacks(mPoll);
        mLastKey = null;
        if (mPopup != null) {
            try {
                mPopup.dismiss();
            } catch (Throwable ignored) {
            }
            mPopup = null;
        }
    }

    private int dp(int v) {
        return (int) (v * mService.getResources().getDisplayMetrics().density + 0.5f);
    }
}
