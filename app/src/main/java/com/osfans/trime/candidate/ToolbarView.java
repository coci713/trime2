/*
 * SPDX-FileCopyrightText: 2015 - 2026 Rime community
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package com.osfans.trime.candidate;

import android.content.Context;
import android.content.Intent;
import android.graphics.Canvas;
import android.provider.Settings;
import android.graphics.Paint;
import android.graphics.PorterDuff;
import android.graphics.drawable.Drawable;
import android.os.Build;
import android.os.Handler;
import android.os.SystemClock;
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
import com.osfans.trime.SmsPermissionActivity;
import com.osfans.trime.TrimeService;
import com.osfans.trime.core.Rime;
import com.osfans.trime.core.RimeSchema;
import com.osfans.trime.keyboard.KeyView;
import com.osfans.trime.keyboard.MenuKeyState;
import com.osfans.trime.theme.KeyStyle;
import com.osfans.trime.theme.Style;
import com.osfans.trime.theme.ThemeManager;
import com.osfans.trime.util.Function;
import com.osfans.trime.KeyboardPrefs;

import org.luaj.LuaTable;
import org.luaj.LuaValue;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

public class ToolbarView extends LinearLayout implements View.OnClickListener {
    private final TrimeService mTrime;
    private final Style mToolbarStyle;
    private final KeyStyle mKeyStyle;
    private ArrayList<KeyView> mKeys = new ArrayList<>();
    private KeyView mHide;
    /**
     * ★ 2026-10-17：打字速度键（可开关）。
     * <p>
     * 在样式的 {@code toolbar.keys} 里写一行 {@code "TB_speed"} 就会出现，
     * 删掉就完全不显示 —— 键面实时显示「字/分钟」的数字，不发送任何事件。
     * 数值来自 {@link TrimeService#getSpeed()}（算法移植自中文1 trime_pro）。
     * <p>
     * ⚠️ 早先的版本是把数字挂在「收起键盘 ▽」上（零宽度成本），用户反馈位置不好，
     * 已改成独立键；{@link #mHideBaseText} 保留只为把 ▽ 还原成原样。
     */
    private String mHideBaseText = "▽";
    private KeyView mSpeedKey;
    private int mSpeed = 0;
    /** 速度键在没数据时显示的占位符（不能显示 "0"，否则像数字键）。 */
    private static final String SPEED_PLACEHOLDER = "—";
    // ★ 2026-10-12：语音键引用 + 三档配色（用于显示语音输入状态）
    private KeyView mVoiceKey;
    private int mVoiceIdleColor = 0xff333333;
    // ★ 2026-10-28 用户：语音键要的是「点一下变橙、橙色常亮」，所以"正在听"直接用橙色，
    //   和"正在识别"同色 —— 用户视角只有两态：灰（关）/ 橙（开）。
    //   主题仍可用 toolbar.voice_color_listen / voice_color_busy 分别覆盖。
    private int mVoiceListenColor = 0xfffb8c00;
    private int mVoiceBusyColor = 0xfffb8c00;
    /**
     * ★ 2026-10-28：记住最后一次语音状态。
     * <p>
     * 原来只在 {@link #setVoiceState(int)} 那一刻给键上色，一旦键被重建 / 被
     * {@link #invalidateAllKeys()} 重刷（Rime option 变化就会触发），颜色就回到样式默认（灰），
     * 于是出现「点击变橙 → 闪一下灰 → 再变橙」。现在重刷完把状态重新贴回去。
     * <p>
     * 用 <b>static</b> 是因为工具栏整个实例会被重建（切主题/键盘、候选项布局变化都可能新建
     * ToolbarView）：新实例的成员变量会回到 IDLE，于是语音明明还在录、麦克风却是灰的。
     * 语音会话本身就是全进程单例（Speech），界面状态跟着做成进程级是自洽的。
     */
    private static int sVoiceState = TrimeService.VOICE_IDLE;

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
    /** 中间那块「键组」（★ 2026-11-02：由 HorizontalScrollView 改为 LinearLayout，
     *  以便图标按 weight=1 等宽铺满；实际只用于 setClipChildren / 显隐切换，无 scroll API）。 */
    private LinearLayout mListView;
    private LinearLayout mClipBar;
    private TextView mClipText;
    /** 完整内容（显示时截断到 42 字，粘贴时上屏完整内容）。 */
    private String mClipContent;
    /** ★ 2026-10-22 图片剪贴板：URI + MIME（点药丸 = commitContent 插进编辑器）。 */
    private android.net.Uri mClipUri;
    private String mClipMime;
    private boolean mClipShowing;
    /** ★ 2026-12-10：用户点 ✕ 主动关掉的内容；同源内容短时间内再弹时跳过，避免「删不掉」。 */
    private String mDismissedContent;
    private long mDismissedAt;
    private static final long CLIP_DISMISS_SUPPRESS_MS = 60000L;
    /** ★ 2026-12-10：录音遮罩是否生效（setContentHidden）。生效时药丸强制不显示。 */
    private boolean mContentHidden;
    private final Handler mClipHandler = new Handler(Looper.getMainLooper());
    private final Runnable mClipTimeout = new Runnable() {
        @Override
        public void run() {
            dismissClipboardSuggestion();
        }
    };
    /** ★ 2026-12-16：药丸自动消失时长，用户定 3 秒（原 20 秒太久，复制后没点就占着工具栏）。 */
    private static final long CLIP_TIMEOUT_MS = 3000L;
    /** 同文 ClipboardSuggestionUi 里 `it.text.take(42)`。 */
    private static final int CLIP_PREVIEW_LEN = 42;

    // ══════════════════════════════════════════════════════════════════════════
    // ★★ 2026-10-19 本地定制：词组提醒 pill（与剪贴板建议条同一位置/机制，
    //    见 DictHint：上屏的字可组成词库词组时浮动提示，纯展示、4 秒自动消失，点/✕ 收起）
    private LinearLayout mDictHintBar;
    private TextView mDictHintText;
    private boolean mDictHintShowing;
    private final Handler mDictHintHandler = new Handler(Looper.getMainLooper());
    private final Runnable mDictHintTimeout = () -> dismissDictHint();
    private static final long DICT_HINT_TIMEOUT_MS = 4000L;

    // ══════════════════════════════════════════════════════════════════════════
    // ★★ 2026-10-27 本地定制：短信验证码条
    //    优先级高于词组提醒与剪贴板建议（它是「可以点一下真的填进去」的操作项，
    //    纯提示让位）。两种形态共用一条：
    //      · 有码     → 「验证码 123456  填入」，点整条即上屏
    //      · 无权限   → 「开启验证码一键填入」，点它弹系统权限框
    // ══════════════════════════════════════════════════════════════════════════
    private LinearLayout mCodeBar;
    private TextView mCodeText;
    private TextView mCodeAction;
    private boolean mCodeShowing;
    /** 当前待填入的验证码；为空表示这条是「去授权」的引导态。 */
    private String mCodeValue;
    private final Handler mCodeHandler = new Handler(Looper.getMainLooper());
    private final Runnable mCodeTimeout = () -> dismissSmsCode();
    /** 验证码提示最多挂 60 秒（短信本身 10 分钟内有效，但条不能一直占着候选栏）。 */
    private static final long CODE_TIMEOUT_MS = 60_000L;

    /** 引导态类型：普通有码 / 去授权(READ_SMS) / 监听被系统杀掉需恢复。 */
    private static final int CODE_GUIDE_NONE = 0;
    private static final int CODE_GUIDE_PERM = 1;
    private static final int CODE_GUIDE_LISTENER = 2;
    private int mCodeGuideMode = CODE_GUIDE_NONE;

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
        root.setBackground(ThemeManager.getStyle().getBoolean("shared_background", false) ? null : mToolbarStyle.getBackground(0xffdddddd));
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
        // ★ 2026-10-16：让长按弹窗能越过工具栏边界绘制
        mRoot.setClipChildren(false);
        View panel = GlassBar.wrap(root, mToolbarStyle);
        addView(panel, lp);

        // ★ 2026-11-02：mListView 由 HorizontalScrollView 改为 LinearLayout。
        //   等宽铺满需要子项按 weight=1 均分，而 HorizontalScrollView 子项宽度是 UNSPECIFIED、
        //   weight 不生效 ⇒ 必须换成 LinearLayout。它实际只用于 setClipChildren / 显隐切换
        //   （没有任何 scroll API 被调用），换成 LinearLayout 不丢功能、反而让等宽成立。
        mListView = new LinearLayout(getContext());
        mListView.setOrientation(LinearLayout.HORIZONTAL);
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
            mHideBaseText = hide.get("text").optjstring("▽");
        } else {
            mHideBaseText = hide.optjstring("▽");
        }
        mHide.setText(mHideBaseText);
        mHide.setContentDescription("收起键盘");
        mHide.setOnClickListener(this);
        mHide.setMinimumWidth(keyMinWidth);

        root.addView(mListView, new LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, height, 1));
        root.addView(mHide, new LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, height));
        // ★ 2026-10-19：每次重建都重新识别语音键/速度键；先清引用，
        //   否则切换到没有 TB_speed / VOICE_ASSIST 的主题后，这两个字段还持有
        //   上一轮已 detach 的旧 KeyView（当前逻辑只会给不可见 view setText 而不崩，
        //   但留着陈旧引用是个隐患：以后谁拿它做事就会出诡异 bug）。
        mVoiceKey = null;
        mSpeedKey = null;
        // 词组提醒条同样整条重建：旧状态清掉，别让新 bar 停在旧 showing 状态
        mDictHintHandler.removeCallbacks(mDictHintTimeout);
        mDictHintShowing = false;
        // ★ 2026-10-27 验证码条同理：重建后由 TrimeService 重新 poll 一次决定要不要显示
        mCodeHandler.removeCallbacks(mCodeTimeout);
        mCodeShowing = false;
        mCodeValue = null;
        try {
            if (Rime.isEngineAvailable() && mToolbarStyle.get("schema_switches").optboolean(false) && !Rime.getCurrentRimeSchema().equals(".default")) {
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
                    addKey(itemsLayout, key, height);
                    Rime.setRimeOption(aSwitch.getName(), aSwitch.getReset() != 0);
                }
            }
        } catch (Exception e) {
            e.printStackTrace();
        }

        LuaValue keys = mToolbarStyle.get("keys").opttable(new LuaTable());
        // ★ 2026-11-02：按「用户设置的顺序」重排可配置图标（⊞菜单仍最左、收起键固定最右），
        //   渲染列表已处理显隐，故循环里不再判 toolbarKeyVisible。
        List<LuaValue> renderList = buildToolbarRenderList(keys);
        for (LuaValue o : renderList) {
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
                    addKey(itemsLayout, key, height);
                } else {
                    // ★ 2026-10-12：记住语音键，语音输入过程中给它变色 ⇒ 用户能看到「正在听 / 正在识别」
                    // ★ 2026-10-19：语音键的 click 有四种形态都要认出来，否则 setVoiceState() 找不到键、
                    //   语音状态变色失效（工具栏一直灰）：
                    //   ① click: VOICE_ASSIST（纯字符串）
                    //   ② - VOICE_ASSIST（纯字符串表项，走 isstring 分支）
                    //   ③ click: {send: VOICE_ASSIST, popup:...}（表项：单击语音、长按弹菜单）
                    //   ④ long_click: VOICE_ASSIST（如 main.lua 的 VOICE_ASSIST 预设写法）
                    Key keyObj = o.get("click").isnil() ? new Key(new Event(o)) : new Key(o);
                    KeyView key = actionKey(o, keyObj, style);
                    addKey(itemsLayout, key, height);
                    if (isVoiceClick(o)) {
                        mVoiceKey = key;
                        mVoiceIdleColor = style.getTextColor();
                        mVoiceListenColor = mToolbarStyle.getColor("voice_color_listen", 0xfffb8c00);
                        mVoiceBusyColor = mToolbarStyle.getColor("voice_color_busy", 0xfffb8c00);
                    }
                }
            } else if (o.isstring()) {
                String keyName = o.tojstring();
                // ★ 2026-10-17：打字速度键 —— 只做展示，不能建成普通 Key
                //   （new Key("TB_speed") 会当成一个会发送事件的键，甚至把名字打上屏）。
                //   所以这里单独建一个不带 Key 的 KeyView：点击无效，键面由 applySpeed() 刷新。
                if ("TB_speed".equals(keyName)) {
                    KeyView speedKey = new KeyView(getContext(), mKeyStyle);
                    speedKey.setText(SPEED_PLACEHOLDER);
                    speedKey.setContentDescription("打字速度");
                    itemsLayout.addView(speedKey, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f));
                    mKeys.add(speedKey);
                    mSpeedKey = speedKey;
                    continue;
                }
                KeyView key = actionKey(o, new Key(keyName), mKeyStyle);
                addKey(itemsLayout, key, height);
                // ★ 2026-10-12：记住语音键，语音输入过程中给它变色 ⇒ 用户能看到「正在听 / 正在识别」
                if ("VOICE_ASSIST".equals(keyName)) {
                    mVoiceKey = key;
                    mVoiceIdleColor = mKeyStyle.getTextColor();
                    mVoiceListenColor = mToolbarStyle.getColor("voice_color_listen", 0xfffb8c00);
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
        // ★ 2026-10-17：同理，重建后把速度数字补回去，否则切一次主题就只剩占位符。
        applySpeed();
        buildDictHintBar(height);
        // ★ 2026-10-27：验证码条最后建 —— 它要压在词组提醒之上（index 更大 = 更靠右）
        buildCodeBar(height);
        // ★ 2026-10-28：重建后语音键是全新的（默认灰），把当前语音状态补回去，
        //   否则语音进行中切一次主题/键盘，麦克风就"灭了"但实际还在录。
        Log.i("ToolbarView", "initView done, restore voiceState=" + sVoiceState + " key=" + (mVoiceKey != null));
        setVoiceState(sVoiceState);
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
        // ★ 2026-11-02：田字（⊞）菜单键的两个间距问题一起修：
        //   ① 原贴屏幕左边缘（WRAP_CONTENT + min_width，零间距）⇒ 加 4dp 左边距稍往右；
        //   ② ⊞ 图标被特意放大（toolbar_win.text_size=24，其余键 20），键宽却同为 min_width，
        //      于是它左右留白各比别的键少 2dp，视觉上「⊞↔undo」比「undo↔redo」挤。
        //      ⇒ 键宽补 4dp（24-20），留白回到与其它键一致的 8dp，间距自然对齐。
        //   ⚠️ 只动 ⊞ 这一个键：中间图标组由 mListView(weight=1) 自动吸收，右侧收起键位置不变。
        int keyMinWidth = mKeyStyle.getSize("min_width", height);
        int iconGrow = ThemeManager.dp2px(4);   // 24 - 20 = 4dp
        LayoutParams firstLp = new LayoutParams(keyMinWidth + iconGrow, height);
        // ★ 2026-11-03：leftMargin 从 4dp 改成 0。
        //   算一下两端的「图标到屏幕边缘」距离（density 3.5）：
        //     ⊞：键宽 36+4=40，图标 24 ⇒ 内边距 (40-24)/2 = 8dp，原 + leftMargin 4 = 12dp；
        //     ⌨（收起键）：键宽 max(36,20)=36，图标 20 ⇒ 内边距 (36-20)/2 = 8dp，右边距 0 = 8dp。
        //   ⇒ 左边比右边多 4dp（用户反馈「离左边空间大了一点点」）。去掉 leftMargin 后两端都是 8dp。
        firstLp.leftMargin = 0;
        mRoot.addView(first, 0, firstLp);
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
                // ★★ 2026-12-07 修「复制后药丸条偶尔被压成一小段、图标/文字/✕ 全不见」。
                //   根因：mClipBar 刚从 GONE 切到 VISIBLE 时，getWidth() 可能还是布局未完成
                //   的中间值（几十像素）。旧代码只判断 avail > 0 就拿去算 maxPill，于是
                //   pill 的 maxWidth 被设成几十像素 ⇒ 三个子 View 全被裁掉，只剩一小段背景。
                //   这也解释了为什么「偶尔」出现 —— 取决于那一刻的布局时序。
                //   修复：条带宽度必须达到合理下限（120dp，与 computeClipPillMaxWidth 的
                //   最小返回一致）才做精修；否则保持初始值（那个值由屏幕宽算出，安全）。
                final int saneMin = ThemeManager.dp2px(120);
                if (avail >= saneMin) {
                    int maxPill = Math.max(avail - ThemeManager.dp2px(12), saneMin);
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
                // ★ 2026-12-10：记住用户主动关掉的内容，
                //   同步服务短时间内用同一条 setPrimaryClip 反复弹时直接跳过（修「删不掉」）。
                mDismissedContent = mClipContent != null ? mClipContent
                        : (mClipText != null ? mClipText.getText().toString() : null);
                mDismissedAt = SystemClock.uptimeMillis();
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
     * ★ 2026-10-19 本地定制：词组提醒条（与剪贴板建议条同位置/同样式，纯展示）。
     * 由 TrimeService.commitText → DictHint 查词命中后调 {@link #showDictHint(List)}。
     */
    private void buildDictHintBar(int height) {
        Context ctx = getContext();
        mDictHintBar = new LinearLayout(ctx);
        mDictHintBar.setOrientation(LinearLayout.HORIZONTAL);
        mDictHintBar.setGravity(Gravity.CENTER);
        mDictHintBar.setBackground(null);
        mDictHintBar.setPadding(ThemeManager.dp2px(8), 0, ThemeManager.dp2px(8), 0);
        mDictHintBar.setClickable(true);
        // 纯提示：点哪都是收起（不发送、不改文字）
        mDictHintBar.setOnClickListener(v -> dismissDictHint());
        mDictHintBar.setVisibility(GONE);

        int fg = mKeyStyle.getTextColor();
        MaxWidthLinearLayout pill = new MaxWidthLinearLayout(ctx);
        pill.setOrientation(LinearLayout.HORIZONTAL);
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
        pill.setMaxWidth(computeClipPillMaxWidth(ctx));
        pill.setClickable(true);
        pill.setOnClickListener(v -> dismissDictHint());

        mDictHintText = new TextView(ctx);
        mDictHintText.setTextColor(fg);
        mDictHintText.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
        mDictHintText.setSingleLine(true);
        mDictHintText.setEllipsize(TextUtils.TruncateAt.END);
        mDictHintText.setMaxWidth(Math.max(computeClipPillMaxWidth(ctx)
                - ThemeManager.dp2px(72), ThemeManager.dp2px(60)));
        pill.addView(mDictHintText, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        // 关闭圈：复用剪贴板建议条那个代码绘制的 CloseIconView
        View dismiss = new CloseIconView(ctx, fg, ThemeManager.dp2px(1.4f));
        dismiss.setContentDescription("关闭词组提醒");
        dismiss.setOnClickListener(v -> dismissDictHint());
        LinearLayout.LayoutParams closeLp = new LinearLayout.LayoutParams(
                ThemeManager.dp2px(18), ThemeManager.dp2px(18));
        closeLp.leftMargin = ThemeManager.dp2px(12);
        closeLp.gravity = Gravity.CENTER_VERTICAL;
        pill.addView(dismiss, closeLp);

        mDictHintBar.addView(pill, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        // 插在剪贴板建议条之后、收起键之前（index 2）
        mRoot.addView(mDictHintBar, 2,
                new LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, height, 1));
    }

    // ══════════════════════════════════════════════════════════════════════════
    // ★★ 2026-10-27 本地定制：短信验证码条
    // ══════════════════════════════════════════════════════════════════════════

    /**
     * 验证码条：与剪贴板建议 / 词组提醒同位置、同样式，但**整条可点即填入**。
     *
     * <p>为什么不做「自动填入」：验证码框旁边常常还有「获取验证码」按钮、
     * 或者用户只是想先看看，自动填进去反而要删。点一下刚好。
     */
    private void buildCodeBar(int height) {
        Context ctx = getContext();
        mCodeBar = new LinearLayout(ctx);
        mCodeBar.setOrientation(LinearLayout.HORIZONTAL);
        mCodeBar.setGravity(Gravity.CENTER);
        mCodeBar.setBackground(null);
        mCodeBar.setPadding(ThemeManager.dp2px(8), 0, ThemeManager.dp2px(8), 0);
        // 注意：整条 bar 不设点击 —— 它宽度是 MATCH_PARENT，整条可点会导致
        // 点工具栏任意空白处都被填入验证码。点击范围只给下面那个胶囊。
        mCodeBar.setClickable(false);
        mCodeBar.setVisibility(GONE);

        int fg = mKeyStyle.getTextColor();
        MaxWidthLinearLayout pill = new MaxWidthLinearLayout(ctx);
        pill.setOrientation(LinearLayout.HORIZONTAL);
        pill.setGravity(Gravity.CENTER);
        pill.setPadding(ThemeManager.dp2px(10), ThemeManager.dp2px(4),
                ThemeManager.dp2px(10), ThemeManager.dp2px(4));
        try {
            android.graphics.drawable.GradientDrawable pillBg =
                    new android.graphics.drawable.GradientDrawable();
            pillBg.setShape(android.graphics.drawable.GradientDrawable.RECTANGLE);
            // 比剪贴板条稍实一点，让人一眼看出这条「可以点」
            pillBg.setColor(mToolbarStyle.getColor("clip_suggestion_bg", 0x1A808080));
            pillBg.setStroke(ThemeManager.dp2px(1),
                    mToolbarStyle.getColor("code_border_color", 0x33808080));
            pillBg.setCornerRadius(ThemeManager.dp2px(14));
            pill.setBackground(pillBg);
        } catch (Exception ignored) {
        }
        pill.setMaxWidth(computeClipPillMaxWidth(ctx));
        pill.setClickable(true);
        pill.setOnClickListener(v -> onCodeBarClick());

        mCodeText = new TextView(ctx);
        mCodeText.setTextColor(fg);
        mCodeText.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
        mCodeText.setSingleLine(true);
        mCodeText.setEllipsize(TextUtils.TruncateAt.END);
        mCodeText.setMaxWidth(Math.max(computeClipPillMaxWidth(ctx)
                - ThemeManager.dp2px(110), ThemeManager.dp2px(80)));
        pill.addView(mCodeText, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        mCodeAction = new TextView(ctx);
        mCodeAction.setTextColor(mToolbarStyle.getColor("code_action_color",
                mToolbarStyle.getColor("clip_action_color", 0xFF3D7EFF)));
        mCodeAction.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
        mCodeAction.setTypeface(null, android.graphics.Typeface.BOLD);
        mCodeAction.setSingleLine(true);
        LinearLayout.LayoutParams actLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        actLp.leftMargin = ThemeManager.dp2px(10);
        actLp.gravity = Gravity.CENTER_VERTICAL;
        pill.addView(mCodeAction, actLp);

        mCodeBar.addView(pill, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        // 插在词组提醒之后（index 3）—— 优先级最高的一条
        mRoot.addView(mCodeBar, 3,
                new LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, height, 1));
    }

    /**
     * 显示验证码条。
     *
     * @param code 已解析出的验证码；null / 空 ⇒ 显示「去授权」引导态
     */
    public void showSmsCode(String code) {
        if (mCodeBar == null || mCodeText == null) {
            android.util.Log.w("SmsCodeUi", "show: bar not built");
            return;
        }
        mCodeValue = TextUtils.isEmpty(code) ? null : code;
        if (mCodeValue != null) {
            mCodeText.setText("验证码 " + mCodeValue);
            mCodeAction.setText("填入");
            mCodeGuideMode = CODE_GUIDE_NONE;
        } else {
            mCodeText.setText("开启验证码一键填入");
            mCodeAction.setText("去开启");
            mCodeGuideMode = CODE_GUIDE_PERM;
        }
        mCodeShowing = true;
        applyDictHintState();
        mCodeHandler.removeCallbacks(mCodeTimeout);
        mCodeHandler.postDelayed(mCodeTimeout, CODE_TIMEOUT_MS);
        android.util.Log.i("SmsCodeUi", "show: " + (mCodeValue == null ? "<guide>" : mCodeValue)
                + " vis=" + mCodeBar.getVisibility());
    }

    /**
     * 显示「监听被系统杀掉」的恢复引导。点击胶囊跳到系统「通知使用权」设置页，
     * 让用户手动关→开一次即可复活（vivo 不会自动重连）。
     */
    public void showListenerGuide() {
        if (mCodeBar == null || mCodeText == null) {
            android.util.Log.w("SmsCodeUi", "showListenerGuide: bar not built");
            return;
        }
        mCodeValue = null;
        mCodeGuideMode = CODE_GUIDE_LISTENER;
        mCodeText.setText("开启无障碍以自动填码");
        mCodeAction.setText("去开启");
        mCodeShowing = true;
        applyDictHintState();
        mCodeHandler.removeCallbacks(mCodeTimeout);
        mCodeHandler.postDelayed(mCodeTimeout, CODE_TIMEOUT_MS);
        android.util.Log.i("SmsCodeUi", "showListenerGuide vis=" + mCodeBar.getVisibility());
    }

    public void dismissSmsCode() {
        mCodeHandler.removeCallbacks(mCodeTimeout);
        mCodeValue = null;
        mCodeGuideMode = CODE_GUIDE_NONE;
        if (!mCodeShowing) return;
        mCodeShowing = false;
        applyDictHintState();
    }

    public boolean isSmsCodeShowing() {
        return mCodeShowing;
    }

    private void onCodeBarClick() {
        if (mCodeValue != null) {
            String code = mCodeValue;
            dismissSmsCode();
            TrimeService svc = TrimeService.getInstance();
            if (svc != null) svc.fillSmsCode(code);
        } else if (mCodeGuideMode == CODE_GUIDE_LISTENER) {
            // 引导用户去「设置 → 无障碍」开启本输入法的无障碍服务（vivo 上最稳的验证码抓取通道，豆包同款）
            dismissSmsCode();
            try {
                Intent it = new Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS);
                it.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                getContext().startActivity(it);
            } catch (Throwable t) {
                android.util.Log.w("SmsCodeUi", "open accessibility settings failed: " + t);
            }
        } else {
            // 引导态：弹系统权限框（输入法是 Service，需要走透明 Activity 中转）
            dismissSmsCode();
            try {
                Intent it = new Intent(getContext(), SmsPermissionActivity.class);
                it.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TOP);
                getContext().startActivity(it);
            } catch (Throwable t) {
                android.util.Log.w("SmsCodeUi", "start permission activity failed: " + t);
            }
        }
    }

    /**
     * ★ 2026-10-19：显示词组提醒。words 已由 DictHint 组装成显示文本
     * （如 {@code 词组「你好」 ni hao}，一次只来一条）；空 ⇒ 收起。
     * 中间带同一时刻只显示一个 bar（词组优先，剪贴板建议顺延隐藏，数据不丢）。
     */
    public void showDictHint(java.util.List<String> words) {
        // ★ 2026-10-20：常驻日志。以前这里 null 就直接 return，logcat 里
        //   「DictHint 命中」和「界面没反应」长得一模一样，无法定位是没建条还是没显示。
        if (mDictHintBar == null || mDictHintText == null) {
            android.util.Log.w("DictHintUi", "show: bar=" + (mDictHintBar == null ? "null" : "ok")
                    + " text=" + (mDictHintText == null ? "null" : "ok") + " ⇒ 未构建，放弃");
            return;
        }
        if (words == null || words.isEmpty()) {
            dismissDictHint();
            return;
        }
        mDictHintText.setText(words.get(0));
        mDictHintShowing = true;
        applyDictHintState();
        mDictHintHandler.removeCallbacks(mDictHintTimeout);
        mDictHintHandler.postDelayed(mDictHintTimeout, DICT_HINT_TIMEOUT_MS);
        android.util.Log.i("DictHintUi", "show: " + words.get(0)
                + " barVis=" + mDictHintBar.getVisibility()
                + " listVis=" + (mListView == null ? -1 : mListView.getVisibility())
                + " h=" + mDictHintBar.getHeight() + " w=" + mDictHintBar.getWidth()
                + " parent=" + (mDictHintBar.getParent() == null ? "null" : "ok"));
    }

    /** ★ 2026-10-19：收起词组提醒条。 */
    public void dismissDictHint() {
        mDictHintHandler.removeCallbacks(mDictHintTimeout);
        if (!mDictHintShowing) return;
        mDictHintShowing = false;
        applyDictHintState();
    }

    /**
     * 中间那块区域的唯一仲裁点：同一时刻只显示一条 bar。
     *
     * <p>优先级（高 → 低）：**验证码 > 词组提醒 > 剪贴板建议**。
     * 验证码排最前是因为它带操作（点一下真能上屏），纯提示应该让位；
     * 被压下去的 {@code mClipShowing} / {@code mDictHintShowing} 只隐藏不重置，
     * 高优先级那条消失后会自动恢复。
     */
    private void applyDictHintState() {
        if (mDictHintBar == null || mListView == null) return;
        boolean showCode = mCodeShowing;
        boolean showDict = !showCode && mDictHintShowing;
        boolean showClip = !showCode && !showDict && mClipShowing && !mContentHidden;

        if (mCodeBar != null) mCodeBar.setVisibility(showCode ? VISIBLE : GONE);
        if (mDictHintBar != null) mDictHintBar.setVisibility(showDict ? VISIBLE : GONE);
        if (mClipBar != null) mClipBar.setVisibility(showClip ? VISIBLE : GONE);
        mListView.setVisibility((showCode || showDict || showClip) ? GONE : VISIBLE);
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
        // ★ 2026-12-10：用户点 ✕ 主动关掉的同一条内容，不再自动弹出（修「删不掉」）。
        //   同步服务 setPrimaryClip → onPrimaryClipChanged 会把同一条反复弹药丸，
        //   点 ✕ 跟不上它弹的速度，看起来就是关不掉。记住被关掉的内容，同源跳过。
        //   ⚠️ 只比对「内容相同」不算：用户重新复制同一段文字是要弹的 ⇒ 用带超时的抑制窗。
        if (full.equals(mDismissedContent)
                && SystemClock.uptimeMillis() - mDismissedAt < CLIP_DISMISS_SUPPRESS_MS) return;
        // ★ 2026-12-10：录音遮罩期间不弹药丸（会从波形旁边冒出来，见 applyClipState）。
        if (mContentHidden) return;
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
        mClipUri = null;
        mClipMime = null;
        applyClipState();
    }

    /**
     * ★ 2026-10-22：显示图片剪贴板药丸（同步拉下来的图片 / 本地复制的图片）。
     *
     * <p>文字形态的预览是内容本身，图片没有可显示的短文本，就用「[图片] 文件名」。
     * 点药丸 = {@link #commitClipboardSuggestion()} 里的 commitContent 分支。
     */
    public void showClipboardFileSuggestion(android.net.Uri uri, String mime, String name) {
        if (mClipBar == null || mClipText == null || uri == null) return;
        // ★ 2026-12-15：与文字药丸保持一致 —— 录音遮罩期间不弹，免得解除遮罩后冒出来。
        if (mContentHidden) return;
        String label = "[图片] " + (name == null || name.isEmpty() ? "clipboard" : name);
        // ★ 2026-12-15：与文字药丸一致，点过 ✕ 的同一张图在抑制窗内不再自动弹出。
        if (label.equals(mDismissedContent)
                && SystemClock.uptimeMillis() - mDismissedAt < CLIP_DISMISS_SUPPRESS_MS) return;
        mClipUri = uri;
        mClipMime = mime;
        mClipContent = null; // 明确这不是文本，别走 commitText 分支
        mClipText.setText(label);
        mClipShowing = true;
        applyClipState();
        mClipHandler.removeCallbacks(mClipTimeout);
        mClipHandler.postDelayed(mClipTimeout, CLIP_TIMEOUT_MS);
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
        // ★ 2026-12-15：可见性统一交给 applyDictHintState() 仲裁（验证码 > 词组 > 剪贴板）。
        //   原来这里自己算「只看 mClipShowing/mDictHintShowing」，漏了 mCodeShowing：
        //   验证码条显示期间药丸超时收起，这里会把候选栏设回 VISIBLE，验证码条和候选栏
        //   各占一半宽；反之复制文字也会让剪贴板条和验证码条同时亮出来。
        //   顺带也处理了「录音遮罩期间强制隐藏」。
        // ★ 2026-12-07：每次显示前把药丸上限重置成「按屏幕宽算出的安全值」。
        //   防止上一次因布局时序异常被压扁后，那个过小的 maxWidth 残留下来（见 layout 监听里的说明）。
        if (mClipShowing) {
            View p = mClipBar.getChildCount() > 0 ? mClipBar.getChildAt(0) : null;
            if (p instanceof MaxWidthLinearLayout) {
                ((MaxWidthLinearLayout) p).setMaxWidth(computeClipPillMaxWidth(getContext()));
            }
        }
        applyDictHintState();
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
        // ★ 2026-10-22 图片优先：走 commitContent（IME 插富内容的正道）
        if (mClipUri != null) {
            commitClipboardFile();
            return;
        }
        String content = mClipContent;
        if (TextUtils.isEmpty(content)) {
            dismissClipboardSuggestion();
            return;
        }
        mTrime.commitText(content, false); // ★ 2026-10-19：粘贴整段不进词组词流
        dismissClipboardSuggestion();
        String brief = clipPreview(content);
        mTrime.sendMsg("已粘贴：" + (brief.length() > 12 ? brief.substring(0, 12) + "…" : brief));
    }

    /**
     * 把图片插进当前编辑器。
     *
     * <p>逻辑已收到 {@link TrimeService#commitImageToEditor}（药丸和 Lua 面板点图共用），
     * 这里只负责Toast 回执。返回 false = 目标 App 没声明 {@code contentMimeTypes}
     * （很多国产 App 没声明），提示用户用 App 自己的「长按 → 粘贴」
     * （URI 读权限在 {@link TrimeService#applySyncedFile} 时已经授过）。
     */
    private void commitClipboardFile() {
        final android.net.Uri uri = mClipUri;
        final String mime = mClipMime;
        dismissClipboardSuggestion();
        if (uri == null || mTrime == null) return;
        boolean done = mTrime.commitImageToEditor(uri, mime);
        if (done) {
            mTrime.sendMsg("已插入图片");
        } else {
            mTrime.sendMsg("当前应用不支持插入图片，可长按输入框→粘贴");
        }
    }

    private void addKey(LinearLayout parent, KeyView key, int height) {
        int maxLabelWidth = Math.max(height, Math.min(ThemeManager.dp2px(160),
                getResources().getDisplayMetrics().widthPixels / 2));
        key.setLabelMaxWidth(maxLabelWidth);
        // 保留本地 Q40 工具栏等宽 10 槽排布，同时套用 1.1.2 的长标签省略上限与图标绑定
        parent.addView(key, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f));
        key.setMinimumWidth(mKeyStyle.getSize("min_width", height));
        mKeys.add(key);
    }

    private KeyView actionKey(LuaValue entry, Key definition, KeyStyle style) {
        KeyView key = new KeyView(getContext(), definition, style) {
            @Override public void invalidateKey() {
                super.invalidateKey();
                updateIcon(this, entry, definition);
            }
        };
        updateIcon(key, entry, definition);
        return key;
    }

    private void updateIcon(KeyView key, LuaValue entry, Key definition) {
        LuaValue action = MenuKeyState.action(entry, Key.presetKeys);
        boolean configured = entry.istable() && (!entry.get("icon").optjstring("").isEmpty()
                || entry.get("icon_default").optboolean(false));
        if (!configured && !(action.istable() && !action.get("icon").optjstring("").isEmpty())
                && !MenuKeyState.isHandwriting(action)) return;
        MenuKeyState.Display display = MenuKeyState.resolve(entry, Key.presetKeys, definition.getLabel(),
                name -> Config.isKeyboardEffectToggle(name) ? Config.isKeyboardEffectEnabled(name)
                        : Rime.getRimeOption(name));
        key.setButtonIcon(display.icon, display.fallback, display.label);
    }

    @Override
    public void onClick(View v) {
        // 收起键盘（mHide）时顺手把建议条状态清掉，免得下次弹出还是旧内容
        dismissClipboardSuggestion();
        dismissDictHint();
        mTrime.requestHideSelf(0);
    }

    public void invalidateAllKeys() {
        for (KeyView key : mKeys) {
            key.invalidateKey();
        }
        // ★ 2026-10-28：重刷会把语音键的文字颜色打回样式默认（灰）。
        //   Rime option 一变（语音启动时 flushRimeComposition / setComposingText("") 就会触发）
        //   就会走到这里 ⇒ 表现为「点语音键变橙 → 闪一下灰 → 再变橙」。刷完把状态贴回去。
        setVoiceState(sVoiceState);
    }

    /**
     * 判断 toolbar 配置表项是否为「语音键」。覆盖四种 click 形态：
     * ①{@code click: VOICE_ASSIST} ②纯字符串表项 {@code - VOICE_ASSIST}
     * ③{@code click: {send: VOICE_ASSIST, popup:...}}（单击语音、长按弹菜单）
     * ④{@code long_click: VOICE_ASSIST}（main.lua 的 VOICE_ASSIST 预设写法）。
     * 任何一种没认出来都会让 setVoiceState() 找不到键 ⇒ 语音状态变色失效（工具栏一直灰）。
     */
    private static boolean isVoiceClick(LuaValue o) {
        if (o == null) return false;
        LuaValue click = o.get("click");
        if ("VOICE_ASSIST".equals(click.optjstring(""))) return true;
        if (click.istable()) {
            if ("VOICE_ASSIST".equals(click.get("send").optjstring(""))) return true;
            if ("VOICE_ASSIST".equals(click.get("action").optjstring(""))) return true;
        }
        return "VOICE_ASSIST".equals(o.get("long_click").optjstring(""));
    }

    /**
     * ★ 2026-11-02：从 toolbar.keys 的表项/字符串里取出「图标 id」。
     * 表项优先看 click 字段（可能是字符串，也可能是 {send=...} 表）；
     * 字符串表项直接就是 id 本身（如 "TB_speed" / "VOICE_ASSIST"）。
     * 取不到返回空串。
     */
    private static String toolbarKeyId(LuaValue o) {
        if (o == null) return "";
        // ★ 绝不能抛：调用方（buildToolbarRenderList / getToolbarIconIds）是顺序循环，
        //   这里抛一次就会把后面所有图标一起丢掉（真机实测「工具栏只剩前 4 个」的根因）。
        try {
            if (o.istable()) {
                LuaValue click = o.get("click");
                if (click.istable()) {
                    return click.get("send").optjstring("");
                }
                return click.optjstring("");
            } else if (o.isstring()) {
                return o.tojstring();
            }
        } catch (Throwable t) {
            Log.w("ToolbarView", "toolbarKeyId failed: " + t);
        }
        return "";
    }

    /**
     * ★ 2026-11-02：读取「当前主题」toolbar.keys 里实际存在的图标 id（按主题顺序，
     * 去掉固定常驻的 ⊞ 菜单），供设置页动态生成多选列表用。
     * 每个主题返回的是它自己的清单（Q40 有 TB_undo/TB_word…，小鹤有 TB_calc…）。
     */
    public static List<String> getToolbarIconIds() {
        List<String> ids = new ArrayList<>();
        try {
            LuaValue keys = ThemeManager.getStyle().getStyle("toolbar")
                    .get("keys").opttable(new LuaTable());
            int len = keys.length();
            for (int i = 1; i <= len; i++) {
                // ★ 逐项 try/catch：某一项解析失败只跳过它自己。
                //   原来整个循环共用一个 catch，第 N 项抛异常会**截断**清单
                //   （真机上只剩前 4 个 ⇒ 键盘工具栏也跟着只剩 4 个图标）。
                try {
                    String id = toolbarKeyId(keys.get(i));
                    if (id.isEmpty()) continue;
                    if ("TB_menu".equals(id)) continue;         // ⊞ 菜单固定常驻，不进开关列表
                    if (!ids.contains(id)) ids.add(id);
                } catch (Throwable t) {
                    Log.w("ToolbarView", "getToolbarIconIds item " + i + " failed: " + t);
                }
            }
        } catch (Throwable t) {
            Log.w("ToolbarView", "getToolbarIconIds failed: " + t);
        }
        return ids;
    }

    /**
     * ★ 2026-11-02：计算「当前主题」下应该显示、且按用户设置的顺序排列的图标 id 列表。
     * <p>
     * 逻辑：
     * ① 以 {@link KeyboardPrefs#toolbarIconOrder(String)} 存的用户顺序为主；
     * ② 只保留「主题里真实存在 且 用户勾选了显示」的 id；
     * ③ 主题里新增、但没出现在用户顺序里的图标（如换主题后多出来的），按主题原顺序补到末尾；
     * ④ 用户没存过顺序 ⇒ 直接返回主题原顺序（含全部已勾选图标）。
     * 该列表不含 ⊞ 菜单（固定最左，不参与排序）。
     */
    public static List<String> getToolbarVisibleOrderedIds() {
        List<String> themeIds = getToolbarIconIds();   // 主题顺序、可配置、不含 ⊞
        List<String> order = KeyboardPrefs.toolbarIconOrder(Config.getTheme());
        Set<String> enabled = KeyboardPrefs.toolbarIconsEnabled(Config.getTheme());
        if (enabled == null) enabled = new HashSet<>(themeIds);

        List<String> result = new ArrayList<>();
        Set<String> seen = new HashSet<>();
        for (String id : order) {
            if (themeIds.contains(id) && enabled.contains(id) && !seen.contains(id)) {
                result.add(id);
                seen.add(id);
            }
        }
        for (String id : themeIds) {
            if (enabled.contains(id) && !seen.contains(id)) {
                result.add(id);
                seen.add(id);
            }
        }
        return result;
    }

    /**
     * ★ 2026-11-02：把主题 toolbar.keys 的 Lua 表，按「用户设置的顺序」组装成最终渲染列表。
     * <ul>
     *   <li>⊞ 菜单（TB_menu）永远排最前（之后由 hoistFirstKey 提到最左常驻）；</li>
     *   <li>可配置图标按 {@link #getToolbarVisibleOrderedIds()} 的顺序；</li>
     *   <li>主题里其余「无 id / 未知形态」的键按主题原顺序追加在最后。</li>
     * </ul>
     * 收起键（mHide）不在此列表里，由 initView 另外固定在最右。
     */
    private List<LuaValue> buildToolbarRenderList(LuaValue keys) {
        List<String> visibleOrdered = getToolbarVisibleOrderedIds();
        LinkedHashMap<String, LuaValue> byId = new LinkedHashMap<>();
        LuaValue tbMenu = null;
        List<LuaValue> others = new ArrayList<>();
        int len = keys.length();
        for (int i = 1; i <= len; i++) {
            // ★ 逐项 try/catch：某项 id 解析失败就当「无 id」处理（原样追加），
            //   绝不让一个坏表项把整条工具栏截断（曾导致只剩前 4 个键）。
            String id;
            LuaValue o;
            try {
                o = keys.get(i);
                id = toolbarKeyId(o);
            } catch (Throwable t) {
                Log.w("ToolbarView", "buildToolbarRenderList item " + i + " failed: " + t);
                continue;
            }
            if (id.isEmpty()) {            // schema switch / 未知形态 → 不参与排序，原样追加
                others.add(o);
                continue;
            }
            if ("TB_menu".equals(id)) {    // ⊞ 固定最左，不参与排序
                tbMenu = o;
                continue;
            }
            byId.put(id, o);
        }
        List<LuaValue> result = new ArrayList<>();
        Set<String> added = new HashSet<>();
        if (tbMenu != null) result.add(tbMenu);
        for (String id : visibleOrdered) {
            LuaValue o = byId.get(id);
            if (o != null && added.add(id)) result.add(o);
        }
        // ★ 兜底：排序/启用清单万一残缺（例如 getToolbarIconIds 曾只返回 4 个），
        //   主题里其余「没被用户显式关掉」的图标补在末尾 —— 宁可顺序不完美，也不能少图标。
        Set<String> enabled = KeyboardPrefs.toolbarIconsEnabled(Config.getTheme());
        for (Map.Entry<String, LuaValue> e : byId.entrySet()) {
            if (added.contains(e.getKey())) continue;
            if (enabled != null && !enabled.contains(e.getKey())) continue;
            result.add(e.getValue());
            added.add(e.getKey());
        }
        result.addAll(others);
        return result;
    }

    /**
     * ★ 2026-10-12：语音输入状态指示。
     * 语音键变色 ⇒ 用户一眼能看到「正在听」还是「正在识别」。
     * 配色可用主题覆盖：toolbar.voice_color_listen / toolbar.voice_color_busy。
     *
     * @param state {@link TrimeService#VOICE_IDLE} / {@link TrimeService#VOICE_LISTENING} / {@link TrimeService#VOICE_BUSY}
     */
    public void setVoiceState(int state) {
        sVoiceState = state;   // ★ 2026-10-28：记住，供键重建/重刷后重新贴回（见 invalidateAllKeys）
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
        // ★ 2026-10-28：录音中/识别中要"常亮"，所以锁住键面颜色，别被按下/抬起的
        //   状态刷新刷回灰色（KeyView.applyStateAnimation 每次抬手都会改文字色）。
        //   空闲时解锁，恢复正常的按压反馈。
        mVoiceKey.setLockTextColor(state != TrimeService.VOICE_IDLE);
        Log.i("ToolbarView", "setVoiceState=" + state + " color=#" + Integer.toHexString(color)
                + " key=" + Integer.toHexString(System.identityHashCode(mVoiceKey)));
    }

    public void setSchema(String id) {
        removeAllViews();
        initView();
    }

    public KeyView getHide() {
        return mHide;
    }

    /**
     * ★ 2026-11-22：工具栏「真正的底色」所在的 Drawable。
     *
     * <p>工具栏的底色不是画在 ToolbarView 自己身上，而是画在内部的 {@code mRoot}
     * （横向 LinearLayout，带 elevation 与底边留白）上。录音波形要顶掉这一行的图标，
     * 但**必须保留这个底色** —— 早先直接 setVisibility(INVISIBLE) 露出的是候选栏的底，
     * 用户一眼就看出颜色变了。
     */
    public android.graphics.drawable.Drawable getContentBackground() {
        return mRoot == null ? null : mRoot.getBackground();
    }

    /**
     * ★ 2026-11-22：只隐藏工具栏里的**图标**，保留这一行的底色与阴影。
     *
     * <p>录音波形要顶掉图标；但整块 {@code setVisibility(INVISIBLE)} 会把 mRoot 上的
     * 底色一起藏掉，露出候选栏的底 ⇒ 用户看到的就是「换了个颜色」。
     * 这里逐个把 mRoot 的子 View 设成 INVISIBLE（记录原状态，退出时还原），
     * 底色照旧由 mRoot 画，观感与不录音时完全一致。
     */
    public void setContentHidden(boolean hidden) {
        if (mRoot == null) return;
        // ★ 2026-12-10：记录遮罩状态，applyClipState() 据此强制药丸隐藏，
        //   防止录音期间剪贴板变化把它从波形旁边弹出来。
        mContentHidden = hidden;
        if (hidden) {
            if (!mHiddenChildren.isEmpty()) return;
            for (int i = 0; i < mRoot.getChildCount(); i++) {
                View c = mRoot.getChildAt(i);
                mHiddenChildren.put(c, c.getVisibility());
                c.setVisibility(View.INVISIBLE);
            }
        } else {
            for (java.util.Map.Entry<View, Integer> e : mHiddenChildren.entrySet()) {
                e.getKey().setVisibility(e.getValue());
            }
            mHiddenChildren.clear();
            // ★ 2026-12-15：快照是隐藏那一刻的可见性，录音期间状态可能已经变了
            //   （例如剪贴板药丸 20s 超时到了、mClipShowing 已变 false、内容已清空）。
            //   直接回写旧快照会把药丸重新设回 VISIBLE 且不再超时 ⇒ 残留一个点不动的空药丸。
            //   恢复后按当前状态重新仲裁一次可见性。
            applyDictHintState();
        }
    }

    private final java.util.HashMap<View, Integer> mHiddenChildren = new java.util.HashMap<>();

    // ══════════════════════════════════════════════════════════════════════════
    // ★★ 2026-10-17 本地定制：打字速度（移植自中文1 trime_pro）
    //   中文1 是显示在「候选栏第一个候选的提示码」上；中文2 的候选栏只在组合中
    //   出现、且提示码被五笔占着 ⇒ 改成工具栏上的一个**可开关的独立键**：
    //   在样式 toolbar.keys 里写一行 "TB_speed" 就显示，删掉就完全不占位。
    //   （早先版本把数字挂在收起键 ▽ 上，零宽度成本但位置不好，已废弃。）
    // ══════════════════════════════════════════════════════════════════════════

    /**
     * 更新打字速度显示。0 表示数据还不够 ⇒ 键面显示占位符 {@value #SPEED_PLACEHOLDER}。
     * 主题里没写 "TB_speed" 时 {@link #mSpeedKey} 为 null，本方法什么都不做。
     *
     * @param speed 字/分钟，见 {@link TrimeService#getSpeed()}
     */
    public void setSpeed(int speed) {
        if (mSpeed == speed) return;
        mSpeed = speed;
        applySpeed();
    }

    public int getSpeed() {
        return mSpeed;
    }

    /** 把 {@link #mSpeed} 刷到速度键的键面上。 */
    private void applySpeed() {
        if (mSpeedKey == null) return;
        if (mSpeed > 0) {
            mSpeedKey.setText(String.valueOf(mSpeed));
            mSpeedKey.setContentDescription("打字速度 " + mSpeed + " 字/分");
        } else {
            mSpeedKey.setText(SPEED_PLACEHOLDER);
            mSpeedKey.setContentDescription("打字速度：样本还不够");
        }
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
