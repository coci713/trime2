/*
 * SPDX-FileCopyrightText: 2015 - 2026 Rime community
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package com.osfans.trime.dialog;

import android.app.AlertDialog;
import android.content.Context;
import android.os.IBinder;

import com.osfans.trime.Config;
import com.osfans.trime.KeyEffects;
import com.osfans.trime.KeyboardState;
import com.osfans.trime.TrimeService;
import com.osfans.trime.core.Rime;
import com.osfans.trime.theme.ThemeManager;

import org.luaj.Globals;
import org.luaj.LuaTable;
import org.luaj.LuaValue;
import org.luaj.lib.jse.JsePlatform;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

public class ThemeDialog {
    private AlertDialog mDialog; // 原 mDig
    private final KeyboardState mState;
    private IBinder mWindowToken;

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

    /** 是否配置就绪（.default 时主题不可选）。 */
    public static boolean isReady() {
        return !Rime.getCurrentRimeSchema().equals(".default");
    }

    /** 加载并排序全部主题（id + 显示名）。 */
    public static List<ThemeItem> loadItems() {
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

    // ★★ 2026-10-10 本地定制：缓存主题名称，避免每次打开都重新解析 Lua
    private static volatile Map<String, String> sThemeNameCache = null;
    private static volatile long sThemeCacheTimestamp = 0;
    private static final long THEME_CACHE_TTL_MS = 60_000;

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
        this(context, Config.getKeyboardState());
    }

    public ThemeDialog(Context context, KeyboardState state) {
        this(context, state, null);
    }

    public ThemeDialog(Context context, KeyboardState state, Runnable onSaved) {
        mState = state;
        AlertDialog.Builder builder =
                new AlertDialog.Builder(context, ThemeManager.getDialogTheme())
                        .setTitle("选择主题 · " + state.label)
                        .setPositiveButton("样式", (dialog, which) -> {
                            dialog.dismiss();
                            new StyleDialog(context, state, onSaved).show(mWindowToken);
                        })
                        .setNegativeButton(android.R.string.cancel, null);

        if (Config.getThemes().length == 0) {
            builder.setMessage("暂无主题，请先导入或部署主题。");
        } else {
            // 1. 获取当前选中的主题 ID 和所有文件夹名
            String currentThemeId = Config.getTheme(state);
            String[] rawThemeIds = Config.getThemes();

            // 2. 初始化 Lua 环境
            Globals luaGlobals = JsePlatform.standardGlobals();
            luaGlobals.finder = ThemeManager.getFinder();

            // 3. 遍历并解析每个主题的显示名称
            List<ThemeItem> themeItems = new ArrayList<>();
            for (String id : rawThemeIds) {
                String displayName = getThemeNameFromLua(luaGlobals, id);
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

            if (state.fallback() != null) {
                themeItems.add(0, new ThemeItem(null, "继承" + state.fallback().label + "主题"));
            }

            // 5. 准备 UI 数组
            int count = themeItems.size();
            String[] displayNames = new String[count];
            String[] sortedIds = new String[count];
            int currentSelectedIndex = -1;
            boolean inherited = state.fallback() != null && !Config.hasThemeOverride(state);

            for (int i = 0; i < count; i++) {
                ThemeItem item = themeItems.get(i);
                displayNames[i] = item.displayName;
                sortedIds[i] = item.id;
                // 重新定位当前选中的索引
                if (item.id == null ? inherited : !inherited && item.id.equals(currentThemeId)) {
                    currentSelectedIndex = i;
                }
            }

            AppearanceDialogSupport.choices(builder, displayNames, currentSelectedIndex,
                    index -> {
                        String selectedThemeId = sortedIds[index];
                        AppearanceDialogSupport.apply(AppearanceDialogSupport.Target.THEME, mState, null, () -> {
                            if (selectedThemeId == null) Config.clearTheme(mState);
                            else Config.setTheme(selectedThemeId, mState);
                        }, onSaved);
                    });
        }
        mDialog = builder.create();
    }

    /**
     * 从主题目录下的 main.lua 文件中读取 name 变量
     */
    private String getThemeNameFromLua(Globals globals, String themeId) {
        globals.finder = AppearanceDialogSupport.finder(themeId);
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
                    return luaName.tojstring()+ " (" + themeId + ")";
                }
            }
        } catch (Exception e) {
            return themeId + " ("+e+")";
        }
        return themeId; // 默认返回文件夹 ID
    }

    public void show() {
        show(null);
    }

    /**
     * 将对话框附着到指定的 IBinder Token（通常由 TrimeService 传入）
     */
    public void show(IBinder token) {
        mWindowToken = token;
        AppearanceDialogSupport.show(mDialog, token);
    }
}
