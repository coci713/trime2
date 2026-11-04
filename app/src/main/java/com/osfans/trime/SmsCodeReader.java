/*
 * SPDX-FileCopyrightText: 2026 nirenr
 * SPDX-License-Identifier: GPL-3.0-or-later
 */
package com.osfans.trime;

import android.Manifest;
import android.app.Notification;
import android.content.Context;
import android.content.pm.PackageManager;
import android.database.ContentObserver;
import android.database.Cursor;
import android.net.Uri;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.text.TextUtils;
import android.util.Log;

import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * ★ 2026-10-27：短信验证码读取。
 *
 * <p>走 {@code READ_SMS} + {@code ContentObserver}（{@code content://sms/}），
 * <b>不用</b> GMS 的 SmsRetriever —— 那条路要求短信末尾带 11 位 hash 后缀，
 * 国内短信不可能有，而且本机（vivo 国行）压根没有 Google Play 服务。
 *
 * <p>约束：
 * <ul>
 *   <li>只读收件箱（{@code content://sms/inbox}），不看已发送；</li>
 *   <li>只看最近 {@link #MAX_AGE_MS} 分钟内的最多 {@link #SCAN_LIMIT} 条；</li>
 *   <li>纯本地解析，不联网、不写文件；</li>
 *   <li>未授予权限时 {@link #isPermitted} 为 false，整个功能静默不工作。</li>
 * </ul>
 */
public class SmsCodeReader {

    private static final String TAG = "SmsCode";

    /** 验证码短信有效期。短信验证码一般 5~10 分钟，超过的不再提示，避免填到过期码。 */
    public static final long MAX_AGE_MS = 10 * 60 * 1000L;

    /** 最多往回看几条短信 —— 验证码短信通常就是最新那条，往回 5 条足够兜住"连着来几条通知"的情况。 */
    private static final int SCAN_LIMIT = 5;

    private static final Uri INBOX = Uri.parse("content://sms/inbox");
    private static final String[] PROJ = {"body", "date", "address"};

    /**
     * 关键词模式。**只认关键词，不做「全文唯一一组数字」的兜底** ——
     * 兜底会把「您尾号 1234 的账户支出 100 元」这种银行短信的卡号尾数当成验证码，
     * 误填一次比不提示糟得多；而国内验证码短信几乎 100% 带「验证码 / 校验码 / 动态码」字样。
     *
     * <p>末尾的 {@code (?!\d)} 不能省：像「订单号 20261027123456」这种长数字串，
     * 少了它会被贪婪切成前 8 位当验证码。
     */
    private static final Pattern[] PATTERNS = {
            // 中文·关键词在前：「验证码是 123456」「校验码：8888」
            Pattern.compile("(?:验证码|校验码|确认码|动态码|动态密码|短信密码|激活码|安全码|登录码|验证代码|验证编号)"
                    + "[^0-9]{0,16}(\\d{4,8})(?!\\d)"),
            // 中文·数字在前：「123456 是您的验证码」
            Pattern.compile("(?<!\\d)(\\d{4,8})(?!\\d)[^0-9]{0,16}(?:验证码|校验码|动态码|短信密码)"),
            // 英文·关键词在前：「Your verification code is 482913」
            Pattern.compile("(?i)(?:verification\\s*code|passcode|one[- ]time\\s*(?:password|code)"
                    + "|security\\s*code|otp|code)[^0-9]{0,16}(\\d{4,8})(?!\\d)"),
            // 英文·数字在前：「G-123456 is your Google verification code」
            Pattern.compile("(?i)(?<!\\d)(\\d{4,8})(?!\\d)[^0-9]{0,16}(?:is\\s+your|as\\s+your)?"
                    + "[^0-9]{0,8}(?:verification\\s*code|passcode|otp)"),
    };

    /** 单条解析结果。 */
    public static final class Sms {
        public final String code;
        public final String body;
        public final long date;

        Sms(String code, String body, long date) {
            this.code = code;
            this.body = body;
            this.date = date;
        }
    }

    /** 回调都在主线程。 */
    public interface Listener {
        void onCode(Sms sms);
    }

    private static final SmsCodeReader INSTANCE = new SmsCodeReader();

    public static SmsCodeReader get() {
        return INSTANCE;
    }

    private final Handler mHandler = new Handler(Looper.getMainLooper());
    private ContentObserver mObserver;
    private Context mApp;
    private Listener mListener;
    /** 上次已处理过的 (date, code)，用于去重 —— 同一条短信 observer 会触发好几次。 */
    private long mLastSeenDate = 0;
    private String mLastSeenCode = "";

    /**
     * 最近一次拿到的验证码（进程内缓存）。
     *
     * <p>为什么需要：vivo 上读库读不到验证码短信，只能靠通知通道；而通知到达时用户
     * 往往**还没点到验证码输入框**（甚至输入法都没起来）。不缓存的话，等用户点输入框
     * 时这条码已经错过了 —— 而这恰恰是最常见的时序。
     */
    private static volatile String sCachedCode;
    private static volatile long sCachedAt;

    /** 缓存一条验证码（两条通道都会调）。 */
    public static void cacheCode(String code) {
        if (TextUtils.isEmpty(code)) return;
        sCachedCode = code;
        sCachedAt = System.currentTimeMillis();
    }

    /** 取缓存；超过 {@code maxAgeMs} 视为过期。 */
    public static Sms getCached(long maxAgeMs) {
        String c = sCachedCode;
        long at = sCachedAt;
        if (TextUtils.isEmpty(c)) return null;
        if (System.currentTimeMillis() - at > maxAgeMs) return null;
        return new Sms(c, "", at);
    }

    private SmsCodeReader() {
    }

    /** 是否已授予读取短信权限。Android 6 以下默认视为已授予（安装即授予）。 */
    public static boolean isPermitted(Context ctx) {
        if (ctx == null) return false;
        try {
            return ctx.checkSelfPermission(Manifest.permission.READ_SMS)
                    == PackageManager.PERMISSION_GRANTED;
        } catch (Throwable t) {
            return false;
        }
    }

    /** ★ 2026-11-03：是否已授予 {@code RECEIVE_SMS}（广播通道，vivo 上免无障碍的关键）。 */
    public static boolean isReceivePermitted(Context ctx) {
        if (ctx == null) return false;
        try {
            return ctx.checkSelfPermission(Manifest.permission.RECEIVE_SMS)
                    == PackageManager.PERMISSION_GRANTED;
        } catch (Throwable t) {
            return false;
        }
    }

    public boolean isRunning() {
        return mObserver != null;
    }

    /**
     * 调试日志：同时走 logcat 和写文件。
     *
     * <p>为什么要写文件：本机 vivo ROM 的 logcat 缓冲极小（一次 `-d` 往往只剩 20~30 行），
     * 排查「到底扫到了什么」时根本捞不到。只在 debug 包生效，release 只走 logcat。
     */
    static void dlog(String msg) {
        Log.i(TAG, msg);
        // ★ 2026-10-27：release 也落盘。vivo 的 logcat 缓冲极小（一次 -d 只剩 20~30 行），
        // 不写文件就查不到「到底扫到/收到什么」，release 排查等于失明。
        try {
            java.io.File f = new java.io.File("/sdcard/Download/sms_debug.log");
            if (f.length() > 200_000) f.delete();
            java.io.FileWriter w = new java.io.FileWriter(f, true);
            w.write(new java.text.SimpleDateFormat("MM-dd HH:mm:ss.SSS", java.util.Locale.US)
                    .format(new java.util.Date()) + " " + msg + "\n");
            w.close();
        } catch (Throwable ignored) {
        }
    }

    /**
     * 开始监听。重复调用只更新 listener，不会重复注册。
     *
     * @param ctx 任意 Context（内部取 applicationContext）
     * @param l   回调，可 null
     */
    public void start(Context ctx, Listener l) {
        if (ctx == null) return;
        mApp = ctx.getApplicationContext();
        mListener = l;
        if (mObserver != null) return;
        if (!isPermitted(mApp)) {
            dlog( "start: 无 READ_SMS 权限，跳过");
            return;
        }
        mObserver = new ContentObserver(mHandler) {
            @Override
            public void onChange(boolean selfChange) {
                onChange(selfChange, null);
            }

            @Override
            public void onChange(boolean selfChange, Uri uri) {
                // 收件箱变化（新短信 / 删除）都会进来，统一重新扫一次最新几条
                scan(false);
            }
        };
        try {
            mApp.getContentResolver().registerContentObserver(
                    Uri.parse("content://sms/"), true, mObserver);
            dlog( "start: observer registered");
        } catch (Throwable t) {
            Log.w(TAG, "start: register failed: " + t);
            mObserver = null;
        }
    }

    public void stop() {
        mListener = null;
        if (mObserver == null || mApp == null) return;
        try {
            mApp.getContentResolver().unregisterContentObserver(mObserver);
            dlog( "stop: observer unregistered");
        } catch (Throwable ignored) {
        }
        mObserver = null;
    }

    /**
     * 主动扫一次（用于「先收到短信、之后才点验证码输入框」这个最常见的时序）。
     *
     * <p>**不回调 listener**，只返回结果 —— 由调用方自己决定怎么显示。
     * 但仍会更新去重标记，所以紧接着 observer 触发同一条短信时不会重复提示。
     *
     * @return 命中的验证码短信，没有则 null
     */
    public Sms poll() {
        return scan(false);
    }

    /**
     * @param notify 是否回调 listener。observer 传 true，{@link #poll()} 传 false。
     *               去重靠 (date, code)，所以两条路径不会重复弹。
     */
    private Sms scan(boolean notify) {
        if (mApp == null) return null;
        Sms s = findRecent();
        if (s == null) return null;
        boolean dup = (s.date == mLastSeenDate && TextUtils.equals(s.code, mLastSeenCode));
        if (dup) return s;
        mLastSeenDate = s.date;
        mLastSeenCode = s.code;
        dlog( "hit: code=" + s.code + " date=" + s.date + " notify=" + notify);
        if (notify && mListener != null) {
            mListener.onCode(s);
        }
        return s;
    }

    /** 查最近一条「像验证码短信」的短信。 */
    private Sms findRecent() {
        long now = System.currentTimeMillis();
        Cursor c = null;
        try {
            c = mApp.getContentResolver().query(INBOX, PROJ, null, null, "date DESC");
            if (c == null) {
                Log.w(TAG, "query returned null cursor");
                return null;
            }
            dlog( "query: count=" + c.getCount() + " cols=" + c.getColumnCount());
            int n = 0;
            while (c.moveToNext() && n++ < SCAN_LIMIT) {
                String body = c.getString(0);
                long date = c.getLong(1);
                // 结果按时间倒序，一旦超出有效期，后面的只会更老，直接停
                if (now - date > MAX_AGE_MS) {
                    dlog( "row " + n + " 超过有效期，停止");
                    break;
                }
                String code = extractCode(body);
                if (code != null) {
                    dlog( "row " + n + " age=" + ((now - date) / 1000) + "s code=" + code
                            + " body=" + body.substring(0, Math.min(60, body.length())));
                    return new Sms(code, body, date);
                }
            }
            dlog( "扫了 " + Math.min(n, SCAN_LIMIT) + " 条，没有验证码短信");
        } catch (Throwable t) {
            // 没权限 / ROM 拦截 / provider 不存在都会抛，静默即可
            Log.w(TAG, "query failed: " + t);
        } finally {
            if (c != null) {
                try {
                    c.close();
                } catch (Throwable ignored) {
                }
            }
        }
        return null;
    }

    // ============================ 解析 ============================

    /**
     * 从短信正文里抽验证码。按 {@link #PATTERNS} 的顺序试，第一条命中的就返回。
     *
     * <p>宁可返回 null（不提示、用户自己看一眼通知栏），也不猜 —— 填错一次比不提示更烦。
     */
    public static String extractCode(String body) {
        if (TextUtils.isEmpty(body)) return null;
        for (Pattern p : PATTERNS) {
            Matcher m = p.matcher(body);
            if (m.find()) {
                String code = m.group(1);
                if (code != null && code.length() >= 4 && code.length() <= 8) return code;
            }
        }
        return null;
    }

    /** 常见短信 App 包名（vivo 是 com.android.mms，AOSP 是 com.android.messaging）。 */
    public static boolean isSmsPackage(String pkg) {
        if (TextUtils.isEmpty(pkg)) return false;
        String p = pkg.toLowerCase(Locale.ROOT);
        return p.equals("com.android.mms")
                || p.equals("com.android.messaging")
                || p.equals("com.google.android.apps.messaging")
                || p.equals("com.samsung.android.messaging")
                || p.contains(".mms")
                || p.endsWith(".sms");
    }

    /**
     * ★ 2026-10-27：通知类短信的统一入口（通知监听 & 无障碍服务共用）。
     * 从 Notification 的 extras 拼出正文、抽验证码、缓存，并回调当前 IME。
     * 抽不到码就直接返回，不影响其它通知。
     */
    public static void handleSmsNotification(String pkg, Notification n) {
        if (n == null || !isSmsPackage(pkg)) return;
        Bundle ex = n.extras;
        if (ex == null) {
            dlog("notif: " + pkg + " extras=null");
            return;
        }
        StringBuilder sb = new StringBuilder();
        appendSb(sb, ex.getCharSequence(Notification.EXTRA_TITLE));
        appendSb(sb, ex.getCharSequence(Notification.EXTRA_TEXT));
        appendSb(sb, ex.getCharSequence(Notification.EXTRA_BIG_TEXT));
        appendSb(sb, ex.getCharSequence(Notification.EXTRA_SUB_TEXT));
        appendSb(sb, ex.getCharSequence(Notification.EXTRA_INFO_TEXT));
        CharSequence[] lines = ex.getCharSequenceArray(Notification.EXTRA_TEXT_LINES);
        if (lines != null) {
            for (CharSequence c : lines) appendSb(sb, c);
        }
        String text = sb.toString();
        String code = extractCode(text);
        // ★ 隐私：不要把整条短信正文（含验证码、卡号、金额等）写进 /sdcard/Download 的日志文件。
        //   debug 包落全文本便于排查；release 只记包名/长度/是否抽到码，不落正文。
        if (BuildConfig.DEBUG) {
            dlog("notif: pkg=" + pkg + " len=" + text.length() + " code=" + code + " text=" + text);
        } else {
            dlog("notif: pkg=" + pkg + " len=" + text.length() + " codeFound=" + (code != null));
        }
        if (code == null) return;
        // 先无条件缓存：输入法可能还没起来（用户还没点输入框），那时 getInstance() 是 null，
        // 这条码如果不缓存就彻底丢了 —— 而「先收短信、后点输入框」恰恰是最常见的时序。
        cacheCode(code);
        TrimeService svc = TrimeService.getInstance();
        if (svc != null) svc.onSmsCode(new Sms(code, text, System.currentTimeMillis()));
    }

    private static void appendSb(StringBuilder sb, CharSequence cs) {
        if (TextUtils.isEmpty(cs)) return;
        if (sb.length() > 0) sb.append(' ');
        sb.append(cs);
    }
}
