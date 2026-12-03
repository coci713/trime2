package com.osfans.trime.speech;

/**
 * Created by nirenr on 2018/11/30 0030.
 */

public interface RecognizerListener {
    public void onReady();
    public void onBegin();
    public void onEnd();
    /** ★ 2026-10-12：说话过程中的「中间结果」，用来实时显示，让用户看到输入状态 */
    public void onPartial(String text);
    public void onResult(String text);
    public void onError(String msg);

    /** ★ 2026-11-22：录音中的音量等级（0..1），给波形指示条用。默认空实现，不影响其他引擎。 */
    default void onAudioLevel(float level) { }
}
