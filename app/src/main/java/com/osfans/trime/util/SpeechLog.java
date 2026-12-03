/*
 * Copyright (C) 2015-present, osfans
 * waxaca@163.com https://github.com/osfans
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 *
 * This program is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 * GNU General Public License for more details.
 *
 * You should have received a copy of the GNU General Public License
 * along with this program.  If not, see <https://www.gnu.org/licenses/>.
 */

package com.osfans.trime.util;

import android.util.Log;

/**
 * 语音链路调试日志：logcat + 落盘 {@code /sdcard/Download/speech_debug.log}。
 *
 * <p>为什么要落盘：本机 vivo ROM 把第三方应用的 logcat 全吞了
 * （{@code persist.sys.log.ctrl=no}，{@code adb logcat -b all -d} 里连一条本应用的日志都没有），
 * 排查「点了麦克风到底卡在哪一步」时等于失明。和 {@code SmsCodeReader.dlog} 同一套路。
 *
 * <p>⚠️ 只记「每场会话几行」的关键节点。**不要**在逐帧回调里调它 —— 每帧都开一次文件
 * 会把识别拖慢。
 */
public final class SpeechLog {
    private static final String TAG = "Speech";
    private static final String FILE = "/sdcard/Download/speech_debug.log";
    /** 超过这个大小就整个删掉重来（避免无限增长）。 */
    private static final long MAX_BYTES = 200_000;
    private static final Object LOCK = new Object();

    private SpeechLog() {
    }

    public static void i(String msg) {
        Log.i(TAG, msg);
        write(msg);
    }

    /** 出错路径：logcat 用 E 级别，文件里也标出来，方便一眼定位。 */
    public static void e(String msg) {
        Log.e(TAG, msg);
        write("E " + msg);
    }

    private static void write(String msg) {
        try {
            synchronized (LOCK) {
                java.io.File f = new java.io.File(FILE);
                if (f.length() > MAX_BYTES) f.delete();
                java.io.FileWriter w = new java.io.FileWriter(f, true);
                w.write(new java.text.SimpleDateFormat("MM-dd HH:mm:ss.SSS", java.util.Locale.US)
                        .format(new java.util.Date())
                        + " [" + Thread.currentThread().getName() + "] " + msg + "\n");
                w.close();
            }
        } catch (Throwable ignored) {
        }
    }
}
