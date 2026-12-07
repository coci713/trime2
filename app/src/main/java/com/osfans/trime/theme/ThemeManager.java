/*
 * SPDX-FileCopyrightText: 2015 - 2026 Rime community
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package com.osfans.trime.theme;

import static android.content.res.Configuration.UI_MODE_NIGHT_MASK;
import static android.content.res.Configuration.UI_MODE_NIGHT_YES;

import android.content.Context;
import android.content.res.Resources;
import android.media.AudioAttributes;
import android.media.SoundPool;
import android.os.Build;
import android.os.VibrationEffect;
import android.os.Vibrator;
import android.os.VibratorManager;
import android.text.TextUtils;
import android.util.DisplayMetrics;
import android.util.Log;
import android.util.TypedValue;

import com.androlua.LuaApplication;
import com.androlua.LuaUtil;
import com.osfans.trime.AiClient;
import com.osfans.trime.BuildConfig;
import com.osfans.trime.Config;
import com.osfans.trime.Key;
import com.osfans.trime.KeyEffects;
import com.osfans.trime.KeyboardPrefs;
import com.osfans.trime.TrimeService;
import com.osfans.trime.core.Rime;
import com.osfans.trime.core.RimeSchema;
import com.osfans.trime.enums.InlineModeType;
import com.osfans.trime.editor.LuaPatchManager;
import com.osfans.trime.util.Function;

import org.luaj.Globals;
import org.luaj.LuaTable;
import org.luaj.LuaValue;
import org.luaj.lib.ResourceFinder;
import org.luaj.lib.jse.JsePlatform;

import java.io.File;
import java.io.FileInputStream;
import java.io.InputStream;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

public class ThemeManager {

    private static final int mCandidateHeight = 48;
    private static final int mKeyboardHeight = 240;

    private static Globals mGlobals;
    private static LuaTable mColor;
    private static Style mStyle;
    private static Vibrator vibrator;
    private static SoundPool mSoundPool;
    private static InlineModeType mInlineModeType = null;
    private static AiClient mAiClient;
    private static AiClient mAsrClient;

    public static ResourceFinder getFinder() {
        return mResourceFinder;
    }

    public static Globals getGlobals() {
        return mGlobals;
    }

    public static void vibrate(VibrationEffect ve) {
        if (vibrator == null) {
            Context context = LuaApplication.getInstance();
            if (context != null) {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                    VibratorManager vibratorManager = (VibratorManager) context.getSystemService(Context.VIBRATOR_MANAGER_SERVICE);
                    vibrator = vibratorManager.getDefaultVibrator();
                } else {
                    vibrator = (Vibrator) context.getSystemService(Context.VIBRATOR_SERVICE);
                }
            }
        }
        if (vibrator != null) {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                vibrator.vibrate(ve);
            }
        }
    }

    private final static ResourceFinder mResourceFinder = new ResourceFinder() {
        @Override
        public InputStream findResource(String name) {
            if (TextUtils.isEmpty(name)) {
                try {
                    return LuaApplication.getInstance().getAssets().open("themes/default/main.lua");
                } catch (Exception ioe) {
                    ioe.printStackTrace();
                }
                return null;
            }
            try {
                if (name.startsWith("themes/default/"))
                    return LuaApplication.getInstance().getAssets().open(name);
            } catch (Exception ioe) {
                ioe.printStackTrace();
            }
            try {
                if (new File(name).exists())
                    return new FileInputStream(name);
            } catch (Exception e) {
                e.printStackTrace();
            }
            try {
                File f = new File(Config.getThemeDir(), Config.getTheme() + "/" + name);
                if (f.exists())
                    return new FileInputStream(f);
            } catch (Exception e) {
                e.printStackTrace();
            }
            if (!name.endsWith(".lua"))
                return null;
            /*try {
                return LuaApplication.getInstance().getAssets().open("themes/default/"+name);
            } catch (Exception ioe) {
                ioe.printStackTrace();
            }*/
            return null;
        }

        @Override
        public String findFile(String filename) {
            if (TextUtils.isEmpty(filename))
                return null;
            if (filename.startsWith("/"))
                return filename;
            return new File(Config.getThemeDir(), filename).getAbsolutePath();
        }
    };

    public static void setTheme(String name) {
        styleEpoch++;   // ★ 2026-12-06：配色已变信号（浮层轮询比对用）。setTheme 内部会再调 setStyle，双保险。
        mStyle = null;
        clearSound();
        clearKeyboardHeights();   // ★ 换主题 ⇒ 键盘文件全换，旧的"键盘级总高"声明作废
        Config.setTheme(name);
        mGlobals = JsePlatform.standardGlobals();
        mGlobals.finder = mResourceFinder;
        try {
            File base = new File(Config.getThemeDir(name), "main.lua");
            if (!base.isFile()) base = new File("main.lua");
            LuaValue func = mGlobals.loadfilex(base.isFile() ? base.getAbsolutePath() : "main.lua");
            if (func.isfunction()) {
                func.call();
                try { LuaPatchManager.applyFile(mGlobals, mGlobals, base); }
                catch (Exception e) { sendMsg("主题补丁: " + e); }
            } else {
                sendMsg("setTheme " + func.tojstring());
                func = mGlobals.loadfilex("themes/default/main.lua");
                if (func.isfunction())
                    func.call();
            }
        } catch (Exception e) {
            sendMsg("setTheme " + e.toString());
        }
        String styleName = Function.loadString(LuaApplication.getInstance(), Config.getStyleKey(name), mGlobals.get("style").optjstring("light"));
        setStyle(styleName);
        Key.presetKeys = getPresetKeys();
        loadAiClient();
        loadAsrClient();
        //Style candidate = getStyle().getStyle("candidate");
        //Rime.setRimeOption("_hide_candidate",!candidate.get("show").optboolean(true));
        //Style comment = getStyle().getStyle("candidate").getStyle("comment");
        //Rime.setRimeOption("_hide_comment",!comment.get("show").optboolean(true));
    }

    public static void sendMsg(String s) {
        TrimeService trime = TrimeService.getInstance();
        if (trime != null)
            trime.sendMsg(s);
    }

    /** 上一次 {@link #setStyle(String)} 里「执行样式 lua」单独花掉的毫秒数（诊断用）。 */
    public static long lastStyleLuaCost = 0;

    /** ★ 2026-12-06：配色版本号。setTheme/setStyle 各递增一次，供 DefOverlay 轮询比对以检测配色已变。 */
    public static volatile long styleEpoch = 0;

    public static void setStyle(String name) {
        long tLua = System.currentTimeMillis();
        styleEpoch++;
        mStyle = null;
        mInlineModeType = null;
        clearSound();
        Config.setStyle(name);
        mColor = new LuaTable(mGlobals);
        LuaTable mt = new LuaTable(mGlobals);
        mt.set("__index", mGlobals);
        mColor.setmetatable(mt);
        String path = "styles/" + name + "/main.lua";
        try {
            File base = new File(Config.getStyleDir(name), "main.lua");
            if (!base.isFile()) base = new File(path);
            LuaValue func = mGlobals.loadfilex(base.isFile() ? base.getAbsolutePath() : path, mColor);
            if (func.isfunction()) {
                func.call();
                try { LuaPatchManager.applyFile(mGlobals, mColor, base); }
                catch (LuaPatchManager.BaseChangedException e) {
                    // applyFile 内部已自动重绑指纹，正常不会再抛；此处仅防御遗留调用路径。
                    Log.w("theme", "配色补丁已失效(样式文件已更新)，跳过应用: " + base);
                } catch (Exception e) {
                    sendMsg("配色补丁: " + e);
                }
                lastStyleLuaCost = System.currentTimeMillis() - tLua;
                applyStyleEffects();
                return;
            } else {
                sendMsg("setStyle " + func.tojstring());
            }
        } catch (Exception e) {
            sendMsg("setStyle " + e);
        }
        try {
            LuaValue func = mGlobals.loadfilex("themes/default/styles/light/main.lua", mColor);
            if (func.isfunction()) {
                func.call();
            }
        } catch (Exception e) {
            Log.e("theme", "setStyle: " + e);
        }
        lastStyleLuaCost = System.currentTimeMillis() - tLua;
        applyStyleEffects();
    }

    /**
     * ★ 2026-12-05：把主题/样式声明的 {@code effects} 在**加载完成时**就应用。
     *
     * <p>以前只有「用户在设置里主动点选主题/配色」才调 {@link KeyEffects#applyFromCurrentStyle}，
     * 于是定时换主题、冷启动都不生效。放到这里之后，主题 {@code main.lua} 里写
     * {@code effects = { glow = true }} 就等于「这个主题自带炫光」，定时切过去自然跟随。
     *
     * <p>唯一例外：定时时段显式选了炫光开关（{@link ThemeSchedule#hasExplicitGlow()}）时，
     * 只应用动效、不碰炫光，保证「时段显式设置 &gt; 主题声明」。
     */
    private static void applyStyleEffects() {
        try {
            boolean allowGlow = !ThemeSchedule.hasExplicitGlow();
            KeyEffects.applyFromCurrentStyle(LuaApplication.getInstance(), allowGlow);
        } catch (Throwable t) {
            Log.w("theme", "applyStyleEffects: " + t);
        }
    }

    public static Style getStyle() {
        if (mStyle == null)
            mStyle = new Style(mColor);
        return mStyle;
    }

    public static int getHeight() {
        if (Rime.getRimeOption("_hide_candidate"))
            return getStyle().getSize("height", mCandidateHeight + mKeyboardHeight) - getStyle().getStyle("keyboard").getSize("height", mKeyboardHeight) - getStyle().getStyle("candidate").getSize("height", mCandidateHeight) + getKeyboardHeight();
        return getStyle().getSize("height", mCandidateHeight + mKeyboardHeight) - getStyle().getStyle("keyboard").getSize("height", mKeyboardHeight) - getStyle().getStyle("candidate").getSize("height", mCandidateHeight) + getKeyboardHeight() + getCandidateHeight();
    }

    public static int getContentHeight() {
        if (Rime.getRimeOption("_hide_candidate"))
            return getKeyboardHeight();
        return getCandidateHeight() + getKeyboardHeight();
    }

    public static int getRawContentHeight() {
        if (Rime.getRimeOption("_hide_candidate"))
            return getStyle().getStyle("keyboard").getSize("height", mKeyboardHeight);
        return getStyle().getStyle("keyboard").getSize("height", mKeyboardHeight) + getStyle().getStyle("candidate").getSize("height", mCandidateHeight);
    }

    public static int getCandidateHeight() {
        return (int) (getStyle().getStyle("candidate").getSize("height", mCandidateHeight) * Math.min(1, Config.getKeyboardHeightScale()));
    }

    // ═══════════════════════════════════════════════════════════════
    // ★★ 2026-10-22：**键盘级总高**（keyboards/*.lua 自己声明）
    //
    //   问题：键盘总高一直只由样式的 keyboard.height 决定（Q40 / 小鹤都是 250dp），
    //        对 5 行的 40 键键盘正好，但 26 键只有 4 行 —— 按 250dp 铺会把每行
    //        拉到 62.5dp，比 40 键的行（50dp）还高，整块键盘白白多占一截屏幕。
    //
    //   做法：键盘 lua 在自己的文件里声明一次（单位 dp）：
    //       luajava.bindClass("com.osfans.trime.theme.ThemeManager")
    //               .setKeyboardHeightDp("kb26", 200)
    //     · 用**自己的键盘 id** 显式登记，不依赖"当前激活的是谁" —— 这样设置页的
    //       KeyboardDialog 为了读 name 而临时执行这个 lua 时也不会误改别的键盘。
    //     · 高度按 id 存在 map 里：切到 number/editor 这些没声明的键盘时自动回到
    //       样式值，互不干扰；重复进入时（mViewCache 命中、lua 不再执行）也还在。
    //     · 用户改「键盘高度」时（Config.getKeyboardHeightScale）同样缩放，口径一致。
    // ═══════════════════════════════════════════════════════════════
    private static final java.util.HashMap<String, Integer> mKbHeightPx = new java.util.HashMap<>();
    private static String mActiveKbId = "";

    /** 当前正在使用的键盘 id（InputView.setKeyboard 里设），getKeyboardHeight 据此查覆盖值。 */
    public static void setActiveKeyboard(String id) {
        mActiveKbId = id == null ? "" : id;
    }

    /**
     * 登记某个键盘自己声明的总高。
     *
     * @param id 键盘 id（= keyboards/ 下的文件名，不含 .lua）
     * @param dp 总高（dp）；&lt;= 0 表示撤销声明，回到样式值
     */
    public static void setKeyboardHeightDp(String id, double dp) {
        if (id == null || id.isEmpty()) return;
        if (dp <= 0) {
            mKbHeightPx.remove(id);
            return;
        }
        float density = LuaApplication.getInstance().getResources().getDisplayMetrics().density;
        mKbHeightPx.put(id, (int) (dp * density));
        Log.w("theme", "setKeyboardHeightDp: " + id + " = " + (int) (dp * density) + "px");
    }

    /** 主题切换后键盘文件全换了，旧的声明要清掉。 */
    public static void clearKeyboardHeights() {
        mKbHeightPx.clear();
        mActiveKbId = "";
    }

    /** 当前键盘声明的总高（px，已含用户高度缩放）；0 = 没声明。 */
    public static int getDeclaredKeyboardHeight() {
        Integer px = mKbHeightPx.get(mActiveKbId);
        if (px == null || px <= 0) return 0;
        return (int) (px * Config.getKeyboardHeightScale());
    }

    public static int getKeyboardHeight() {
        int declared = getDeclaredKeyboardHeight();
        if (declared > 0) return declared;
        return (int) (getStyle().getStyle("keyboard").getSize("height", mKeyboardHeight) * Config.getKeyboardHeightScale());
    }

    public static InlineModeType getInlinePreedit() {
        if (mInlineModeType != null)
            return mInlineModeType;
        switch (mStyle.getStyle("preedit").getString("inline", "none")) {
            case "preview":
            case "true":
                mInlineModeType = InlineModeType.INLINE_PREVIEW;
                break;
            case "preedit":
            case "composition":
                mInlineModeType = InlineModeType.INLINE_COMPOSITION;
                break;
            case "input":
                mInlineModeType = InlineModeType.INLINE_INPUT;
                break;
            default:
                mInlineModeType = InlineModeType.INLINE_NONE;
                break;
        }
        return mInlineModeType;
    }

    private static final DisplayMetrics mDisplayMetrics = Resources.getSystem().getDisplayMetrics();

    public static int dp2px(float f) {
        return (int) (TypedValue.applyDimension(
                TypedValue.COMPLEX_UNIT_SP, f, mDisplayMetrics));
    }


    public static LuaValue getPresetKeys() {
        LuaTable keys = mGlobals.get("preset_keys").opttable(new LuaTable());
        LuaTable env = new LuaTable();
        try {
            env.setmetamethod("__index", mGlobals);
            LuaValue func = mGlobals.loadfilex("themes/default/main.lua", env);
            if (func.isfunction())
                func.call();
        } catch (Exception e) {
            e.printStackTrace();
            return keys;
        }
        if (env.rawget("preset_keys").istable())
            keys.setmetamethod("__index", env.get("preset_keys").opttable(new LuaTable()));
        return keys;
    }

    public static String getActionLabel(String key, String def) {
        LuaValue action = mGlobals.get("action_labels");
        if (!action.istable())
            return def;
        return action.get(key).optjstring(def);
    }

    public static int getDialogTheme() {
        if ((LuaApplication.getInstance().getResources().getConfiguration().uiMode & UI_MODE_NIGHT_MASK) == UI_MODE_NIGHT_YES) {
            return android.R.style.Theme_DeviceDefault_Dialog_Alert;
        } else {
            return android.R.style.Theme_DeviceDefault_Light_Dialog_Alert;
        }
    }

    public static String getKeyboard(String id) {
        String k = Config.getKeyboard();
        Log.w("theme", "getKeyboard:Config " + id + ";" + k);
        if (!TextUtils.isEmpty(k))
            return k;
        LuaValue fun = mGlobals.get("get_keyboard");
        if (fun.isfunction()) {
            try {
                String alphabet = "abcdefghijklmnopqrstuvwxyz";
                try {
                    RimeSchema schema = new RimeSchema(id);
                    alphabet = schema.getAlphabet();
                } catch (Exception e) {
                    File f = new File(Config.getUserDataDir(), id + ".schema.yaml");
                    if (f.exists()) {
                        String input = new String(LuaUtil.readAll(f.getAbsolutePath()));
                        String regex = "alphabet:\\s*(.*)";
                        Pattern pattern = Pattern.compile(regex);
                        Matcher matcher = pattern.matcher(input);
                        if (matcher.find()) {
                            // matcher.group(1) 提取第一个括号内的内容
                            String result = matcher.group(1);
                            if (!TextUtils.isEmpty(result)) {
                                alphabet = result;
                                Log.w("theme", "getKeyboard:alphabet " + alphabet);
                            }
                        }
                    }

                }
                LuaValue ret = fun.call(LuaValue.valueOf(id), LuaValue.valueOf(alphabet));
                Log.w("theme", "getKeyboard:ret " + ret);
                if (ret.isstring())
                    id = ret.tojstring();
            } catch (Exception e) {
                if (BuildConfig.DEBUG)
                    e.printStackTrace();
            }
        }
        return id;
    }

    private static int mDefaultSoundId = 0;
    private static boolean mPendingDefaultPlay = false;
    /** 内置按键音连续加载失败次数，超限后不再重试（避免每次按键都白跑一次 load）。 */
    private static int mDefaultSoundFail = 0;
    private static final int DEFAULT_SOUND_MAX_FAIL = 3;

    private static void ensureSoundPool() {
        if (mSoundPool != null) return;
        // ★ 2026-11-09：键盘音用 SONIFICATION（系统音效流），不是 MEDIA。
        //   走 MEDIA 时音量受「媒体音量」控制 —— 很多人媒体音量常驻 0（只在戴耳机时调），
        //   于是键盘音听起来还是「没声」；SONIFICATION 走系统音效音量，且不会被听歌音量带偏。
        AudioAttributes attributes = new AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_ASSISTANCE_SONIFICATION)
                .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                .build();
        mSoundPool = new SoundPool.Builder()
                .setMaxStreams(5) // 允许同时播放 5 个声音（防止连打时截断）
                .setAudioAttributes(attributes)
                .build();
        mSoundPool.setOnLoadCompleteListener(new SoundPool.OnLoadCompleteListener() {
            @Override
            public void onLoadComplete(SoundPool soundPool, int sampleId, int status) {
                if (status != 0) {
                    Log.e("SoundHelper", "加载失败！ID: " + sampleId + " 状态码: " + status);
                }
                if (sampleId != mDefaultSoundId) return;
                if (status == 0) {
                    mDefaultSoundFail = 0;
                    // ★ 2026-11-09：内置默认按键音首次加载是异步的 —— 把触发它的那次按键补播上，
                    //   否则开机后第一声会无声。
                    if (mPendingDefaultPlay) {
                        mPendingDefaultPlay = false;
                        play(mDefaultSoundId);
                    }
                } else {
                    // 加载失败：复位 id 让下次按键重试；连续失败超限则彻底放弃（退回静音）。
                    mPendingDefaultPlay = false;
                    mDefaultSoundId = 0;
                    if (++mDefaultSoundFail >= DEFAULT_SOUND_MAX_FAIL) {
                        Log.e("SoundHelper", "内置按键音加载连续失败 " + mDefaultSoundFail + " 次，已放弃");
                    }
                }
            }
        });
    }

    /**
     * ★ 2026-11-09：主题没配 sound_effect 时的内置默认按键音。
     * 走 SoundPool 播放，完全不依赖系统「触摸音效」开关（国产 ROM 默认关，
     * 旧回落逻辑 View.playSoundEffect(CLICK) 因此静音）。
     */
    public static void playDefault(android.content.Context context) {
        if (mDefaultSoundFail >= DEFAULT_SOUND_MAX_FAIL) return;   // 已确认不可用，别再空转
        ensureSoundPool();
        if (mSoundPool == null) return;
        if (mDefaultSoundId <= 0) {
            try {
                mDefaultSoundId = mSoundPool.load(context, com.osfans.trime.R.raw.key_click, 1);
                mPendingDefaultPlay = true;
            } catch (Throwable t) {
                Log.e("SoundHelper", "内置按键音加载失败", t);
                mDefaultSoundId = 0;
                mDefaultSoundFail = DEFAULT_SOUND_MAX_FAIL;
            }
            return;
        }
        play(mDefaultSoundId);
    }

    public static int loadSound(String soundPath) {
        Log.w("theme", "loadSound: " + soundPath);
        ensureSoundPool();
        // 检查文件是否存在
        java.io.File file = new java.io.File(soundPath);
        if (!file.exists()) {
            Log.e("SoundHelper", "文件根本不存在: " + soundPath);
            return -1;
        }
        return mSoundPool.load(soundPath, 1);
    }

    public static void play(int soundId) {
        if (mSoundPool != null && soundId > 0) {
            // ★ 2026-10-15：sound_volume（-1=跟随系统，0~100 覆盖）
            float vol = 1.0f;
            int v = KeyboardPrefs.soundVolume();
            if (v >= 0) vol = Math.max(0f, Math.min(1f, v / 100f));
            // 参数依次为：左声道、右声道、优先级、循环、速率
            mSoundPool.play(soundId, vol, vol, 1, 0, 1.0f);
        }
    }

    public static void clearSound() {
        if (mSoundPool != null) {
            mSoundPool.release();
            mSoundPool = null;
        }
        mDefaultSoundId = 0;
        mPendingDefaultPlay = false;
        mDefaultSoundFail = 0;      // 换主题/重载后给内置音一次重新加载的机会
    }

    public static Object callFunction(String s, Object... args) {
        if (mGlobals == null)
            return null;
        LuaValue f = mGlobals.get(s);
        if (f.isfunction()) {
            return f.jcall(args);
        }
        return null;
    }


    /** 当前生效的 AI 配置签名：设置页改过就重建客户端，不必重新部署/切主题。 */
    private static String mAiSignature = null;

    /** 读设置页里的 5 项（键盘设置 → AI 接口）。 */
    private static String[] readAiPrefs() {
        Context ctx = LuaApplication.getInstance();
        return new String[]{
                Function.loadString(ctx, "ai_base_url", ""),
                Function.loadString(ctx, "ai_model", ""),
                Function.loadString(ctx, "ai_key", ""),
                Function.loadString(ctx, "ai_system_prompt", ""),
                Function.loadString(ctx, "ai_extra_params", ""),
        };
    }

    /** 签名 = 设置页 5 项 + 主题 ai_config 的关键三项（任何一处变了都要重建）。 */
    private static String buildAiSignature(String[] p) {
        StringBuilder sb = new StringBuilder();
        for (String s : p) sb.append(s == null ? "" : s).append('\u0001');
        if (mGlobals != null) {
            LuaValue c = mGlobals.get("ai_config");
            if (c.istable()) {
                sb.append(c.get("base_url").optjstring("")).append('\u0001');
                sb.append(c.get("model").optjstring("")).append('\u0001');
                sb.append(c.get("key").optjstring("")).append('\u0001');
            }
        }
        return sb.toString();
    }

    /**
     * 读取 AI 配置并构建客户端。
     * ★ 2026-10-21：改成「**设置页优先，主题 ai_config 兜底**」——
     *   设置项由程序直接读（键盘设置 → AI 接口），与主题解耦，换主题不用重填；
     *   base_url/model/key 三项没填全时，才回落到上游的主题 ai_config 写法。
     *   两者都没配 ⇒ mAiClient = null ⇒ Function 的 gpt 命令继续走内置 vivo 小V（流式）。
     */
    private static void loadAiClient() {
        mAiClient = null;
        String[] p = readAiPrefs();
        mAiSignature = buildAiSignature(p);
        String baseUrl = p[0], model = p[1], key = p[2], systemPrompt = p[3], extraParams = p[4];
        if (TextUtils.isEmpty(baseUrl) || TextUtils.isEmpty(model) || TextUtils.isEmpty(key)) {
            // 设置没填全 → 回落主题 ai_config（上游方式）
            baseUrl = "";
            model = "";
            key = "";
            systemPrompt = "";
            extraParams = "";
            LuaValue aiConfig = mGlobals == null ? LuaValue.NIL : mGlobals.get("ai_config");
            if (aiConfig.istable()) {
                baseUrl = aiConfig.get("base_url").optjstring("");
                model = aiConfig.get("model").optjstring("");
                key = aiConfig.get("key").optjstring("");
                systemPrompt = aiConfig.get("system_prompt").optjstring("");
                LuaValue extra = aiConfig.get("extra_params");
                if (extra.isstring()) {
                    extraParams = extra.tojstring();
                } else if (extra.istable()) {
                    extraParams = org.luaj.android.json.encode(extra);
                }
            }
        }
        if (TextUtils.isEmpty(baseUrl) || TextUtils.isEmpty(model) || TextUtils.isEmpty(key))
            return;
        mAiClient = new AiClient(baseUrl.trim(), key.trim());
        mAiClient.setModel(model.trim());
        if (!TextUtils.isEmpty(systemPrompt)) mAiClient.setSystemPrompt(systemPrompt);
        if (!TextUtils.isEmpty(extraParams)) mAiClient.setExtraParams(extraParams);
    }

    private static void loadAsrClient() {
        mAsrClient = null;
        LuaValue aiConfig = mGlobals.get("asr_config");
        if (aiConfig.istable()) {
            LuaValue base_url = aiConfig.get("base_url");
            if (!base_url.isstring() || base_url.length() == 0)
                return;
            LuaValue model = aiConfig.get("model");
            if (!model.isstring() || model.length() == 0)
                return;
            LuaValue key = aiConfig.get("key");
            if (!key.isstring() || key.length() == 0)
                return;
            LuaValue mSystemPrompt = aiConfig.get("system_prompt");
            LuaValue mPrompt = aiConfig.get("prompt");
            LuaValue mExtraParams = aiConfig.get("extra_params");

            mAsrClient = new AiClient(base_url.tojstring(), key.tojstring());
            mAsrClient.setModel(model.tojstring());
            if (mPrompt.isstring() && mPrompt.length() > 0) {
                mAsrClient.setPrompt(mPrompt.tojstring());
            }
            if (mSystemPrompt.isstring() && mSystemPrompt.length() > 0) {
                mAsrClient.setSystemPrompt(mSystemPrompt.tojstring());
            }
            if (mExtraParams.isstring()) {
                mAsrClient.setExtraParams(mExtraParams.tojstring());
            } else if (mExtraParams.istable()) {
                mAsrClient.setExtraParams(org.luaj.android.json.encode(mExtraParams));
            }
        }
    }

    public static AiClient getAiClient() {
        // 设置页改完立刻生效：签名变了就重建（setTheme 只在切主题/部署时跑，指望不上）
        if (!buildAiSignature(readAiPrefs()).equals(mAiSignature)) {
            loadAiClient();
        }
        return mAiClient;
    }

    public static AiClient getAsrClient() {
        return mAsrClient;
    }
}
