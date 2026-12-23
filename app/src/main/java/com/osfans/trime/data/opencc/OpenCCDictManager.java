// SPDX-FileCopyrightText: 2015 - 2024 Rime community
//
// SPDX-License-Identifier: GPL-3.0-or-later

package com.osfans.trime.data.opencc;

import android.util.Log;

import com.androlua.LuaApplication;
import com.osfans.trime.core.DataManager;
import com.osfans.trime.data.opencc.dict.Dictionary;
import com.osfans.trime.data.opencc.dict.OpenCCDictionary;
import com.osfans.trime.data.opencc.dict.TextDictionary;


import java.io.BufferedReader;
import java.io.BufferedWriter;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.io.OutputStreamWriter;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

public final class OpenCCDictManager {

    private static final String TAG = "OpenCCDictManager";

    public static final boolean MODE_BIN_TO_TXT = true;  // OCD(2) to TXT
    public static final boolean MODE_TXT_TO_BIN = false; // TXT to OCD2

    private static final File sharedDir;

    static {
        System.loadLibrary("rime_jni");
        sharedDir = new File(DataManager.getSharedDataDir(), "opencc");
        if (!sharedDir.exists()) {
            sharedDir.mkdirs();
        }
    }

    // 私有构造函数，防止实例化
    private OpenCCDictManager() {}

    private static File getUserDir() {
        File userDir = new File(DataManager.getUserDataDir(), "opencc");
        if (!userDir.exists()) {
            userDir.mkdirs();
        }
        return userDir;
    }

    public static List<Dictionary> sharedDictionaries() {
        File[] files = sharedDir.listFiles();
        if (files == null) {
            return Collections.emptyList();
        }
        List<Dictionary> dictionaries = new ArrayList<>();
        for (File file : files) {
            Dictionary dict = Dictionary.newDictionary(file);
            if (dict != null) {
                dictionaries.add(dict);
            }
        }
        return dictionaries;
    }

    public static List<Dictionary> userDictionaries() {
        File[] files = getUserDir().listFiles();
        if (files == null) {
            return Collections.emptyList();
        }
        List<Dictionary> dictionaries = new ArrayList<>();
        for (File file : files) {
            Dictionary dict = Dictionary.newDictionary(file);
            if (dict != null) {
                dictionaries.add(dict);
            }
        }
        return dictionaries;
    }

    public static List<Dictionary> getAllDictionaries() {
        List<Dictionary> all = new ArrayList<>(sharedDictionaries());
        all.addAll(userDictionaries());
        return all;
    }

    public static OpenCCDictionary importFromFile(File file) {
        Dictionary raw = Dictionary.newDictionary(file);
        if (raw == null) {
            throw new IllegalArgumentException(file.getPath() + " is not a opencc/text dictionary");
        }

        // 获取不带后缀的文件名
        String nameWithoutExtension = file.getName();
        int dotIndex = nameWithoutExtension.lastIndexOf('.');
        if (dotIndex > 0) {
            nameWithoutExtension = nameWithoutExtension.substring(0, dotIndex);
        }

        // convert to opencc format in dictionaries dir
        // preserve original file name
        File destFile = new File(getUserDir(), nameWithoutExtension + "." + Dictionary.Type.OCD2.getExt());
        OpenCCDictionary newDict = raw.toOpenCCDictionary(destFile);
        //Timber.d("Converted %s to %s", raw, newDict);
        return newDict;
    }

    /**
     * Convert internal text dict to opencc format
     */
    public static void buildOpenCCDict() {
        for (Dictionary d : getAllDictionaries()) {
            if (d instanceof TextDictionary) {
                long startTime = System.currentTimeMillis();
                try {
                    OpenCCDictionary r = ((TextDictionary) d).toOpenCCDictionary();
                    long duration = System.currentTimeMillis() - startTime;
                    //Timber.d("Took %d ms to convert to %s", duration, r);
                } catch (Exception e) {
                    //Timber.e(e, "Failed to convert %s", d);
                }
            }
        }
    }

    /** Group dictionaries are published with build/. Bundled shared dictionaries are replaced atomically. */
    public static List<String> buildForDeployment(File privateUserDir) throws IOException {
        File[] shared = sharedDir.listFiles((dir, name) -> name.endsWith(".txt"));
        if (shared != null) for (File source : shared) {
            TextDictionary text = new TextDictionary(source);
            File target = new File(sharedDir, text.getName() + ".ocd2");
            if (target.length() > 0 && target.lastModified() >= source.lastModified()) continue;
            File temp = File.createTempFile(".deploy-", ".ocd2", sharedDir);
            try {
                convertTextDictionary(text, temp);
                if (!temp.renameTo(target)) throw new IOException("无法发布共享词典：" + target);
            } catch (Exception | LinkageError e) {
                // One malformed dictionary must not abort the whole deployment.
                Log.w(TAG, "Skipping shared OpenCC dictionary " + source.getName(), e);
            } finally { temp.delete(); }
        }
        List<String> generated = new ArrayList<>();
        File[] sources = new File(privateUserDir, "opencc").listFiles((dir, name) -> name.endsWith(".txt"));
        if (sources != null) for (File source : sources) {
            TextDictionary text = new TextDictionary(source);
            File target = new File(source.getParentFile(), text.getName() + ".ocd2");
            // Workspace copies keep mtimes: reuse an up-to-date ocd2 instead of rebuilding every deploy.
            if (target.length() > 0 && target.lastModified() >= source.lastModified()) {
                generated.add(target.getName());
                continue;
            }
            File temp = File.createTempFile(".deploy-", ".ocd2", source.getParentFile());
            try {
                convertTextDictionary(text, temp);
                if (!temp.renameTo(target)) throw new IOException("无法生成词典：" + target);
                generated.add(target.getName());
            } catch (Exception | LinkageError e) {
                // Old buildOpenCCDict() silently skipped broken user dictionaries; keep that
                // tolerance so a single bad file cannot block config/dictionary deployment.
                Log.w(TAG, "Skipping OpenCC dictionary " + source.getName(), e);
            } finally { temp.delete(); }
        }
        return generated;
    }

    /**
     * Convert a text dictionary to ocd2. OpenCC rejects empty keys and duplicated keys
     * (hand-edited files often contain blank "\t" lines or repeated entries). On failure,
     * retry with a sanitized copy that drops invalid lines and keeps the first entry per key.
     */
    private static void convertTextDictionary(TextDictionary text, File target) throws IOException {
        String directError;
        try {
            text.toOpenCCDictionary(target);
            return;
        } catch (Exception | LinkageError first) {
            directError = String.valueOf(first.getMessage());
        }
        File cleaned = File.createTempFile(".clean-", ".txt", target.getParentFile());
        try {
            if (!cleanDictionary(text.getFile(), cleaned))
                throw new IOException("OpenCC 词典转换失败：" + text.getFile().getName() + "：" + directError);
            new TextDictionary(cleaned).toOpenCCDictionary(target);
            Log.w(TAG, "Rebuilt " + text.getFile().getName()
                    + " after dropping empty/duplicated keys: " + directError);
        } catch (Exception | LinkageError second) {
            throw new IOException("OpenCC 词典转换失败：" + text.getFile().getName()
                    + "：" + directError, second);
        } finally { cleaned.delete(); }
    }

    /** Copy valid "key\tvalue" lines, dropping empty keys and later duplicates. Returns whether anything was dropped. */
    private static boolean cleanDictionary(File src, File dst) throws IOException {
        boolean dropped = false;
        Set<String> keys = new HashSet<>();
        try (BufferedReader in = new BufferedReader(new InputStreamReader(new FileInputStream(src), StandardCharsets.UTF_8));
             BufferedWriter out = new BufferedWriter(new OutputStreamWriter(new FileOutputStream(dst), StandardCharsets.UTF_8))) {
            String line;
            while ((line = in.readLine()) != null) {
                int tab = line.indexOf('\t');
                String key = (tab < 0 ? line : line.substring(0, tab)).trim();
                if (key.isEmpty() || tab < 0 || !keys.add(key)) {
                    dropped = true;
                    continue;
                }
                out.write(line);
                out.write('\n');
            }
        }
        return dropped;
    }

    public static OpenCCDictionary importFromInputStream(InputStream stream, String name) throws IOException {
        File tempFile = new File(LuaApplication.getInstance().getCacheDir(), name);

        // 使用 Java 的 try-with-resources 自动关闭流
        try (OutputStream os = new FileOutputStream(tempFile)) {
            byte[] buffer = new byte[8192];
            int bytesRead;
            while ((bytesRead = stream.read(buffer)) != -1) {
                os.write(buffer, 0, bytesRead);
            }
        }

        try {
            return importFromFile(tempFile);
        } finally {
            tempFile.delete();
        }
    }

    public static String convertLine(String input, String configFileName) {
        if (configFileName == null || configFileName.isEmpty()) {
            return input;
        }

        File userFile = new File(getUserDir(), configFileName);
        if (userFile.exists()) {
            return openCCLineConv(input, userFile.getPath());
        }

        File sharedFile = new File(sharedDir, configFileName);
        if (sharedFile.exists()) {
            return openCCLineConv(input, sharedFile.getPath());
        }

        //Timber.w("Specified config %s doesn't exist, returning raw input ...", configFileName);
        return input;
    }

    public static native void openCCDictConv(String src, String dest, boolean mode);

    public static native String openCCLineConv(String input, String configFileName);
}
