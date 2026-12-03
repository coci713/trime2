/*
 * SPDX-FileCopyrightText: 2015 - 2026 Rime community
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package com.osfans.trime.dialog;

import android.app.AlertDialog;
import android.content.Context;
import android.content.DialogInterface;
import android.os.IBinder;
import android.view.Window;
import android.view.WindowManager;
import android.util.Log;

import com.osfans.trime.Config;
import com.osfans.trime.KeyEffects;
import com.osfans.trime.TrimeService;
import com.osfans.trime.core.Rime;
import com.osfans.trime.theme.ThemeManager;

import org.luaj.Globals;
import org.luaj.LuaTable;
import org.luaj.LuaValue;
import org.luaj.lib.jse.JsePlatform;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

public class ThemeDialog {
    private static final String TAG = "ThemeDialog";
    // ★★ 2026-10-10 本地定制：缓存主题名称，避免每次打开都重新解析 Lua
    //   59 个 Q40 主题每次都要 loadfilex + call，同步执行 ~900ms → 改为缓存后 <10ms
    private static volatile Map<String, String> sThemeNameCache = null;
    private static volatile long sThemeCacheTimestamp = 0;
    private static final long THEME_CACHE_TTL_MS = 60_000; // 1 分钟过期

    private AlertDialog mDialog; // 原 mDig
    private boolean mNeedUpdateRimeOption;
    private IBinder mWindowToken; // 原 mToken

    /**
     * 内部类：用于绑定主题 ID 和 Lua 中定义的显示名称
     */
    public static class ThemeItem {
        public final String id;
        public final String displayName;

        ThemeItem(String id, String displayName) {
            this.id = id;
            this.displayName = displayName;
        }
    }

    // ==================== ★ 2026-11-03 Compose 子页面复用接口 ====================
    // 设置页 Compose 化后，「键盘主题」点进去是子页面而不是弹窗。
    // 数据加载（读目录 + Lua 解析名称 + 排序）与「选择后生效」逻辑抽成静态方法，
    // 供 Compose Screen 复用；IME 工具栏直接弹窗的场景仍走构造器/ show()。

    /** 是否配置就绪（.default 时主题不可选）。 */
    public static boolean isReady() {
        return !Rime.getCurrentRimeSchema().equals(".default");
    }

    /** 加载并排序全部主题（id + 显示名）。 */
    public static List<ThemeItem> loadItems() {
        String currentThemeId = Config.getTheme();
        String[] rawThemeIds = Config.getThemes();

        Globals luaGlobals = JsePlatform.standardGlobals();
        luaGlobals.finder = ThemeManager.getFinder();

        List<ThemeItem> items = new ArrayList<>();
        for (String id : rawThemeIds) {
            items.add(new ThemeItem(id, getThemeNameCachedStatic(id)));
        }
        Collections.sort(items, (t1, t2) -> {
            int c = new OptionsDialog.LocaleComparator().compare(t1.displayName, t2.displayName);
            return c != 0 ? c : new OptionsDialog.LocaleComparator().compare(t1.id, t2.id);
        });
        return items;
    }

    /** 当前选中的主题 id。 */
    public static String getSelected() {
        return Config.getTheme();
    }

    /** 应用选中的主题（Compose 子页面点击后调用）。 */
    public static void apply(String id) {
        Config.setTheme(id);
        TrimeService trimeService = TrimeService.getInstance();
        if (trimeService != null) {
            trimeService.setTheme(id);
            // 主题自带 effects 声明时，选中即自动打开按键动效 / 键内炫光
            KeyEffects.applyFromCurrentStyle(trimeService);
        }
    }

    /** 静态版名称解析（带缓存），供 {@link #loadItems()} 使用。 */
    private static String getThemeNameCachedStatic(String themeId) {
        long now = System.currentTimeMillis();
        Map<String, String> cache = sThemeNameCache;
        if (cache != null && (now - sThemeCacheTimestamp) < THEME_CACHE_TTL_MS) {
            String cached = cache.get(themeId);
            if (cached != null) return cached;
        }
        try {
            Globals luaGlobals = JsePlatform.standardGlobals();
            luaGlobals.finder = ThemeManager.getFinder();
            Map<String, String> newCache = new HashMap<>();
            String[] ids = Config.getThemes();
            for (String id : ids) {
                newCache.put(id, getThemeNameFromLuaStatic(luaGlobals, id));
            }
            sThemeNameCache = newCache;
            sThemeCacheTimestamp = System.currentTimeMillis();
            return newCache.get(themeId);
        } catch (Exception e) {
            return themeId;
        }
    }

    private static String getThemeNameFromLuaStatic(Globals globals, String themeId) {
        LuaTable env = new LuaTable();
        LuaTable mt = new LuaTable();
        mt.set("__index", globals);
        env.setmetatable(mt);
        try {
            String scriptPath = Config.getThemePath(themeId, "main.lua");
            LuaValue chunk = globals.loadfilex(scriptPath, env);
            if (chunk.isfunction()) {
                chunk.call();
                LuaValue luaName = env.get("name");
                if (luaName.isstring()) return luaName.tojstring();
            }
        } catch (Exception e) {
            return themeId + " (" + e + ")";
        }
        return themeId;
    }
    // ==================== ★ Compose 复用接口结束 ====================

    public ThemeDialog(Context context) {
        AlertDialog.Builder builder =
                new AlertDialog.Builder(context, ThemeManager.getDialogTheme())
                        .setTitle("选择主题")
                        .setPositiveButton(
                                "样式",
                                (dialog, id) -> {
                                    dialog.dismiss();
                                    new StyleDialog(context).show(mWindowToken);
                                })
                        .setNegativeButton(android.R.string.cancel, null);

        if (Rime.getCurrentRimeSchema().equals(".default")) {
            builder.setMessage("请先正确配置");
        } else {
            // 1. 获取当前选中的主题 ID 和所有文件夹名
            String currentThemeId = Config.getTheme();
            String[] rawThemeIds = Config.getThemes();

            // 2. 初始化 Lua 环境
            Globals luaGlobals = JsePlatform.standardGlobals();
            luaGlobals.finder = ThemeManager.getFinder();

            // 3. 遍历并解析每个主题的显示名称（使用缓存）
            List<ThemeItem> themeItems = new ArrayList<>();
            for (String id : rawThemeIds) {
                String displayName = getThemeNameCached(id);
                themeItems.add(new ThemeItem(id, displayName));
            }

            // 4. 【核心排序】按解析后的显示名称进行本地化排序
            Collections.sort(themeItems, new Comparator<ThemeItem>() {
                private final OptionsDialog.LocaleComparator localeComp = new OptionsDialog.LocaleComparator();
                @Override
                public int compare(ThemeItem t1, ThemeItem t2) {
                    // 1. 首先比较显示名称
                    int nameComparison = localeComp.compare(t1.displayName, t2.displayName);
                    // 2. 如果显示名称相同，则按 ID 字符串排序
                    if (nameComparison == 0) {
                        // ID 通常是英文/数字文件夹名，直接用 String 的 compareTo 即可
                        return localeComp.compare(t1.id, t2.id);
                    }

                    return nameComparison;
                }
            });

            // 5. 准备 UI 数组
            int count = themeItems.size();
            String[] displayNames = new String[count];
            String[] sortedIds = new String[count];
            int currentSelectedIndex = 0;

            for (int i = 0; i < count; i++) {
                ThemeItem item = themeItems.get(i);
                displayNames[i] = item.displayName;
                sortedIds[i] = item.id;
                // 重新定位当前选中的索引
                if (item.id.equals(currentThemeId)) {
                    currentSelectedIndex = i;
                }
            }

            builder.setSingleChoiceItems(
                    displayNames,
                    currentSelectedIndex,
                    (dialog, index) -> {
                        dialog.dismiss();
                        String selectedThemeId = sortedIds[index];
                        Config.setTheme(selectedThemeId);
                        mNeedUpdateRimeOption = true;
                        TrimeService trimeService = TrimeService.getInstance();
                        if (trimeService != null) {
                            trimeService.setTheme(selectedThemeId);
                        }
                    });
        }
        mDialog = builder.create();
    }

    /**
     * 从主题目录下的 main.lua 文件中读取 name 变量（带缓存）
     * ★★ 2026-10-10 本地定制：首次解析后缓存 1 分钟，避免每次打开主题菜单都同步解析 59 个 Lua 文件
     */
    private String getThemeNameCached(String themeId) {
        long now = System.currentTimeMillis();
        Map<String, String> cache = sThemeNameCache;
        if (cache != null && (now - sThemeCacheTimestamp) < THEME_CACHE_TTL_MS) {
            String cached = cache.get(themeId);
            if (cached != null) return cached;
        }
        // 缓存未命中或过期，重新解析
        synchronized (this) {
            // 双重检查
            cache = sThemeNameCache;
            if (cache != null && (now - sThemeCacheTimestamp) < THEME_CACHE_TTL_MS) {
                String cached = cache.get(themeId);
                if (cached != null) return cached;
            }
        }
        // 解析并缓存全部主题名称（一次解析，多次复用）
        try {
            Globals luaGlobals = JsePlatform.standardGlobals();
            luaGlobals.finder = ThemeManager.getFinder();
            Map<String, String> newCache = new HashMap<>();
            String[] ids = Config.getThemes();
            for (String id : ids) {
                newCache.put(id, getThemeNameFromLua(luaGlobals, id));
            }
            sThemeNameCache = newCache;
            sThemeCacheTimestamp = System.currentTimeMillis();
            Log.w(TAG, "ThemeDialog: cached " + newCache.size() + " theme names");
            return newCache.get(themeId);
        } catch (Exception e) {
            Log.w(TAG, "ThemeDialog: cache build failed: " + e);
            return themeId;
        }
    }

    private String getThemeNameFromLua(Globals globals, String themeId) {
        LuaTable env = new LuaTable();
        LuaTable mt = new LuaTable();
        mt.set("__index", globals);
        env.setmetatable(mt);

        try {
            String scriptPath = Config.getThemePath(themeId, "main.lua");
            LuaValue chunk = globals.loadfilex(scriptPath, env);
            if (chunk.isfunction()) {
                chunk.call();
                com.osfans.trime.editor.LuaPatchManager.applyFile(globals,env,new java.io.File(scriptPath));
                LuaValue luaName = env.get("name");
                if (luaName.isstring()) {
                    // 返回 Lua 定义的名称
                    return luaName.tojstring();
                }
            }
        } catch (Exception e) {
            return themeId + " ("+e+")";
        }
        return themeId; // 默认返回文件夹 ID
    }

    public void show() {
        if (mDialog == null) return;
        mDialog.show();
    }

    /**
     * 将对话框附着到指定的 IBinder Token（通常由 TrimeService 传入）
     */
    public void show(IBinder token) {
        if (mDialog == null) return;
        mWindowToken = token;

        if (mWindowToken == null) {
            show();
            return;
        }

        Window window = mDialog.getWindow();
        if (window != null) {
            WindowManager.LayoutParams layoutParams = window.getAttributes();
            // 确保对话框在输入法窗口层级正确显示
            layoutParams.type = WindowManager.LayoutParams.TYPE_APPLICATION_ATTACHED_DIALOG;
            window.addFlags(WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE);
            layoutParams.token = token;
            window.setAttributes(layoutParams);
        }
        mDialog.show();
    }
}
