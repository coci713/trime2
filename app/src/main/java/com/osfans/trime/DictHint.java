package com.osfans.trime;

import android.content.Context;
import android.content.SharedPreferences;
import android.util.Log;

import com.osfans.trime.core.DataManager;
import com.osfans.trime.core.Rime;
import com.osfans.trime.util.Function;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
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
 *   <li>**运行时读**（用户选的）：签名 = 候选文件的 路径+mtime+size 列表，变了才重解；
 *       解析结果序列化到 app 私有目录 {@code dict_hint_cache.bin}，启动时秒加载，
 *       平时改词库文件即时感应。方案组/当前方案变化也会触发重收集。</li>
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

    private static final int CACHE_MAGIC = 0x44493034; // "DI04"（★ MAX_CJK 6→9，旧缓存必须作废）

    /**
     * 词库内部值的分隔符：{@code 编码 + '\u0001' + 序号}。
     * <p>为什么要存序号：同一个词常有多条编码（全码 + 各级简码），用户要的是
     * **最短能打出它的那条**；如果那条简码在候选里不是第一个，还要带上选重键
     * （例：「大家」全码 dope、简码 d 排第 4 ⇒ 提示 {@code d4}）。
     */
    private static final char RANK_SEP = '\u0001';

    private static volatile DictHint sInstance;

    private final Context mAppContext;
    private final File mCacheFile;
    /**
     * 词 → 输入编码（词库里每行本来就带编码，顺手存下，提示时直接给出）。
     * volatile + 整表替换：重载时后台线程解析出一张新表再原子换上，
     * 主线程 check() 永远读到一张完整的表，不会读到「清空一半」的中间态。
     */
    private volatile Map<String, String> mWords = Collections.emptyMap();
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
        mCacheFile = new File(appContext.getFilesDir(), "dict_hint_cache.bin");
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
        Log.i(TAG, "load start (v4 shortest-code)");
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
            if (!sig.equals(mSignature)) {
                // 后台解析出一张全新的表，再原子换上——主线程不会读到半张表。
                Map<String, String> fresh = new HashMap<>(1 << 17);
                boolean ok = false;
                try {
                    ok = loadCache(sig, fresh);
                } catch (Throwable ignored) {
                }
                if (!ok) {
                    parseFiles(files, fresh);
                }
                mWords = fresh;
                if (!ok) {
                    try {
                        saveCache(sig, fresh);
                    } catch (Throwable ignored) {
                    }
                }
                mSignature = sig;
            }
            mLoaded = true;
            Log.i(TAG, "dict loaded: files=" + files.size() + " words=" + mWords.size()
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

    // ---------------------------------------------------------------- 缓存

    private boolean loadCache(String sig, Map<String, String> target) {
        if (!mCacheFile.isFile()) return false;
        try (DataInputStream in = new DataInputStream(
                new BufferedInputStream(new FileInputStream(mCacheFile), 1 << 16))) {
            if (in.readInt() != CACHE_MAGIC) return false;
            int sigLen = in.readInt();
            if (sigLen <= 0 || sigLen > 1 << 22) return false;
            byte[] sb = new byte[sigLen];
            in.readFully(sb);
            if (!sig.equals(new String(sb, "UTF-8"))) return false;
            int count = in.readInt();
            if (count < 0 || count > MAX_WORDS) return false;
            for (int i = 0; i < count; i++) {
                int wLen = in.readUnsignedShort();
                byte[] w = new byte[wLen];
                in.readFully(w);
                int cLen = in.readUnsignedShort();
                byte[] c = new byte[cLen];
                in.readFully(c);
                target.put(new String(w, "UTF-8"), new String(c, "UTF-8"));
                if (target.size() >= MAX_WORDS) break;
            }
            return true;
        } catch (Throwable t) {
            return false;
        }
    }

    private void saveCache(String sig, Map<String, String> map) throws Exception {
        File tmp = new File(mCacheFile.getAbsolutePath() + ".tmp");
        try (DataOutputStream out = new DataOutputStream(
                new BufferedOutputStream(new FileOutputStream(tmp), 1 << 16))) {
            byte[] sb = sig.getBytes("UTF-8");
            out.writeInt(CACHE_MAGIC);
            out.writeInt(sb.length);
            out.write(sb);
            out.writeInt(map.size());
            int written = 0;
            for (Map.Entry<String, String> e : map.entrySet()) {
                if (written >= MAX_WORDS) break;
                byte[] b = e.getKey().getBytes("UTF-8");
                byte[] c = e.getValue() == null ? new byte[0] : e.getValue().getBytes("UTF-8");
                if (b.length > 0xFFFF || c.length > 0xFFFF) continue;
                out.writeShort(b.length);
                out.write(b);
                out.writeShort(c.length);
                out.write(c);
                written++;
            }
            out.flush();
        }
        if (mCacheFile.isFile() && !mCacheFile.delete()) {
            // 删不掉就算了：覆盖写也一样
        }
        if (!tmp.renameTo(mCacheFile)) {
            // rename 失败时退化为直接覆盖
            try (DataInputStream in = new DataInputStream(
                    new BufferedInputStream(new FileInputStream(tmp), 1 << 16))) {
                // noop: 实在不行就丢弃缓存，下次重解
            }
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
            Map<String, String> w = mWords; // volatile 快照：重载是整表原子替换，不会读到半张表
            if (w.isEmpty()) return;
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
            String word = findWordLocked(w, buf);
            if (BuildConfig.DEBUG) {
                Log.d(TAG, "check: committed=" + committed + " buf=" + buf + " word=" + word);
            }
            if (word == null) return;
            // ★ 2026-10-20 用户要求（两条）：
            //   ① 拆成两段打的词（社会主义 + 国家）⇒ **一律提示**，哪怕它没有简码
            //      （用户可能并不知道这俩字其实是个词）；
            //   ② 一次性打完的词（全码 / 选重）⇒ 只有存在 ≤SHORT_CODE_MAX 键的简码时才提示，
            //      目的是告诉你"这词有更短的打法"；没简码就不打扰（低频词正属于这类）。
            String codeField = w.get(word);
            boolean splitTyped = !word.equals(committed);
            if (!splitTyped) {
                int codeLen = codeLength(codeField);
                if (codeLen > SHORT_CODE_MAX) return;   // 没简码 ⇒ 不打扰
                // ★ 2026-10-20：这次敲的键数 ≤ 简码长度 ⇒ 你打的就是简码，已经会了，别再提示。
                //   （打全码 dope 是 4 键 > 1，才会提示 d4；打 d 或 d+选重 都是 1 键 ⇒ 静默）
                if (rawInput != null && !rawInput.isEmpty() && rawInput.length() <= codeLen) return;
            }
            long now = System.currentTimeMillis();
            // ② 同词 60s 内不重复提示
            if (now - mLastShownAt < REPEAT_MS && word.equals(mLastShownWord)) return;
            // ③ 任意两个提示之间至少隔 MIN_HINT_GAP_MS（连续打字降噪）
            if (now - mLastShownAt < MIN_HINT_GAP_MS) return;
            mLastShownWord = word;
            mLastShownAt = now;
            display = buildDisplay(word, codeField);
        }
        cb.onWords(Collections.singletonList(display));
    }

    /**
     * 从一段连续汉字里找词库词组：**只认以 buf 末尾结尾的后缀词**，优先长词（最长 6 字）。
     *
     * <p>为什么必须是后缀：{@code buf} 是滚动累积的，本次上屏的字永远在末尾。只有
     * "以刚打的字结尾"的词才是被这次输入**凑成**的词，才值得提示；否则会反复提示早就
     * 形成的旧词（例：已打"你好世界"，再打"界"时不该回头提示"你好"）。
     */
    private String findWordLocked(Map<String, String> words, String buf) {
        int n = buf.length();
        for (int len = Math.min(MAX_CJK, n); len >= 2; len--) {
            String w = buf.substring(n - len);
            if (words.containsKey(w)) return w;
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
