package com.osfans.trime;

import android.content.Context;
import android.content.SharedPreferences;
import android.util.Log;

import com.osfans.trime.core.DataManager;
import com.osfans.trime.core.Rime;
import com.osfans.trime.util.Function;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.DataOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.RandomAccessFile;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.MappedByteBuffer;
import java.nio.channels.FileChannel;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * ★★ 2026-10-19 本地定制：词组提醒（用户需求）。
 *
 * <p>需求：在输入框里逐字上屏（打「单」「你」「好」）时，如果上屏的字刚好是**方案词库里的
 * 一个词组**（「你好」），就在工具栏浮动提示一下 —— 纯提示，不改任何文字。
 *
 * <p>实现说明：
 * <ul>
 *   <li>Rime 这层没有"查词"API，所以自己把词库读成内存表：**只加载当前方案声明的词库**
 *       （部署产物 schema.yaml 的 translator/dictionary + import_tables，通常就是
 *       {@code /sdcard/Documents/rime/schemas/<方案组>/<方案>.dict.yaml}）。
 *       ★ 2026-10-20 起**不再**跨目录扫描全部 *.dict.yaml：那会把拼音/英文/别的五笔词库
 *       一起并进来（实测 files=44 words=785209），编码互相污染。</li>
 *   <li>**简码优先**：同一个词常有多条编码（全码 + 各级简码），只保留**最短**那条；
 *       若该编码在候选里不是第一个，还会记下选重键（「大家」→ {@code d4}）。</li>
 *   <li>**运行时读**（用户选的）：签名 = 词库文件的 路径+mtime+size 列表，变了才重建索引；
 *       索引写成 app 私有目录下的 {@code dict_hint_cache.bin}（按词排序的定长记录），
 *       用 {@link MappedByteBuffer} 只读映射 + 二分查找 —— **Java 堆占用≈0**（旧实现是
 *       HashMap 常驻 12.3MB）。方案组/当前方案变化也会触发重建。</li>
 *   <li>触发点：{@link TrimeService#commitText}。滚动保留最近 {@link #TAIL_MAX} 个上屏字符，
 *       只查**以刚上屏字结尾**的 2~MAX_CJK 字后缀；长词命中即不再报被它包含的短词。</li>
 *   <li>提示条件（2026-10-20 用户定）：①拆成两段打的词一律提示（哪怕没简码）；
 *       ②一次性打完的词，只有存在 ≤{@link #SHORT_CODE_MAX} 键的简码**且这次打的键数多于该简码**
 *       时才提示（打全码教你捷径；打简码本身则不重复提示）；
 *       ③同词 {@link #REPEAT_MS} 内不重复；④任意两提示间隔 ≥ {@link #MIN_HINT_GAP_MS}。</li>
 *   <li>开关：设置页「词组提醒」，默认开；词库找不到/解析失败一律静默（不影响输入）。</li>
 * </ul>
 */
public class DictHint {
    private static final String TAG = "DictHint";

    /** 中文2 自定义 Rime 数据根（documents/rime）之外的兜底：上游 trime 的默认路径。 */
    private static final String[] FALLBACK_ROOTS = {"/sdcard/Rime", "/sdcard/rime"};
    private static final int MAX_DEPTH = 3;
    /**
     * 词最长 9 字。★ 2026-10-20：原来写 6，把「中华人民共和国」这类 7 字词、
     * 以及 8~9 字的俗语（本机词库共 610 条）全挡在提示表外了。9 字已覆盖 99.9%
     * （词库里 &gt;9 字只有 23 条），且 {@link #TAIL_MAX}=16 足够容纳。
     */
    private static final int MAX_CJK = 9;
    /** 词库上限：超了截断（防个别超大词库把输入法进程 Java 堆撑爆）。 */
    private static final int MAX_WORDS = 400_000;
    /** 滚动 buffer 长度（上屏文本尾部）。 */
    private static final int TAIL_MAX = 16;
    /** 同一个词多久之内不重复提示。 */
    private static final long REPEAT_MS = 60_000;
    /** 任意两个提示之间的最小间隔：连续打字时别每凑成一个词就弹一次（降噪）。 */
    private static final long MIN_HINT_GAP_MS = 1_500;
    /**
     * 键盘每次唤起时，最多多久做一次「后台」签名校验。
     * ★ 主线程绝不在这里扫目录（递归 listFiles 是唤起变慢的元凶），只比时间戳。
     */
    private static final long CHECK_INTERVAL_MS = 30_000;
    private static final String PREF_KEY = "dict_hint";
    /** 是否在提示里带上词的编码（拼音/五笔码，词库里本来就有）。 */
    private static final String PREF_KEY_CODE = "dict_hint_code";

    /**
     * ★ 2026-10-20 用户要求：**提示简码为主**。
     * 一次性打完的词，只有存在 ≤ {@link #SHORT_CODE_MAX} 键的简码时才提示（教你捷径）；
     * 拆成两段打的词不受此限（见 {@code check()}）。
     */
    private static final int SHORT_CODE_MAX = 2;

    // ---------------------------------------------------------------- 磁盘索引格式（mmap）
    //
    // ★ 2026-10-20 内存优化：原来把 8.8 万词读成 HashMap<String,String>，实测常驻 ~12.3MB
    //   （词条本身只有 1.43MB，剩下全是 String 对象头 + char[] 对象头 + HashMap.Node 的固定开销）。
    //   现在改成**定长记录的排序文件**，用 MappedByteBuffer 只读映射 + 二分查找：
    //     · 页是 file-backed、可被系统回收，**不计入 Java 堆**，不会 OOM；
    //     · 文件 88040 × 32B = 2.69MB，按需换页，实际常驻物理内存通常只有几十 KB；
    //     · 查询 = log2(88040) ≈ 17 次比较，远低于 1ms，上屏一次查一次完全无感。
    //   ⚠️ Java 的 MappedByteBuffer 底层就是 mmap(2)，和 C++ 侧 mmap 是同一个系统调用，
    //      所以**不需要改 librime**：改 native 也是新建一份反向索引（rime 自身没有
    //      text→code 反查，table.h 里没有任何 reverse 索引），内存效果完全相同。
    private static final int HINT_MAGIC = 0x44483230; // "DH20"
    private static final int HINT_VERSION = 1;
    /** 单条定长记录：词(18B, UTF-16BE) + 词长(1B) + 码(8B, ASCII) + 码长(1B) + 序号(1B) + 保留(3B)。 */
    private static final int REC_SIZE = 32;
    private static final int CODE_MAX_BYTES = 8;   // 五笔 4，拼音最长 6（zhuang），8 够
    private static final int OFF_WORDLEN = MAX_CJK * 2;   // 18
    private static final int OFF_CODE = OFF_WORDLEN + 1;  // 19
    private static final int OFF_CODELEN = OFF_CODE + CODE_MAX_BYTES; // 27
    private static final int OFF_RANK = OFF_CODELEN + 1;  // 28
    private static final int HEADER_SIZE = 20;     // magic/version/count/recSize/sigLen

    /**
     * 词库内部值的分隔符：{@code 编码 + '\u0001' + 序号}。
     * <p>为什么要存序号：同一个词常有多条编码（全码 + 各级简码），用户要的是
     * **最短能打出它的那条**；如果那条简码在候选里不是第一个，还要带上选重键
     * （例：「大家」全码 dope、简码 d 排第 4 ⇒ 提示 {@code d4}）。
     */
    private static final char RANK_SEP = '\u0001';

    private static volatile DictHint sInstance;

    private final Context mAppContext;
    /** 磁盘索引文件（定长记录 + 二分），mmap 只读映射，不占 Java 堆。 */
    private final File mHintFile;
    /**
     * 词 → 输入编码（词库里每行本来就带编码，顺手存下，提示时直接给出）。
     * <p>★ 2026-10-20：**降级路径**专用。正常情况走 {@link #mBuf} 的 mmap 索引（堆占用≈0）；
     * 只有 mmap 打不开（文件损坏 / 格式不符 / 映射失败）时才退回这张内存表。
     * volatile + 整表替换：重载时后台线程解析出一张新表再原子换上，
     * 主线程 check() 永远读到一张完整的表，不会读到「清空一半」的中间态。
     */
    private volatile Map<String, String> mWords = Collections.emptyMap();
    /** mmap 索引（null ⇒ 未就绪，走 {@link #mWords} 降级）。整块替换，只读线程安全。 */
    private volatile MappedByteBuffer mBuf = null;
    /** 记录条数（配合 {@link #mRecBase} 做二分）。 */
    private volatile int mRecCount = 0;
    /** 第一条记录的文件偏移（= HEADER_SIZE + sigLen）。 */
    private volatile int mRecBase = 0;
    private final StringBuilder mTail = new StringBuilder(TAIL_MAX + 8);

    private volatile String mSignature = "";
    /** 词库已解析完成（volatile：主线程读、后台线程写）。 */
    private volatile boolean mLoaded = false;
    /** 已有加载线程在跑（volatile：防并发重复起线程）。 */
    private volatile boolean mLoading = false;
    /** 上次做签名校验的时间（主线程只读它做节流，绝不扫目录）。 */
    private volatile long mLastCheckAt = 0;
    private long mLastShownAt = 0;
    private String mLastShownWord = null;

    /** 查词回调（在调用方线程回调，通常已是主线程；调用方自行 post 保险）。 */
    public interface Callback {
        void onWords(List<String> words);
    }

    public static DictHint get(Context context) {
        if (context == null) return null;
        if (sInstance == null) {
            synchronized (DictHint.class) {
                if (sInstance == null) sInstance = new DictHint(context.getApplicationContext());
            }
        }
        return sInstance;
    }

    private DictHint(Context appContext) {
        mAppContext = appContext;
        mHintFile = new File(appContext.getFilesDir(), "dict_hint_cache.bin");
    }

    /**
     * 词库搜索根（按优先级）：
     * <ol>
     *   <li>{@link Config#getUserDataDir()} —— 当前方案组目录（用户方案/词库主位置）</li>
     *   <li>{@link Config#getDataDir()} —— rime 数据根（rime-ice 的 cn_dicts 等公用词库）</li>
     *   <li>{@link DataManager#getSharedDataDir()} 与其 build —— app 私有共享数据</li>
     *   <li>{@link DataManager#getStagingDir()} —— 部署产物目录（build/*.yaml 兜底）</li>
     *   <li>上游 trime 默认路径 /sdcard/Rime（兜底）</li>
     * </ol>
     */
    private String[] roots() {
        List<String> roots = new ArrayList<>();
        try {
            roots.add(Config.getUserDataDir());
            roots.add(Config.getDataDir());
            roots.add(DataManager.getSharedDataDir().getAbsolutePath());
            roots.add(new File(DataManager.getSharedDataDir(), "build").getAbsolutePath());
            roots.add(DataManager.getStagingDir().getAbsolutePath());
        } catch (Throwable ignored) {
        }
        Collections.addAll(roots, FALLBACK_ROOTS);
        try {
            roots.add(new File(mAppContext.getFilesDir(), "rime").getAbsolutePath());
        } catch (Throwable ignored) {
        }
        return roots.toArray(new String[0]);
    }

    private boolean isEnabled() {
        try {
            SharedPreferences pref = Function.getPref(mAppContext);
            if (pref == null) return false;
            return pref.getBoolean(PREF_KEY, true);
        } catch (Throwable t) {
            return false;
        }
    }

    /**
     * 开菜单/启动时调用。异步加载词库（有缓存则秒开），失败静默。
     * <p>★ 性能：本方法在 {@code onStartInputView} 里被主线程调用，所以**绝不能**
     * 做任何可能阻塞的事：
     * <ul>
     *   <li>不扫目录（递归 listFiles 是唤起变慢的元凶）；</li>
     *   <li>不调 Rime（{@code RimeDispatcher.submit} 会同步等待，最多阻塞 2 秒）。</li>
     * </ul>
     * 这里只做一次 {@code long} 比较（时间节流），真正的文件扫描 / 签名计算 /
     * 方案识别 / 解析全部在 {@link #load()} 的后台线程里。
     * 切方案 / 重新部署由 {@link #onSchemaChanged()} 立即触发后台重载。
     */
    public void ensureLoaded() {
        if (!isEnabled()) return;
        synchronized (this) {
            if (mLoading) return; // 已有线程在跑
            if (mLoaded && System.currentTimeMillis() - mLastCheckAt < CHECK_INTERVAL_MS) return;
            mLoading = true;
        }
        new Thread(this::load, "DictHint-Load").start();
    }

    /**
     * 切方案 / 重新部署完成时由 {@link TrimeService} 调用：作废节流时间戳，
     * 让下一次 {@link #ensureLoaded()}（或本方法内立刻）在**后台**重载词库。
     * 主线程零阻塞。
     */
    public void onSchemaChanged() {
        mLastCheckAt = 0;
        ensureLoaded();
    }

    private void load() {
        // mLoading 由 ensureLoaded() 在起线程前置 true；这里只负责最后清零。
        mLastCheckAt = System.currentTimeMillis();
        Log.i(TAG, "load start (v5 mmap-index)");
        try {
            // ★ 2026-10-20 事故修复：服务刚启动时 Rime 可能还没就绪，
            //   currentSchemaId() 返回空 ⇒ 以前会掉进「全目录扫描」兜底，把拼音/英文/
            //   别的五笔词库一起并进来（实测 files=44 words=785209），「大家」因此取到
            //   别家的编码 "da"。现在改为**等方案就绪**：小睡重试，拿不到就本次放弃，
            //   等 SchemaMessage / 下次唤起再试——绝不跨词库混用编码。
            List<File> files = null;
            String schemaId = "";
            for (int i = 0; i < 8; i++) {
                schemaId = currentSchemaId();
                if (!schemaId.isEmpty()) {
                    files = schemaDictFiles(schemaId);
                    if (!files.isEmpty()) break;
                }
                Thread.sleep(250);
            }
            if (files == null || files.isEmpty()) {
                Log.w(TAG, "dict not ready, schema=" + schemaId + " (will retry later)");
                return; // finally 清 mLoading；mLoaded 仍 false ⇒ 下次 ensureLoaded 会重试
            }
            String sig = schemaId + "\n" + signatureOf(files);
            if (sig.equals(mSignature) && mLoaded) {
                // 同一份词库、索引已就绪。★ 必须留一行日志：否则"词库没变"和"功能没跑"
                // 在 logcat 里长得一模一样（排查时白找半天）。
                Log.i(TAG, "index current: count=" + mRecCount + " schema=" + schemaId
                        + (mBuf != null ? " (mmap)" : " (map)"));
                return;
            }
            // ① 先试已有索引文件（签名匹配就直接 mmap，秒开，连 yaml 都不用解析）
            if (openHintIndex(sig)) {
                mSignature = sig;
                mLoaded = true;
                Log.i(TAG, "index mapped: count=" + mRecCount + " file=" + mHintFile.length() / 1024 + "KB"
                        + " schema=" + schemaId);
                selfTest();
                return;
            }
            // ② 解析词库 → 写索引文件 → mmap。解析用的临时 Map 写完就丢（不再常驻）。
            Map<String, String> fresh = new HashMap<>(1 << 17);
            parseFiles(files, fresh);
            boolean wrote = writeHintIndex(sig, fresh);
            if (wrote && openHintIndex(sig)) {
                fresh = null; // 让 12MB 的临时表尽快被回收，常驻只剩 mmap（堆≈0）
                mWords = Collections.emptyMap();
                mSignature = sig;
                mLoaded = true;
                Log.i(TAG, "index built: count=" + mRecCount + " words=" + mRecCount
                        + " file=" + mHintFile.length() / 1024 + "KB schema=" + schemaId);
                selfTest();
                return;
            }
            // ③ 兜底：索引文件写不出来/映射失败 ⇒ 退回内存表（功能不受影响，只是占 12MB）
            Log.w(TAG, "index unavailable, fallback to in-memory map (" + fresh.size() + " words)");
            mWords = fresh;
            mBuf = null;
            mSignature = sig;
            mLoaded = true;
            Log.i(TAG, "dict loaded (map): files=" + files.size() + " words=" + mWords.size()
                    + " schema=" + schemaId);
        } catch (Throwable t) {
            Log.w(TAG, "dict load failed", t);
        } finally {
            mLoading = false;
        }
    }

    // ---------------------------------------------------------------- 按当前方案定位词库

    /**
     * 读**部署产物**里的当前方案配置（{@code <staging>/build/<schema_id>.schema.yaml}），
     * 取 translator/dictionary 与 import_tables 列出的词库名，在词库根目录里找对应
     * {@code *.dict.yaml} / {@code *.txt}。找不到返回空（调用方退回全扫）。
     */
    private List<File> schemaDictFiles(String schemaId) {
        if (schemaId.isEmpty()) return Collections.emptyList();
        List<String> names = new ArrayList<>();
        try {
            File schemaYaml = new File(DataManager.getStagingDir(),
                    "build/" + schemaId + ".schema.yaml");
            if (!schemaYaml.isFile()) {
                schemaYaml = new File(Config.getUserDataDir(), schemaId + ".schema.yaml");
            }
            if (!schemaYaml.isFile()) {
                schemaYaml = new File(DataManager.getPrebuiltDataDir(),
                        schemaId + ".schema.yaml");
            }
            if (schemaYaml.isFile()) names = parseSchemaDictNames(schemaYaml);
        } catch (Throwable ignored) {
        }
        // 读不到 schema.yaml 时，直接按方案名找 <方案>.dict.yaml（大多数方案就是这么命名的）
        if (names.isEmpty()) names.add(schemaId);
        List<File> out = new ArrayList<>();
        String[] roots = roots();
        for (String name : names) {
            if (name.isEmpty()) continue;
            for (String root : roots) {
                File f = findDictFile(new File(root), name);
                if (f != null) {
                    if (!out.contains(f)) out.add(f);
                    break;
                }
            }
        }
        Collections.sort(out, Comparator.comparing(File::getAbsolutePath));
        return out;
    }

    /** 在 root（及其子目录，最多 3 层）下找词库文件 <name>.dict.yaml / <name>.txt。 */
    private File findDictFile(File root, String name) {
        List<File> found = new ArrayList<>();
        collectDictByName(root, name, 0, found);
        return found.isEmpty() ? null : found.get(0);
    }

    private void collectDictByName(File dir, String name, int depth, List<File> out) {
        if (dir == null || depth > MAX_DEPTH || !out.isEmpty()) return;
        File[] fs = dir.listFiles();
        if (fs == null) return;
        for (File f : fs) {
            String fn = f.getName();
            if (f.isDirectory()) {
                if (!fn.startsWith(".")) collectDictByName(f, name, depth + 1, out);
            } else if (fn.equals(name + ".dict.yaml") || fn.equals(name + ".txt")) {
                out.add(f);
                return;
            }
        }
    }

    /**
     * 简易解析 schema.yaml：translator 段里的 {@code dictionary: xxx} 与
     * {@code import_tables:} 列表里的 {@code - xxx} 项（允许子路径）。
     * 部署产物一定是规范缩进，够用；解析失败返回空。
     */
    private static List<String> parseSchemaDictNames(File schemaYaml) {
        List<String> names = new ArrayList<>();
        try (java.io.BufferedReader r = new java.io.BufferedReader(
                new java.io.InputStreamReader(
                        new java.io.FileInputStream(schemaYaml),
                        java.nio.charset.StandardCharsets.UTF_8))) {
            String line;
            boolean inTranslator = false;
            boolean inImportTables = false;
            while ((line = r.readLine()) != null) {
                if (line.trim().isEmpty() || line.trim().startsWith("#")) continue;
                boolean topLevel = !Character.isWhitespace(line.charAt(0));
                String t = line.trim();
                if (topLevel) {
                    inTranslator = t.equals("translator:");
                    inImportTables = false;
                    continue;
                }
                if (!inTranslator) continue;
                if (t.startsWith("- ")) {
                    if (inImportTables) {
                        String v = t.substring(2).trim();
                        if (!v.isEmpty()) names.add(v);
                    }
                    continue;
                }
                if (t.equals("import_tables:")) {
                    inImportTables = true;
                } else if (t.equals("dictionary:")) {
                    // 行内值形如 dictionary: luna_pinyin
                } else if (t.startsWith("dictionary:")) {
                    String v = t.substring("dictionary:".length()).trim();
                    if (!v.isEmpty()) names.add(v);
                    inImportTables = false;
                } else if (!t.startsWith(".")) {
                    inImportTables = false;
                }
            }
        } catch (Throwable ignored) {
        }
        return names;
    }

    // ---------------------------------------------------------------- 扫描词库文件

    private static String signatureOf(List<File> files) {
        if (files == null || files.isEmpty()) return "";
        StringBuilder sb = new StringBuilder();
        for (File f : files) {
            sb.append(f.getAbsolutePath()).append('|')
                    .append(f.lastModified()).append('|')
                    .append(f.length()).append('\n');
        }
        return sb.toString();
    }

    /** 当前方案 id（Rime 实例拿，失败/未启动时为空串）。 */
    private static String currentSchemaId() {
        try {
            TrimeService svc = TrimeService.getInstance();
            if (svc == null) return "";
            Rime rime = svc.getRime();
            if (rime == null) return "";
            String id = rime.selectedSchemaId();
            return id == null ? "" : id;
        } catch (Throwable t) {
            return "";
        }
    }

    // ---------------------------------------------------------------- 解析词库（rime dict.yaml）

    private void parseFiles(List<File> files, Map<String, String> target) {
        // 编码 → 该编码已出现的次数（= 下一个候选的序号）。★ 必须跨文件共享，
        // 且**单字也计数**，否则序号会和 rime 的真实候选列表错位。
        Map<String, Integer> codeCount = new HashMap<>(1 << 16);
        for (File f : files) {
            if (target.size() >= MAX_WORDS) {
                Log.w(TAG, "word cap reached, stop at " + f.getName());
                break;
            }
            try (InputStream is = new BufferedInputStream(new FileInputStream(f), 1 << 16)) {
                parseStream(is, target, codeCount);
            } catch (Throwable t) {
                Log.w(TAG, "parse failed: " + f.getAbsolutePath(), t);
            }
        }
    }

    private void parseStream(InputStream is, Map<String, String> target,
                             Map<String, Integer> codeCount) throws Exception {
        byte[] buf = new byte[1 << 16];
        int n;
        StringBuilder line = new StringBuilder(128);
        while ((n = is.read(buf)) > 0) {
            int start = 0;
            for (int i = 0; i < n; i++) {
                if (buf[i] == '\n') {
                    line.append(new String(buf, start, i - start, "UTF-8"));
                    parseLine(line.toString(), target, codeCount);
                    line.setLength(0);
                    start = i + 1;
                }
            }
            line.append(new String(buf, start, n - start, "UTF-8"));
        }
        parseLine(line.toString(), target, codeCount);
    }

    private void parseLine(String raw, Map<String, String> target,
                           Map<String, Integer> codeCount) {
        if (raw == null) return;
        String line = raw.trim();
        if (line.isEmpty() || line.startsWith("#") || line.startsWith("---")) return;
        // 头部元数据（name:/version:/columns: 及其 "- text" 列表项）不是词条，直接跳过
        if (line.charAt(0) == '-' || line.indexOf(':') >= 0) return;
        // 词条：词 <空白> 编码 [词频]
        int cut = -1;
        for (int i = 0; i < line.length(); i++) {
            char c = line.charAt(i);
            if (c == '\t' || c == ' ') {
                cut = i;
                break;
            }
        }
        String word = cut > 0 ? line.substring(0, cut) : line;
        // 编码：第一个空白后的下一个 token（到下一个空白为止）。没有就算了。
        String code = "";
        if (cut > 0 && cut + 1 < line.length()) {
            int end = cut + 1;
            while (end < line.length() && line.charAt(end) != '\t' && line.charAt(end) != ' ') end++;
            code = line.substring(cut + 1, end);
        }
        if (code.isEmpty()) return;
        // ★ 序号：该编码下第几个候选（**含单字**——rime 的候选列表里单字也占位。
        //   例：编码 d 的候选依次是 在/而/研究/大家/… ⇒ 大家在 d 下排第 4，选重键是 4）。
        int rank = codeCount.merge(code, 1, Integer::sum);
        if (word.length() < 2 || word.length() > MAX_CJK) return;
        for (int i = 0; i < word.length(); i++) {
            if (!isCJK(word.charAt(i))) return;
        }
        // ★ 有简码就提示简码：同一个词可能有多条编码（全码 + 各级简码），取**最短**的；
        //   长度相同时取序号更小（更好按）的。存储格式 "编码\u0001序号"，显示时再拼。
        String old = target.get(word);
        if (old != null) {
            int sep = old.indexOf(RANK_SEP);
            String oldCode = sep < 0 ? old : old.substring(0, sep);
            int oldRank = sep < 0 ? 1 : parseIntSafe(old.substring(sep + 1));
            if (code.length() > oldCode.length()) return;
            if (code.length() == oldCode.length() && rank >= oldRank) return;
        }
        if (target.size() >= MAX_WORDS && !target.containsKey(word)) return;
        target.put(word, code + RANK_SEP + rank);
    }

    private static int parseIntSafe(String s) {
        try {
            return Integer.parseInt(s);
        } catch (Throwable t) {
            return 1;
        }
    }

    private static boolean isCJK(char c) {
        return (c >= 0x4E00 && c <= 0x9FFF)   // CJK 统一表意符号（基本区）
                || (c >= 0x3400 && c <= 0x4DBF) // 扩展 A
                || (c >= 0x20000 && c <= 0x2A6DF); // 扩展 B（罕见）
    }

    // ---------------------------------------------------------------- 磁盘索引（mmap）

    /**
     * 把「词 → 编码+序号」写成**按词排序的定长记录文件**，供 {@link #openHintIndex} mmap 二分。
     * <p>排序用 {@link Arrays#sort(Object[])}（即 {@code String.compareTo}：逐 char 比、短的在前），
     * 必须与 {@link #compareWord} 的比较规则**完全一致**，否则二分找不到。
     */
    private boolean writeHintIndex(String sig, Map<String, String> map) {
        File tmp = new File(mHintFile.getAbsolutePath() + ".tmp");
        try {
            byte[] sigBytes = sig.getBytes("UTF-8");
            String[] keys = map.keySet().toArray(new String[0]);
            java.util.Arrays.sort(keys);
            int count = 0;
            try (DataOutputStream out = new DataOutputStream(
                    new BufferedOutputStream(new FileOutputStream(tmp), 1 << 16))) {
                // 头部先占位，写完再回填 count（省一次数组遍历）
                out.writeInt(HINT_MAGIC);
                out.writeInt(HINT_VERSION);
                out.writeInt(0);          // count，稍后回填
                out.writeInt(REC_SIZE);
                out.writeInt(sigBytes.length);
                out.write(sigBytes);
                byte[] rec = new byte[REC_SIZE];
                for (String w : keys) {
                    String v = map.get(w);
                    if (w == null || v == null || w.length() < 2 || w.length() > MAX_CJK) continue;
                    int sep = v.indexOf(RANK_SEP);
                    String code = sep < 0 ? v : v.substring(0, sep);
                    int rank = sep < 0 ? 1 : parseIntSafe(v.substring(sep + 1));
                    if (code.isEmpty() || code.length() > CODE_MAX_BYTES) continue;
                    java.util.Arrays.fill(rec, (byte) 0);
                    for (int i = 0; i < w.length(); i++) {
                        char c = w.charAt(i);
                        rec[i * 2] = (byte) (c >> 8);      // UTF-16BE：与 getShort 的字节序一致
                        rec[i * 2 + 1] = (byte) c;
                    }
                    rec[OFF_WORDLEN] = (byte) w.length();
                    for (int i = 0; i < code.length(); i++) rec[OFF_CODE + i] = (byte) code.charAt(i);
                    rec[OFF_CODELEN] = (byte) code.length();
                    rec[OFF_RANK] = (byte) Math.min(rank, 255);
                    out.write(rec);
                    count++;
                }
                out.flush();
            }
            // 回填真实条数（偏移 8 = count 字段）
            try (RandomAccessFile raf = new RandomAccessFile(tmp, "rw")) {
                raf.seek(8);
                raf.writeInt(count);
            }
            // 原子替换：rename(2) 覆盖同名文件是原子的；旧 mmap 仍指向旧 inode，不会被破坏
            if (!tmp.renameTo(mHintFile)) {
                mHintFile.delete();
                if (!tmp.renameTo(mHintFile)) return false;
            }
            return count > 0;
        } catch (Throwable t) {
            Log.w(TAG, "write index failed", t);
            try {
                tmp.delete();
            } catch (Throwable ignore) {
            }
            return false;
        }
    }

    /** 打开并校验索引文件，签名一致才映射。成功后堆上只多一个几十字节的 Buffer 对象。 */
    private boolean openHintIndex(String sig) {
        RandomAccessFile raf = null;
        try {
            if (!mHintFile.isFile()) return false;
            raf = new RandomAccessFile(mHintFile, "r");
            long size = raf.length();
            if (size < HEADER_SIZE) return false;
            FileChannel ch = raf.getChannel();
            // 只读映射整文件：页由内核按需换入，file-backed 可回收，不进 Java 堆
            MappedByteBuffer buf = ch.map(FileChannel.MapMode.READ_ONLY, 0, size);
            buf.order(ByteOrder.BIG_ENDIAN);
            if (buf.getInt(0) != HINT_MAGIC || buf.getInt(4) != HINT_VERSION) return false;
            int count = buf.getInt(8);
            int recSize = buf.getInt(12);
            int sigLen = buf.getInt(16);
            if (recSize != REC_SIZE || count <= 0 || sigLen <= 0 || sigLen > (1 << 20)) return false;
            long expect = (long) HEADER_SIZE + sigLen + (long) count * REC_SIZE;
            if (expect != size) return false; // 文件被截断/格式不符
            byte[] sb = new byte[sigLen];
            for (int i = 0; i < sigLen; i++) sb[i] = buf.get(HEADER_SIZE + i);
            if (!sig.equals(new String(sb, "UTF-8"))) return false; // 词库变了，重新生成
            mRecBase = HEADER_SIZE + sigLen;
            mRecCount = count;
            mBuf = buf;
            mWords = Collections.emptyMap();
            return true;
        } catch (Throwable t) {
            Log.w(TAG, "open index failed", t);
            return false;
        } finally {
            try {
                if (raf != null) raf.close(); // 关闭 fd 不影响已建立的映射
            } catch (Throwable ignore) {
            }
        }
    }

    /** 二分查找一条记录；命中返回 {@code 编码\u0001序号}，否则 null。 */
    private String lookupIndex(String word) {
        MappedByteBuffer b = mBuf;
        if (b == null || word.length() < 2 || word.length() > MAX_CJK) return null;
        // 快照式读入局部变量：重建索引时三个字段不是原子更新的，混代最多查不到（不会查错，
        // 因为最终是逐字符比较命中），再配合越界判断保证绝不抛异常打断上屏。
        final int count = mRecCount;
        final int base = mRecBase;
        final int cap = b.capacity();
        final int wlen = word.length();
        int lo = 0, hi = count - 1;
        try {
            while (lo <= hi) {
                int mid = (lo + hi) >>> 1;
                int off = base + mid * REC_SIZE;
                if (off < 0 || off + REC_SIZE > cap) return null;
                int cmp = compareWord(b, off, word, wlen);
                if (cmp == 0) {
                    int clen = b.get(off + OFF_CODELEN) & 0xFF;
                    if (clen <= 0 || clen > CODE_MAX_BYTES) return null;
                    char[] cs = new char[clen];
                    for (int i = 0; i < clen; i++) cs[i] = (char) (b.get(off + OFF_CODE + i) & 0xFF);
                    int rank = b.get(off + OFF_RANK) & 0xFF;
                    return new String(cs) + RANK_SEP + rank;
                }
                if (cmp < 0) lo = mid + 1;
                else hi = mid - 1;
            }
        } catch (Throwable t) {
            Log.w(TAG, "lookup failed: " + word, t);
        }
        return null;
    }

    /** 与 {@code String.compareTo} 语义一致：逐 char 比，前缀短者在前。 */
    private static int compareWord(MappedByteBuffer b, int off, String w, int wlen) {
        int len = b.get(off + OFF_WORDLEN) & 0xFF;
        int n = Math.min(len, wlen);
        for (int i = 0; i < n; i++) {
            char c1 = (char) (((b.get(off + i * 2) & 0xFF) << 8) | (b.get(off + i * 2 + 1) & 0xFF));
            char c2 = w.charAt(i);
            if (c1 != c2) return c1 < c2 ? -1 : 1;
        }
        return Integer.compare(len, wlen);
    }

    /**
     * 加载后自检：探几个常见词，确认索引真能查出来。
     * <p>不依赖 {@code BuildConfig.DEBUG}（release 包也打），因为"词库加载成功"和
     * "查得到词"是两件事 —— 前者日志正常、后者坏掉时，现象就是"完全没有提示"，
     * 从外面看和"条件不满足"一模一样，极难分辨。
     * <p>日志形如 {@code self-test: 大家=d4 你好=f7 中国=s6}；三个全 null ⇒ 索引/二分有问题。
     */
    private void selfTest() {
        try {
            StringBuilder sb = new StringBuilder();
            for (String w : new String[]{"大家", "你好", "中国"}) {
                String v = mBuf != null ? lookupIndex(w) : mWords.get(w);
                sb.append(' ').append(w).append('=');
                if (v == null) {
                    sb.append("null");
                } else {
                    int sep = v.indexOf(RANK_SEP);
                    sb.append(sep < 0 ? v : v.substring(0, sep) + v.substring(sep + 1));
                }
            }
            Log.i(TAG, "self-test:" + sb);
        } catch (Throwable t) {
            Log.w(TAG, "self-test failed", t);
        }
    }

    // ---------------------------------------------------------------- 查词

    /**
     * 一次上屏后调用。查最近上屏的**连续汉字段**里有没有词库词组。
     *
     * @param committed 本次上屏的文本（null/空直接忽略）
     * @param cb        命中回调，回调参数是可直接上pill的显示文本
     *                 （如 {@code 词组「你好」 ni hao}；0 条 = 不回调）
     */
    public void check(String committed, Callback cb) {
        check(committed, null, cb);
    }

    /**
     * @param rawInput 本次上屏实际敲的键串（{@code Rime.getLastRawInput()}）。用来区分
     *                 "打的是简码还是全码"：键数 ≤ 简码长度 ⇒ 用户打的就是简码，不再提示。
     *                 null/空 = 未知，按全码处理（照常提示简码）。
     */
    public void check(String committed, String rawInput, Callback cb) {
        if (committed == null || committed.isEmpty() || cb == null) return;
        if (!isEnabled()) return;
        if (!mLoaded) {
            ensureLoaded();
            return;
        }
        String display;
        synchronized (this) {
            // 就绪判定：mmap 索引或降级内存表，二者之一可用即可
            if (mBuf == null && mWords.isEmpty()) return;
            // ★ 2026-10-20 用户反馈（打「社会主义」+「国家」不提示「社会主义国家」）：
            //   原来这里是 `boolean skip = w.containsKey(committed); ... if (skip) return;`
            //   —— 只要**本次上屏的这段本身是词**就直接返回，根本没机会查"拼起来更长的词"。
            //   「社会主义」「国家」各自都是词 ⇒ 两段都被 skip 挡住，6 字长词永远提示不出来。
            //   现在改成：先拼进缓冲、查词，**只有命中的词恰好等于本次上屏这一段**才不提示
            //   （那说明用户就是一次性打的这个词，没必要提醒）。
            mTail.append(committed);
            if (mTail.length() > TAIL_MAX) {
                mTail.delete(0, mTail.length() - TAIL_MAX);
            }
            // 组词边界：只拿**最后一段连续汉字**（标点/字母/换行前面的都不要，
            // 否则跨句子、跨输入框残留的字会拼出莫名其妙的词）。
            int end = mTail.length();
            int start = end;
            while (start > 0 && isCJK(mTail.charAt(start - 1))) start--;
            String buf = mTail.substring(start);
            if (buf.length() < 2) return;
            // ★ 2026-10-20 用户反馈（逐字打「你」「好」却不提示「你好」）：
            //   删掉 2026-10-19 加的「w.containsKey(buf) ⇒ 整段是词就不提示」硬拦截。
            //   那条规则本意是压掉「用户就是在打这个词」的噪声，但它把**逐字碰巧成词**
            //   也一起误杀了：buf 累积成"你好"恰好是词 ⇒ 直接 return，永远不提示。
            //   而"一次性上屏整词"（词组码 / 简码+选重）已由上面的 skip 拦住，无需重复拦。
            //   降噪改由「只认以刚上屏字结尾的后缀词」+「同词 60s」+「任意词最小间隔」负责。
            String[] hit = findWordLocked(buf);
            if (BuildConfig.DEBUG) {
                Log.d(TAG, "check: committed=" + committed + " buf=" + buf + " word=" + (hit == null ? null : hit[0]));
            }
            if (hit == null) return;
            String word = hit[0];
            // ★ 2026-10-20 用户要求（两条）：
            //   ① 拆成两段打的词（社会主义 + 国家）⇒ **一律提示**，哪怕它没有简码
            //      （用户可能并不知道这俩字其实是个词）；
            //   ② 一次性打完的词（全码 / 选重）⇒ 只有存在 ≤SHORT_CODE_MAX 键的简码时才提示，
            //      目的是告诉你"这词有更短的打法"；没简码就不打扰（低频词正属于这类）。
            String codeField = hit[1];
            boolean splitTyped = !word.equals(committed);
            if (!splitTyped) {
                int codeLen = codeLength(codeField);
                if (codeLen > SHORT_CODE_MAX) {
                    Log.i(TAG, "skip " + word + ": 无<=" + SHORT_CODE_MAX + "键简码（最短 " + codeLen + " 键）");
                    return;   // 没简码 ⇒ 不打扰
                }
                // ★ 2026-10-20：这次敲的键数 ≤ 简码长度 ⇒ 你打的就是简码，已经会了，别再提示。
                //   （打全码 dope 是 4 键 > 1，才会提示 d4；打 d 或 d+选重 都是 1 键 ⇒ 静默）
                if (rawInput != null && !rawInput.isEmpty() && rawInput.length() <= codeLen) {
                    Log.i(TAG, "skip " + word + ": 打的就是简码 raw=" + rawInput + " 码长=" + codeLen);
                    return;
                }
            }
            long now = System.currentTimeMillis();
            // ② 同词 60s 内不重复提示
            if (now - mLastShownAt < REPEAT_MS && word.equals(mLastShownWord)) {
                Log.i(TAG, "skip " + word + ": " + REPEAT_MS + "ms 内已提示过");
                return;
            }
            // ③ 任意两个提示之间至少隔 MIN_HINT_GAP_MS（连续打字降噪）
            if (now - mLastShownAt < MIN_HINT_GAP_MS) {
                Log.i(TAG, "skip " + word + ": 距上次提示不足 " + MIN_HINT_GAP_MS + "ms");
                return;
            }
            mLastShownWord = word;
            mLastShownAt = now;
            display = buildDisplay(word, codeField);
            Log.i(TAG, "hint: " + display + " (committed=" + committed
                    + " split=" + splitTyped + " raw=" + rawInput + ")");
        }
        cb.onWords(Collections.singletonList(display));
    }

    /**
     * 从一段连续汉字里找词库词组：**只认以 buf 末尾结尾的后缀词**，优先长词（最长 {@link #MAX_CJK} 字）。
     *
     * <p>为什么必须是后缀：{@code buf} 是滚动累积的，本次上屏的字永远在末尾。只有
     * "以刚打的字结尾"的词才是被这次输入**凑成**的词，才值得提示；否则会反复提示早就
     * 形成的旧词（例：已打"你好世界"，再打"界"时不该回头提示"你好"）。
     *
     * @return {@code [词, 编码字段]}，未命中返回 null。
     *         <p>★ 2026-10-20：返回数组而不是 String，因为命中后还要取编码 —— 走 mmap 二分时
     *         再查一次就白跑 17 次比较了，一次取出更划算。
     */
    private String[] findWordLocked(String buf) {
        int n = buf.length();
        for (int len = Math.min(MAX_CJK, n); len >= 2; len--) {
            String w = buf.substring(n - len);
            String codeField = mBuf != null ? lookupIndex(w) : mWords.get(w);
            if (codeField != null) return new String[]{w, codeField};
        }
        return null;
    }

    /** 取"最短编码"的实际长度（值格式是 编码\u0001序号，序号不算按键数）。 */
    private static int codeLength(String codeField) {
        if (codeField == null || codeField.isEmpty()) return Integer.MAX_VALUE;
        int sep = codeField.indexOf(RANK_SEP);
        return sep < 0 ? codeField.length() : sep;
    }

    /**
     * pill 显示文本：词组「大家」 d4（编码可关）。
     * <p>值格式是 {@code 编码\u0001序号}：序号 1 不显示，2~9 直接显示，
     * 10 显示 0（rime 用 0 选第 10 个候选），>10 不显示（按不出来就不误导）。
     */
    private String buildDisplay(String word, String codeField) {
        StringBuilder sb = new StringBuilder("词组「").append(word).append('」');
        if (showCode() && codeField != null && !codeField.isEmpty()) {
            int sep = codeField.indexOf(RANK_SEP);
            String code = sep < 0 ? codeField : codeField.substring(0, sep);
            String rank = sep < 0 ? "" : codeField.substring(sep + 1);
            sb.append(' ').append(code).append(rankText(rank));
        }
        return sb.toString();
    }

    private static String rankText(String rank) {
        int r = parseIntSafe(rank);
        if (r <= 1) return "";
        if (r == 10) return "0";
        if (r <= 9) return String.valueOf(r);
        return "";
    }

    private boolean showCode() {
        try {
            SharedPreferences pref = Function.getPref(mAppContext);
            return pref == null || pref.getBoolean(PREF_KEY_CODE, false);
        } catch (Throwable t) {
            return false;
        }
    }

    /** 切换输入框/方案时调用：清空打字缓冲与提示记忆。 */
    public void reset() {
        synchronized (this) {
            mTail.setLength(0);
            mLastShownWord = null;
            mLastShownAt = 0;
        }
    }
}
