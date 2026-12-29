package com.estelle.apkexplorer.core

import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * App 自己的資料保存核心（不含 UI）：設定、書籤、最近開啟、翻譯記憶、
 * 詞彙表、簽名設定、專案狀態，統一存在 App 私有目錄（UI 傳入
 * `context.filesDir`），並可整包備份匯出 / 匯入 JSON。
 *
 * 私有目錄結構：
 * ```
 * <filesDir>/apkexplorer/
 *   settings.json            App 設定
 *   signing.json             簽名設定（只有路徑/別名/選項，絕不存密碼）
 *   bookmarks.tsv            書籤 + 最近開啟（BookmarkStore）
 *   translation-memory.tsv   翻譯記憶
 *   glossary.tsv             詞彙表
 *   projects.json            專案狀態索引
 *   backups/                 備份 JSON 預設存放處
 * ```
 *
 * 安全原則：
 * - 簽名密碼（store/key password）永遠不落檔、不進備份；匯入時若備份
 *   檔裡混有密碼類欄位，一律剔除並在報告中警告。
 * - 所有寫入原子化（暫存檔 + rename），崩潰不留半截檔。
 * - 個別檔案損壞時退回預設值，不讓整個 App 資料失效。
 */

/** App 設定。extra 留給之後 UI 新增的開關，舊版讀到不認識的欄位會保留。 */
data class AppSettings(
    val theme: String = "system",               // system / light / dark
    val language: String = "zh-TW",
    val translateEngine: String = "GOOGLE",     // 預設 Google，可切 BING
    val translateSourceLang: String = "auto",
    val translateTargetLang: String = "zh-TW",
    val showHiddenFiles: Boolean = false,
    val fileSort: String = "name",              // name / size / modified / extension
    val fileSortDescending: Boolean = false,
    val maxRecent: Int = 50,
    val autoSaveDecompile: Boolean = true,      // 反編譯直接自動保存
    val confirmBeforeDelete: Boolean = true,
    val lastBrowseDir: String = "",
    val extra: Map<String, String> = emptyMap(),
)

/**
 * 簽名設定：只記 keystore 路徑、別名與簽名選項。
 * 密碼刻意沒有欄位——每次簽名時由 UI 向使用者詢問，不保存。
 */
data class SigningSettings(
    val keystorePath: String = "",
    val keystoreFormat: String = "",            // 空 = 自動偵測（JKS/PKCS12/BKS）
    val alias: String = "",
    val signerName: String = "CERT",
    val digestAlgorithm: String = "SHA-256",
    val signV1: Boolean = true,
    val signV2: Boolean = true,
    val signV3: Boolean = true,
) {
    val isConfigured: Boolean get() = keystorePath.isNotBlank() && alias.isNotBlank()
}

/** 一個反編譯專案的狀態索引（原始碼本體在 projectDir，見 ProjectAutoSaver）。 */
data class ProjectRecord(
    val id: String,
    val name: String,
    val apkPath: String,
    val projectDir: String,
    val createdAtMillis: Long,
    val lastOpenedAtMillis: Long,
    val state: Map<String, String> = emptyMap(),
)

enum class BackupImportMode { REPLACE, MERGE }

data class BackupImportReport(
    val mode: BackupImportMode,
    val bookmarks: Int,
    val recents: Int,
    val translationEntries: Int,
    val glossaryTerms: Int,
    val projects: Int,
    val warnings: List<String> = emptyList(),
)

class AppDataException(message: String, cause: Throwable? = null) : Exception(message, cause)

/**
 * App 資料儲存門面。建構時傳入 App 私有目錄（Android 上為 context.filesDir），
 * 實際資料放在其下的 apkexplorer/ 子目錄，與其他 App 資料隔開。
 */
class AppDataStore(
    appPrivateDir: File,
    private val clock: () -> Long = System::currentTimeMillis,
) {
    /** 統一資料目錄（私有目錄下的 apkexplorer/）。 */
    val dataDir: File = File(appPrivateDir, "apkexplorer")
    val settingsFile: File get() = File(dataDir, "settings.json")
    val signingFile: File get() = File(dataDir, "signing.json")
    val bookmarksFile: File get() = File(dataDir, "bookmarks.tsv")
    val translationMemoryFile: File get() = File(dataDir, "translation-memory.tsv")
    val glossaryFile: File get() = File(dataDir, "glossary.tsv")
    val projectsFile: File get() = File(dataDir, "projects.json")
    val backupsDir: File get() = File(dataDir, "backups")

    var settings: AppSettings = AppSettings()
        private set
    var signing: SigningSettings = SigningSettings()
        private set

    /** 書籤 + 最近開啟（上限跟著設定走，改設定後重建 AppDataStore 生效）。 */
    lateinit var bookmarks: BookmarkStore
        private set
    val translationMemory: TranslationMemory = TranslationMemory()
    val glossary: Glossary = Glossary()

    private val projects = LinkedHashMap<String, ProjectRecord>()

    init {
        dataDir.mkdirs()
        backupsDir.mkdirs()
        settings = loadSettings()
        signing = loadSigning()
        bookmarks = BookmarkStore(bookmarksFile, maxRecent = settings.maxRecent.coerceAtLeast(1))
        runCatching { translationMemory.loadFrom(translationMemoryFile) }
        runCatching { glossary.loadFrom(glossaryFile) }
        loadProjects()
    }

    // ------------------------------------------------------------ 設定

    @Synchronized
    fun updateSettings(transform: (AppSettings) -> AppSettings): AppSettings {
        settings = transform(settings)
        writeJsonAtomically(settingsFile, settingsToMap(settings))
        return settings
    }

    @Synchronized
    fun updateSigning(transform: (SigningSettings) -> SigningSettings): SigningSettings {
        signing = transform(signing)
        writeJsonAtomically(signingFile, signingToMap(signing))
        return signing
    }

    /** 清除簽名設定（例如換 keystore 時）。 */
    @Synchronized
    fun clearSigning() {
        signing = SigningSettings()
        writeJsonAtomically(signingFile, signingToMap(signing))
    }

    // ------------------------------------------------------------ 翻譯資料

    /** 翻譯記憶/詞彙表有變動後呼叫，落檔到私有目錄。 */
    @Synchronized
    fun saveTranslationData() {
        translationMemory.saveTo(translationMemoryFile)
        glossary.saveTo(glossaryFile)
    }

    // ------------------------------------------------------------ 專案狀態

    @Synchronized
    fun projects(): List<ProjectRecord> =
        projects.values.sortedByDescending { it.lastOpenedAtMillis }

    fun project(id: String): ProjectRecord? = projects[id]

    /** 新增或更新專案（同 id 覆蓋），自動保存索引。 */
    @Synchronized
    fun upsertProject(record: ProjectRecord): ProjectRecord {
        projects[record.id] = record
        saveProjects()
        return record
    }

    /** 更新專案狀態並刷新最後開啟時間。 */
    @Synchronized
    fun touchProject(id: String, state: Map<String, String>? = null): ProjectRecord? {
        val existing = projects[id] ?: return null
        val updated = existing.copy(
            lastOpenedAtMillis = clock(),
            state = state ?: existing.state,
        )
        projects[id] = updated
        saveProjects()
        return updated
    }

    @Synchronized
    fun removeProject(id: String): Boolean {
        val removed = projects.remove(id) != null
        if (removed) saveProjects()
        return removed
    }

    // ------------------------------------------------------------ 備份匯出 / 匯入

    /** 建議備份檔名（含時間戳），UI 存到使用者選的位置或 backups/。 */
    fun suggestedBackupFileName(): String {
        val stamp = SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(Date(clock()))
        return "apkexplorer-backup-$stamp.json"
    }

    /** 整包備份成 JSON 字串（不含任何密碼）。 */
    @Synchronized
    fun exportBackupJson(): String {
        val root = linkedMapOf<String, Any?>(
            "format" to BACKUP_FORMAT,
            "version" to BACKUP_VERSION,
            "exportedAtMillis" to clock(),
            "settings" to settingsToMap(settings),
            "signing" to signingToMap(signing),
            "bookmarks" to bookmarks.bookmarks().map {
                linkedMapOf<String, Any?>(
                    "path" to it.path, "name" to it.name,
                    "pinned" to it.pinned, "addedAtMillis" to it.addedAtMillis,
                )
            },
            "recents" to bookmarks.recents().map {
                linkedMapOf<String, Any?>(
                    "path" to it.path,
                    "openedAtMillis" to it.openedAtMillis,
                    "openCount" to it.openCount,
                )
            },
            "translationMemory" to translationMemory.all().map {
                linkedMapOf<String, Any?>(
                    "sourceText" to it.sourceText,
                    "translatedText" to it.translatedText,
                    "sourceLang" to it.sourceLang,
                    "targetLang" to it.targetLang,
                    "engine" to it.engine.name,
                    "updatedAt" to it.updatedAt,
                    "note" to it.note,
                )
            },
            "glossary" to glossary.all().map {
                linkedMapOf<String, Any?>(
                    "source" to it.source, "target" to it.target,
                    "sourceLang" to it.sourceLang, "targetLang" to it.targetLang,
                )
            },
            "projects" to projects.values.map { projectToMap(it) },
        )
        return JsonWriter.write(root)
    }

    /** 備份匯出到檔案（預設 backups/ 下的建議檔名）。回傳實際檔案。 */
    @Synchronized
    fun exportBackup(target: File = File(backupsDir, suggestedBackupFileName())): File {
        writeAtomically(target, exportBackupJson().toByteArray(Charsets.UTF_8))
        return target
    }

    fun importBackup(file: File, mode: BackupImportMode = BackupImportMode.MERGE): BackupImportReport {
        if (!file.isFile) throw AppDataException("備份檔不存在：${file.path}")
        return importBackupJson(file.readText(Charsets.UTF_8), mode)
    }

    /**
     * 匯入備份 JSON。REPLACE 先清空再套用；MERGE 與現有資料合併
     * （同鍵以備份為準、書籤釘選取聯集、最近開啟取較新/較多次）。
     * 備份中若混有密碼類欄位一律剔除並警告，絕不保存。
     */
    @Synchronized
    fun importBackupJson(json: String, mode: BackupImportMode = BackupImportMode.MERGE): BackupImportReport {
        val root = try {
            MiniJson.parse(json) as? Map<*, *>
                ?: throw AppDataException("備份格式錯誤：根節點不是物件")
        } catch (e: AppDataException) {
            throw e
        } catch (e: Exception) {
            throw AppDataException("備份 JSON 解析失敗：${e.message}", e)
        }
        if (root["format"] != BACKUP_FORMAT) {
            throw AppDataException("不是 ApkExplorer 備份檔（format=${root["format"]}）")
        }
        val version = (root["version"] as? Number)?.toInt() ?: 0
        if (version > BACKUP_VERSION) {
            throw AppDataException("備份版本 $version 比目前支援的 $BACKUP_VERSION 新，請先更新 App")
        }
        val warnings = mutableListOf<String>()
        val stripped = stripPasswordFields(root)
        if (stripped > 0) warnings += "備份中含 $stripped 個密碼類欄位，已剔除不保存"

        // 設定 / 簽名
        (root["settings"] as? Map<*, *>)?.let { map ->
            val base = if (mode == BackupImportMode.REPLACE) AppSettings() else settings
            settings = settingsFromMap(map, base)
            writeJsonAtomically(settingsFile, settingsToMap(settings))
        }
        (root["signing"] as? Map<*, *>)?.let { map ->
            val base = if (mode == BackupImportMode.REPLACE) SigningSettings() else signing
            signing = signingFromMap(map, base)
            writeJsonAtomically(signingFile, signingToMap(signing))
        }

        // 書籤 / 最近開啟
        val importedBookmarks = (root["bookmarks"] as? List<*>)?.mapNotNull { item ->
            val m = item as? Map<*, *> ?: return@mapNotNull null
            val path = m.str("path") ?: return@mapNotNull null
            BookmarkStore.Bookmark(
                path = path,
                name = m.str("name") ?: File(path).name,
                pinned = m.bool("pinned") ?: false,
                addedAtMillis = m.long("addedAtMillis") ?: 0L,
            )
        } ?: emptyList()
        val importedRecents = (root["recents"] as? List<*>)?.mapNotNull { item ->
            val m = item as? Map<*, *> ?: return@mapNotNull null
            val path = m.str("path") ?: return@mapNotNull null
            BookmarkStore.RecentItem(
                path = path,
                openedAtMillis = m.long("openedAtMillis") ?: 0L,
                openCount = m.int("openCount") ?: 1,
            )
        } ?: emptyList()
        if (mode == BackupImportMode.REPLACE) {
            bookmarks.replaceAll(importedBookmarks, importedRecents)
        } else {
            val mergedBookmarks = LinkedHashMap<String, BookmarkStore.Bookmark>()
            bookmarks.bookmarks().forEach { mergedBookmarks[it.path] = it }
            importedBookmarks.forEach { incoming ->
                val existing = mergedBookmarks[incoming.path]
                mergedBookmarks[incoming.path] = if (existing == null) incoming
                else incoming.copy(pinned = incoming.pinned || existing.pinned)
            }
            val mergedRecents = LinkedHashMap<String, BookmarkStore.RecentItem>()
            bookmarks.recents().forEach { mergedRecents[it.path] = it }
            importedRecents.forEach { incoming ->
                val existing = mergedRecents[incoming.path]
                mergedRecents[incoming.path] = if (existing == null) incoming
                else BookmarkStore.RecentItem(
                    path = incoming.path,
                    openedAtMillis = maxOf(incoming.openedAtMillis, existing.openedAtMillis),
                    openCount = maxOf(incoming.openCount, existing.openCount),
                )
            }
            bookmarks.replaceAll(mergedBookmarks.values.toList(), mergedRecents.values.toList())
        }

        // 翻譯記憶 / 詞彙表
        if (mode == BackupImportMode.REPLACE) {
            translationMemory.clear()
            glossary.clear()
        }
        var memoryCount = 0
        (root["translationMemory"] as? List<*>)?.forEach { item ->
            val m = item as? Map<*, *> ?: return@forEach
            val source = m.str("sourceText") ?: return@forEach
            val translated = m.str("translatedText") ?: return@forEach
            translationMemory.put(
                TranslationEntry(
                    sourceText = source,
                    translatedText = translated,
                    sourceLang = m.str("sourceLang") ?: "auto",
                    targetLang = m.str("targetLang") ?: settings.translateTargetLang,
                    engine = runCatching {
                        TranslateEngine.valueOf(m.str("engine") ?: "MANUAL")
                    }.getOrDefault(TranslateEngine.MANUAL),
                    updatedAt = m.long("updatedAt") ?: clock(),
                    note = m.str("note") ?: "",
                ),
            )
            memoryCount++
        }
        var glossaryCount = 0
        (root["glossary"] as? List<*>)?.forEach { item ->
            val m = item as? Map<*, *> ?: return@forEach
            val source = m.str("source") ?: return@forEach
            val target = m.str("target") ?: return@forEach
            glossary.add(
                source, target,
                m.str("sourceLang") ?: "auto",
                m.str("targetLang") ?: settings.translateTargetLang,
            )
            glossaryCount++
        }
        saveTranslationData()

        // 專案狀態
        val importedProjects = (root["projects"] as? List<*>)?.mapNotNull { item ->
            (item as? Map<*, *>)?.let { projectFromMap(it) }
        } ?: emptyList()
        if (mode == BackupImportMode.REPLACE) projects.clear()
        importedProjects.forEach { projects[it.id] = it }
        saveProjects()

        return BackupImportReport(
            mode = mode,
            bookmarks = importedBookmarks.size,
            recents = importedRecents.size,
            translationEntries = memoryCount,
            glossaryTerms = glossaryCount,
            projects = importedProjects.size,
            warnings = warnings,
        )
    }

    // ------------------------------------------------------------ 維護

    /** App 資料總佔用 bytes（不含專案原始碼本體，那在各自 projectDir）。 */
    fun usageBytes(): Long = dataDir.walkTopDown().filter { it.isFile }.sumOf { it.length() }

    /** 清空全部 App 資料（設定/書籤/翻譯/簽名/專案索引），可保留備份檔。 */
    @Synchronized
    fun clearAll(keepBackups: Boolean = true) {
        settings = AppSettings()
        signing = SigningSettings()
        bookmarks.replaceAll(emptyList(), emptyList())
        translationMemory.clear()
        glossary.clear()
        projects.clear()
        listOf(settingsFile, signingFile, translationMemoryFile, glossaryFile, projectsFile)
            .forEach { it.delete() }
        if (!keepBackups) backupsDir.deleteRecursively()
        backupsDir.mkdirs()
    }

    // ------------------------------------------------------------ 載入 / 對照

    private fun loadSettings(): AppSettings {
        val map = readJsonMap(settingsFile) ?: return AppSettings()
        return settingsFromMap(map, AppSettings())
    }

    private fun loadSigning(): SigningSettings {
        val map = readJsonMap(signingFile) ?: return SigningSettings()
        stripPasswordFields(map)
        return signingFromMap(map, SigningSettings())
    }

    private fun loadProjects() {
        val root = readJsonMap(projectsFile) ?: return
        (root["projects"] as? List<*>)?.forEach { item ->
            (item as? Map<*, *>)?.let { projectFromMap(it) }?.let { projects[it.id] = it }
        }
    }

    private fun saveProjects() {
        writeJsonAtomically(
            projectsFile,
            linkedMapOf<String, Any?>(
                "version" to BACKUP_VERSION,
                "projects" to projects.values.map { projectToMap(it) },
            ),
        )
    }

    private fun settingsToMap(s: AppSettings): Map<String, Any?> = linkedMapOf(
        "theme" to s.theme,
        "language" to s.language,
        "translateEngine" to s.translateEngine,
        "translateSourceLang" to s.translateSourceLang,
        "translateTargetLang" to s.translateTargetLang,
        "showHiddenFiles" to s.showHiddenFiles,
        "fileSort" to s.fileSort,
        "fileSortDescending" to s.fileSortDescending,
        "maxRecent" to s.maxRecent,
        "autoSaveDecompile" to s.autoSaveDecompile,
        "confirmBeforeDelete" to s.confirmBeforeDelete,
        "lastBrowseDir" to s.lastBrowseDir,
        "extra" to s.extra,
    )

    private fun settingsFromMap(m: Map<*, *>, base: AppSettings): AppSettings = base.copy(
        theme = m.str("theme") ?: base.theme,
        language = m.str("language") ?: base.language,
        translateEngine = m.str("translateEngine") ?: base.translateEngine,
        translateSourceLang = m.str("translateSourceLang") ?: base.translateSourceLang,
        translateTargetLang = m.str("translateTargetLang") ?: base.translateTargetLang,
        showHiddenFiles = m.bool("showHiddenFiles") ?: base.showHiddenFiles,
        fileSort = m.str("fileSort") ?: base.fileSort,
        fileSortDescending = m.bool("fileSortDescending") ?: base.fileSortDescending,
        maxRecent = (m.int("maxRecent") ?: base.maxRecent).coerceIn(1, 1000),
        autoSaveDecompile = m.bool("autoSaveDecompile") ?: base.autoSaveDecompile,
        confirmBeforeDelete = m.bool("confirmBeforeDelete") ?: base.confirmBeforeDelete,
        lastBrowseDir = m.str("lastBrowseDir") ?: base.lastBrowseDir,
        extra = (m["extra"] as? Map<*, *>)?.entries
            ?.associate { it.key.toString() to it.value.toString() } ?: base.extra,
    )

    private fun signingToMap(s: SigningSettings): Map<String, Any?> = linkedMapOf(
        "keystorePath" to s.keystorePath,
        "keystoreFormat" to s.keystoreFormat,
        "alias" to s.alias,
        "signerName" to s.signerName,
        "digestAlgorithm" to s.digestAlgorithm,
        "signV1" to s.signV1,
        "signV2" to s.signV2,
        "signV3" to s.signV3,
        // 注意：密碼刻意不寫入，見 SigningSettings 說明。
    )

    private fun signingFromMap(m: Map<*, *>, base: SigningSettings): SigningSettings = base.copy(
        keystorePath = m.str("keystorePath") ?: base.keystorePath,
        keystoreFormat = m.str("keystoreFormat") ?: base.keystoreFormat,
        alias = m.str("alias") ?: base.alias,
        signerName = m.str("signerName") ?: base.signerName,
        digestAlgorithm = m.str("digestAlgorithm") ?: base.digestAlgorithm,
        signV1 = m.bool("signV1") ?: base.signV1,
        signV2 = m.bool("signV2") ?: base.signV2,
        signV3 = m.bool("signV3") ?: base.signV3,
    )

    private fun projectToMap(p: ProjectRecord): Map<String, Any?> = linkedMapOf(
        "id" to p.id,
        "name" to p.name,
        "apkPath" to p.apkPath,
        "projectDir" to p.projectDir,
        "createdAtMillis" to p.createdAtMillis,
        "lastOpenedAtMillis" to p.lastOpenedAtMillis,
        "state" to p.state,
    )

    private fun projectFromMap(m: Map<*, *>): ProjectRecord? {
        val id = m.str("id") ?: return null
        return ProjectRecord(
            id = id,
            name = m.str("name") ?: id,
            apkPath = m.str("apkPath") ?: "",
            projectDir = m.str("projectDir") ?: "",
            createdAtMillis = m.long("createdAtMillis") ?: 0L,
            lastOpenedAtMillis = m.long("lastOpenedAtMillis") ?: 0L,
            state = (m["state"] as? Map<*, *>)?.entries
                ?.associate { it.key.toString() to it.value.toString() } ?: emptyMap(),
        )
    }

    /** 遞迴剔除密碼類欄位，回傳剔除數量。匯入/載入簽名設定前先過一遍。 */
    private fun stripPasswordFields(node: Any?): Int {
        var count = 0
        when (node) {
            is MutableMap<*, *> -> {
                @Suppress("UNCHECKED_CAST")
                val map = node as MutableMap<String, Any?>
                val keys = map.keys.filter { key ->
                    val k = key.lowercase(Locale.US)
                    k.contains("password") || k.contains("passwd") ||
                        k == "pwd" || k.contains("secret")
                }
                keys.forEach { map.remove(it); count++ }
                map.values.forEach { count += stripPasswordFields(it) }
            }
            is List<*> -> node.forEach { count += stripPasswordFields(it) }
        }
        return count
    }

    private fun readJsonMap(file: File): Map<*, *>? {
        if (!file.isFile) return null
        return try {
            MiniJson.parse(file.readText(Charsets.UTF_8)) as? Map<*, *>
        } catch (e: Exception) {
            null // 損壞退回預設，不讓 App 開不起來
        }
    }

    private fun writeJsonAtomically(file: File, value: Map<String, Any?>) {
        writeAtomically(file, JsonWriter.write(value).toByteArray(Charsets.UTF_8))
    }

    private fun writeAtomically(file: File, bytes: ByteArray) {
        file.parentFile?.mkdirs()
        val tmp = File(file.parentFile, file.name + ".tmp")
        tmp.writeBytes(bytes)
        if (file.exists()) file.delete()
        if (!tmp.renameTo(file)) {
            tmp.copyTo(file, overwrite = true)
            tmp.delete()
        }
    }

    companion object {
        const val BACKUP_FORMAT = "apkexplorer-backup"
        const val BACKUP_VERSION = 1
    }
}

// ------------------------------------------------------------ JSON 寫出

/** 極簡 JSON 寫出器（Map/List/String/Number/Boolean/null），與 MiniJson 解析對稱。 */
internal object JsonWriter {
    fun write(value: Any?): String {
        val sb = StringBuilder()
        writeValue(sb, value, 0)
        sb.append('\n')
        return sb.toString()
    }

    private fun writeValue(sb: StringBuilder, value: Any?, indent: Int) {
        when (value) {
            null -> sb.append("null")
            is Boolean -> sb.append(value.toString())
            is Number -> sb.append(value.toString())
            is String -> writeString(sb, value)
            is Map<*, *> -> {
                if (value.isEmpty()) { sb.append("{}"); return }
                sb.append("{\n")
                val entries = value.entries.toList()
                entries.forEachIndexed { index, entry ->
                    sb.append("  ".repeat(indent + 1))
                    writeString(sb, entry.key.toString())
                    sb.append(": ")
                    writeValue(sb, entry.value, indent + 1)
                    if (index < entries.lastIndex) sb.append(',')
                    sb.append('\n')
                }
                sb.append("  ".repeat(indent)).append('}')
            }
            is List<*> -> {
                if (value.isEmpty()) { sb.append("[]"); return }
                // 純量陣列寫同一行，物件陣列展開，備份檔比較好讀。
                if (value.all { it == null || it is String || it is Number || it is Boolean }) {
                    sb.append('[')
                    value.forEachIndexed { index, item ->
                        if (index > 0) sb.append(", ")
                        writeValue(sb, item, indent)
                    }
                    sb.append(']')
                } else {
                    sb.append("[\n")
                    value.forEachIndexed { index, item ->
                        sb.append("  ".repeat(indent + 1))
                        writeValue(sb, item, indent + 1)
                        if (index < value.lastIndex) sb.append(',')
                        sb.append('\n')
                    }
                    sb.append("  ".repeat(indent)).append(']')
                }
            }
            else -> writeString(sb, value.toString())
        }
    }

    private fun writeString(sb: StringBuilder, s: String) {
        sb.append('"')
        for (c in s) {
            when (c) {
                '"' -> sb.append("\\\"")
                '\\' -> sb.append("\\\\")
                '\n' -> sb.append("\\n")
                '\r' -> sb.append("\\r")
                '\t' -> sb.append("\\t")
                '\b' -> sb.append("\\b")
                '\u000C' -> sb.append("\\f")
                else -> if (c.code < 0x20) sb.append("\\u%04x".format(c.code)) else sb.append(c)
            }
        }
        sb.append('"')
    }
}

// ------------------------------------------------------------ Map 取值小幫手

private fun Map<*, *>.str(key: String): String? = this[key] as? String
private fun Map<*, *>.bool(key: String): Boolean? = this[key] as? Boolean
private fun Map<*, *>.long(key: String): Long? = (this[key] as? Number)?.toLong()
private fun Map<*, *>.int(key: String): Int? = (this[key] as? Number)?.toInt()
