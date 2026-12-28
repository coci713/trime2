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
import com.osfans.trime.AiClient;
import com.osfans.trime.BuildConfig;
import com.osfans.trime.Config;
import com.osfans.trime.Key;
import com.osfans.trime.KeyEffects;
import com.osfans.trime.KeyboardPrefs;
import com.osfans.trime.TrimeService;
import com.osfans.trime.core.Rime;
import com.osfans.trime.core.DataManager;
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

public class ThemeManager {

    private static final int mCandidateHeight = 48;
    private static final int mKeyboardHeight = 240;

    private static Globals mGlobals;
    private static LuaTable mColor;
    private static Style mStyle;
    private static String mThemeName;
    private static String mLoadedThemeName;
    private static String mDefaultStyleName = "light";
    private static String mLoadedStyleName;
    private static Vibrator vibrator;
    private static SoundPool mSoundPool;
    private static InlineModeType mInlineModeType = null;
    private static AiClient mAiClient;
    private static AiClient mAsrClient;
    private static AiClient mHandwritingClient;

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
        Config.setTheme(name);
        loadTheme(name);
    }

    /** Reloading inherited settings must never turn them into explicit overrides. */
    public static void loadTheme(String name) {
        // ★ 2026-12-20 修复：换主题 ⇒ 键盘文件全换，旧的"键盘级总高"声明作废。
        //   原来只在 setTheme 里清，走对话框/菜单的 reloadTheme → loadTheme 路径不会清，
        //   旧主题登记的键盘高度会残留在新主题上（比如 Q40 的 kb26 200dp 带到别的主题）。
        clearKeyboardHeights();
        mStyle = null;
        mThemeName = name;
        mDefaultStyleName = "light";
        clearSound();
        try {
            mGlobals = loadThemeGlobals(name);
        } catch (Exception e) {
            sendMsg("主题加载失败，已回退默认主题：" + e);
            try { mGlobals = loadBundledTheme(); mLoadedThemeName = "default"; }
            catch (Exception fallbackError) {
                Log.e("theme", "无法加载默认主题", fallbackError);
                mGlobals = newThemeGlobals();
                mLoadedThemeName = "default";
            }
        }
        mDefaultStyleName = mGlobals.get("style").optjstring("light");
        String styleName = Config.getStyle(name, Config.getKeyboardState(), mDefaultStyleName);
        loadStyle(styleName);
        Key.presetKeys = getPresetKeys();
        loadAiClient();
        loadAsrClient();
        loadHandwritingClient();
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

    public static String getDefaultStyle(String theme) {
        return theme.equals(mThemeName) ? mDefaultStyleName : "light";
    }

    /** The style whose Lua table is currently active, after missing-file fallback. */
    public static String getLoadedStyleName() {
        return mLoadedStyleName;
    }

    /** The theme whose main.lua supplied the active root configuration. */
    public static String getLoadedThemeName() {
        return mLoadedThemeName;
    }

    private static Globals newThemeGlobals() {
        Globals globals = JsePlatform.standardGlobals();
        globals.finder = mResourceFinder;
        return globals;
    }

    private static Globals loadBundledTheme() throws Exception {
        Globals globals = newThemeGlobals();
        LuaValue chunk = globals.loadfilex("themes/default/main.lua");
        if (!chunk.isfunction()) throw new IllegalStateException("内置默认主题不可读取：" + chunk);
        chunk.call();
        mLoadedThemeName = "default";
        return globals;
    }

    private static Globals loadThemeGlobals(String name) throws Exception {
        File base = new File(Config.getThemeDir(name), "main.lua");
        if (!base.isFile()) {
            if (!"default".equals(name)) sendMsg("主题文件缺失，已回退默认主题：" + name);
            return loadBundledTheme();
        }
        Globals globals = newThemeGlobals();
        LuaValue chunk = globals.loadfilex(base.getAbsolutePath());
        if (!chunk.isfunction()) throw new IllegalStateException("主题 Lua 文件不可读取：" + chunk);
        chunk.call();
        try {
            LuaPatchManager.applyFileWithUpdate(globals, globals, base,
                    token -> notifyPatchUpdated(base,"主题",token));
        } catch (Exception patchError) {
            // Discard a partially applied patch and reload only the base theme.
            sendMsg("主题补丁已忽略：" + patchError);
            globals = newThemeGlobals();
            chunk = globals.loadfilex(base.getAbsolutePath());
            if (!chunk.isfunction()) throw new IllegalStateException("主题 Lua 文件不可读取：" + chunk);
            chunk.call();
        }
        mLoadedThemeName = name;
        return globals;
    }

    public static void setStyle(String name) {
        styleEpoch++;
        Config.setStyle(name);
        loadStyle(name);
    }

    public static void loadStyle(String name) {
        long tLua = System.currentTimeMillis();
        styleEpoch++;
        mStyle = null;
        mInlineModeType = null;
        clearSound();
        String requested = TextUtils.isEmpty(name) ? mDefaultStyleName : name;
        String[] candidates = {requested, mDefaultStyleName, "light"};
        for (int i = 0; i < candidates.length; i++) {
            String candidate = candidates[i];
            if (TextUtils.isEmpty(candidate)) continue;
            boolean duplicate = false;
            for (int j = 0; j < i; j++) if (candidate.equals(candidates[j])) duplicate = true;
            if (duplicate) continue;
            try {
                mColor = loadStyleTable(candidate);
                mLoadedStyleName = candidate;
                lastStyleLuaCost = System.currentTimeMillis() - tLua;
                applyStyleEffects();
                return;
            } catch (Exception e) {
                sendMsg("样式「" + candidate + "」加载失败：" + e.getMessage());
            }
        }
        mLoadedStyleName = "light";
        mColor = newStyleTable();
        Log.e("theme", "无法加载任何样式；使用空样式默认值");
    }

    private static LuaTable newStyleTable() {
        LuaTable color = new LuaTable(mGlobals);
        LuaTable meta = new LuaTable(mGlobals);
        meta.set("__index", mGlobals);
        color.setmetatable(meta);
        return color;
    }

    private static LuaTable loadStyleTable(String name) throws Exception {
        String theme = TextUtils.isEmpty(mLoadedThemeName) ? Config.getTheme() : mLoadedThemeName;
        File base = new File(Config.getThemeDir(theme), "styles/" + name + "/main.lua");
        boolean localFile = base.isFile();
        // A legacy theme may fall back to a bundled palette without defining style_base.
        // In that case use the bundled base as well, without changing the active theme.
        LuaValue styleTheme=mGlobals;
        if(!localFile && !mGlobals.get("style_base").istable()) {
            Globals bundled=newThemeGlobals();
            LuaValue themeChunk=bundled.loadfilex("themes/default/main.lua");
            if(!themeChunk.isfunction())throw new IllegalStateException("内置公共样式不可读取");
            themeChunk.call();styleTheme=bundled;
        }
        String path = localFile ? base.getAbsolutePath() : "themes/default/styles/" + name + "/main.lua";
        LuaTable color = newStyleTable();
        LuaValue chunk = mGlobals.loadfilex(path, color);
        if (!chunk.isfunction()) throw new IllegalStateException("样式 Lua 文件不可读取：" + chunk);
        chunk.call();
        StyleBase.apply(color, styleTheme);
        if (localFile) {
            try {
                LuaPatchManager.applyFileWithUpdate(mGlobals, color, base,
                        token -> notifyPatchUpdated(base,"样式",token));
            } catch (Exception patchError) {
                // Style patches execute arbitrary Lua edits. Re-evaluate the
                // base into a clean table so a failed patch cannot leak its
                // earlier assignments into the active appearance.
                sendMsg("样式补丁已忽略：" + patchError);
                color = newStyleTable();
                chunk = mGlobals.loadfilex(base.getAbsolutePath(), color);
                if (!chunk.isfunction()) throw new IllegalStateException("样式 Lua 文件不可读取：" + chunk);
                chunk.call();
                StyleBase.apply(color, styleTheme);
            }
        }
        StyleBase.fillMissing(color, styleTheme);
        return color;
    }

    private static void notifyPatchUpdated(File base,String kind,String token){
        if(TrimeService.getInstance()==null)return;
        com.osfans.trime.editor.LuaPatchNotices.notifyOnce(base,token,
                () -> sendMsg(LuaPatchManager.updateMessage(kind)));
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
        if (isCandidateHidden())
            return getStyle().getSize("height", mCandidateHeight + mKeyboardHeight) - getStyle().getStyle("keyboard").getSize("height", mKeyboardHeight) - getStyle().getStyle("candidate").getSize("height", mCandidateHeight) + getKeyboardHeight();
        return getStyle().getSize("height", mCandidateHeight + mKeyboardHeight) - getStyle().getStyle("keyboard").getSize("height", mKeyboardHeight) - getStyle().getStyle("candidate").getSize("height", mCandidateHeight) + getKeyboardHeight() + getCandidateHeight();
    }

    public static int getContentHeight() {
        if (isCandidateHidden())
            return getKeyboardHeight();
        return getCandidateHeight() + getKeyboardHeight();
    }

    public static int getRawContentHeight() {
        if (isCandidateHidden())
            return getStyle().getStyle("keyboard").getSize("height", mKeyboardHeight);
        return getStyle().getStyle("keyboard").getSize("height", mKeyboardHeight) + getStyle().getStyle("candidate").getSize("height", mCandidateHeight);
    }

    public static boolean isCandidateHidden() {
        return !Config.isStyleStateEnabled(getStyle().getStyle("candidate").getBoolean("show", true),
                Rime.getRimeOption("_hide_candidate"));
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

    public static int dp2px(float f) {
        TrimeService service = TrimeService.getInstance();
        DisplayMetrics metrics = service == null ? LuaApplication.getInstance().getResources().getDisplayMetrics()
                : service.getResources().getDisplayMetrics();
        return (int) (TypedValue.applyDimension(
                TypedValue.COMPLEX_UNIT_SP, f, metrics));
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
        String theme = Config.getTheme();
        return KeyboardResolver.resolve(new File(Config.getThemeDir(theme)), id, Config.getKeyboardState(),
                Config.getKeyboardPreference(theme, id, Config.getKeyboardState()),
                mGlobals == null ? LuaValue.NIL : mGlobals.get("get_keyboard"), getKeyboardAlphabet(id)).id;
    }

    public static String getKeyboardAlphabet(String schema) {
        TrimeService service = TrimeService.getInstance();
        synchronized (Rime.class) {
            boolean ready = service != null && service.getRime() != null && service.getRime().isReady();
            return KeyboardResolver.alphabet(schema, new File(Config.getUserDataDir()), DataManager.getSharedDataDir(), ready);
        }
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

    private static void loadHandwritingClient() {
        mHandwritingClient = null;
        LuaValue config = mGlobals.get("ahw_config");
        if (!config.istable()) return;
        LuaValue baseUrl = config.get("base_url"), model = config.get("model"), key = config.get("key");
        if (!baseUrl.isstring() || baseUrl.length() == 0 || !model.isstring() || model.length() == 0
                || !key.isstring() || key.length() == 0) return;
        mHandwritingClient = new AiClient(baseUrl.tojstring(), key.tojstring());
        mHandwritingClient.setModel(model.tojstring());
        LuaValue prompt = config.get("prompt"), system = config.get("system_prompt"), extra = config.get("extra_params");
        if (prompt.isstring() && prompt.length() > 0) mHandwritingClient.setPrompt(prompt.tojstring());
        if (system.isstring() && system.length() > 0) mHandwritingClient.setSystemPrompt(system.tojstring());
        if (extra.isstring()) mHandwritingClient.setExtraParams(extra.tojstring());
        else if (extra.istable()) mHandwritingClient.setExtraParams(org.luaj.android.json.encode(extra));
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

    /** Dedicated multimodal client for handwriting; never falls back to the chat client. */
    public static AiClient getHandwritingClient() {
        return mHandwritingClient;
    }
}
