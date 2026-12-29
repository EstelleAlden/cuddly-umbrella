package com.estelle.apkexplorer.core

import java.io.File
import java.security.MessageDigest

/**
 * 直接自動保存：反編譯結果一產出就落檔，不等使用者按儲存。
 *
 * 三層：
 * - [DecompileCache]：增量快取。鍵 = 輸入指紋 + 類別 + 選項 + 引擎，
 *   命中就不重新反編譯；有容量上限與 LRU 淘汰。
 * - [ProjectAutoSaver]：專案目錄自動保存。類別原始碼依套件路徑寫入
 *   `src/`（原子寫入：暫存檔 + rename，中途崩潰不留半截檔）、
 *   `manifest.tsv` 索引增量更新、專案狀態（開啟的 APK/類別等）
 *   防抖自動保存 + .bak 備份。
 * - [DecompileService]：門面。decompileClass = 查快取 → 反編譯 →
 *   存快取 → 自動存檔；decompileAll 逐類別即時保存，可取消/進度，
 *   已保存且指紋未變的類別直接跳過（增量）。
 */

object Hashing {
    fun sha256(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes)
            .joinToString("") { "%02x".format(it) }

    fun sha256(text: String): String = sha256(text.toByteArray(Charsets.UTF_8))

    /** 檔案指紋：大小 + 內容 SHA-256（串流，不整檔進記憶體）。 */
    fun fileFingerprint(file: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        file.inputStream().buffered().use { input ->
            val buf = ByteArray(64 * 1024)
            while (true) {
                val n = input.read(buf)
                if (n < 0) break
                digest.update(buf, 0, n)
            }
        }
        val hex = digest.digest().joinToString("") { "%02x".format(it) }
        return "${file.length()}:$hex"
    }
}

/** 原子寫入：先寫同目錄暫存檔再 rename，崩潰不留半截檔。 */
internal fun writeAtomically(target: File, bytes: ByteArray) {
    target.parentFile?.mkdirs()
    val tmp = File(target.parentFile, target.name + ".tmp-" + System.nanoTime())
    try {
        tmp.writeBytes(bytes)
        if (!tmp.renameTo(target)) {
            // 跨檔案系統 rename 失敗時退回複製+刪除。
            tmp.copyTo(target, overwrite = true)
            tmp.delete()
        }
    } finally {
        if (tmp.exists()) tmp.delete()
    }
}

/**
 * 增量快取：一筆一檔（`<鍵雜湊>.java` 原始碼 + `<鍵雜湊>.meta` 中繼資料）。
 * maxEntries 超過時依最後存取時間淘汰最舊。
 */
class DecompileCache(
    private val dir: File,
    private val maxEntries: Int = 2000,
) {
    init {
        dir.mkdirs()
    }

    fun key(
        inputFingerprint: String,
        descriptor: String,
        options: DecompileOptions,
        engineName: String,
    ): String = Hashing.sha256(
        "$inputFingerprint|$descriptor|${options.fingerprint()}|$engineName",
    )

    fun get(key: String): DecompiledClass? {
        val sourceFile = File(dir, "$key.java")
        val metaFile = File(dir, "$key.meta")
        if (!sourceFile.isFile || !metaFile.isFile) return null
        val meta = try {
            metaFile.readLines(Charsets.UTF_8)
                .mapNotNull {
                    val i = it.indexOf('=')
                    if (i < 0) null else it.substring(0, i) to unescape(it.substring(i + 1))
                }.toMap()
        } catch (_: Exception) {
            return null
        }
        val descriptor = meta["descriptor"] ?: return null
        // 更新存取時間供 LRU 淘汰。
        sourceFile.setLastModified(System.currentTimeMillis())
        return DecompiledClass(
            descriptor = descriptor,
            dottedName = meta["dottedName"] ?: ClassNames.toDotted(descriptor),
            source = sourceFile.readText(Charsets.UTF_8),
            engineName = meta["engine"] ?: "unknown",
            fromCache = true,
            warnings = meta["warnings"]?.split('\n')?.filter { it.isNotEmpty() }
                ?: emptyList(),
        )
    }

    fun put(key: String, result: DecompiledClass) {
        writeAtomically(File(dir, "$key.java"), result.source.toByteArray(Charsets.UTF_8))
        val meta = buildString {
            append("descriptor=").append(escape(result.descriptor)).append('\n')
            append("dottedName=").append(escape(result.dottedName)).append('\n')
            append("engine=").append(escape(result.engineName)).append('\n')
            append("warnings=")
                .append(escape(result.warnings.joinToString("\n"))).append('\n')
            append("savedAt=").append(System.currentTimeMillis()).append('\n')
        }
        writeAtomically(File(dir, "$key.meta"), meta.toByteArray(Charsets.UTF_8))
        evictIfNeeded()
    }

    fun clear() {
        dir.listFiles()?.forEach { it.delete() }
    }

    fun entryCount(): Int =
        dir.listFiles { f -> f.name.endsWith(".java") }?.size ?: 0

    private fun evictIfNeeded() {
        val sources = dir.listFiles { f -> f.name.endsWith(".java") }
            ?.sortedBy { it.lastModified() } ?: return
        var excess = sources.size - maxEntries
        for (file in sources) {
            if (excess <= 0) break
            val base = file.name.removeSuffix(".java")
            file.delete()
            File(dir, "$base.meta").delete()
            excess--
        }
    }

    private fun escape(s: String): String = s
        .replace("\\", "\\\\").replace("\n", "\\n").replace("\r", "\\r")

    private fun unescape(s: String): String {
        val sb = StringBuilder()
        var i = 0
        while (i < s.length) {
            if (s[i] == '\\' && i + 1 < s.length) {
                when (s[i + 1]) {
                    'n' -> sb.append('\n')
                    'r' -> sb.append('\r')
                    '\\' -> sb.append('\\')
                    else -> sb.append(s[i + 1])
                }
                i += 2
            } else {
                sb.append(s[i]); i++
            }
        }
        return sb.toString()
    }
}

/** manifest.tsv 一列：已自動保存的類別索引。 */
data class SavedClassEntry(
    val descriptor: String,
    val relativePath: String,
    val sourceSha256: String,
    val inputFingerprint: String,
    val engineName: String,
    val savedAtMillis: Long,
)

/**
 * 專案自動保存器。目錄結構：
 * ```
 * <projectDir>/
 *   src/<套件路徑>/<Class>.java   反編譯原始碼（逐類別即時落檔）
 *   manifest.tsv                  已保存索引（增量判斷依據）
 *   project.state                 專案狀態（防抖自動保存）
 *   project.state.bak             上一份狀態備份
 * ```
 */
class ProjectAutoSaver(
    val projectDir: File,
    private val clock: () -> Long = System::currentTimeMillis,
) {
    private val srcDir = File(projectDir, "src")
    private val manifestFile = File(projectDir, "manifest.tsv")
    private val stateFile = File(projectDir, "project.state")
    private val stateBackup = File(projectDir, "project.state.bak")

    private val manifest = linkedMapOf<String, SavedClassEntry>()
    private var pendingState: Map<String, String>? = null
    private var lastStateSaveAt: Long = 0

    init {
        projectDir.mkdirs()
        loadManifest()
    }

    /** 類別原始碼在專案內的相對路徑（依套件分目錄，內部類別保留 $）。 */
    fun relativePathFor(dottedName: String): String {
        val pkg = dottedName.substringBeforeLast('.', "")
        val simple = dottedName.substringAfterLast('.')
            .replace(Regex("[^A-Za-z0-9_$]"), "_")
        val dirPart = if (pkg.isEmpty()) "" else pkg.replace('.', '/') + "/"
        return "src/$dirPart$simple.java"
    }

    /**
     * 直接自動保存單一類別：內容與既有檔案相同就不重寫（增量），
     * 回傳是否真的寫入。寫入後同步更新 manifest 索引。
     */
    fun saveClass(result: DecompiledClass, inputFingerprint: String): Boolean {
        val relative = relativePathFor(result.dottedName)
        val target = File(projectDir, relative)
        val sha = Hashing.sha256(result.source)
        val existing = manifest[result.descriptor]
        val unchanged = existing != null &&
            existing.sourceSha256 == sha &&
            existing.inputFingerprint == inputFingerprint &&
            target.isFile
        if (!unchanged) {
            writeAtomically(target, result.source.toByteArray(Charsets.UTF_8))
        }
        manifest[result.descriptor] = SavedClassEntry(
            descriptor = result.descriptor,
            relativePath = relative,
            sourceSha256 = sha,
            inputFingerprint = inputFingerprint,
            engineName = result.engineName,
            savedAtMillis = clock(),
        )
        saveManifest()
        return !unchanged
    }

    /** 此類別是否已保存且輸入指紋未變（可跳過反編譯）。 */
    fun isUpToDate(descriptor: String, inputFingerprint: String): Boolean {
        val entry = manifest[descriptor] ?: return false
        return entry.inputFingerprint == inputFingerprint &&
            File(projectDir, entry.relativePath).isFile
    }

    fun savedEntry(descriptor: String): SavedClassEntry? = manifest[descriptor]
    fun savedCount(): Int = manifest.size
    fun savedEntries(): List<SavedClassEntry> = manifest.values.toList()

    /** 讀回已保存的原始碼（不存在回 null）。 */
    fun readSavedSource(descriptor: String): String? {
        val entry = manifest[descriptor] ?: return null
        val file = File(projectDir, entry.relativePath)
        return if (file.isFile) file.readText(Charsets.UTF_8) else null
    }

    // ---- 專案狀態自動保存（防抖） ----

    /** 標記狀態待保存；到期由 [flushStateIfDue] 真正落檔。 */
    fun markStateDirty(state: Map<String, String>) {
        pendingState = state
    }

    /**
     * 距上次保存超過 minIntervalMillis（或 force）才寫入，
     * 避免 UI 每次變動都打磁碟。回傳是否已保存。
     */
    fun flushStateIfDue(minIntervalMillis: Long = 2000, force: Boolean = false): Boolean {
        val state = pendingState ?: return false
        val now = clock()
        if (!force && now - lastStateSaveAt < minIntervalMillis) return false
        if (stateFile.isFile) {
            // 保留上一份備份，狀態檔損壞時可回復。
            stateFile.copyTo(stateBackup, overwrite = true)
        }
        val text = state.entries.sortedBy { it.key }.joinToString("\n") {
            "${escapeField(it.key)}\t${escapeField(it.value)}"
        } + "\n"
        writeAtomically(stateFile, text.toByteArray(Charsets.UTF_8))
        lastStateSaveAt = now
        pendingState = null
        return true
    }

    /** 讀專案狀態；主檔損壞/不存在時退回 .bak。 */
    fun loadState(): Map<String, String> =
        readStateFile(stateFile) ?: readStateFile(stateBackup) ?: emptyMap()

    private fun readStateFile(file: File): Map<String, String>? {
        if (!file.isFile) return null
        return try {
            file.readLines(Charsets.UTF_8).filter { it.isNotEmpty() }.associate {
                val parts = it.split('\t', limit = 2)
                unescapeField(parts[0]) to
                    unescapeField(parts.getOrElse(1) { "" })
            }
        } catch (_: Exception) {
            null
        }
    }

    // ---- manifest ----

    private fun loadManifest() {
        if (!manifestFile.isFile) return
        try {
            manifestFile.readLines(Charsets.UTF_8).drop(1).forEach { line ->
                val p = line.split('\t')
                if (p.size >= 6) {
                    val entry = SavedClassEntry(
                        descriptor = unescapeField(p[0]),
                        relativePath = unescapeField(p[1]),
                        sourceSha256 = p[2],
                        inputFingerprint = p[3],
                        engineName = unescapeField(p[4]),
                        savedAtMillis = p[5].toLongOrNull() ?: 0,
                    )
                    manifest[entry.descriptor] = entry
                }
            }
        } catch (_: Exception) {
            // 索引損壞就當空專案，原始碼檔還在，重新保存會重建索引。
            manifest.clear()
        }
    }

    private fun saveManifest() {
        val text = buildString {
            append("descriptor\tpath\tsha256\tinputFingerprint\tengine\tsavedAt\n")
            for (e in manifest.values.sortedBy { it.descriptor }) {
                append(escapeField(e.descriptor)).append('\t')
                append(escapeField(e.relativePath)).append('\t')
                append(e.sourceSha256).append('\t')
                append(e.inputFingerprint).append('\t')
                append(escapeField(e.engineName)).append('\t')
                append(e.savedAtMillis).append('\n')
            }
        }
        writeAtomically(manifestFile, text.toByteArray(Charsets.UTF_8))
    }

    private fun escapeField(s: String): String = s
        .replace("\\", "\\\\").replace("\t", "\\t")
        .replace("\n", "\\n").replace("\r", "\\r")

    private fun unescapeField(s: String): String {
        val sb = StringBuilder()
        var i = 0
        while (i < s.length) {
            if (s[i] == '\\' && i + 1 < s.length) {
                when (s[i + 1]) {
                    't' -> sb.append('\t')
                    'n' -> sb.append('\n')
                    'r' -> sb.append('\r')
                    '\\' -> sb.append('\\')
                    else -> sb.append(s[i + 1])
                }
                i += 2
            } else {
                sb.append(s[i]); i++
            }
        }
        return sb.toString()
    }
}

data class DecompileAllReport(
    val total: Int,
    val decompiled: Int,
    val fromCache: Int,
    val skippedUpToDate: Int,
    val saved: Int,
    val failed: List<Pair<String, String>>,
    val cancelled: Boolean,
)

/**
 * 反編譯 + 自動保存門面。輸入指紋在建立時計算，
 * 之後每個類別：專案已保存且指紋未變 → 跳過；
 * 快取命中 → 直接自動保存；否則反編譯 → 存快取 → 自動保存。
 */
class DecompileService(
    private val session: DecompileSession,
    inputs: List<File>,
    private val options: DecompileOptions = DecompileOptions(),
    private val cache: DecompileCache? = null,
    private val autoSaver: ProjectAutoSaver? = null,
) {
    /** 全部輸入檔的合併指紋（任一輸入變動即失效）。 */
    val inputFingerprint: String = Hashing.sha256(
        inputs.joinToString("|") { Hashing.fileFingerprint(it) },
    )

    fun classDescriptors(): List<String> = session.classDescriptors()

    /** 反編譯單一類別並直接自動保存（有 autoSaver 時）。 */
    fun decompileClass(descriptorOrName: String): DecompiledClass {
        val descriptor = ClassNames.toDescriptor(descriptorOrName)
        // 已保存且未變：直接讀回，不反編譯。
        if (autoSaver != null && autoSaver.isUpToDate(descriptor, inputFingerprint)) {
            val source = autoSaver.readSavedSource(descriptor)
            if (source != null) {
                return DecompiledClass(
                    descriptor = descriptor,
                    dottedName = ClassNames.toDotted(descriptor),
                    source = source,
                    engineName = autoSaver.savedEntry(descriptor)?.engineName
                        ?: session.engineName,
                    fromCache = true,
                )
            }
        }
        val cacheKey = cache?.key(
            inputFingerprint, descriptor, options, session.engineName,
        )
        val cached = cacheKey?.let { cache.get(it) }
        val result = cached ?: session.decompileClass(descriptor).also { fresh ->
            if (cache != null && cacheKey != null) cache.put(cacheKey, fresh)
        }
        autoSaver?.saveClass(result, inputFingerprint)
        return result
    }

    /**
     * 全部類別反編譯 + 逐一即時自動保存（中途取消/崩潰，
     * 已完成的都已落檔）。單一類別失敗不中斷整批，記入報告。
     */
    fun decompileAll(
        onProgress: (done: Int, total: Int, descriptor: String) -> Unit = { _, _, _ -> },
        isCancelled: () -> Boolean = { false },
    ): DecompileAllReport {
        val all = session.classDescriptors()
        var decompiled = 0
        var fromCache = 0
        var skipped = 0
        var saved = 0
        val failed = mutableListOf<Pair<String, String>>()
        var cancelled = false
        for ((index, descriptor) in all.withIndex()) {
            if (isCancelled()) {
                cancelled = true
                break
            }
            try {
                val wasUpToDate = autoSaver?.isUpToDate(descriptor, inputFingerprint)
                    ?: false
                val result = decompileClass(descriptor)
                when {
                    wasUpToDate -> skipped++
                    result.fromCache -> fromCache++
                    else -> decompiled++
                }
                if (autoSaver != null) saved++
            } catch (e: Exception) {
                failed += descriptor to (e.message ?: e.javaClass.simpleName)
            }
            onProgress(index + 1, all.size, descriptor)
        }
        return DecompileAllReport(
            total = all.size,
            decompiled = decompiled,
            fromCache = fromCache,
            skippedUpToDate = skipped,
            saved = saved,
            failed = failed,
            cancelled = cancelled,
        )
    }
}
