package com.osfans.trime.speech;

import android.view.inputmethod.InputConnection;
import android.text.TextUtils;
import android.util.Log;

import com.osfans.trime.util.Function;
import com.osfans.trime.TrimeService;
import com.osfans.trime.util.SpeechLog;

/**
 * 语音「智能整理 / 撤销」切换的状态管理。
 *
 * <p>用户确认的方案（2026-11-22）：语音上屏后若开启了自动润色，立即请求豆包整理并
 * **整段替换**原文；此后语音键上滑=再润色（redo）、下滑=撤销回原文（undo）。
 * 切换只针对最近一段语音，且仅在「刚上屏的那段文字还在输入框里、没被用户改动」时生效。
 *
 * <p>文本替换用 {@link InputConnection#deleteSurroundingText(int, int)} +
 * {@link InputConnection#commitText(CharSequence, int)}。替换前先用
 * {@code getTextBeforeCursor} 校验结尾确实是当前文本 —— 用户要是已经继续打字或删改，
 * 就不动输入框，宁可不切换也别破坏用户内容。
 */
public final class VoicePolishManager {
    private static final String TAG = "VoicePolish";

    /** 当前展示在输入框里的文本（原文或润色版）。 */
    private String mCurrent = "";
    /** 最近一段语音的原文。 */
    private String mOriginal = "";
    /** 最近一段语音的润色版（null = 还没润色成功）。 */
    private String mPolished = null;
    /** 是否正在请求润色（防重复点击）。 */
    private volatile boolean mBusy = false;

    /** 润色网络客户端（懒加载）。 */
    private DoubaoPolish mPolish;

    /** 开关：是否启用语音自动润色。 */
    private boolean enabled(TrimeService svc) {
        try {
            // ★ 2026-11-22：默认开启（对齐豆包输入法自身行为）。
            return Function.getPref(svc).getBoolean("voice_auto_polish", true);
        } catch (Throwable t) {
            return false;
        }
    }

    /** 语音整段上屏后调用：记录原文，并在开关打开时发起润色。 */
    public void onVoiceCommitted(final TrimeService svc, final String text) {
        SpeechLog.i(TAG + " onVoiceCommitted len=" + (text == null ? 0 : text.length())
                + " enabled=" + enabled(svc) + " text=" + (text == null ? "" : text));
        if (TextUtils.isEmpty(text)) return;
        mOriginal = text;
        mCurrent = text;
        mPolished = null;
        if (!enabled(svc)) return;
        requestPolish(svc);
    }

    /** 发起一次润色请求。 */
    public void requestPolish(final TrimeService svc) {
        if (mBusy || TextUtils.isEmpty(mOriginal)) return;
        mBusy = true;
        SpeechLog.i(TAG + " request polish for " + mOriginal.length() + " chars");
        if (mPolish == null) mPolish = new DoubaoPolish(svc);
        mPolish.polishAsync(mOriginal, (result, error) -> {
            mBusy = false;
            if (result != null && !result.trim().isEmpty() && !result.trim().equals(mOriginal)) {
                mPolished = result.trim();
                // 只有当前还显示原文时才自动替换（用户可能已经手动撤销/改过）
                if (mCurrent.equals(mOriginal)) {
                    replaceCurrent(svc, mPolished);
                }
            } else {
                SpeechLog.i(TAG + " polish returned no change / error: " + error);
            }
        });
    }

    /** 上滑：润色。已有润色版就直接切过去，否则重新请求。 */
    public void redo(TrimeService svc) {
        if (!enabled(svc)) return;
        if (mPolished != null && !mCurrent.equals(mPolished)) {
            replaceCurrent(svc, mPolished);
        } else if (mPolished == null) {
            requestPolish(svc);
        }
    }

    /** 下滑：撤销回原文。 */
    public void undo(TrimeService svc) {
        if (TextUtils.isEmpty(mOriginal)) return;
        if (!mCurrent.equals(mOriginal)) replaceCurrent(svc, mOriginal);
    }

    /** 当前是否处于「有润色版可切到」的状态（给 UI 用）。 */
    public boolean hasPolished() {
        return mPolished != null && !mPolished.isEmpty();
    }

    public boolean isBusy() {
        return mBusy;
    }

    /** 把输入框里刚上屏的整段文字替换成 newText。校验失败就不动。 */
    private void replaceCurrent(TrimeService svc, String newText) {
        InputConnection ic = svc.getCurrentInputConnection();
        if (ic == null) {
            SpeechLog.i(TAG + " replace skipped: no InputConnection");
            return;
        }
        int len = mCurrent.length();
        if (len <= 0) return;
        CharSequence before = ic.getTextBeforeCursor(len + 8, 0);
        if (before == null || !before.toString().endsWith(mCurrent)) {
            // 用户已经改动/发送了这段文字 ⇒ 放弃切换，绝不破坏内容
            SpeechLog.i(TAG + " replace skipped: text changed by user. before="
                    + (before == null ? "null" : before.toString()));
            return;
        }
        ic.deleteSurroundingText(len, 0);
        ic.commitText(newText, 1);
        SpeechLog.i(TAG + " replaced " + len + " -> " + newText.length() + " chars");
        mCurrent = newText;
    }

    /** 开新一场语音会话时清掉上一场的原文/润色版。 */
    public void reset() {
        mOriginal = "";
        mCurrent = "";
        mPolished = null;
        mBusy = false;
    }
}
