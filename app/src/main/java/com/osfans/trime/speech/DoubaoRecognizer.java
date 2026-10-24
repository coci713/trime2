package com.osfans.trime.speech;

import android.media.AudioFormat;
import android.media.AudioRecord;
import android.media.MediaRecorder;
import android.util.Base64;
import android.util.Log;

import com.osfans.trime.TrimeService;
import com.osfans.trime.util.Function;
import com.vivo.speechsdk.module.opus.Opus;

import org.json.JSONObject;

import java.util.Arrays;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.Socket;
import java.net.URL;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.HashMap;
import java.util.Map;
import java.util.UUID;
import java.util.zip.GZIPOutputStream;

import javax.crypto.Cipher;
import javax.crypto.spec.IvParameterSpec;
import javax.crypto.spec.SecretKeySpec;
import javax.net.ssl.SSLSocket;
import javax.net.ssl.SSLSocketFactory;

/**
 * 非官方「豆包输入法」流式语音识别客户端（免费，无需火山引擎付费 token）。
 *
 * <p>协议逆向自 fcitx5-vinput 的 provider.doubaoime.streaming（entry.py，本仓库权威参考），
 * 复用豆包输入法 Android App 内部的 ASR 通道：
 * <ul>
 *   <li>端点：wss://frontier-audio-ime-ws.doubao.com/ocean/api/v1/ws</li>
 *   <li>鉴权：先匿名注册设备（log.snssdk.com），用 ttEncrypt 加密上报，拿到 device_id / install_id；
 *       AppKey 为公开常量 "OrnqKvSSrs"（aid=401734）</li>
 *   <li>报文：WebSocket 二进制帧 + 手写 protobuf-like（sami）编码</li>
 *   <li>音频：16k / mono / 16bit 小端 PCM，经工程内置 libvopus_v5.so 编为 Opus
 *       （format="speech_opus"，豆包输入法默认编码；裸 PCM 服务端不转录）</li>
 * </ul>
 *
 * <p>所有网络与音频操作只用 Android 自带 API，零外部依赖。
 */
public class DoubaoRecognizer implements Recognizer {
    private static final String TAG = "DoubaoRecognizer";

    private static final String WS_HOST = "frontier-audio-ime-ws.doubao.com";
    private static final String WS_PATH = "/ocean/api/v1/ws";
    private static final String REGISTER_URL = "https://log.snssdk.com/service/2/device_register/";

    // 公开常量（与豆包输入法 App 一致，aid=401734）
    private static final String APP_KEY = "OrnqKvSSrs";
    private static final String AID = "401734";
    private static final String PACKAGE = "com.bytedance.android.doubaoime";

    private static final int SAMPLE_RATE = 16000;
    private static final int CHANNELS = 1;
    // 20ms PCM @16k/mono/16bit = 16000 * 0.02 * 2 = 640 字节（协议允许 pcm 用 10 的倍数 ms）
    private static final int CHUNK = 640;
    private static final String AUDIO_FORMAT = "speech_opus"; // 豆包输入法默认编码（音频需 Opus）
    /** 详细日志开关（帧收发 + 每个 interim 结果 + 所有事件 payload）：默认关。
     *  音频 50 帧/秒、interim 每秒十几条，全开会把 logcat 刷爆、白耗电；
     *  排查协议问题时临时改 true。生命周期事件与失败事件不受此开关影响，永远打印。 */
    private static final boolean DEBUG_FRAME_LOG = false;

    private final TrimeService mService;
    private final RecognizerListener mListener;
    private final SecureRandom mRandom = new SecureRandom();

    private volatile boolean mRunning = false;
    private volatile boolean mStopped = false;
    private SSLSocket mSocket;
    private OutputStream mOut;
    private AudioRecord mRecorder;
    private Thread mRecvThread;
    private Thread mRecThread;
    private final Object mSendLock = new Object();
    /** 保护 Opus 编码器句柄：录音线程 encode 与 cleanup 的 destroyEncoder 必须互斥，
     *  否则取消/重开语音时会在 native 层 use-after-free（SIGSEGV，进程闪退，
     *  Java 侧 catch(Throwable) 拦不住）。 */
    private final Object mOpusLock = new Object();

    private String mTaskId = UUID.randomUUID().toString();
    private int mSeq = 0;
    private long mOpusEnc = 0; // libvopus_v5.so 的 Opus 编码器句柄，0=未初始化/不可用
    private int mOpusFrames = 0;
    private long mAudioFrames = 0;
    private long mAudioBytes = 0;

    private boolean mTaskStarted = false;
    private boolean mSessionStarted = false;
    private boolean mSessionFinished = false;
    private boolean mTaskFinished = false;
    private boolean mGotFinal = false; // 已收到最终识别文本（AsrResponse is_final / stream_asr_finish）
    // 会话内去重：服务端按二遍/三遍识别流程会把同一句 final 重发多次（实测同句连发 4 次），
    // 每次回调 onResult 都会 commit 上屏 → 屏幕出现多遍。同文本只回调第一次。
    private String mLastFinal = null;
    private String mLastPartial = null;
    // ★ 2026-10-19 重写提交策略（旧 500ms 合并方案会导致重复上屏）：
    // 服务端二遍/三遍修正版常在首版 final 之后 ~1.4s 才到（实测），旧方案先用
    // 500ms 定时器把首版提交上屏，修正版到达时已提交的文本撤不回 ⇒ 整句重复。
    // 新方案：会话进行中 final **只进 pending + 实时预编辑预览**（onPartial），
    // 会话收尾时（finishSession 等 FinishSession/FinishTask 握手 + 静默等修正版
    // 到齐）由 flushPendingFinal() **只提交最新版一次**，结构上不可能重复。
    private String mCommitted = null;
    private String mPendingFinal = null;
    // ★★ 2026-10-24 分段累积（修「说两段话只留下最后一段」）：
    //   豆包是按 **VAD 分段**返回结果的 —— 每段 final 只含该段文字，不是整场累积。
    //   原来 mPendingFinal 直接被每段覆盖 ⇒ 长口述里前面的段落全丢。
    //   （以前只在键盘上方浮条预览、且一次性提交最后一段，用户看不到所以没暴露；
    //     改成实时上屏后立刻显现。）
    //   mSegDone = 已封存的段落（拼接后的完整前缀）；mCurSeg = 当前正在识别的这一段。
    //   mPendingFinal 恒等于 mSegDone + mCurSeg，即「这一场语音到目前为止的全部文字」。
    private String mSegDone = "";
    private String mCurSeg = null;
    private boolean mCancelled = false; // cancel() 置位：不提交 pending 结果
    private boolean mFinishSent = false;
    // ★ 2026-10-19：会话代际。每次 startInputting() 自增；旧会话的后台线程在
    //   finally 里发现自己的 gen 已过期 ⇒ 跳过 cleanup()/onEnd()，绝不碰新会话
    //   的 socket/recorder（否则「再点一次麦克风」会被旧线程当场掐死）。
    private final java.util.concurrent.atomic.AtomicInteger mGen =
            new java.util.concurrent.atomic.AtomicInteger(0);
    /** 最后一次收到新 final 的时间（**收尾时等修正版**用）；0=本会话还没出过结果。 */
    private long mLastFinalAt = 0;
    /** 最后一次收到**任意**结果帧（final 或 interim）的时间（自动收尾计时用）。
     *  ★ 2026-10-21：原来只用 mLastFinalAt 判静默，而「停顿后继续说话」先到的是 interim
     *  （is_interim=true），它不刷新 final 计时 ⇒ 用户停 1s 再接着说，仍在旧计时到点时
     *  被掐断。现在 interim 也刷新，才算真正「停嘴」。 */
    private long mLastActivityAt = 0;
    /** 末次结果后静默多久自动收尾会话（用户停嘴不再说）⇒ 图标回灰、下次点击即新会话。
     *  ★ 2026-10-21：1.5s → 3.0s。豆包服务端 VAD 在停顿约 1s 就会吐 final，1.5s 判定
     *  等于「中途换一口气就被结束」；3s 给自然停顿留余量（代价：真说完后上屏多等 ~1.5s）。 */
    private static final long FINAL_IDLE_MS = 3000;
    /** 单场会话时长上限 = **服务端**的硬限制（60s），不是本地随意定的。
     *  ⚠️ 别想着「还在出结果就本地顺延」：豆包服务端到 60s 就不再回任何结果，
     *  本地顺延只会让图标一直红着空等。到点必须收尾，用户再点一次就是新会话。 */
    private static final long MAX_SESSION_MS = 60_000;

    public DoubaoRecognizer(TrimeService service, RecognizerListener listener) {
        mService = service;
        mListener = listener;
    }

    // ---------------- Recognizer 接口 ----------------
    @Override
    public void startListening() {
        startInputting();
    }

    @Override
    public void startInputting() {
        if (mRunning) return;
        // 新会话代际：旧线程的 finally 由此判过期，不会清理/回调到这一场
        mGen.incrementAndGet();
        mRunning = true;
        mStopped = false;
        new Thread(this::run, "DoubaoASR").start();
    }

    @Override
    public void stop() {
        Log.i(TAG, "stop");
        // 只置标志！绝不能在 UI 线程写 socket：本方法由 KeyView.onClick → Speech.stop
        // 在主线程调用，sendEvent→sendFrame 的 socket 写会抛 NetworkOnMainThreadException，
        // 导致 FinishSession 发不出去、服务端不结束会话、永远不返回识别结果。
        // 真正的 FinishSession/FinishTask 交给后台 run() 线程经 finishSession() 完成。
        mStopped = true;
    }

    @Override
    public void cancel() {
        Log.i(TAG, "cancel");
        mStopped = true;
        mRunning = false;
        mCancelled = true; // 用户主动取消：不提交 pending 的识别结果
        cleanup();
        // 用户主动取消：不弹错误提示，界面复位由 Speech.cancel() 负责
    }

    @Override
    public void destroy() {
        mRunning = false;
        cleanup();
    }

    @Override
    public void updateUserData() {
    }

    @Override
    public boolean isActive() {
        // 会话进行中（录音/WS 都还活着）： Speech.onResult 据此保持「正在听」红色，
        // 而不是每出一个 VAD 分段结果就回灰 —— 用户按住不放连续说时要全程红。
        return mRunning && !mStopped && !mCancelled;
    }

    @Override
    public void setLanguage(String language) {
    }

    // ---------------- 主流程 ----------------
    private void run() {
        final int gen = mGen.get(); // 本场会话代际（restart 后旧线程由此判过期）
        SSLSocket mySocket = null; // 本场 socket（stale 收尾时关旧场，防 fd 泄漏）
        try {
            // ★ per-session 状态全部重置：旧逻辑只重置了去重字段，mFinishSent /
            //   mTaskStarted/mSessionStarted/mSessionFinished/mTaskFinished/mGotFinal
            //   都是实例字段且从不复位 ⇒ 第二次会话的 FinishSession 直接不发
            //   （mFinishSent=true），waitFlag 又秒过，表现就是「第二次语音没反应」。
            mLastFinal = null; // 新会话重置去重记录（跨会话说同一句话应正常上屏）
            mLastPartial = null;
            mCommitted = null;
            mPendingFinal = null;
            mSegDone = "";
            mCurSeg = null;
            mCancelled = false;
            mFinishSent = false;
            mTaskStarted = false;
            mSessionStarted = false;
            mSessionFinished = false;
            mTaskFinished = false;
            mGotFinal = false;
            mLastFinalAt = 0;
            mLastActivityAt = 0;
            mOpusFrames = 0;
            mAudioFrames = 0;
            mAudioBytes = 0;
            mSeq = 0;
            mTaskId = UUID.randomUUID().toString(); // 每场会话一个独立 taskId
            Identity id = ensureIdentity();
            Log.i(TAG, "identity did=" + id.deviceId + " iid=" + id.installId);
            connect(id, gen);
            mySocket = mSocket; // 本场 socket（stale 收尾时关旧场，防 fd 泄漏）
            sendEvent("StartTask", null);
            waitFlag(gen, () -> mTaskStarted, 10000);
            if (stale(gen)) return; // 会话已被取消/重启：别再往下起录音、发事件
            String sessionPayload = buildSessionPayload(id);
            Log.i(TAG, "StartSession payload=" + sessionPayload);
            sendEvent("StartSession", sessionPayload);
            waitFlag(gen, () -> mSessionStarted, 10000);
            if (stale(gen)) return;
            post(() -> mListener.onReady());
            // 采集起不来（无权限/初始化失败）⇒ 直接收尾：onError 已提示用户，
            // 别再白等 StartTask/StartSession 的 10s+10s 超时和 finishSession 的握手。
            if (!startRecording(gen)) return;
            long t0 = System.currentTimeMillis();
            long deadline = t0 + MAX_SESSION_MS; // 服务端 60s 硬上限，到点必须收尾
            while (mRunning && !mStopped && !mSessionFinished && !mCancelled
                    && System.currentTimeMillis() < deadline) {
                Thread.sleep(100);
                // ★ 末次结果后静默 3s 自动收尾：用户停嘴即结束（final **或** interim
                //   到达都会刷新计时，中途换气不会误判），不必等到服务端 60s 上限。
                //   结束后 onEnd → 图标回灰，再点即新会话。
                if (mGotFinal && mLastActivityAt > 0
                        && System.currentTimeMillis() - mLastActivityAt > FINAL_IDLE_MS) {
                    Log.i(TAG, "idle after final result, finishing session");
                    break;
                }
            }
            finishSession(gen);
        } catch (Throwable e) {
            if (stale(gen)) {
                // 取消/重启导致的异常是正常收尾，不弹错误提示
                Log.i(TAG, "run aborted (cancelled/restarted): " + e);
            } else {
                Log.e(TAG, "run error", e);
                post(() -> mListener.onError(e == null ? "未知错误" : String.valueOf(e.getMessage())));
            }
        } finally {
            Log.i(TAG, "session done: audioFrames=" + mAudioFrames + " audioBytes=" + mAudioBytes
                    + " taskStarted=" + mTaskStarted + " sessionStarted=" + mSessionStarted
                    + " sessionFinished=" + mSessionFinished + " taskFinished=" + mTaskFinished);
            if (mGen.get() != gen) {
                // 本场已被 restart/cancel 取代：旧线程绝不 cleanup、绝不发 onEnd，
                // 否则会关掉新会话的 socket/recorder、把状态打回 STATE_DONE。
                // 但本场自己的 socket 要关掉（cancel 路径下 cleanup 已关过，幂等）；
                // 防御「非 cancel 途径的 restart」泄漏 fd + 旧 recvLoop 永远阻塞。
                Log.i(TAG, "stale session gen=" + gen + " < current=" + mGen.get() + ", skip cleanup/onEnd");
                closeQuietly(mySocket);
                return;
            }
            cleanup();
            post(() -> mListener.onEnd());
        }
    }

    /** 本场会话是否已被取消或被重启取代（旧线程据此立即收手）。 */
    private boolean stale(int gen) {
        return mCancelled || mGen.get() != gen;
    }

    private void finishSession(int gen) {
        try {
            if (!mFinishSent) {
                mFinishSent = true;
                sendEvent("FinishSession", null);
            }
            long t0 = System.currentTimeMillis();
            while (!mSessionFinished && !mCancelled && mGen.get() == gen && System.currentTimeMillis() - t0 < 5000)
                Thread.sleep(50);
            // 收到 SessionFinished（而非 TaskFinished）时，再补发 FinishTask 收尾
            if (!mTaskFinished && !mCancelled && mGen.get() == gen) {
                sendEvent("FinishTask", null);
                // ⚠️ 补发 FinishTask 后必须等服务端回包（TaskFinished 或带 stream_asr_finish 的
                // AsrResponse，二遍/三遍识别的最终文本就在这里）。原来这里发完就进 finally
                // 的 cleanup() 直接关 socket，结果事件还没发出来连接就断了 —— 表现就是
                // 每次恰好停在 SessionFinished、永远不出 result FINAL。
                long t1 = System.currentTimeMillis();
                while (!mTaskFinished && !mGotFinal && !mCancelled && mGen.get() == gen && System.currentTimeMillis() - t1 < 8000) {
                    Thread.sleep(50);
                }
            }
            // 等最后的修正版（二遍/三遍）到齐再提交：实测修正版常在首版 final
            // 之后 ~1.4s 才到。这里等到「距最后一帧 final 静默 800ms」为止
            // （新帧到达会刷新 mLastFinalAt，计时自然顺延），最多再等 2.5s。
            if (mPendingFinal != null) {
                long t2 = System.currentTimeMillis();
                while (System.currentTimeMillis() - mLastFinalAt < 800
                        && System.currentTimeMillis() - t2 < 2500) {
                    Thread.sleep(50);
                }
            }
        } catch (Throwable e) {
            // 发送/等待中途出错（如 socket 被对端断开）：日志记录即可，
            // 下面照样把已识别的文本提交上去 —— 用户说的话不能因为收尾失败而丢。
            Log.w(TAG, "finishSession error", e);
        }
        // 统一提交最新版一次（修正版已覆盖 pending）
        if (!mCancelled && mGen.get() == gen) {
            flushPendingFinal();
        }
    }

    /** @return true=录音线程已正常起来；false=采集失败（调用方应直接收尾，别白等超时） */
    private boolean startRecording(int gen) {
        int minBuf = AudioRecord.getMinBufferSize(SAMPLE_RATE,
                AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT);
        int bufSize = Math.max(minBuf, CHUNK * 20);
        try {
            mRecorder = new AudioRecord(MediaRecorder.AudioSource.MIC, SAMPLE_RATE,
                    AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT, bufSize);
        } catch (SecurityException e) {
            if (!stale(gen)) post(() -> mListener.onError("无录音权限"));
            mRunning = false;
            return false;
        }
        if (mRecorder.getState() != AudioRecord.STATE_INITIALIZED) {
            if (!stale(gen)) post(() -> mListener.onError("录音初始化失败"));
            // ⚠️ 已分配但未初始化成功的 AudioRecord 必须 release，否则泄漏原生录音资源
            try {
                mRecorder.release();
            } catch (Throwable ignore) {
            }
            mRecorder = null;
            mRunning = false;
            return false;
        }
        mRecorder.startRecording();
        // 初始化 Opus 编码器（复用 libvopus_v5.so）。失败则退回裸 PCM（不被识别）。
        try {
            mOpusEnc = Opus.initOpusEncoder(SAMPLE_RATE);
            Log.i(TAG, "opus encoder handle=" + mOpusEnc);
        } catch (Throwable t) {
            mOpusEnc = 0;
            Log.e(TAG, "opus encoder init failed (JNI 绑定?)", t);
        }
        post(() -> mListener.onBegin());
        mRecThread = new Thread(() -> {
            // ★ 本地引用：cleanup()/cancel() 会把 mRecorder 字段置 null，直接读字段会在
            //   read() 处抛 NPE（虽被 catch 住，但会刷一条无意义的 "rec error" 日志）。
            final AudioRecord rec = mRecorder;
            // ★ 单块复用缓冲：旧实现每 20ms 帧都要 pending.toByteArray()（拷整块 6.4KB）
            //   + new ByteArrayOutputStream + new byte[640]，50 帧/秒 ⇒ 约 350KB/s 垃圾。
            //   现在只维护一个 CHUNK 大小的帧缓冲，读满就发，零分配。
            final byte[] frame = new byte[CHUNK];
            int fill = 0;
            try {
                while (mRunning && !mStopped && !stale(gen)) {
                    int n = rec.read(frame, fill, CHUNK - fill);
                    if (n <= 0) break;
                    fill += n;
                    if (fill < CHUNK) continue; // 没读满一帧，继续攒
                    fill = 0;
                    if (!mRunning || mStopped || stale(gen)) break;
                    sendOpus(frame); // sendOpus 是同步的，不持有 frame 引用 ⇒ 可安全复用
                }
                // 收尾残帧：只在**本场会话**有效时补发（restart 后旧线程的残帧
                // 绝不能进新会话的音频流，还会把共享的 mSeq 计数打乱）
                if (fill > 0 && !stale(gen)) {
                    byte[] rest = new byte[CHUNK]; // 补零到整帧（尾帧只发一次，分配无所谓）
                    System.arraycopy(frame, 0, rest, 0, fill);
                    sendOpus(rest);
                }
            } catch (Throwable e) {
                Log.e(TAG, "rec error", e);
            } finally {
                // ⚠️ 只有本场会话还有效时才动 mRecorder：restart 后字段可能已指向
                //   新会话的 AudioRecord，旧线程 release 它会把新会话搞死
                //   （cancel() 路径下旧 recorder 已被 cleanup() 释放过）。
                if (!stale(gen)) {
                    try {
                        if (mRecorder != null) {
                            mRecorder.stop();
                            mRecorder.release();
                            mRecorder = null;
                        }
                    } catch (Throwable ignore) {
                    }
                }
            }
        }, "DoubaoASR-Record");
        mRecThread.start();
        return true;
    }

    // ---------------- 设备注册（匿名，ttEncrypt，缓存到 SharedPreferences） ----------------
    private static class Identity {
        String deviceId = "";
        String installId = "";
    }

    private Identity ensureIdentity() {
        // 1) 之前注册成功并缓存的真实 device_id
        Identity cached = loadIdentity();
        if (cached != null) return cached;
        // 2) 尝试匿名注册（log.snssdk.com）。注意：本机 DNS 可能被广告/追踪类拦截把
        //    *.snssdk.com 解析成 0.0.0.0 而连不上 → 走兜底，别因此卡死语音。
        try {
            Identity id = registerDevice();
            saveIdentity(id);
            return id;
        } catch (Throwable e) {
            Log.w(TAG, "register failed (" + e.getMessage() + "), fall back to local device id");
        }
        // 3) 兜底：本地生成稳定的随机 device_id/iid（不依赖 snssdk 也能建 ASR 会话，
        //    待验证服务端是否接受任意非空 device_id）。
        Identity local = loadLocalIdentity();
        if (local == null) {
            local = new Identity();
            local.deviceId = UUID.randomUUID().toString();
            local.installId = String.format("%d%05d", System.currentTimeMillis() / 1000, (int) (Math.random() * 100000));
            saveLocalIdentity(local);
            Log.i(TAG, "generated local device id: " + local.deviceId);
        }
        return local;
    }

    private Identity loadLocalIdentity() {
        try {
            android.content.SharedPreferences pref = Function.getPref(mService);
            String did = pref.getString("doubao_ime_local_device_id", "");
            String iid = pref.getString("doubao_ime_local_install_id", "");
            if (did != null && !did.isEmpty() && iid != null && !iid.isEmpty()) {
                Identity i = new Identity();
                i.deviceId = did;
                i.installId = iid;
                return i;
            }
        } catch (Throwable ignore) {
        }
        return null;
    }

    private void saveLocalIdentity(Identity id) {
        try {
            Function.getPref(mService).edit()
                    .putString("doubao_ime_local_device_id", id.deviceId)
                    .putString("doubao_ime_local_install_id", id.installId)
                    .apply();
        } catch (Throwable ignore) {
        }
    }

    private Identity loadIdentity() {
        try {
            android.content.SharedPreferences pref = Function.getPref(mService);
            String did = pref.getString("doubao_ime_device_id", "");
            String iid = pref.getString("doubao_ime_install_id", "");
            if (did != null && !did.isEmpty() && iid != null && !iid.isEmpty()
                    && !"0".equals(did) && !"0".equals(iid)) {
                Identity i = new Identity();
                i.deviceId = did;
                i.installId = iid;
                return i;
            }
        } catch (Throwable ignore) {
        }
        return null;
    }

    private void saveIdentity(Identity id) {
        try {
            Function.getPref(mService).edit()
                    .putString("doubao_ime_device_id", id.deviceId)
                    .putString("doubao_ime_install_id", id.installId)
                    .apply();
        } catch (Throwable ignore) {
        }
    }

    private Identity registerDevice() throws Exception {
        String reqId = UUID.randomUUID().toString();
        JSONObject header = new JSONObject();
        header.put("aid", 401734);
        header.put("app_name", "oime");
        header.put("channel", "official");
        header.put("package", PACKAGE);
        header.put("app_version", "1.5.1");
        header.put("app_version_minor", "6");
        header.put("version_code", 100501006);
        header.put("update_version_code", 100501006);
        header.put("manifest_version_code", 100501006);
        header.put("not_request_sender", 1);
        header.put("release_build", "");
        header.put("custom", new JSONObject());
        header.put("device_platform", "android");
        header.put("os", "Android");
        header.put("os_version", "14");
        header.put("os_api", 34);
        header.put("device_model", "Android SDK built for x86_64");
        header.put("device_brand", "generic");
        header.put("device_manufacturer", "generic");
        header.put("cpu_abi", "arm64-v8a");
        header.put("language", "zh");
        header.put("timezone", 8);
        header.put("tz_name", "Asia/Shanghai");
        header.put("tz_offset", 28800);
        header.put("access", "wifi");
        header.put("openudid", randomHex(20));
        header.put("clientudid", UUID.randomUUID().toString());
        header.put("cdid", UUID.randomUUID().toString());
        header.put("git_hash", "b416399");
        header.put("sdk_version_code", 4030263);
        header.put("sdk_target_version", 30);
        header.put("sdk_version", "4.3.2-rc.13");
        header.put("sdk_flavor", "cnInner");
        header.put("guest_mode", 0);
        header.put("req_id", reqId);
        header.put("apk_first_install_time", System.currentTimeMillis());
        header.put("is_system_app", 0);

        JSONObject body = new JSONObject();
        body.put("magic_tag", "ss_app_log");
        body.put("_gen_time", System.currentTimeMillis());
        body.put("header", header);

        byte[] json = body.toString().getBytes(StandardCharsets.UTF_8);
        byte[] gz = gzip(json);
        byte[] enc = ttEncrypt(gz);

        URL u = new URL(REGISTER_URL + "?req_id=" + reqId + "&tt_data=a");
        HttpURLConnection conn = (HttpURLConnection) u.openConnection();
        conn.setRequestMethod("POST");
        conn.setRequestProperty("Content-Type", "application/octet-stream;tt-data=a");
        conn.setDoOutput(true);
        conn.setConnectTimeout(20000);
        conn.setReadTimeout(20000);
        conn.getOutputStream().write(enc);
        int code = conn.getResponseCode();
        Log.i(TAG, "device_register http=" + code);
        InputStream is = code == 200 ? conn.getInputStream() : conn.getErrorStream();
        ByteArrayOutputStream bos = new ByteArrayOutputStream();
        byte[] buf = new byte[4096];
        int r;
        while ((r = is.read(buf)) > 0) bos.write(buf, 0, r);
        is.close();

        JSONObject resp = new JSONObject(new String(bos.toByteArray(), StandardCharsets.UTF_8));
        String did = resp.optString("device_id_str", "");
        if (did.isEmpty()) did = resp.optString("device_id", "");
        String iid = resp.optString("install_id_str", "");
        if (iid.isEmpty()) iid = resp.optString("install_id", "");
        if (did.isEmpty() || "0".equals(did) || iid.isEmpty() || "0".equals(iid))
            throw new RuntimeException("device_register 失败: " + resp);
        Identity id = new Identity();
        id.deviceId = did;
        id.installId = iid;
        Log.i(TAG, "device_register ok: did=" + did + " iid=" + iid);
        return id;
    }

    private static byte[] gzip(byte[] data) throws Exception {
        ByteArrayOutputStream bos = new ByteArrayOutputStream();
        GZIPOutputStream gz = new GZIPOutputStream(bos);
        gz.write(data);
        gz.finish();
        gz.close();
        return bos.toByteArray();
    }

    // ttEncrypt：SHA512(SHA512(salt) || CONSTANT) 派生 key/iv，AES-CBC/NoPadding，
    // 明文 = SHA512(gzip) || gzip，整体前缀 0x746305100000 + salt。
    private static final byte[] TT_CONSTANT = hex(
            "4dd4c2e6b83162090e52b3c7a6733ba41cb2462b829ab58a196b39db5717752" +
                    "4f49baf7f08e8d68d26a72e37c1a95a2f1f05a51892aef2949732b62a38aadd58");
    private static final byte[] TT_HEADER = hex("746305100000");

    private static byte[] hex(String s) {
        byte[] out = new byte[s.length() / 2];
        for (int i = 0; i < out.length; i++)
            out[i] = (byte) Integer.parseInt(s.substring(i * 2, i * 2 + 2), 16);
        return out;
    }

    private static byte[] sha512(byte[] d) throws Exception {
        return MessageDigest.getInstance("SHA-512").digest(d);
    }

    private byte[] ttEncrypt(byte[] gz) throws Exception {
        byte[] salt = new byte[32];
        mRandom.nextBytes(salt);
        byte[] digest = sha512(concat(sha512(salt), TT_CONSTANT)); // 64 字节
        byte[] key = slice(digest, 0, 16);   // = digest[0:16]
        byte[] iv = slice(digest, 16, 16);   // = digest[16:32]，AES-CBC 的 IV 必须正好 16 字节
        // ⚠️ slice(a, from, len) 第三参是「长度」：旧代码写成 slice(digest,16,32) 会切出 32 字节
        //    IV，Cipher.init 抛 "expected IV length of 16 but was 32" → 注册必失败 → 无 device_id。
        byte[] raw = concat(sha512(gz), gz);
        int pad = 16 - raw.length % 16;
        byte[] padded = new byte[raw.length + pad];
        System.arraycopy(raw, 0, padded, 0, raw.length);
        for (int i = raw.length; i < padded.length; i++) padded[i] = (byte) pad;
        Cipher c = Cipher.getInstance("AES/CBC/NoPadding");
        c.init(Cipher.ENCRYPT_MODE, new SecretKeySpec(key, "AES"), new IvParameterSpec(iv));
        byte[] enc = c.doFinal(padded);
        return concat(concat(TT_HEADER, salt), enc);
    }

    private static byte[] concat(byte[] a, byte[] b) {
        byte[] o = new byte[a.length + b.length];
        System.arraycopy(a, 0, o, 0, a.length);
        System.arraycopy(b, 0, o, a.length, b.length);
        return o;
    }

    private static byte[] slice(byte[] a, int from, int len) {
        byte[] o = new byte[len];
        System.arraycopy(a, from, o, 0, len);
        return o;
    }

    private String randomHex(int n) {
        byte[] b = new byte[n];
        mRandom.nextBytes(b);
        StringBuilder sb = new StringBuilder();
        for (byte x : b) sb.append(String.format("%02x", x));
        return sb.toString();
    }

    // ---------------- WebSocket ----------------
    private void connect(Identity id, int gen) throws Exception {
        String q = "device_id=" + id.deviceId + "&aid=" + AID;
        if (id.installId != null && !id.installId.isEmpty()) q += "&iid=" + id.installId;
        SSLSocketFactory f = (SSLSocketFactory) SSLSocketFactory.getDefault();
        mSocket = (SSLSocket) f.createSocket(WS_HOST, 443);
        mSocket.setSoTimeout(0);
        OutputStream os = mSocket.getOutputStream();
        InputStream is = mSocket.getInputStream();
        String key = Base64.encodeToString(randomBytes(16), Base64.NO_WRAP);
        StringBuilder req = new StringBuilder();
        req.append("GET ").append(WS_PATH).append("?").append(q).append(" HTTP/1.1\r\n");
        req.append("Host: ").append(WS_HOST).append("\r\n");
        req.append("Upgrade: websocket\r\n");
        req.append("Connection: Upgrade\r\n");
        req.append("Sec-WebSocket-Key: ").append(key).append("\r\n");
        req.append("Sec-WebSocket-Version: 13\r\n");
        req.append("proto-version: v2\r\n");
        req.append("sdk-version: 2\r\n");
        req.append("x-custom-keepalive: true\r\n");
        req.append("\r\n");
        os.write(req.toString().getBytes(StandardCharsets.UTF_8));
        os.flush();

        byte[] head = new byte[4096];
        int off = 0, total = 0;
        while (off < head.length) {
            int n = is.read(head, off, head.length - off);
            if (n <= 0) break;
            total += n;
            off += n;
            if (total >= 4 && head[total - 4] == '\r' && head[total - 3] == '\n'
                    && head[total - 2] == '\r' && head[total - 1] == '\n') break;
        }
        String resp = new String(head, 0, total, StandardCharsets.UTF_8);
        // ⚠️ 别用 contains("101") 判断握手成功（其它响应头里也可能出现这三个字符），
        //    认 HTTP 状态行里的 " 101 "。
        String statusLine = resp.split("\r\n")[0];
        if (!statusLine.contains(" 101 "))
            throw new RuntimeException("WebSocket 握手失败: " + statusLine);
        Log.i(TAG, "ws connected: " + resp.split("\r\n")[0]);
        mOut = os;
        mRecvThread = new Thread(() -> recvLoop(gen), "DoubaoASR-Recv");
        mRecvThread.start();
    }

    private byte[] randomBytes(int n) {
        byte[] b = new byte[n];
        mRandom.nextBytes(b);
        return b;
    }

    /** 读满 len 字节；返回实读字节数（<len 即流已结束）。 */
    private static int readFully(InputStream is, byte[] b, int off, int len) throws java.io.IOException {
        int got = 0;
        while (got < len) {
            int n = is.read(b, off + got, len - got);
            if (n < 0) break;
            got += n;
        }
        return got;
    }

    private static void closeQuietly(Socket s) {
        if (s == null) return;
        try {
            s.close();
        } catch (Throwable ignore) {
        }
    }

    private void recvLoop(int gen) {
        try {
            InputStream is = mSocket.getInputStream();
            // ★ 代际校验：旧会话的 socket 要等旧 run() 线程 finally 才关，这中间新会话可能
            //   已经开始了。此时旧 socket 里残留的帧若继续被 handleMessage 解析，会把文字
            //   和生命周期标志（mPendingFinal/mSessionFinished…）写进**新会话**的状态 ⇒
            //   串话、莫名多出一句上一轮的话。这里一发现代际过期就立刻停。
            while (mRunning && mGen.get() == gen) {
                int b0 = is.read();
                if (b0 < 0) break;
                int b1 = is.read();
                if (b1 < 0) break;
                boolean masked = (b1 & 0x80) != 0;
                int opcode = b0 & 0x0F;
                int len = b1 & 0x7F;
                if (len == 126) {
                    len = (is.read() << 8) | is.read();
                } else if (len == 127) {
                    len = 0;
                    for (int i = 0; i < 8; i++) len = (len << 8) | is.read();
                }
                byte[] mask = null;
                if (masked) {
                    mask = new byte[4];
                    // ⚠️ read(byte[]) 可能读不满 4 字节（SSL 记录分段到达），必须读全，
                    //    否则掩码错位 ⇒ 整个 payload 解出来是乱码。
                    if (readFully(is, mask, 0, 4) < 4) break;
                }
                byte[] payload = new byte[len];
                int got = 0;
                while (got < len) {
                    int n = is.read(payload, got, len - got);
                    if (n < 0) break;
                    got += n;
                }
                if (masked) for (int i = 0; i < len; i++) payload[i] ^= mask[i & 3];
                if (opcode == 0x8) { // close
                    break;
                } else if (opcode == 0x9) { // ping -> pong
                    sendFrame(0xA, payload);
                } else if (opcode == 0xA) {
                    // pong
                } else if (opcode == 0x2 || opcode == 0x1) {
                    handleMessage(payload);
                }
            }
        } catch (Throwable e) {
            if (mRunning && mGen.get() == gen) Log.e(TAG, "recv error", e);
        }
    }

    private void handleMessage(byte[] data) {
        Map<Integer, String> f = parseProtobuf(data);
        String event = f.get(4);
        final String payloadJson = f.get(7);
        // 日志降噪：识别过程中 interim 结果每秒十几帧，旧代码每帧都 Log.i 打 500 字 payload，
        // 白耗电、把 logcat 冲掉、真出问题时反而看不到关键事件。现在只保留
        // 生命周期事件（Task*/Session*）与失败事件的 payload，其余全部收进 DEBUG_FRAME_LOG。
        if (DEBUG_FRAME_LOG) {
            String p = payloadJson == null ? null
                    : (payloadJson.length() > 500 ? payloadJson.substring(0, 500) + "…" : payloadJson);
            Log.i(TAG, "recv event=" + event + " payload=" + p);
        } else if (event != null
                && (event.startsWith("Task") || event.startsWith("Session") || event.endsWith("Failed"))) {
            String p = payloadJson == null ? null
                    : (payloadJson.length() > 300 ? payloadJson.substring(0, 300) + "…" : payloadJson);
            Log.i(TAG, "recv event=" + event + " payload=" + p);
        }
        if (event == null) {
            // ⚠️ 服务端的 ASRResponse 帧不带 field4 事件名（结构：1=taskId 2=msgUuid
            // 3="ASR" 5=varint时间戳 6="OK" 7=结果JSON 9=varint 11=链路串），
            // 以前 event==null 直接 return 把识别结果全丢了。这里按 payload 兜底解析。
            if (payloadJson != null && !payloadJson.contains("\"results\":null")) {
                parseResult(payloadJson);
            }
            return;
        }
        switch (event) {
            case "TaskStarted":
                mTaskStarted = true;
                break;
            case "SessionStarted":
                mSessionStarted = true;
                break;
            case "Ping":
                try {
                    sendEvent("Pong", null);
                } catch (Throwable ignore) {
                }
                break;
            case "SessionFinished":
                mSessionFinished = true;
                break;
            case "TaskFinished":
                mSessionFinished = true;
                mTaskFinished = true;
                break;
            case "SessionFailed":
            case "TaskFailed":
                // 会话失败：立刻收尾，别干等。真实 server 原因见上面的 payload 日志。
                mSessionFinished = true;
                break;
            default:
                if (payloadJson != null) parseResult(payloadJson);
                break;
        }
    }

    /**
     * 两段识别文本是否属于同一个 VAD 分段（同段 = 首版/修正版，应当替换；否则是新的一段，应当追加）。
     * <p>
     * 踩过的坑：一开始用「公共前缀」判断，结果实测翻车 —— 服务端首版是
     * {@code "号码现在搞一下他是不是…"}（无标点），修正版是
     * {@code "好嘛，现在搞一下它是不是…"}（加标点 + 开头两个字都改了），
     * 公共前缀是 **0** ⇒ 被判成两段 ⇒ 整段话在输入框里上屏了两遍。
     * <p>
     * 现在改成：去标点后先看前缀关系（最省事也最准），不行再算 2-gram Jaccard 相似度。
     * 阈值 0.6 是拿实测数据标定的：
     * <pre>
     *   首版 vs 修正版（同一段，实测重复上屏的那句）  0.667 → 同段 ✓
     *   「我想买一个手机。」vs「我想买一个电脑。」     0.500 → 新段 ✓（阈值低于 0.5 就会把这段吞掉）
     *   「今天天气不错。」vs「我们出去走走吧。」       0.000 → 新段 ✓
     * </pre>
     */
    private static boolean sameSegment(String a, String b) {
        if (a == null || b == null) return true;
        String x = onlyWordChars(a), y = onlyWordChars(b);
        int lx = x.length(), ly = y.length();
        if (lx == 0 || ly == 0) return true;
        if (x.startsWith(y) || y.startsWith(x)) return true;
        // 太短（"好。""嗯。"）时 2-gram 只有一两个，相似度没意义 ⇒ 只有前缀关系才算同段
        if (Math.min(lx, ly) < 6) return false;
        return bigramSimilarity(x, y) >= 0.6;
    }

    /** 只保留文字/数字，去掉中英文标点与空格（标点是首版和修正版之间最大的噪声）。 */
    private static String onlyWordChars(String s) {
        StringBuilder sb = new StringBuilder(s.length());
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (Character.isLetterOrDigit(c)) sb.append(c);
        }
        return sb.toString();
    }

    private static double bigramSimilarity(String a, String b) {
        java.util.HashSet<String> sa = bigrams(a), sb = bigrams(b);
        if (sa.isEmpty() || sb.isEmpty()) return 0;
        int inter = 0;
        for (String s : sa) if (sb.contains(s)) inter++;
        return (double) inter / (sa.size() + sb.size() - inter);
    }

    private static java.util.HashSet<String> bigrams(String s) {
        java.util.HashSet<String> set = new java.util.HashSet<>();
        for (int i = 0; i + 1 < s.length(); i++) set.add(s.substring(i, i + 2));
        return set;
    }

    private void parseResult(String payloadJson) {
        try {
            JSONObject jo = new JSONObject(payloadJson);
            org.json.JSONArray results = jo.optJSONArray("results");
            if (results == null || results.length() == 0) return;
            // 一帧可能带多个 result（如中间/最终版本并存）：遍历全部，
            // 优先取 final（is_interim=false 或 vad/stream 标记），否则取最后一个 interim。
            String lastInterim = null;
            String finalText = null;
            for (int k = 0; k < results.length(); k++) {
                JSONObject r0 = results.getJSONObject(k);
                String text = r0.optString("text", "");
                if (text.isEmpty()) continue;
                boolean isInterim = r0.optBoolean("is_interim", true);
                boolean vadFinished = r0.optBoolean("is_vad_finished", false);
                boolean streamFinish = r0.optBoolean("stream_asr_finish", false);
                boolean isFinal = !isInterim || vadFinished || streamFinish;
                if (isFinal) {
                    finalText = text;
                } else {
                    lastInterim = text;
                }
            }
            if (finalText != null) {
                // 任何结果帧都算「还在说」（重复 final 帧也要刷新，否则修正版连发期间
                // 计时不前进，容易在服务端仍在出结果时被本地判成静默）
                mLastActivityAt = System.currentTimeMillis();
                // 同一 final 的重复帧（服务端二遍/三遍重发，实测同句连发 4 次）跳过。
                // 但用户在一场会话里故意重复同一句话（"你好。你好。"）应正常上屏：
                // 只要过程中有过 interim（= 新分段开始了）就清空记忆，
                // 只在「连续相同 final 帧」时才判重（见下面 interim 分支）。
                if (finalText.equals(mLastFinal)) return; // 同一 final 重复帧，跳过
                mLastFinal = finalText;
                // ★ 2026-10-24：判断这个 final 属于「当前段」还是「新的一段」。
                //   同段 = 首版/修正版/同一句的延长（互为前缀）；否则服务端已经开了新段
                //   （上一段没经过 interim 就结束了，例如用户停顿时 VAD 直接收段）。
                if (mCurSeg != null && !sameSegment(mCurSeg, finalText)) {
                    mSegDone = mSegDone + mCurSeg;
                }
                mCurSeg = finalText;
                mPendingFinal = mSegDone + mCurSeg; // 这一场语音到目前为止的**全部**文字
                mGotFinal = true;
                mLastFinalAt = System.currentTimeMillis(); // 收尾时等修正版用（只认 final）
                // 实时预览：显示在预编辑区/输入框，用户看得到；上屏由 finishSession() 统一提交
                final String t = mPendingFinal;
                Log.i(TAG, "result final(pending): " + t);
                post(() -> mListener.onPartial(t));
            } else if (lastInterim != null) {
                // ★ 继续说话（interim）也刷新收尾计时：停顿后重新开口，计时立刻顺延，
                //   不会因为「旧 final 的时间」到点被掐断。
                mLastActivityAt = System.currentTimeMillis();
                // 新分段开始了：清空 final 判重记忆，允许与上一段相同的文本再次提交
                mLastFinal = null;
                // ★ 2026-10-24：interim 与当前段无前缀关系 ⇒ 用户已经开口说新的一段，
                //   把当前段封存进 mSegDone（否则新段的文本会覆盖掉上一段）。
                boolean newSeg = false;
                if (mCurSeg != null && !sameSegment(mCurSeg, lastInterim)) {
                    mSegDone = mSegDone + mCurSeg;
                    mCurSeg = null;
                    newSeg = true;
                }
                if (!newSeg && lastInterim.equals(mLastPartial)) return;
                mLastPartial = lastInterim;
                final String t = mSegDone + lastInterim;
                if (DEBUG_FRAME_LOG) Log.i(TAG, "result partial: " + t);
                post(() -> mListener.onPartial(t));
            }
        } catch (Throwable e) {
            Log.w(TAG, "parse result fail: " + payloadJson);
        }
    }

    /**
     * 提交 pending 的 final（只在会话收尾时调用一次）：以 mCommitted 为基准提增量。
     * 新方案下会话中不再有中途提交 ⇒ mCommitted 通常为 null，delta=整篇最新版
     * （修正版已在 pending 里覆盖过首版），结构上杜绝「首版+修正版」重复上屏。
     */
    private void flushPendingFinal() {
        String p = mPendingFinal;
        mPendingFinal = null;
        if (p == null || p.isEmpty()) return;
        String delta = p;
        if (mCommitted != null && !mCommitted.isEmpty() && p.startsWith(mCommitted)) {
            delta = p.substring(mCommitted.length());
        }
        mCommitted = p;
        if (delta.isEmpty()) return;
        final String t = delta;
        Log.i(TAG, "result FINAL(+'" + delta + "' / total '" + p + "')");
        post(() -> mListener.onResult(t));
    }

    // ---------------- 发送 ----------------
    // StartTask / StartSession / FinishSession / FinishTask：
    //   field 2=appKey, 3="ASR", 5=method, 6=payload(可选), 8=taskId
    /**
     * 发送协议事件。失败抛给调用方：
     * run() 的 StartTask/StartSession 失败时据此弹错误提示（原来静默吞掉、
     * 用户只看到麦克风图标干等 20s 超时）；finishSession 内部保证即使发送
     * 失败也会把已识别的文本提交。
     */
    private void sendEvent(String method, String payloadJson) throws Exception {
        ByteArrayOutputStream o = new ByteArrayOutputStream();
        o.write(fieldString(2, APP_KEY));
        o.write(fieldString(3, "ASR"));
        o.write(fieldString(5, method));
        if (payloadJson != null && !payloadJson.isEmpty()) o.write(fieldString(6, payloadJson));
        o.write(fieldString(8, mTaskId));
        sendFrame(0x2, o.toByteArray());
    }

    // 把 20ms PCM 帧编成 Opus 裸包后发出。libvopus_v5.so 的 encode 会外挂 2 字节长度前缀，
    // 剥掉前 2 字节即裸 opus 包（mode=2 时 frame_size = n/25，故传 采样点数*25）。
    private void sendOpus(byte[] pcm) {
        byte[] raw = null;           // 编好的裸 opus 包
        boolean passthrough = false; // 编码器不可用/编码抛异常 ⇒ 退回裸发 PCM
        // ★ 编解码全程持 mOpusLock：cleanup() 会在主线程 destroyEncoder()，若此处正在
        //   opus_encode(handle) 就是 native use-after-free（SIGSEGV 闪退，非 Java 异常）。
        synchronized (mOpusLock) {
            if (mOpusEnc == 0) {
                passthrough = true;
            } else {
                try {
                    int samples = pcm.length / 2; // 16bit mono 每采样 2 字节
                    // ⚠️ libvopus_v5.so 的 encode 只收 short[]（内部 GetShortArrayElements），
                    // 直接传 byte[] 会被 ART 的 JNI 类型检查 abort → 进程闪退。这里按小端转成 short[]。
                    short[] pcm16 = new short[samples];
                    ByteBuffer.wrap(pcm, 0, samples * 2).order(ByteOrder.LITTLE_ENDIAN)
                            .asShortBuffer().get(pcm16);
                    byte[] framed = Opus.encode(mOpusEnc, pcm16, samples * 25, 2);
                    if (framed == null || framed.length <= 2) {
                        Log.w(TAG, "opus encode failed len=" + (framed == null ? "null" : framed.length));
                        return; // 丢这一帧（旧行为：不裸发，避免把 PCM 当 opus 喂给服务端）
                    }
                    raw = Arrays.copyOfRange(framed, 2, framed.length); // 剥 2 字节帧头
                    if (mOpusFrames == 0)
                        Log.i(TAG, "opus#1 framedLen=" + framed.length + " opusLen=" + raw.length
                                + " head=[" + hexHead(raw, 4) + "]");
                } catch (Throwable t) {
                    Log.e(TAG, "opus encode error", t);
                    passthrough = true;
                }
            }
        }
        // 发送放在锁外：网络写可能阻塞，别把 cleanup() 的 destroyEncoder 卡在后面
        if (passthrough) {
            sendAudio(pcm);
            return;
        }
        mOpusFrames++;
        sendAudio(raw);
    }

    // TaskRequest：field 3="ASR", 5="TaskRequest", 6=meta, 7=audio, 8=taskId, 9=seq
    // （注意：与 Start* 不同，TaskRequest 不带 field 2 appKey）
    private void sendAudio(byte[] audio) {
        mSeq++;
        mAudioFrames++;
        mAudioBytes += audio.length;
        String meta = "{\"extra\":{},\"timestamp_ms\":" + System.currentTimeMillis() + "}";
        if (mOpusEnc != 0 && mAudioFrames == 1) {
            // opus 模式下 amp/hex 对 opus 包无意义，只打首包尺寸
            Log.i(TAG, "sendAudio#1(opus) meta=" + meta + " opusBytes=" + audio.length);
        } else if (mOpusEnc == 0 && mAudioFrames == 1) {
            Log.i(TAG, "sendAudio#1(pcm) meta=" + meta + " fmt=" + AUDIO_FORMAT + " rate=" + SAMPLE_RATE
                    + " ch=" + CHANNELS + " frameBytes=" + audio.length + " amp=" + ampAvg(audio)
                    + " head=[" + hexHead(audio, 8) + "]");
        } else if (mAudioFrames % 100 == 0) {
            Log.i(TAG, "sendAudio#" + mAudioFrames + " bytes=" + audio.length);
        }
        ByteArrayOutputStream o = new ByteArrayOutputStream();
        try {
            o.write(fieldString(3, "ASR"));
            o.write(fieldString(5, "TaskRequest"));
            o.write(fieldString(6, meta));
            o.write(fieldBytes(7, audio));
            o.write(fieldString(8, mTaskId));
            o.write(fieldVarint(9, mSeq));
            sendFrame(0x2, o.toByteArray());
        } catch (Throwable e) {
            Log.e(TAG, "sendAudio", e);
        }
    }
    /** 16bit 小端 PCM 的平均绝对幅度，用于判断麦是否真的在收声（静音≈0） */
    private static int ampAvg(byte[] pcm) {
        long sum = 0;
        int n = pcm.length / 2;
        for (int i = 0; i < n; i++) {
            int v = ((pcm[i * 2 + 1] & 0xFF) << 8) | (pcm[i * 2] & 0xFF);
            sum += Math.abs(v);
        }
        return n == 0 ? 0 : (int) (sum / n);
    }

    private static String hexHead(byte[] a, int n) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < Math.min(n, a.length); i++) sb.append(String.format("%02x ", a[i]));
        return sb.toString().trim();
    }

    private void sendFrame(int opcode, byte[] payload) throws Exception {
        int len = payload.length;
        ByteArrayOutputStream o = new ByteArrayOutputStream(len + 14);
        o.write(0x80 | opcode); // FIN + opcode
        if (len < 126) {
            o.write(0x80 | len);
        } else if (len < 65536) {
            o.write(0x80 | 126);
            o.write((len >> 8) & 0xFF);
            o.write(len & 0xFF);
        } else {
            o.write(0x80 | 127);
            for (int i = 7; i >= 0; i--) o.write((int) (((long) len >> (i * 8)) & 0xFF));
        }
        // WS 掩码只为防中间代理缓存污染，不承担任何安全职责 ⇒ 用 ThreadLocalRandom 足够。
        // （旧代码每帧调 SecureRandom.nextBytes，50 帧/秒的热路径上纯属浪费；
        //   而且 SecureRandom 是全局同步点，会和其它线程抢同一把锁。）
        int rnd = java.util.concurrent.ThreadLocalRandom.current().nextInt();
        byte[] mask = {(byte) rnd, (byte) (rnd >>> 8), (byte) (rnd >>> 16), (byte) (rnd >>> 24)};
        o.write(mask, 0, 4);
        int base = o.size();
        o.write(payload, 0, len);
        byte[] buf = o.toByteArray();
        for (int i = 0; i < len; i++) buf[base + i] ^= mask[i & 3];
        synchronized (mSendLock) {
            if (mOut != null) {
                mOut.write(buf);
                mOut.flush();
                if (DEBUG_FRAME_LOG) {
                    Log.i(TAG, "send frame opcode=" + opcode + " payloadLen=" + len
                            + " head=[" + hexHead(payload, 40) + "]");
                }
            }
        }
    }

    // ---------------- Protobuf-like (sami) 编解码 ----------------
    private void writeVarint(ByteArrayOutputStream o, int value) {
        int v = value;
        do {
            int b = v & 0x7F;
            v >>>= 7;
            if (v != 0) b |= 0x80;
            o.write(b);
        } while (v != 0);
    }

    private byte[] fieldString(int no, String val) {
        return fieldBytes(no, val.getBytes(StandardCharsets.UTF_8));
    }

    private byte[] fieldBytes(int no, byte[] v) {
        ByteArrayOutputStream o = new ByteArrayOutputStream();
        writeVarint(o, (no << 3) | 2);
        writeVarint(o, v.length);
        o.write(v, 0, v.length);
        return o.toByteArray();
    }

    private byte[] fieldVarint(int no, int value) {
        ByteArrayOutputStream o = new ByteArrayOutputStream();
        writeVarint(o, (no << 3) | 0);
        writeVarint(o, value);
        return o.toByteArray();
    }

    private Map<Integer, String> parseProtobuf(byte[] data) {
        Map<Integer, String> out = new HashMap<>();
        int i = 0;
        while (i < data.length) {
            int[] kv = readVarint(data, i);
            int key = kv[0];
            i = kv[1];
            int fieldNo = key >> 3;
            int wire = key & 0x7;
            if (wire == 0) {
                int[] vi = readVarint(data, i);
                i = vi[1];
                out.put(fieldNo, String.valueOf(vi[0]));
            } else if (wire == 2) {
                int[] li = readVarint(data, i);
                i = li[1];
                int l = li[0];
                if (l < 0 || l > data.length - i) break;
                String s = new String(data, i, l, StandardCharsets.UTF_8);
                i += l;
                out.put(fieldNo, s);
            } else if (wire == 1) {
                // 64bit 定长字段：内容不关心，跳过（不能 break，否则后面的
                // field7 payload 会被一起丢掉 —— 服务端帧里可能有时间戳类定长字段）。
                if (i + 8 > data.length) break;
                i += 8;
            } else if (wire == 5) {
                if (i + 4 > data.length) break;
                i += 4; // 32bit 定长字段：同样跳过
            } else {
                break; // group(3/4)/已废弃：放弃解析
            }
        }
        return out;
    }

    private int[] readVarint(byte[] data, int off) {
        int result = 0, shift = 0, i = off;
        while (i < data.length) {
            int b = data[i++] & 0xFF;
            result |= (b & 0x7F) << shift;
            if ((b & 0x80) == 0) break;
            shift += 7;
        }
        return new int[]{result, i};
    }

    private String buildSessionPayload(Identity id) {
        try {
            JSONObject audioInfo = new JSONObject();
            audioInfo.put("sample_rate", SAMPLE_RATE);
            audioInfo.put("channel", CHANNELS);
            audioInfo.put("format", AUDIO_FORMAT);

            JSONObject extra = new JSONObject();
            extra.put("app_name", "oime");
            extra.put("app_version", "1.5.1");
            extra.put("did", id.deviceId);
            extra.put("device_model", "Android SDK built for x86_64");
            extra.put("device_brand", "generic");
            extra.put("os", "Android");
            extra.put("os_version", "14");
            extra.put("enable_asr_twopass", true);
            extra.put("enable_asr_threepass", true);
            extra.put("end_smooth_window_ms", 800);
            extra.put("input_mode", "tool");
            extra.put("use_twopass_retry", true);

            JSONObject p = new JSONObject();
            p.put("audio_info", audioInfo);
            p.put("enable_punctuation", true);
            p.put("enable_speech_rejection", false);
            p.put("extra", extra);
            return p.toString();
        } catch (Exception e) {
            return "{}";
        }
    }

    // ---------------- 工具 ----------------
    private void post(Runnable r) {
        if (mService.getHandler() != null) mService.getHandler().post(r);
        else r.run();
    }

    private interface Flag {
        boolean get();
    }

    private void waitFlag(int gen, Flag cond, long timeoutMs) throws InterruptedException {
        long t0 = System.currentTimeMillis();
        while (!cond.get() && System.currentTimeMillis() - t0 < timeoutMs) {
            // 会话被取消/重启 ⇒ 立刻收手，别把旧线程白留到超时
            if (stale(gen)) throw new InterruptedException("session cancelled/restarted");
            Thread.sleep(50);
        }
    }

    private void cleanup() {
        mRunning = false;
        // 兜底：没走 finishSession 的路径（destroy 等）在这里补提交；
        // finishSession 正常收尾后 pending 已空，这里为空操作。
        if (!mCancelled) flushPendingFinal();
        synchronized (mOpusLock) { // 与录音线程的 Opus.encode 互斥（防 native use-after-free）
            if (mOpusEnc != 0) {
                try {
                    Opus.destroyEncoder(mOpusEnc);
                } catch (Throwable ignore) {
                }
                mOpusEnc = 0;
            }
        }
        try {
            if (mRecThread != null) mRecThread.interrupt();
        } catch (Throwable ignore) {
        }
        try {
            if (mRecvThread != null) mRecvThread.interrupt();
        } catch (Throwable ignore) {
        }
        try {
            if (mRecorder != null) {
                mRecorder.stop();
                mRecorder.release();
                mRecorder = null;
            }
        } catch (Throwable ignore) {
        }
        try {
            if (mSocket != null) mSocket.close();
        } catch (Throwable ignore) {
        }
        // mOut 的清空必须与 sendFrame 的写操作共用同一把锁：否则旧线程可能
        // 刚通过 mOut != null 判空、cleanup 就把 mOut 置空 ⇒ NPE。
        synchronized (mSendLock) {
            mSocket = null;
            mOut = null;
        }
    }
}
