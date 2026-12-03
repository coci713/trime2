package com.osfans.trime;

import android.content.Context;
import android.text.TextUtils;

import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStreamReader;
import java.io.OutputStreamWriter;
import java.text.SimpleDateFormat;
import java.util.Calendar;
import java.util.Date;
import java.util.Iterator;
import java.util.Locale;

/**
 * ★ 2026-11-01 本地定制：打字统计（复刻 Xime 的 typing-stats 插件）。
 *
 * <p>统计口径：
 * <ul>
 *   <li>累计字数 / 提交次数（粘贴不计：剪贴板点选、词库面板提交走 {@code commitTextAsPaste}）</li>
 *   <li>每日字数明细（YYYYMMDD → 字数，保留最近 400 天）</li>
 *   <li>近 7 天 / 本月合计</li>
 *   <li>称号分级（按累计字数），徽章用于面板展示</li>
 * </ul>
 *
 * <p>速度（字/分）不在这里算 —— 复用 {@link TrimeService#getSpeed()}（已有实现）。
 *
 * <p>落盘：{@code <dataDir>/typing_stats.json}，结构
 * {@code {"totalChars":n,"totalCommits":n,"daily":{"20261101":123,...}}}。
 * 与 phrase.json 同目录，方便用户备份。
 */
public class TypingStats {

    private static final String FILE_NAME = "typing_stats.json";
    /** 每日明细最多保留天数，防止文件无限膨胀。 */
    private static final int DAILY_KEEP_DAYS = 400;
    /** ★ 2026-11-02：合并写盘延迟 —— 连续上屏只写一次，避免主线程每键一次磁盘 I/O。 */
    private static final int PERSIST_DELAY_MS = 1500;
    /**
     * ★ 2026-11-21：码长统计的**算法版本**。改一次口径就 +1，读到旧版本号就把码长/首选率
     * 累加量清零重算，否则旧的低估样本会一直把新数字往下拽，永远看不到真实值。
     * <ul>
     *   <li>v1：{@code a~z 按键数 ÷ 历史累计字数} —— 分子分母起点不同，算出 0.5</li>
     *   <li>v2：{@code getLastRawInput().length()} —— 自动上屏时码串已清空，每字少一个键</li>
     *   <li>v3：自己数按键，但数在 {@code onKey()} 上 —— 普通键盘根本不走那个方法</li>
     *   <li>v4：数在 {@code onEvent()} 上，但只看 Event.getText() —— 字母键的 text 是空的
     *       （主题用 {@code key: a} 时只有 code），一个都没数到，码长直接空白</li>
     *   <li>v5：onEvent 里同时认 text 和 KEYCODE_A..Z 两条路径；提交时不再拿
     *       rawInput 是否为空当门槛（自动上屏那一刻码串已被清空，会被整批丢掉）</li>
     * </ul>
     */
    private static final int CODE_LEN_VER = 5;

    private final android.os.Handler mHandler =
            new android.os.Handler(android.os.Looper.getMainLooper());
    /**
     * ★ 2026-11-09：延迟落盘改到后台单线程。
     * 原来 mPersistTask 挂在主线程 Handler 上 —— 1.5s 后那次「合并写」是在主线程做磁盘 I/O，
     * 存储忙（后台同步/低端机）时会卡一帧。统计是纯后台数据，没必要占用主线程。
     * 注意：JSON 快照必须在**主线程**取（mDaily 是普通 JSONObject，和上屏写并发会互相踩），
     * 后台只负责把已经序列化好的字符串写进文件。
     */
    private static final java.util.concurrent.ExecutorService sPersistIo =
            java.util.concurrent.Executors.newSingleThreadExecutor(r -> {
                Thread t = new Thread(r, "typing-stats-io");
                t.setDaemon(true);
                return t;
            });
    private final Runnable mPersistTask = new Runnable() {
        @Override
        public void run() {
            String json = snapshotJson();
            if (json == null) return;
            try {
                sPersistIo.execute(() -> writeJson(json));
            } catch (java.util.concurrent.RejectedExecutionException ignored) {
            }
        }
    };

    /** 称号表：min = 达到该累计字数即得此称号（降序匹配第一个满足项）。 */
    private static final int[] TITLE_MIN = {500000, 100000, 20000, 5000, 1000, 0};
    private static final String[] TITLE_NAME = {"传奇笔仙", "一代宗师", "键上飞侠", "熟练写手", "入门学徒", "新手"};
    private static final String[] TITLE_BADGE = {"👑", "💎", "🥇", "🥈", "🥉", "🌱"};

    private static TypingStats sInstance;

    private final File mFile;
    private final JSONObject mDaily = new JSONObject();
    private int mTotalChars;
    private int mTotalCommits;

    // ═══ ★ 2026-11-21：为「设置页 · 打字统计」新页面补充的维度 ═══════════════════
    /** 24 小时时段分布（累计字数，全时段合计）。下标 = 小时。 */
    private final int[] mHourly = new int[24];
    /** 按键次数（软键盘每次 onKey 计一次，含删除键）。 */
    private int mKeystrokes;
    /** 删除键次数。 */
    private int mDeletes;
    /** 有效输入时长（毫秒）：按键间隔 ≤5s 才算「连续输入」，更长的停顿不计。 */
    private long mInputMs;
    /** 历史最快速度（字/分）。 */
    private int mBestCpm;
    /** 最近一次采样到的速度（字/分），给统计页展示用。 */
    private int mLastCpm;
    /** 上一次按键时间，用于算输入时长。 */
    private long mLastKeyAt;
    /** 「记录打字统计」开关。关掉后不再计数，已有数据保留。 */
    private boolean mEnabled = true;
    /** 粘贴上屏的字数（剪贴板点选 / 词库面板），不计入打字字数，单独统计。 */
    private int mPastedChars;
    /** 选过候选的次数 / 其中选的是第一个候选的次数 ⇒ 首选率。 */
    private int mSelectTotal;
    private int mSelectFirst;
    /** 各输入方案的字数（方案 id → 字数）。 */
    private final JSONObject mSchemaChars = new JSONObject();
    /** 当前方案 id（由 TrimeService 在 SchemaMessage 里同步进来）。 */
    private String mSchemaId = "";
    /**
     * ★ 2026-11-21：实际击键码长的两个累加量（按**汉字**口径，这是圈内标准）。
     *
     * <pre>
     *   实际码长 = Σ(编码键数 + 选字消耗) ÷ Σ(上屏汉字数)
     * </pre>
     *
     * <p>原来用「a~z 按键总数 ÷ 字数」是错的：空格/数字选字键不算进去 ⇒ 算出 0.5 这种
     * 不可能的值（一码一字也至少是 1.0）。现在编码键数直接取 {@code Rime.getLastRawInput()}
     * 的长度（这次上屏实际敲的码串），选字消耗按「+1 键」计（首选空格/数字选字），
     * 所以真实值一定 ≥ 1，五笔全码应该在 4~5 之间。
     */
    private long mCodeKeySum;
    private long mCodeCharSum;
    /**
     * ★ 2026-11-21：和 {@link #mCodeKeySum} 同起点的「键盘上屏次数」。
     *
     * <p>首选率的分母必须是这个，不能再用 {@link #mTotalCommits}（历史累计 6 万字）——
     * 否则「非首选次数」才记了几次、分母却是几万 ⇒ 永远显示 100%，和码长那个 0.5 是同一类错。
     */
    private int mKeyCommits;
    /** 选了「非第一个」候选的次数 ⇒ 首选率 = (键盘上屏次数 - 非首选次数) / 键盘上屏次数。 */
    private int mNonFirstSelects;

    private TypingStats(File file) {
        mFile = file;
        load();
    }

    public static synchronized TypingStats get(Context ctx) {
        if (sInstance == null) {
            sInstance = new TypingStats(new File(Config.getDataDir(), FILE_NAME));
        }
        return sInstance;
    }

    // ── 写入 ────────────────────────────────────────────────────────────────

    /**
     * 记一次上屏。
     *
     * @param isPaste true = 粘贴性质（剪贴板/词库面板），不计字数/次数（但仍推进基准，避免下次重复计）。
     */
    public void onCommit(CharSequence text, boolean isPaste) {
        onCommit(text, isPaste, 0, 0, true);
    }

    /**
     * ★ 2026-11-21：带上「这次上屏的编码键数」和「选字消耗」，用于算实际击键码长。
     *
     * @param codeLen    本次上屏实际敲的编码键数（语音/AI/粘贴这类没有码串的传 0 ⇒ 不计入码长）
     * @param selectCost 选字消耗：触屏上空格/数字/点候选都只是一次触摸 ⇒ 按 1 键
     */
    public void onCommit(CharSequence text, boolean isPaste, int codeLen, int selectCost) {
        onCommit(text, isPaste, codeLen, selectCost, true);
    }

    /**
     * @param firstPick 这次上屏是不是**首选**（第一个候选）：空格上屏、自动上屏、
     *                  点/按第 1 个候选都算首选；按 2~9、0 或点后面的候选算非首选。
     *                  首选率 = 首选次数 ÷ 键盘上屏次数，是「码表重码少不少」的直接体现。
     */
    public void onCommit(CharSequence text, boolean isPaste, int codeLen, int selectCost,
                         boolean firstPick) {
        if (TextUtils.isEmpty(text)) return;
        if (isPaste) return;
        if (!mEnabled) return;
        // 按 Unicode 码点计字（emoji 算 1 个，而不是 UTF-16 的 2）
        final int n = Character.codePointCount(text, 0, text.length());
        mTotalChars += n;
        mTotalCommits += 1;
        final String today = todayKey();
        try {
            mDaily.put(today, mDaily.optInt(today, 0) + n);
        } catch (Exception ignored) {
        }
        // ★ 2026-11-21：时段分布
        try {
            int hour = Calendar.getInstance().get(Calendar.HOUR_OF_DAY);
            if (hour >= 0 && hour < 24) mHourly[hour] += n;
        } catch (Exception ignored) {
        }
        // ★ 2026-11-21：各输入方案字数（「各输入方式」那一块）
        if (!TextUtils.isEmpty(mSchemaId)) {
            try {
                mSchemaChars.put(mSchemaId, mSchemaChars.optInt(mSchemaId, 0) + n);
            } catch (Exception ignored) {
            }
        }
        // ★ 2026-11-21：实际击键码长（按汉字口径）—— 编码键 + 选字键，除以汉字数
        if (codeLen > 0) {
            mCodeKeySum += (long) codeLen + Math.max(selectCost, 0);
            mCodeCharSum += n;
            mKeyCommits++;
            // 首选率只在「键盘上屏」这一批样本里算，和码长同起点
            if (!firstPick) mNonFirstSelects++;
        }
        schedulePersist();
    }

    /**
     * ★ 2026-11-21：粘贴上屏（剪贴板 / 词库面板）。
     * 不计入打字字数与速度，但单独记一份「粘贴 N 字」。
     */
    public synchronized void onPaste(CharSequence text) {
        if (TextUtils.isEmpty(text) || !mEnabled) return;
        mPastedChars += Character.codePointCount(text, 0, text.length());
        schedulePersist();
    }

    /**
     * ★ 2026-11-21：记一次候选选择（点候选栏 / 空格 / 数字键都走这里）。
     *
     * <p>⚠️ 这里**只记原始计数**，不再参与首选率 —— 首选率改成在上屏那一刻由
     * {@link #onCommit(CharSequence, boolean, int, int, boolean)} 一次性判定，
     * 因为「按下数字键」和「候选真的上屏」之间可能隔着一次无效按键，
     * 在按键侧计数会和实际上屏次数对不上。
     */
    public synchronized void onCandidateSelected(boolean isFirst) {
        if (!mEnabled) return;
        mSelectTotal++;
        if (isFirst) mSelectFirst++;
        schedulePersist();
    }

    /** 当前输入方案 id（wubi092 / pinyin_simp …），由 TrimeService 同步。 */
    public void setSchemaId(String id) {
        if (id != null && !id.isEmpty()) mSchemaId = id;
    }

    /** 当前方案 id —— 统计页要拿它去解析对应词库算「码表平均码长」。 */
    public String getSchemaId() {
        return mSchemaId;
    }

    /**
     * ★ 2026-11-21：记一次按键（软键盘每次 onKey 调一次）。
     *
     * <p>输入时长的口径：两次按键间隔 ≤{@link #IDLE_GAP_MS} 才算「连续输入」，
     * 间隔更长视为走神/切走，不计入。和 {@link TrimeService#getSpeed()} 的口径一致。
     */
    public synchronized void onKey(int keyCode, boolean isDelete) {
        if (!mEnabled) return;
        long now = System.currentTimeMillis();
        long gap = now - mLastKeyAt;
        if (mLastKeyAt > 0 && gap > 0 && gap <= IDLE_GAP_MS) {
            mInputMs += gap;
        }
        mLastKeyAt = now;
        mKeystrokes++;
        if (isDelete) mDeletes++;
        schedulePersist();
    }

    /** ★ 2026-11-21：采样一次速度（由 {@link TrimeService#updateSpeedText()} 喂进来）。 */
    public synchronized void onSpeed(int cpm) {
        if (cpm <= 0) return;
        mLastCpm = cpm;
        if (cpm > mBestCpm) mBestCpm = cpm;
    }

    /** 连续输入的判定阈值：超过这个间隔就当成「停下来了」。 */
    private static final long IDLE_GAP_MS = 5000L;

    public synchronized void reset() {
        mTotalChars = 0;
        mTotalCommits = 0;
        for (String k : collectKeys()) mDaily.remove(k);
        java.util.Arrays.fill(mHourly, 0);
        mKeystrokes = 0;
        mDeletes = 0;
        mInputMs = 0;
        mBestCpm = 0;
        mLastCpm = 0;
        mLastKeyAt = 0;
        mPastedChars = 0;
        mSelectTotal = 0;
        mSelectFirst = 0;
        mNonFirstSelects = 0;
        mCodeKeySum = 0;
        mCodeCharSum = 0;
        mKeyCommits = 0;
        for (String k : schemaKeys()) mSchemaChars.remove(k);
        flush();
    }

    /**
     * ★ 2026-11-21：只清空「码长 / 首选率」的统计样本，用于验证口径是否准确。
     *
     * <p>和 {@link #reset()} 的区别：**不动**累计字数、每日明细、时段分布、按键次数、
     * 输入时长、速度、各方案字数这些历史数据 —— 用户原话「不用清空打字总共多少，
     * 就清空码长这些数据」。清完立刻落盘，版本号保持当前（数据本身就是新口径）。
     */
    public synchronized void resetCodeLenStats() {
        mCodeKeySum = 0;
        mCodeCharSum = 0;
        mKeyCommits = 0;
        mNonFirstSelects = 0;
        mSelectTotal = 0;
        mSelectFirst = 0;
        flush();
    }

    /** 合并写盘：取消上一次待执行的写，1.5s 后再写（连续上屏只落盘一次）。 */
    private void schedulePersist() {
        mHandler.removeCallbacks(mPersistTask);
        mHandler.postDelayed(mPersistTask, PERSIST_DELAY_MS);
    }

    /** 立即落盘（取消待执行的合并写）。切输入法 / Service 销毁时调用，防丢最后几字。 */
    public void flush() {
        mHandler.removeCallbacks(mPersistTask);
        String json = snapshotJson();
        if (json == null) return;
        try {
            // submit + get：既保证之前排队的后台写先完成，也保证本次真的写进文件后才返回。
            // 正常 <10ms；异常情况下最多等 2s，超时就交给后台继续写完，不把主线程拖死。
            sPersistIo.submit(() -> writeJson(json))
                    .get(2, java.util.concurrent.TimeUnit.SECONDS);
        } catch (Exception ignored) {
        }
    }

    /** 只在实例已创建时落盘 —— 避免为了 flush 反而去创建实例、读一次文件。 */
    public static synchronized void flushIfLoaded() {
        if (sInstance != null) sInstance.flush();
    }

    // ── 读取 ────────────────────────────────────────────────────────────────

    public int getTotalChars() { return mTotalChars; }

    public int getTotalCommits() { return mTotalCommits; }

    public int getTodayChars() { return mDaily.optInt(todayKey(), 0); }

    /** 近 7 天（含今日）字数合计。 */
    public int getWeekChars() {
        Calendar c = Calendar.getInstance();
        int total = 0;
        for (int i = 0; i < 7; i++) {
            total += mDaily.optInt(keyOf(c.getTime()), 0);
            c.add(Calendar.DAY_OF_MONTH, -1);
        }
        return total;
    }

    /** 本月（自然月）字数合计。 */
    public int getMonthChars() {
        String month = new SimpleDateFormat("yyyyMM", Locale.US).format(new Date());
        int total = 0;
        for (String k : collectKeys()) {
            if (k.startsWith(month)) total += mDaily.optInt(k, 0);
        }
        return total;
    }

    // ── ★ 2026-11-21：设置页统计卡用的新维度 ────────────────────────────────

    public boolean isEnabled() { return mEnabled; }

    /** 开关「记录打字统计」。关掉只是不再累加，历史数据保留。 */
    public void setEnabled(boolean on) {
        mEnabled = on;
        if (!on) mLastKeyAt = 0;
        schedulePersist();
    }

    public int getKeystrokes() { return mKeystrokes; }

    public int getDeletes() { return mDeletes; }

    public long getInputMs() { return mInputMs; }

    /** 输入时长（分钟，向下取整）。 */
    public int getInputMinutes() { return (int) (mInputMs / 60000L); }

    public int getBestCpm() { return mBestCpm; }

    public int getLastCpm() { return mLastCpm; }

    /** 删除键占比（百分比，0~100）。没有按键记录时返回 0。 */
    public int getDeletePercent() {
        if (mKeystrokes <= 0) return 0;
        return (int) Math.round(100.0 * mDeletes / mKeystrokes);
    }

    public int getPastedChars() { return mPastedChars; }

    /**
     * 首选率（百分比）。
     *
     * <p>口径：<b>首选上屏次数 ÷ 键盘上屏次数</b>。
     * <ul>
     *   <li><b>首选</b>：空格上屏、码表唯一的自动上屏、点或按第 1 个候选</li>
     *   <li><b>非首选</b>：组合中按 2~9 / 0 选重、点候选栏第 2 个及以后的候选</li>
     * </ul>
     * 换句话说，它衡量的是「这个码表重码多不多、要不要挑」—— 五笔这类形码应该接近
     * 100%，拼音会低不少。语音/粘贴/符号这些没有码串的上屏不计入。
     *
     * <p>⚠️ 分母**不能**用 {@link #mTotalCommits}：那是历史累计（几万字），而
     * 「非首选次数」是本版才开始记的 ⇒ 一相除永远 100%，和之前码长算出 0.5 是同一类口径错位。
     * 没有键盘上屏样本时返回 -1（界面显示「—」，不编一个 0%）。
     */
    public int getFirstRatePercent() {
        if (mKeyCommits <= 0) return -1;
        int hit = mKeyCommits - mNonFirstSelects;
        if (hit < 0) hit = 0;
        if (hit > mKeyCommits) hit = mKeyCommits;
        return (int) Math.round(100.0 * hit / mKeyCommits);
    }

    /** 首选率的样本量（键盘上屏次数）—— 样本太小时界面要说明「还不够准」。 */
    public int getKeyCommits() { return mKeyCommits; }

    /** 非首选上屏次数（选了第 2 个及以后的候选）—— 界面用来解释首选率怎么来的。 */
    public int getNonFirstSelects() { return mNonFirstSelects; }

    /**
     * 实际击键码长（按汉字口径）= Σ(编码键 + 选字键) ÷ Σ 汉字数。
     *
     * <p>这是「真实打出来的」码长，含首选空格 / 数字选字，所以一定 ≥ 1。
     * 没有样本时返回 0（界面显示「—」）。
     */
    public double getAvgCodeLen() {
        if (mCodeCharSum <= 0) return 0;
        return (double) mCodeKeySum / mCodeCharSum;
    }

    /** 有没有码长样本（0 表示还没打过字）。 */
    public boolean hasCodeLenSample() { return mCodeCharSum > 0; }

    /** 码长样本量（参与统计的上屏汉字数）—— 太小的时候数字会跳，界面要标出来。 */
    public int getCodeLenSampleChars() { return (int) mCodeCharSum; }

    // ── 理论码长（码表平均码长，不带选字）────────────────────────────────────

    /** 解析结果缓存：[0]=单字平均码长 [1]=含词平均码长。key 带 mtime，词库改了自动失效。 */
    private static final java.util.HashMap<String, double[]> sDictCache = new java.util.HashMap<>();

    /**
     * ★ 2026-11-21：码表平均码长（理论值）。
     *
     * <pre>
     *   L̄ = Σ(码长 × 权重) ÷ Σ(字数 × 权重)
     * </pre>
     *
     * <p>直接读当前方案的 {@code <schema>.dict.yaml}。注意本机这份五笔词库
     * **没有权重列**（全是「词条 \t 编码」两列），所以只能做不加权的平均，
     * 并且要分两个口径看：
     * <ul>
     *   <li><b>单字</b>：只数单字条目 ⇒ 「码表里一个汉字平均几码」（简码表会把它拉到 3 左右）</li>
     *   <li><b>含词</b>：连词组一起数 ⇒ 词组摊薄后通常只有 1.5 左右，不能当作「打一个字几键」</li>
     * </ul>
     * 两者都不含选字键 —— 和 {@link #getAvgCodeLen()}（实测击键）是不同口径，界面上分开标。
     *
     * <p>⚠️ 11 万行 / 1.5MB 的 yaml 解析约 150~300ms，**必须放后台线程调**
     * （界面用 LaunchedEffect + Dispatchers.IO）。
     *
     * @return {@code double[]{单字平均码长, 含词平均码长}}，读不到返回 null
     */
    public static double[] getDictCodeLen(String schemaId) {
        if (TextUtils.isEmpty(schemaId)) return null;
        try {
            File f = new File(Config.getUserDataDir(), schemaId + ".dict.yaml");
            if (!f.exists()) return null;
            String key = f.getAbsolutePath() + ":" + f.lastModified();
            synchronized (sDictCache) {
                double[] c = sDictCache.get(key);
                if (c == null) {
                    c = parseDict(f);
                    sDictCache.clear();
                    sDictCache.put(key, c);
                }
                return c;
            }
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static double[] parseDict(File f) {
        double singleKeys = 0, singleN = 0;     // 单字：码元总数 / 条目数
        double allKeys = 0, allChars = 0;       // 含词：码元总数 / 汉字总数
        BufferedReader r = null;
        try {
            r = new BufferedReader(new InputStreamReader(new FileInputStream(f), "UTF-8"), 1 << 16);
            boolean started = false;
            String line;
            while ((line = r.readLine()) != null) {
                if (!started) {
                    if (line.startsWith("...")) started = true;
                    continue;
                }
                if (line.isEmpty() || line.charAt(0) == '#') continue;
                // 格式：词条 \t 编码 [\t 权重] —— 本机五笔词库只有前两列
                int t1 = line.indexOf('\t');
                if (t1 <= 0) continue;
                int t2 = line.indexOf('\t', t1 + 1);
                String text = line.substring(0, t1).trim();
                String code = (t2 < 0 ? line.substring(t1 + 1) : line.substring(t1 + 1, t2)).trim();
                if (text.isEmpty() || code.isEmpty()) continue;
                int cl = 0;
                for (int i = 0; i < code.length(); i++) {
                    if (code.charAt(i) != ' ') cl++;   // 拼音码里带空格，只数码元
                }
                int tl = text.codePointCount(0, text.length());
                allKeys += cl;
                allChars += tl;
                if (tl == 1) {
                    singleKeys += cl;
                    singleN += 1;
                }
            }
        } catch (Throwable ignored) {
        } finally {
            if (r != null) {
                try {
                    r.close();
                } catch (Exception ignored) {
                }
            }
        }
        if (allChars <= 0) return null;
        return new double[]{
                singleN > 0 ? singleKeys / singleN : 0,
                allKeys / allChars,
        };
    }

    /** 各输入方案字数（方案 id → 字数），返回的是拷贝。 */
    public JSONObject getSchemaChars() {
        try {
            return new JSONObject(mSchemaChars.toString());
        } catch (Exception e) {
            return new JSONObject();
        }
    }

    /** 方案 id → 界面上显示的名字。认不出来的直接显示 id。 */
    public static String schemaDisplayName(String id) {
        if (id == null) return "";
        switch (id) {
            case "wubi092": return "五笔";
            case "pinyin_simp": return "全拼";
            case "terra_pinyin": return "地球拼音";
            case "luna_pinyin": return "朙月拼音";
            case "double_pinyin_flypy": return "小鹤双拼";
            case "tiger": return "虎码";
            case "tigress": return "虎码·词";
            default: return id;
        }
    }

    /** 24 小时时段分布（拷贝，调用方随便改）。 */
    public int[] getHourly() { return mHourly.clone(); }

    /** 时段高峰的小时下标；全为 0 时返回 -1。 */
    public int getPeakHour() {
        int best = -1, bestV = 0;
        for (int i = 0; i < 24; i++) {
            if (mHourly[i] > bestV) { bestV = mHourly[i]; best = i; }
        }
        return best;
    }

    /**
     * 最近 n 天的字数，**从旧到新**排列（最后一个 = 今天）。
     * 柱状图直接按数组顺序画。
     */
    public int[] getLastDays(int n) {
        int[] out = new int[Math.max(n, 1)];
        Calendar c = Calendar.getInstance();
        c.add(Calendar.DAY_OF_MONTH, -(n - 1));
        for (int i = 0; i < n; i++) {
            out[i] = mDaily.optInt(keyOf(c.getTime()), 0);
            c.add(Calendar.DAY_OF_MONTH, 1);
        }
        return out;
    }

    /** 今年的 12 个月字数（1 月 → 12 月）。 */
    public int[] getMonthsOfYear() {
        int[] out = new int[12];
        String year = new SimpleDateFormat("yyyy", Locale.US).format(new Date());
        for (String k : collectKeys()) {
            if (k.length() != 8 || !k.startsWith(year)) continue;
            try {
                int m = Integer.parseInt(k.substring(4, 6));
                if (m >= 1 && m <= 12) out[m - 1] += mDaily.optInt(k, 0);
            } catch (Exception ignored) {
            }
        }
        return out;
    }

    /** 近 n 天里的单日最高字数（给柱状图标注用）。 */
    public int getMaxOfLastDays(int n) {
        int max = 0;
        for (int v : getLastDays(n)) if (v > max) max = v;
        return max;
    }

    /**
     * 连续天数：从今天往前数，连续有字数的天数。
     * 今天还没打字不算断签 —— 从昨天开始数（常见做法，否则一早打开就是 0）。
     */
    public int getStreakDays() {
        Calendar c = Calendar.getInstance();
        if (mDaily.optInt(keyOf(c.getTime()), 0) == 0) {
            c.add(Calendar.DAY_OF_MONTH, -1);
        }
        int n = 0;
        while (n < 4000) {
            if (mDaily.optInt(keyOf(c.getTime()), 0) <= 0) break;
            n++;
            c.add(Calendar.DAY_OF_MONTH, -1);
        }
        return n;
    }

    public String getTitle() { return TITLE_NAME[titleIndex()]; }
    public String getBadge() { return TITLE_BADGE[titleIndex()]; }

    /** 距下一级称号还差多少字；已满级返回 null。 */
    public String getNextHint() {
        for (int i = TITLE_MIN.length - 1; i >= 0; i--) {
            if (mTotalChars < TITLE_MIN[i]) {
                return "✨ 距「" + TITLE_NAME[i] + "」还差 " + (TITLE_MIN[i] - mTotalChars) + " 字";
            }
        }
        return null;
    }

    private int titleIndex() {
        for (int i = 0; i < TITLE_MIN.length; i++) {
            if (mTotalChars >= TITLE_MIN[i]) return i;
        }
        return TITLE_MIN.length - 1;
    }

    // ── 持久化 ──────────────────────────────────────────────────────────────

    private static String todayKey() {
        return new SimpleDateFormat("yyyyMMdd", Locale.US).format(new Date());
    }

    private static String keyOf(Date d) {
        return new SimpleDateFormat("yyyyMMdd", Locale.US).format(d);
    }

    private java.util.List<String> collectKeys() {
        java.util.List<String> keys = new java.util.ArrayList<>();
        Iterator<String> it = mDaily.keys();
        while (it.hasNext()) keys.add(it.next());
        return keys;
    }

    private java.util.List<String> schemaKeys() {
        java.util.List<String> keys = new java.util.ArrayList<>();
        Iterator<String> it = mSchemaChars.keys();
        while (it.hasNext()) keys.add(it.next());
        return keys;
    }

    private void prune() {
        Calendar cutoff = Calendar.getInstance();
        cutoff.add(Calendar.DAY_OF_MONTH, -DAILY_KEEP_DAYS);
        String cut = keyOf(cutoff.getTime());
        for (String k : collectKeys()) {
            if (k.compareTo(cut) < 0) mDaily.remove(k);
        }
    }

    private void load() {
        if (!mFile.exists()) return;
        try (BufferedReader r = new BufferedReader(
                new InputStreamReader(new FileInputStream(mFile), "UTF-8"))) {
            StringBuilder sb = new StringBuilder();
            String line;
            while ((line = r.readLine()) != null) sb.append(line);
            JSONObject o = new JSONObject(sb.toString());
            mTotalChars = o.optInt("totalChars", 0);
            mTotalCommits = o.optInt("totalCommits", 0);
            JSONObject d = o.optJSONObject("daily");
            if (d != null) {
                Iterator<String> it = d.keys();
                while (it.hasNext()) {
                    String k = it.next();
                    try {
                        mDaily.put(k, d.optInt(k, 0));
                    } catch (Exception ignored) {
                    }
                }
            }
            // ★ 2026-11-21：新维度。老文件没有这些字段 ⇒ 用默认值，不算异常。
            org.json.JSONArray h = o.optJSONArray("hourly");
            if (h != null) {
                for (int i = 0; i < 24 && i < h.length(); i++) mHourly[i] = h.optInt(i, 0);
            }
            mKeystrokes = o.optInt("keystrokes", 0);
            mDeletes = o.optInt("deletes", 0);
            mInputMs = o.optLong("inputMs", 0);
            mBestCpm = o.optInt("bestCpm", 0);
            mLastCpm = o.optInt("lastCpm", 0);
            mEnabled = o.optBoolean("enabled", true);
            mPastedChars = o.optInt("pastedChars", 0);
            mSelectTotal = o.optInt("selectTotal", 0);
            mSelectFirst = o.optInt("selectFirst", 0);
            // ★ 2026-11-21：实际击键码长的分子分母（老文件没有 ⇒ 0，界面显示「—」）
            mCodeKeySum = o.optLong("codeKeySum", 0);
            mCodeCharSum = o.optLong("codeCharSum", 0);
            mKeyCommits = o.optInt("keyCommits", 0);
            // 旧算法版本攒的样本偏低 ⇒ 作废重算（见 CODE_LEN_VER）
            if (o.optInt("codeLenVer", 0) != CODE_LEN_VER) {
                mCodeKeySum = 0;
                mCodeCharSum = 0;
                mKeyCommits = 0;
                mNonFirstSelects = 0;
                mSelectTotal = 0;
                mSelectFirst = 0;
                // 按键次数/删除/输入时长原来也挂在 onKey() 上（普通键盘不走），
                // 同样偏低，一起作废重算。
                mKeystrokes = 0;
                mDeletes = 0;
                mInputMs = 0;
                mLastKeyAt = 0;
            }
            mNonFirstSelects = o.optInt("nonFirstSelects", 0);
            JSONObject sc = o.optJSONObject("schemaChars");
            if (sc != null) {
                Iterator<String> sit = sc.keys();
                while (sit.hasNext()) {
                    String k = sit.next();
                    try {
                        mSchemaChars.put(k, sc.optInt(k, 0));
                    } catch (Exception ignored) {
                    }
                }
            }
        } catch (Exception ignored) {
        }
    }

    /**
     * 在主线程取一份 JSON 快照（含裁剪）。
     * mDaily / mTotalChars 都是普通字段，只在主线程读写；后台线程绝不直接碰它们，
     * 只接收这里已经序列化好的字符串 —— 避免和上屏写入并发改 JSONObject。
     */
    private synchronized String snapshotJson() {
        try {
            prune();
            JSONObject o = new JSONObject();
            o.put("totalChars", mTotalChars);
            o.put("totalCommits", mTotalCommits);
            o.put("daily", mDaily);
            // ★ 2026-11-21：新维度
            org.json.JSONArray h = new org.json.JSONArray();
            for (int i = 0; i < 24; i++) h.put(mHourly[i]);
            o.put("hourly", h);
            o.put("keystrokes", mKeystrokes);
            o.put("deletes", mDeletes);
            o.put("inputMs", mInputMs);
            o.put("bestCpm", mBestCpm);
            o.put("lastCpm", mLastCpm);
            o.put("enabled", mEnabled);
            o.put("pastedChars", mPastedChars);
            o.put("selectTotal", mSelectTotal);
            o.put("selectFirst", mSelectFirst);
            // ★ 2026-11-21：实际击键码长（分子 = 编码键+选字键，分母 = 汉字数）
            o.put("codeKeySum", mCodeKeySum);
            o.put("codeCharSum", mCodeCharSum);
            o.put("keyCommits", mKeyCommits);
            o.put("codeLenVer", CODE_LEN_VER);
            o.put("nonFirstSelects", mNonFirstSelects);
            o.put("schemaChars", mSchemaChars);
            return o.toString();
        } catch (Exception e) {
            return null;
        }
    }

    /** 纯写盘，可在任意线程执行（只碰 mFile 和传入的字符串）。 */
    private void writeJson(String json) {
        try (OutputStreamWriter w = new OutputStreamWriter(
                new FileOutputStream(mFile), "UTF-8")) {
            w.write(json);
        } catch (Exception ignored) {
        }
    }
}
