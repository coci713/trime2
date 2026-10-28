/*
 * SPDX-FileCopyrightText: 2026 nirenr
 * SPDX-License-Identifier: GPL-3.0-or-later
 */
package com.osfans.trime;

import android.accessibilityservice.AccessibilityService;
import android.accessibilityservice.AccessibilityServiceInfo;
import android.app.Notification;
import android.content.Context;
import android.os.Build;
import android.provider.Settings;
import android.view.accessibility.AccessibilityEvent;

/**
 * ★ 2026-10-27：短信验证码的**第三条通道** —— 无障碍服务（AccessibilityService）。
 *
 * <p>为什么需要它：本机 vivo（OriginOS）会静默杀掉 {@link SmsNotificationListener}（通知监听服务），
 * 且 `requestRebind` 在 vivo 上基本无效，导致验证码功能反复失效。实测同机的豆包输入法并不声明
 * {@code BIND_NOTIFICATION_LISTENER_SERVICE}，而是用 AccessibilityService 监听通知事件来抓码 ——
 * 无障碍服务由系统无障碍子系统托管，**比通知监听服务难杀得多**，是这台机器上真正稳的通道。
 *
 * <p>仅监听 {@link AccessibilityEvent#TYPE_NOTIFICATION_STATE_CHANGED} 事件，从通知 extras 抽验证码，
 * 走与通知监听完全相同的 {@link SmsCodeReader#handleSmsNotification} 逻辑（含进程内缓存）。
 * 不需要 {@code READ_SMS} 权限，但需要用户在系统「设置 → 无障碍」里手动开启本服务。
 */
public class SmsAccessibilityService extends AccessibilityService {

    @Override
    public void onServiceConnected() {
        super.onServiceConnected();
        AccessibilityServiceInfo info = new AccessibilityServiceInfo();
        info.eventTypes = AccessibilityEvent.TYPE_NOTIFICATION_STATE_CHANGED;
        info.feedbackType = AccessibilityServiceInfo.FEEDBACK_GENERIC;
        info.notificationTimeout = 100;
        info.flags = AccessibilityServiceInfo.DEFAULT;
        setServiceInfo(info);
        SmsCodeReader.dlog("a11y: connected");
    }

    @Override
    public void onAccessibilityEvent(AccessibilityEvent event) {
        if (event == null) return;
        if (event.getEventType() != AccessibilityEvent.TYPE_NOTIFICATION_STATE_CHANGED) return;
        CharSequence pkg = event.getPackageName();
        Object data = event.getParcelableData();
        if (!(data instanceof Notification)) return;
        SmsCodeReader.handleSmsNotification(pkg == null ? null : pkg.toString(), (Notification) data);
    }

    @Override
    public void onInterrupt() {
        // 无障碍服务被打断时无需处理
    }

    /** 用户是否在系统「设置 → 无障碍」里开启了本服务。 */
    public static boolean isEnabled(Context ctx) {
        if (ctx == null) return false;
        try {
            String flat = Settings.Secure.getString(ctx.getContentResolver(),
                    Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES);
            return flat != null && flat.contains(ctx.getPackageName());
        } catch (Throwable t) {
            return false;
        }
    }
}
