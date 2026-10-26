/*
 * SPDX-FileCopyrightText: 2015 - 2026 Rime community
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package com.osfans.trime.dialog;

import android.app.AlertDialog;
import android.content.Context;
import android.content.DialogInterface;
import android.os.IBinder;
import android.text.TextUtils;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.Window;
import android.view.WindowManager;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import com.androlua.EditDialog;
import com.osfans.trime.Config;
import com.osfans.trime.TrimeService;
import com.osfans.trime.theme.ThemeManager;

import java.io.File;
import java.util.Arrays;

/**
 * 方案组选择 / 新建 / 删除。
 *
 * <p>方案组 = {@code /sdcard/Documents/rime/schemas/} 下的一个子目录，里面放该组自己的
 * {@code *.schema.yaml}、词库和 build 产物。切组后需要重启引擎重新部署。
 *
 * <p>★ 2026-10-26：以前只能新建、不能删除，组越攒越多。现在每一行右侧带「删除」，
 * 点行本身仍然是切换。删除走二次确认，并且把目录整棵删掉（方案 + 词库 + build 全在里面）。
 */
public class SchemaGroupDialog {
    private AlertDialog mDig;
    private IBinder mToken;
    private final Context mContext;

    public SchemaGroupDialog(Context context) {
        mContext = context;
        // 用带对话框主题的 Context 造 View，否则深色模式下自建的行会沿用 Activity 的浅色文字
        Context dlgCtx = new android.view.ContextThemeWrapper(context, ThemeManager.getDialogTheme());

        String id = Config.getGroup();
        String[] groups = Config.getGroups();
        Arrays.sort(groups, new OptionsDialog.LocaleComparator());

        AlertDialog.Builder builder =
                new AlertDialog.Builder(dlgCtx)
                        .setTitle("方案组")
                        .setPositiveButton(
                                "新建方案组",
                                new DialogInterface.OnClickListener() {
                                    @Override
                                    public void onClick(DialogInterface di, int which) {
                                        di.dismiss();
                                        showCreateDialog();
                                    }
                                })
                        .setNeutralButton(
                                "选择方案",
                                new DialogInterface.OnClickListener() {
                                    @Override
                                    public void onClick(DialogInterface di, int which) {
                                        new OptionsDialog(context).show(mToken); // 部署方案
                                        di.dismiss();
                                    }
                                })
                        .setNegativeButton(android.R.string.cancel, null);

        if (groups.length == 0) {
            builder.setMessage("还没有方案组。点「新建方案组」创建一个。");
        } else {
            builder.setView(buildContent(dlgCtx, groups, id));
        }
        mDig = builder.create();
    }

    // ============================ 列表 ============================

    /**
     * 用 ScrollView + LinearLayout 手工排行，**不用** ListView + setAdapter。
     *
     * <p>原因：ListView 的行里有可点区域（「删除」）时，触摸到底派给行还是派给 ListView
     * 取决于 AdapterView 的内部状态机，很容易变成「点删除没反应」或「点删除顺带切了组」。
     * 自己排行则每个 View 的点击都是普通的 View 点击，行为完全确定。
     */
    private View buildContent(final Context ctx, String[] groups, String currentId) {
        LinearLayout list = new LinearLayout(ctx);
        list.setOrientation(LinearLayout.VERTICAL);

        for (int i = 0; i < groups.length; i++) {
            final String name = groups[i];
            final boolean isCurrent = name.equals(currentId);

            LinearLayout row = new LinearLayout(ctx);
            row.setOrientation(LinearLayout.HORIZONTAL);
            row.setGravity(Gravity.CENTER_VERTICAL);
            row.setPadding(dp(ctx, 20), dp(ctx, 14), dp(ctx, 12), dp(ctx, 14));
            // 给行加点击背景，让「可点」看得出来
            TypedValue tv = new TypedValue();
            if (ctx.getTheme().resolveAttribute(android.R.attr.selectableItemBackground, tv, true)) {
                row.setBackgroundResource(tv.resourceId);
            }

            TextView title = new TextView(ctx);
            title.setText(isCurrent ? "✓ " + name : name);
            title.setTextSize(TypedValue.COMPLEX_UNIT_SP, 16);
            title.setLayoutParams(new LinearLayout.LayoutParams(
                    0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
            row.addView(title);

            TextView del = new TextView(ctx);
            del.setText("删除");
            del.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
            del.setTextColor(0xFFE53935);
            del.setPadding(dp(ctx, 12), dp(ctx, 6), dp(ctx, 12), dp(ctx, 6));
            // 只吃自己那一小块区域的触摸；点行其余位置仍然是「切换到这个组」
            del.setOnClickListener(new View.OnClickListener() {
                @Override
                public void onClick(View v) {
                    mDig.dismiss();
                    confirmDelete(name);
                }
            });
            row.addView(del);

            row.setOnClickListener(new View.OnClickListener() {
                @Override
                public void onClick(View v) {
                    mDig.dismiss();
                    pickGroup(name);
                }
            });
            row.setOnLongClickListener(new View.OnLongClickListener() {
                @Override
                public boolean onLongClick(View v) {
                    mDig.dismiss();
                    confirmDelete(name);
                    return true;
                }
            });
            list.addView(row);
        }

        ScrollView sc = new ScrollView(ctx);
        sc.addView(list, new ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        return sc;
    }

    // ============================ 动作 ============================

    private void pickGroup(String group) {
        if (group.equals(Config.getGroup())) return; // 点的是当前组，什么都不用做
        Config.setGroup(group);
        TrimeService trime = TrimeService.getInstance();
        if (trime != null) {
            trime.restart();
        }
    }

    private void showCreateDialog() {
        new EditDialog(mContext, "输入新方案组名称", "", new EditDialog.EditDialogCallback() {
            @Override
            public void onCallback(String text) {
                if (TextUtils.isEmpty(text)) return;
                String name = text.trim();
                if (name.isEmpty()) return;
                File dir = new File(schemasDir(), name);
                if (!dir.exists() && !dir.mkdirs()) {
                    Toast.makeText(mContext, "创建失败：无法写入 " + dir.getAbsolutePath(),
                            Toast.LENGTH_LONG).show();
                    return;
                }
                reopen();
            }
        }).show(mToken);
    }

    private void confirmDelete(final String group) {
        final boolean isCurrent = group.equals(Config.getGroup());
        String msg = "目录：" + new File(schemasDir(), group).getAbsolutePath()
                + "\n\n里面的方案（*.schema.yaml）、词库、build 产物会全部删掉，无法恢复。"
                + (isCurrent ? "\n\n这是当前正在使用的方案组，删除后会自动切到其它组。" : "");
        new AlertDialog.Builder(new android.view.ContextThemeWrapper(mContext,
                ThemeManager.getDialogTheme()))
                .setTitle("删除方案组「" + group + "」？")
                .setMessage(msg)
                .setPositiveButton("删除", new DialogInterface.OnClickListener() {
                    @Override
                    public void onClick(DialogInterface d, int which) {
                        doDelete(group, isCurrent);
                    }
                })
                .setNegativeButton(android.R.string.cancel, new DialogInterface.OnClickListener() {
                    @Override
                    public void onClick(DialogInterface d, int which) {
                        d.dismiss();
                        reopen();
                    }
                })
                .show();
    }

    private void doDelete(String group, boolean wasCurrent) {
        File dir = new File(schemasDir(), group);
        if (!deleteRecursively(dir)) {
            Toast.makeText(mContext, "删除失败（部分文件可能删不掉）：" + dir.getAbsolutePath(),
                    Toast.LENGTH_LONG).show();
        }
        if (wasCurrent) {
            // 当前组没了 ⇒ 换到剩下的第一个；一个都不剩就重建一个空的 default，不能留空指针状态
            String[] rest = Config.getGroups();
            String next = rest.length > 0 ? rest[0] : "default";
            Config.setGroup(next);
            new File(schemasDir(), next).mkdirs();
            TrimeService trime = TrimeService.getInstance();
            if (trime != null) {
                trime.restart();
            }
        }
        reopen();
    }

    // ============================ 工具 ============================

    private static File schemasDir() {
        return new File(Config.getDataDir(), "schemas");
    }

    /** 递归删除。返回 false 表示有东西没删掉（权限 / 占用），但已尽力。 */
    private static boolean deleteRecursively(File f) {
        if (f == null || !f.exists()) return true;
        boolean ok = true;
        if (f.isDirectory()) {
            File[] children = f.listFiles();
            if (children != null) {
                for (File c : children) {
                    ok &= deleteRecursively(c);
                }
            }
        }
        ok &= f.delete();
        return ok;
    }

    private static int dp(Context ctx, int v) {
        return Math.round(v * ctx.getResources().getDisplayMetrics().density);
    }

    /** 重建自身（列表要刷新），沿用原来的 token 以保持输入法窗口层级。 */
    private void reopen() {
        new SchemaGroupDialog(mContext).show(mToken);
    }

    // ============================ 显示 ============================

    public void show() {
        if (mDig == null)
            return;
        mDig.show();
    }

    public void show(IBinder token) {
        if (mDig == null)
            return;
        mToken = token;
        if (mToken == null) {
            show();
            return;
        }
        Window win = mDig.getWindow();
        if (win == null) {
            show();
            return;
        }
        WindowManager.LayoutParams attr = win.getAttributes();
        attr.type = WindowManager.LayoutParams.TYPE_APPLICATION_ATTACHED_DIALOG;
        win.addFlags(WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE);
        attr.token = token;
        win.setAttributes(attr);
        mDig.show();
    }
}
