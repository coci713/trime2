/*
 * SPDX-FileCopyrightText: 2026 nirenr
 * SPDX-License-Identifier: GPL-3.0-or-later
 */
package com.osfans.trime;

import android.Manifest;
import android.app.Activity;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.provider.Settings;
import android.widget.Toast;

/**
 * ★ 2026-10-27：透明中转页，专门用来在「输入法（Service）里」弹系统权限框。
 *
 * <p>输入法本身是 Service，没有 {@code requestPermissions}，但验证码功能又必须在
 * 用户正打验证码的那一刻才好引导授权 —— 所以用这个几乎不可见的 Activity 中转：
 * 键盘上点「开启验证码填充」→ 启动本页 → 立刻弹系统权限框 → 出结果就 finish。
 *
 * <p>拒绝且勾了「不再询问」时，直接跳本应用的权限设置页，免得用户反复点没反应。
 */
public class SmsPermissionActivity extends Activity {

    private static final int REQ = 0x5C01;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.M) {
            // 6.0 以下安装即授予，不用弹
            Toast.makeText(this, "已具备读取短信权限", Toast.LENGTH_SHORT).show();
            finish();
            return;
        }
        if (SmsCodeReader.isPermitted(this)) {
            Toast.makeText(this, "已开启验证码读取", Toast.LENGTH_SHORT).show();
            finish();
            return;
        }
        try {
            requestPermissions(new String[]{Manifest.permission.READ_SMS}, REQ);
        } catch (Throwable t) {
            finish();
        }
    }

    @Override
    public void onRequestPermissionsResult(int requestCode, String[] permissions, int[] grantResults) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults);
        if (requestCode != REQ) return;
        boolean ok = grantResults.length > 0 && grantResults[0] == PackageManager.PERMISSION_GRANTED;
        if (ok) {
            Toast.makeText(this, "已开启验证码读取", Toast.LENGTH_SHORT).show();
            // 立刻把监听挂上，不用等下次切输入框
            SmsCodeReader.get().start(this, sms -> {
                TrimeService svc = TrimeService.getInstance();
                if (svc != null) svc.onSmsCode(sms);
            });
            // 授权之前就收到的验证码（用户往往先看短信再授权）也要能立刻用上
            SmsCodeReader.Sms hit = SmsCodeReader.get().poll();
            TrimeService svc = TrimeService.getInstance();
            if (hit != null && svc != null) svc.onSmsCode(hit);
        } else {
            Toast.makeText(this, "未授予读取短信权限，验证码功能不可用", Toast.LENGTH_LONG).show();
            // 勾了「不再询问」⇒ 系统不会再弹，只能去设置页手动开
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M
                    && !shouldShowRequestPermissionRationale(Manifest.permission.READ_SMS)) {
                try {
                    startActivity(new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                            Uri.fromParts("package", getPackageName(), null)));
                } catch (Throwable ignored) {
                }
            }
        }
        finish();
    }
}
