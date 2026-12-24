/*
 * SPDX-FileCopyrightText: 2026 nirenr
 * SPDX-License-Identifier: GPL-3.0-or-later
 */
package com.osfans.trime

import android.content.Context
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.util.Log
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream

/**
 * ★ 2026-12-24：整机备份 / 恢复（重装或换机后一键还原）。
 *
 * <p>备份内容（zip，放在 Download/），按类别可选：</p>
 * <ul>
 *   <li>{@link #CAT_CONFIG} 配置：应用设置（SharedPreferences）+ 输入方案配置（*.schema.yaml /
 *       *.custom.yaml 等 yaml/json）+ 打字统计/历史（typing_stats.json、history.json）。</li>
 *   <li>{@link #CAT_DICT} 词库：用户词典（*.userdb）、词库文件（*.dict.yaml / *.dictc.yaml / *.txt）、
 *       OpenCC 文本词典与配置（schemas/&lt;组&gt;/opencc/ 下的源文件）。</li>
 *   <li>{@link #CAT_THEME} 主题：themes/ 下的样式、图片、字体等（主题内 scripts/ 归脚本类）。</li>
 *   <li>{@link #CAT_SCRIPT} 脚本：主题内 scripts/、全局 scripts/、tools/。</li>
 * </ul>
 *
 * <p>不备份：{@code build/} 编译产物、{@code .trime-deploy/} 工作区、{@code logs/} 日志、
 * {@code *.ocd}/{@code *.ocd2} OpenCC 二进制词典、{@code *.corrupt.bak} 损坏词库备份——
 * 这些都能由部署重新生成，省掉一大半体积。</p>
 *
 * <p>恢复采用「按文件覆盖合并」：只覆盖备份里实际包含的文件，备份里没有的内容（例如只备份了配置，
 * 当前已有的主题/词库）保持不变；若恢复了配置或词库，会清掉 build/ 让下次部署重新编译。</p>
 */
object BackupManager {
    private const val TAG = "TrimeBackup"

    const val MANIFEST = "backup.json"
    const val PREFS = "prefs.json"
    private const val FORMAT = "trime2-backup"
    private const val FORMAT_VERSION = 1

    /** 手动备份文件名前缀。 */
    const val PREFIX = "中文2备份_"

    /** 恢复前自动备份（防误操作）文件名前缀。 */
    const val AUTO_PREFIX = "中文2_恢复前自动备份_"

    const val CAT_CONFIG = "config"
    const val CAT_DICT = "dict"
    const val CAT_THEME = "theme"
    const val CAT_SCRIPT = "script"

    val ALL_CATEGORIES = listOf(CAT_CONFIG, CAT_DICT, CAT_THEME, CAT_SCRIPT)

    /** 不打包的目录名（任意层级）。 */
    private val SKIP_DIRS = setOf("build", ".trime-deploy", "logs", "trash")

    /** 不打包的文件后缀（可再生成或无用）。 */
    private val SKIP_SUFFIX = listOf(
        ".ocd", ".ocd2", ".ocd.tmp", ".ocd2.tmp", ".corrupt.bak", ".tmp", ".part",
    )

    data class BackupInfo(
        val file: File,
        val size: Long,
        val time: Long,
        /** 备份包含的类别；旧格式备份没有记录时为空列表，按「全部」处理。 */
        val categories: List<String>,
    )

    data class BackupResult(val file: File, val bytes: Long, val files: Int, val categories: List<String>)

    data class RestoreResult(
        val prefsCount: Int,
        val files: Int,
        val categories: List<String>,
        /** 是否恢复了配置或词库（决定要不要清 build 重新编译）。 */
        val needsCompile: Boolean,
    )

    fun categoryLabel(cat: String): String = when (cat) {
        CAT_CONFIG -> "配置"
        CAT_DICT -> "词库"
        CAT_THEME -> "主题"
        CAT_SCRIPT -> "脚本"
        else -> cat
    }

    fun categoriesText(categories: Collection<String>): String {
        if (categories.isEmpty() || ALL_CATEGORIES.all { it in categories }) return "全部内容"
        return ALL_CATEGORIES.filter { it in categories }.joinToString("、") { categoryLabel(it) }
    }

    fun backupDir(): File {
        val dir = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS)
        if (!dir.exists()) dir.mkdirs()
        return dir
    }

    fun listBackups(): List<BackupInfo> {
        val files = backupDir().listFiles { f ->
            f.isFile && f.name.endsWith(".zip") &&
                (f.name.startsWith(PREFIX) || f.name.startsWith(AUTO_PREFIX))
        } ?: return emptyList()
        return files.sortedByDescending { it.lastModified() }.map {
            BackupInfo(it, it.length(), it.lastModified(), readCategories(it))
        }
    }

    private fun readCategories(file: File): List<String> {
        return try {
            ZipFile(file).use { zip ->
                val entry = zip.getEntry(MANIFEST) ?: return emptyList()
                val text = zip.getInputStream(entry).use { it.readBytes().toString(Charsets.UTF_8) }
                val arr = JSONObject(text).optJSONArray("categories") ?: return emptyList()
                val out = ArrayList<String>()
                for (i in 0 until arr.length()) {
                    val c = arr.optString(i)
                    if (c in ALL_CATEGORIES) out.add(c)
                }
                out
            }
        } catch (e: Throwable) {
            Log.w(TAG, "readCategories failed: ${file.name}", e)
            emptyList()
        }
    }

    fun newBackupFile(prefix: String = PREFIX): File {
        val stamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
        val dir = backupDir()
        var f = File(dir, prefix + stamp + ".zip")
        var i = 1
        while (f.exists()) {
            f = File(dir, "${prefix}${stamp}_${i++}.zip")
        }
        return f
    }

    // ── SharedPreferences 读写 ─────────────────────────────────────────────

    private fun prefsDirs(context: Context): List<Pair<File, Boolean>> {
        val out = ArrayList<Pair<File, Boolean>>()
        val ce = File(context.dataDir, "shared_prefs")
        if (ce.isDirectory) out.add(ce to false)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
            val deCtx = context.createDeviceProtectedStorageContext()
            val de = File(deCtx.dataDir, "shared_prefs")
            if (de.isDirectory && de.absolutePath != ce.absolutePath) out.add(de to true)
        }
        return out
    }

    private fun readPrefs(context: Context): JSONArray {
        val arr = JSONArray()
        for ((dir, de) in prefsDirs(context)) {
            val files = dir.listFiles { f -> f.isFile && f.name.endsWith(".xml") } ?: continue
            for (f in files) {
                val name = f.name.removeSuffix(".xml")
                val ctx = if (de) context.createDeviceProtectedStorageContext() else context
                val sp = try {
                    ctx.getSharedPreferences(name, Context.MODE_PRIVATE)
                } catch (e: Throwable) {
                    Log.w(TAG, "skip prefs $name", e)
                    continue
                }
                val entries = JSONObject()
                for ((k, v) in sp.all) {
                    if (v == null) continue
                    val o = JSONObject()
                    when (v) {
                        is Boolean -> { o.put("t", "b"); o.put("v", v) }
                        is Int -> { o.put("t", "i"); o.put("v", v) }
                        is Long -> { o.put("t", "l"); o.put("v", v) }
                        is Float -> { o.put("t", "f"); o.put("v", v.toDouble()) }
                        is String -> { o.put("t", "s"); o.put("v", v) }
                        is Set<*> -> {
                            o.put("t", "set")
                            val a = JSONArray()
                            for (s in v) if (s is String) a.put(s)
                            o.put("v", a)
                        }
                        else -> continue
                    }
                    entries.put(k, o)
                }
                val item = JSONObject()
                item.put("name", name)
                item.put("de", de)
                item.put("entries", entries)
                arr.put(item)
            }
        }
        return arr
    }

    private fun writePrefs(context: Context, arr: JSONArray): Int {
        var count = 0
        for (i in 0 until arr.length()) {
            val item = arr.optJSONObject(i) ?: continue
            val name = item.optString("name")
            if (name.isEmpty()) continue
            val de = item.optBoolean("de", false)
            val ctx = if (de && Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                context.createDeviceProtectedStorageContext()
            } else {
                context
            }
            val sp = ctx.getSharedPreferences(name, Context.MODE_PRIVATE)
            val ed = sp.edit().clear()
            val entries = item.optJSONObject("entries") ?: JSONObject()
            val keys = entries.keys()
            while (keys.hasNext()) {
                val k = keys.next()
                val o = entries.optJSONObject(k) ?: continue
                when (o.optString("t")) {
                    "b" -> ed.putBoolean(k, o.optBoolean("v"))
                    "i" -> ed.putInt(k, o.optInt("v"))
                    "l" -> ed.putLong(k, o.optLong("v"))
                    "f" -> ed.putFloat(k, o.optDouble("v", 0.0).toFloat())
                    "s" -> ed.putString(k, o.optString("v"))
                    "set" -> {
                        val a = o.optJSONArray("v") ?: JSONArray()
                        val set = HashSet<String>()
                        for (j in 0 until a.length()) set.add(a.optString(j))
                        ed.putStringSet(k, set)
                    }
                }
            }
            if (ed.commit()) count++
        }
        return count
    }

    // ── 分类与遍历 ─────────────────────────────────────────────────────────

    /**
     * 判断 rime 目录下某个相对路径属于哪一类。
     *
     * <p>规则：</p>
     * <ul>
     *   <li>themes/ 下含 scripts/ 路径段的 → 脚本；其余 themes/ → 主题；</li>
     *   <li>scripts/、tools/ → 脚本；</li>
     *   <li>schemas/ 下 opencc/、*.userdb、*.dict.yaml、*.dictc.yaml、*.txt → 词库；</li>
     *   <li>其余（方案 yaml/json、统计 json 等）→ 配置。</li>
     * </ul>
     */
    fun categoryOf(rel: String): String {
        val p = rel.replace('\\', '/')
        if (p.startsWith("themes/")) {
            val parts = p.split('/')
            if (parts.size >= 4 && parts[2] == "scripts") return CAT_SCRIPT
            return CAT_THEME
        }
        if (p.startsWith("scripts/") || p.startsWith("tools/")) return CAT_SCRIPT
        if (p.startsWith("schemas/")) {
            if (p.contains("/opencc/")) return CAT_DICT
            val parts = p.split('/')
            if (parts.any { it.endsWith(".userdb") }) return CAT_DICT
            val name = parts.lastOrNull() ?: ""
            if (name.endsWith(".dict.yaml") || name.endsWith(".dictc.yaml") || name.endsWith(".txt")) {
                return CAT_DICT
            }
            return CAT_CONFIG
        }
        return CAT_CONFIG
    }

    private fun collectFiles(root: File, categories: Set<String>): List<Pair<File, String>> {
        val out = ArrayList<Pair<File, String>>()
        fun walk(dir: File, rel: String) {
            val children = dir.listFiles() ?: return
            for (f in children) {
                val name = f.name
                val r = if (rel.isEmpty()) name else "$rel/$name"
                if (f.isDirectory) {
                    if (name in SKIP_DIRS) continue
                    walk(f, r)
                } else if (f.isFile) {
                    if (SKIP_SUFFIX.any { name.endsWith(it) }) continue
                    if (categoryOf(r) !in categories) continue
                    out.add(f to r)
                }
            }
        }
        if (root.isDirectory) walk(root, "")
        return out
    }

    // ── 备份 ───────────────────────────────────────────────────────────────

    /**
     * 创建备份 zip。耗时操作，请在 IO 线程调用。
     *
     * @param categories 要备份的类别（{@link #ALL_CATEGORIES} 的子集）
     * @param onProgress (百分比 0..100, 当前阶段/文件名)，从 IO 线程回调。
     */
    fun createBackup(
        context: Context,
        target: File,
        categories: Set<String>,
        onProgress: (Int, String) -> Unit,
    ): BackupResult {
        val cats = ALL_CATEGORIES.filter { it in categories }
        if (cats.isEmpty()) throw IOException("请至少选择一项要备份的内容")
        val rimeDir = File(Config.getDataDir())
        val files = collectFiles(rimeDir, cats.toSet())
        val includePrefs = CAT_CONFIG in cats
        val prefs = if (includePrefs) readPrefs(context) else null
        val manifest = JSONObject().apply {
            put("format", FORMAT)
            put("version", FORMAT_VERSION)
            put("createdAt", System.currentTimeMillis())
            put("appVersion", BuildConfig.VERSION_NAME)
            put("group", Config.getGroup())
            put("theme", Config.getTheme())
            put("categories", JSONArray(cats))
        }
        val total = files.sumOf { it.first.length() }.coerceAtLeast(1L)
        var done = 0L
        var lastReport = 0L
        val tmp = File(target.parentFile, target.name + ".part")
        target.parentFile?.mkdirs()
        try {
            ZipOutputStream(BufferedOutputStream(FileOutputStream(tmp), 64 * 1024)).use { zos ->
                zos.putNextEntry(ZipEntry(MANIFEST))
                zos.write(manifest.toString().toByteArray(Charsets.UTF_8))
                zos.closeEntry()
                if (prefs != null) {
                    zos.putNextEntry(ZipEntry(PREFS))
                    zos.write(prefs.toString().toByteArray(Charsets.UTF_8))
                    zos.closeEntry()
                }
                for ((file, rel) in files) {
                    zos.putNextEntry(ZipEntry("rime/$rel"))
                    FileInputStream(file).use { ins ->
                        val buf = ByteArray(64 * 1024)
                        while (true) {
                            val n = ins.read(buf)
                            if (n <= 0) break
                            zos.write(buf, 0, n)
                            done += n
                            val now = System.currentTimeMillis()
                            if (now - lastReport > 150) {
                                lastReport = now
                                onProgress(((done * 100) / total).toInt().coerceIn(0, 99), file.name)
                            }
                        }
                    }
                    zos.closeEntry()
                }
                onProgress(99, "正在写入备份文件…")
            }
            if (target.exists()) target.delete()
            if (!tmp.renameTo(target)) {
                tmp.copyTo(target, overwrite = true)
                tmp.delete()
            }
        } catch (e: Throwable) {
            tmp.delete()
            throw IOException("备份失败：${e.message ?: e.toString()}", e)
        }
        onProgress(100, "完成")
        return BackupResult(target, target.length(), files.size, cats)
    }

    // ── 恢复 ───────────────────────────────────────────────────────────────

    private fun isSafeRelative(rel: String): Boolean {
        if (rel.isEmpty() || rel.startsWith("/") || rel.contains("..") || rel.contains("\\")) return false
        return true
    }

    private fun deleteRecursively(f: File) {
        try {
            if (f.isDirectory) {
                f.listFiles()?.forEach { deleteRecursively(it) }
            }
            f.delete()
        } catch (_: Throwable) {
        }
    }

    /** 把 src 目录树合并进 dst：dst 里同名文件被覆盖，dst 里其它文件保留。同文件系统下走 rename，很快。 */
    private fun mergeInto(src: File, dst: File) {
        if (src.isDirectory) {
            if (dst.exists() && !dst.isDirectory) dst.delete()
            if (!dst.exists()) dst.mkdirs()
            src.listFiles()?.forEach { mergeInto(it, File(dst, it.name)) }
            src.delete()
        } else {
            dst.parentFile?.mkdirs()
            if (dst.exists()) dst.delete()
            if (!src.renameTo(dst)) {
                src.copyTo(dst, overwrite = true)
                src.delete()
            }
        }
    }

    /** 删掉各方案组的编译产物与部署工作区，迫使下次部署重新编译。 */
    private fun invalidateCompiled(rimeDir: File) {
        val schemas = File(rimeDir, "schemas")
        schemas.listFiles()?.forEach { group ->
            if (group.isDirectory) {
                deleteRecursively(File(group, "build"))
                deleteRecursively(File(group, ".trime-deploy"))
            }
        }
    }

    /**
     * 从 zip 恢复。耗时操作，请在 IO 线程调用。
     *
     * <p>只负责文件与偏好设置；写完之后请在主线程调用
     * {@link TrimeService#applyRestoredData()} 让正在运行的输入法重新加载主题并重新部署。</p>
     *
     * @param onProgress (百分比 0..100 表示确定进度，-1 表示不确定进度；消息)，从 IO 线程回调。
     */
    fun restore(context: Context, uri: Uri, onProgress: (Int, String) -> Unit): RestoreResult {
        val rimeDir = File(Config.getDataDir())
        val docDir = rimeDir.parentFile ?: throw IOException("无法定位数据目录")
        val tmpRoot = File(docDir, ".trime2_restore_tmp")
        deleteRecursively(tmpRoot)
        if (!tmpRoot.mkdirs()) throw IOException("无法创建临时目录：${tmpRoot.absolutePath}")
        try {
            onProgress(-1, "正在读取备份文件…")
            val input: InputStream = when (uri.scheme) {
                "file" -> FileInputStream(File(uri.path!!))
                else -> context.contentResolver.openInputStream(uri)
                    ?: throw IOException("无法读取所选文件")
            }
            var fileCount = 0
            input.use { raw ->
                ZipInputStream(BufferedInputStream(raw, 64 * 1024)).use { zis ->
                    while (true) {
                        val entry = zis.nextEntry ?: break
                        val name = entry.name.replace('\\', '/')
                        if (entry.isDirectory) continue
                        if (name == MANIFEST || name == PREFS) {
                            FileOutputStream(File(tmpRoot, name)).use { zis.copyTo(it, 64 * 1024) }
                        } else if (name.startsWith("rime/")) {
                            val rel = name.removePrefix("rime/")
                            if (!isSafeRelative(rel)) continue
                            val f = File(tmpRoot, "rime/$rel")
                            f.parentFile?.mkdirs()
                            FileOutputStream(f).use { zis.copyTo(it, 64 * 1024) }
                            fileCount++
                            if (fileCount % 10 == 0) {
                                onProgress(-1, "正在解压 ${f.name}…")
                            }
                        }
                    }
                }
            }

            val manifestFile = File(tmpRoot, MANIFEST)
            if (!manifestFile.isFile) throw IOException("不是有效的中文2备份文件（缺少 $MANIFEST）")
            val manifest = try {
                JSONObject(manifestFile.readText())
            } catch (e: Throwable) {
                throw IOException("备份文件描述损坏，无法读取")
            }
            if (manifest.optString("format") != FORMAT) throw IOException("不是有效的中文2备份文件")
            if (manifest.optInt("version", 0) > FORMAT_VERSION) {
                throw IOException("备份文件来自更新版本的中文2，请先升级应用再导入")
            }
            val cats = ArrayList<String>()
            manifest.optJSONArray("categories")?.let { arr ->
                for (i in 0 until arr.length()) {
                    val c = arr.optString(i)
                    if (c in ALL_CATEGORIES) cats.add(c)
                }
            }
            // 旧格式备份没有 categories 字段：视为全部类别
            val categories = if (cats.isEmpty()) ALL_CATEGORIES.toList() else cats
            val prefsFile = File(tmpRoot, PREFS)
            val prefs = if (prefsFile.isFile) {
                try {
                    JSONArray(prefsFile.readText())
                } catch (e: Throwable) {
                    throw IOException("备份里的设置数据损坏，无法读取")
                }
            } else {
                null
            }
            val newRime = File(tmpRoot, "rime")
            val hasRime = newRime.isDirectory && (newRime.listFiles()?.isNotEmpty() == true)
            if (!hasRime && prefs == null) throw IOException("备份里没有可恢复的内容")

            var prefsCount = 0
            if (prefs != null) {
                onProgress(-1, "正在写入设置…")
                prefsCount = writePrefs(context, prefs)
            }
            if (hasRime) {
                onProgress(-1, "正在写入数据…")
                mergeInto(newRime, rimeDir)
            }
            val needsCompile = CAT_CONFIG in categories || CAT_DICT in categories
            if (hasRime && needsCompile) {
                onProgress(-1, "正在清理旧编译缓存…")
                invalidateCompiled(rimeDir)
            }
            deleteRecursively(tmpRoot)
            return RestoreResult(prefsCount, fileCount, categories, needsCompile)
        } catch (e: IOException) {
            deleteRecursively(tmpRoot)
            throw e
        } catch (e: Throwable) {
            deleteRecursively(tmpRoot)
            throw IOException("恢复失败：${e.message ?: e.toString()}", e)
        }
    }
}
