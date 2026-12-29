package com.estelle.apkexplorer.core

import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException

/** 檔案操作失敗（名稱不合法、衝突、來源不存在等），訊息可直接顯示給使用者。 */
class FileOperationException(message: String, cause: Throwable? = null) :
    IOException(message, cause)

/** 目標已存在時的處理方式。 */
enum class ConflictPolicy {
    /** 直接失敗，丟 [FileOperationException]。 */
    FAIL,

    /** 覆蓋目標（資料夾會先刪除再寫入）。 */
    OVERWRITE,

    /** 跳過該項目，不視為錯誤。 */
    SKIP,

    /** 自動改名：`name (1).ext`、`name (2).ext`… */
    RENAME,
}

/** 單次檔案操作結果。skipped=true 表示因 [ConflictPolicy.SKIP] 跳過。 */
data class FileOpResult(
    val source: File,
    val destination: File?,
    val bytes: Long,
    val skipped: Boolean = false,
)

/** 檔案/資料夾屬性（資料夾的 size/count 為遞迴統計，不跟隨符號連結）。 */
data class FileProperties(
    val name: String,
    val path: String,
    val isDirectory: Boolean,
    val isHidden: Boolean,
    val sizeBytes: Long,
    val fileCount: Int,
    val dirCount: Int,
    val lastModifiedMillis: Long,
    val canRead: Boolean,
    val canWrite: Boolean,
    val canExecute: Boolean,
    val extension: String,
    val mimeType: String?,
) {
    fun report(): String = buildString {
        appendLine("名稱：$name")
        appendLine("路徑：$path")
        appendLine("類型：${if (isDirectory) "資料夾" else mimeType ?: "檔案"}")
        appendLine("大小：${ApkRepository.formatSize(sizeBytes)}（$sizeBytes bytes）")
        if (isDirectory) appendLine("內容：$fileCount 個檔案、$dirCount 個資料夾")
        appendLine("修改時間：${java.util.Date(lastModifiedMillis)}")
        appendLine(
            "權限：${if (canRead) "r" else "-"}${if (canWrite) "w" else "-"}${if (canExecute) "x" else "-"}"
        )
    }
}

/**
 * 常用檔案功能核心：新增文件/資料夾、複製、移動、刪除、重新命名、屬性、列表。
 * 純 java.io，不依賴 Android，UI 之後直接呼叫；長時間操作請在 IO dispatcher 執行，
 * 進度以 (已複製 bytes, 總 bytes) 回報，[shouldCancel] 回 true 時中止並丟例外。
 */
object FileOps {

    private const val BUFFER_SIZE = 64 * 1024
    private val ILLEGAL_NAME_CHARS = charArrayOf('/', '\\', ':', '*', '?', '"', '<', '>', '|', '\u0000')

    // ---- 名稱驗證 / 自動改名 ----

    /** 驗證單一檔案/資料夾名稱（不含路徑），不合法丟 [FileOperationException]。 */
    fun validateName(name: String): String {
        val trimmed = name.trim()
        if (trimmed.isEmpty()) throw FileOperationException("名稱不能為空")
        if (trimmed == "." || trimmed == "..") throw FileOperationException("名稱不合法：$name")
        val bad = trimmed.firstOrNull { it in ILLEGAL_NAME_CHARS || it.code < 0x20 }
        if (bad != null) throw FileOperationException("名稱含有不合法字元「$bad」：$name")
        if (trimmed.endsWith(".")) throw FileOperationException("名稱不能以「.」結尾：$name")
        return trimmed
    }

    /** 在 [dir] 內找一個未被占用的名稱：原名可用就回原名，否則 `name (1).ext` 遞增。 */
    fun uniqueName(dir: File, name: String): String {
        if (!File(dir, name).exists()) return name
        val dot = name.lastIndexOf('.')
        val base = if (dot > 0) name.substring(0, dot) else name
        val ext = if (dot > 0) name.substring(dot) else ""
        var i = 1
        while (true) {
            val candidate = "$base ($i)$ext"
            if (!File(dir, candidate).exists()) return candidate
            i++
        }
    }

    // ---- 新增文件 / 資料夾 ----

    /**
     * 在 [dir] 新增文件，可帶初始內容（[content] 或 [text]，兩者擇一）。
     * 已存在時依 [policy] 處理（預設 FAIL）。
     */
    fun createFile(
        dir: File,
        name: String,
        content: ByteArray? = null,
        text: String? = null,
        policy: ConflictPolicy = ConflictPolicy.FAIL,
    ): File {
        requireDirectory(dir)
        val valid = validateName(name)
        val target = resolveConflict(File(dir, valid), policy)
            ?: throw FileOperationException("已存在同名項目：$valid")
        if (target.exists() && policy == ConflictPolicy.OVERWRITE) {
            delete(target)
        }
        try {
            if (!target.createNewFile()) {
                throw FileOperationException("建立文件失敗：${target.absolutePath}")
            }
            val bytes = content ?: text?.toByteArray(Charsets.UTF_8)
            if (bytes != null && bytes.isNotEmpty()) {
                FileOutputStream(target).use { it.write(bytes) }
            }
        } catch (e: FileOperationException) {
            throw e
        } catch (e: IOException) {
            throw FileOperationException("建立文件失敗：${target.absolutePath}（${e.message}）", e)
        }
        return target
    }

    /** 在 [dir] 新增資料夾。已存在時依 [policy] 處理（預設 FAIL；SKIP 回既有資料夾）。 */
    fun createFolder(
        dir: File,
        name: String,
        policy: ConflictPolicy = ConflictPolicy.FAIL,
    ): File {
        requireDirectory(dir)
        val valid = validateName(name)
        val existing = File(dir, valid)
        if (existing.isDirectory && policy == ConflictPolicy.SKIP) return existing
        val target = resolveConflict(existing, policy)
            ?: throw FileOperationException("已存在同名項目：$valid")
        if (target.exists() && policy == ConflictPolicy.OVERWRITE) delete(target)
        if (!target.mkdirs() && !target.isDirectory) {
            throw FileOperationException("建立資料夾失敗：${target.absolutePath}")
        }
        return target
    }

    // ---- 列表 / 屬性 ----

    enum class ListSort { NAME, SIZE, MODIFIED, EXTENSION }

    /** 列出資料夾內容：資料夾優先，再依 [sort] 排序。 */
    fun list(
        dir: File,
        showHidden: Boolean = false,
        sort: ListSort = ListSort.NAME,
        descending: Boolean = false,
    ): List<File> {
        requireDirectory(dir)
        val children = dir.listFiles()?.toList()
            ?: throw FileOperationException("無法讀取資料夾：${dir.absolutePath}")
        val visible = if (showHidden) children else children.filter { !it.isHidden }
        val comparator = when (sort) {
            ListSort.NAME -> compareBy<File> { it.name.lowercase() }
            ListSort.SIZE -> compareBy<File> { if (it.isDirectory) -1L else it.length() }
            ListSort.MODIFIED -> compareBy<File> { it.lastModified() }
            ListSort.EXTENSION -> compareBy<File> {
                it.name.substringAfterLast('.', "").lowercase()
            }.thenBy { it.name.lowercase() }
        }
        val sorted = visible.sortedWith(
            compareByDescending<File> { it.isDirectory }.then(comparator)
        )
        return if (descending) {
            // 資料夾優先不變，只反轉同組內順序
            sorted.filter { it.isDirectory }.reversed() +
                sorted.filter { !it.isDirectory }.reversed()
        } else {
            sorted
        }
    }

    /** 檔案/資料夾屬性；資料夾遞迴統計大小與數量（不跟隨符號連結，避免迴圈）。 */
    fun properties(file: File): FileProperties {
        if (!file.exists()) throw FileOperationException("不存在：${file.absolutePath}")
        var size = 0L
        var files = 0
        var dirs = 0
        if (file.isDirectory) {
            val visited = HashSet<String>()
            val stack = ArrayDeque<File>()
            stack.add(file)
            while (stack.isNotEmpty()) {
                val current = stack.removeLast()
                val canonical = try {
                    current.canonicalPath
                } catch (e: IOException) {
                    current.absolutePath
                }
                if (!visited.add(canonical)) continue
                val children = current.listFiles() ?: continue
                for (child in children) {
                    // 符號連結：只計連結本身，不往下追
                    val isLink = java.nio.file.Files.isSymbolicLink(child.toPath())
                    when {
                        isLink -> files++
                        child.isDirectory -> {
                            dirs++
                            stack.add(child)
                        }
                        else -> {
                            files++
                            size += child.length()
                        }
                    }
                }
            }
        } else {
            size = file.length()
            files = 1
        }
        val ext = if (file.isDirectory) "" else file.name.substringAfterLast('.', "").lowercase()
        return FileProperties(
            name = file.name,
            path = file.absolutePath,
            isDirectory = file.isDirectory,
            isHidden = file.isHidden,
            sizeBytes = size,
            fileCount = files,
            dirCount = dirs,
            lastModifiedMillis = file.lastModified(),
            canRead = file.canRead(),
            canWrite = file.canWrite(),
            canExecute = file.canExecute(),
            extension = ext,
            mimeType = if (file.isDirectory) null else mimeTypeFor(file.name),
        )
    }

    /** 常見副檔名對照 MIME（未知回 null，UI 可再問系統 MimeTypeMap）。 */
    fun mimeTypeFor(name: String): String? =
        MIME_TYPES[name.substringAfterLast('.', "").lowercase()]

    // ---- 複製 / 移動 / 重新命名 / 刪除 ----

    /**
     * 把 [source]（檔案或資料夾，遞迴）複製到 [destDir] 內。
     * 禁止把資料夾複製進自己或其子資料夾。
     */
    fun copy(
        source: File,
        destDir: File,
        policy: ConflictPolicy = ConflictPolicy.FAIL,
        onProgress: ((copiedBytes: Long, totalBytes: Long) -> Unit)? = null,
        shouldCancel: () -> Boolean = { false },
    ): FileOpResult {
        if (!source.exists()) throw FileOperationException("來源不存在：${source.absolutePath}")
        requireDirectory(destDir)
        guardNotIntoSelf(source, destDir, "複製")
        val target = resolveConflict(File(destDir, source.name), policy)
            ?: return FileOpResult(source, null, 0, skipped = true)
        if (target.exists() && policy == ConflictPolicy.OVERWRITE) delete(target)
        val total = totalSize(source)
        var copied = 0L
        copyRecursive(source, target, shouldCancel) { delta ->
            copied += delta
            onProgress?.invoke(copied, total)
        }
        onProgress?.invoke(total, total)
        return FileOpResult(source, target, total)
    }

    /**
     * 把 [source] 移動到 [destDir] 內。先試 rename（同檔案系統最快），
     * 失敗（如跨儲存裝置）退回複製+刪除。
     */
    fun move(
        source: File,
        destDir: File,
        policy: ConflictPolicy = ConflictPolicy.FAIL,
        onProgress: ((copiedBytes: Long, totalBytes: Long) -> Unit)? = null,
        shouldCancel: () -> Boolean = { false },
    ): FileOpResult {
        if (!source.exists()) throw FileOperationException("來源不存在：${source.absolutePath}")
        requireDirectory(destDir)
        guardNotIntoSelf(source, destDir, "移動")
        if (source.parentFile?.canonicalPath == destDir.canonicalPath) {
            return FileOpResult(source, source, totalSize(source))
        }
        val target = resolveConflict(File(destDir, source.name), policy)
            ?: return FileOpResult(source, null, 0, skipped = true)
        if (target.exists() && policy == ConflictPolicy.OVERWRITE) delete(target)
        val total = totalSize(source)
        if (source.renameTo(target)) {
            onProgress?.invoke(total, total)
            return FileOpResult(source, target, total)
        }
        // 跨檔案系統：複製後刪除來源
        var copied = 0L
        copyRecursive(source, target, shouldCancel) { delta ->
            copied += delta
            onProgress?.invoke(copied, total)
        }
        delete(source)
        onProgress?.invoke(total, total)
        return FileOpResult(source, target, total)
    }

    /** 重新命名（同資料夾內）。[newName] 只接受名稱不接受路徑。 */
    fun rename(
        file: File,
        newName: String,
        policy: ConflictPolicy = ConflictPolicy.FAIL,
    ): File {
        if (!file.exists()) throw FileOperationException("不存在：${file.absolutePath}")
        val valid = validateName(newName)
        if (valid == file.name) return file
        val parent = file.parentFile
            ?: throw FileOperationException("無法取得上層資料夾：${file.absolutePath}")
        val target = resolveConflict(File(parent, valid), policy)
            ?: return file // SKIP：維持原名
        if (target.exists() && policy == ConflictPolicy.OVERWRITE) delete(target)
        if (!file.renameTo(target)) {
            // 跨檔案系統不會發生在同資料夾；多半是權限問題
            throw FileOperationException("重新命名失敗：${file.name} → ${target.name}")
        }
        return target
    }

    /**
     * 刪除檔案或資料夾（遞迴）。回傳刪除的項目數。
     * 安全護欄：拒絕刪除檔案系統根目錄。
     */
    fun delete(file: File): Int {
        val canonical = try {
            file.canonicalFile
        } catch (e: IOException) {
            file.absoluteFile
        }
        if (canonical.parentFile == null) {
            throw FileOperationException("拒絕刪除根目錄：${canonical.absolutePath}")
        }
        if (!file.exists()) return 0
        var count = 0
        if (file.isDirectory) {
            // 由深到淺刪，避免父目錄先被刪掉
            val all = mutableListOf<File>()
            val stack = ArrayDeque<File>()
            stack.add(file)
            while (stack.isNotEmpty()) {
                val current = stack.removeLast()
                all += current
                current.listFiles()?.forEach { child ->
                    // 符號連結只刪連結本身，不追目標
                    val isLink = java.nio.file.Files.isSymbolicLink(child.toPath())
                    if (child.isDirectory && !isLink) stack.add(child) else all += child
                }
            }
            for (item in all.asReversed()) {
                if (item.delete()) count++
            }
        } else {
            if (file.delete()) count++
        }
        if (file.exists()) {
            throw FileOperationException("刪除失敗（可能被占用或無權限）：${file.absolutePath}")
        }
        return count
    }

    /** 遞迴總大小（檔案回自身大小）。 */
    fun totalSize(file: File): Long {
        if (!file.isDirectory) return file.length()
        var sum = 0L
        val stack = ArrayDeque<File>()
        stack.add(file)
        val visited = HashSet<String>()
        while (stack.isNotEmpty()) {
            val current = stack.removeLast()
            val canonical = try {
                current.canonicalPath
            } catch (e: IOException) {
                current.absolutePath
            }
            if (!visited.add(canonical)) continue
            current.listFiles()?.forEach { child ->
                if (child.isDirectory) stack.add(child) else sum += child.length()
            }
        }
        return sum
    }

    // ---- 內部 ----

    private fun requireDirectory(dir: File) {
        if (!dir.exists()) throw FileOperationException("資料夾不存在：${dir.absolutePath}")
        if (!dir.isDirectory) throw FileOperationException("不是資料夾：${dir.absolutePath}")
    }

    /** 依政策決定最終目標；SKIP 且已存在回 null。 */
    private fun resolveConflict(target: File, policy: ConflictPolicy): File? {
        if (!target.exists()) return target
        return when (policy) {
            ConflictPolicy.FAIL ->
                throw FileOperationException("已存在同名項目：${target.name}")
            ConflictPolicy.OVERWRITE -> target
            ConflictPolicy.SKIP -> null
            ConflictPolicy.RENAME -> {
                val parent = target.parentFile
                    ?: throw FileOperationException("無法取得上層資料夾：${target.absolutePath}")
                File(parent, uniqueName(parent, target.name))
            }
        }
    }

    private fun guardNotIntoSelf(source: File, destDir: File, verb: String) {
        if (!source.isDirectory) return
        val srcPath = source.canonicalPath
        val destPath = destDir.canonicalPath
        if (destPath == srcPath || destPath.startsWith(srcPath + File.separator)) {
            throw FileOperationException("不能把資料夾${verb}到自己或其子資料夾內")
        }
    }

    private fun copyRecursive(
        source: File,
        target: File,
        shouldCancel: () -> Boolean,
        onBytes: (Long) -> Unit,
    ) {
        if (shouldCancel()) throw FileOperationException("操作已取消")
        if (source.isDirectory) {
            if (!target.mkdirs() && !target.isDirectory) {
                throw FileOperationException("建立資料夾失敗：${target.absolutePath}")
            }
            source.listFiles()?.forEach { child ->
                copyRecursive(child, File(target, child.name), shouldCancel, onBytes)
            }
            target.setLastModified(source.lastModified())
        } else {
            copyFile(source, target, shouldCancel, onBytes)
        }
    }

    private fun copyFile(
        source: File,
        target: File,
        shouldCancel: () -> Boolean,
        onBytes: (Long) -> Unit,
    ) {
        try {
            FileInputStream(source).use { ins ->
                FileOutputStream(target).use { out ->
                    val buffer = ByteArray(BUFFER_SIZE)
                    while (true) {
                        if (shouldCancel()) throw FileOperationException("操作已取消")
                        val read = ins.read(buffer)
                        if (read < 0) break
                        out.write(buffer, 0, read)
                        onBytes(read.toLong())
                    }
                }
            }
        } catch (e: FileOperationException) {
            target.delete()
            throw e
        } catch (e: IOException) {
            target.delete()
            throw FileOperationException(
                "複製失敗：${source.absolutePath} → ${target.absolutePath}（${e.message}）", e
            )
        }
        target.setLastModified(source.lastModified())
    }

    private val MIME_TYPES = mapOf(
        "apk" to "application/vnd.android.package-archive",
        "apks" to "application/octet-stream",
        "xapk" to "application/octet-stream",
        "dex" to "application/octet-stream",
        "so" to "application/octet-stream",
        "zip" to "application/zip",
        "jar" to "application/java-archive",
        "gz" to "application/gzip",
        "tar" to "application/x-tar",
        "7z" to "application/x-7z-compressed",
        "rar" to "application/vnd.rar",
        "txt" to "text/plain",
        "md" to "text/markdown",
        "xml" to "text/xml",
        "json" to "application/json",
        "html" to "text/html",
        "htm" to "text/html",
        "css" to "text/css",
        "js" to "text/javascript",
        "java" to "text/x-java-source",
        "kt" to "text/x-kotlin",
        "py" to "text/x-python",
        "smali" to "text/plain",
        "properties" to "text/plain",
        "png" to "image/png",
        "jpg" to "image/jpeg",
        "jpeg" to "image/jpeg",
        "gif" to "image/gif",
        "webp" to "image/webp",
        "bmp" to "image/bmp",
        "svg" to "image/svg+xml",
        "mp3" to "audio/mpeg",
        "wav" to "audio/wav",
        "ogg" to "audio/ogg",
        "m4a" to "audio/mp4",
        "flac" to "audio/flac",
        "lrc" to "text/plain",
        "mp4" to "video/mp4",
        "mkv" to "video/x-matroska",
        "webm" to "video/webm",
        "avi" to "video/x-msvideo",
        "pdf" to "application/pdf",
    )
}
