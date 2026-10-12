/*
 * SPDX-FileCopyrightText: 2015 - 2026 Rime community
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package com.osfans.trime.candidate;

import android.content.Context;
import android.graphics.PorterDuff;
import android.graphics.drawable.Drawable;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.text.TextUtils;
import android.util.TypedValue;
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
    // ★★ 2026-10-12 本地定制：剪贴板建议条（对齐同文 ClipboardSuggestionUi 的交互）
    //   同文的行为：复制之后工具栏**整条换成**「[图标] 内容 [✕]」，
    //   点一下就上屏；做别的动作 / 超时 / 点 ✕ ⇒ 恢复成正常按钮。
    //   中文2 原来只能「点粘贴键 → 弹出剪贴板面板 → 再点条目」，两步。
    //   实现：ToolbarView 里再挂一层 mClipBar（与 mRoot 同尺寸），二者互斥显示。
    // ══════════════════════════════════════════════════════════════════════════
    private LinearLayout mRoot;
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
        addView(root, lp);
        buildClipBar(elevation);

        HorizontalScrollView mListView = new HorizontalScrollView(getContext());
        mListView.setHorizontalScrollBarEnabled(false); // 禁止水平滚动条
        mListView.setVerticalScrollBarEnabled(false);
        LinearLayout itemsLayout = new LinearLayout(getContext());
        itemsLayout.setGravity(Gravity.CENTER);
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
        // ★ 2026-10-12：重建（setSchema 会走这里）后把剪贴板建议条的状态补回去
        applyClipState();
    }

    // ══════════════════════════════════════════════════════════════════════════
    // ★★ 2026-10-12 本地定制：剪贴板建议条
    // ══════════════════════════════════════════════════════════════════════════

    private void buildClipBar(int elevation) {
        Context ctx = getContext();
        mClipBar = new LinearLayout(ctx) {
            @Override
            public CharSequence getAccessibilityClassName() {
                return "com.nirenr.trime.candidate.ClipboardSuggestion";
            }
        };
        mClipBar.setOrientation(HORIZONTAL);
        mClipBar.setGravity(Gravity.CENTER);
        mClipBar.setBackground(mToolbarStyle.getBackground(0xffdddddd));
        mClipBar.setElevation(elevation);
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            int dShadowColor = mToolbarStyle.getColor("shadow_color", 0);
            if (dShadowColor != 0) {
                mClipBar.setOutlineAmbientShadowColor(dShadowColor);
                mClipBar.setOutlineSpotShadowColor(dShadowColor);
            }
        }
        LayoutParams lp = new LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT);
        lp.setMargins(0, 0, 0, elevation);
        mClipBar.setLayoutParams(lp);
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
        LinearLayout pill = new LinearLayout(ctx);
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
        mClipBar.addView(pill, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT));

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
        mClipText.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 14);
        mClipText.setTextColor(fg);
        mClipText.setMaxWidth(ThemeManager.dp2px(220));
        mClipText.setOnClickListener(pasteClick);
        pill.addView(mClipText, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        // ③ 关闭（✕）：只收起建议条，不粘贴。
        //    ⚠️ 左边留 16dp 空白，跟可粘贴的内容区拉开 ⇒ 想粘贴的人不会误点到 ✕
        //    （用户反馈过「点一下就没了、也没粘贴」，多半是蹭到了这个 ✕）。
        TextView dismiss = new TextView(ctx);
        dismiss.setText("✕");
        dismiss.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 16);
        dismiss.setTextColor(fg);
        dismiss.setGravity(Gravity.CENTER);
        dismiss.setPadding(ThemeManager.dp2px(16), ThemeManager.dp2px(6), ThemeManager.dp2px(4), ThemeManager.dp2px(6));
        dismiss.setContentDescription("关闭剪贴板建议");
        dismiss.setOnClickListener(new OnClickListener() {
            @Override
            public void onClick(View v) {
                dismissClipboardSuggestion();
            }
        });
        pill.addView(dismiss, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.MATCH_PARENT));

        addView(mClipBar);
    }

    /**
     * ★ 2026-10-12：把复制到的内容显示到工具栏上（工具栏整条换成「[图标] 内容 [✕]」）。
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

    private void applyClipState() {
        if (mRoot == null || mClipBar == null) return;
        // setSchema() 会 removeAllViews() + initView() 重建，mClipText 是新的空 TextView
        // ⇒ 建议条还在显示时把内容补回去，否则会变成「有图标有 ✕、中间空白」。
        if (mClipShowing && mClipText != null && mClipContent != null) {
            mClipText.setText(clipPreview(mClipContent));
        }
        mRoot.setVisibility(mClipShowing ? GONE : VISIBLE);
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
}
