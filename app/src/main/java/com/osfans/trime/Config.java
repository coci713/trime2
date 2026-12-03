/*
 * SPDX-FileCopyrightText: 2015 - 2025 Rime community
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package com.osfans.trime;

import static android.content.res.Configuration.ORIENTATION_LANDSCAPE;
import static android.content.res.Configuration.UI_MODE_NIGHT_MASK;
import static android.content.res.Configuration.UI_MODE_NIGHT_YES;

import android.os.Build;
import android.os.Environment;
import android.util.Log;
import android.view.Gravity;

import com.androlua.LuaApplication;
import com.osfans.trime.core.Rime;
import com.osfans.trime.theme.ThemeManager;
import com.osfans.trime.util.Function;

import java.io.File;
import java.io.FilenameFilter;

public class Config {

    private static String mGroup = null;
    private static String mTheme = null;
    private static String mStyle = null;
    private static String mKeyboard;


    public static boolean isSpeakKeyLabel() {
        return false;
    }


    public static String getDataDir() {
        File dir = new File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOCUMENTS), "rime");
        if (!dir.exists()) {
            dir.mkdirs();
        }
        return dir.getAbsolutePath();
    }

    public static String getGroup() {
        if (mGroup == null)
            mGroup = Function.loadString(LuaApplication.getInstance(), "select_schema_group", "default");
        return mGroup;
    }

    public static String getUserDataDir() {
        File dir = new File(getDataDir(), "schemas/" + getGroup());
        if (!dir.exists()) {
            dir.mkdirs();
        }
        return dir.getAbsolutePath();
    }

    public static String getScriptsDir() {
        File dir = new File(getDataDir(), "scripts");
        if (!dir.exists()) {
            dir.mkdirs();
        }
        return dir.getAbsolutePath();
    }

    public static String getScriptsPath(String name) {
        File f = new File(getThemeDir(getTheme()), "scripts/" + name);
        if (f.exists())
            return f.getAbsolutePath();
        return new File(getScriptsDir(), name).getAbsolutePath();
    }

    /**
     * 方案组列表 = {@code <数据目录>/schemas/} 下的子目录名。
     *
     * <p>★ 2026-10-26：原来直接 {@code dir.list()}，会把误放进来的普通文件也当成方案组
     * 列进对话框（用户点进去只会得到一个不存在的目录）。现在只收目录，并跳过隐藏项。
     */
    public static String[] getGroups() {
        File dir = new File(getDataDir(), "schemas");
        File[] list = dir.listFiles(new FilenameFilter() {
            @Override
            public boolean accept(File d, String name) {
                return !name.startsWith(".") && new File(d, name).isDirectory();
            }
        });
        if (list == null)
            return new String[0];
        String[] names = new String[list.length];
        for (int i = 0; i < list.length; i++) {
            names[i] = list[i].getName();
        }
        return names;
    }

    public static void setGroup(String s) {
        mGroup = s;
        Function.saveString(LuaApplication.getInstance(), "select_schema_group", s);
    }

    public static String getTheme() {
        if (mTheme == null)
            mTheme = Function.loadString(LuaApplication.getInstance(), "theme", "default");
        return mTheme;
    }

    public static void setTheme(String s) {
        mTheme = s;
        Function.saveString(LuaApplication.getInstance(), "theme", s);
    }

    public static String getThemeDir() {
        File dir = new File(getDataDir(), "themes");
        if (!dir.exists()) {
            dir.mkdirs();
        }
        return dir.getAbsolutePath();
    }

    public static String getThemeDir(String s) {
        File dir = new File(getThemeDir(), s);
        return dir.getAbsolutePath();
    }

    public static String getThemePath(String s) {
        File dir = new File(getThemeDir(getTheme()), s);
        return dir.getAbsolutePath();
    }

    public static String getThemePath(String d, String s) {
        File dir = new File(getThemeDir(d), s);
        return dir.getAbsolutePath();
    }

    public static String getKeyboardDir() {
        File dir = new File(getThemeDir(getTheme()), "keyboards");
        if (!dir.exists()) {
            dir.mkdirs();
        }
        return dir.getAbsolutePath();
    }

    public static String[] getStyles() {
        File dir = new File(getStyleDir());
        String[] list = dir.list(new FilenameFilter() {
            @Override
            public boolean accept(File dir, String name) {
                return new File(dir, name + "/main.lua").exists();
            }
        });
        if (list == null)
            list = new String[0];

        return list;
    }

    /**
     * ★ 2026-11-03：读<b>指定主题</b>的样式列表（配色 = 主题绑定）。
     * 「主题与定制」页选主题时，用这个读该主题自己的 styles 目录。
     */
    public static String[] getStyles(String themeId) {
        File dir = new File(getThemeDir(themeId), "styles");
        String[] list = dir.list(new FilenameFilter() {
            @Override
            public boolean accept(File dir, String name) {
                return new File(dir, name + "/main.lua").exists();
            }
        });
        if (list == null)
            list = new String[0];
        return list;
    }

    /** ★ 2026-11-03：指定主题的样式文件路径（如 main.lua）。 */
    public static String getStylePath(String themeId, String styleId, String file) {
        return new File(getThemeDir(themeId), "styles/" + styleId + "/" + file).getAbsolutePath();
    }

    public static String getStyleKey(String s) {
        if ((LuaApplication.getInstance().getResources().getConfiguration().uiMode & UI_MODE_NIGHT_MASK) == UI_MODE_NIGHT_YES) {
            return s + "_style_night";
        } else {
            return s + "_style";
        }
    }

    public static String getStyleKey() {
        if ((LuaApplication.getInstance().getResources().getConfiguration().uiMode & UI_MODE_NIGHT_MASK) == UI_MODE_NIGHT_YES) {
            return getTheme() + "_style_night";
        } else {
            return getTheme() + "_style";
        }
    }

    public static void setStyle(String s) {
        Function.saveString(LuaApplication.getInstance(), getStyleKey(), s);
    }

    public static String getStyle() {
        if ((LuaApplication.getInstance().getResources().getConfiguration().uiMode & UI_MODE_NIGHT_MASK) == UI_MODE_NIGHT_YES) {
            return Function.loadString(LuaApplication.getInstance(), getTheme() + "_style_night", Function.loadString(LuaApplication.getInstance(), getTheme() + "_style", "light"));
        } else {
            return Function.loadString(LuaApplication.getInstance(), getTheme() + "_style", "light");
        }
    }

    public static String getStyleDir() {
        File dir = new File(getThemeDir(getTheme()), "styles");
        if (!dir.exists()) {
            dir.mkdirs();
        }
        return dir.getAbsolutePath();
    }

    public static String getStyleDir(String s) {
        File dir = new File(getStyleDir(), s);
        return dir.getAbsolutePath();
    }

    public static String getStylePath(String d, String s) {
        File dir = new File(getStyleDir(d), s);
        return dir.getAbsolutePath();
    }

    public static String getStylePath(String s) {
        File dir = new File(getStyleDir(getStyle()), s);
        return dir.getAbsolutePath();
    }
    public static int getDialogTheme(){
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.LOLLIPOP_MR1) {
            return android.R.style.Theme_Material_Dialog;
        }
        if ((LuaApplication.getInstance().getResources().getConfiguration().uiMode & UI_MODE_NIGHT_MASK) == UI_MODE_NIGHT_YES) {
            return android.R.style.Theme_DeviceDefault_Dialog_Alert;
        } else {
            return android.R.style.Theme_DeviceDefault_Light_Dialog_Alert;
        }
    }

    public static String[] getThemes() {
        File dir = new File(getThemeDir());
        String[] list = dir.list(new FilenameFilter() {
            @Override
            public boolean accept(File dir, String name) {
                return new File(dir, name + "/main.lua").exists();
            }
        });
        if (list == null)
            list = new String[0];
        return list;
    }

    public static String getImagePath(String s) {
        return new File(getThemeDir(getTheme()), "images/" + s).getAbsolutePath();
    }

    /** 查找配色媒体：保留旧版相对路径，再查找配色专用媒体目录，最后回退主题。 */
    public static File findStyleMedia(String name, String folder) {
        return com.osfans.trime.theme.MediaResourcePaths.find(
                new File(getStyleDir(getStyle())),
                new File(getThemeDir(getTheme()), folder), folder, name);
    }

    public static String findImagePath(String s) {
        File file = findStyleMedia(s, "images");
        if (file != null) return file.getAbsolutePath();
        file = new File(getDataDir(), "images/" + s);
        return file.isFile() ? file.getAbsolutePath() : "";
    }

    public static String getSoundPath(String s) {
        return new File(getThemeDir(getTheme()), "sounds/" + s).getAbsolutePath();
    }

    public static String getFontPath(String s) {
        File f = new File(getStylePath(s));
        if (f.exists())
            return f.getAbsolutePath();
        f = new File(getThemePath("fonts/" + s));
        if (f.exists())
            return f.getAbsolutePath();
        f = new File(getDataDir(), "fonts/" + s);
        if (f.exists())
            return f.getAbsolutePath();
        return "null";
    }

    public static String getKeyboard() {
        mKeyboard = Function.loadString(LuaApplication.getInstance(), getTheme() + "_" + Rime.getCurrentRimeSchema() + "_keyboard", "");
        Log.w("config", "getKeyboard: " + Rime.getCurrentRimeSchema() + ";" + mKeyboard);
        setKeyboard(".default", mKeyboard);
        return mKeyboard;
    }

    public static String getKeyboard(String id) {
        //if (mKeyboard == null)
        return Function.loadString(LuaApplication.getInstance(), getTheme() + "_" + id + "_keyboard", "");
    }

    public static void setKeyboard(String s) {
        mKeyboard = s;
        Function.saveString(LuaApplication.getInstance(), getTheme() + "_" + Rime.getCurrentRimeSchema() + "_keyboard", s);
    }

    public static void setKeyboard(String id, String s) {
        Function.saveString(LuaApplication.getInstance(), getTheme() + "_" + id + "_keyboard", s);
    }

    public static String[] getKeyboards() {
        return new File(getKeyboardDir()).list(new FilenameFilter() {
            @Override
            public boolean accept(File dir, String name) {
                return name.endsWith(".lua") && !com.osfans.trime.editor.LuaPatchManager.isPatch(name);
            }
        });
    }


    public static String getKeyboardPath(String keyboardId) {
        return new File(getKeyboardDir(), keyboardId + ".lua").getAbsolutePath();
    }

    public static int getSmallModeGravity() {
        return Function.getPref(LuaApplication.getInstance()).getInt("small_mode_gravity", Gravity.LEFT);
    }

    public static void setSmallModeGravity(int g) {
        Function.getPref(LuaApplication.getInstance()).edit().putInt("small_mode_gravity", g).commit();
    }

    // ===== small_mode / float_mode 的本地缓存（2026-10-26）=====
    // 这两个是 rime option，但调用点极其频繁：onComputeInsets（每次布局）、
    // RootInputView 各处尺寸计算都会读。原来每次都直调 Rime.getRimeOption()（JNI，主线程），
    // 部署期间（exitRime→startRime 窗口）就会在引擎重建途中创建 session 而崩溃
    // （2026-10-25 22:12 marisa::StringTable SIGSEGV）。
    // 现在改成读缓存：启动/部署结束后在引擎线程上刷新一次，之后由 OptionMessage 增量更新。
    private static volatile boolean sSmallModeCached = false;
    private static volatile boolean sFloatModeCached = false;
    private static volatile boolean sFloatModeLoaded = false;

    // ★ 2026-11-21：Rime 的 zidian「字典/释义」开关缓存。
    //   释义开启时，释义全部交给 DefOverlay 浮层显示，候选栏**不再**画 comment ——
    //   否则每个候选都被长释义撑开、字间距大得没法选（用户反馈）。
    private static volatile boolean sZidianMode = false;

    public static void setZidianMode(boolean b) {
        sZidianMode = b;
    }

    public static boolean isZidianMode() {
        return sZidianMode;
    }

    /** 部署/重建 session 后，运行时 option 回到默认值 false。 */
    public static void resetCachedOptions() {
        sSmallModeCached = false;
        // ★ 2026-11-04：float_mode 是程序侧模式（TrimeService 直接 setFloatMode），
        //   不走 Rime option ⇒ 没有 OptionMessage 回调来恢复。进程重启后 sFloatModeCached
        //   会丢回默认 false，导致悬浮态丢失（用户反馈"键盘没缩小"，实际是回到非悬浮了）。
        //   这里从 preference 恢复，而不是直接置 false。
        sFloatModeCached = Function.getPref(LuaApplication.getInstance()).getBoolean("float_mode", false);
        sFloatModeLoaded = true;
    }

    /** 收到 OptionMessage 时增量更新缓存（不需要 JNI）。 */
    public static void setCachedOption(String name, boolean value) {
        if ("small_mode".equals(name)) {
            sSmallModeCached = value;
        } else if ("float_mode".equals(name)) {
            sFloatModeCached = value;
            sFloatModeLoaded = true;
        }
    }

    public static boolean isSmallMode() {
        return sSmallModeCached;
    }

    public static void setSmallMode(boolean b) {
        sSmallModeCached = b;
        Function.getPref(LuaApplication.getInstance()).edit().putBoolean("small_mode", b).commit();
    }


    public static int getSmallModeWidth() {
        return Function.getPref(LuaApplication.getInstance()).getInt(getKey("small_mode_width"), Function.getPref(LuaApplication.getInstance()).getInt("small_mode_width", (int) (TrimeService.getInstance().getMaxWidth() * 0.8)));
    }

    public static void setSmallModeWidth(int w) {
        Function.getPref(LuaApplication.getInstance()).edit().putInt(getKey("small_mode_width"), w).commit();
    }

    public static void setFloatMode(boolean b) {
        sFloatModeCached = b;
        sFloatModeLoaded = true;
        Function.getPref(LuaApplication.getInstance()).edit().putBoolean("float_mode", b).commit();
    }

    public static boolean isFloatMode() {
        // ★ 2026-11-04：进程重启后静态缓存丢回 false；float_mode 不走 Rime option，
        //   没有 OptionMessage 恢复。首次调用时从 preference 加载兜底。
        if (!sFloatModeLoaded) {
            sFloatModeCached = Function.getPref(LuaApplication.getInstance()).getBoolean("float_mode", false);
            sFloatModeLoaded = true;
        }
        return sFloatModeCached;
    }

    public static void setFloatModeX(float x) {
        Function.getPref(LuaApplication.getInstance()).edit().putFloat(getKey("float_mode_x"), x).commit();
    }

    public static void setFloatModeY(float y) {
        Function.getPref(LuaApplication.getInstance()).edit().putFloat(getKey("float_mode_y"), y).commit();
    }

    public static float getFloatModeX() {
        return Function.getPref(LuaApplication.getInstance()).getFloat(getKey("float_mode_x"),  Function.getPref(LuaApplication.getInstance()).getFloat("float_mode_x", 0));
    }

    public static float getFloatModeY() {
        return Function.getPref(LuaApplication.getInstance()).getFloat(getKey("float_mode_y"), Function.getPref(LuaApplication.getInstance()).getFloat("float_mode_y", 0));
    }

    // ★ 2026-11-04：悬浮键盘整体缩放比例（0.4~1.0，默认 0.85）。
    //   悬浮模式之前只做了位置拖动，键盘主体没缩小 ⇒ 用户反馈"只有 toolbar 变小，键盘没缩"。
    //   像单手模式一样对 mRoot 等比缩放，键盘才会真正变小浮起。
    //   2026-11-04 15:10 用户反馈"悬浮键盘稍微有点小" ⇒ 默认从 0.75 调到 0.85
    //   （且 getWidth() 在 floatMode 已改为返回 maxWidth，不再叠加 0.8 的缩窄，视觉更接近预期）。
    public static float getFloatScale() {
        return Function.getPref(LuaApplication.getInstance()).getFloat("float_scale", 0.85f);
    }

    public static void setKeyboardHeightScale(float height) {
        height = getKeyboardHeightScale() * height;
        if (height < 0.5)
            height = 0.5f;
        else if (height > 2) {
            height = 2f;
        }
        Function.getPref(LuaApplication.getInstance()).edit().putFloat(getKey("keyboard_height"), height).commit();
    }

    public static float getKeyboardHeightScale() {
        int height = LuaApplication.getInstance().getResources().getDisplayMetrics().heightPixels;
        float scale = Function.getPref(LuaApplication.getInstance()).getFloat(getKey("keyboard_height"), Function.getPref(LuaApplication.getInstance()).getFloat("keyboard_height", 1f));
        int raw=ThemeManager.getRawContentHeight();
        if(raw*scale>height*0.95){
            return height*0.95f/raw;
        }
        return scale;
    }

    private static String getKey(String s) {
        StringBuilder buf = new StringBuilder(s);
        if (LuaApplication.getInstance().getResources().getConfiguration().orientation == ORIENTATION_LANDSCAPE)
            buf.append("_landscape");
        if (isFloatMode())
            buf.append("_float");
        else if (isSmallMode())
            buf.append("_small");
        return buf.toString();
    }
    private static boolean _hide_comment;
    public static void set_hide_comment(boolean b) {
        _hide_comment=b;
    }

    public static boolean is_hide_comment() {
        return _hide_comment;
    }

    private static boolean _hide_key_hint;
    public static void set_hide_key_hint(boolean b) {
        _hide_key_hint=b;
    }

    public static boolean is_hide_key_hint() {
        return _hide_key_hint;
    }

}
