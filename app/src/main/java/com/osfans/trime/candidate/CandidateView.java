/*
 * SPDX-FileCopyrightText: 2015 - 2026 Rime community
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package com.osfans.trime.candidate;

import static android.widget.LinearLayout.HORIZONTAL;
import static com.osfans.trime.keyboard.KeyboardView.isTouchExplorationEnabled;
import static com.osfans.trime.theme.ThemeManager.dp2px;

import android.content.Context;
import android.os.Build;
import android.util.Log;
import android.util.TypedValue;
import android.view.View;
import android.view.ViewGroup;
import android.view.accessibility.AccessibilityEvent;
import android.view.animation.PathInterpolator;
import android.widget.FrameLayout;
import android.widget.LinearLayout;

import androidx.annotation.NonNull;
import androidx.recyclerview.widget.LinearLayoutManager;
import androidx.recyclerview.widget.RecyclerView;

import com.osfans.trime.KeyboardPrefs;
import com.osfans.trime.TrimeService;
import com.osfans.trime.core.CandidateItem;
import com.osfans.trime.core.Rime;
import com.osfans.trime.keyboard.KeyView;
import com.osfans.trime.theme.Style;
import com.osfans.trime.theme.ThemeManager;

import org.luaj.LuaValue;

import java.util.ArrayList;
import java.util.function.Consumer;

public class CandidateView extends LinearLayout implements View.OnClickListener {

    private final TrimeService mTrime;
    private final Style mCandidateStyle;
    private RecyclerView mListView;
    private KeyView mHide;
    private CandidateAdapter mAdapter;
    private ToolbarView mToolbarView;
    private LinearLayout root;
    private View candidatePanel;
    /** ★ 2026-12-06：候选面板是否展开（箭头 ▾/▲ 旋转状态）。 */
    private boolean mExpanded;
    /** ★ 2026-10-12：工具栏尚未创建时先暂存的剪贴板建议内容。 */
    private CharSequence mPendingClipSuggestion;
    private Consumer<CandidateItem> mCustomCandidateSelected;
    private int mCustomCandidatesVersion;

    public CandidateView(@NonNull Context context) {
        super(context);
        mTrime = TrimeService.getInstance();
        mCandidateStyle = ThemeManager.getStyle().getStyle("candidate");
        setClipChildren(false);
        setClipToPadding(false);
        initView();
    }
    @Override
    protected void onMeasure(int widthMeasureSpec, int heightMeasureSpec) {
        try {
            super.onMeasure(widthMeasureSpec, heightMeasureSpec);
        }catch (Exception e){
            e.printStackTrace();
        }
    }
    private void initView() {
        root = new LinearLayout(getContext()) {
            @Override
            public CharSequence getAccessibilityClassName() {
                return "com.nirenr.trime.candidate.CandidateItem";
            }
        };
        root.setOrientation(HORIZONTAL);
        root.setBackground(ThemeManager.getStyle().getBoolean("shared_background", false) ? null : mCandidateStyle.getBackground(0xffdddddd));
        int elevation = mCandidateStyle.getSize("elevation", 2);
        root.setElevation(elevation);
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            int dShadowColor = mCandidateStyle.getColor("shadow_color", 0);
            if (dShadowColor != 0) {
                root.setOutlineAmbientShadowColor(dShadowColor);
                root.setOutlineSpotShadowColor(dShadowColor);
            }
        }
        // 设置 CandidateView 自身的高度，防止输入法界面闪烁
        int height = ThemeManager.getCandidateHeight() - elevation;
        LayoutParams lp = new LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT);
        lp.setMargins(0, 0, 0, elevation);
        candidatePanel = GlassBar.wrap(root, mCandidateStyle);
        addView(candidatePanel, lp);
        mListView = new RecyclerView(getContext());
        mListView.setClipChildren(false);
        mListView.setClipToPadding(false);
        // 性能优化：横向候选栏通常变动频繁，关闭动画更流畅
        mListView.setItemAnimator(null);
        // 2. 设置布局管理器 (核心步骤：指定为 HORIZONTAL)
        LinearLayoutManager layoutManager = new LinearLayoutManager(
                getContext(),
                LinearLayoutManager.HORIZONTAL, // 横向布局
                false
        );
        mListView.setLayoutManager(layoutManager);
        // 必须设为 false，否则 RecyclerView 会跳过尺寸计算
        mListView.setHasFixedSize(false);
        LuaValue hide = mCandidateStyle.get("key");
        mHide = new KeyView(getContext(), mCandidateStyle.getKeyStyle("key", ThemeManager.getStyle().getKeyStyle("key")));
        if (hide.istable()) {
            mHide.setText(hide.get("text").optjstring("▽"));
        }else {
            mHide.setText("▽");

        }

        mHide.setContentDescription("更多候选");
        mHide.setOnClickListener(this);
        mHide.setMinimumWidth(height);
        root.addView(mListView, new LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, height, 1));
        root.addView(mHide, new LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, height));
        mListView.setAdapter(mAdapter = new CandidateAdapter(new ArrayList<>()));
        if (candidatePanel != root) {
            mListView.addOnScrollListener(new RecyclerView.OnScrollListener() {
                @Override public void onScrolled(@NonNull RecyclerView recyclerView, int dx, int dy) {
                    com.osfans.trime.keyboard.LiquidGlassFrameLayout.invalidateGlassTree(recyclerView);
                }
            });
        }
    }

    public boolean pageDown() {
        mListView.smoothScrollBy(mListView.getWidth(), 0);
        return true;
    }

    public boolean pageUp() {
        mListView.smoothScrollBy(mListView.getWidth(), 0);
        return true;
    }
    @Override
    public void onClick(View v) {
        if (mCustomCandidateSelected != null)
            mTrime.requestHideSelf(0);
        else if (mAdapter.getItemCount()>0)
            mTrime.showExtractedCandidatesView(true);
        else
            mTrime.requestHideSelf(0);
    }

    /**
     * ★ 2026-12-06：候选面板展开/收起时同步箭头旋转（借鉴 cyime：200ms 快进慢出）。
     * RootInputView 在 showExtractedCandidatesView() 里调用；展开 ▾→▲(-180°)，收起 ▲→▾(0°)。
     */
    public void setExpanded(boolean expanded) {
        if (mExpanded == expanded || mHide == null) return;
        mExpanded = expanded;
        mHide.animate().cancel();
        mHide.animate().rotation(expanded ? 180f : 0f)   // ★ 2026-12-06：展开逆时针、收起顺时针（用户定方向）
                .setDuration(200)
                .setInterpolator(new PathInterpolator(0.4f, 0f, 0.2f, 1f))   // FastOutSlowIn 曲线
                .start();
    }


    public void update() {
        if (mCustomCandidateSelected != null) return;
        if (mTrime.isRimeSwitcherMenu()) {
            showSwitcherMenu();
            return;
        }
        if (mListView.isComputingLayout()) {
            mListView.post(this::update);
            return;
        }
        CandidatesManager.reset();
        mAdapter.setData(CandidatesManager.next());
        mListView.scrollToPosition(0);
        //mListView.invalidateItemDecorations();
        announceCandidate(0);
    }

    public void show() {
        // 部署/重启窗口内引擎不可用：直接跳过，别直调 JNI
        if (!Rime.isEngineAvailable()) return;
        if (mCustomCandidateSelected != null) return;
        if (mTrime.isRimeSwitcherMenu()) {
            showSwitcherMenu();
            return;
        }
        int mIdx = Rime.getHighlightRimeCandidate();
        if (mIdx > 0) {
            mAdapter.setIdx(mIdx);
            announceCandidate(mIdx);
            return;
        }

        if (mListView.isComputingLayout()) {
            mListView.post(this::show);
            return;
        }
        CandidatesManager.reset();
        CandidatesManager.resetFilter();
        mAdapter.setData(CandidatesManager.next());
        // 第一种方式：直接调用 RecyclerView 的方法
        mListView.scrollToPosition(0);
        //mListView.invalidateItemDecorations();
        mListView.requestLayout();
        announceCandidate(0);
    }

    public void show(int idx) {
        android.util.Log.w("HWDBG", "CandidateView.show idx=" + idx
                + " engine=" + Rime.isEngineAvailable()
                + " view=" + Integer.toHexString(System.identityHashCode(this)));
        // 部署/重启窗口内引擎不可用：直接跳过，别直调 JNI
        if (!Rime.isEngineAvailable()) return;
        if (mCustomCandidateSelected != null) return;
        if (mTrime.isRimeSwitcherMenu()) {
            showSwitcherMenu();
            return;
        }
        int mIdx = Rime.getHighlightRimeCandidate();
        if (mIdx > 0) {
            mAdapter.setIdx(mIdx);
            announceCandidate(mIdx);
            return;
        }

        if (mListView.isComputingLayout()) {
            mListView.post(this::show);
            return;
        }
        CandidatesManager.reset();
        CandidatesManager.resetFilter();
        //CandidatesManager.setStart(idx);
        mAdapter.setData(CandidatesManager.next());
        android.util.Log.w("HWDBG", "CandidateView.show done count=" + mAdapter.getItemCount());
        // 第一种方式：直接调用 RecyclerView 的方法
        //mListView.invalidateItemDecorations();
        mListView.requestLayout();
        announceCandidate(0);
        setIdx(idx);
    }

    private void announceCandidate(int index) {
        if (index < 0 || index >= mAdapter.getItemCount()) return;

        if(!isTouchExplorationEnabled())
            return;
        // 设置朗读文本
        String text = mAdapter.getItem(index).getText();
        root.setContentDescription(text);
        // 发送事件
        root.sendAccessibilityEvent(AccessibilityEvent.TYPE_VIEW_SELECTED);
    }

    private void showSwitcherMenu() {
        if (mListView.isComputingLayout()) {
            mListView.post(this::show);
            return;
        }
        // F4/方向键可能直接跳到尚未装载的项，按引擎的绝对索引刷新。
        int highlighted = Rime.getHighlightRimeCandidate();
        CandidatesManager.reset();
        CandidatesManager.resetFilter();
        int selected = mAdapter.setMenuData(CandidatesManager.next(Math.max(10, highlighted + 1)), highlighted);
        if (selected >= 0) {
            mListView.scrollToPosition(selected);
            announceCandidate(selected);
        }
    }

    /**
     * 懒创建工具栏 View。
     *
     * ★★ 2026-10-15：工具栏**即使隐藏也必须先创建**。RootInputView.initView 里有
     *   {@code mCandidateView.getToolbar().getHide()}（浮动模式的拖拽把手，未判空），
     *   而 ToolbarView.setSchema() 同样是无保护解引用。工具栏 View 一旦为 null，
     *   这两处就会 NPE；统一走这里建，别在调用点提前 return 跳过创建。
     */
    private void ensureToolbar() {
        if (mToolbarView != null) return;
        mToolbarView = new ToolbarView(getContext());
        addView(mToolbarView, new ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        // ★ 2026-10-12：工具栏是懒创建的；剪贴板建议可能先到（键盘还没弹过）⇒ 补显示
        if (mPendingClipSuggestion != null) {
            mToolbarView.showClipboardSuggestion(mPendingClipSuggestion);
            mPendingClipSuggestion = null;
        }
    }

    /**
     * 工具栏/候选栏显隐（原生逻辑）。
     *
     * <p>b=true（无候选）⇒ 显示工具栏、收起候选栏；b=false（有候选）⇒ 反之。
     * 候选栏只在该有候选时出现，无候选时不占位 —— 这条别动，否则空档很难看。
     */
    public void showToolbarView(boolean b) {
        if (mCustomCandidateSelected != null) b = mAdapter.getItemCount() == 0;
        ensureToolbar();
        // ★ 2026-11-22：录音遮罩生效期间，候选/工具栏的显隐**只记账不落地** ——
        //   否则语音过程中来一次候选刷新，图标就又从波形底下冒出来了。
        //   遮罩期间固定：工具栏可见（它提供这一行的底色）+ 候选列表隐藏。
        if (mVoicePrevRoot >= 0) {
            mVoicePrevRoot = b ? View.GONE : View.VISIBLE;
            mVoicePrevToolbar = b ? View.VISIBLE : View.GONE;
            mToolbarView.setVisibility(VISIBLE);
            mToolbarView.setContentHidden(true);
            root.setVisibility(GONE);
            return;
        }
        mToolbarView.setVisibility(b ? View.VISIBLE : View.GONE);
        candidatePanel.setVisibility(!b ? View.VISIBLE : View.GONE);
    }

    /**
     * ★★ 2026-10-12 本地定制：复制到剪贴板后，把内容显示到工具栏上（同文 ClipboardSuggestionUi 的行为）。
     * 工具栏还没建好就先存着，等 {@link #showToolbarView(boolean)} 建好再补上。
     */
    public void showClipboardSuggestion(CharSequence text) {
        if (mToolbarView == null) {
            mPendingClipSuggestion = text;
            return;
        }
        mToolbarView.showClipboardSuggestion(text);
    }

    /** ★ 2026-10-22：图片剪贴板（同步/本地复制）显示到工具栏上。 */
    public void showClipboardFileSuggestion(android.net.Uri uri, String mime, String name) {
        if (mToolbarView == null) return;
        mToolbarView.showClipboardFileSuggestion(uri, mime, name);
    }

    /** ★ 2026-10-12：收起工具栏上的剪贴板建议条。 */
    public void dismissClipboardSuggestion() {
        mPendingClipSuggestion = null;
        if (mToolbarView != null) {
            mToolbarView.dismissClipboardSuggestion();
        }
    }

    public void invalidateAllKeys() {
        if (mListView.isComputingLayout()) mListView.post(mAdapter::notifyDataSetChanged);
        else mAdapter.notifyDataSetChanged();
        if (mToolbarView != null) {
            mToolbarView.invalidateAllKeys();
        }
    }

    /** ★ 2026-10-12：语音输入状态转发给工具栏（语音键变色） */
    public void setVoiceState(int state) {
        if (mToolbarView != null) {
            mToolbarView.setVoiceState(state);
        }
    }

    // ── ★ 2026-11-22 录音遮罩 ────────────────────────────────────────────────
    //   用户要求：录音时这一行**全部图标都不显示**，只显示波形（点波形停止）。
    //   实现用 INVISIBLE 而不是 GONE —— 工具栏仍是这一行的唯一占位者，几何高度不变，
    //   键盘不会被上下顶动；波形浮在 RootInputView 上、按本 View 的屏幕矩形对齐。
    private int mVoicePrevRoot = -1;
    private int mVoicePrevToolbar = -1;

    /** 录音中隐藏图标与候选，只留背景；结束后按原状态还原。 */
    public void setVoiceOverlay(boolean on) {
        ensureToolbar();
        if (on) {
            if (mVoicePrevRoot < 0) {
                mVoicePrevRoot = root.getVisibility();
                mVoicePrevToolbar = mToolbarView.getVisibility();
            }
            // ★★ 2026-11-22（用户第二次反馈「颜色还是不一样」）：候选列表必须用 **GONE**。
            //   本 View 是横向 LinearLayout，root 与 mToolbarView 都是 MATCH_PARENT：
            //   root 用 INVISIBLE 时**仍然占宽度**，会把工具栏挤成 0 宽 ⇒ mRoot 的底色根本
            //   没被画出来，露出来的是 CandidateView 自己的底（实测 (209,211,219) 灰蓝），
            //   而有图标时是 (253,253,253) 近白 —— 用户一眼就看出换色。
            //   用 GONE 后工具栏独占整行，与「无候选」时的正常状态完全一致。
            root.setVisibility(GONE);
            mToolbarView.setVisibility(VISIBLE);
            mToolbarView.setContentHidden(true);
        } else if (mVoicePrevRoot >= 0) {
            mToolbarView.setContentHidden(false);
            mToolbarView.setVisibility(mVoicePrevToolbar);
            root.setVisibility(mVoicePrevRoot);
            mVoicePrevRoot = -1;
        }
    }

    /** ★ 2026-11-22：工具栏真正的底色（给录音波形当背景，别让那一行变色）。 */
    public android.graphics.drawable.Drawable getToolbarContentBackground() {
        ensureToolbar();
        return mToolbarView.getContentBackground();
    }

    public void setSchema(String id) {
        ensureToolbar();
        mToolbarView.setSchema(id);
        // setSchema 会 removeAllViews 重建 mRoot（图标默认可见）⇒ 遮罩期间要重新藏回去
        if (mVoicePrevRoot >= 0) {
            mToolbarView.setVisibility(VISIBLE);
            mToolbarView.setContentHidden(true);
            root.setVisibility(GONE);
        }
    }

    public boolean prevCandidate() {
        boolean ret = mAdapter.prevCandidate();
        if(ret)
            announceCandidate(Rime.getHighlightRimeCandidate());
        return ret;
    }

    public boolean nextCandidate() {
        boolean ret = mAdapter.nextCandidate();
        if(ret)
            announceCandidate(Rime.getHighlightRimeCandidate());
        return ret;
    }

    public ArrayList<CandidateItem> getData() {
        return mAdapter.getData();
    }

    public void setData(ArrayList<CandidateItem> data) {
        if (mCustomCandidateSelected != null) return;
        if (mTrime.isRimeSwitcherMenu())
            mAdapter.setMenuData(data, Rime.getHighlightRimeCandidate());
        else mAdapter.setData(data);
    }

    /** Temporarily owns the existing bar; engine updates cannot replace these candidates. */
    public void setCustomCandidates(ArrayList<CandidateItem> data, Consumer<CandidateItem> selected) {
        mCustomCandidateSelected = selected;
        final int version = ++mCustomCandidatesVersion;
        final ArrayList<CandidateItem> items = new ArrayList<>(data);
        Runnable update = new Runnable() {
            @Override public void run() {
                if (version != mCustomCandidatesVersion) return;
                if (mListView.isComputingLayout()) { mListView.post(this); return; }
                mAdapter.setCustomCandidates(items, selected);
                mListView.scrollToPosition(0);
                showToolbarView(items.isEmpty());
                mHide.setContentDescription(selected == null ? "更多候选" : "收起键盘");
                announceCandidate(0);
            }
        };
        update.run();
    }

    public void clearCustomCandidates() {
        if (mCustomCandidateSelected != null) setCustomCandidates(new ArrayList<>(), null);
    }

    public int getIdx() {
        // 1. 获取 LayoutManager 并转型
        RecyclerView.LayoutManager layoutManager = mListView.getLayoutManager();

        if (layoutManager instanceof LinearLayoutManager) {
            LinearLayoutManager linearManager = (LinearLayoutManager) layoutManager;

            // 2. 获取第一个“可见”项的序号（只要露出一像素就算）
            int firstVisibleItemPosition = linearManager.findFirstVisibleItemPosition();

            // 3. 获取第一个“完全可见”项的序号（整个 Item 都在屏幕内）
            int firstCompletelyVisibleItemPosition = linearManager.findFirstCompletelyVisibleItemPosition();

            return firstCompletelyVisibleItemPosition;
        }
        return 0;
    }

    public void setIdx(int idx) {
        if(idx<0||idx>=mAdapter.getItemCount())
            return;
        LinearLayoutManager layoutManager = (LinearLayoutManager) mListView.getLayoutManager();
        if (layoutManager != null) {
            // 参数1：目标索引
            // 参数2：偏移量（0 表示完全置顶）
            layoutManager.scrollToPositionWithOffset(idx, 0);
        }
    }

    public ToolbarView getToolbar() {
        // 外部（RootInputView 的浮动模式把手）会直接取用，必须保证非 null
        ensureToolbar();
        return mToolbarView;
    }
}
