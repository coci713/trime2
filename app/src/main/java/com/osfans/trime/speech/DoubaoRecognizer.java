package com.osfans.trime.speech;

import android.media.AudioFormat;
import android.media.AudioRecord;
import android.media.MediaRecorder;
import android.util.Base64;
import android.util.Log;

import com.osfans.trime.TrimeService;
import com.osfans.trime.util.Function;
import com.osfans.trime.util.SpeechLog;
import com.vivo.speechsdk.module.opus.Opus;

import org.json.JSONObject;

import java.util.Arrays;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.InetAddress;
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

    /**
     * TCP 连接超时。
     * <p>
     * ★ 2026-10-28：一度想放宽到 6s「别误杀慢代理」，后来否掉了 —— 这两个超时
     * **只决定失败多快暴露，不影响成功路径**（正常连接 0.3~0.4s，离 4s 远得很）。
     * 网络真断时 4s×3 次重试 = 12s，6s×3 次 = 18s，后者只是让人多等。
     * 所以保持偏紧：快速失败 → 快速重试，用户体感更好。
     */
    private static final int CONNECT_TIMEOUT_MS = 4000;
    /** WS 握手响应超时（等 101 的响应头）。同上，只影响失败暴露速度。 */
    private static final int HANDSHAKE_TIMEOUT_MS = 5000;
    /** 服务端端口。**别再用别的常量当端口**（踩过：把超时值当端口传，连到 4000 全失败）。 */
    private static final int PORT = 443;

    // ---------------- 连接池参数（2026-12-16） ----------------
    /** 空闲回收：连接交回池后多久没人用就关断。60s 覆盖「说一段停一下再说」，
     *  又不会让低频用户在后台空耗连接。 */
    private static final long POOL_IDLE_MS = 60_000;
    /** 保活周期：连接空闲时这个间隔内收不到任何帧就发一次 WS ping（也是空闲回收的检查点）。
     *  25s 远低于服务端连接超时，又比豆包 5s 轮询省电得多。 */
    private static final long IDLE_PING_MS = 25_000;
    /** 握手慢于这个阈值（DNS+TCP+TLS+WS 全程）⇒ 清掉缓存的 IP，下次重新解析换一个节点。
     *  实测正常 120~350ms，网络抖动时会飙到 2.4s（日志 ws connected 晚 2444ms），
     *  那种情况多半是缓存 IP 那条路拥塞/半死，换解析一次比一直用它强。 */
    private static final long SLOW_HANDSHAKE_MS = 800;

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
    /** 正在握手的 socket（预热线程或会话线程）：cancel/destroy 时能立刻关掉打断阻塞读。 */
    private volatile SSLSocket mHandshakeSock;
    /** 预热线程是否在跑（单飞：同时只预热一条）。 */
    private volatile boolean mWarming = false;
    /** Speech 销毁后置位：迟到的预热结果直接丢弃，不再放进池。 */
    private volatile boolean mDestroyed = false;
    private AudioRecord mRecorder;
    private Thread mRecvThread;
    private Thread mRecThread;
    private final Object mSendLock = new Object();
    // ★ 2026-12-16：连接池。mCurrConn = 本场会话在用的连接；mPooled = 交回池里待复用的那条。
    private volatile VoiceConn mCurrConn = null;
    private volatile VoiceConn mPooled = null;
    /** 本场会话是否已真正建立（握手过了、业务帧该交给 handleMessage）。 */
    private volatile boolean mSessionActive = false;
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

    // ★ 2026-11-23：波形音量的自适应归一化状态（见 computeLevel）
    //   窗口存最近 5 帧（5×20ms=100ms）的 dBFS，取**中位数**当「当前电平」。
    //   用中位数而不是瞬时值，是因为静音时单帧会蹦出 -28dB 的尖峰（实测与正常说话同电平），
    //   中位数能把 1~2 帧的孤立尖峰直接滤掉，而持续说话不会被滤。
    //   ⚠️ 窗口别开大：之前用 8 帧 × 60ms 采样 = 480ms，太迟钝，跟不上说话节奏。
    private static final int LVL_WIN = 5;
    private final float[] mLvlWin = new float[LVL_WIN];
    private int mLvlWinN = 0;
    private int mLvlWinPos = 0;
    private final float[] mLvlSort = new float[LVL_WIN];
    private float mFloorDb = 0f;      // 噪声地板（0 = 未初始化）
    private long mAudioMs = 0;        // 本场已采集时长（ms），用于起播预热
    private long mLastLvlLogMs = -1000;

    private boolean mTaskStarted = false;
    private boolean mSessionStarted = false;
    private boolean mSessionFinished = false;
    private boolean mTaskFinished = false;
    private boolean mGotFinal = false; // 已收到最终识别文本（AsrResponse is_final / stream_asr_finish）
    /** 诊断：本场是否已经记录过第一帧识别结果（每场只记一条，看「说话不出字」是卡在服务端还是上屏）。 */
    private boolean mPartialLogged = false;

    // ★★ 2026-10-28「按下即收音」：
    //   旧顺序是「连 WS → StartTask → StartSession → 才开 AudioRecord」，所以从点语音键
    //   到麦克风真正打开要等 0.3~4s（握手 + 两次往返；走代理时实测 3.8s）。
    //   豆包输入法 / 微信语音都是**先开麦**再连服务端，所以按下去就亮麦克风指示灯。
    //   现在改成：run() 一进来就 startRecording()，网络在后台并行连；
    //   连上之前采到的音频压在 mPendingAudio 里，StartSession 回执后按序补发（一帧不丢）。
    private static final int MAX_PENDING_FRAMES = 600; // ≈12s @50fps，超了丢最旧的
    private final java.util.ArrayList<PendingFrame> mPendingAudio = new java.util.ArrayList<>();

    /** 连上之前暂存的一帧音频（连同**采集时刻**，补发时 timestamp 才不会失真）。 */
    private static final class PendingFrame {
        final byte[] data;
        final long ts;

        PendingFrame(byte[] data, long ts) {
            this.data = data;
            this.ts = ts;
        }
    }

    // ---------------- 连接池（预热未建会话的新连接） ----------------
    /**
     * ★★ 2026-12-22：连接池 —— **预热「只握手、未建会话」的新连接**，不是复用旧会话连接。
     *
     * <p>为什么改：旧版（12-16）是「会话结束把用过的连接交回池」，但实测日志里 3 场正常
     * 收尾（cancelled=false）从未出现 releaseToPool 的日志 —— 服务端收到 FinishTask 后
     * 就关了连接，到 finally 时 alive 已是 false。协议上一条连接只服务一个任务，旧连接
     * 不能复用。豆包输入法的连接池（反编译 `AsrFrontierXMode.FRONTIER_X_POOL` +
     * `SdkImpl.launchPoolTask`）其实是**提前建好连接**，用户开口时零握手。
     *
     * <p>这里做成<b>单槽预热</b>：
     * <ul>
     *   <li>键盘弹出（TrimeService.onWindowShown/onStartInputView）或上一场结束/取消后
     *       后台 openConn() 建好一条只完成 DNS+TCP+TLS+WS 101 握手的连接放 mPooled。</li>
     *   <li>点语音键 ⇒ connect() 直接取它发 StartTask/StartSession，握手耗时 0。</li>
     *   <li>用过的连接一律 closeConn()（服务端也会关）；60s 空闲仍由 recvLoop 回收；
     *       键盘收起 destroy() 立刻关掉池里的那条。</li>
     * </ul>
     */
    private final class VoiceConn {
        final SSLSocket socket;
        final InputStream in;
        final OutputStream out;
        Thread recvThread;
        volatile boolean alive = true;
        volatile long lastUsedAt;   // 最近一次会话用到它的时刻（空闲回收判据）
        volatile long lastPongAt;  // 最近一次收到 pong（复用前验证连接真的活着）

        VoiceConn(SSLSocket socket, InputStream in, OutputStream out) {
            this.socket = socket;
            this.in = in;
            this.out = out;
            this.lastUsedAt = System.currentTimeMillis();
        }

        /** 连接级发送（保活 ping 用）：不依赖会话级 mOut —— 会话结束后 mOut 已置空。 */
        void sendRaw(int opcode, byte[] payload) {
            byte[] buf = encodeFrame(opcode, payload);
            synchronized (mSendLock) {
                try {
                    out.write(buf);
                    out.flush();
                } catch (Throwable ignore) {
                    // ★ 2026-12-16：写失败 = 连接已断，必须标记死亡 —— 否则 tryReuseConn
                    //   发 ping 失败也不自知，还会「乐观复用」这条死连接。
                    alive = false;
                }
            }
        }

        void sendPing() {
            sendRaw(0x9, new byte[0]);
        }
    }
    // ★ 2026-10-19 重写提交策略（旧 500ms 合并方案会导致重复上屏）：
    // 服务端二遍/三遍修正版常在首版 final 之后 ~1.4s 才到（实测），旧方案先用
    // 500ms 定时器把首版提交上屏，修正版到达时已提交的文本撤不回 ⇒ 整句重复。
    // 新方案：会话进行中 final **只进 pending + 实时预编辑预览**（onPartial），
    // 会话收尾时（finishSession 等 FinishSession/FinishTask 握手 + 静默等修正版
    // 到齐）由 flushPendingFinal() **只提交最新版一次**，结构上不可能重复。
    private String mCommitted = null;
    private String mPendingFinal = null;
    // ★★ 2026-10-24 分段累积（修「说两段话只留下最后一段」+「首版/修正版重复上屏」）。
    //   豆包是按 **VAD 分段**返回结果的，而且每个 result 都带
    //   start_time / end_time（音频秒数）—— **段边界是服务端显式标注的**。
    //   10-24 之前那两版一直在用「文本相似度猜是不是同一段」（公共前缀 / 2-gram
    //   Jaccard / 重叠系数），反复翻车，本质就是在猜一个本来就有答案的东西。
    //
    //   实测（45 帧真实数据）服务端每帧都会额外给一条「start 最早 + end 最晚」的
    //   **整场累积文本**，它连段间的标点都处理好了（自己拼会丢掉段尾的「？」），
    //   所以有累积结果就直接用它。mSegs 只是「万一某帧没带累积结果」时的兜底：
    //   以「段起始毫秒」为键存每段文本，按时间顺序拼起来就是整场文字。
    private final java.util.TreeMap<Long, String> mSegs = new java.util.TreeMap<>();
    /** 上一次已经推给 UI 的整场文本（抑制重复帧的无谓刷新）。 */
    private String mLastTotal = null;
    private boolean mCancelled = false; // cancel() 置位：不提交 pending 结果
    private boolean mFinishSent = false;
    // ★ 2026-10-19：会话代际。每次 startInputting() 自增；旧会话的后台线程在
    //   finally 里发现自己的 gen 已过期 ⇒ 跳过 cleanup()/onEnd()，绝不碰新会话
    //   的 socket/recorder（否则「再点一次麦克风」会被旧线程当场掐死）。
    private final java.util.concurrent.atomic.AtomicInteger mGen =
            new java.util.concurrent.atomic.AtomicInteger(0);
    /** 诊断：本场会话握手完成（session started）的时刻，用于算首帧结果延迟。 */
    private long mSessionStartedAt = 0;
    /**
     * ★ 2026-12-15：最后一帧「检测到人声」的时刻（由录音线程按音量电平更新）。
     * <p>自动收尾必须同时满足「文本稳定」+「真的没在说话」：旧逻辑只看文本多久没变化，
     * 网络抖动导致 interim 晚到 1.2s 时用户明明还在说，却被判成说完 ⇒ 发出 FinishSession，
     * 服务端不再推 interim（实时出字停住），但录音还在继续送 ⇒ 用户点结束才一次性吐出全文。
     * 这正是「说一半不出字、停掉后 1 秒才出现」的根因。
     */
    private volatile long mLastVoiceAt = 0;
    /** 最后一次收到新 final 的时间（**收尾时等修正版**用）；0=本会话还没出过结果。 */
    private long mLastFinalAt = 0;
    /** 最后一次收到**任意**结果帧（final 或 interim）的时间（自动收尾计时用）。
     *  ★ 2026-10-21：原来只用 mLastFinalAt 判静默，而「停顿后继续说话」先到的是 interim
     *  （is_interim=true），它不刷新 final 计时 ⇒ 用户停 1s 再接着说，仍在旧计时到点时
     *  被掐断。现在 interim 也刷新，才算真正「停嘴」。 */
    private long mLastActivityAt = 0;
    /** 识别文本**最后一次变化**的时间。收尾主判据（见 FINAL_IDLE_MS 的注释）：
     *  「多久文本没变」比「多久没收到帧」可靠 —— 服务端说完后会重发同样结果。 */
    private long mTextChangedAt = 0;
    /** 文本稳定多久就判定「说完了」并自动收尾 ⇒ 图标回灰、下次点击即新会话。
     *  <p>
     *  ★ 2026-10-21：1.5s → 3.0s。豆包服务端 VAD 在停顿约 1s 就会吐 final，1.5s 判定
     *  等于「中途换一口气就被结束」；3s 给自然停顿留余量。
     *  <p>
     *  ★ 2026-10-25：3.0s → 1.2s，**并且判据从「多久没收到帧」换成「多久文本没变化」**。
     *  两个原因：
     *  <ol>
     *    <li>10-24 之前把 stream_asr_finish 当成 final（它几乎每帧都是 true），
     *        mGotFinal 一开口就置位，3s 是拿来兜「用户是不是还在说」的。现在 mGotFinal
     *        只在服务端真正判完（is_interim=false / is_vad_finished）时置位。</li>
     *    <li>更关键：服务端在用户说完之后**还会持续重发同样的结果**（实测同句连发 4 次），
     *        所以「多久没收到帧」永远不成立，只能等到兜底阈值 —— 用户实测说完到回灰 3 秒。
     *        改成看「文本多久没变化」，重发的帧不影响计时。</li>
     *  </ol>
     *  1.2s 也够等「定稿帧之后的二遍/三遍修正版」（实测间隔 < 1s）。
     *  <p>
     *  ⚠️ 这个值**只在拿到定稿帧之后才用**（见 run() 里的 stableLimit）。
     *  统一拿 1.2s 当所有情况的阈值会出事：用户中途想一下、文本暂时不变，
     *  就被判成说完了 ⇒ 会话被切断，再开口时前一句只收到半截（2026-10-25 实测）。 */
    private static final long FINAL_IDLE_MS = 1800;
    /** 没拿到定稿帧时的阈值：可能只是中途停顿，得给足思考的余量。
     *  同时兼作「连一帧都收不到」（服务端卡住/网络半断）时的强制收尾阈值。 */
    private static final long IDLE_NO_FINAL_MS = 3000;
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
        // ★ 2026-10-28：**绝不能**在这里静默 return。
        //   旧代码是 `if (mRunning) return;` —— 上一场只要还没彻底收尾（run() 里
        //   finishSession 最多要等 5s 的服务端 FinishSession 回执），这次点击就被吞掉：
        //   语音键变橙了、却一个线程都没起来，用户看到的就是「点一次没反应」。
        //   现在改成：旧会话直接判过期 + 就地 cleanup，然后照常开新的一场。
        if (mRunning) {
            Log.i(TAG, "startInputting: previous session still running, abort it");
            SpeechLog.i("startInputting: abort previous session (still running)");
            mCancelled = true;          // 让旧线程的 finally 走 stale 分支，不再回调 onEnd
            mGen.incrementAndGet();     // 旧线程由此立刻 stale
            cleanup();
        }
        // 新会话代际：旧线程的 finally 由此判过期，不会清理/回调到这一场
        mGen.incrementAndGet();
        mRunning = true;
        mStopped = false;
        // ★ 2026-10-28：这里提前复位 mCancelled（run() 开头也会复位一次）。
        //   为的是消除「cancel() 置位 → 新线程还没跑到 run() 复位」这段窗口：
        //   Speech 在 startListening 里会先 cancel() 再 startInputting()，
        //   窗口期内任何 stale(gen) 判断都会把这场新会话当成已取消。
        mCancelled = false;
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
        // ★ 2026-10-28：**推进会话代际**，让还在跑的那条后台线程立刻 stale。
        //   以前这里不动 mGen，旧线程不认为自己过期，仍会在 finally 里
        //   `cleanup() + post(onEnd())`：cleanup 会把**新会话**刚建好的 socket 关掉
        //   （mSocket 是实例字段），onEnd 又把语音键状态打回 DONE（正在录也变灰）。
        //   旧线程现在走 finally 的 stale 分支：只关自己的 mySocket，不碰新会话。
        mGen.incrementAndGet();
        // ★ 2026-12-22：取消 = 关掉本场连接（服务端任务结束后连接也不能复用，
        //   下一句靠「预热一条新连接」而不是旧会话连接），然后趁键盘还开着
        //   后台预热下一条 —— 现实中大量会话都是「说完点光标/改字」触发 cancel，
        //   这里不预热的话下一次点击又得完整握手。
        closeSessionConn();
        cleanup();
        schedulePrewarm(400);
        // 用户主动取消：不弹错误提示，界面复位由 Speech.cancel() 负责
    }

    @Override
    public void destroy() {
        mDestroyed = true;
        mRunning = false;
        closeSessionConn();
        closeHandshakeSock();
        closePooled();   // 组件销毁：连池里待复用的连接也一并关掉
        cleanup();
    }

    /** 关掉正在握手中的 socket（打断阻塞的 connect/read），预热线程与会话线程共用。 */
    private void closeHandshakeSock() {
        SSLSocket s = mHandshakeSock;
        mHandshakeSock = null;
        closeQuietly(s);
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
        VoiceConn myConn = null;   // 本场在用的连接（stale 收尾时关旧场，防 fd 泄漏）
        try {
            // ★ per-session 状态全部重置：旧逻辑只重置了去重字段，mFinishSent /
            //   mTaskStarted/mSessionStarted/mSessionFinished/mTaskFinished/mGotFinal
            //   都是实例字段且从不复位 ⇒ 第二次会话的 FinishSession 直接不发
            //   （mFinishSent=true），waitFlag 又秒过，表现就是「第二次语音没反应」。
            mLastTotal = null; // 新会话重置去重记录（跨会话说同一句话应正常上屏）
            mCommitted = null;
            mPendingFinal = null;
            mSegs.clear();
            mCancelled = false;
            mFinishSent = false;
            mTaskStarted = false;
            mSessionStarted = false;
            mSessionFinished = false;
            mTaskFinished = false;
            mGotFinal = false;
            mPartialLogged = false;
            mLastVoiceAt = 0;
            mLastFinalAt = 0;
            mLastActivityAt = 0;
            mTextChangedAt = 0;
            mOpusFrames = 0;
            mAudioFrames = 0;
            mAudioBytes = 0;
            // 波形音量状态也要清：窗口里残留上一场的 dB 会让噪声地板判断错位
            mLvlWinN = 0;
            mLvlWinPos = 0;
            mFloorDb = 0f;
            mAudioMs = 0;
            mLastLvlLogMs = -1000;
            mSeq = 0;
            mTaskId = UUID.randomUUID().toString(); // 每场会话一个独立 taskId
            mPendingAudio.clear();
            SpeechLog.i("run start gen=" + gen);
            // ★ 2026-10-28：**先开麦，再连网**（顺序和旧版相反）。
            //   用户按下语音键的瞬间就该开始收音 —— 系统麦克风指示灯立刻亮、说话第一句不丢。
            //   connect() 4s 上限 + StartTask/StartSession 两次往返全在后台并行做，
            //   这期间采到的音频压在 mPendingAudio，连上后按序补发。
            if (!startRecording(gen)) return;
            SpeechLog.i("recording started gen=" + gen);
            Identity id = ensureIdentity();
            Log.i(TAG, "identity did=" + id.deviceId + " iid=" + id.installId);
            connect(id, gen);
            SpeechLog.i("ws connected gen=" + gen);
            myConn = mCurrConn; // 本场连接（stale 收尾时关旧场；正常收尾时交回池复用）
            sendEvent("StartTask", null);
            // ★ 2026-12-16：StartTask 发出后才允许把帧交给 handleMessage。
            //   复用连接时，这一行之前的帧只可能是上一场残留（正常收尾已等过修正版，
            //   异常收尾的迟到帧最坏多等一句）⇒ 丢弃，避免串话。新建连接时 recvLoop
            //   在握手后才起，此前行数无关紧要。
            mSessionActive = true;
            waitFlag(gen, () -> mTaskStarted, 10000);
            if (stale(gen)) return; // 会话已被取消/重启：别再往下起录音、发事件
            String sessionPayload = buildSessionPayload(id);
            Log.i(TAG, "StartSession payload=" + sessionPayload);
            sendEvent("StartSession", sessionPayload);
            waitFlag(gen, () -> mSessionStarted, 10000);
            if (stale(gen)) return;
            mSessionStartedAt = System.currentTimeMillis();
            SpeechLog.i("session started gen=" + gen + " taskStarted=" + mTaskStarted);
            // 把「等握手」这段时间攒下的音频按序补发（第一句不会被吞掉）
            flushPendingAudio();
            post(() -> mListener.onReady());
            long t0 = System.currentTimeMillis();
            long deadline = t0 + MAX_SESSION_MS; // 服务端 60s 硬上限，到点必须收尾
            while (mRunning && !mStopped && !mSessionFinished && !mCancelled
                    && System.currentTimeMillis() < deadline) {
                Thread.sleep(100);
                // ★ 末次结果后静默自动收尾：用户停嘴即结束（final **或** interim
                //   到达都会刷新计时，中途换气不会误判），不必等到服务端 60s 上限。
                //   结束后 onEnd → 图标回灰，再点即新会话。
                //   ★ 2026-10-24：mGotFinal 现在只在服务端真出「定稿帧」
                //   （is_interim=false / is_vad_finished）时才置位 —— 之前把
                //   stream_asr_finish 也算成 final，而它几乎每帧都是 true，
                //   于是「说到一半停 3 秒」就会被判成说完了、会话被掐断。
                //   ★ 2026-10-25：主判据改成「文本多久没变化」。
                //   服务端说完后还会重发同样的结果，「多久没收到帧」永远不成立，
                //   只能吃 3s 兜底 —— 那就是用户感觉到的「说完了还红 3 秒」。
                //   ★ 2026-10-25 再调：两条阈值按「服务端有没有判定说完」分开用。
                //   统一压到 1.2s 会出事：用户中途想一下（文本暂时不变）就被切断，
                //   再开口时前一句只收到半截。所以——
                //     · 拿到定稿帧（is_vad_finished）= 服务端确认这句说完了 ⇒ 1.2s 收
                //     · 没拿到 = 可能只是中途停顿 ⇒ 老老实实等 3s
                // ★ 2026-11-22：「一直保持收音」模式（voice_hold_to_talk）——
                //   关掉停顿自动收尾，只有用户点语音键 stop()/cancel() 才结束（豆包行为）。
                //   服务端 60s 硬上限（deadline）保留：协议限制，到了必须握手收尾，
                //   否则会话超时反而拿不到结果。
                boolean holdMode;
                int stopSecs;
                try {
                    holdMode = Function.getPref(mService).getBoolean("voice_hold_to_talk", false);
                    stopSecs = Function.getPref(mService).getInt("voice_stop_secs", 3);
                } catch (Throwable t) {
                    holdMode = false;
                    stopSecs = 3;
                }
                if (!holdMode) {
                    // 用户选的停顿时长（2/3 秒）作为主阈值；服务端已出定稿帧时用更快的
                    // 1.2s 收尾（保留「说完立刻回灰」的体验），但绝不超过用户设定值。
                    long noFinalLimit = stopSecs * 1000L;
                    long now = System.currentTimeMillis();
                    long stableMs = mTextChangedAt > 0 ? now - mTextChangedAt : -1;
                    long idleMs = mLastActivityAt > 0 ? now - mLastActivityAt : -1;
                    long stableLimit = mGotFinal ? Math.min(FINAL_IDLE_MS, noFinalLimit) : noFinalLimit;
                    // ★ 2026-12-15：还在说话（最近 250ms 内音量到过人声门限）就绝不自动收尾 ——
                    //   文本没变可能只是网络/服务端 interim 晚到，不是用户说完了。
                    boolean speaking = mLastVoiceAt > 0 && now - mLastVoiceAt < 250;
                    if (!speaking && (stableMs > stableLimit || idleMs > noFinalLimit)) {
                        Log.i(TAG, "finish session: text stable " + stableMs + "ms/limit " + stableLimit
                                + "ms, no frame " + idleMs + "ms (final=" + mGotFinal + ", stopSecs=" + stopSecs + ")");
                        SpeechLog.i("auto finish: stable=" + stableMs + " idle=" + idleMs
                                + " final=" + mGotFinal + " stopSecs=" + stopSecs);
                        break;
                    }
                }
            }
            finishSession(gen);
        } catch (Throwable e) {
            if (stale(gen)) {
                // 取消/重启导致的异常是正常收尾，不弹错误提示
                Log.i(TAG, "run aborted (cancelled/restarted): " + e);
            } else {
                Log.e(TAG, "run error", e);
                // ★ 2026-10-28：把**异常类型 + 消息**落盘。只写 "run error" 根本看不出
                //   是握手被 reset、DNS 失败还是 socket 被别的线程关了（本机 vivo 吞 logcat）。
                SpeechLog.e("run error gen=" + gen + ": " + e.getClass().getName() + ": " + e.getMessage());
                post(() -> mListener.onError(e == null ? "未知错误" : String.valueOf(e.getMessage())));
            }
        } finally {
            Log.i(TAG, "session done: audioFrames=" + mAudioFrames + " audioBytes=" + mAudioBytes
                    + " taskStarted=" + mTaskStarted + " sessionStarted=" + mSessionStarted
                    + " sessionFinished=" + mSessionFinished + " taskFinished=" + mTaskFinished);
            SpeechLog.i("session done gen=" + gen + " curGen=" + mGen.get()
                    + " frames=" + mAudioFrames + " taskStarted=" + mTaskStarted
                    + " sessionStarted=" + mSessionStarted + " cancelled=" + mCancelled);
            // ★ 2026-12-16：**只有当前代际才能清 mSessionActive**。
            //   旧会话线程的 finally 可能晚于新会话（新会话在 connect 后已置 true）才跑，
            //   无条件清会把新会话的业务帧全部挡掉 ⇒ 新会话 waitFlag 超时失败。
            if (mGen.get() == gen) mSessionActive = false;
            if (mGen.get() != gen) {
                // 本场已被 restart/cancel 取代：旧线程绝不 cleanup、绝不发 onEnd，
                // 否则会关掉新会话的 socket/recorder、把状态打回 STATE_DONE。
                // 但本场自己的连接要关掉（cancel 路径下 closeSessionConn 已关过，幂等）；
                // 防御「非 cancel 途径的 restart」泄漏 fd + 旧 recvLoop 永远阻塞。
                Log.i(TAG, "stale session gen=" + gen + " < current=" + mGen.get() + ", skip cleanup/onEnd");
                closeConn(myConn);
                return;
            }
            // ★ 2026-12-22：用过的连接一律关掉，不再交回池。
            //   实测日志（正常收尾 cancelled=false 的场次）从未出现过 releaseToPool 的
            //   「conn released for reuse」—— 因为服务端收到 FinishTask 后就关了连接，
            //   到 finally 时 alive 已是 false，releaseToPool 直接 return。协议上一条连接
            //   只服务一个任务 ⇒ 复用旧会话连接不可行；改成「会话结束/取消后预热一条
            //   全新连接（只握手、不建会话）」，下一句直接拿它发 StartTask，零握手等待。
            if (myConn != null) {
                closeConn(myConn);
            } else if (mSocket != null) {
                // connect() 没成功返回（握手失败抛异常）⇒ 半连接 socket 没登记进 conn，
                //   不关会泄漏 fd。cancel 路径下 closeSessionConn 已关过、mSocket 已置空。
                SpeechLog.i("session done: close half-open socket (handshake failed)");
                closeQuietly(mSocket);
                mSocket = null;
            }
            cleanup();
            post(() -> mListener.onEnd());
            // 正常收尾（说完自动结束 / 点停）⇒ 键盘还开着的话立刻预热下一条，供下句话复用
            if (!mCancelled) schedulePrewarm(0);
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
                SpeechLog.i("finishSession: send FinishSession (stopped=" + mStopped + ")");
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
            // 等最后的修正版（二遍/三遍）到齐再提交。
            // ★ 2026-10-25：800ms/2500ms → 400ms/1200ms。走到这里之前 run() 已经
            //   静默等过 FINAL_IDLE_MS(1.2s)，那段时间里该到的帧全到了；这里只剩
            //   「刚好卡在边界」的尾巴，再等 800ms 纯属加延迟（用户实测回灰要 5 秒）。
            //   另外 cancel 路径（用户点发送/取消）不该再白等，加 !mCancelled。
            // ★ 2026-12-15：用户点「停」后不要再白等 400ms 修正版 —— 压到 200ms / 上限 700ms，
            //   且收到 TaskFinished（服务端已发完所有结果）立刻提交。
            if (mPendingFinal != null && !mCancelled && !mTaskFinished) {
                long t2 = System.currentTimeMillis();
                while (System.currentTimeMillis() - mLastFinalAt < 200
                        && System.currentTimeMillis() - t2 < 700
                        && !mCancelled && !mTaskFinished) {
                    Thread.sleep(30);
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

    // ---------------- 语音期间的音频焦点（暂停外放） ----------------
    //
    // ★★ 2026-10-29：用户观察到「豆包语音输入时会把扬声器的声音屏蔽掉」。这是
    //   音频焦点（audio focus）的标准效果，不是它自己静音了谁：请求
    //   AUDIOFOCUS_GAIN_TRANSIENT_EXCLUSIVE 后，系统会通知正在放音乐/视频的 App
    //   「让一让」（它们收到 LOSS_TRANSIENT 就暂停），我们释放后它们自动恢复。
    //
    //   对语音识别是双赢：
    //     ① 外放的声音不会被麦克风收进去（回声会严重干扰识别）；
    //     ② 用户说话时不会被自己的音乐盖住。
    //
    //   为什么用 EXCLUSIVE 而不是 MAY_DUCK：duck 只是把音乐调小，外放依然在响、
    //   依然会被麦克风收到；而且 EXCLUSIVE 的接收方语义仍是「短暂失去、结束后恢复」，
    //   不是永久抢占。
    //
    // ★★ 2026-10-30：**戴耳机时完全不抢焦点**。EXCLUSIVE 会让音乐暂停，
    //   而耳机场景既没有回声问题、用户也通常正在听东西，没必要打断。

    /** API 26+ 的 AudioFocusRequest；低版本不用它（存 null，靠 {@link #mFocusModern} 区分）。 */
    private Object mFocusRequest;
    /**
     * 请求走的是不是 API 26+ 的新接口。
     * <p>⚠️ 不能靠 {@code instanceof AudioFocusRequest} 判断：这个类在 API 21~25 上不存在，
     * 运行时解析它会抛 NoClassDefFoundError。必须用布尔量记住当时走的分支。
     */
    private boolean mFocusModern;

    private static final android.media.AudioManager.OnAudioFocusChangeListener sNoopFocus =
            focusChange -> {
            };

    private void requestVoiceAudioFocus() {
        if (mFocusRequest != null) return;   // 已经请求过（重试路径不要重复请求）
        try {
            android.media.AudioManager am = (android.media.AudioManager)
                    mService.getSystemService(android.content.Context.AUDIO_SERVICE);
            if (am == null) return;
            // ★★ 2026-10-30：戴耳机时不抢焦点。
            //   EXCLUSIVE 焦点会让正在放歌的 App 收到 LOSS_TRANSIENT 而暂停 ——
            //   只「不静音」是没用的，音乐照样会断。耳机不会把声音回灌进麦克风，
            //   也就不需要别人「让一让」，让音乐一直播着就行。
            //   （例外：蓝牙耳机若被系统切到 SCO 通话模式，音乐暂停是系统行为，不归这里管。）
            if (isHeadsetConnected(am)) {
                SpeechLog.i("audio focus skipped: headset connected");
                return;
            }
            if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.O) {
                android.media.AudioFocusRequest req = new android.media.AudioFocusRequest.Builder(
                        android.media.AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_EXCLUSIVE)
                        .setAudioAttributes(new android.media.AudioAttributes.Builder()
                                .setUsage(android.media.AudioAttributes.USAGE_VOICE_COMMUNICATION)
                                .setContentType(android.media.AudioAttributes.CONTENT_TYPE_SPEECH)
                                .build())
                        .setWillPauseWhenDucked(false)
                        .build();
                mFocusRequest = req;
                mFocusModern = true;
                int r = am.requestAudioFocus(req);
                SpeechLog.i("audio focus: requested result=" + r + " (1=granted, 0=failed)");
            } else {
                mFocusRequest = Boolean.TRUE;
                mFocusModern = false;
                int r = am.requestAudioFocus(sNoopFocus, android.media.AudioManager.STREAM_MUSIC,
                        android.media.AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_EXCLUSIVE);
                SpeechLog.i("audio focus: requested (legacy) result=" + r + " (1=granted)");
            }
            SpeechLog.i("audio focus: requested (pause other media during voice)");
        } catch (Throwable t) {
            mFocusRequest = null;
            SpeechLog.e("requestAudioFocus: " + t);
        }
    }

    private void abandonVoiceAudioFocus() {
        Object req = mFocusRequest;
        if (req == null) return;
        boolean modern = mFocusModern;
        mFocusRequest = null;
        mFocusModern = false;
        try {
            android.media.AudioManager am = (android.media.AudioManager)
                    mService.getSystemService(android.content.Context.AUDIO_SERVICE);
            if (am == null) return;
            if (modern) {
                am.abandonAudioFocusRequest((android.media.AudioFocusRequest) req);
            } else {
                am.abandonAudioFocus(sNoopFocus);
            }
            SpeechLog.i("audio focus: abandoned (media resumes)");
        } catch (Throwable t) {
            SpeechLog.e("abandonAudioFocus: " + t);
        }
    }

    // ---------------- 语音期间静音媒体音量（豆包同款，耳机除外） ----------------
    //
    // ★★ 2026-10-29：用户观察到豆包语音时是把音量调到 0。音频焦点只能「请求」——
    //   碰到不理会 LOSS_TRANSIENT 的播放器就没辙（实测本机：result=1 granted，
    //   但视频声音照旧）。豆包的做法更直接：把 STREAM_MUSIC 调到 0，说完还原。
    //
    // ★★ 2026-10-30：**只在扬声器外放时静音，戴耳机就不动音量**。
    //   STREAM_MUSIC 是全局媒体音量，跟声音从哪个设备出来无关，所以以前戴耳机
    //   听歌时一按语音音乐也会断。耳机不会把声音回灌进麦克风，没必要静音。
    //
    //   ⚠️ 唯一风险：进程被杀会来不及还原，用户会觉得「手机没声音了」。
    //   所以原音量**持久化到偏好**，IME 每次启动先检查有没有残留
    //   （{@link #restoreStaleMediaVolume}）。宁可多还原一次，也不能把用户音量留在 0。

    private static final String P_SAVED_MUSIC_VOL = "voice_saved_music_vol";
    /** 本次会话被静音前的音量；-1 = 本次没动过音量。 */
    private int mSavedMusicVolume = -1;

    private void muteMediaForVoice() {
        if (mSavedMusicVolume > 0) return;   // 已经静音过（重试路径不要重复记）
        try {
            android.media.AudioManager am = (android.media.AudioManager)
                    mService.getSystemService(android.content.Context.AUDIO_SERVICE);
            if (am == null) return;
            // ★★ 2026-10-30：戴着耳机就不静音。
            //   静音的目的是「别让外放的声音回灌进麦克风」，耳机根本没这问题；
            //   而且用户戴耳机多半在听歌/听播客，一按语音就静音等于音乐突然断掉。
            //   这种情况下只保留上面那次音频焦点请求（让播放器自己暂停），不动音量。
            if (isHeadsetConnected(am)) {
                SpeechLog.i("media volume kept: headset connected");
                return;
            }
            int cur = am.getStreamVolume(android.media.AudioManager.STREAM_MUSIC);
            if (cur <= 0) return;            // 本来就是静音，不用管
            mSavedMusicVolume = cur;
            // 先落盘再改：万一改完立刻被杀，下次启动还能还原
            Function.getPref(mService).edit().putInt(P_SAVED_MUSIC_VOL, cur).apply();
            am.setStreamVolume(android.media.AudioManager.STREAM_MUSIC, 0, 0);
            SpeechLog.i("media volume muted " + cur + " -> 0");
        } catch (Throwable t) {
            mSavedMusicVolume = -1;
            SpeechLog.e("muteMediaForVoice: " + t);
        }
    }

    /**
     * 当前是否挂着耳机类输出设备（有线 / 蓝牙 / USB / BLE / 助听器）。
     * <p>注意内置扬声器也始终出现在 getDevices 列表里，所以只能「认出耳机类型」，
     * 不能靠「设备数 > 1」判断。
     */
    private static boolean isHeadsetConnected(android.media.AudioManager am) {
        if (am == null) return false;
        try {
            if (android.os.Build.VERSION.SDK_INT >= 23) {
                for (android.media.AudioDeviceInfo d
                        : am.getDevices(android.media.AudioManager.GET_DEVICES_OUTPUTS)) {
                    if (isHeadsetType(d.getType())) return true;
                }
            } else {
                // API 21/22 没有 getDevices，用已废弃但当时唯一的办法
                return am.isWiredHeadsetOn() || am.isBluetoothA2dpOn();
            }
        } catch (Throwable ignore) {
        }
        return false;
    }

    /** 耳机类设备类型判定。这里写数值而不是 AudioDeviceInfo 常量，
     *  是为了避开高版本才有的常量在低 minSdk(21) 下的 NewApi 检查。 */
    private static boolean isHeadsetType(int t) {
        switch (t) {
            case 3:  // TYPE_WIRED_HEADSET
            case 4:  // TYPE_WIRED_HEADPHONES
            case 7:  // TYPE_BLUETOOTH_SCO
            case 8:  // TYPE_BLUETOOTH_A2DP
            case 22: // TYPE_USB_HEADSET (API 26)
            case 23: // TYPE_HEARING_AID (API 23)
            case 26: // TYPE_BLE_HEADSET (API 31)
                return true;
            default:
                return false;
        }
    }

    private void restoreMediaAfterVoice() {
        int saved = mSavedMusicVolume;
        mSavedMusicVolume = -1;
        if (saved <= 0) return;
        try {
            android.media.AudioManager am = (android.media.AudioManager)
                    mService.getSystemService(android.content.Context.AUDIO_SERVICE);
            if (am != null) am.setStreamVolume(android.media.AudioManager.STREAM_MUSIC, saved, 0);
            clearSavedVolume();
            SpeechLog.i("media volume restored -> " + saved);
        } catch (Throwable t) {
            SpeechLog.e("restoreMediaAfterVoice: " + t);
        }
    }

    private void clearSavedVolume() {
        try {
            Function.getPref(mService).edit().remove(P_SAVED_MUSIC_VOL).apply();
        } catch (Throwable ignore) {
        }
    }

    /**
     * ★★ 2026-10-29：IME 启动时检查「上次语音静音后没来得及还原」的残留音量。
     * <p>进程被系统杀掉（vivo 很常见）时 {@link #restoreMediaAfterVoice} 跑不到，
     * 媒体音量会一直停在 0 —— 用户会以为手机坏了。这里做兜底。
     */
    public static void restoreStaleMediaVolume(android.content.Context ctx) {
        if (ctx == null) return;
        try {
            android.content.SharedPreferences p = Function.getPref(ctx);
            int saved = p.getInt(P_SAVED_MUSIC_VOL, -1);
            if (saved <= 0) return;
            android.media.AudioManager am = (android.media.AudioManager)
                    ctx.getSystemService(android.content.Context.AUDIO_SERVICE);
            if (am != null) {
                int cur = am.getStreamVolume(android.media.AudioManager.STREAM_MUSIC);
                // 只在「还是 0」时才还原：用户自己调过音量就别覆盖他的选择
                if (cur == 0) {
                    am.setStreamVolume(android.media.AudioManager.STREAM_MUSIC, saved, 0);
                    SpeechLog.i("restored stale media volume -> " + saved);
                }
            }
            p.edit().remove(P_SAVED_MUSIC_VOL).apply();
        } catch (Throwable ignore) {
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
        // ★ 2026-10-29：开麦即抢占音频焦点 + 把媒体音量调到 0（豆包同款）——
        //   焦点管不住的播放器（不响应 LOSS_TRANSIENT）由音量 0 兜底。
        requestVoiceAudioFocus();
        muteMediaForVoice();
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
                    // 本场已采集时长（640B = 320 采样 = 20ms @16kHz），起播预热判据用
                    mAudioMs += CHUNK * 1000L / (SAMPLE_RATE * 2);
                    // ★ 2026-11-22：算这一帧的音量 → 波形指示条
                    // ★ 2026-11-23：改成**每帧**都算（20ms）。之前每 3 帧（60ms）一次，
                    //   配合大窗口显得迟钝；豆包那边是峰值保持 + 立即响应，采样要密。
                    final float lv = computeLevel(frame);
                    if (lv >= 0.10f) mLastVoiceAt = System.currentTimeMillis();
                    post(() -> mListener.onAudioLevel(lv));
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

    // ---------------- 域名解析（带 IP 缓存） ----------------
    /**
     * 上一次成功连上的 IP（可能为 null）。
     *
     * <p>★★ 2026-10-29：**先看缓存再解析**。实测开代理时 DNS 会连卡两次 6 秒
     * （`net.getAllByName` 失败 + 系统解析失败），日志是
     * <pre>
     * 19:16:17.722  audio focus: requested
     * 19:16:23.746  E dns on non-vpn net fail: No address associated with hostname   ← 6s
     * 19:16:29.756  E dns fail: No address associated with hostname                  ← 再 6s
     * 19:16:29.760  dns fallback to cached ip 121.30.176.214
     * 19:16:30.097  ws connected
     * </pre>
     * 缓存里明明有可用 IP，却先白等 12 秒才用它 —— 用户看到的就是「说完半天不出字」。
     * 豆包 LB 的 IP 变动很慢，先用缓存直连完全够用（TLS 仍按域名做 SNI + 证书校验，
     * 安全性不变）；连不上再清缓存重新解析（见 {@link #connectAny}）。
     */
    private java.util.List<InetAddress> cachedAddrs() {
        String ip = loadHostIp();
        if (ip == null || ip.isEmpty()) return null;
        try {
            java.util.List<InetAddress> one = new java.util.ArrayList<>(1);
            one.add(InetAddress.getByName(ip));   // 纯 IP 字面量，不会再查 DNS
            return one;
        } catch (Throwable t) {
            return null;
        }
    }

    /**
     * 建 TLS 连接：**缓存 IP 优先**，缓存连不上才重新解析一次。
     */
    private SSLSocket connectAny(android.net.Network net, SSLSocketFactory f) throws Exception {
        java.util.List<InetAddress> addrs = cachedAddrs();
        boolean fromCache = addrs != null;
        if (fromCache) {
            SpeechLog.i("dns: use cached ip " + addrs.get(0).getHostAddress());
        } else {
            SpeechLog.i("dns: no cache, resolving");
            addrs = resolveAsrHosts(net);
        }
        try {
            return openTls(addrs, net, f);
        } catch (Exception e) {
            if (!fromCache) throw e;
            // ★★ 2026-10-29：EPERM 是「网络绑定被拒」，跟这个 IP 通不通**毫无关系**。
            //   之前把它当成「缓存 IP 失效」去清缓存重解析，实测白花 6 秒：
            //     19:20:54.016 connect ... EPERM
            //     19:20:54.018 cached ip failed ..., re-resolve
            //     19:21:00.031 dns on non-vpn net fail      ← 白等 6s
            //   用户感受就是「说完半天不出字」。绑定失败直接抛给上层换网络重试，
            //   缓存该留着 —— 换到默认网络后同一个 IP 立刻能连上。
            if (isEperm(e)) throw e;
            // 缓存 IP 失效（豆包换节点 / 该 IP 不通）⇒ 清掉缓存重新解析一次
            SpeechLog.e("cached ip failed (" + e.getMessage() + "), re-resolve");
            saveHostIp("");
            return openTls(resolveAsrHosts(net), net, f);
        }
    }

    /**
     * 解析 ASR 服务端地址，**IPv4 优先**，DNS 失败时回退到上次成功解析到的 IP。
     *
     * <p>为什么要这套东西：本机 DNS（1.1.1.1:53）是走代理转发的（v2ray 日志
     * {@code udp:1.1.1.1:53 [socks >> proxy]}），代理一抖，整个解析就抛
     * {@code UnknownHostException}，而且**要卡 6 秒**才抛。语音每次会话都要重新解析一次，
     * 于是表现成「有时候一直连不上、要等十几秒」。豆包服务端的 IP 是字节跳动自家 LB，
     * 变动很慢，缓存下来直连完全够用。
     *
     * <p>为什么要 IPv4 优先：本机开代理时 IPv6 常被黑洞，而 {@code getByName()} 只返回
     * 第一条记录 —— 拿到 AAAA 就整场连不上（实测 {@code EACCES}）。这里把 A 记录排前面，
     * 连接时按顺序逐个试。
     */
    private java.util.List<InetAddress> resolveAsrHosts(android.net.Network net) throws IOException {
        IOException last = null;
        try {
            InetAddress[] all = dnsOn(net, WS_HOST);
            java.util.List<InetAddress> v4 = new java.util.ArrayList<>();
            java.util.List<InetAddress> v6 = new java.util.ArrayList<>();
            for (InetAddress a : all) {
                if (a instanceof java.net.Inet4Address) v4.add(a);
                else v6.add(a);
            }
            v4.addAll(v6);
            if (!v4.isEmpty()) {
                saveHostIp(v4.get(0).getHostAddress());
                return v4;
            }
        } catch (IOException e) {
            last = e;
            SpeechLog.e("dns fail: " + e.getMessage());
        }
        String cached = loadHostIp();
        if (cached != null && !cached.isEmpty()) {
            try {
                java.util.List<InetAddress> one = new java.util.ArrayList<>(1);
                one.add(InetAddress.getByName(cached)); // 纯 IP 字面量，不会再查 DNS
                SpeechLog.i("dns fallback to cached ip " + cached);
                return one;
            } catch (Throwable ignore) {
            }
        }
        throw last != null ? last : new IOException("dns failed");
    }

    /**
     * 在指定网络上做 DNS 解析。
     *
     * <p>{@code Network.getAllByName()}（API 23+）会用**该网络的** DNS 服务器，
     * 而不是系统默认那个 —— 系统默认在开代理时会被 VpnService 接管，
     * 解析请求绕去境外（实测 {@code udp:1.1.1.1:53 [socks >> proxy]}），
     * 既慢又容易失败。绑定到物理网络后解析直接在本地完成。
     */
    private InetAddress[] dnsOn(android.net.Network net, String host) throws IOException {
        if (net != null && android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.M) {
            try {
                InetAddress[] r = net.getAllByName(host);
                if (r != null && r.length > 0) {
                    SpeechLog.i("dns on non-vpn net: " + r.length + " addr");
                    return r;
                }
            } catch (Throwable t) {
                SpeechLog.e("dns on non-vpn net fail: " + t.getMessage());
            }
        }
        return InetAddress.getAllByName(host);
    }

    // ---------------- 绕开 VPN（代理） ----------------
    //
    // ★★ 2026-10-29：用户反馈「开着代理时出字明显变慢」。豆包 ASR 是国内服务器，
    //   走代理纯属绕远路：TUN 收包 → 代理进程判规则 → 再回内核直连；DNS 还可能被
    //   转发到境外（实测 udp:1.1.1.1:53 [socks >> proxy]）。
    //
    //   Android 的 VpnService 默认接管整个设备流量，普通 App 没有「声明我不走」的开关；
    //   但平台提供了等价能力：从 ConnectivityManager 里挑一个**非 VPN**的物理网络，
    //   用它的 Network.getSocketFactory() 建 socket —— 该 socket 绑定在这个网络上，
    //   内核按 wifi/蜂窝出口直接发出，完全不经过 tun。国内输入法/大厂 App 走的都是
    //   这条 API，不是什么私有手段。
    //
    //   注意只在「确实有 VPN 在跑」时才这么做：没开代理时多绑一层没意义，
    //   万一绑到的物理网络本身没外网（连着的 wifi 需要认证之类）反而更慢。

    /**
     * ★★ 2026-10-29：绑定被系统拒绝后的冷却截止时间。
     *
     * <p>实测 vivo + v2rayNG（{@code bypassable=false}）时，netd 会返回
     * {@code EPERM: Binding socket to network 124 failed} —— 代理没开「允许绕过」，
     * 系统就禁止任何被它覆盖的 App 绑定底层网络，这是安全设计，App 侧无解。
     *
     * <p>这种失败是**配置性**的（不会自己好），所以失败后冷却一段时间，
     * 别每次点语音都白试一遍。冷却而不是永久记住：用户可能中途在代理里打开了
     * 「允许绕过」，一分钟内就能自动生效，不用重启输入法。
     */
    private volatile long mBindFailUntil = 0;

    /**
     * 找一个「非 VPN 且有外网」的物理网络。
     *
     * @return null = 没开 VPN（走系统默认），或找不到可用物理网络（只能继续走 VPN）
     */
    private android.net.Network pickNonVpnNetwork() {
        if (System.currentTimeMillis() < mBindFailUntil) return null;  // 刚被拒过，别急着重试
        try {
            android.net.ConnectivityManager cm = (android.net.ConnectivityManager)
                    mService.getSystemService(android.content.Context.CONNECTIVITY_SERVICE);
            if (cm == null) return null;
            android.net.Network best = null;
            int bestScore = 0;
            boolean hasVpn = false;
            for (android.net.Network n : cm.getAllNetworks()) {
                android.net.NetworkCapabilities c = cm.getNetworkCapabilities(n);
                if (c == null) continue;
                if (c.hasTransport(android.net.NetworkCapabilities.TRANSPORT_VPN)) {
                    hasVpn = true;
                    continue;
                }
                if (!c.hasCapability(android.net.NetworkCapabilities.NET_CAPABILITY_INTERNET)) continue;
                int score;
                if (c.hasTransport(android.net.NetworkCapabilities.TRANSPORT_ETHERNET)) score = 4;
                else if (c.hasTransport(android.net.NetworkCapabilities.TRANSPORT_WIFI)) score = 3;
                else if (c.hasTransport(android.net.NetworkCapabilities.TRANSPORT_CELLULAR)) score = 2;
                else score = 1;
                if (score > bestScore) {
                    bestScore = score;
                    best = n;
                }
            }
            if (!hasVpn) return null;   // 没开代理：走默认，不折腾
            return best;                // 可能 null：只有 VPN、没有可用的物理网络
        } catch (Throwable t) {
            SpeechLog.e("pickNonVpnNetwork: " + t);
            return null;
        }
    }

    /**
     * 建一条到 ASR 服务器的 TLS 连接，可用 {@code net} 指定出口网络（null = 系统默认）。
     * <p>
     * 地址最多试 2 个：每个 4s 超时，再多就超过 12s 看门狗了（失败交给会话级重试）。
     */
    private SSLSocket openTls(java.util.List<InetAddress> addrs, android.net.Network net,
                              SSLSocketFactory f) throws Exception {
        Exception last = null;
        int tried = 0;
        for (InetAddress a : addrs) {
            if (tried++ >= 2) break;
            Socket plain = null;
            android.net.ConnectivityManager processBound = null;
            try {
                if (net == null) {
                    plain = new Socket();
                } else {
                    try {
                        plain = net.getSocketFactory().createSocket();
                    } catch (IOException be) {
                        // net.getSocketFactory() 在 createSocket() 里就调 netd bindSocket，
                        // 代理不开「允许绕过」时会直接 EPERM。此时退到**进程级绑定**：
                        // bindProcessToNetwork 走的是 netd setNetworkForProcess，
                        // 是另一条路径，不受 socket 绑定权限限制。窗口只覆盖 connect 这一下，
                        // 结束立刻解除（不影响进程里其它网络请求）。
                        if (!isEperm(be)) throw be;
                        if (android.os.Build.VERSION.SDK_INT < android.os.Build.VERSION_CODES.M) throw be;
                        android.net.ConnectivityManager cm = (android.net.ConnectivityManager)
                                mService.getSystemService(android.content.Context.CONNECTIVITY_SERVICE);
                        if (cm == null || !cm.bindProcessToNetwork(net)) {
                            SpeechLog.e("bindProcessToNetwork failed (cm=" + (cm != null) + ")");
                            throw be;
                        }
                        processBound = cm;
                        plain = new Socket();
                        SpeechLog.i("bindSocket denied, fallback to process-level bind");
                    }
                }
                plain.connect(new java.net.InetSocketAddress(a, PORT), CONNECT_TIMEOUT_MS);
                SSLSocket s = (SSLSocket) f.createSocket(plain, WS_HOST, PORT, true);
                SpeechLog.i("connect ok " + a.getHostAddress()
                        + (net != null ? (processBound != null ? " (bypass vpn, process-bind)" : " (bypass vpn)") : ""));
                return s;
            } catch (Exception e) {
                last = e;
                SpeechLog.e("connect " + a.getHostAddress() + ":" + PORT
                        + (net != null ? " [non-vpn]" : "") + " fail: " + e.getMessage());
                if (plain != null) {
                    try {
                        plain.close();
                    } catch (Throwable ignore) {
                    }
                }
            } finally {
                if (processBound != null) {
                    try {
                        processBound.bindProcessToNetwork(null);   // 立刻恢复，别影响别的请求
                    } catch (Throwable ignore) {
                    }
                }
            }
        }
        throw last != null ? last : new IOException("connect failed");
    }

    private static boolean isEperm(Throwable e) {
        String m = String.valueOf(e == null ? null : e.getMessage());
        return m.contains("EPERM") || m.contains("Operation not permitted");
    }

    private void saveHostIp(String ip) {
        try {
            android.content.SharedPreferences p = Function.getPref(mService);
            if (!ip.equals(p.getString("doubao_asr_host_ip", "")))
                p.edit().putString("doubao_asr_host_ip", ip).apply();
        } catch (Throwable ignore) {
        }
    }

    private String loadHostIp() {
        try {
            return Function.getPref(mService).getString("doubao_asr_host_ip", "");
        } catch (Throwable ignore) {
            return "";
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
        // ★ 2026-12-22：先拿池里那条「已握手、未建会话」的预热连接 —— 跳过 DNS+TCP+TLS+WS
        //   全流程（正常 120~350ms，抖动时 2.4s），首帧音频几乎不用排队补发。
        VoiceConn reused = tryReuseConn();
        if (reused != null) {
            mCurrConn = reused;
            mSocket = reused.socket;
            mOut = reused.out;
            mRecvThread = reused.recvThread; // 连接级 recvLoop 已常驻，不用重启
            reused.lastUsedAt = System.currentTimeMillis();
            SpeechLog.i("connect: reused prewarmed conn (skip handshake)");
            return;
        }
        VoiceConn conn = openConn(id);
        mCurrConn = conn;
        mSocket = conn.socket;
        mOut = conn.out;
        mRecvThread = conn.recvThread;
    }

    /**
     * 新建一条完整握手的连接（DNS → TCP → TLS → WS 101），并启动连接级 recvLoop。
     * <p>
     * ★ 2026-12-22：不碰 mCurrConn/mOut 等会话字段，只返回 VoiceConn —— 这样预热线程
     * 和会话线程可以同时各握各的手、互不覆盖（旧代码握手全写在 mSocket 字段上，
     * 两个线程同时连会互相把对方的 socket 置空）。
     */
    private VoiceConn openConn(Identity id) throws Exception {
        String q = "device_id=" + id.deviceId + "&aid=" + AID;
        if (id.installId != null && !id.installId.isEmpty()) q += "&iid=" + id.installId;
        SSLSocketFactory f = (SSLSocketFactory) SSLSocketFactory.getDefault();
        long t0 = System.currentTimeMillis();
        // ★ 2026-10-28：显式超时；DNS 单独做 + IP 缓存（见 connectAny）。
        //   先建普通 TCP（IPv4 优先、多地址依次尝试），再用**域名**包一层 TLS（SNI+证书校验）。
        // ⚠️ 端口一律走常量 PORT，别把超时常量当端口传（踩过）。
        // ★★ 2026-10-29：开着代理时绕开 VPN（详见 pickNonVpnNetwork 的注释）。
        android.net.Network nonVpn = pickNonVpnNetwork();
        SpeechLog.i("connect: bypassVpn=" + (nonVpn != null));
        SSLSocket sock = null;
        try {
            try {
                sock = connectAny(nonVpn, f);
            } catch (Exception e) {
                if (nonVpn == null) throw e;
                String msg = String.valueOf(e.getMessage());
                if (msg.contains("EPERM") || msg.contains("Operation not permitted")) {
                    // 代理不允许绕过（VpnTransportInfo.bypassable=false）⇒ 系统禁止绑定底层网络。
                    // 这是配置问题，App 侧无解，冷却 60s 别再白试。
                    mBindFailUntil = System.currentTimeMillis() + 60_000;
                    SpeechLog.e("bypass vpn blocked by vpn policy (bypassable=false),"
                            + " cooldown 60s; 代理 App 里打开「允许绕过 VPN」或把本应用加入直连名单");
                }
                SpeechLog.e("bypass vpn failed, fallback to default: " + msg);
                sock = connectAny(null, f);
            }
            mHandshakeSock = sock;   // cancel/destroy 可随时关掉它打断下面的阻塞读
            sock.setSoTimeout(0);
            OutputStream os = sock.getOutputStream();
            InputStream is = sock.getInputStream();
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
        // 握手响应给个上限，别无限期挂着。超时 → 抛错 → 上层自动重试。
        sock.setSoTimeout(HANDSHAKE_TIMEOUT_MS);
        while (off < head.length) {
            int n = is.read(head, off, head.length - off);
            if (n <= 0) break;
            total += n;
            off += n;
            if (total >= 4 && head[total - 4] == '\r' && head[total - 3] == '\n'
                    && head[total - 2] == '\r' && head[total - 1] == '\n') break;
        }
        String resp = new String(head, 0, total, StandardCharsets.UTF_8);
        sock.setSoTimeout(0);   // 握手过了：恢复常驻阻塞读（recvLoop 自己管生命周期）
        // ⚠️ 别用 contains("101") 判断握手成功，认 HTTP 状态行里的 " 101 "。
        String statusLine = resp.split("\r\n")[0];
        if (!statusLine.contains(" 101 "))
            throw new RuntimeException("WebSocket 握手失败: " + statusLine);
        Log.i(TAG, "ws connected: " + statusLine);
        // 关 Nagle（对齐豆包 native 栈默认行为）：实时音频是 50 帧/秒的小包。
        sock.setTcpNoDelay(true);
        long dt = System.currentTimeMillis() - t0;
        if (dt > SLOW_HANDSHAKE_MS) {
            // 握手慢（多为缓存 IP 那条路拥塞/半死）⇒ 清缓存，下次重新解析换节点
            saveHostIp("");
            SpeechLog.i("connect slow " + dt + "ms (> " + SLOW_HANDSHAKE_MS + "ms), clear cached ip");
        }
        VoiceConn conn = new VoiceConn(sock, is, os);
        conn.recvThread = new Thread(() -> recvLoop(conn), "DoubaoASR-Recv");
        conn.recvThread.start();
        return conn;
        } catch (Exception e) {
            closeQuietly(sock);
            throw e;
        } finally {
            if (mHandshakeSock == sock) mHandshakeSock = null;
        }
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

    /**
     * ★ 2026-12-16：recvLoop 改成<b>连接级常驻</b>（跨语音会话存活）。
     *
     * <p>为什么必须常驻：会话结束时<b>不关 socket</b>（连接留池复用），
     * 但 socket 里可能还有上一场残留的帧 —— 只有持续解析帧的 reader 才能
     * 干净地把它们丢掉。会话间切场不再重启 reader，就不存在「读到半帧」的窗口。
     *
     * <p>顺带承担两件事：
     * <ul>
     *   <li><b>保活</b>：连接空闲时 {@link #IDLE_PING_MS} 内收不到帧就发一次 WS ping。</li>
     *   <li><b>空闲回收</b>：超过 {@link #POOL_IDLE_MS} 没人说话 ⇒ 关连接，
     *       低频使用时和「每场新建」等价，不额外耗电。</li>
     * </ul>
     */
    private void recvLoop(VoiceConn conn) {
        try {
            // 空闲检查点 = 读超时。会话中服务端持续回帧，走不到超时分支。
            conn.socket.setSoTimeout((int) IDLE_PING_MS);
            while (conn.alive) {
                int b0;
                try {
                    b0 = conn.in.read();
                } catch (java.net.SocketTimeoutException t) {
                    long now = System.currentTimeMillis();
                    if (now - conn.lastUsedAt > POOL_IDLE_MS) {
                        SpeechLog.i("pool: conn idle " + (now - conn.lastUsedAt) + "ms, recycle");
                        conn.alive = false;
                        break;
                    }
                    if (mSessionActive) continue; // 会话中没帧属正常（在收音），别乱 ping
                    conn.sendPing();             // 空闲保活
                    continue;
                }
                if (b0 < 0) break;
                int b1 = conn.in.read();
                if (b1 < 0) break;
                boolean masked = (b1 & 0x80) != 0;
                int opcode = b0 & 0x0F;
                int len = b1 & 0x7F;
                if (len == 126) {
                    len = (conn.in.read() << 8) | conn.in.read();
                } else if (len == 127) {
                    len = 0;
                    for (int i = 0; i < 8; i++) len = (len << 8) | conn.in.read();
                }
                byte[] mask = null;
                if (masked) {
                    mask = new byte[4];
                    // ⚠️ read(byte[]) 可能读不满 4 字节（SSL 记录分段到达），必须读全，
                    //    否则掩码错位 ⇒ 整个 payload 解出来是乱码。
                    if (readFully(conn.in, mask, 0, 4) < 4) break;
                }
                byte[] payload = new byte[len];
                int got = 0;
                while (got < len) {
                    int n = conn.in.read(payload, got, len - got);
                    if (n < 0) break;
                    got += n;
                }
                if (masked) for (int i = 0; i < len; i++) payload[i] ^= mask[i & 3];
                if (opcode == 0x8) { // close
                    conn.alive = false;
                    break;
                } else if (opcode == 0x9) { // ping -> pong
                    conn.sendRaw(0xA, payload);
                } else if (opcode == 0xA) {
                    conn.lastPongAt = System.currentTimeMillis();
                } else if (opcode == 0x2 || opcode == 0x1) {
                    // ★ 串话保护：业务帧只在「会话活跃 + 这条连接正是当前场在用的」时
                    //   交给 handleMessage。空闲/已收尾期间到的业务帧（上一场残留的
                    //   result、60s 上限触发的一遍结果）一律丢弃 —— 否则会被写进
                    //   下一场状态，表现成「莫名多出一句上一轮的话」。
                    if (mSessionActive && conn == mCurrConn) handleMessage(payload);
                }
            }
        } catch (Throwable e) {
            if (conn.alive) Log.e(TAG, "recv error", e);
        } finally {
            // ★ 2026-12-16：recvLoop 退出（EOF / 读异常 / 帧中途超时 / close）⇒ 这条连接
            //   已经没人读帧了，必须标记死亡 —— 否则 alive 仍是 true，会被 tryReuseConn
            //   当成活连接「乐观复用」，音频发进黑洞、整场会话超时失败。
            conn.alive = false;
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
     * 解析一帧 ASR 结果，更新「这一场语音到目前为止的全部文字」。
     * <p>
     * 关键点：豆包服务端在每个 result 里都给了 {@code start_time}/{@code end_time}
     * （音频秒数），<b>段边界是显式标注的</b>，根本不需要靠文本相似度去猜
     * （10-24 之前那两版一直用公共前缀 / 2-gram Jaccard 猜「是不是同一段」，反复翻车）。
     * 实测一帧长这样：
     * <pre>
     *   (st=0.000, et=6.722) "好，我现在说一句，我看。看一下它识别…"   ← 整场累积（跨段）
     *   (st=0.000, et=2.422) "好，我现在说一句，我看。"                 ← 第 1 段
     *   (st=2.422, et=6.722) "看一下它识别…"                            ← 第 2 段
     * </pre>
     * 判据：某条 result 的 end_time 越过了「本帧里比它更晚的段起点」⇒ 它是整场累积。
     * 累积结果直接当整场文本用（段与段之间的标点它自己已经处理好了，自己拼会丢掉
     * 段尾那个「？」）；其余 result 落到 mSegs 里，只作「某帧没带累积结果」时的兜底。
     */
    private void parseResult(String payloadJson) {
        try {
            JSONObject jo = new JSONObject(payloadJson);
            org.json.JSONArray results = jo.optJSONArray("results");
            if (results == null || results.length() == 0) return;

            final int n = results.length();
            final long[] st = new long[n];
            final long[] et = new long[n];
            final String[] txt = new String[n];
            final boolean[] ok = new boolean[n];
            boolean anyFinal = false;
            long minStart = Long.MAX_VALUE, maxEnd = Long.MIN_VALUE;
            for (int k = 0; k < n; k++) {
                JSONObject r0 = results.optJSONObject(k);
                if (r0 == null) continue;
                String text = r0.optString("text", "");
                if (text.isEmpty()) continue;
                if (!r0.has("start_time") || !r0.has("end_time")) continue; // 空帧/无时间戳
                st[k] = Math.round(r0.optDouble("start_time", 0d) * 1000d);
                et[k] = Math.round(r0.optDouble("end_time", 0d) * 1000d);
                txt[k] = text;
                ok[k] = true;
                if (st[k] < minStart) minStart = st[k];
                if (et[k] > maxEnd) maxEnd = et[k];
                // ⚠️ 只认 is_interim / is_vad_finished 判「这条是最终版」。
                //    实测 stream_asr_finish 在**绝大多数 interim 帧上也是 true**
                //    （那是流级标志，不是单条结果的定稿标记），拿它判 final
                //    会把每一帧都当成 final。
                if (!r0.optBoolean("is_interim", true) || r0.optBoolean("is_vad_finished", false)) {
                    anyFinal = true;
                }
            }
            if (minStart == Long.MAX_VALUE) return; // 本帧没有任何可用结果

            // 1) 整场累积文本 = 「起点最早 + 终点最晚」的那条（可能有多条，取最长的）
            String cumulative = null;
            for (int k = 0; k < n; k++) {
                if (!ok[k] || st[k] != minStart || et[k] != maxEnd) continue;
                if (cumulative == null || txt[k].length() > cumulative.length()) cumulative = txt[k];
            }
            // 2) 其余结果按「段起始毫秒」入库，作为兜底。
            //    跨段的那条（end 越过下一个段起点）不能当某一段写进去，
            //    否则兜底拼接会把后面的段重复拼一遍。
            for (int k = 0; k < n; k++) {
                if (!ok[k]) continue;
                if (st[k] == minStart && et[k] == maxEnd) continue;
                long next = Long.MAX_VALUE;
                for (int j = 0; j < n; j++) {
                    if (ok[j] && st[j] > st[k] && st[j] < next) next = st[j];
                }
                if (next != Long.MAX_VALUE && et[k] > next) continue; // 还是累积结果
                String old = mSegs.get(st[k]);
                if (old == null || txt[k].length() >= old.length()) mSegs.put(st[k], txt[k]);
            }

            // 3) 整场文本：优先用服务端累积结果
            String total = cumulative != null ? cumulative : buildSegs();
            if (total == null || total.isEmpty()) return;

            mLastActivityAt = System.currentTimeMillis(); // 任何结果帧都算「还在说」
            if (anyFinal) {
                mGotFinal = true;
                mLastFinalAt = System.currentTimeMillis(); // 收尾时等修正版用
            }
            mPendingFinal = total; // 会话中只做预览，上屏由 finishSession() 统一提交一次
            // ★ 2026-10-25：记录「文本最后一次**变化**的时间」。
            //   收尾判据从「多久没收到帧」改成「多久文本没变化」—— 服务端在用户说完后
            //   可能还在持续重发同样的结果（实测同句连发 4 次），那时「没有新帧」永远
            //   不成立，只能等 60s 上限或兜底阈值，表现就是「说完了还红着 3 秒」。
            boolean changed = !total.equals(mLastTotal);
            if (changed) {
                mTextChangedAt = System.currentTimeMillis();
                mLastTotal = total;
            }
            // 同一份文本的重复帧（服务端二遍/三遍重发）不刷 UI，但上面两个计时已经刷新
            if (!anyFinal && !changed) return;
            if (anyFinal) {
                Log.i(TAG, "result final(pending): " + total);
            } else if (DEBUG_FRAME_LOG) {
                Log.i(TAG, "result partial: " + total);
            }
            if (!mPartialLogged) {
                mPartialLogged = true;
                SpeechLog.i("first result: len=" + total.length() + " final=" + anyFinal
                        + " dt=" + (mSessionStartedAt > 0 ? System.currentTimeMillis() - mSessionStartedAt : -1) + "ms");
            }
            post(() -> mListener.onPartial(total));
        } catch (Throwable e) {
            Log.w(TAG, "parse result fail: " + payloadJson);
        }
    }

    /** 把 mSegs 里各段文本按「段起始时间」拼成整场文字；没有内容时返回 null。 */
    private String buildSegs() {
        if (mSegs.isEmpty()) return null;
        StringBuilder sb = new StringBuilder();
        for (String s : mSegs.values()) sb.append(s);
        return sb.toString();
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
        SpeechLog.i("result FINAL len=" + delta.length() + " total=" + p.length());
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
        // ★ 2026-10-28：会话还没建立（录音先起、网络后连）⇒ 先压住，别丢。
        //   用户按下就开口的**第一两个字**全在这段窗口里，丢了就是「怎么没识别出前面」。
        if (!mSessionStarted || mOut == null) {
            final long now = System.currentTimeMillis();
            synchronized (mPendingAudio) {
                if (mPendingAudio.size() >= MAX_PENDING_FRAMES)
                    mPendingAudio.remove(0); // 极端情况（握手超 12s）丢最旧的，保证不 OOM
                mPendingAudio.add(new PendingFrame(Arrays.copyOf(audio, audio.length), now));
            }
            return;
        }
        sendAudioNow(audio, System.currentTimeMillis());
    }

    /** 把「等握手」期间攒下的音频按采集顺序补发（seq 随之单调递增，服务端不会乱序）。 */
    private void flushPendingAudio() {
        java.util.List<PendingFrame> q;
        synchronized (mPendingAudio) {
            if (mPendingAudio.isEmpty()) return;
            q = new java.util.ArrayList<>(mPendingAudio);
            mPendingAudio.clear();
        }
        SpeechLog.i("flush pending audio frames=" + q.size());
        for (PendingFrame f : q) sendAudioNow(f.data, f.ts);
    }

    private void sendAudioNow(byte[] audio, long ts) {
        mSeq++;
        mAudioFrames++;
        mAudioBytes += audio.length;
        String meta = "{\"extra\":{},\"timestamp_ms\":" + ts + "}";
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
        byte[] buf = encodeFrame(opcode, payload);
        synchronized (mSendLock) {
            if (mOut != null) {
                mOut.write(buf);
                mOut.flush();
                if (DEBUG_FRAME_LOG) {
                    Log.i(TAG, "send frame opcode=" + opcode + " payloadLen=" + payload.length
                            + " head=[" + hexHead(payload, 40) + "]");
                }
            }
        }
    }

    /**
     * WS 客户端帧编码（FIN + 掩码）。纯函数，不碰网络 —— 会话级发送走 {@link #sendFrame}
     * （写 mOut），连接级保活走 {@link VoiceConn#sendRaw}（写 conn.out，会话结束后 mOut 已置空）。
     */
    private byte[] encodeFrame(int opcode, byte[] payload) {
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
        return buf;
    }

    // ---------------- 预热连接池（2026-12-22 重做） ----------------
    //
    // ★★ 2026-12-22：旧版「会话结束把用过的连接交回池」实测一次都没命中：
    //   日志里 3 场正常收尾（cancelled=false）从未出现 releaseToPool 的日志 ——
    //   服务端收到 FinishTask 后就把连接关了，到 finally 时 alive 已是 false。
    //   协议上一条连接只服务一个任务，所以旧会话连接根本不能复用。
    //   现在改成「**预热全新连接**」：键盘弹出 / 会话结束后，后台先建好一条只完成
    //   DNS+TCP+TLS+WS 握手、**还没 StartTask** 的连接放池里（豆包输入法
    //   FRONTIER_X_POOL + launchPoolTask 同款思路）；用户点语音键时直接拿它发
    //   StartTask/StartSession，握手耗时为 0，先开麦期间攒的音频只有几帧。
    //   空闲 60s 仍由 recvLoop 回收（POOL_IDLE_MS），键盘收起 destroy() 时立刻关掉。

    /**
     * 后台预热一条新连接（单飞、不阻塞调用方）。键盘弹出、会话结束/取消后调用。
     */
    @Override
    public void prewarm() {
        if (mDestroyed || mRunning) return;
        VoiceConn p = mPooled;
        if (p != null && p.alive) return;   // 池里已经有一条热的
        if (mWarming) return;
        mWarming = true;
        new Thread(() -> {
            long t0 = System.currentTimeMillis();
            VoiceConn c = null;
            try {
                Identity id = ensureIdentity();
                c = openConn(id);
                long dt = System.currentTimeMillis() - t0;
                if (mDestroyed) {
                    closeConn(c);
                    SpeechLog.i("pool: prewarm discarded (destroyed)");
                    return;
                }
                VoiceConn prev = mPooled;
                mPooled = c;
                closeConn(prev);   // 单槽：极端并发残留的旧的一条关掉
                SpeechLog.i("pool: prewarm ready in " + dt + "ms");
            } catch (Throwable e) {
                if (c != null) closeConn(c);
                SpeechLog.e("pool: prewarm failed: " + e.getMessage());
            } finally {
                mWarming = false;
            }
        }, "DoubaoASR-Warm").start();
    }

    /** 延迟一点再预热（cancel 路径用：避免「取消后立刻重启」时白预热一条）。 */
    private void schedulePrewarm(long delayMs) {
        if (mDestroyed) return;
        if (delayMs <= 0) {
            prewarm();
            return;
        }
        android.os.Handler h = mService.getHandler();
        if (h != null) h.postDelayed(this::prewarm, delayMs);
        else prewarm();
    }

    /**
     * 从池里取出预热好的连接（已握手、未建会话）。
     *
     * @return 可用的连接；没有（为空 / 已死 / 空闲超时）⇒ null，调用方走全新握手
     */
    private VoiceConn tryReuseConn() {
        VoiceConn c = mPooled;
        mPooled = null;   // 先摘出来，避免被别的线程误用
        if (c == null) return null;
        long idle = System.currentTimeMillis() - c.lastUsedAt;
        if (!c.alive || idle > POOL_IDLE_MS) {
            SpeechLog.i("pool: discard prewarmed (alive=" + c.alive + ", idle=" + idle + "ms)");
            closeConn(c);
            return null;
        }
        // 预热连接还没建过会话，recvLoop 常驻读；EOF/服务端关闭会立刻把 alive 置 false，
        // 所以这里不必再发 ping 等 pong（那会在服务端不回 pong 时白加最多 2s 延迟）。
        SpeechLog.i("pool: reuse prewarmed conn (idle=" + idle + "ms)");
        return c;
    }

    /** 关闭连接（幂等）：标记死亡让 recvLoop 退出、关 socket、打断读线程。 */
    private void closeConn(VoiceConn c) {
        if (c == null) return;
        c.alive = false;
        closeQuietly(c.socket);
        if (c.recvThread != null) {
            try {
                c.recvThread.interrupt();
            } catch (Throwable ignore) {
            }
        }
    }

    /** 关当前会话在用的连接（可能还没建完 —— 半连接状态也要兜住）。 */
    private void closeSessionConn() {
        VoiceConn c = mCurrConn;
        mCurrConn = null;
        closeConn(c);
        if (mSocket != null) {   // 还没登记进 conn 的半连接（握手失败前）
            closeQuietly(mSocket);
            mSocket = null;
        }
        closeHandshakeSock();    // 正在握手中的 socket（openConn 里）也一并打断
    }

    /** 组件销毁：连池里待复用的连接也关掉。 */
    private void closePooled() {
        VoiceConn c = mPooled;
        mPooled = null;
        closeConn(c);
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

    /**
     * ★ 2026-11-23：把一帧 PCM 换算成波形要用的音量等级（0..1）。
     *
     * <p>旧实现是 `rms / 2500` 线性映射，问题很实在：正常说话 RMS 就 2000+，
     * 一下就顶到 1.0，静音时也有 0.1~0.2 ⇒ 波形永远在抖。
     *
     * <p>★★ 2026-11-23 实测数据（vivo，日志见 speech_debug.log 的 `audio lvl`）：
     * <pre>
     *   静音：db 在 -47 ~ -28 之间乱跳，floor≈-40      ← 单帧尖峰能到 -28
     *   说话：db -28 ~ -36，floor≈-51                  ← 说话时 AGC 压增益，底噪更低
     * </pre>
     * 两个关键结论：
     * <ol>
     *   <li><b>这台机器的麦克风开了 AGC</b>：静音时把底噪抬到 -40，说话时压到 -51。
     *       所以**绝对 dB 不可用**，只能看「比当前底噪高多少」；</li>
     *   <li><b>但相对值也分不开静音尖峰和说话</b>（都是 +12~15dB）。
     *       唯一可靠判据是**持续时间** —— 说话是持续的，尖峰只有一两帧。
     *       所以先对最近 5 帧（100ms）取<b>中位数</b>，把孤立尖峰滤掉。</li>
     * </ol>
     *
     * <p>算法：
     * <ol>
     *   <li>算本帧 dBFS（满量程 32768 = 0dB）；</li>
     *   <li>取最近 5 帧的中位数 med 当「当前电平」（抗 1~2 帧尖峰，窗口只有 100ms，不迟钝）；</li>
     *   <li>噪声地板：med 比地板低 ⇒ 快速跟下（0.30）；只比地板高不到 6dB ⇒
     *       极慢上抬（0.02，静音时 AGC 增益变化要能跟上）；高出 6dB 以上 ⇒
     *       判定为在说话，<b>地板冻结</b>（否则连续说话会把地板顶上去，波形反而塌掉）；</li>
     *   <li>比地板高 5dB 起算、高 22dB 算满，线性归一化；</li>
     *   <li>再套一层 `sin(x·π/2)` 软曲线（借豆包的形状），让中段更饱满。</li>
     * </ol>
     *
     * <p>起播前 400ms 强制返回 0：麦克风刚打开时 AGC 爬坡、还有启动爆音，读数不可信。
     */
    private float computeLevel(byte[] frame) {
        long sq = 0;
        for (int i = 0; i + 1 < frame.length; i += 2) {
            int s = (frame[i] & 0xff) | ((frame[i + 1] & 0xff) << 8);
            if (s >= 0x8000) s -= 0x10000;
            sq += (long) s * s;
        }
        double rms = Math.sqrt((double) sq / (frame.length / 2));
        float db = (float) (20 * Math.log10(rms / 32768.0 + 1e-7));
        if (db < -90f) db = -90f;

        // 环形窗口
        mLvlWin[mLvlWinPos] = db;
        mLvlWinPos = (mLvlWinPos + 1) % LVL_WIN;
        if (mLvlWinN < LVL_WIN) mLvlWinN++;

        // 中位数（5 帧 = 100ms 窗口，能滤掉 1~2 帧的孤立尖峰）
        System.arraycopy(mLvlWin, 0, mLvlSort, 0, mLvlWinN);
        java.util.Arrays.sort(mLvlSort, 0, mLvlWinN);
        float med = mLvlSort[mLvlWinN / 2];

        // 噪声地板
        // ⚠️ 2026-11-23 血泪：录音**第一帧是纯数字静音（-90dB）**。原来直接拿它当种子
        //   ⇒ floor=-92；而「缓慢上抬」只在 med < floor+6 时触发，真实电平 -47 比 -92
        //   高 45dB，永远进不了那个分支 ⇒ 地板一辈子卡在 -92，lv 恒等 100%，
        //   柱子一直顶满（用户看到的「一直是那个样子」）。两条修正：
        //   ① 种子跳过数字静音帧（med < -70 不采信）；
        //   ② 上抬不再是「只在 6dB 内」，而是始终允许，按距离分两档速率。
        float lv;
        boolean muted = med < -70f;   // 数字静音 / 门限以下：不采信，也不更新地板
        if (muted) {
            lv = 0f;
        } else {
            if (mFloorDb == 0f) {
                mFloorDb = med - 1f;                       // 用可信的第一帧做种子
            } else if (med < mFloorDb) {
                mFloorDb += (med - mFloorDb) * 0.30f;      // 快速跟随下降
            } else {
                // 上抬：离得近（<12dB，基本是静音/环境噪声漂移）走得快，
                //       离得远（≥12dB，在说话）几乎不动 —— 防止连说几秒把地板顶上去。
                float gap = med - mFloorDb;
                mFloorDb += gap * (gap < 12f ? 0.02f : 0.0005f);
            }

            // ★ 2026-11-23：跨度从 22dB 收到 16dB —— 用户实测「幅度没有豆包大」。
            //   豆包那条曲线是 sin(v·π)×2.5，v≈0.13 就顶满，非常敏感；
            //   我们这边 16dB 跨度等价于「比底噪高 21dB 就算满」，跟它的手感接近。
            lv = (med - mFloorDb - 5f) / 16f;
            if (lv < 0.06f) lv = 0f;                        // 死区：底噪抖动直接归零
            else if (lv > 1f) lv = 1f;
            // ★ 豆包的软曲线：中段更饱满（`sin(x*π/2)`，0→0、0.5→0.71、1→1）。
            //   豆包原版是 `sin(v*π)*2.5` 后截断，但那套是按它自己的 PCM 量级调的，
            //   我们这里已经在 dB 上归一化过了，只需要借它的「软膝」形状。
            lv = (float) Math.sin(lv * Math.PI / 2.0);
        }
        // 起播预热：读数不可信，先让波形保持安静
        if (mAudioMs < 400) lv = 0f;

        // 每秒落一条，方便回头校准（5f 起算 / 22f 满幅 / 0.06 死区）
        if (mAudioMs - mLastLvlLogMs >= 1000) {
            mLastLvlLogMs = mAudioMs;
            SpeechLog.i("audio lvl db=" + Math.round(db) + " med=" + Math.round(med)
                    + " floor=" + Math.round(mFloorDb)
                    + " lv=" + Math.round(lv * 100) + "% ms=" + mAudioMs);
        }
        return lv;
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
            // ★ 2026-11-22：排版口径 —— 这些键在豆包 APK 里是**语音识别请求**的参数
            //   （`SdkImpl` 构造 SAMICoreAsrContextCreateParameter.extra 时逐个 put）。
            //   实测把它们塞进 text_organization 的 body / query 都会被忽略（8 种组合输出一致），
            //   所以只能在 ASR 这一层给。
            // ★ 2026-11-23：键名与取值全部按豆包 1.5.6 classes.dex 反汇编对齐：
            //   - show_punc_type：`voice_input_punctuation_setting` 0..3，
            //     但上游 `if-eq` 链是 1→1 / 2→2 / 3→3 / **其余→4**，
            //     也就是「智能添加标点」要送 4 而不是 0。
            //   - format_space_at_newline：上游是 `put(String,int)`，1/0。
            //   - strong_ddc：布尔，`voice_input_words_model_setting == "jump"` 时为 true。
            //     这才是口水词档位；`enable_text_filter` 是「开了语音保存时固定写 false」
            //     的另一个开关，跟口水词无关（之前用错了）。
            try {
                android.content.SharedPreferences sp = Function.getPref(mService);
                // getInt/getBoolean 在类型不符时会抛 ClassCastException（老版本存过 int），
                // 统一走 all() 取值再自己判类型，别让一个键把整块参数带崩。
                java.util.Map<String, ?> all = sp.getAll();
                Object puncRaw = all.get("voice_punc_type");
                int punc = puncRaw instanceof Integer ? (Integer) puncRaw : 0;
                extra.put("show_punc_type", (punc >= 1 && punc <= 3) ? punc : 4);

                Object blankRaw = all.get("voice_para_blank");
                boolean blank = !(blankRaw instanceof Boolean) || (Boolean) blankRaw;
                extra.put("format_space_at_newline", blank ? 1 : 0);

                Object oralRaw = all.get("voice_oral_mode");
                boolean jump = "jump".equals(oralRaw)
                        || (oralRaw instanceof Integer && (Integer) oralRaw == 2);
                extra.put("strong_ddc", jump);

                SpeechLog.i("asr params: show_punc_type=" + extra.opt("show_punc_type")
                        + " format_space_at_newline=" + extra.opt("format_space_at_newline")
                        + " strong_ddc=" + extra.opt("strong_ddc")
                        + " (raw punc=" + puncRaw + " blank=" + blankRaw + " oral=" + oralRaw + ")");
            } catch (Throwable ignored) {
            }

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
        // ★ 2026-10-29：先还音频焦点 + 还原媒体音量 —— 声音立刻恢复，别等到 socket 关完
        abandonVoiceAudioFocus();
        restoreMediaAfterVoice();
        synchronized (mPendingAudio) {
            mPendingAudio.clear(); // 会话结束：没来得及补发的音频一起丢掉
        }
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
            if (mRecorder != null) {
                mRecorder.stop();
                mRecorder.release();
                mRecorder = null;
            }
        } catch (Throwable ignore) {
        }
        // ★ 2026-12-16：连接生命周期移交连接池 —— cleanup() 不再关 socket、
        //   不再 interrupt recvThread（否则池里那条待复用的连接会被误杀）。
        //   关连接是 run() finally（stale/cancel → closeConn）、cancel()/destroy()
        //   （closeSessionConn/closePooled）的职责。
        //   mOut 的清空必须与 sendFrame 的写操作共用同一把锁：否则旧线程可能
        //   刚通过 mOut != null 判空、cleanup 就把 mOut 置空 ⇒ NPE。
        synchronized (mSendLock) {
            mSocket = null;
            mOut = null;
        }
    }
}
