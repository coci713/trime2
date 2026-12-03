package com.osfans.trime.speech;

import android.content.SharedPreferences;
import android.util.Base64;

import com.osfans.trime.util.Function;
import com.osfans.trime.util.SpeechLog;

import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.util.Locale;
import java.util.concurrent.TimeUnit;

import javax.net.ssl.HttpsURLConnection;

/**
 * 豆包输入法「智能文字整理」（AI 润色）客户端。
 *
 * <p>协议逆向自 {@code xifan2333/vinput-registry} 的
 * {@code resources/adapters/doubao-organize/entry.py}（本仓库权威参考，2026-11 核对）。
 * 复用豆包输入法 Android App 内部的免费文本整理服务，无需 API Key：
 * <ul>
 *   <li>设备身份：复用 {@link DoubaoRecognizer} 匿名注册缓存的 device_id / install_id；</li>
 *   <li>密钥协商：GET {@code tnc3-bjlgy.snssdk.com/get_domains/v5/} →
 *       {@code data.encrypt_config_v1.{bk_t, bk_k}}（ver=3 / enabled），缓存 3 小时；</li>
 *   <li>请求/响应：ChaCha20（32B key + 12B nonce）对称加密，头 {@code x-tt-e-*}；</li>
 *   <li>结果：SSE 流（{@code text/event-stream}），取 {@code event: scene.completed} 的 content。</li>
 * </ul>
 *
 * <p>所有网络只用 Android 自带 API；ChaCha20 自己实现（javax.crypto 不带纯 ChaCha20）。
 * 异常一律返回原文 —— 润色是「锦上添花」，绝不能因为网络失败把用户说的话弄丢。
 */
public final class DoubaoPolish {
    private static final String TAG = "DoubaoPolish";

    private static final String TNC_HOST = "tnc3-bjlgy.snssdk.com";
    private static final String TNC_PATH = "/get_domains/v5/";
    private static final String TNC_URL = "https://" + TNC_HOST + TNC_PATH;
    private static final String ORGANIZE_URL = "https://ime.doubao.com/api/v2/ai/text_organization";

    private static final String AID = "401734";
    private static final String APP_KEY = "OrnqKvSSrs";

    private static final int CONNECT_TIMEOUT_MS = 8000;
    private static final int READ_TIMEOUT_MS = 8000;
    /** 密钥协商结果的缓存时长（对齐上游 CACHE_TTL=10800s）。 */
    private static final long KEY_TTL_MS = TimeUnit.HOURS.toMillis(3);

    /** 密钥协商缓存。 */
    private static String sTicket = "";
    private static byte[] sKey;
    private static long sKeyExpireAt = 0;
    private static final Object KEY_LOCK = new Object();

    private final android.content.Context mContext;
    private final SecureRandom mRandom = new SecureRandom();

    public DoubaoPolish(android.content.Context context) {
        mContext = context;
    }

    /** 润色结果回调：成功返回润色后的文本，失败返回 null（调用方据此决定保留原文）。 */
    public interface Callback {
        void onResult(String polished, String error);
    }

    /** 异步润色。失败一律 {@code error != null && polished == null}。 */
    public void polishAsync(final String text, final Callback cb) {
        new Thread(() -> {
            String result = null;
            String err = null;
            try {
                result = polish(text);
            } catch (Throwable t) {
                err = t.getMessage() == null ? t.getClass().getSimpleName() : t.getMessage();
                SpeechLog.i(TAG + " polish failed: " + err);
            }
            final String r = result, e = err;
            android.os.Handler h = new android.os.Handler(android.os.Looper.getMainLooper());
            h.post(() -> {
                if (cb != null) cb.onResult(r, e);
            });
        }, "doubao-polish").start();
    }

    /** 同步润色（在调用线程发起网络请求）。 */
    public String polish(String text) throws Exception {
        if (text == null || text.trim().isEmpty()) return text;
        String clean = text.trim();

        Identity id = loadIdentity();
        if (id == null) throw new IllegalStateException("没有豆包设备身份，请先用一次语音识别");

        KeyPair kp = ensureKey(id);
        byte[] nonce = new byte[12];
        mRandom.nextBytes(nonce);

        // 请求体：scene=6 文本整理 / space_at_cn_en_nb 中英文加空格 / space_at_newline 分段换行
        JSONObject body = new JSONObject();
        body.put("scene", 6);
        body.put("query", clean);
        body.put("space_at_cn_en_nb", 1);
        body.put("space_at_newline", 1);
        body.put("stream", true);
        byte[] plain = body.toString().getBytes(StandardCharsets.UTF_8);
        byte[] wire = chacha20(plain, kp.key, nonce, 0);

        String params = buildParams(id);
        HttpURLConnection conn = (HttpURLConnection) new URL(ORGANIZE_URL + "?" + params).openConnection();
        conn.setRequestMethod("POST");
        conn.setConnectTimeout(CONNECT_TIMEOUT_MS);
        conn.setReadTimeout(READ_TIMEOUT_MS);
        conn.setDoOutput(true);
        conn.setRequestProperty("Accept", "text/event-stream");
        conn.setRequestProperty("Content-Type", "application/json");
        conn.setRequestProperty("sdk-version", "2");
        conn.setRequestProperty("passport-sdk-version", "605195");
        conn.setRequestProperty("x-tt-e-b", "1");
        conn.setRequestProperty("x-tt-e-t", kp.ticket);
        conn.setRequestProperty("x-tt-e-p", Base64.encodeToString(nonce, Base64.NO_WRAP));
        conn.setRequestProperty("x-tt-e-h", Base64.encodeToString(
                chacha20("hello".getBytes(StandardCharsets.US_ASCII), kp.key, nonce, 0), Base64.NO_WRAP));

        OutputStream os = conn.getOutputStream();
        os.write(wire);
        os.flush();
        os.close();

        int code = conn.getResponseCode();
        // 服务端要求换 key（x-tt-e-r != 0;0）⇒ 下次重新协商
        String renew = conn.getHeaderField("x-tt-e-r");
        if (renew != null && !"0;0".equals(renew)) invalidateKey();

        boolean encrypted = "1".equals(conn.getHeaderField("x-tt-e-b"));
        byte[] respNonce = null;
        if (encrypted) {
            String np = conn.getHeaderField("x-tt-e-p");
            if (np != null) respNonce = Base64.decode(np, Base64.DEFAULT);
        }

        InputStream is = code >= 200 && code < 300 ? conn.getInputStream() : conn.getErrorStream();
        if (is == null) throw new IllegalStateException("整理接口 HTTP " + code);
        String parsed = parseSse(is, kp.key, respNonce, clean);
        conn.disconnect();
        if (parsed == null) throw new IllegalStateException("整理接口未返回结果 (HTTP " + code + ")");
        SpeechLog.i(TAG + " polished " + clean.length() + " -> " + parsed.length() + " chars");
        return parsed;
    }

    /** 解析 SSE 流。返回 scene.completed 的 content；scene.error / no_rewrite / done 返回原文。 */
    private static String parseSse(InputStream is, byte[] key, byte[] respNonce, String original) throws Exception {
        byte[] all = readAll(is);
        // 响应体可选 ChaCha20 加密，按 64 字节块、counter 0 起解
        if (respNonce != null && respNonce.length == 12)
            all = chacha20(all, key, respNonce, 0);
        String sse = new String(all, StandardCharsets.UTF_8);

        // ★ 2026-11-22：服务端出错时 HTTP 仍是 200，body 是 {"code":400,"msg":"..."} 这种
        //   纯 JSON（不是 SSE）。以前这种情况被当成「没有 scene.completed」直接吞掉，
        //   日志只有一句「未返回结果」，看不出原因（实际最常见的就是密钥过期）。
        //   这里把 msg 抛出来，并作废密钥，下次自动重新协商。
        if (!sse.contains("event:") && sse.trim().startsWith("{")) {
            String msg = sse.trim();
            try {
                msg = new JSONObject(sse).optString("msg", msg);
            } catch (Throwable ignored) {
            }
            invalidateKey();
            throw new IllegalStateException("整理接口报错: " + msg);
        }

        String event = "";
        StringBuilder data = new StringBuilder();
        String fallback = original;   // done / error / no_rewrite 时退回原文

        BufferedReader r = new BufferedReader(new InputStreamReader(
                new java.io.ByteArrayInputStream(sse.getBytes(StandardCharsets.UTF_8)), StandardCharsets.UTF_8));
        String line;
        while ((line = r.readLine()) != null) {
            if (line.startsWith("event:")) {
                event = line.substring(6).trim();
            } else if (line.startsWith("data:")) {
                if (data.length() > 0) data.append('\n');
                data.append(line.substring(5).trim());
            } else if (line.isEmpty()) {
                String ret = handleFrame(event, data.toString(), original, fallback);
                if (ret != null) return ret;
                event = "";
                data.setLength(0);
            }
        }
        // 末帧没有空行收尾
        if (data.length() > 0) {
            String ret = handleFrame(event, data.toString(), original, fallback);
            if (ret != null) return ret;
        }
        return null;
    }

    private static String handleFrame(String event, String dataStr, String original, String fallback) {
        if ("[DONE]".equals(dataStr) || "done".equals(event)) return fallback;
        try {
            JSONObject o = new JSONObject(dataStr);
            if ("scene.error".equals(event) || o.optBoolean("no_rewrite", false)) return fallback;
            if ("scene.completed".equals(event)) {
                String content = o.optString("content", "");
                if (!content.trim().isEmpty()) return content.trim();
            }
        } catch (Exception ignored) {
        }
        return null;
    }

    /** 设备身份：复用 DoubaoRecognizer 匿名注册后缓存的 did/iid。 */
    private static class Identity {
        String did = "";
        String iid = "";
        String cdid = "";
        String openudid = "";
        String clientudid = "";
        long firstInstall = 0;
    }

    private Identity loadIdentity() {
        try {
            SharedPreferences p = Function.getPref(mContext);
            String did = p.getString("doubao_ime_device_id", "");
            String iid = p.getString("doubao_ime_install_id", "");
            if (did.isEmpty() || "0".equals(did) || iid.isEmpty() || "0".equals(iid)) return null;
            Identity id = new Identity();
            id.did = did;
            id.iid = iid;
            id.cdid = p.getString("doubao_ime_cdid", java.util.UUID.randomUUID().toString());
            id.openudid = p.getString("doubao_ime_openudid", randomHex(20));
            id.clientudid = p.getString("doubao_ime_clientudid", java.util.UUID.randomUUID().toString());
            id.firstInstall = p.getLong("doubao_ime_first_install", System.currentTimeMillis());
            // 回填，保证多次请求身份稳定（和 ASR 那套一致）
            p.edit()
                    .putString("doubao_ime_cdid", id.cdid)
                    .putString("doubao_ime_openudid", id.openudid)
                    .putString("doubao_ime_clientudid", id.clientudid)
                    .putLong("doubao_ime_first_install", id.firstInstall)
                    .apply();
            return id;
        } catch (Throwable t) {
            return null;
        }
    }

    /** 公共 query 参数（对齐上游 _organize 的 params）。 */
    private String buildParams(Identity id) {
        StringBuilder q = new StringBuilder();
        q.append("aid=").append(AID);
        q.append("&app_name=oime");
        q.append("&channel=official");
        q.append("&version_name=1.5.1");
        q.append("&version_code=100501006");
        q.append("&update_version_code=100501006");
        q.append("&manifest_version_code=100501006");
        q.append("&device_platform=android");
        q.append("&os=android");
        q.append("&os_api=34");
        q.append("&os_version=14");
        q.append("&device_type=Python%20protocol%20test");
        q.append("&device_brand=generic");
        q.append("&language=zh");
        q.append("&ssmix=a");
        q.append("&_rticket=").append(System.currentTimeMillis());
        q.append("&device_id=").append(urlEncode(id.did));
        q.append("&iid=").append(urlEncode(id.iid));
        q.append("&cdid=").append(urlEncode(id.cdid));
        q.append("&use-olympus-account=1");
        return q.toString();
    }

    private static class KeyPair {
        String ticket;
        byte[] key;
        KeyPair(String t, byte[] k) { ticket = t; key = k; }
    }

    /** 密钥协商（带 3 小时缓存），对齐上游 CryptoCache.get。 */
    private KeyPair ensureKey(Identity id) throws Exception {
        synchronized (KEY_LOCK) {
            long now = System.currentTimeMillis();
            if (sKey != null && now < sKeyExpireAt && sTicket != null && !sTicket.isEmpty())
                return new KeyPair(sTicket, sKey);

            String params = buildParams(id)
                    + "&abi=arm64-v8a&tnc_src=4&okhttp_version=4.2.243.10-wave";
            String resp = fetchTnc(params);

            JSONObject data = new JSONObject(resp).getJSONObject("data");
            JSONObject cfg = data.getJSONObject("encrypt_config_v1");
            // ★★ 2026-11-22 关键修复：服务端把 enabled 返回成**整数 1**，不是布尔 true。
            //   org.json 的 optBoolean 只认 Boolean / "true" 字符串，遇到数字直接返回默认值
            //   ⇒ 一直被判成「未启用加密」，报 "TTNet fallback encryption unavailable"，
            //   润色永远失败。上游 Python 用 `if not cfg["enabled"]` 天然把 1 当真，所以没这问题。
            boolean encEnabled = cfg.optInt("enabled", 0) != 0 || cfg.optBoolean("enabled", false);
            if (!encEnabled || cfg.optInt("ver", 0) != 3)
                throw new IllegalStateException("TTNet fallback encryption unavailable (enabled="
                        + cfg.opt("enabled") + ", ver=" + cfg.opt("ver") + ")");
            String ticket = cfg.getString("bk_t");
            byte[] key = Base64.decode(cfg.getString("bk_k"), Base64.DEFAULT);
            if (ticket.isEmpty() || key.length != 32)
                throw new IllegalStateException("Invalid TTNet fallback configuration");

            long interval = data.optLong("tnc_update_interval", 0);
            // ★ 2026-11-22：服务端给的 l_exp/s_exp（秒，实测 900/600）才是密钥真正能用的时长。
            //   原来只认 tnc_update_interval（响应里根本没有）⇒ 一律缓存 3 小时，
            //   过了十几分钟密钥就失效，整理接口开始返回 {"code":400,...}。
            long lExp = cfg.optLong("l_exp", 0);
            long sExp = cfg.optLong("s_exp", 0);
            long ttlSec = 0;
            if (lExp > 0) ttlSec = lExp;
            if (sExp > 0 && (ttlSec == 0 || sExp < ttlSec)) ttlSec = sExp;
            if (interval > 0) ttlSec = ttlSec > 0 ? Math.min(ttlSec, interval) : interval;
            long ttl = ttlSec > 0
                    ? Math.min(KEY_TTL_MS, TimeUnit.SECONDS.toMillis(ttlSec))
                    : KEY_TTL_MS;
            sTicket = ticket;
            sKey = key;
            sKeyExpireAt = now + ttl;
            return new KeyPair(sTicket, sKey);
        }
    }

    private static void invalidateKey() {
        synchronized (KEY_LOCK) {
            sTicket = "";
            sKey = null;
            sKeyExpireAt = 0;
        }
    }

    // ── ★ 2026-11-22 密钥协商的 DNS 兜底 ──────────────────────────────────────
    //   实测用户所在网络把 *.snssdk.com 解析成 127.0.0.1（公共 DNS 223.5.5.5 能正常
    //   解析到 116.169.x.x 的真实 CDN IP）⇒ 系统 DNS 走不通，润色永远失败在
    //   "Failed to connect to tnc3-bjlgy.snssdk.com/0.0.0.0:443"。
    //   这里先试系统 DNS；失败则用 DoH 拿真实 IP，再直连 IP（SNI/Host 仍用原域名）。
    //   识别器那边遇到同一问题，但它可以本地生成 device_id 兜底；密钥协商没得兜，
    //   只能绕开 DNS。
    private static String fetchTnc(String params) throws Exception {
        try {
            HttpURLConnection conn = (HttpURLConnection) new URL(TNC_URL + "?" + params).openConnection();
            conn.setRequestMethod("GET");
            conn.setConnectTimeout(CONNECT_TIMEOUT_MS);
            conn.setReadTimeout(READ_TIMEOUT_MS);
            int code = conn.getResponseCode();
            InputStream is = code >= 200 && code < 300 ? conn.getInputStream() : conn.getErrorStream();
            String resp = is == null ? null : new String(readAll(is), StandardCharsets.UTF_8);
            conn.disconnect();
            if (resp != null && resp.contains("\"data\"")) return resp;
        } catch (Throwable t) {
            SpeechLog.i(TAG + " tnc via system dns failed: " + t.getMessage());
        }
        Throwable last = null;
        for (String ip : resolveViaDoh(TNC_HOST)) {
            try {
                SpeechLog.i(TAG + " tnc retry via doh ip " + ip);
                String resp = httpsGetByIp(TNC_HOST, ip, TNC_PATH + "?" + params);
                if (resp != null && resp.contains("\"data\"")) return resp;
            } catch (Throwable t) {
                last = t;
                SpeechLog.i(TAG + " tnc via " + ip + " failed: " + t.getMessage());
            }
        }
        throw new IllegalStateException("密钥协商失败：DNS 被污染且 DoH 兜底也连不上"
                + (last == null ? "" : "（" + last.getMessage() + "）"));
    }

    /** 用 DoH（阿里 / DNSPod 的 JSON 接口）拿 A 记录 —— 绕开被污染的系统 DNS。 */
    private static java.util.List<String> resolveViaDoh(String host) {
        java.util.List<String> ips = new java.util.ArrayList<>();
        String[] endpoints = new String[]{
                "https://dns.alidns.com/resolve?name=" + host + "&type=1",
                "https://doh.pub/dns-query?name=" + host + "&type=A"
        };
        for (String ep : endpoints) {
            try {
                HttpURLConnection c = (HttpURLConnection) new URL(ep).openConnection();
                c.setConnectTimeout(CONNECT_TIMEOUT_MS);
                c.setReadTimeout(READ_TIMEOUT_MS);
                c.setRequestProperty("Accept", "application/dns-json");
                if (c.getResponseCode() != 200) {
                    c.disconnect();
                    continue;
                }
                String resp = new String(readAll(c.getInputStream()), StandardCharsets.UTF_8);
                c.disconnect();
                org.json.JSONArray arr = new JSONObject(resp).optJSONArray("Answer");
                if (arr == null) continue;
                for (int i = 0; i < arr.length(); i++) {
                    JSONObject a = arr.optJSONObject(i);
                    if (a == null || a.optInt("type", 0) != 1) continue; // 只要 A 记录
                    String ip = a.optString("data", "");
                    if (ip.matches("\\d{1,3}(\\.\\d{1,3}){3}") && !ips.contains(ip)) ips.add(ip);
                }
                if (!ips.isEmpty()) return ips;
            } catch (Throwable t) {
                SpeechLog.i(TAG + " doh " + ep + " failed: " + t.getMessage());
            }
        }
        return ips;
    }

    /** 直连指定 IP 发 GET，但 Host 头与 SNI 仍用真实域名（CDN 按 Host 路由）。 */
    private static String httpsGetByIp(String host, String ip, String pathAndQuery) throws Exception {
        java.net.Socket raw = new java.net.Socket();
        try {
            raw.connect(new java.net.InetSocketAddress(ip, 443), CONNECT_TIMEOUT_MS);
            javax.net.ssl.SSLSocketFactory sf =
                    (javax.net.ssl.SSLSocketFactory) javax.net.ssl.SSLSocketFactory.getDefault();
            // createSocket(socket, host, port, autoClose) 会把 SNI 设成 host
            javax.net.ssl.SSLSocket s = (javax.net.ssl.SSLSocket) sf.createSocket(raw, host, 443, true);
            try {
                s.setSoTimeout(READ_TIMEOUT_MS);
                s.startHandshake();
                String req = "GET " + pathAndQuery + " HTTP/1.1\r\n"
                        + "Host: " + host + "\r\n"
                        + "User-Agent: okhttp/4.2.243.10-wave\r\n"
                        + "Accept: application/json\r\n"
                        + "Connection: close\r\n\r\n";
                OutputStream os = s.getOutputStream();
                os.write(req.getBytes(StandardCharsets.UTF_8));
                os.flush();
                byte[] all = readAll(s.getInputStream());
                return extractHttpBody(all);
            } finally {
                try {
                    s.close();
                } catch (Throwable ignored) {
                }
            }
        } finally {
            try {
                raw.close();
            } catch (Throwable ignored) {
            }
        }
    }

    private static String extractHttpBody(byte[] all) throws Exception {
        String head = new String(all, StandardCharsets.ISO_8859_1);
        int idx = head.indexOf("\r\n\r\n");
        if (idx < 0) throw new IllegalStateException("HTTP 响应格式异常");
        String headers = head.substring(0, idx).toLowerCase(Locale.US);
        byte[] body = java.util.Arrays.copyOfRange(all, idx + 4, all.length);
        if (headers.contains("transfer-encoding: chunked")) body = dechunk(body);
        return new String(body, StandardCharsets.UTF_8);
    }

    private static byte[] dechunk(byte[] b) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        int p = 0;
        while (p < b.length) {
            int lineEnd = p;
            while (lineEnd + 1 < b.length && !(b[lineEnd] == '\r' && b[lineEnd + 1] == '\n')) lineEnd++;
            if (lineEnd + 1 >= b.length) break;
            String sizeLine = new String(b, p, lineEnd - p, StandardCharsets.ISO_8859_1).trim();
            int semi = sizeLine.indexOf(';');
            if (semi >= 0) sizeLine = sizeLine.substring(0, semi);
            int size;
            try {
                size = Integer.parseInt(sizeLine, 16);
            } catch (Exception e) {
                break;
            }
            p = lineEnd + 2;
            if (size == 0) break;
            if (p + size > b.length) size = b.length - p;
            out.write(b, p, size);
            p += size + 2; // 跳过数据块后的 CRLF
        }
        return out.toByteArray();
    }

    private static byte[] readAll(InputStream is) throws Exception {
        ByteArrayOutputStream bos = new ByteArrayOutputStream();
        byte[] buf = new byte[4096];
        int n;
        while ((n = is.read(buf)) > 0) bos.write(buf, 0, n);
        is.close();
        return bos.toByteArray();
    }

    private static String urlEncode(String s) {
        try {
            return java.net.URLEncoder.encode(s, "UTF-8");
        } catch (Throwable t) {
            return s;
        }
    }

    private static String randomHex(int bytes) {
        byte[] b = new byte[bytes];
        new SecureRandom().nextBytes(b);
        StringBuilder sb = new StringBuilder(bytes * 2);
        for (byte x : b) sb.append(String.format(Locale.US, "%02x", x & 0xff));
        return sb.toString();
    }

    // ---------------- ChaCha20（RFC 8439，key=32B / nonce=12B / counter 从 0 起） ----------------

    private static int rotl(int v, int n) {
        return Integer.rotateLeft(v, n);
    }

    private static void quarter(int[] s, int a, int b, int c, int d) {
        s[a] += s[b]; s[d] = rotl(s[d] ^ s[a], 16);
        s[c] += s[d]; s[b] = rotl(s[b] ^ s[c], 12);
        s[a] += s[b]; s[d] = rotl(s[d] ^ s[a], 8);
        s[c] += s[d]; s[b] = rotl(s[b] ^ s[c], 7);
    }

    private static int le32(byte[] b, int off) {
        return (b[off] & 0xff) | ((b[off + 1] & 0xff) << 8)
                | ((b[off + 2] & 0xff) << 16) | ((b[off + 3] & 0xff) << 24);
    }

    private static void le32put(byte[] b, int off, int v) {
        b[off] = (byte) v;
        b[off + 1] = (byte) (v >>> 8);
        b[off + 2] = (byte) (v >>> 16);
        b[off + 3] = (byte) (v >>> 24);
    }

    /** ChaCha20 流加解密（对称：同一函数既是加密也是解密）。 */
    private static byte[] chacha20(byte[] data, byte[] key, byte[] nonce, int counter) {
        if (key.length != 32 || nonce.length != 12)
            throw new IllegalArgumentException("ChaCha20 needs 32B key / 12B nonce");

        int[] base = new int[16];
        byte[] constants = "expand 32-byte k".getBytes(StandardCharsets.US_ASCII);
        // ★★ 2026-11-22 关键修复：密钥是 32 字节 = **8 个 word**（base[4..11]）。
        //   原来把常量和密钥塞进同一个 `i < 4` 的循环里，密钥只填了 base[4..7]，
        //   后 16 字节密钥全是 0 ⇒ 密文与服务端算的完全不同。
        //   表现：HTTP 200 但返回 {"code":400,"msg":"invalid character 'x' looking for
        //   beginning of value"}（服务端解密出一堆乱码再按 JSON 解析），润色永远失败。
        //   校验方法：同一 key/nonce 下 "hello" 的密文必须与 Python cryptography 的
        //   ChaCha20 完全一致（本例 R3AJZQ8=）。
        for (int i = 0; i < 4; i++) base[i] = le32(constants, i * 4);   // 0..3   常量
        for (int i = 0; i < 8; i++) base[4 + i] = le32(key, i * 4);     // 4..11  密钥
        // 布局：constants(4) + key(8) + counter(1) + nonce(3) = 16 words
        // ⚠️ nonce 只有 12 字节 = 3 words，绝不能循环 i<4（会读越界）
        base[12] = counter;
        base[13] = le32(nonce, 0);
        base[14] = le32(nonce, 4);
        base[15] = le32(nonce, 8);

        byte[] out = new byte[data.length];
        int[] state = new int[16];
        byte[] stream = new byte[64];
        for (int offset = 0; offset < data.length; offset += 64) {
            System.arraycopy(base, 0, state, 0, 16);
            for (int r = 0; r < 10; r++) {
                quarter(state, 0, 4, 8, 12);  quarter(state, 1, 5, 9, 13);
                quarter(state, 2, 6, 10, 14); quarter(state, 3, 7, 11, 15);
                quarter(state, 0, 5, 10, 15); quarter(state, 1, 6, 11, 12);
                quarter(state, 2, 7, 8, 13);  quarter(state, 3, 4, 9, 14);
            }
            for (int i = 0; i < 16; i++) le32put(stream, i * 4, state[i] + base[i]);
            int len = Math.min(64, data.length - offset);
            for (int i = 0; i < len; i++) out[offset + i] = (byte) (data[offset + i] ^ stream[i]);
            base[12]++;
        }
        return out;
    }
}
