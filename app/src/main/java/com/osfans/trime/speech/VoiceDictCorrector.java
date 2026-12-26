package com.osfans.trime.speech;

import android.content.Context;
import android.text.TextUtils;

import com.osfans.trime.util.Function;
import com.osfans.trime.util.SpeechLog;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileInputStream;
import java.io.InputStreamReader;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * 语音识别结果的本地词典校正（上屏前）。
 *
 * <p>词库：assets/voice_stock_dict.txt（当前 A 股全量名称 + 逐字全拼），
 * 汉字多音表：assets/voice_pinyin.txt。另可叠加用户词库：
 * <ul>
 *   <li>{@code /sdcard/Documents/rime/voice_words.txt}：精确别名，格式
 *       {@code 标准词 = 误识词1, 误识词2}，或空格分隔；</li>
 *   <li>{@code /sdcard/Documents/rime/voice_stock_dict.txt}：追加/覆盖股票词条，
 *       格式 {@code 名称<TAB>拼 音} 或 {@code 名称 拼音}。</li>
 * </ul>
 *
 * <p>匹配规则（保守优先，避免误伤）：
 * <ol>
 *   <li>用户精确别名命中 → 直接替换；</li>
 *   <li>与股票名<strong>逐字同音</strong>且原文不同的连续汉字片段 → 替换为标准股票名；
 *       本来就正确的名称不动；长名优先；同一片段只替换一次。</li>
 * </ol>
 */
public final class VoiceDictCorrector {
    private static final String TAG = "VoiceDict";
    private static final String ASSET_STOCK = "voice_stock_dict.txt";
    private static final String ASSET_PINYIN = "voice_pinyin.txt";
    private static final String USER_WORDS = "voice_words.txt";
    private static final String USER_STOCK = "voice_stock_dict.txt";
    private static final String PREF_ENABLED = "voice_stock_correct";
    private static final int MAX_NAME_LEN = 8;

    private static final class Entry {
        final String name;
        final String[] py;
        Entry(String name, String[] py) {
            this.name = name;
            this.py = py;
        }
    }

    private static final class Hit {
        final int start, end;
        final String replacement;
        Hit(int start, int end, String replacement) {
            this.start = start;
            this.end = end;
            this.replacement = replacement;
        }
    }

    private final Context mContext;
    private final HashMap<Character, String[]> mPinyin = new HashMap<>();
    /** 首字拼音 -> 候选词条（已按名称长度降序）。 */
    private final HashMap<String, List<Entry>> mIndex = new HashMap<>();
    /** 首字近似拼音（归一后）-> 候选词条，供前后鼻音/平翘舌容错用。 */
    private final HashMap<String, List<Entry>> mIndexNorm = new HashMap<>();
    private final Set<String> mNames = new HashSet<>();
    private final HashMap<String, String> mAliases = new HashMap<>();
    private boolean mLoaded = false;

    public VoiceDictCorrector(Context context) {
        mContext = context.getApplicationContext();
    }

    private boolean enabled() {
        try {
            return Function.getPref(mContext).getBoolean(PREF_ENABLED, true);
        } catch (Throwable t) {
            return true;
        }
    }

    private static String userPath(String name) {
        return new File(com.osfans.trime.core.DataManager.getUserDataDir(), name).getAbsolutePath();
    }

    public synchronized void reload() {
        mPinyin.clear();
        mIndex.clear();
        mIndexNorm.clear();
        mNames.clear();
        mAliases.clear();
        try {
            loadAssetLines(ASSET_PINYIN, (cols) -> {
                if (cols.length < 2 || cols[0].isEmpty()) return;
                mPinyin.put(cols[0].charAt(0), cols[1].split("\\|"));
            });
            loadAssetLines(ASSET_STOCK, this::addStockLine);
            loadUserLines(USER_STOCK, this::addStockLine);
            loadUserLines(USER_WORDS, this::addAliasLine);
            mLoaded = true;
            SpeechLog.i(TAG + " loaded " + mNames.size() + " stock names, "
                    + mPinyin.size() + " chars, " + mAliases.size() + " aliases");
        } catch (Throwable t) {
            SpeechLog.i(TAG + " load failed: " + t);
            mLoaded = false;
        }
    }

    private interface LineHandler { void handle(String[] cols); }

    private void loadAssetLines(String asset, LineHandler h) throws Exception {
        try (BufferedReader r = new BufferedReader(
                new InputStreamReader(mContext.getAssets().open(asset), "UTF-8"))) {
            String line;
            while ((line = r.readLine()) != null) {
                line = line.trim();
                if (line.isEmpty() || line.startsWith("#")) continue;
                h.handle(line.split("\t"));
            }
        }
    }

    private void loadUserLines(String fileName, LineHandler h) {
        File f = new File(userPath(fileName));
        if (!f.isFile()) return;
        try (BufferedReader r = new BufferedReader(new InputStreamReader(new FileInputStream(f), "UTF-8"))) {
            String line;
            while ((line = r.readLine()) != null) {
                line = line.trim();
                if (line.isEmpty() || line.startsWith("#")) continue;
                try { h.handle(line.split("\t")); } catch (Throwable ignored) { }
            }
        } catch (Throwable t) {
            SpeechLog.i(TAG + " read " + fileName + " failed: " + t);
        }
    }

    private void addStockLine(String[] cols) {
        if (cols.length < 2) return;
        String name = cols[0].trim();
        String[] py = cols[1].trim().toLowerCase(Locale.ROOT).split("\\s+");
        if (name.isEmpty() || py.length != name.length()) return;
        // 用户目录同名条目覆盖内置条目（minSdk 21，不用 removeIf）
        if (!mNames.add(name)) {
            for (HashMap<String, List<Entry>> idx : new HashMap[]{mIndex, mIndexNorm}) {
                for (List<Entry> list : idx.values()) {
                    for (java.util.Iterator<Entry> it = list.iterator(); it.hasNext(); ) {
                        if (it.next().name.equals(name)) it.remove();
                    }
                }
            }
        }
        Entry e = new Entry(name, py);
        insertSorted(mIndex, py[0], e);
        insertSorted(mIndexNorm, normalize(py[0]), e);
    }

    private static void insertSorted(HashMap<String, List<Entry>> idx, String key, Entry e) {
        List<Entry> list = idx.get(key);
        if (list == null) {
            list = new ArrayList<>();
            idx.put(key, list);
        }
        // 长名优先，避免「平安」先于「平安银行」命中
        int pos = 0;
        while (pos < list.size() && list.get(pos).name.length() >= e.name.length()) pos++;
        list.add(pos, e);
    }

    private void addAliasLine(String[] cols) {
        String raw = cols[0].trim();
        int eq = raw.indexOf('=');
        String std, others;
        if (eq >= 0) {
            std = raw.substring(0, eq).trim();
            others = raw.substring(eq + 1).trim();
        } else {
            String[] sp = raw.split("\\s+");
            if (sp.length < 2) return;
            std = sp[0];
            StringBuilder sb = new StringBuilder();
            for (int i = 1; i < sp.length; i++) {
                if (i > 1) sb.append(' ');
                sb.append(sp[i]);
            }
            others = sb.toString();
        }
        if (std.isEmpty() || others.isEmpty()) return;
        for (String a : others.split("[,，\\s]+")) {
            if (!a.isEmpty() && !a.equals(std)) mAliases.put(a, std);
        }
    }

    /** 把汉字结果转为每字拼音候选；非汉字为 null。 */
    private String[][] pinyinOf(String text) {
        int n = text.length();
        String[][] out = new String[n][];
        for (int i = 0; i < n; i++) {
            char c = text.charAt(i);
            if (c >= 0x4e00 && c <= 0x9fff) {
                String[] p = mPinyin.get(c);
                if (p != null) out[i] = p;
            }
        }
        return out;
    }

    /** 拼音近似归一：平翘舌、前后鼻音视为等价（征 zheng ~ 真 zhen）。 */
    private static String normalize(String p) {
        if (p.startsWith("zh")) p = "z" + p.substring(2);
        else if (p.startsWith("ch")) p = "c" + p.substring(2);
        else if (p.startsWith("sh")) p = "s" + p.substring(2);
        if (p.endsWith("eng")) p = p.substring(0, p.length() - 3) + "en";
        else if (p.endsWith("ing")) p = p.substring(0, p.length() - 3) + "in";
        else if (p.endsWith("ang")) p = p.substring(0, p.length() - 3) + "an";
        return p;
    }

    private static boolean isHan(char c) {
        return c >= 0x4e00 && c <= 0x9fff;
    }

    /** 标记文本中本来就正确的股票名（最长优先），这些区间不参与替换。 */
    private boolean[] protectMask(String out) {
        int n = out.length();
        boolean[] mask = new boolean[n];
        int i = 0;
        while (i < n) {
            int bestLen = 0;
            for (int len = Math.min(MAX_NAME_LEN, n - i); len >= 2; len--) {
                if (!mNames.contains(out.substring(i, i + len))) continue;
                // 两字短名只有独立出现才算「已正确」，否则允许被更长的名称整体校正
                // （如「上海易录」里的「易录」不应挡住整体纠成「上海艾录」）
                if (len == 2 && ((i > 0 && isHan(out.charAt(i - 1)))
                        || (i + 2 < n && isHan(out.charAt(i + 2))))) continue;
                bestLen = len;
                break;
            }
            if (bestLen > 0) {
                for (int k = i; k < i + bestLen; k++) mask[k] = true;
                i += bestLen;
            } else {
                i++;
            }
        }
        return mask;
    }

    /** 原文某字与目标字读音是否相容；目标字多音（如「艾」ai/yi）也纳入。 */
    private boolean charMatches(char srcChar, String[] srcPys, char tgtChar, String tgtPy, boolean fuzzy) {
        if (srcPys == null) return false;
        String[] tp = mPinyin.get(tgtChar);
        if (tp == null) tp = new String[]{tgtPy};
        for (String s : srcPys) {
            String ns = fuzzy ? normalize(s) : s;
            for (String t : tp) {
                if (s.equals(t)) return true;
                if (fuzzy && ns.equals(normalize(t))) return true;
            }
        }
        return false;
    }

    private Hit findBest(String out, String[][] py, boolean[] protect, int i, boolean fuzzy) {
        int n = out.length();
        Hit best = null;
        Set<String> seenFirst = new HashSet<>();
        for (String first : py[i]) {
            String key = fuzzy ? normalize(first) : first;
            if (!seenFirst.add(key)) continue;
            List<Entry> candidates = (fuzzy ? mIndexNorm : mIndex).get(key);
            if (candidates == null) continue;
            for (Entry e : candidates) {
                int len = e.name.length();
                if (i + len > n) continue;
                if (best != null && len <= best.end - best.start) break;
                // 两字短名（如「复华」「易录」「海利」）误伤率高，不做自动同音替换；
                // 确需纠正请在用户词库 voice_words.txt 里写显式别名
                if (len == 2) continue;
                // 近似匹配只用于 3 字以上
                if (fuzzy && len < 3) continue;
                boolean overlap = false;
                for (int k = i; k < i + len; k++) {
                    if (protect[k]) { overlap = true; break; }
                }
                if (overlap) continue;
                String window = out.substring(i, i + len);
                if (window.equals(e.name) || mNames.contains(window)) continue;
                boolean ok = true;
                for (int k = 0; k < len; k++) {
                    if (!charMatches(out.charAt(i + k), py[i + k], e.name.charAt(k), e.py[k], fuzzy)) {
                        ok = false;
                        break;
                    }
                }
                if (ok) best = new Hit(i, i + len, e.name);
            }
        }
        return best;
    }

    private static boolean isSep(char c) {
        return c == '、' || c == '，' || c == ',' || c == ' ' || c == '　';
    }

    /** 合并被顿号/逗号/空格拆开的股票名：「福华、尚纬」→「福华尚纬」。 */
    private String mergeSplitNames(String out) {
        int n = out.length();
        StringBuilder sb = new StringBuilder(n);
        int i = 0;
        while (i < n) {
            char c = out.charAt(i);
            if (isHan(c)) {
                int[] pos = new int[MAX_NAME_LEN];
                int cnt = 0;
                int p = i;
                boolean sepBetween = false;
                String bestName = null;
                int bestEnd = -1;
                while (p < n && cnt < MAX_NAME_LEN) {
                    char ch = out.charAt(p);
                    if (isHan(ch)) {
                        pos[cnt++] = p;
                        if (cnt >= 3) {
                            StringBuilder cand = new StringBuilder(cnt);
                            for (int k = 0; k < cnt; k++) cand.append(out.charAt(pos[k]));
                            String s = cand.toString();
                            if (sepBetween && mNames.contains(s)) {
                                bestName = s;
                                bestEnd = p + 1;
                            }
                        }
                        p++;
                    } else if (isSep(ch) && cnt > 0 && p + 1 < n && isHan(out.charAt(p + 1))) {
                        sepBetween = true;
                        p++;
                    } else {
                        break;
                    }
                }
                if (bestName != null) {
                    SpeechLog.i(TAG + " merge split: " + out.substring(i, bestEnd) + " -> " + bestName);
                    sb.append(bestName);
                    i = bestEnd;
                    continue;
                }
            }
            sb.append(c);
            i++;
        }
        return sb.toString();
    }

    /** 校正豆包返回的识别文本；未命中或无改动时原样返回。 */
    public String correct(String text) {
        if (TextUtils.isEmpty(text) || !enabled()) return text;
        if (!mLoaded) reload();
        if (!mLoaded || mIndex.isEmpty()) return text;

        String out = text;
        if (!mAliases.isEmpty()) {
            for (java.util.Map.Entry<String, String> e : mAliases.entrySet()) {
                if (out.contains(e.getKey())) {
                    SpeechLog.i(TAG + " alias: " + e.getKey() + " -> " + e.getValue());
                    out = out.replace(e.getKey(), e.getValue());
                }
            }
        }
        out = mergeSplitNames(out);

        String[][] py = pinyinOf(out);
        int n = out.length();
        boolean[] protect = protectMask(out);
        List<Hit> hits = new ArrayList<>();
        for (int i = 0; i < n; ) {
            if (py[i] == null || protect[i]) { i++; continue; }
            Hit best = findBest(out, py, protect, i, false);
            if (best == null) best = findBest(out, py, protect, i, true);
            if (best != null) {
                hits.add(best);
                i = best.end;
            } else {
                i++;
            }
        }
        if (hits.isEmpty()) return out;
        StringBuilder sb = new StringBuilder(out.length() + 8);
        int prev = 0;
        for (Hit h : hits) {
            sb.append(out, prev, h.start).append(h.replacement);
            SpeechLog.i(TAG + " homophone: " + out.substring(h.start, h.end)
                    + " -> " + h.replacement);
            prev = h.end;
        }
        sb.append(out, prev, n);
        return sb.toString();
    }
}
