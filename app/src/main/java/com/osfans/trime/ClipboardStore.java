package com.osfans.trime;

import android.content.Context;
import android.content.SharedPreferences;
import android.database.Cursor;
import android.database.sqlite.SQLiteDatabase;
import android.os.Build;
import android.security.keystore.KeyGenParameterSpec;
import android.security.keystore.KeyProperties;
import android.util.Base64;
import android.util.Log;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileReader;
import java.nio.charset.StandardCharsets;
import java.security.Key;
import java.security.KeyStore;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

import javax.crypto.Cipher;
import javax.crypto.KeyGenerator;
import javax.crypto.SecretKey;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;

/**
 * 剪贴板数据加密存储（2026-12-01）。
 *
 * <p>替代原来的 SD 卡明文 JSON：
 * <ul>
 *   <li>数据库放 App 私有内部目录 {@code files/clipboard.db}，不再落在 SD 卡公开目录；</li>
 *   <li>每条内容用 AES-GCM 加密后才写入 BLOB；API 23+ 密钥放 Android Keystore，
 *       API 21/22 退回 SharedPreferences 里的随机密钥（只是混淆，老设备没有 Keystore）；</li>
 *   <li>一次性迁移旧 {@code clipboard.json} / {@code clipboard_images.json} /
 *       {@code clip_favorites.txt}，迁移成功后删掉明文文件。</li>
 * </ul>
 * Lua 面板接口不变（仍然走 TrimeService.getClipboard() 等），只有收藏夹改走
 * TrimeService.get/setClipboardFavorites()。
 */
public class ClipboardStore {
    public static final int KIND_TEXT = 0;
    public static final int KIND_IMAGE = 1;
    public static final int KIND_FAVORITE = 2;

    private static final String TAG = "ClipboardStore";
    private static final String ALIAS = "trime_clipboard_aes_v1";
    private static final String PREFS = "clipboard_crypto";
    private static final String PREF_FALLBACK_KEY = "fallback_key";
    private static final String PREF_MIGRATED = "migrated_v1";
    private static final String DB_NAME = "clipboard.db";
    private static final int IV_LEN = 12;

    private static volatile ClipboardStore sInstance;

    private final Context mContext;
    private final Object mLock = new Object();
    private volatile SQLiteDatabase mDb;
    /**
     * ★ 2026-12-15：密钥只取一次。旧实现每次 encrypt/decrypt 都 `KeyStore.load(null)` +
     *   `getKey()` —— 一次剪贴板保存最多 300 条 ⇒ 300 次 Keystore 往返，全在主线程。
     */
    private volatile Key mKey;
    /**
     * ★ 2026-12-15：内存缓存（kind → 条目列表）。写入先进缓存、再合并异步落盘：
     *   - 主线程不再做整库 DELETE + 逐条加密（每次复制都重写 300 条的问题）；
     *   - load() 优先读缓存，保证 save() 之后马上 load() 能读到最新值（异步落盘不产生陈旧读）。
     */
    private final java.util.Map<Integer, List<String>> mCache =
            new java.util.concurrent.ConcurrentHashMap<>();
    /** 待落盘的最新快照（按 kind 合并，只保留最后一次写入）。 */
    private final java.util.Map<Integer, List<String>> mPending = new java.util.HashMap<>();
    private boolean mWriterScheduled;
    private final java.util.concurrent.ExecutorService mIo =
            java.util.concurrent.Executors.newSingleThreadExecutor(r -> {
                Thread t = new Thread(r, "clipboard-store-io");
                t.setDaemon(true);
                return t;
            });

    private ClipboardStore(Context c) {
        mContext = c.getApplicationContext();
    }

    public static ClipboardStore get(Context c) {
        if (sInstance == null) {
            synchronized (ClipboardStore.class) {
                if (sInstance == null) sInstance = new ClipboardStore(c);
            }
        }
        return sInstance;
    }

    // ─────────────────────────── 密钥 ───────────────────────────

    private Key secretKey() throws Exception {
        Key cached = mKey;
        if (cached != null) return cached;
        synchronized (mLock) {
            if (mKey != null) return mKey;
            Key k;
            if (Build.VERSION.SDK_INT >= 23) {
                KeyStore ks = KeyStore.getInstance("AndroidKeyStore");
                ks.load(null);
                k = ks.getKey(ALIAS, null);
                if (k == null) {
                    KeyGenParameterSpec spec = new KeyGenParameterSpec.Builder(ALIAS,
                            KeyProperties.PURPOSE_ENCRYPT | KeyProperties.PURPOSE_DECRYPT)
                            .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                            .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                            .setKeySize(256)
                            .build();
                    KeyGenerator kg = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore");
                    kg.init(spec);
                    kg.generateKey();
                    k = ks.getKey(ALIAS, null);
                }
            } else {
                // API 21/22：没有 AndroidKeyStore 的 Keystore 条目支持，用本地随机密钥退化成混淆。
                SharedPreferences sp = mContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
                String b64 = sp.getString(PREF_FALLBACK_KEY, null);
                if (b64 == null) {
                    byte[] raw = new byte[32];
                    new SecureRandom().nextBytes(raw);
                    b64 = Base64.encodeToString(raw, Base64.NO_WRAP);
                    sp.edit().putString(PREF_FALLBACK_KEY, b64).apply();
                }
                k = new SecretKeySpec(Base64.decode(b64, Base64.NO_WRAP), "AES");
            }
            mKey = k;
            return k;
        }
    }

    private byte[] encrypt(String s) throws Exception {
        return encrypt(secretKey(), s);
    }

    private static byte[] encrypt(Key key, String s) throws Exception {
        Cipher c = Cipher.getInstance("AES/GCM/NoPadding");
        c.init(Cipher.ENCRYPT_MODE, key);
        byte[] iv = c.getIV();
        byte[] ct = c.doFinal(s.getBytes(StandardCharsets.UTF_8));
        byte[] out = new byte[iv.length + ct.length];
        System.arraycopy(iv, 0, out, 0, iv.length);
        System.arraycopy(ct, 0, out, iv.length, ct.length);
        return out;
    }

    private String decrypt(byte[] blob) throws Exception {
        byte[] iv = Arrays.copyOfRange(blob, 0, IV_LEN);
        byte[] ct = Arrays.copyOfRange(blob, IV_LEN, blob.length);
        Cipher c = Cipher.getInstance("AES/GCM/NoPadding");
        c.init(Cipher.DECRYPT_MODE, secretKey(), new GCMParameterSpec(128, iv));
        return new String(c.doFinal(ct), StandardCharsets.UTF_8);
    }

    // ─────────────────────────── 数据库 ───────────────────────────

    private SQLiteDatabase db() {
        SQLiteDatabase d = mDb;
        if (d != null && d.isOpen()) return d;
        synchronized (mLock) {
            if (mDb == null || !mDb.isOpen()) {
                File f = new File(mContext.getFilesDir(), DB_NAME);
                mDb = SQLiteDatabase.openOrCreateDatabase(f, null);
                mDb.execSQL("CREATE TABLE IF NOT EXISTS entries ("
                        + "kind INTEGER NOT NULL, position INTEGER NOT NULL, data BLOB NOT NULL)");
            }
            return mDb;
        }
    }

    public List<String> load(int kind) {
        List<String> cached = mCache.get(kind);
        if (cached != null) return new ArrayList<>(cached);
        List<String> out = new ArrayList<>();
        synchronized (mLock) {
            try {
                SQLiteDatabase db = db();
                Cursor cur = db.query("entries", new String[]{"data"}, "kind=?",
                        new String[]{String.valueOf(kind)}, null, null, "position ASC");
                try {
                    while (cur.moveToNext()) {
                        try {
                            out.add(decrypt(cur.getBlob(0)));
                        } catch (Exception e) {
                            Log.w(TAG, "decrypt failed kind=" + kind, e);
                        }
                    }
                } finally {
                    cur.close();
                }
            } catch (Exception e) {
                Log.e(TAG, "load kind=" + kind, e);
            }
            mCache.put(kind, new ArrayList<>(out));
        }
        return out;
    }

    /**
     * ★ 2026-12-15：先更新内存缓存，再把快照交给后台线程合并落盘。
     *   同一 kind 的连续保存只保留最后一次快照（合并写），主线程零磁盘/加密开销。
     */
    public void save(int kind, List<String> items) {
        List<String> snapshot = new ArrayList<>(items);
        mCache.put(kind, snapshot);
        synchronized (mPending) {
            mPending.put(kind, snapshot);
            if (mWriterScheduled) return;
            mWriterScheduled = true;
        }
        try {
            mIo.execute(this::drainWrites);
        } catch (java.util.concurrent.RejectedExecutionException e) {
            // 线程池已关闭（极端退出路径）：退化为同步写，保证数据不丢。
            synchronized (mPending) {
                mWriterScheduled = false;
                mPending.remove(kind);
            }
            writeToDb(kind, snapshot);
        }
    }

    private void drainWrites() {
        while (true) {
            java.util.Map<Integer, List<String>> batch;
            synchronized (mPending) {
                if (mPending.isEmpty()) {
                    mWriterScheduled = false;
                    return;
                }
                batch = new java.util.HashMap<>(mPending);
                mPending.clear();
            }
            for (java.util.Map.Entry<Integer, List<String>> e : batch.entrySet()) {
                writeToDb(e.getKey(), e.getValue());
            }
        }
    }

    /** 把内存里尚未落盘的快照同步写完（Service 销毁前调用，防丢最后几条）。 */
    public void flushSync() {
        java.util.Map<Integer, List<String>> batch;
        synchronized (mPending) {
            if (mPending.isEmpty()) return;
            batch = new java.util.HashMap<>(mPending);
            mPending.clear();
        }
        for (java.util.Map.Entry<Integer, List<String>> e : batch.entrySet()) {
            writeToDb(e.getKey(), e.getValue());
        }
    }

    private void writeToDb(int kind, List<String> items) {
        synchronized (mLock) {
            try {
                SQLiteDatabase db = db();
                Key key = secretKey();
                db.beginTransaction();
                try {
                    db.delete("entries", "kind=?", new String[]{String.valueOf(kind)});
                    for (int i = 0; i < items.size(); i++) {
                        android.content.ContentValues cv = new android.content.ContentValues();
                        cv.put("kind", kind);
                        cv.put("position", i);
                        cv.put("data", encrypt(key, items.get(i)));
                        db.insert("entries", null, cv);
                    }
                    db.setTransactionSuccessful();
                } finally {
                    db.endTransaction();
                }
            } catch (Exception e) {
                Log.e(TAG, "save kind=" + kind, e);
            }
        }
    }

    // ─────────────────────────── 一次性迁移 ───────────────────────────

    /** 把旧的 SD 卡明文文件迁进加密库；只在首次调用时做。 */
    public void migrateFromPlainFiles(File dataDir) {
        SharedPreferences sp = mContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
        if (sp.getBoolean(PREF_MIGRATED, false)) return;

        File text = new File(dataDir, "clipboard.json");
        File images = new File(dataDir, "clipboard_images.json");
        File favorites = new File(dataDir, "clip_favorites.txt");

        boolean ok = true;
        if (text.exists()) {
            List<String> old = JsonUtil.load(text);
            if (!old.isEmpty()) save(KIND_TEXT, old);
            if (!old.isEmpty() && !text.delete()) {
                Log.w(TAG, "迁移后删不掉明文 " + text);
                ok = false;
            }
        }
        if (images.exists()) {
            List<String> old = JsonUtil.load(images);
            if (!old.isEmpty()) save(KIND_IMAGE, old);
            if (!old.isEmpty() && !images.delete()) {
                Log.w(TAG, "迁移后删不掉明文 " + images);
                ok = false;
            }
        }
        if (favorites.exists()) {
            List<String> lines = new ArrayList<>();
            try {
                BufferedReader r = new BufferedReader(new FileReader(favorites));
                String line;
                while ((line = r.readLine()) != null) {
                    if (!line.isEmpty()) lines.add(line);
                }
                r.close();
            } catch (Exception e) {
                Log.w(TAG, "读收藏失败", e);
            }
            if (!lines.isEmpty()) save(KIND_FAVORITE, lines);
            if (!lines.isEmpty() && !favorites.delete()) {
                Log.w(TAG, "迁移后删不掉明文 " + favorites);
                ok = false;
            }
        }
        if (ok) {
            sp.edit().putBoolean(PREF_MIGRATED, true).apply();
            Log.i(TAG, "明文剪贴板数据已迁移进加密数据库并删除原文件");
        }
    }
}
