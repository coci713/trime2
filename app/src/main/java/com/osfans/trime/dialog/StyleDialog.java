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
import java.util.List;

public class StyleDialog {
    private final AlertDialog mDialog;
    private final KeyboardState mState;
    private IBinder mWindowToken;

    /**
     * 内部辅助类：用于绑定样式ID和解析出的显示名称
     */
    public static class StyleItem {
        public final String id;
        public final String displayName;

        StyleItem(String id, String displayName) {
            this.id = id;
            this.displayName = displayName;
        }
    }

    // ==================== ★ 2026-11-03 Compose 子页面复用接口 ====================

    public static boolean isReady() {
        return !Rime.getCurrentRimeSchema().equals(".default");
    }

    /** 加载并排序全部样式（id + 显示名）。 */
    public static List<StyleItem> loadItems() {
        String[] rawStyleIds = Config.getStyles();
        Globals luaGlobals = JsePlatform.standardGlobals();
        luaGlobals.finder = ThemeManager.getFinder();
        List<StyleItem> items = new ArrayList<>();
        for (String id : rawStyleIds) {
            items.add(new StyleItem(id, getStyleNameFromLuaStatic(luaGlobals, id)));
        }
        Collections.sort(items, (s1, s2) -> {
            int c = new OptionsDialog.LocaleComparator().compare(s1.displayName, s2.displayName);
            return c != 0 ? c : new OptionsDialog.LocaleComparator().compare(s1.id, s2.id);
        });
        return items;
    }

    public static String getSelected() {
        return Config.getStyle();
    }

    public static void apply(String id) {
        Config.setStyle(id);
        TrimeService trime = TrimeService.getInstance();
        if (trime != null) {
            trime.setStyle(id);
            // 样式自带 effects 声明时，选中即自动打开按键动效 / 键内炫光
            KeyEffects.applyFromCurrentStyle(trime);
        }
    }

    /** ★ 2026-11-03：读<b>指定主题</b>的样式列表（配色与主题绑定）。 */
    public static List<StyleItem> loadItems(String themeId) {
        String[] rawStyleIds = Config.getStyles(themeId);
        Globals luaGlobals = JsePlatform.standardGlobals();
        luaGlobals.finder = ThemeManager.getFinder();
        List<StyleItem> items = new ArrayList<>();
        for (String id : rawStyleIds) {
            items.add(new StyleItem(id, getStyleNameFromLuaForTheme(luaGlobals, themeId, id)));
        }
        Collections.sort(items, (s1, s2) -> {
            int c = new OptionsDialog.LocaleComparator().compare(s1.displayName, s2.displayName);
            return c != 0 ? c : new OptionsDialog.LocaleComparator().compare(s1.id, s2.id);
        });
        return items;
    }

    private static String getStyleNameFromLuaForTheme(Globals globals, String themeId, String styleId) {
        LuaTable env = new LuaTable();
        LuaTable mt = new LuaTable();
        mt.set("__index", globals);
        env.setmetatable(mt);
        try {
            String path = Config.getStylePath(themeId, styleId, "main.lua");
            LuaValue chunk = globals.loadfilex(path, env);
            if (chunk.isfunction()) {
                chunk.call();
                LuaValue nameValue = env.get("name");
                if (nameValue.isstring()) return nameValue.tojstring();
            }
        } catch (Exception e) {
            return styleId + " (" + e + ")";
        }
        return styleId;
    }

    private static String getStyleNameFromLuaStatic(Globals globals, String styleId) {
        final String cacheKey = Config.getTheme() + "/" + styleId;
        String cached = sNameCache.get(cacheKey);
        if (cached != null) return cached;
        String prefKey = "style_display_name:" + cacheKey;
        try {
            String stored = com.osfans.trime.util.Function.loadString(
                    com.androlua.LuaApplication.getInstance(), prefKey, null);
            if (stored != null && !stored.isEmpty()) {
                sNameCache.put(cacheKey, stored);
                return stored;
            }
        } catch (Throwable ignore) {
        }
        LuaTable env = new LuaTable();
        LuaTable mt = new LuaTable();
        mt.set("__index", globals);
        env.setmetatable(mt);
        try {
            String path = Config.getStylePath(styleId, "main.lua");
            LuaValue chunk = globals.loadfilex(path, env);
            if (chunk.isfunction()) {
                chunk.call();
                LuaValue nameValue = env.get("name");
                if (nameValue.isstring()) {
                    String name = nameValue.tojstring();
                    sNameCache.put(cacheKey, name);
                    try {
                        com.osfans.trime.util.Function.saveString(
                                com.androlua.LuaApplication.getInstance(), prefKey, name);
                    } catch (Throwable ignore) {
                    }
                    return name;
                }
            }
        } catch (Exception e) {
            return styleId + " (" + e + ")";
        }
        return styleId;
    }
    // ==================== ★ Compose 复用接口结束 ====================

    /**
     * ★★ 2026-10-25 本地定制：样式显示名缓存（进程内 Map + 跨进程 SharedPreferences）。
     */
    private static final java.util.Map<String, String> sNameCache = new java.util.HashMap<>();

    public StyleDialog(Context context) {
        this(context, Config.getKeyboardState());
    }

    public StyleDialog(Context context, KeyboardState state) {
        this(context, state, null);
    }

    public StyleDialog(Context context, KeyboardState state, Runnable onSaved) {
        mState = state;
        AlertDialog.Builder builder =
                new AlertDialog.Builder(context, ThemeManager.getDialogTheme())
                        .setTitle("选择样式 · " + state.label)
                        .setPositiveButton("主题", (dialog, which) -> {
                            dialog.dismiss();
                            new ThemeDialog(context, state, onSaved).show(mWindowToken);
                        })
                        .setNegativeButton(android.R.string.cancel, null);

        if (Config.getStyles(state).length == 0) {
            builder.setMessage("当前主题暂无样式，请先导入或部署样式。");
        } else {
            // 1. 获取当前选中的 ID 和所有样式文件夹名
            String currentStyleId = Config.getStyle(state);
            String[] rawStyleIds = Config.getStyles(state);

            // 2. 准备 Lua 环境
            Globals luaGlobals = JsePlatform.standardGlobals();
            luaGlobals.finder = AppearanceDialogSupport.finder(Config.getTheme(state));

            // 3. 遍历并解析每个样式的显示名称
            List<StyleItem> styleItems = new ArrayList<>();
            for (String id : rawStyleIds) {
                String displayName = getStyleNameFromLua(luaGlobals, id);
                styleItems.add(new StyleItem(id, displayName));
            }

            // 4. 【核心】按显示名称进行本地化排序
            Collections.sort(styleItems, new Comparator<StyleItem>() {
                private final OptionsDialog.LocaleComparator localeComp = new OptionsDialog.LocaleComparator();

                @Override
                public int compare(StyleItem s1, StyleItem s2) {
                    // 1. 首先比较显示名称
                    int nameComparison = localeComp.compare(s1.displayName, s2.displayName);
                    // 2. 如果显示名称相同，则按 ID 字符串排序
                    if (nameComparison == 0) {
                        // ID 通常是英文/数字文件夹名，直接用 String 的 compareTo 即可
                        return localeComp.compare(s1.id, s2.id);
                    }

                    return nameComparison;
                }
            });

            styleItems.add(0, new StyleItem(null, "使用继承或主题默认样式"));

            // 5. 拆分排序后的数据供 Dialog 使用
            int size = styleItems.size();
            String[] sortedNames = new String[size];
            String[] sortedIds = new String[size];
            int currentSelectedIndex = -1;
            boolean inherited = !Config.hasStyleOverride(state);

            for (int i = 0; i < size; i++) {
                StyleItem item = styleItems.get(i);
                sortedNames[i] = item.displayName;
                sortedIds[i] = item.id;
                // 重新匹配当前选中的索引位置
                if (item.id == null ? inherited : !inherited && item.id.equals(currentStyleId)) {
                    currentSelectedIndex = i;
                }
            }

            AppearanceDialogSupport.choices(builder, sortedNames, currentSelectedIndex,
                    index -> {
                        String selectedId = sortedIds[index];
                        AppearanceDialogSupport.apply(AppearanceDialogSupport.Target.STYLE, mState, null, () -> {
                            if (selectedId == null) Config.clearStyle(mState);
                            else Config.setStyle(selectedId, mState);
                        }, onSaved);
                    });
        }
        mDialog = builder.create();
    }

    /**
     * 私有工具方法：从 main.lua 中提取 name 变量
     */
    private String getStyleNameFromLua(Globals globals, String styleId) {
        LuaTable env = new LuaTable();
        LuaTable mt = new LuaTable();
        mt.set("__index", globals);
        env.setmetatable(mt);

        try {
            String path = new java.io.File(Config.getThemeDir(Config.getTheme(mState)),
                    "styles/" + styleId + "/main.lua").getAbsolutePath();
            LuaValue chunk = globals.loadfilex(path, env);
            if (chunk.isfunction()) {
                chunk.call();
                com.osfans.trime.editor.LuaPatchManager.applyFile(globals,env,new java.io.File(path));
                LuaValue nameValue = env.get("name");
                if (nameValue.isstring()) {
                    return nameValue.tojstring()+ " (" + styleId + ")"; // 仅返回名称，ID 在 UI 组装处处理
                }
            }
        } catch (Exception e) {
            return styleId + " (" + e + ")";
        }
        return styleId;
    }

    public void show() {
        show(null);
    }

    public void show(IBinder token) {
        mWindowToken = token;
        AppearanceDialogSupport.show(mDialog, token);
    }
}
