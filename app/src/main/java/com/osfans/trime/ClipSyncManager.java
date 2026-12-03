/*
 * 本地定制（2026-10-22）：SyncClipboard 剪贴板同步 —— 第一期「纯文本」。
 *
 * <p>协议（见 https://github.com/Jeric-X/SyncClipboard/blob/master/README.md 「API」节）是
 * <b>WebDAV 兼容</b>的四个接口，因此同一份代码既能打官方服务器
 * （桌面客户端内置服务器 / SyncClipboard.Server / Docker），也能打 NextCloud、AList
 * 这类 WebDAV 网盘：
 *
 * <pre>
 *   GET  /SyncClipboard.json      取远端剪贴板元信息（type/hash/text/hasData/dataName）
 *   GET  /file/{dataName}         下载正文（hasData=true 时）
 *   PUT  /SyncClipboard.json      推送元信息（Text 内联时这一个请求就够）
 *   PUT  /file/{dataName}         上传正文（第二期做图片/文件时用）
 * </pre>
 *
 * <p>认证走 Basic Auth（user/password）。hash 算法（docs/Hash.md）：
 * 纯文本 = {@code SHA256(UTF8(内容))}，大写十六进制。
 *
 * <p><b>为什么输入法里能做「无感同步」</b>：Android 10+ 起只有「当前聚焦的 App」和
 * 「默认输入法」能读系统剪贴板。trime2 作为默认 IME 天生有读特权，这正是
 * fcitx5-android 的 SyncClipboard 插件（qh7574/Fcitx5-SyncClipboard）能做成的根本原因。
 *
 * <p><b>防循环</b>（fcitx5 插件同款思路）：记住 {@link #lastRemoteHash}（最近一次从
 * 服务器拿到的）和 {@link #lastPushedHash}（最近一次推上去的）。本地变更若 hash 命中
 * 这两个值之一，就是「服务器刚推下来、系统又通知回来了」，直接跳过不推。
 *
 * <p><b>轮询时机</b>：只在键盘显示期间轮询（onWindowShown 起、onWindowHidden 停）。
 * 息屏/后台无感同步要前台服务，属第二期（见该类末尾的 TODO）。
 */
package com.osfans.trime;

import android.content.Context;
import android.net.ConnectivityManager;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.net.NetworkRequest;
import android.net.Uri;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;

import org.json.JSONObject;

import java.io.File;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import okhttp3.Credentials;
import okhttp3.MediaType;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.RequestBody;
import okhttp3.Response;

public final class ClipSyncManager {

    private static final String TAG = "ClipSync";
    private static final MediaType JSON = MediaType.parse("application/json; charset=utf-8");

    /** 内联文本上限：超过这个长度第一期直接不推（走 /file/ 分卷属第二期）。 */
    private static final int MAX_INLINE = 200 * 1024;

    /** 图片/文件同步的字节上限（10MB）：超过就不推，避免把流量和内存打爆。 */
    private static final int MAX_FILE_BYTES = 10 * 1024 * 1024;

    /** 同步下来的图片落盘目录：getExternalFilesDir("sync")（FileProvider 已暴露）。 */
    private static final String SYNC_DIR = "sync";

    /** 键盘弹出后延迟这么久再开始轮询，避开 IME 启动瞬间的卡顿。 */
    private static final long FIRST_POLL_DELAY_MS = 800L;

    private final Context appContext;

    private static volatile ClipSyncManager sInstance;

    /**
     * ★★ 2026-10-31：**手动推送的结果**，给 Lua 面板读取（{@link #takePushResult()}）。
     *
     * <p>为什么要这条通道：这台 vivo 上 Toast 在键盘弹起时根本不显示（实测 90 次推送，
     * {@code toast()} 每次都执行、落盘日志都有，用户却一个都没看见）⇒ 光靠 Toast 用户
     * 完全没有反馈，分不清「推成功了」「被覆盖了」「根本没推」。所以结果同时存到这里，
     * 由 clip.lua 轮询取走、显示在面板顶部的状态条上 —— 那条一定看得见。
     */
    private static volatile String sLastPushResult = "";

    private final OkHttpClient client;
    private final ExecutorService io = Executors.newSingleThreadExecutor();
    private final Handler main = new Handler(Looper.getMainLooper());
    /**
     * 轮询任务。
     *
     * <p>⚠️ 必须经 IO 线程执行：这个 Runnable 是挂在主线程 Handler 上计时的，
     * 直接在它里面发 HTTP 会抛 {@code NetworkOnMainThreadException}
     * （2026-10-22 首版就是这么写的，真机日志每条 poll 都炸）。
     * 单线程 Executor 顺带保证「上一次没跑完下一次不会并发」。
     */
    private final Runnable pollTask = () -> io.execute(ClipSyncManager.this::poll);

    /** 最近一次从服务器拿到的 hash（拉取成功后更新）。 */
    private volatile String lastRemoteHash = "";
    /** 最近一次成功推上去的 hash。 */
    private volatile String lastPushedHash = "";
    /**
     * 最近一次从服务器拿到的**内容** hash（= transferDataHash，图片/文件用）。
     *
     * <p>⚠️ 图片不能只用 profile hash 防循环：profile hash = SHA256(文件名|内容hash)，
     * 而我们上传时会重新生成一个时间戳文件名 ⇒ 同一张图推回去 hash 必然不同，
     * 去重失效，图片会在两台设备之间来回弹（2026-10-12 真机实测到的循环）。
     * 所以图片按**字节内容**判重，与文件名无关。
     */
    private volatile String lastRemoteContentHash = "";
    private volatile boolean polling = false;
    /**
     * 连续失败次数（服务器不可达 / 超时 / 传输损坏）。
     *
     * <p>⚠️ 2026-10-23 加：原来失败也按固定间隔重排，而连接超时是 5 秒 ——
     * 服务器不通时等于「5 秒超时 + 立刻再撞」，键盘开着的整段时间射频一直在被唤醒，
     * 比正常轮询耗电大一个数量级且毫无意义。现在失败按 2 的幂退避，封顶 1 分钟。
     */
    private int failStreak = 0;
    /** 失败退避上限：1 分钟。 */
    private static final long MAX_BACKOFF_MS = 60_000L;
    /** 连续不可达超过这么久 ⇒ 判定「已经不在这个局域网了」，彻底停掉轮询。 */
    private static final long SUSPEND_AFTER_MS = 5 * 60_000L;
    /** 第一次失败的时刻（0 = 当前没有失败链）。 */
    private long failSinceMs = 0;
    /** 已进入「暂停」状态：服务器长时间不可达，轮询完全停掉，等事件唤醒。 */
    private volatile boolean suspended = false;
    /** 键盘是否显示中（暂停时 polling 会被置 false，所以另记一个）。 */
    private volatile boolean keyboardVisible = false;
    /** 网络回调（见 registerNetworkWatch）。 */
    private ConnectivityManager.NetworkCallback netCallback;
    /** 上次因网络变化而触发的探测时刻，用于抑制网络抖动时的连环唤醒。 */
    private long lastNetProbeMs = 0;
    private static final long NET_PROBE_MIN_GAP_MS = 10_000L;
    /**
     * 当前网络的「指纹」（{@link Network#getNetworkHandle()}）。
     *
     * <p>⚠️ 为什么需要它：服务器只在**单位局域网**可达，而用户在家也连着 WiFi ——
     * 也就是说「有网络」不等于「服务器可达」。如果键盘一弹出就复位退避，
     * 在家打一晚上字就是反复撞 5 秒超时。所以只有**网络指纹变了**（换网）才复位退避，
     * 同一个网络下键盘反复弹出只做廉价探活（见 {@link #probeThenResume}）。
     */
    private volatile String lastNetId = "";
    /** 廉价探活（TCP connect）的时刻，键盘频繁弹出时 60 秒内最多探一次。 */
    private long lastProbeMs = 0;
    private static final long PROBE_MIN_GAP_MS = 60_000L;
    /** 廉价探活的连接超时：服务器不在这个网段时，800ms 就能判死，不必等满 HTTP 的 5 秒。 */
    private static final int PROBE_TIMEOUT_MS = 800;
    /**
     * 最近一次成功 / 失败的时刻与原因。
     *
     * <p>为什么要记：部分 ROM（本机 vivo）会把第三方应用的 logcat 全部滤掉，
     * 只靠日志根本看不到「现在是在轮询、在退避、还是已暂停」。设置页「同步状态」
     * 就是读这三个字段（见 {@link #getStatusText()}）。
     */
    private volatile long lastOkMs = 0;
    private volatile long lastFailMs = 0;
    private volatile String lastErr = "";

    private ClipSyncManager(Context app) {
        this.appContext = app;
        client = new OkHttpClient.Builder()
                .connectTimeout(5, TimeUnit.SECONDS)
                .readTimeout(8, TimeUnit.SECONDS)
                .writeTimeout(8, TimeUnit.SECONDS)
                .retryOnConnectionFailure(true)
                .build();
        registerNetworkWatch();
    }

    /**
     * 网络状态监听 —— 这是「回到局域网」的判定依据。
     *
     * <p>核心思路：**不去轮询猜「我还在不在家」，让系统在网络变化时叫醒我们。**
     * 连上 WiFi / WiFi 掉线切移动数据 / 关掉飞行模式，系统都会回调 onAvailable；
     * 收到就把退避和暂停状态清掉、立刻探一次。
     *
     * <p>这样「服务器长时间不可达就停掉轮询」才是安全的：停掉之后不靠定时器复活，
     * 而是靠事件复活，回到局域网几乎立刻恢复（延迟 = 一次探测）。
     *
     * <p>代价：需要 ACCESS_NETWORK_STATE（普通权限，安装即授予，无弹窗）。
     */
    private void registerNetworkWatch() {
        try {
            final ConnectivityManager cm =
                    (ConnectivityManager) appContext.getSystemService(Context.CONNECTIVITY_SERVICE);
            if (cm == null) return;
            netCallback = new ConnectivityManager.NetworkCallback() {
                @Override
                public void onAvailable(Network network) {
                    onNetworkChanged(network);
                }
                // onLost 故意不处理：网络消失时探测必然失败，纯浪费一次唤醒。
                // 切到别的网络时系统会再发一次 onAvailable，够用了。
            };
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                cm.registerDefaultNetworkCallback(netCallback);
            } else {
                // API 21~23 没有 default 回调，退化成「任何带 INTERNET 能力的网络」，
                // 同样只在网络出现时触发，行为一致。
                NetworkRequest req = new NetworkRequest.Builder()
                        .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                        .build();
                cm.registerNetworkCallback(req, netCallback);
            }
            Log.i(TAG, "network watch registered");
        } catch (Throwable t) {
            Log.w(TAG, "network watch 注册失败: " + t);
        }
    }

    /**
     * 网络变了：清退避/暂停，键盘正显示就立刻探一次。
     *
     * <p>⚠️ 只有**网络指纹变了**才算「换了网」。同一网络重复回调（信号抖动）不复位，
     * 否则退避会被打回原点，等于白退避。
     *
     * <p>为什么指纹判定是关键：服务器只在单位局域网可达，家里也连着 WiFi。
     * 家→单位 会换 Network ⇒ 指纹变 ⇒ 立刻试；在家反复开关键盘 ⇒ 指纹不变 ⇒ 只走廉价探活。
     */
    private void onNetworkChanged(Network network) {
        if (!KeyboardPrefs.clipSyncEnabled()) return;
        String id = netId(network);
        String prev = lastNetId;
        lastNetId = id;
        if (id.equals(prev)) return;   // 同一个网，不当作「换网」
        long now = System.currentTimeMillis();
        if (now - lastNetProbeMs < NET_PROBE_MIN_GAP_MS) return;
        lastNetProbeMs = now;
        boolean wasSuspended = suspended;
        boolean wasFailing = failStreak > 0;
        suspended = false;
        failStreak = 0;
        failSinceMs = 0;
        lastProbeMs = 0;   // 换了网，允许键盘弹出时立刻再探
        if (!keyboardVisible) {
            Log.i(TAG, "换网(" + id + ")，键盘未显示，等弹出再试");
            return;
        }
        Log.i(TAG, "换网(" + id + ")，立即重试"
                + (wasSuspended ? "（从暂停恢复）" : wasFailing ? "（复位退避）" : ""));
        polling = true;
        main.removeCallbacks(pollTask);
        main.postDelayed(pollTask, 300);
    }

    private static String netId(Network n) {
        if (n == null) return "";
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) return String.valueOf(n.getNetworkHandle());
        return n.toString();
    }

    /**
     * 廉价探活：只做 TCP connect（{@link #PROBE_TIMEOUT_MS}），不发 HTTP。
     *
     * <p>在家时服务器不在这个网段，HTTP 要等满 5 秒连接超时；TCP 探活 800ms 就能判死，
     * 差 6 倍。通了才恢复轮询（通不代表 HTTP 一定成功，但足够当「可以试了」的闸门）。
     */
    private boolean cheapProbe(String base) {
        java.net.Socket s = new java.net.Socket();
        try {
            java.net.URL u = new java.net.URL(base);
            int port = u.getPort() > 0 ? u.getPort() : ("https".equals(u.getProtocol()) ? 443 : 80);
            s.connect(new java.net.InetSocketAddress(u.getHost(), port), PROBE_TIMEOUT_MS);
            return true;
        } catch (Throwable t) {
            return false;
        } finally {
            try { s.close(); } catch (Throwable ignore) { }
        }
    }

    /** IO 线程：探活通了就复位并恢复轮询；不通就保持暂停（等换网 / 手动同步）。 */
    private void probeThenResume() {
        String base = baseUrl();
        if (base.isEmpty()) return;
        boolean ok = cheapProbe(base);
        if (!ok) {
            Log.i(TAG, "探活不通，保持暂停（" + base + "）");
            return;
        }
        Log.i(TAG, "探活通了，恢复轮询（" + base + "）");
        main.post(() -> {
            suspended = false;
            failStreak = 0;
            failSinceMs = 0;
            polling = true;
            main.removeCallbacks(pollTask);
            main.postDelayed(pollTask, 200);
        });
    }

    /** 在 IME Service / 设置页里调用（幂等，重复调用只保留第一个）。 */
    public static void init(Context context) {
        if (sInstance == null) {
            synchronized (ClipSyncManager.class) {
                if (sInstance == null) sInstance = new ClipSyncManager(context.getApplicationContext());
            }
        }
    }

    public static void destroy() {
        ClipSyncManager m = sInstance;
        if (m == null) return;
        m.stopPolling();
        if (m.netCallback != null) {
            try {
                ConnectivityManager cm =
                        (ConnectivityManager) m.appContext.getSystemService(Context.CONNECTIVITY_SERVICE);
                if (cm != null) cm.unregisterNetworkCallback(m.netCallback);
            } catch (Throwable ignore) {
                // 没注册成功/已注销，忽略
            }
            m.netCallback = null;
        }
        m.io.shutdownNow();
        sInstance = null;
    }

    // ══════════════════════════════════════════════════════════════════
    // 对外入口
    // ══════════════════════════════════════════════════════════════════

    /** 键盘显示：开始轮询。未启用 / 未配置地址时什么都不做。 */
    public static void startPolling() {
        ClipSyncManager m = sInstance;
        if (m == null || !KeyboardPrefs.clipSyncEnabled()) return;
        m.keyboardVisible = true;
        boolean wasBad = m.suspended || m.failStreak > 0;
        if (!wasBad) {
            if (m.polling) return;
            m.polling = true;
            m.main.removeCallbacks(m.pollTask);
            m.main.postDelayed(m.pollTask, FIRST_POLL_DELAY_MS);
            Log.i(TAG, "polling start, interval=" + KeyboardPrefs.clipSyncInterval() + "ms");
            return;
        }
        // ⚠️ 已知不可达（最常见就是「在家」：连着家里 WiFi，但服务器只在单位局域网）：
        //    **不复位退避**，否则在家打一晚上字，每次开键盘都白撞 5 秒 HTTP 超时；
        //    只做一次 800ms TCP 探活（60 秒内最多一次），通了才真正恢复轮询。
        long now = System.currentTimeMillis();
        if (now - m.lastProbeMs < PROBE_MIN_GAP_MS) return;
        m.lastProbeMs = now;
        m.io.execute(m::probeThenResume);
    }

    /** 键盘隐藏：停轮询省电。 */
    public static void stopPolling() {
        ClipSyncManager m = sInstance;
        if (m == null) return;
        m.keyboardVisible = false;
        m.polling = false;
        m.main.removeCallbacks(m.pollTask);
    }

    /** 立刻拉一次（设置页「立即同步」按钮用；不管 polling 状态，也清掉退避/暂停）。 */
    public static void syncNow() {
        ClipSyncManager m = sInstance;
        if (m == null) return;
        m.suspended = false;
        m.failStreak = 0;
        m.failSinceMs = 0;
        m.io.execute(m::poll);
    }

    /**
     * 设置页「同步状态」用：一行话说清现在在干什么。
     *
     * <p>为什么要有：部分 ROM（本机 vivo）会把第三方应用的 logcat 整个滤掉，
     * 不看界面根本分不清「在轮询」「在退避」「已暂停」——而这三者的行为差异很大。
     */
    public static String getStatusText() {
        ClipSyncManager m = sInstance;
        if (m == null) return "未启动：先弹出一次键盘，或点下面的「立即同步一次」";
        if (!KeyboardPrefs.clipSyncEnabled()) return "未启用";
        if (m.baseUrl().isEmpty()) return "未配置服务器地址";
        String ok = m.lastOkMs > 0 ? "，上次成功 " + hhmmss(m.lastOkMs) : "";
        if (m.suspended) {
            return "已暂停：服务器不可达（" + (m.lastErr.isEmpty() ? "连接超时" : m.lastErr)
                    + "）。换到能访问的网络、或点「立即同步一次」即恢复";
        }
        if (m.failStreak > 0) {
            return "重试中：连续失败 " + m.failStreak + " 次（" + m.lastErr + "）";
        }
        if (m.polling) {
            return "运行中：每 " + (KeyboardPrefs.clipSyncInterval() / 1000f) + " 秒一轮" + ok;
        }
        return "待机（键盘收起时不同步）" + ok;
    }

    private static String hhmmss(long ms) {
        return new SimpleDateFormat("HH:mm:ss", java.util.Locale.US).format(new Date(ms));
    }

    /**
     * 本地剪贴板变了（由 {@link TrimeService} 的 OnPrimaryClipChangedListener 调用）。
     *
     * <p>在 IO 线程做，不阻塞输入法主线程；hash 命中远端/最近推送值时直接跳过（防循环）。
     */
    public static void onLocalClip(String text) {
        ClipSyncManager m = sInstance;
        if (m == null || !KeyboardPrefs.clipSyncEnabled()) return;
        if (text == null || text.isEmpty()) return;
        m.io.execute(() -> m.push(text));
    }

    // ══════════════════════════════════════════════════════════════════
    // 拉取
    // ══════════════════════════════════════════════════════════════════

    private void poll() {
        // 2026-10-23：原来每轮打 3 条 Log.i（还要读 4 次 pref 拼字符串），
        // 5 秒一轮 ⇒ 一小时 2000+ 条日志纯属白烧。现在静默轮询，只在
        // 「拉到新内容 / 出错 / 恢复」时说话（见下面的 Log.i / Log.w）。
        if (!KeyboardPrefs.clipSyncEnabled()) {
            Log.w(TAG, "poll: 未启用，停");
            stopPolling();
            return;
        }
        final String base = baseUrl();
        if (base.isEmpty()) {
            Log.w(TAG, "poll: 地址为空，跳过");
            schedule();
            return;
        }
        try {
            Request req = new Request.Builder()
                    .url(base + "/SyncClipboard.json")
                    .header("Authorization", auth())
                    .get()
                    .build();
            try (Response resp = client.newCall(req).execute()) {
                if (!resp.isSuccessful()) {
                    Log.w(TAG, "poll: HTTP " + resp.code() + " " + base);
                    scheduleAfterFailure("HTTP " + resp.code());
                    return;
                }
                String body = resp.body().string();
                JSONObject o = new JSONObject(body);
                String hash = o.optString("hash");

                // 没有 hash 时协议允许用 type/text 判断相等性，但为了不误推/误拉，
                // 一律要求 hash（官方客户端"应尽量提供"，实际都会给）。
                if (hash.isEmpty()) {
                    Log.w(TAG, "poll: profile 没有 hash，跳过");
                    scheduleAfterFailure("profile 无 hash");
                    return;
                }
                // 命中「我刚推上去的」或「上次拉下来的」⇒ 无变化（正常一轮，复位退避）
                if (hash.equals(lastPushedHash) || hash.equals(lastRemoteHash)) {
                    scheduleOk();
                    return;
                }
                String type = o.optString("type");
                if ("Text".equals(type)) {
                    // ── 纯文本：短文本内联在 text 字段，长文本走 /file/ ──
                    String text;
                    if (o.optBoolean("hasData")) {
                        String dataName = o.optString("dataName");
                        text = download(base, dataName);
                        if (text == null) {
                            scheduleAfterFailure("下载正文失败");
                            return;
                        }
                    } else {
                        text = o.optString("text");
                    }
                    // 校验 hash（宽松：不一致也照用，只记日志，避免服务端实现差异导致不同步）
                    String local = sha256(text);
                    if (local != null && !local.equalsIgnoreCase(hash)) {
                        Log.w(TAG, "poll: hash 不一致，仍采用（remote=" + hash + " local=" + local + "）");
                    }
                    lastRemoteHash = hash;
                    Log.i(TAG, "poll: 拉到新文本，len=" + text.length());
                    applyRemote(text);
                } else if ("Image".equals(type) || "File".equals(type)) {
                    // ── 图片 / 单文件：正文在 /file/{dataName}，hash 口径见 docs/Hash.md ──
                    if (!o.optBoolean("hasData")) {
                        Log.w(TAG, "poll: " + type + " 没有 hasData，跳过");
                        schedule();
                        return;
                    }
                    String dataName = o.optString("dataName");
                    byte[] data = downloadBytes(base, dataName);
                    if (data == null) {
                        scheduleAfterFailure("下载文件失败");
                        return;
                    }
                    // 1) 字节完整性：transferDataHash = SHA256(文件字节)（协议要求校验）
                    String tdh = o.optString("transferDataHash");
                    if (!tdh.isEmpty()) {
                        String actual = sha256Bytes(data);
                        if (actual == null || !tdh.equalsIgnoreCase(actual)) {
                            Log.w(TAG, "poll: transferDataHash 校验失败，丢弃（remote=" + tdh
                                    + " actual=" + actual + "）");
                            scheduleAfterFailure("传输校验失败");
                            return;
                        }
                    }
                    // 2) profile hash = SHA256(fileName + "|" + 内容SHA256大写)（用于去重口径一致）
                    String contentHash = sha256Bytes(data);
                    if (contentHash != null) {
                        String expect = sha256(dataName + "|" + contentHash.toUpperCase(java.util.Locale.US));
                        if (expect != null && !expect.equalsIgnoreCase(hash)) {
                            Log.w(TAG, "poll: profile hash 不一致，仍采用（remote=" + hash
                                    + " local=" + expect + "）");
                        }
                    }
                    if (data.length > MAX_FILE_BYTES) {
                        // 记下 hash：否则每 5 秒把同一个超限文件重下一遍（10MB × 720 次/小时）
                        Log.w(TAG, "poll: 文件 " + data.length + " 字节超限，跳过");
                        lastRemoteHash = hash;
                        schedule();
                        return;
                    }
                    lastRemoteHash = hash;
                    lastRemoteContentHash = contentHash;
                    Log.i(TAG, "poll: 拉到新" + type + "，" + data.length + " 字节，name=" + dataName);
                    applyRemoteFile(data, dataName, type);
                } else {
                    // Group（多文件/文件夹）暂不支持
                    Log.i(TAG, "poll: 暂不支持的类型 " + type + "，跳过");
                    lastRemoteHash = hash;
                }
            }
        } catch (Exception e) {
            Log.w(TAG, "poll: " + e);
            scheduleAfterFailure(e.getClass().getSimpleName());
            return;
        }
        scheduleOk();
    }

    /** hasData=true 时把正文从 /file/{dataName} 取回来（按 UTF-8 文本解码）。 */
    private String download(String base, String dataName) {
        try {
            Request req = new Request.Builder()
                    .url(base + "/file/" + dataName)
                    .header("Authorization", auth())
                    .get()
                    .build();
            try (Response resp = client.newCall(req).execute()) {
                if (!resp.isSuccessful()) {
                    Log.w(TAG, "download: HTTP " + resp.code());
                    return null;
                }
                return resp.body().string();
            }
        } catch (Exception e) {
            Log.w(TAG, "download: " + e);
            return null;
        }
    }

    /**
     * 把远端文本写进系统剪贴板。
     *
     * <p>必须回主线程（ClipboardManager 的约束 + setPrimaryClip 会同步触发
     * OnPrimaryClipChangedListener，里面要碰 View / 历史列表）。
     *
     * <p>写系统剪贴板后，{@link TrimeService} 的监听器会自己把内容加进历史
     * （{@code clipboard.json}）并显示工具栏药丸 ⇒ 用户主题里的 Lua 剪贴板面板
     * （scripts/clip.lua）读同一份历史，**零改动**就能看到同步来的内容。
     */
    private void applyRemote(String text) {
        main.post(() -> {
            TrimeService svc = TrimeService.getInstance();
            if (svc == null) {
                Log.w(TAG, "applyRemote: TrimeService 不在，丢弃");
                return;
            }
            svc.applySyncedClip(text);
        });
    }

    /** hasData=true 时把二进制正文从 /file/{dataName} 取回来（图片/文件用）。 */
    private byte[] downloadBytes(String base, String dataName) {
        try {
            Request req = new Request.Builder()
                    .url(base + "/file/" + dataName)
                    .header("Authorization", auth())
                    .get()
                    .build();
            try (Response resp = client.newCall(req).execute()) {
                if (!resp.isSuccessful()) {
                    Log.w(TAG, "downloadBytes: HTTP " + resp.code());
                    return null;
                }
                return resp.body().bytes();
            }
        } catch (Exception e) {
            Log.w(TAG, "downloadBytes: " + e);
            return null;
        }
    }

    /**
     * 把远端图片/文件落到本地并塞进系统剪贴板。
     *
     * <p>落在 {@code getExternalFilesDir("sync")} 下（FileProvider 的
     * {@code external-files-path} 已覆盖该目录，见 provider_paths.xml），
     * 文件名沿用服务器的 {@code dataName}（{@code Image_xxxx.png} 这种）。
     */
    private void applyRemoteFile(byte[] data, String dataName, String type) {
        // ★ 2026-10-22 落盘放在 IO 线程（这里本来就是 poll 的线程），只有「塞剪贴板」才回主线程：
        //   一次最多 10MB 的写盘放主线程会明显卡键盘。
        File f;
        try {
            File dir = new File(appContext.getExternalFilesDir(null), SYNC_DIR);
            if (!dir.exists() && !dir.mkdirs()) {
                Log.w(TAG, "applyRemoteFile: 建目录失败 " + dir);
                return;
            }
            f = new File(dir, dataName);
            java.io.FileOutputStream fos = new java.io.FileOutputStream(f);
            try {
                fos.write(data);
            } finally {
                fos.close();
            }
        } catch (Exception e) {
            Log.w(TAG, "applyRemoteFile: 写文件失败 " + e);
            return;
        }
        final File file = f;
        main.post(() -> {
            TrimeService svc = TrimeService.getInstance();
            if (svc == null) {
                Log.w(TAG, "applyRemoteFile: TrimeService 不在，丢弃");
                return;
            }
            try {
                Uri uri = android.content.FileProvider.getUriForFile(
                        svc, svc.getPackageName() + ".fileprovider", file);
                String mime = mimeFromName(dataName);
                Log.i(TAG, "applyRemoteFile: uri=" + uri);
                svc.applySyncedFile(uri, mime, dataName);
            } catch (Exception e) {
                Log.w(TAG, "applyRemoteFile: " + e);
            }
        });
    }

    // ══════════════════════════════════════════════════════════════════
    // 推送
    // ══════════════════════════════════════════════════════════════════

    private void push(String text) {
        push(text, false);
    }

    /**
     * ★★ 2026-10-31 新增：在主线程弹一条提示。
     *
     * <p>为什么放在 Java 侧：手动右滑原来由 Lua 无条件弹「已推送到电脑」——它调完
     * {@code forcePush()} 立刻弹，**根本不知道 Java 那边推没推成功**（可能被防循环
     * 判重跳过、可能 HTTP 失败、可能超长跳过），于是出现「手机说已同步、电脑端啥也没有」。
     * 现在改由这里在**拿到 HTTP 200 并回查过服务器 hash** 之后再说话，提示才可信。
     *
     * <p>推送都在 {@code io} 单线程上跑，Toast 必须在主线程 ⇒ 走 TrimeService.sendMsg
     * （内部 mHandler.post，线程安全）；拿不到服务实例时退回 Handler.post。
     */
    private void toast(final String msg) {
        dbg("toast: " + msg);
        sLastPushResult = msg;
        try {
            TrimeService svc = TrimeService.getInstance();
            if (svc != null) {
                svc.sendMsg(msg);
                return;
            }
        } catch (Throwable ignored) {
            // 落到下面的 Handler 分支
        }
        new android.os.Handler(android.os.Looper.getMainLooper()).post(() ->
                android.widget.Toast.makeText(appContext, msg, android.widget.Toast.LENGTH_SHORT).show());
    }

    /**
     * 落盘调试日志（{@code Android/data/com.nirenr.trime/files/toast_debug.txt}）。
     *
     * <p>为什么要落盘：这台 vivo 的 {@code persist.sys.log.ctrl=no}，第三方 logcat 全被吞，
     * {@code adb logcat} 抓不到本应用任何一行。排查「提示到底有没有发」只能写文件。
     * 只记录手动推送这条链路，量很小，不影响性能。
     */
    /**
     * ★★ 2026-10-31：取走「最近一次手动推送的结果」给 Lua 面板显示（取一次就清空）。
     *
     * <p>配合 {@link #sLastPushResult}：clip.lua 推完右滑后每 250ms 调一次，拿到非空字符串
     * 就显示在面板顶部状态条上。没结果返回空串（Lua 侧判空继续等）。
     */
    public static String takePushResult() {
        String r = sLastPushResult;
        if (r == null || r.isEmpty()) return "";
        sLastPushResult = "";
        return r;
    }

    // ─── 词库推送到电脑（2026-11-08，word.lua「推送」按钮）─────────────────────
    // 独立线程池：不跟剪贴板的轮询/推送抢 m.io（词库上传可能慢，别卡住剪贴板同步）。
    private static final java.util.concurrent.ExecutorService uploadIo =
            java.util.concurrent.Executors.newSingleThreadExecutor();

    private static volatile String sLastUploadResult = "";

    /**
     * 把本地文件 POST 到自建接收服务（receive_server.py）。
     *
     * <p>供 word.lua 词库面板「推送」按钮调用。目标由 Lua 传入（支持多 IP / 多路径），
     * 结果写入 {@link #sLastUploadResult}，Lua 侧用 {@link #takeUploadResult()} 轮询取走、
     * 显示在面板状态文字上（vivo 键盘弹起时 Toast 不显示，必须走面板内反馈）。
     *
     * @param filePath 要上传的本地文件（绝对路径）
     * @param host     目标 IP，如 192.168.0.228
     * @param port     目标端口，如 5034
     * @param subPath  服务端保存根下的子目录（可空字符串；决定存到哪个文件夹）
     * @param fileName 保存的文件名，如 wubi092.dict.yaml
     */
    public static void uploadFile(String filePath, String host, int port, String subPath, String fileName) {
        final ClipSyncManager m = sInstance;
        if (m == null) return;
        uploadIo.execute(() -> {
            String r = m.doUpload(filePath, host, port, subPath, fileName);
            sLastUploadResult = r;
            m.dbg("uploadFile -> " + r + "  (" + filePath + " -> " + host + ":" + port
                    + "/" + (subPath == null ? "" : subPath) + "/" + fileName + ")");
        });
    }

    /** 取走「最近一次词库推送结果」（取一次清空；无结果返回空串，Lua 判空继续等）。 */
    public static String takeUploadResult() {
        String r = sLastUploadResult;
        if (r == null || r.isEmpty()) return "";
        sLastUploadResult = "";
        return r;
    }

    /**
     * 广播发现并推送到【所有】响应的接收服务（手机不填 IP、不弹窗）。
     *
     * <p>UDP 255.255.255.255:5035 发 TRIME_PUSH_DISCOVER → 收全部 TRIME_PUSH_OFFER →
     * 按 host:port/dir 去重后逐个 POST 上传（每台用自己 Python 端 DIRS[0] 的目录）。
     * 结果写 {@link #sLastUploadResult}，Lua 用 {@link #takeUploadResult()} 取走显示。
     */
    public static void discoverAndUpload(String filePath, String fileName) {
        final ClipSyncManager m = sInstance;
        if (m == null) return;
        uploadIo.execute(() -> {
            String r = m.doDiscoverThenUpload(filePath, fileName);
            sLastUploadResult = r;
            m.dbg("discoverAndUpload -> " + r + "  (" + filePath + ")");
        });
    }

    private String doDiscoverThenUpload(String filePath, String fileName) {
        org.json.JSONArray arr = doDiscover();
        if (arr.length() == 0) return "ERR 未发现接收服务（电脑要先跑 receive_server.py）";
        java.util.HashSet<String> seen = new java.util.HashSet<>();
        int ok = 0, fail = 0;
        long bytes = 0;
        StringBuilder detail = new StringBuilder();
        for (int i = 0; i < arr.length(); i++) {
            try {
                org.json.JSONObject o = arr.getJSONObject(i);
                String host = o.getString("host");
                int port = o.optInt("port", 5034);
                String dir = o.optString("dir", "");
                if (dir.isEmpty()) {
                    org.json.JSONArray dirs = o.optJSONArray("dirs");
                    if (dirs != null && dirs.length() > 0) dir = dirs.getString(0);
                }
                // 同一服务可能对我们发的两次广播各回一个 offer，只推一次
                if (!seen.add(host + ":" + port + "/" + dir)) continue;
                String r = doUpload(filePath, host, port, dir, fileName);
                if (r.startsWith("OK ")) {
                    ok++;
                    if (bytes == 0) {
                        try {
                            bytes = Long.parseLong(r.substring(3, r.length() - 1).trim());
                        } catch (Exception ignored) {
                        }
                    }
                } else {
                    fail++;
                    if (detail.length() > 0) detail.append(" | ");
                    detail.append(host).append(' ').append(r);
                }
            } catch (Exception e) {
                Log.w(TAG, "doDiscoverThenUpload item: " + e);
                fail++;
            }
        }
        // 面板状态栏只有一行，失败明细太长会被裁掉 —— 截到 60 字够看出是哪台、什么原因。
        String d = detail.length() > 60 ? detail.substring(0, 60) + "…" : detail.toString();
        if (ok == 0) return "失败 " + fail + "台 · " + d;
        if (fail == 0) return "OK " + ok + "台 " + bytes + "B";
        return "OK " + ok + "台 / 失败 " + fail + "台 · " + d;
    }

    private org.json.JSONArray doDiscover() {
        org.json.JSONArray arr = new org.json.JSONArray();
        java.net.DatagramSocket s = null;
        try {
            s = new java.net.DatagramSocket(0);
            // 局域网里可能有多台接收服务，窗口放宽到 1.2s 并多发一次广播，避免漏掉响应慢的那台
            s.setBroadcast(true);
            byte[] req = "TRIME_PUSH_DISCOVER v1".getBytes("UTF-8");
            java.net.DatagramPacket p = new java.net.DatagramPacket(req, req.length,
                    java.net.InetAddress.getByName("255.255.255.255"), 5035);
            s.send(p);
            try {
                Thread.sleep(80);
            } catch (InterruptedException ignored) {
            }
            s.send(p);
            long end = System.currentTimeMillis() + 1200;
            byte[] buf = new byte[4096];
            while (true) {
                long left = end - System.currentTimeMillis();
                if (left <= 0) break;
                // 超时用「剩余时间」而不是固定 1200ms，否则最后一段会白等到超时才退
                s.setSoTimeout((int) Math.max(1, left));
                java.net.DatagramPacket rp = new java.net.DatagramPacket(buf, buf.length);
                try {
                    s.receive(rp);
                } catch (java.net.SocketTimeoutException e) {
                    break;
                }
                String msg = new String(rp.getData(), 0, rp.getLength(), "UTF-8");
                if (!msg.startsWith("TRIME_PUSH_OFFER ")) continue;
                try {
                    arr.put(new org.json.JSONObject(msg.substring("TRIME_PUSH_OFFER ".length())));
                } catch (Exception ignored) {
                }
            }
        } catch (Exception e) {
            Log.w(TAG, "doDiscover: " + e);
        } finally {
            if (s != null) s.close();
        }
        return arr;
    }

    private String doUpload(String filePath, String host, int port, String subPath, String fileName) {
        try {
            java.io.File f = new java.io.File(filePath);
            if (!f.exists()) return "ERR 文件不存在";
            byte[] data;
            try (java.io.FileInputStream fis = new java.io.FileInputStream(f)) {
                data = fis.readAllBytes();
            }
            String safeSub = subPath == null ? "" : subPath;
            String safeName = (fileName == null || fileName.isEmpty()) ? "wubi092.dict.yaml" : fileName;
            String url = "http://" + host + ":" + port + "/upload?path="
                    + java.net.URLEncoder.encode(safeSub, "UTF-8")
                    + "&name=" + java.net.URLEncoder.encode(safeName, "UTF-8");
            Request req = new Request.Builder()
                    .url(url)
                    .post(RequestBody.create(MediaType.parse("application/octet-stream"), data))
                    .build();
            try (Response resp = client.newCall(req).execute()) {
                if (resp.isSuccessful()) return "OK " + data.length + "B";
                return "ERR HTTP " + resp.code();
            }
        } catch (Exception e) {
            Log.w(TAG, "doUpload: " + e);
            // 带上简短原因（超时/拒绝连接/HTTP 码），面板上才看得出是网络还是服务端问题
            String m = e.getMessage();
            if (m == null || m.isEmpty()) m = e.getClass().getSimpleName();
            if (m.length() > 24) m = m.substring(0, 24) + "…";
            return "ERR " + m;
        }
    }

    private void dbg(String msg) {
        try {
            java.io.File f = new java.io.File(appContext.getExternalFilesDir(null), "toast_debug.txt");
            java.io.FileOutputStream fos = new java.io.FileOutputStream(f, true);
            try {
                String ts = new java.text.SimpleDateFormat("HH:mm:ss", java.util.Locale.US)
                        .format(new java.util.Date());
                fos.write((ts + " " + msg + "\n").getBytes("UTF-8"));
            } finally {
                fos.close();
            }
        } catch (Throwable ignored) {
            // 调试日志失败绝不影响主流程
        }
    }

    /**
     * 回查服务器当前 profile 的 hash（手动推送后的校验用）。
     *
     * <p>为什么需要：单槽位服务器上「我 PUT 成功」不等于「服务器现在就是我这条」——
     * 如果用户紧接着又推了下一条，服务器早被覆盖了。只有回查 hash 才能说准话。
     *
     * @return 服务器 hash；失败返回 null
     */
    private String remoteHash(String base) {
        try {
            Request req = new Request.Builder()
                    .url(base + "/SyncClipboard.json")
                    .header("Authorization", auth())
                    .get()
                    .build();
            try (Response resp = client.newCall(req).execute()) {
                if (!resp.isSuccessful()) return null;
                JSONObject o = new JSONObject(resp.body().string());
                String h = o.optString("hash", "");
                return h.isEmpty() ? null : h;
            }
        } catch (Exception e) {
            Log.w(TAG, "remoteHash: " + e);
            return null;
        }
    }

    /**
     * ★★ 2026-10-31 新增：**手动强制推送**（用户在剪贴板面板右滑某一条）。
     *
     * <p>为什么需要：原来的 {@link #push(String)} 会拿 hash 跟 {@code lastRemoteHash} /
     * {@code lastPushedHash} 比对来防循环。但用户手动右滑推送时，最常推的就是「刚从电脑
     * 同步过来的那条」—— 它的 hash 正好命中 {@code lastRemoteHash} ⇒ 被静默跳过，
     * 而 Lua 侧（clip.lua 的 pushText）调完就弹「已推送到电脑」，于是表现成
     * 「手机说同步了、电脑端啥也没有，而且只能同步一次」。
     *
     * <p>手动操作是用户的明确意图，不该被防循环拦 ⇒ force=true 时跳过判重照推，
     * 推成功仍然更新 {@code lastPushedHash}，不影响后续自动同步的去重。
     */
    public static void forcePush(String text) {
        ClipSyncManager m = sInstance;
        if (m == null || !KeyboardPrefs.clipSyncEnabled()) return;
        if (text == null || text.isEmpty()) return;
        m.io.execute(() -> m.push(text, true));
    }

    private void push(String text, boolean force) {
        final String base = baseUrl();
        dbg("push: force=" + force + " len=" + (text == null ? -1 : text.length()) + " base=" + (base.isEmpty() ? "EMPTY" : "ok"));
        if (base.isEmpty()) {
            if (force) toast("同步地址未配置");
            return;
        }
        try {
            String hash = sha256(text);
            if (hash == null) {
                if (force) toast("推送失败：算 hash 出错");
                return;
            }
            // 防循环：这是服务器刚推下来的 / 我刚推上去的（手动强制推送时跳过这道判断）
            if (!force && (hash.equals(lastRemoteHash) || hash.equals(lastPushedHash))) {
                Log.d(TAG, "push: hash 命中，跳过（防循环）");
                return;
            }
            if (text.length() > MAX_INLINE) {
                Log.w(TAG, "push: 文本 " + text.length() + " 字节超过内联上限，本期跳过");
                if (force) toast("推送失败：文本过长");
                return;
            }
            // ★★ 2026-10-31：手动推送前先看服务器上是不是**已经是这一条**。
            //   是的话 PUT 过去也没用：服务器 syncedAt 会变，但电脑端 DownloadService 是拿
            //   hash 跟「上次下载过的 hash」比，相同就跳过 ⇒ 电脑端一点动静都没有。
            //   用户看到的现象就是「这一条怎么都推不过去」。与其让他反复试，不如直接说清。
            if (force) {
                String before = remoteHash(base);
                if (before != null && before.equalsIgnoreCase(hash)) {
                    dbg("push: 服务器已是这条，跳过 PUT");
                    toast("电脑端已是这条内容");
                    return;
                }
            }
            JSONObject o = new JSONObject();
            o.put("type", "Text");
            o.put("hash", hash);
            o.put("text", text);
            o.put("hasData", false);
            Request req = new Request.Builder()
                    .url(base + "/SyncClipboard.json")
                    .header("Authorization", auth())
                    .put(RequestBody.create(JSON, o.toString()))
                    .build();
            try (Response resp = client.newCall(req).execute()) {
                dbg("push: PUT http=" + resp.code() + " force=" + force);
                if (resp.isSuccessful()) {
                    lastPushedHash = hash;
                    Log.i(TAG, "push: ok，len=" + text.length());
                    if (force) {
                        // 手动推送：回查服务器，确认现在确实是这一条再报成功
                        String rh = remoteHash(base);
                        dbg("push: 回查 rh=" + rh + " 期望=" + hash);
                        if (rh == null) toast("已推送（未能校验）");
                        else if (rh.equalsIgnoreCase(hash)) toast("已推送到电脑");
                        else toast("推送被覆盖：服务器已是别的条目");
                    }
                } else {
                    Log.w(TAG, "push: HTTP " + resp.code());
                    if (force) toast("推送失败：HTTP " + resp.code());
                }
            }
        } catch (Exception e) {
            Log.w(TAG, "push: " + e);
            if (force) toast("推送失败：" + e.getClass().getSimpleName());
        }
    }

    /**
     * 本地剪贴板里出现了图片（由 {@link TrimeService} 的 OnPrimaryClipChangedListener 调用）。
     *
     * <p>⚠️ 必须在监听回调的同一时刻就开 IO 线程把字节读走 —— 剪贴板里的 content:// URI
     * 是源 App 临时授权的，拖久了可能被收回。
     */
    public static void onLocalImage(Uri uri, String mime) {
        ClipSyncManager m = sInstance;
        if (m == null || !KeyboardPrefs.clipSyncEnabled()) return;
        if (uri == null) return;
        m.io.execute(() -> m.pushImage(uri, mime));
    }

    /** ★ 2026-10-31：手动强制推送图片（剪贴板面板右滑缩略图）。理由同 {@link #forcePush}。 */
    public static void forcePushImage(Uri uri, String mime) {
        ClipSyncManager m = sInstance;
        if (m == null || !KeyboardPrefs.clipSyncEnabled()) return;
        if (uri == null) return;
        m.io.execute(() -> m.pushImage(uri, mime, true));
    }

    private void pushImage(Uri uri, String mime) {
        pushImage(uri, mime, false);
    }

    private void pushImage(Uri uri, String mime, boolean force) {
        final String base = baseUrl();
        if (base.isEmpty()) {
            if (force) toast("同步地址未配置");
            return;
        }
        try {
            byte[] data;
            try (InputStream is = appContext.getContentResolver().openInputStream(uri)) {
                if (is == null) {
                    Log.w(TAG, "pushImage: 打不开 " + uri);
                    if (force) toast("推送失败：读不到图片");
                    return;
                }
                java.io.ByteArrayOutputStream bos = new java.io.ByteArrayOutputStream();
                byte[] buf = new byte[8192];
                int n;
                while ((n = is.read(buf)) > 0) bos.write(buf, 0, n);
                data = bos.toByteArray();
            }
            if (data.length == 0) {
                if (force) toast("推送失败：图片为空");
                return;
            }
            if (data.length > MAX_FILE_BYTES) {
                Log.w(TAG, "pushImage: " + data.length + " 字节超限，跳过");
                if (force) toast("推送失败：图片超过 10MB");
                return;
            }
            // 防循环（关键）：按**字节内容**判重。服务器刚推下来的同一张图，
            // 经 setPrimaryClip → 监听器 → 这里，内容 hash 必然命中 ⇒ 不推回去。
            // ⚠️ 判重必须在落盘之前：命中就跳过时不该白写一份文件。
            // 2026-10-31：手动强制推送（force=true）时跳过这两道判重。
            String contentHash = sha256Bytes(data);
            if (contentHash == null) return;
            if (!force && contentHash.equals(lastRemoteContentHash)) {
                Log.d(TAG, "pushImage: 内容 hash 命中，跳过（防循环）");
                return;
            }
            // 先算文件名与 profile hash（docs/Hash.md：File/Image = SHA256(UTF8(fileName + "|" + 内容SHA256大写))）
            String fileName = timeBasedName(extFromMime(mime));
            String hash = sha256(fileName + "|" + contentHash.toUpperCase(java.util.Locale.US));
            if (hash == null) return;
            // 防循环：这是服务器刚推下来的 / 我刚推上去的
            if (!force && (hash.equals(lastRemoteHash) || hash.equals(lastPushedHash))) {
                Log.d(TAG, "pushImage: hash 命中，跳过（防循环）");
                return;
            }
            // 再落盘一份到 sync 目录：本地复制的图片 URI 是源 App 临时授权的，
            // 不存自己的副本，剪贴板面板的缩略图区和以后的粘贴都依赖它
            File dir = new File(appContext.getExternalFilesDir(null), SYNC_DIR);
            if (!dir.exists() && !dir.mkdirs()) {
                Log.w(TAG, "pushImage: 建目录失败 " + dir);
                if (force) toast("推送失败：建目录失败");
                return;
            }
            File local = new File(dir, fileName);
            java.io.FileOutputStream fos = new java.io.FileOutputStream(local);
            try {
                fos.write(data);
            } finally {
                fos.close();
            }
            // 1) 上传正文 PUT /file/{dataName}
            Request up = new Request.Builder()
                    .url(base + "/file/" + fileName)
                    .header("Authorization", auth())
                    .put(RequestBody.create(MediaType.parse(mimeFromName(fileName)), data))
                    .build();
            try (Response resp = client.newCall(up).execute()) {
                if (!resp.isSuccessful()) {
                    Log.w(TAG, "pushImage: 上传正文 HTTP " + resp.code());
                    if (force) toast("推送失败：上传图片 HTTP " + resp.code());
                    return;
                }
            }
            // 2) 推送 profile PUT /SyncClipboard.json
            JSONObject o = new JSONObject();
            o.put("type", "Image");
            o.put("hash", hash);
            o.put("text", fileName);       // 协议的 text 字段对 File/Image 存的是文件名
            o.put("hasData", true);
            o.put("dataName", fileName);
            o.put("transferDataHash", contentHash);
            o.put("size", data.length);
            Request req = new Request.Builder()
                    .url(base + "/SyncClipboard.json")
                    .header("Authorization", auth())
                    .put(RequestBody.create(JSON, o.toString()))
                    .build();
            try (Response resp = client.newCall(req).execute()) {
                if (resp.isSuccessful()) {
                    lastPushedHash = hash;
                    lastRemoteContentHash = contentHash; // 同一张图再复制就不重复推
                    Log.i(TAG, "pushImage: ok，" + data.length + " 字节，name=" + fileName);
                    // 进图片历史 ⇒ 用户主题的 Lua 剪贴板面板缩略图区能看到本地复制的图
                    main.post(() -> {
                        TrimeService svc = TrimeService.getInstance();
                        if (svc != null) svc.addClipboardImage(fileName);
                    });
                    if (force) {
                        // 手动推送：回查服务器，确认现在确实是这张图再报成功
                        String rh = remoteHash(base);
                        if (rh == null) toast("已推送（未能校验）");
                        else if (rh.equalsIgnoreCase(hash)) toast("已推送到电脑");
                        else toast("推送被覆盖：服务器已是别的条目");
                    }
                } else {
                    Log.w(TAG, "pushImage: 推送 profile HTTP " + resp.code());
                    if (force) toast("推送失败：HTTP " + resp.code());
                }
            }
        } catch (Exception e) {
            Log.w(TAG, "pushImage: " + e);
            if (force) toast("推送失败：" + e.getClass().getSimpleName());
        }
    }

    // ══════════════════════════════════════════════════════════════════
    // 工具
    // ══════════════════════════════════════════════════════════════════

    private void schedule() {
        schedule(KeyboardPrefs.clipSyncInterval());
    }

    private void schedule(long interval) {
        main.removeCallbacks(pollTask);
        if (!polling) return;
        if (interval < 1000) interval = 1000;
        main.postDelayed(pollTask, interval);
    }

    /** 一轮正常完成（含「无变化」）：复位失败链，按用户设定间隔继续。 */
    private void scheduleOk() {
        if (failStreak > 0) {
            Log.i(TAG, "同步恢复（此前连续失败 " + failStreak + " 次）");
            failStreak = 0;
            failSinceMs = 0;
        }
        lastOkMs = System.currentTimeMillis();
        lastErr = "";
        suspended = false;
        schedule();
    }

    /**
     * 一轮失败：按 2 的幂退避；连续不可达满 {@link #SUSPEND_AFTER_MS}（5 分钟）就彻底停掉轮询。
     *
     * <p>为什么必须停：连接超时 5 秒 + 间隔 5 秒 = 一直在唤醒射频。用户服务器只在**单位局域网**可达，
     * 在家（也连着 WiFi）时永远连不上，不停就是整晚白耗。
     * 停掉之后不靠定时器复活，靠 {@link #onNetworkChanged}（换网，如到家/到单位）、
     * 键盘重新弹出时的廉价探活（{@link #probeThenResume}）、或手动「立即同步」复活 —— 所以停了也不会回不来。
     */
    private void scheduleAfterFailure(String why) {
        long now = System.currentTimeMillis();
        if (failSinceMs == 0) failSinceMs = now;
        failStreak++;
        lastFailMs = now;
        lastErr = why;
        if (now - failSinceMs >= SUSPEND_AFTER_MS) {
            suspended = true;
            polling = false;
            main.removeCallbacks(pollTask);
            Log.w(TAG, "服务器连续不可达 " + ((now - failSinceMs) / 1000) + " 秒（" + failStreak
                    + " 次），暂停轮询；等网络变化 / 键盘重开 / 手动同步再试");
            return;
        }
        long base = Math.max(KeyboardPrefs.clipSyncInterval(), 1000);
        long delay = Math.min(base << Math.min(failStreak - 1, 5), MAX_BACKOFF_MS);
        Log.w(TAG, "同步失败第 " + failStreak + " 次，" + delay + "ms 后重试");
        schedule(delay);
    }

    /** 归一化服务器地址：去尾斜杠、补 http://（用户常常只填 ip:port）。 */
    private static String baseUrl() {
        String url = KeyboardPrefs.clipSyncUrl();
        if (url == null) return "";
        url = url.trim();
        if (url.isEmpty()) return "";
        if (!url.startsWith("http://") && !url.startsWith("https://")) url = "http://" + url;
        while (url.endsWith("/")) url = url.substring(0, url.length() - 1);
        return url;
    }

    private static String auth() {
        String user = KeyboardPrefs.clipSyncUser();
        if (user == null || user.isEmpty()) return "";
        return Credentials.basic(user, KeyboardPrefs.clipSyncPassword() == null ? "" : KeyboardPrefs.clipSyncPassword());
    }

    /** SHA-256，大写十六进制（docs/Hash.md：Text = SHA256(UTF8(内容))）。 */
    private static String sha256(String s) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            byte[] d = md.digest(s.getBytes(StandardCharsets.UTF_8));
            StringBuilder sb = new StringBuilder(64);
            for (byte b : d) sb.append(String.format("%02X", b & 0xFF));
            return sb.toString();
        } catch (Exception e) {
            return null;
        }
    }

    /** 字节流的 SHA-256，大写十六进制（= transferDataHash / FileProfile 的 ContentHash）。 */
    private static String sha256Bytes(byte[] data) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            byte[] d = md.digest(data);
            StringBuilder sb = new StringBuilder(64);
            for (byte b : d) sb.append(String.format("%02X", b & 0xFF));
            return sb.toString();
        } catch (Exception e) {
            return null;
        }
    }

    /** 按扩展名猜 MIME（图片落盘/塞剪贴板都要用）。 */
    private static String mimeFromName(String name) {
        String n = name == null ? "" : name.toLowerCase(java.util.Locale.US);
        if (n.endsWith(".png")) return "image/png";
        if (n.endsWith(".jpg") || n.endsWith(".jpeg")) return "image/jpeg";
        if (n.endsWith(".gif")) return "image/gif";
        if (n.endsWith(".webp")) return "image/webp";
        if (n.endsWith(".bmp")) return "image/bmp";
        if (n.endsWith(".heic")) return "image/heic";
        if (n.endsWith(".heif")) return "image/heif";
        if (n.endsWith(".pdf")) return "application/pdf";
        return "application/octet-stream";
    }

    /** MIME → 扩展名（上传命名用）。 */
    private static String extFromMime(String mime) {
        if (mime == null) return "png";
        if (mime.contains("jpeg") || mime.contains("jpg")) return "jpg";
        if (mime.contains("png")) return "png";
        if (mime.contains("gif")) return "gif";
        if (mime.contains("webp")) return "webp";
        if (mime.contains("bmp")) return "bmp";
        if (mime.contains("heic")) return "heic";
        if (mime.contains("heif")) return "heif";
        return "png";
    }

    /**
     * 时间戳文件名：{@code Image_20261022_120000_a1b2c3d4.png}。
     *
     * <p>不照抄官方客户端的 {@code Image_{yyyy-MM-dd_HH-mm-ss}_{random}.png} 格式，
     * 因为 hash 是 {@code SHA256(文件名|内容hash)}，文件名只要和实际字节自洽即可，
     * 别的客户端验的是这个自洽性，不是命名风格。保留原始格式（不转 PNG）避免画质损失。
     */
    private static String timeBasedName(String ext) {
        String ts = new SimpleDateFormat("yyyyMMdd_HHmmss", java.util.Locale.US).format(new Date());
        String rnd = Long.toHexString(Double.doubleToRawLongBits(Math.random())).substring(0, 8);
        return "Image_" + ts + "_" + rnd + "." + ext;
    }

    // TODO 第三期：
    //   1) 息屏后台无感同步：前台服务（Android 12+ 不能在后台起，只能趁键盘弹出时起），
    //      配 POST_NOTIFICATIONS 通知；亮灭屏广播降频/停轮询（fcitx5 插件同款）。
    //   2) ETag / If-None-Match 省流量（WebDAV 服务器支持；官方服务器返回 304）。
    //   3) 工具栏药丸显示同步状态（上次同步时间 / 失败次数）；Group（多文件）类型。
    //   4) 工具栏剪贴板药丸上显示同步状态（上次同步时间 / 失败次数）。
}
