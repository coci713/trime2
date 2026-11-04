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

    private final android.os.Handler mHandler =
            new android.os.Handler(android.os.Looper.getMainLooper());
    private final Runnable mPersistTask = new Runnable() {
        @Override
        public void run() {
            persistNow();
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
        if (TextUtils.isEmpty(text)) return;
        if (isPaste) return;
        // 按 Unicode 码点计字（emoji 算 1 个，而不是 UTF-16 的 2）
        final int n = Character.codePointCount(text, 0, text.length());
        mTotalChars += n;
        mTotalCommits += 1;
        final String today = todayKey();
        try {
            mDaily.put(today, mDaily.optInt(today, 0) + n);
        } catch (Exception ignored) {
        }
        schedulePersist();
    }

    public synchronized void reset() {
        mTotalChars = 0;
        mTotalCommits = 0;
        for (String k : collectKeys()) mDaily.remove(k);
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
        persistNow();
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
        } catch (Exception ignored) {
        }
    }

    private synchronized void persistNow() {
        prune();
        try (OutputStreamWriter w = new OutputStreamWriter(
                new FileOutputStream(mFile), "UTF-8")) {
            JSONObject o = new JSONObject();
            o.put("totalChars", mTotalChars);
            o.put("totalCommits", mTotalCommits);
            o.put("daily", mDaily);
            w.write(o.toString());
        } catch (Exception ignored) {
        }
    }
}
