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
        return loadItems(Config.getTheme());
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
        String[] names = MenuAppearanceChoices.styleNames(themeId, rawStyleIds);
        List<StyleItem> items = new ArrayList<>(rawStyleIds.length);
        for (int i = 0; i < rawStyleIds.length; i++) {
            items.add(new StyleItem(rawStyleIds[i], names[i]));
        }
        OptionsDialog.LocaleComparator comparator = new OptionsDialog.LocaleComparator();
        items.sort((s1, s2) -> {
            int c = comparator.compare(s1.displayName, s2.displayName);
            return c != 0 ? c : comparator.compare(s1.id, s2.id);
        });
        return items;
    }
    // ==================== ★ Compose 复用接口结束 ====================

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

        String[] rawStyleIds = Config.getStyles(state);
        if (rawStyleIds.length == 0) {
            builder.setMessage("当前主题暂无样式，请先导入或部署样式。");
        } else {
            // 1. 获取当前选中的 ID 和所有样式文件夹名
            String currentStyleId = Config.getStyle(state);
            String themeId = Config.getTheme(state);

            // 2. 遍历并解析每个样式的显示名（两级缓存，见 MenuAppearanceChoices.resourceName；多套时并行跑 lua）
            String[] names = MenuAppearanceChoices.styleNames(themeId, rawStyleIds);
            List<StyleItem> styleItems = new ArrayList<>(rawStyleIds.length);
            for (int i = 0; i < rawStyleIds.length; i++) {
                styleItems.add(new StyleItem(rawStyleIds[i], names[i]));
            }

            // 3. 【核心】按显示名称进行本地化排序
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

    public void show() {
        show(null);
    }

    public void show(IBinder token) {
        mWindowToken = token;
        AppearanceDialogSupport.show(mDialog, token);
    }
}
