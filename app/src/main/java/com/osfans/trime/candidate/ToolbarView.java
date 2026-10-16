/*
 * SPDX-FileCopyrightText: 2015 - 2026 Rime community
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package com.osfans.trime.candidate;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.PorterDuff;
import android.graphics.drawable.Drawable;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.text.TextUtils;
import android.util.TypedValue;
import android.util.Log;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.HorizontalScrollView;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;

import com.osfans.trime.Config;
import com.osfans.trime.Event;
import com.osfans.trime.Key;
import com.osfans.trime.TrimeService;
import com.osfans.trime.core.Rime;
import com.osfans.trime.core.RimeSchema;
import com.osfans.trime.keyboard.KeyView;
import com.osfans.trime.theme.KeyStyle;
import com.osfans.trime.theme.Style;
import com.osfans.trime.theme.ThemeManager;
import com.osfans.trime.util.Function;

import org.luaj.LuaTable;
import org.luaj.LuaValue;

import java.util.ArrayList;
import java.util.List;

public class ToolbarView extends LinearLayout implements View.OnClickListener {
    private final TrimeService mTrime;
    private final Style mToolbarStyle;
    private final KeyStyle mKeyStyle;
    private ArrayList<KeyView> mKeys = new ArrayList<>();
    private KeyView mHide;
    // ★ 2026-10-12：语音键引用 + 三档配色（用于显示语音输入状态）
    private KeyView mVoiceKey;
    private int mVoiceIdleColor = 0xff333333;
    private int mVoiceListenColor = 0xffe53935;
    private int mVoiceBusyColor = 0xfffb8c00;

    // ══════════════════════════════════════════════════════════════════════════
    // ★★ 2026-10-12 本地定制：剪贴板建议条（对齐同文 ClipboardSuggestionUi / AlwaysUi）
    //   同文 AlwaysUi 是 ConstraintLayout：**左端 primaryButton(⊞) 与右端收起键盘键常驻**，
    //   只有中间那块 ViewAnimator 在「按钮组 / 剪贴板建议 / 行内建议」之间切换
    //   （见 AlwaysUi.kt：leftMostButton=startOfParent、rightMostButton=endOfParent、
    //     animator 约束在 after(leftMostButton) + before(rightMostButton)）。
    //   ⇒ 复制之后 ⊞ 和 ⌄ 都还在，只是中间换成「[图标] 内容 [✕]」，点一下即粘贴。
    //   中文2 原来只能「点粘贴键 → 弹剪贴板面板 → 再点条目」，两步。
    //   实现：把 mKeys[0] 提到最左常驻；mClipBar 插在「中间键组」与 mHide 之间；
    //        显示时 mListView(GONE) ↔ mClipBar(VISIBLE) 互换，mRoot/mHide 不动。
    // ══════════════════════════════════════════════════════════════════════════
    private LinearLayout mRoot;
    /** 中间那块「键组」（可滚动）—— 显示剪贴板建议时整块让位给 mClipBar。 */
    private HorizontalScrollView mListView;
    private LinearLayout mClipBar;
    private TextView mClipText;
    /** 完整内容（显示时截断到 42 字，粘贴时上屏完整内容）。 */
    private String mClipContent;
    private boolean mClipShowing;
    private final Handler mClipHandler = new Handler(Looper.getMainLooper());
    private final Runnable mClipTimeout = new Runnable() {
        @Override
        public void run() {
            dismissClipboardSuggestion();
        }
    };
    /** 同文 AppPrefs.CLIPBOARD_SUGGESTION_TIMEOUT 默认 20 秒。 */
    private static final long CLIP_TIMEOUT_MS = 20000L;
    /** 同文 ClipboardSuggestionUi 里 `it.text.take(42)`。 */
    private static final int CLIP_PREVIEW_LEN = 42;

    public ToolbarView(Context context) {
        super(context);
        mTrime = TrimeService.getInstance();
        mToolbarStyle = ThemeManager.getStyle().getStyle("toolbar");
        mKeyStyle = mToolbarStyle.getKeyStyle("key", ThemeManager.getStyle().getKeyStyle("key"));
        setClipChildren(false);
        setClipToPadding(false);
        initView();
    }

    private void initView() {
        LinearLayout root = new LinearLayout(getContext());
        root.setOrientation(HORIZONTAL);
        root.setBackground(mToolbarStyle.getBackground(0xffdddddd));
        int elevation = mToolbarStyle.getSize("elevation", 2);
        root.setElevation(elevation);
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            int dShadowColor = mToolbarStyle.getColor("shadow_color", 0);
            if (dShadowColor != 0) {
                root.setOutlineAmbientShadowColor(dShadowColor);
                root.setOutlineSpotShadowColor(dShadowColor);
            }
        }
        // 设置 CandidateView 自身的高度，防止输入法界面闪烁
        int height = ThemeManager.getCandidateHeight() - elevation;
        // ★ 2026-10-12：每个工具栏按钮的最小宽度不再写死成「行高」，
        //   改为可由主题覆盖：toolbar.key.min_width（不写则仍等于行高，行为与上游一致）。
        //   用途：9 个槽位（8 键 + 收起键盘）在 360dp 屏上 9×44dp=396dp 会溢出，
        //   设成 39dp 后 9×39=351dp 刚好铺满，语音键不必横滑就能看到。
        int keyMinWidth = mKeyStyle.getSize("min_width", height);
        LayoutParams lp = new LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT);
        lp.setMargins(0, 0, 0, elevation);
        mRoot = root;
        // ★ 2026-10-16：同上，让长按弹窗能越过工具栏边界绘制
        mRoot.setClipChildren(false);
        addView(root, lp);

        mListView = new HorizontalScrollView(getContext());
        mListView.setHorizontalScrollBarEnabled(false); // 禁止水平滚动条
        mListView.setVerticalScrollBarEnabled(false);
        // ★ 2026-10-16：工具栏键长按弹出的菜单（FloatKeyboard）是**加在 KeyView 自己身上**、
        //    用 translationY(-高) 画到工具栏**上方**的 ⇒ 必须让 mListView / itemsLayout /
        //    mRoot 都不裁切子 View，否则弹窗会被裁在工具栏那一行里看不见。
        //    （键盘区的弹窗只需 KeyboardView + KeyView 关掉裁剪，因为弹窗落在键盘内部；
        //     工具栏在键盘最上一行，弹窗要越过 Application 区域，整条链都得放开。）
        mListView.setClipChildren(false);
        LinearLayout itemsLayout = new LinearLayout(getContext());
        itemsLayout.setGravity(Gravity.CENTER);
        itemsLayout.setClipChildren(false);
        mListView.addView(itemsLayout, new ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        LuaValue hide = mToolbarStyle.get("hide");
        mHide = new KeyView(getContext(), hide.istable() ? mToolbarStyle.getKeyStyle("hide", mToolbarStyle.getKeyStyle("key", ThemeManager.getStyle().getKeyStyle("key"))) : mToolbarStyle.getKeyStyle("key", ThemeManager.getStyle().getKeyStyle("key")));
        if (hide.istable()) {
            mHide.setText(hide.get("text").optjstring("▽"));
        } else {
            mHide.setText(hide.optjstring("▽"));
        }
        mHide.setContentDescription("收起键盘");
        mHide.setOnClickListener(this);
        mHide.setMinimumWidth(keyMinWidth);

        root.addView(mListView, new LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, height, 1));
        root.addView(mHide, new LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, height));
        try {
            if (mToolbarStyle.get("schema_switches").optboolean(false) && !Rime.getCurrentRimeSchema().equals(".default")) {
                RimeSchema currentRimeSchema = new RimeSchema(Rime.getCurrentRimeSchema());
                List<RimeSchema.Switch> switches = currentRimeSchema.getSwitches();
                for (RimeSchema.Switch aSwitch : switches) {
                    if (aSwitch.getStates().isEmpty())
                        continue;
                    KeyView key = new KeyView(getContext(), mKeyStyle) {
                        @Override
                        public void invalidateKey() {
                            super.invalidateKey();
                            setText(aSwitch.getState());
                        }
                    };
                    key.setOnClickListener(new OnClickListener() {
                        @Override
                        public void onClick(View v) {
                            aSwitch.toggleOption();
                        }
                    });
                    key.setText(aSwitch.getState());
                    itemsLayout.addView(key, new ViewGroup.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.MATCH_PARENT));
                    key.setMinimumWidth(keyMinWidth);
                    mKeys.add(key);
                    Rime.setRimeOption(aSwitch.getName(), aSwitch.getReset() != 0);
                }
            }
        } catch (Exception e) {
            e.printStackTrace();
        }

        LuaValue keys = mToolbarStyle.get("keys").opttable(new LuaTable());
        int len = keys.length();
        for (int i = 0; i < len; i++) {
            LuaValue o = keys.get(i + 1);
            if (o.istable()) {
                LuaValue s = o.get("style");
                KeyStyle style = mKeyStyle;
                if (s.isstring()) {
                    style = ThemeManager.getStyle().getKeyStyle(s.tojstring(), mKeyStyle);
                }
                if (o.get("options").istable()) {
                    RimeSchema.Switch aSwitch = new RimeSchema.Switch(o.get("name").optjstring(""), o.get("options").opttable(new LuaTable()).stringValues(), o.get("reset").optint(0), o.get("states").opttable(new LuaTable()).stringValues());
                    KeyView key = new KeyView(getContext(), mKeyStyle) {
                        @Override
                        public void invalidateKey() {
                            super.invalidateKey();
                            setText(aSwitch.getState());
                        }
                    };
                    key.setOnClickListener(new OnClickListener() {
                        @Override
                        public void onClick(View v) {
                            aSwitch.toggleOption();
                            switch (aSwitch.getName()) {
                                case "schema_group":
                                    String groupsId = aSwitch.getOption();
                                    Config.setGroup(groupsId);
                                    mTrime.restart();
                                    break;
                                case "schema_id":
                                    String selectedId = aSwitch.getOption();
                                    Rime.selectRimeSchema(selectedId); // 切换方案
                                    Function.saveString(mTrime, "select_schema_id", selectedId);
                                    break;
                                case "theme":
                                    mTrime.setTheme(aSwitch.getOption());
                                    break;
                                case "style":
                                    mTrime.setStyle(aSwitch.getOption());
                                    break;
                                case "keyboard":
                                    mTrime.setKeyboard(aSwitch.getOption());
                                    break;

                            }
                        }
                    });
                    key.setText(aSwitch.getState());
                    itemsLayout.addView(key, new ViewGroup.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.MATCH_PARENT));
                    key.setMinimumWidth(keyMinWidth);
                    mKeys.add(key);
                } else {
                    KeyView key = new KeyView(getContext(), o.get("click").isnil() ? new Key(new Event(o)) : new Key(o), style);
                    itemsLayout.addView(key, new ViewGroup.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.MATCH_PARENT));
                    key.setMinimumWidth(keyMinWidth);
                    mKeys.add(key);
                    // ★ 2026-10-16：语音键也可能写成**表项**（为了挂 popup：单击语音、长按弹 AI 菜单），
                    //   这里同样要认出来，否则 setVoiceState() 找不到键、语音状态变色会失效。
                    if ("VOICE_ASSIST".equals(o.get("click").optjstring(""))) {
                        mVoiceKey = key;
                        mVoiceIdleColor = style.getTextColor();
                        mVoiceListenColor = mToolbarStyle.getColor("voice_color_listen", 0xffe53935);
                        mVoiceBusyColor = mToolbarStyle.getColor("voice_color_busy", 0xfffb8c00);
                    }
                }
            } else if (o.isstring()) {
                String keyName = o.tojstring();
                KeyView key = new KeyView(getContext(), new Key(keyName), mKeyStyle);
                itemsLayout.addView(key, new ViewGroup.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.MATCH_PARENT));
                key.setMinimumWidth(keyMinWidth);
                mKeys.add(key);
                // ★ 2026-10-12：记住语音键，语音输入过程中给它变色 ⇒ 用户能看到「正在听 / 正在识别」
                if ("VOICE_ASSIST".equals(keyName)) {
                    mVoiceKey = key;
                    mVoiceIdleColor = mKeyStyle.getTextColor();
                    mVoiceListenColor = mToolbarStyle.getColor("voice_color_listen", 0xffe53935);
                    mVoiceBusyColor = mToolbarStyle.getColor("voice_color_busy", 0xfffb8c00);
                }
            }
        }
        // 剪贴板建议条先插到「中间键组」与「收起键盘键」之间（= 同文 animator 的位置）：
        //   此时 mRoot = [mListView, mHide]，插 index 1 ⇒ [mListView, mClipBar, mHide]
        buildClipBar(height);
        // ★ 2026-10-12：再把第一个键（Q40 是 ⊞ / Windows 键）提到最左常驻 —— 与同文
        //   AlwaysUi 的 leftMostButton 等价；这样显示剪贴板建议时它不会被一起换掉。
        //   插 index 0 ⇒ [⊞, mListView, mClipBar, mHide]
        hoistFirstKey(height);
        // ★ 2026-10-12：重建（setSchema 会走这里）后把剪贴板建议条的状态补回去
        applyClipState();
    }

    /**
     * ★ 2026-10-12：把工具栏的第一个键从「中间键组」里提出来，固定在最左端。
     * <p>
     * 目的与同文 {@code AlwaysUi} 的 {@code leftMostButton} 一致：显示剪贴板建议条时
     * 只让中间那块让位，最左（⊞/Windows）与最右（收起键盘）两个键**保持可见可点**。
     */
    private void hoistFirstKey(int height) {
        if (mKeys.isEmpty()) return;
        KeyView first = mKeys.get(0);
        ViewGroup parent = (ViewGroup) first.getParent();
        if (parent == null) return;
        parent.removeView(first);
        mRoot.addView(first, 0, new LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, height));
    }

    // ══════════════════════════════════════════════════════════════════════════
    // ★★ 2026-10-12 本地定制：剪贴板建议条
    // ══════════════════════════════════════════════════════════════════════════

    /**
     * ★ 2026-10-13：支持「最大宽度」的 LinearLayout。
     * 原生 View / LinearLayout 都没有 setMaxWidth（只有 TextView 有），而剪贴板药丸需要
     * 「WRAP_CONTENT 随文字收缩 + 一个硬上限防溢出」，所以补一个。
     * onMeasure 里把宽度 spec 夹到 mMaxWidth（AT_MOST），超出就截断；其余交给父类正常测量。
     */
    private static class MaxWidthLinearLayout extends LinearLayout {
        private int mMaxWidth = Integer.MAX_VALUE;

        public MaxWidthLinearLayout(Context context) {
            super(context);
        }

        public void setMaxWidth(int w) {
            if (w != mMaxWidth) {
                mMaxWidth = w;
                requestLayout();
            }
        }

        public int getMaxWidth() {
            return mMaxWidth;
        }

        @Override
        protected void onMeasure(int widthSpec, int heightSpec) {
            int mode = MeasureSpec.getMode(widthSpec);
            int size = MeasureSpec.getSize(widthSpec);
            if ((mode == MeasureSpec.AT_MOST || mode == MeasureSpec.EXACTLY) && size > mMaxWidth) {
                widthSpec = MeasureSpec.makeMeasureSpec(mMaxWidth, MeasureSpec.AT_MOST);
            }
            super.onMeasure(widthSpec, heightSpec);
            if (getMeasuredWidth() > mMaxWidth) {
                setMeasuredDimension(mMaxWidth, getMeasuredHeight());
            }
        }
    }

    private void buildClipBar(int height) {
        Context ctx = getContext();
        mClipBar = new LinearLayout(ctx) {
            @Override
            public CharSequence getAccessibilityClassName() {
                return "com.nirenr.trime.candidate.ClipboardSuggestion";
            }
        };
        mClipBar.setOrientation(HORIZONTAL);
        mClipBar.setGravity(Gravity.CENTER);
        // ★ 透明：它现在**内嵌**在工具栏里（同文 suggestionView 也是透明的，底下的
        //   toolbar 背景直接透出来），不再是自己盖一层带阴影的整行条。
        mClipBar.setBackground(null);
        mClipBar.setPadding(ThemeManager.dp2px(8), 0, ThemeManager.dp2px(8), 0);
        mClipBar.setClickable(true);
        // 点整条 = 直接粘贴（同文 clipboardUi.suggestionView.setOnClickListener）
        OnClickListener pasteClick = new OnClickListener() {
            @Override
            public void onClick(View v) {
                commitClipboardSuggestion();
            }
        };
        mClipBar.setOnClickListener(pasteClick);
        mClipBar.setVisibility(GONE);

        int fg = mKeyStyle.getTextColor();

        // 药丸容器：跟同文一样把「图标 + 内容 + ✕」装进一个圆角浅色块里，
        // 一眼能看出这是「可点的东西」。颜色是 10% 灰（0x1A808080）⇒ 浅色/深色主题都成立。
        // ★ 2026-10-13：用自定义的 MaxWidthLinearLayout（View/LinearLayout 没有 setMaxWidth，
        //   只有 TextView 有，这里补一个），让药丸既能 WRAP_CONTENT 随文字收缩、又有硬上限防溢出。
        MaxWidthLinearLayout pill = new MaxWidthLinearLayout(ctx);
        pill.setOrientation(HORIZONTAL);
        pill.setGravity(Gravity.CENTER);
        pill.setPadding(ThemeManager.dp2px(10), ThemeManager.dp2px(4),
                ThemeManager.dp2px(2), ThemeManager.dp2px(4));
        try {
            android.graphics.drawable.GradientDrawable pillBg =
                    new android.graphics.drawable.GradientDrawable();
            pillBg.setShape(android.graphics.drawable.GradientDrawable.RECTANGLE);
            pillBg.setColor(mToolbarStyle.getColor("clip_suggestion_bg", 0x1A808080));
            pillBg.setCornerRadius(ThemeManager.dp2px(14));
            pill.setBackground(pillBg);
        } catch (Exception ignored) {
        }
        pill.setClickable(true);
        pill.setOnClickListener(pasteClick);
        // ★ 2026-10-13：pill 改回 **WRAP_CONTENT**（随文字长短收缩/伸展），不再铺满整条带。
        //   用户要求「长短随文字变化，超长就忽略一部分」。
        //   ⚠️ 必须给 pill 一个 maxWidth（见下方 layout 监听 + 默认值），否则超长文字会把右侧
        //      关闭圆圈顶出边界被裁掉（2026-10-12 真机实测过的老问题）。
        //   做法：pill 是 WRAP_CONTENT + 上限 = 中间条带可用宽；文字是 WRAP_CONTENT + ellipsize，
        //        短文字 → pill 紧贴内容（小药丸居中线）；长文字 → pill 顶到上限、文字 ellipsize 截断。
        int pillMaxDefault = computeClipPillMaxWidth(ctx);
        // ★ 文字自身的硬上限 = pill 上限 − 图标(18+右距8) − 圆圈(18+左距12) − pill 左右内距(10+2) − 余量。
        //   给 mClipText 单独 setMaxWidth（TextView 原生，必定截省略号），
        //   比只靠 pill 上限更稳 ⇒ 文字再长也顶不掉左侧图标 / 右侧圆圈✕。
        int textMaxDefault = Math.max(pillMaxDefault - ThemeManager.dp2px(72), ThemeManager.dp2px(60));
        pill.setMaxWidth(pillMaxDefault);
        mClipBar.addView(pill, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        // ★ 中间条带真正量出来后，用实际宽度精修 pill 上限（更稳，适配各种屏宽 / 固定键宽）。
        mClipBar.addOnLayoutChangeListener(new View.OnLayoutChangeListener() {
            @Override
            public void onLayoutChange(View v, int l, int t, int r, int b,
                                       int ol, int ot, int or, int ob) {
                int avail = mClipBar.getWidth() - mClipBar.getPaddingLeft() - mClipBar.getPaddingRight();
                if (avail > 0) {
                    int maxPill = avail - ThemeManager.dp2px(12);
                    int maxText = Math.max(maxPill - ThemeManager.dp2px(72), ThemeManager.dp2px(60));
                    if (maxPill > 0 && pill.getMaxWidth() != maxPill) {
                        pill.setMaxWidth(maxPill);
                    }
                    if (mClipText != null && mClipText.getMaxWidth() != maxText) {
                        mClipText.setMaxWidth(maxText);
                    }
                }
            }
        });

        // ① 图标：复用主题工具栏那个剪贴板 PNG（原图是纯白，需按主题文字色染色）
        //   ⚠️ Config.getImagePath(s) 是**拼原样文件名**的（不再补 .png）⇒ 必须写全 "xxx.png"，
        //      否则拿到的是不存在的路径，图标静默丢失（2026-10-12 首次真机就是这个问题）。
        int iconPx = ThemeManager.dp2px(18);
        ImageView icon = new ImageView(ctx);
        Drawable d = null;
        for (String name : new String[]{"mdi_clipboard_check.png", "mdi_clipboard.png"}) {
            try {
                String path = Config.findImagePath(name);
                if (TextUtils.isEmpty(path)) path = Config.getImagePath(name);
                d = Drawable.createFromPath(path);
            } catch (Exception ignored) {
            }
            if (d != null) break;
        }
        if (d != null) {
            d.setBounds(0, 0, iconPx, iconPx);
            try {
                d.setColorFilter(fg, PorterDuff.Mode.SRC_IN);
            } catch (Exception ignored) {
            }
            icon.setImageDrawable(d);
        }
        icon.setContentDescription("剪贴板");
        // ★ 图标 / 文字也各自挂粘贴监听 ⇒ 中间任何位置点下去都算「粘贴」，
        //   不会因为点到子 View 而落空（用户反馈「点了没反应」）。
        icon.setOnClickListener(pasteClick);
        LinearLayout.LayoutParams iconLp = new LinearLayout.LayoutParams(iconPx, iconPx);
        iconLp.rightMargin = ThemeManager.dp2px(8);
        pill.addView(icon, iconLp);

        // ② 内容预览（单行、超长省略；最多 42 字，与同文一致）
        mClipText = new TextView(ctx);
        mClipText.setSingleLine(true);
        mClipText.setEllipsize(TextUtils.TruncateAt.END);
        // ★ 2026-10-12：字号从 14dp 降到 12dp（用户要求「再小一号」），
        //   这样 pill 更矮更轻，右侧 ✕ 也更容易塞进中间条带。
        mClipText.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 12);
        mClipText.setTextColor(fg);
        mClipText.setOnClickListener(pasteClick);
        mClipText.setMaxWidth(textMaxDefault);   // ★ 文字硬上限：长文字在此 ellipsize，绝不顶掉图标 / 圆圈
        // ★ 2026-10-13：文字用 WRAP_CONTENT（不再 weight=1）+ 自身 setMaxWidth（上方已设 textMaxDefault）。
        //   短文字药丸紧贴、随文字变长；长文字 → 文字自身在 textMax 处 ellipsize 截断，
        //   pill 宽度 = 图标 + min(文字, textMax) + 圆圈，恒 < 中间条带 ⇒ 左右图标 / 圆圈✕ 永远完整可见。
        pill.addView(mClipText, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        // ③ 关闭：**代码绘制的「圆圈 + 叉」**（用户要求），只收起建议条、不粘贴。
        //    ⚠️ 为什么不用文字 "✕"：真机上 U+2715 在系统字体里量出来只有 ~1dp 宽，
        //       相当于没显示（2026-10-12 实测，pill 右端一片空白）。画出来最稳，
        //       而且跟本主题其它「代码绘制图标」的做法一致，不依赖任何字体。
        //    ⚠️ 左边留 12dp，跟可粘贴的内容区拉开 ⇒ 想粘贴的人不会误点到关闭。
        View dismiss = new CloseIconView(ctx, fg, ThemeManager.dp2px(1.4f));
        dismiss.setContentDescription("关闭剪贴板建议");
        dismiss.setOnClickListener(new OnClickListener() {
            @Override
            public void onClick(View v) {
                dismissClipboardSuggestion();
            }
        });
        LinearLayout.LayoutParams closeLp = new LinearLayout.LayoutParams(
                ThemeManager.dp2px(18), ThemeManager.dp2px(18));
        closeLp.leftMargin = ThemeManager.dp2px(12);
        closeLp.gravity = Gravity.CENTER_VERTICAL;
        pill.addView(dismiss, closeLp);

        // 插到 mListView 之后、mHide 之前（index 1）⇒ 位置与同文的 animator 一致：
        // 左端 ⊞ 常驻、右端 ⌄ 常驻，只有中间这一块在「键组 / 剪贴板建议」之间互换。
        mRoot.addView(mClipBar, 1,
                new LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, height, 1));
    }

    /**
     * ★ 2026-10-12：把复制到的内容显示到工具栏上。
     * 中间那块键组换成「[图标] 内容 [✕]」，**最左 ⊞ 与最右收起键盘键保持不动**
     * （同文 AlwaysUi：只有 animator 那块在切换）。
     * 由 TrimeService 的剪贴板监听调用；任何按键 / 点 ✕ / 20 秒超时都会收起。
     */
    public void showClipboardSuggestion(CharSequence text) {
        if (mClipBar == null || mClipText == null) return;
        if (TextUtils.isEmpty(text)) {
            dismissClipboardSuggestion();
            return;
        }
        String full = text.toString();
        String preview = clipPreview(full);
        if (preview.isEmpty()) {
            dismissClipboardSuggestion();
            return;
        }
        mClipContent = full;
        mClipText.setText(preview);
        mClipShowing = true;
        applyClipState();
        mClipHandler.removeCallbacks(mClipTimeout);
        mClipHandler.postDelayed(mClipTimeout, CLIP_TIMEOUT_MS);
    }

    /** ★ 2026-10-12：收起剪贴板建议条，恢复正常的工具栏按钮。 */
    public void dismissClipboardSuggestion() {
        mClipHandler.removeCallbacks(mClipTimeout);
        if (!mClipShowing) return;
        mClipShowing = false;
        mClipContent = null;
        applyClipState();
    }

    public boolean isClipboardSuggestionShowing() {
        return mClipShowing;
    }

    /** 显示用预览：换行拍平 + 截断到 42 字（同文 ClipboardSuggestionUi `it.text.take(42)`）。 */
    private static String clipPreview(String full) {
        if (full == null) return "";
        String s = full.replace('\n', ' ').replace('\r', ' ').trim();
        if (s.length() > CLIP_PREVIEW_LEN) s = s.substring(0, CLIP_PREVIEW_LEN);
        return s;
    }

    /**
     * ★ 2026-10-13：pill 的默认最大宽度（dp）。
     * 中间条带可用宽 = 屏宽 − 左固定键(⊞) − 右固定键(⌄) − 条带左右 padding(8×2) − 余量(12)。
     * 两个固定键宽都等于 toolbar.key.min_width（小鹤 / Q40 现均为 40dp）。
     * 这只是构建期兜底值；真正显示时由 addOnLayoutChangeListener 用实测条带宽度精修。
     */
    private static int computeClipPillMaxWidth(Context ctx) {
        int screenDp = 360;
        try {
            android.util.DisplayMetrics dm = ctx.getResources().getDisplayMetrics();
            if (dm.widthPixels > 0 && dm.density > 0) {
                screenDp = (int) (dm.widthPixels / dm.density);
            }
        } catch (Exception ignored) {
        }
        int fixedKeys = 40 + 40;                 // ⊞ + ⌄，= toolbar.key.min_width × 2
        int barPadding = 8 + 8;                  // mClipBar.setPadding(8,0,8,0)
        int slack = 12;                          // 与固定键之间留点缝（比单靠文字上限再多一层保险）
        int maxDp = screenDp - fixedKeys - barPadding - slack;
        return ThemeManager.dp2px(Math.max(maxDp, 120));
    }

    private void applyClipState() {
        if (mClipBar == null || mListView == null) return;
        // setSchema() 会 removeAllViews() + initView() 重建，mClipText 是新的空 TextView
        // ⇒ 建议条还在显示时把内容补回去，否则会变成「有图标有 ✕、中间空白」。
        if (mClipShowing && mClipText != null && mClipContent != null) {
            mClipText.setText(clipPreview(mClipContent));
        }
        // ★ 只换中间那一块：最左（⊞/Windows）与最右（收起键盘）两个键常驻
        //   —— 与同文 AlwaysUi 完全一致。
        mListView.setVisibility(mClipShowing ? GONE : VISIBLE);
        mClipBar.setVisibility(mClipShowing ? VISIBLE : GONE);
    }

    /**
     * 点建议条 = 直接上屏（同文顺序：**先 commitText 再收起**，避免收起时的
     * 可见性/布局变化影响这一次提交）。
     * <p>
     * ⚠️ 用户曾反馈「点了只是消失、没粘贴」：绝大多数情况其实**粘贴成功了**，
     * 只是「复制后原选区还在」，粘贴又把同一段文字盖回选区 ⇒ 看不出变化。
     * 所以这里补一个 Toast 回执，让「确实粘贴了」可见。
     */
    private void commitClipboardSuggestion() {
        String content = mClipContent;
        if (TextUtils.isEmpty(content)) {
            dismissClipboardSuggestion();
            return;
        }
        mTrime.commitText(content);
        dismissClipboardSuggestion();
        String brief = clipPreview(content);
        mTrime.sendMsg("已粘贴：" + (brief.length() > 12 ? brief.substring(0, 12) + "…" : brief));
    }

    @Override
    public void onClick(View v) {
        // 收起键盘（mHide）时顺手把建议条状态清掉，免得下次弹出还是旧内容
        dismissClipboardSuggestion();
        mTrime.requestHideSelf(0);
    }

    public void invalidateAllKeys() {
        for (KeyView key : mKeys) {
            key.invalidateKey();
        }
    }

    /**
     * ★ 2026-10-12：语音输入状态指示。
     * 语音键变色 ⇒ 用户一眼能看到「正在听」还是「正在识别」。
     * 配色可用主题覆盖：toolbar.voice_color_listen / toolbar.voice_color_busy。
     *
     * @param state {@link TrimeService#VOICE_IDLE} / {@link TrimeService#VOICE_LISTENING} / {@link TrimeService#VOICE_BUSY}
     */
    public void setVoiceState(int state) {
        if (mVoiceKey == null)
            return;
        int color;
        switch (state) {
            case TrimeService.VOICE_LISTENING:
                color = mVoiceListenColor;
                break;
            case TrimeService.VOICE_BUSY:
                color = mVoiceBusyColor;
                break;
            default:
                color = mVoiceIdleColor;
                break;
        }
        mVoiceKey.setTextColor(color);
    }

    public void setSchema(String id) {
        removeAllViews();
        initView();
    }

    public KeyView getHide() {
        return mHide;
    }

    /**
     * ★ 2026-10-12：剪贴板建议条右侧的「关闭」图标 —— **代码绘制的圆圈 + 叉**。
     * <p>
     * 不用文字 "✕" 的原因：真机上 U+2715 被系统字体量成 ~1dp 宽，等于没显示
     * （pill 右端只剩一片空白）。画出来不依赖字体，任何主题 / ROM 都能画出来。
     */
    private static class CloseIconView extends View {
        private final Paint mPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final float mStroke;

        CloseIconView(Context context, int color, float stroke) {
            super(context);
            mStroke = stroke;
            mPaint.setColor(color);
            mPaint.setStyle(Paint.Style.STROKE);
            mPaint.setStrokeWidth(stroke);
            mPaint.setStrokeCap(Paint.Cap.ROUND);
        }

        @Override
        protected void onDraw(Canvas canvas) {
            float w = getWidth();
            float h = getHeight();
            if (w <= 0 || h <= 0) return;
            float cx = w / 2f;
            float cy = h / 2f;
            float r = Math.min(w, h) / 2f - mStroke;
            if (r <= 0) return;
            canvas.drawCircle(cx, cy, r, mPaint);
            float k = r * 0.46f;
            canvas.drawLine(cx - k, cy - k, cx + k, cy + k, mPaint);
            canvas.drawLine(cx + k, cy - k, cx - k, cy + k, mPaint);
        }
    }
}
