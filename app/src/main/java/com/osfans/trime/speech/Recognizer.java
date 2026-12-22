package com.osfans.trime.speech;

/**
 * Created by nirenr on 2018/11/30 0030.
 */

public interface Recognizer {
    public String zh_CN="zh_CN";
    public String zh_GD="zh_GD";
    public String en_GB="en_GB";

    public void startListening();
    public void startInputting();
    public void stop();
    public void cancel();
    public void destroy();
    public void updateUserData();
    public void setLanguage(String language);

    /**
     * 本次输入会话是否仍在进行（还没 stop/cancel/结束）。
     * Speech 用它区分「一句话的最终结果（可结束变灰）」和「长会话中某一 VAD 分段的
     * 中间结果（应保持正在听的红色，用户还在说）」。
     */
    default boolean isActive() {
        return false;
    }

    /**
     * 后台预热一条连接（键盘弹出 / 上一场结束后调用），让下次点击语音键时
     * 跳过 DNS+TCP+TLS+WS 握手。仅支持预热的引擎（豆包）实现，默认无操作。
     */
    default void prewarm() {
    }
}
