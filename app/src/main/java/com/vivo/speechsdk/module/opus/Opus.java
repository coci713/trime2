package com.vivo.speechsdk.module.opus;

/**
 * 复用本工程已随 vivo 语音 SDK aar 打包的 {@code libvopus_v5.so} 暴露的 Opus 编码 JNI 方法。
 *
 * <p>之所以能用「同名同包的 Java 类 + native 声明」直接链到 .so：.so 里的 JNI 函数命名遵循
 * 标准约定 {@code Java_com_vivo_speechsdk_module_opus_Opus_*}，本类 package/类名与之完全一致，
 * 且每个 native 方法不重载，ART 的短名回退就会把它们绑到 .so 里现成的实现。无需 NDK 重编原生库。
 *
 * <p>⚠️ 该方法每次 produce 的字节在裸 opus 之外还套了 vivo 自家的帧头（见 {@link #encode}），
 * 豆包 WS 协议要的是裸 opus 包，调用方需按 mode 剥掉前缀。
 */
public class Opus {
    /**
     * 用标准库名即可：已把 vivo SDK aar 的 classes.jar 里那份同名 Opus.class 剔除
     * （见 com.vivo.speechsdk.asr_tts_5.2.4.00_external_noopus.aar），APK 内
     * libvopus_v5.so 只有唯一来源 —— 我们 jniLibs 打包的这一份。
     *
     * <p>历史坑（2026-10-19）：vivo SDK 原版 aar 自带 com/vivo/speechsdk/module/opus/Opus.class，
     * D8 去重不报错但两份同名类同时进 dex，主 dex 里 vivo 的那份把我们的遮蔽了。
     * vivo 版方法签名不同：encode(long, short[], int, int)、initOpusEncoder(int) 相同、
     * destroyEncoder 返回 void。表现就是 initOpusEncoder 能跑通、encode 抛
     * NoSuchMethodError: encode(J[BII)[B —— 是「类里没这方法」而不是 native 绑定失败。
     */
    static {
        System.loadLibrary("vopus_v5");
    }

    /**
     * 创建 Opus 编码器。内部固定：mono / application=2049(OPUS_APPLICATION_AUDIO)。
     *
     * @param sampleRate 采样率（会作为 opus_encoder_create 的 Fs）
     * @return OpusEncoder*（jlong），失败为 0
     */
    public static native long initOpusEncoder(int sampleRate);

    /**
     * 编码一帧 PCM。
     *
     * <p>⚠️ 第二个参数必须是 {@code short[]}：libvopus_v5.so 的 JNI 实现用
     * {@code GetShortArrayElements} 读该数组。短名绑定只看函数名不看签名，
     * 若 Java 侧声明成 {@code byte[]} 仍能绑上，但调用时 ART 的 JNI 类型检查会
     * 直接 abort（"incompatible array type byte[] expected short[]"）导致进程闪退。
     *
     * @param handle    {@link #initOpusEncoder} 返回的句柄
     * @param pcm       16bit 小端 PCM 采样点（mono，每采样一个 short）
     * @param n         送 (采样点数 * 25)：内部 {@code frame_size = n/25}，即恰为采样点数
     * @param mode      2 → 返回 {@code [opus_len:2][opus...]}（2 字节长度前缀 + 裸 opus 包）
     * @return vivo 帧字节数组；失败可能返回 null 或长度<=2
     */
    public static native byte[] encode(long handle, short[] pcm, int n, int mode);

    /** 释放编码器。 */
    public static native int destroyEncoder(long handle);
}
