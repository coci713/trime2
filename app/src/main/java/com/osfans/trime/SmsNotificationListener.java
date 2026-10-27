/*
 * SPDX-FileCopyrightText: 2026 nirenr
 * SPDX-License-Identifier: GPL-3.0-or-later
 */
package com.osfans.trime;

import android.app.Notification;
import android.content.ComponentName;
import android.content.Context;
import android.os.Build;
import android.os.Bundle;
import android.provider.Settings;
import android.service.notification.NotificationListenerService;
import android.service.notification.StatusBarNotification;
import android.text.TextUtils;

import java.util.Locale;

/**
 * ★ 2026-10-27：短信验证码的**第二条通道** —— 通知监听。
 *
 * <p>为什么需要它：本机 vivo（OriginOS）在短信 provider 层面对第三方应用做了过滤。
 * 实测同样的 `content://sms/inbox` 查询：
 * <ul>
 *   <li>adb shell（uid 2000）拿到 <b>3757</b> 条；</li>
 *   <li>本应用（uid 10424，`READ_SMS` granted、appops allow）只拿到 <b>3725</b> 条，
 *       缺的 32 条正是所有含验证码的短信。</li>
 * </ul>
 * 把系统设置里的 {@code verify_code_protected_enable} 改成 0、force-stop 短信 App、
 * 甚至重启整机之后依然是 3725 —— 说明这层过滤跟那个开关无关，改不动。
 *
 * <p>所以改成「谁先拿到算谁」：能读库就读库（其它 ROM 上仍然有效），读不到就靠通知。
 * 通知里通常带完整正文（`EXTRA_TEXT` / `EXTRA_BIG_TEXT`），够抽验证码了。
 *
 * <p>需要用户在系统里授予「通知使用权」（{@code BIND_NOTIFICATION_LISTENER_SERVICE}），
 * 入口见设置页「短信验证码 → 通知使用权」。
 */
public class SmsNotificationListener extends NotificationListenerService {

    /**
     * 监听是否真的连上了系统。设置里「已授权」≠ 实际活着 —— vivo 会静默杀掉监听且不重连，
     * 所以必须单独记一个「真连上」的标志，供 {@link TrimeService} 自检。
     */
    public static volatile boolean sConnected = false;

    /** 常见的短信应用包名（vivo 是 com.android.mms，AOSP 是 com.android.messaging）。 */
    private static boolean isSmsPackage(String pkg) {
        if (pkg == null) return false;
        String p = pkg.toLowerCase(Locale.ROOT);
        return p.equals("com.android.mms")
                || p.equals("com.android.messaging")
                || p.equals("com.google.android.apps.messaging")
                || p.equals("com.samsung.android.messaging")
                || p.contains(".mms")
                || p.endsWith(".sms");
    }

    /** 是否已授予「通知使用权」。 */
    public static boolean isEnabled(Context ctx) {
        if (ctx == null) return false;
        try {
            String flat = Settings.Secure.getString(ctx.getContentResolver(),
                    "enabled_notification_listeners");
            return flat != null && flat.contains(ctx.getPackageName());
        } catch (Throwable t) {
            return false;
        }
    }

    @Override
    public void onListenerConnected() {
        super.onListenerConnected();
        sConnected = true;
        // 有了这行日志就能确定「通知使用权到底有没有真的生效」——
        // 本机实测 adb 直接写 settings 改 enabled_notification_listeners 是**无效**的
        //（dumpsys 的 "Has user set" 里不会出现本应用），必须让用户在系统 UI 里手动勾选。
        SmsCodeReader.dlog("listener: connected");
    }

    @Override
    public void onListenerDisconnected() {
        super.onListenerDisconnected();
        sConnected = false;
        SmsCodeReader.dlog("listener: disconnected");
        // ★ vivo 会在不影响「已授权」状态的情况下静默断开监听。断开瞬间就请求系统重绑，
        // 多数情况下能自愈，避免用户下次收验证码时功能悄悄失效。
        reconnect(this);
    }

    /** 监听当前是否真的连着系统（区别于「设置里授权了」）。 */
    public static boolean isConnected() {
        return sConnected;
    }

    /**
     * best-effort 自愈：请求系统把本监听重新绑回来。被 vivo 静默断开后调用最合适。
     * （{@link NotificationListenerService#requestRebind} 从 API 24 起可用。）
     */
    public static void reconnect(Context ctx) {
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N && ctx != null) {
                requestRebind(new ComponentName(ctx, SmsNotificationListener.class));
            }
        } catch (Throwable ignored) {
        }
    }

    @Override
    public void onNotificationPosted(StatusBarNotification sbn) {
        if (sbn == null || sbn.getNotification() == null) return;
        String pkg = sbn.getPackageName();
        if (!isSmsPackage(pkg)) return;

        Bundle ex = sbn.getNotification().extras;
        if (ex == null) {
            SmsCodeReader.dlog("notif: " + pkg + " extras=null");
            return;
        }
        // 把通知里所有可能承载正文的字段拼起来（不同 ROM 放的位置不一样）
        StringBuilder sb = new StringBuilder();
        append(sb, ex.getCharSequence(Notification.EXTRA_TITLE));
        append(sb, ex.getCharSequence(Notification.EXTRA_TEXT));
        append(sb, ex.getCharSequence(Notification.EXTRA_BIG_TEXT));
        append(sb, ex.getCharSequence(Notification.EXTRA_SUB_TEXT));
        append(sb, ex.getCharSequence(Notification.EXTRA_INFO_TEXT));
        CharSequence[] lines = ex.getCharSequenceArray(Notification.EXTRA_TEXT_LINES);
        if (lines != null) {
            for (CharSequence c : lines) append(sb, c);
        }
        String text = sb.toString();
        SmsCodeReader.dlog("notif: pkg=" + pkg + " text=" + text);

        String code = SmsCodeReader.extractCode(text);
        if (code == null) return;
        // 先无条件缓存：输入法可能还没起来（用户还没点输入框），那时 getInstance() 是 null，
        // 这条码如果不缓存就彻底丢了 —— 而「先收短信、后点输入框」恰恰是最常见的时序。
        SmsCodeReader.cacheCode(code);
        TrimeService svc = TrimeService.getInstance();
        if (svc != null) svc.onSmsCode(new SmsCodeReader.Sms(code, text, System.currentTimeMillis()));
    }

    private static void append(StringBuilder sb, CharSequence cs) {
        if (TextUtils.isEmpty(cs)) return;
        if (sb.length() > 0) sb.append(' ');
        sb.append(cs);
    }
}
