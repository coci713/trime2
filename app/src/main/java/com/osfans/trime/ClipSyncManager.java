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
import android.net.Uri;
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

    private ClipSyncManager(Context app) {
        this.appContext = app;
        client = new OkHttpClient.Builder()
                .connectTimeout(5, TimeUnit.SECONDS)
                .readTimeout(8, TimeUnit.SECONDS)
                .writeTimeout(8, TimeUnit.SECONDS)
                .retryOnConnectionFailure(true)
                .build();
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
        if (m.polling) return;
        m.polling = true;
        m.main.removeCallbacks(m.pollTask);
        m.main.postDelayed(m.pollTask, FIRST_POLL_DELAY_MS);
        Log.i(TAG, "polling start, interval=" + KeyboardPrefs.clipSyncInterval() + "ms");
    }

    /** 键盘隐藏：停轮询省电。 */
    public static void stopPolling() {
        ClipSyncManager m = sInstance;
        if (m == null) return;
        m.polling = false;
        m.main.removeCallbacks(m.pollTask);
    }

    /** 立刻拉一次（设置页「立即同步」按钮用；不管 polling 状态）。 */
    public static void syncNow() {
        ClipSyncManager m = sInstance;
        if (m == null) return;
        m.io.execute(m::poll);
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
        Log.i(TAG, "poll enter: enabled=" + KeyboardPrefs.clipSyncEnabled()
                + " url=[" + KeyboardPrefs.clipSyncUrl() + "] user=[" + KeyboardPrefs.clipSyncUser() + "]");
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
        Log.i(TAG, "poll: GET " + base + "/SyncClipboard.json");
        try {
            Request req = new Request.Builder()
                    .url(base + "/SyncClipboard.json")
                    .header("Authorization", auth())
                    .get()
                    .build();
            try (Response resp = client.newCall(req).execute()) {
                Log.i(TAG, "poll: HTTP " + resp.code());
                if (!resp.isSuccessful()) {
                    Log.w(TAG, "poll: HTTP " + resp.code() + " " + base);
                    schedule();
                    return;
                }
                String body = resp.body().string();
                JSONObject o = new JSONObject(body);
                String hash = o.optString("hash");

                // 没有 hash 时协议允许用 type/text 判断相等性，但为了不误推/误拉，
                // 一律要求 hash（官方客户端"应尽量提供"，实际都会给）。
                if (hash.isEmpty()) {
                    Log.w(TAG, "poll: profile 没有 hash，跳过");
                    schedule();
                    return;
                }
                // 命中「我刚推上去的」或「上次拉下来的」⇒ 无变化
                if (hash.equals(lastPushedHash) || hash.equals(lastRemoteHash)) {
                    schedule();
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
                            schedule();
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
                        schedule();
                        return;
                    }
                    // 1) 字节完整性：transferDataHash = SHA256(文件字节)（协议要求校验）
                    String tdh = o.optString("transferDataHash");
                    if (!tdh.isEmpty()) {
                        String actual = sha256Bytes(data);
                        if (actual == null || !tdh.equalsIgnoreCase(actual)) {
                            Log.w(TAG, "poll: transferDataHash 校验失败，丢弃（remote=" + tdh
                                    + " actual=" + actual + "）");
                            schedule();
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
                        Log.w(TAG, "poll: 文件 " + data.length + " 字节超限，跳过");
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
        }
        schedule();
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
        final String base = baseUrl();
        if (base.isEmpty()) return;
        try {
            String hash = sha256(text);
            if (hash == null) return;
            // 防循环：这是服务器刚推下来的 / 我刚推上去的
            if (hash.equals(lastRemoteHash) || hash.equals(lastPushedHash)) {
                Log.d(TAG, "push: hash 命中，跳过（防循环）");
                return;
            }
            if (text.length() > MAX_INLINE) {
                Log.w(TAG, "push: 文本 " + text.length() + " 字节超过内联上限，本期跳过");
                return;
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
                if (resp.isSuccessful()) {
                    lastPushedHash = hash;
                    Log.i(TAG, "push: ok，len=" + text.length());
                } else {
                    Log.w(TAG, "push: HTTP " + resp.code());
                }
            }
        } catch (Exception e) {
            Log.w(TAG, "push: " + e);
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

    private void pushImage(Uri uri, String mime) {
        final String base = baseUrl();
        if (base.isEmpty()) return;
        try {
            byte[] data;
            try (InputStream is = appContext.getContentResolver().openInputStream(uri)) {
                if (is == null) {
                    Log.w(TAG, "pushImage: 打不开 " + uri);
                    return;
                }
                java.io.ByteArrayOutputStream bos = new java.io.ByteArrayOutputStream();
                byte[] buf = new byte[8192];
                int n;
                while ((n = is.read(buf)) > 0) bos.write(buf, 0, n);
                data = bos.toByteArray();
            }
            if (data.length == 0) return;
            if (data.length > MAX_FILE_BYTES) {
                Log.w(TAG, "pushImage: " + data.length + " 字节超限，跳过");
                return;
            }
            // 防循环（关键）：按**字节内容**判重。服务器刚推下来的同一张图，
            // 经 setPrimaryClip → 监听器 → 这里，内容 hash 必然命中 ⇒ 不推回去。
            // ⚠️ 判重必须在落盘之前：命中就跳过时不该白写一份文件。
            String contentHash = sha256Bytes(data);
            if (contentHash == null) return;
            if (contentHash.equals(lastRemoteContentHash)) {
                Log.d(TAG, "pushImage: 内容 hash 命中，跳过（防循环）");
                return;
            }
            // 先算文件名与 profile hash（docs/Hash.md：File/Image = SHA256(UTF8(fileName + "|" + 内容SHA256大写))）
            String fileName = timeBasedName(extFromMime(mime));
            String hash = sha256(fileName + "|" + contentHash.toUpperCase(java.util.Locale.US));
            if (hash == null) return;
            // 防循环：这是服务器刚推下来的 / 我刚推上去的
            if (hash.equals(lastRemoteHash) || hash.equals(lastPushedHash)) {
                Log.d(TAG, "pushImage: hash 命中，跳过（防循环）");
                return;
            }
            // 再落盘一份到 sync 目录：本地复制的图片 URI 是源 App 临时授权的，
            // 不存自己的副本，剪贴板面板的缩略图区和以后的粘贴都依赖它
            File dir = new File(appContext.getExternalFilesDir(null), SYNC_DIR);
            if (!dir.exists() && !dir.mkdirs()) {
                Log.w(TAG, "pushImage: 建目录失败 " + dir);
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
                } else {
                    Log.w(TAG, "pushImage: 推送 profile HTTP " + resp.code());
                }
            }
        } catch (Exception e) {
            Log.w(TAG, "pushImage: " + e);
        }
    }

    // ══════════════════════════════════════════════════════════════════
    // 工具
    // ══════════════════════════════════════════════════════════════════

    private void schedule() {
        main.removeCallbacks(pollTask);
        if (!polling) return;
        long interval = KeyboardPrefs.clipSyncInterval();
        if (interval < 1000) interval = 1000;
        main.postDelayed(pollTask, interval);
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
