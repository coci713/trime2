/*
 * SPDX-FileCopyrightText: 2026 nirenr
 * SPDX-License-Identifier: GPL-3.0-or-later
 */
package com.osfans.trime;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.provider.Telephony;
import android.telephony.SmsMessage;

/**
 * ★ 2026-11-03：短信验证码的「广播」通道。
 *
 * <p>参照 CyIME（com.cyletix.cyime）的实现：清单注册 {@link Telephony.Sms.Intents#SMS_RECEIVED_ACTION}，
 * 系统投递 {@code SMS_RECEIVED} 广播时把短信正文直接放进 intent 的 PDUs，这里用
 * {@link Telephony.Sms.Intents#getMessagesFromIntent(Intent)} 取出来解析，<b>完全不经过
 * content://sms provider</b> —— 而 vivo 恰恰是在 provider 层对第三方隐藏验证码短信，
 * 所以 READ_SMS 那条路在 vivo 上读不到，广播这条路却可以。</p>
 *
 * <p>优点：<b>不需要无障碍服务</b>，也不需要通知监听；只要授予 {@code RECEIVE_SMS}
 * （运行时权限，系统弹框）就能收。短信一到就缓存，等用户点到验证码输入框时直接用，
 * 正好覆盖「先收短信、后点输入框」这个最常见的时序。</p>
 *
 * <p>权限门禁：没授予 {@code RECEIVE_SMS} 时系统根本不会把 {@code SMS_RECEIVED}
 * 投递给本 receiver，所以 {@link #onReceive} 里不需要重复判权限。</p>
 */
public class SmsCodeReceiver extends BroadcastReceiver {

    private static final String TAG = "SmsCode";

    @Override
    public void onReceive(Context context, Intent intent) {
        if (intent == null) return;
        if (!Telephony.Sms.Intents.SMS_RECEIVED_ACTION.equals(intent.getAction())) return;
        // ★ 2026-11-03：无条件入口日志 —— 区分「vivo 根本没投递广播」和「fill=false 静默返回」。
        //   只要这行出现，就说明系统把 SMS_RECEIVED 投给了我们（广播通道本身是通的）。
        SmsCodeReader.dlog("broadcast: action received, hasPdu=" + (intent.hasExtra("pdus")));
        // 设置里关了「验证码填充」就直接撤，不做无用功。
        // 防御：pref 读取走 LuaApplication.getInstance()，极端情况（进程刚起）可能未就绪，
        // 读不到就按默认开处理，别把码丢了。
        boolean fill = true;
        try {
            fill = KeyboardPrefs.smsCodeFill();
        } catch (Throwable t) {
            fill = true;
        }
        if (!fill) return;

        SmsMessage[] msgs;
        try {
            msgs = Telephony.Sms.Intents.getMessagesFromIntent(intent);
        } catch (Throwable t) {
            SmsCodeReader.dlog("broadcast: getMessagesFromIntent failed: " + t);
            return;
        }
        if (msgs == null || msgs.length == 0) return;

        StringBuilder sb = new StringBuilder();
        for (SmsMessage m : msgs) {
            if (m == null) continue;
            String b = m.getMessageBody();
            if (b != null) sb.append(b);
        }
        String body = sb.toString();
        String code = SmsCodeReader.extractCode(body);
        // ★ 隐私：不落正文（含验证码/卡号/金额），只记长度与是否抽到码
        SmsCodeReader.dlog("broadcast: len=" + body.length() + " codeFound=" + (code != null));
        if (code == null) return;

        // 先无条件缓存：输入法可能还没起来（用户还没点输入框），这条码不缓存就彻底丢了
        SmsCodeReader.cacheCode(code);
        TrimeService svc = TrimeService.getInstance();
        if (svc != null) {
            svc.onSmsCode(new SmsCodeReader.Sms(code, body, System.currentTimeMillis()));
        }
    }
}
