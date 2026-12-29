package com.estelle.apkexplorer.core

import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.util.zip.Deflater
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream

/**
 * ZIP 壓縮 / 解壓縮核心（APK 本身也是 ZIP，可直接拿來解）。
 *
 * 安全護欄：
 * - Zip Slip：entry 路徑正規化後必須落在目標資料夾內，越界 entry 跳過並記錄。
 * - Zip bomb：可設 entry 數與解壓後總大小上限，超過即中止（已寫出的檔案保留，
 *   由呼叫端決定是否清理）。
 * - 壓縮輸出先寫暫存檔再原子換名，失敗不留半截 zip；來源含輸出檔本身時自動略過。
 */
object ZipArchive {

    private const val BUFFER_SIZE = 64 * 1024

    data class ExtractResult(
        val destDir: File,
        val filesExtracted: Int,
        val dirsCreated: Int,
        val bytesWritten: Long,
        /** 被跳過的 entry（越界路徑、衝突 SKIP 等）與原因。 */
        val skipped: List<String>,
    )

    data class CompressResult(
        val zipFile: File,
        val entries: Int,
        val bytesWritten: Long,
        val sourceBytes: Long,
    )

    /** 是否為 ZIP 檔（PK 簽名；空 zip 與 spanned zip 也算）。 */
    fun isZipFile(file: File): Boolean {
        if (!file.isFile || file.length() < 4) return false
        val head = ByteArray(4)
        return try {
            FileInputStream(file).use { ins ->
                if (ins.read(head) < 4) return false
            }
            head[0] == 'P'.code.toByte() && head[1] == 'K'.code.toByte() &&
                ((head[2].toInt() == 3 && head[3].toInt() == 4) ||   // local file header
                    (head[2].toInt() == 5 && head[3].toInt() == 6) || // empty archive
                    (head[2].toInt() == 7 && head[3].toInt() == 8))   // spanned
        } catch (e: IOException) {
            false
        }
    }

    /** 列出 ZIP 內所有 entry（不解壓）。 */
    fun list(zipFile: File): List<ApkEntryInfo> {
        if (!zipFile.isFile) throw FileOperationException("檔案不存在：${zipFile.absolutePath}")
        try {
            ZipFile(zipFile).use { zip ->
                return zip.entries().toList().map { entry ->
                    ApkEntryInfo(
                        path = entry.name,
                        name = entry.name.trimEnd('/').substringAfterLast('/'),
                        isDirectory = entry.isDirectory,
                        size = entry.size,
                        compressedSize = entry.compressedSize,
                        method = entry.method,
                        crc = entry.crc,
                        timeMillis = entry.time,
                    )
                }
            }
        } catch (e: IOException) {
            throw FileOperationException("無法讀取 ZIP：${zipFile.name}（${e.message}）", e)
        }
    }

    /**
     * 解壓整個 ZIP 到 [destDir]（不存在會建立）。
     * [policy] 處理同名衝突；[maxEntries]/[maxTotalBytes] 為 zip bomb 上限。
     * 進度以 (已寫 bytes, entry 宣告總大小) 回報，總大小未知（-1）時第二參數為 -1。
     */
    fun extract(
        zipFile: File,
        destDir: File,
        policy: ConflictPolicy = ConflictPolicy.OVERWRITE,
        maxEntries: Int = 100_000,
        maxTotalBytes: Long = Long.MAX_VALUE,
        onProgress: ((writtenBytes: Long, totalBytes: Long) -> Unit)? = null,
        shouldCancel: () -> Boolean = { false },
    ): ExtractResult {
        if (!zipFile.isFile) throw FileOperationException("檔案不存在：${zipFile.absolutePath}")
        if (!destDir.exists() && !destDir.mkdirs()) {
            throw FileOperationException("無法建立目標資料夾：${destDir.absolutePath}")
        }
        if (!destDir.isDirectory) {
            throw FileOperationException("目標不是資料夾：${destDir.absolutePath}")
        }
        val destCanonical = destDir.canonicalPath
        val declaredTotal = try {
            list(zipFile).sumOf { it.size.coerceAtLeast(0) }
        } catch (e: FileOperationException) {
            -1L
        }

        var files = 0
        var dirs = 0
        var written = 0L
        var entryCount = 0
        val skipped = mutableListOf<String>()

        try {
            ZipInputStream(FileInputStream(zipFile).buffered()).use { zis ->
                while (true) {
                    if (shouldCancel()) throw FileOperationException("操作已取消")
                    val entry = zis.nextEntry ?: break
                    entryCount++
                    if (entryCount > maxEntries) {
                        throw FileOperationException(
                            "ZIP entry 數超過上限 $maxEntries，已中止解壓（疑似 zip bomb）"
                        )
                    }
                    val normalized = normalizeEntryPath(entry.name)
                    if (normalized == null) {
                        skipped += "${entry.name}（路徑越界，已跳過）"
                        zis.closeEntry()
                        continue
                    }
                    val target = File(destDir, normalized)
                    // Zip Slip 最終檢查：正規化後仍必須在目標資料夾內
                    val targetCanonical = target.canonicalPath
                    if (targetCanonical != destCanonical &&
                        !targetCanonical.startsWith(destCanonical + File.separator)
                    ) {
                        skipped += "${entry.name}（路徑越界，已跳過）"
                        zis.closeEntry()
                        continue
                    }
                    if (entry.isDirectory) {
                        if (!target.exists()) {
                            if (target.mkdirs()) dirs++
                        }
                        zis.closeEntry()
                        continue
                    }
                    val resolved = resolveExtractTarget(target, policy)
                    if (resolved == null) {
                        skipped += "${entry.name}（已存在，跳過）"
                        zis.closeEntry()
                        continue
                    }
                    resolved.parentFile?.let { parent ->
                        if (!parent.exists() && parent.mkdirs()) dirs++
                    }
                    if (resolved.exists() && policy == ConflictPolicy.OVERWRITE) {
                        FileOps.delete(resolved)
                    }
                    FileOutputStream(resolved).use { out ->
                        val buffer = ByteArray(BUFFER_SIZE)
                        while (true) {
                            if (shouldCancel()) throw FileOperationException("操作已取消")
                            val read = zis.read(buffer)
                            if (read < 0) break
                            written += read
                            if (written > maxTotalBytes) {
                                throw FileOperationException(
                                    "解壓總大小超過上限 ${ApkRepository.formatSize(maxTotalBytes)}，" +
                                        "已中止（疑似 zip bomb）"
                                )
                            }
                            out.write(buffer, 0, read)
                            onProgress?.invoke(written, declaredTotal)
                        }
                    }
                    if (entry.time > 0) resolved.setLastModified(entry.time)
                    files++
                    zis.closeEntry()
                }
            }
        } catch (e: FileOperationException) {
            throw e
        } catch (e: IOException) {
            throw FileOperationException("解壓失敗：${zipFile.name}（${e.message}）", e)
        }
        onProgress?.invoke(written, declaredTotal)
        return ExtractResult(destDir, files, dirs, written, skipped)
    }

    /** 只解出單一 entry 到 [destFile]。 */
    fun extractEntry(
        zipFile: File,
        entryPath: String,
        destFile: File,
        policy: ConflictPolicy = ConflictPolicy.OVERWRITE,
    ): File {
        if (!zipFile.isFile) throw FileOperationException("檔案不存在：${zipFile.absolutePath}")
        val target = when {
            !destFile.exists() -> destFile
            policy == ConflictPolicy.FAIL ->
                throw FileOperationException("已存在同名項目：${destFile.name}")
            policy == ConflictPolicy.SKIP -> return destFile
            policy == ConflictPolicy.RENAME -> {
                val parent = destFile.parentFile
                    ?: throw FileOperationException("無法取得上層資料夾：${destFile.absolutePath}")
                File(parent, FileOps.uniqueName(parent, destFile.name))
            }
            else -> destFile
        }
        try {
            ZipFile(zipFile).use { zip ->
                val entry = zip.getEntry(entryPath)
                    ?: throw FileOperationException("ZIP 內找不到：$entryPath")
                if (entry.isDirectory) {
                    throw FileOperationException("該 entry 是資料夾：$entryPath")
                }
                target.parentFile?.mkdirs()
                if (target.exists() && policy == ConflictPolicy.OVERWRITE) {
                    FileOps.delete(target)
                }
                zip.getInputStream(entry).use { ins ->
                    FileOutputStream(target).use { out -> ins.copyTo(out, BUFFER_SIZE) }
                }
                if (entry.time > 0) target.setLastModified(entry.time)
            }
        } catch (e: FileOperationException) {
            throw e
        } catch (e: IOException) {
            throw FileOperationException("解出 entry 失敗：$entryPath（${e.message}）", e)
        }
        return target
    }

    /**
     * 把 [sources]（檔案/資料夾混合，資料夾遞迴、空資料夾保留）壓成 ZIP。
     * [includeRootFolder]=true 時資料夾本身成為 zip 內頂層目錄，false 只壓其內容。
     * [level] 為 Deflater 壓縮等級（-1 預設、0 不壓縮、1 最快、9 最小）。
     * 輸出先寫暫存檔再原子換名；[zipFile] 已存在時依 [policy] 處理。
     */
    fun compress(
        sources: List<File>,
        zipFile: File,
        level: Int = Deflater.DEFAULT_COMPRESSION,
        includeRootFolder: Boolean = true,
        policy: ConflictPolicy = ConflictPolicy.FAIL,
        onProgress: ((compressedBytes: Long, totalBytes: Long) -> Unit)? = null,
        shouldCancel: () -> Boolean = { false },
    ): CompressResult {
        if (sources.isEmpty()) throw FileOperationException("沒有要壓縮的來源")
        if (level !in -1..9) throw FileOperationException("壓縮等級不合法：$level（-1～9）")
        sources.forEach {
            if (!it.exists()) throw FileOperationException("來源不存在：${it.absolutePath}")
        }
        val parent = zipFile.parentFile
            ?: throw FileOperationException("無法取得上層資料夾：${zipFile.absolutePath}")
        if (!parent.exists() && !parent.mkdirs()) {
            throw FileOperationException("無法建立資料夾：${parent.absolutePath}")
        }
        val output = when {
            !zipFile.exists() -> zipFile
            policy == ConflictPolicy.FAIL ->
                throw FileOperationException("已存在同名項目：${zipFile.name}")
            policy == ConflictPolicy.SKIP ->
                return CompressResult(zipFile, 0, 0, 0)
            policy == ConflictPolicy.RENAME ->
                File(parent, FileOps.uniqueName(parent, zipFile.name))
            else -> zipFile
        }

        val outputCanonical = output.canonicalPath
        val total = sources.sumOf { FileOps.totalSize(it) }
        var processed = 0L
        var entries = 0
        val usedNames = HashSet<String>()
        val tmp = File(parent, ".${output.name}.tmp-${System.nanoTime()}")

        try {
            ZipOutputStream(FileOutputStream(tmp).buffered()).use { zos ->
                zos.setLevel(level)
                for (source in sources) {
                    val baseName = when {
                        source.isDirectory && !includeRootFolder -> ""
                        else -> source.name
                    }
                    entries += writeSource(
                        zos, source, baseName,
                        setOf(outputCanonical, tmp.canonicalPath), usedNames, shouldCancel
                    ) { delta ->
                        processed += delta
                        onProgress?.invoke(processed, total)
                    }
                }
            }
            if (output.exists()) FileOps.delete(output)
            if (!tmp.renameTo(output)) {
                // 跨檔案系統退回複製
                FileInputStream(tmp).use { ins ->
                    FileOutputStream(output).use { out -> ins.copyTo(out, BUFFER_SIZE) }
                }
                tmp.delete()
            }
        } catch (e: FileOperationException) {
            tmp.delete()
            throw e
        } catch (e: IOException) {
            tmp.delete()
            throw FileOperationException("壓縮失敗：${output.name}（${e.message}）", e)
        }
        onProgress?.invoke(total, total)
        return CompressResult(output, entries, output.length(), total)
    }

    // ---- 內部 ----

    /** 正規化 entry 路徑；絕對路徑、磁碟代號、`..` 越界回 null。 */
    private fun normalizeEntryPath(raw: String): String? {
        var path = raw.replace('\\', '/')
        if (path.startsWith("/") || Regex("^[A-Za-z]:").containsMatchIn(path)) return null
        val parts = mutableListOf<String>()
        for (part in path.split('/')) {
            when (part) {
                "", "." -> Unit
                ".." -> {
                    if (parts.isEmpty()) return null
                    parts.removeAt(parts.lastIndex)
                }
                else -> parts += part
            }
        }
        if (parts.isEmpty()) return null
        path = parts.joinToString("/")
        return if (raw.endsWith("/") || raw.endsWith("\\")) "$path/" else path
    }

    private fun resolveExtractTarget(target: File, policy: ConflictPolicy): File? {
        if (!target.exists()) return target
        return when (policy) {
            ConflictPolicy.FAIL ->
                throw FileOperationException("已存在同名項目：${target.name}")
            ConflictPolicy.OVERWRITE -> target
            ConflictPolicy.SKIP -> null
            ConflictPolicy.RENAME -> {
                val parent = target.parentFile ?: return target
                File(parent, FileOps.uniqueName(parent, target.name))
            }
        }
    }

    /** 遞迴寫入一個來源，回傳寫入的 entry 數。 */
    private fun writeSource(
        zos: ZipOutputStream,
        source: File,
        entryName: String,
        excludedPaths: Set<String>,
        usedNames: MutableSet<String>,
        shouldCancel: () -> Boolean,
        onBytes: (Long) -> Unit,
    ): Int {
        if (shouldCancel()) throw FileOperationException("操作已取消")
        // 輸出 zip 本身在來源資料夾內時略過，避免自我包含
        if (source.isFile && source.canonicalPath in excludedPaths) return 0
        var count = 0
        if (source.isDirectory) {
            if (entryName.isNotEmpty()) {
                val dirEntry = entryName.trimEnd('/') + "/"
                if (usedNames.add(dirEntry)) {
                    val entry = ZipEntry(dirEntry)
                    entry.time = source.lastModified()
                    zos.putNextEntry(entry)
                    zos.closeEntry()
                    count++
                }
            }
            val children = source.listFiles()?.sortedBy { it.name.lowercase() }
                ?: throw FileOperationException("無法讀取資料夾：${source.absolutePath}")
            for (child in children) {
                val childName = if (entryName.isEmpty()) child.name
                else entryName.trimEnd('/') + "/" + child.name
                count += writeSource(
                    zos, child, childName, excludedPaths, usedNames, shouldCancel, onBytes
                )
            }
        } else {
            var name = entryName
            if (!usedNames.add(name)) {
                // 同名來源（不同資料夾選了同名檔）：自動編號避免 zip 內衝突
                val dot = name.lastIndexOf('.')
                val base = if (dot > 0) name.substring(0, dot) else name
                val ext = if (dot > 0) name.substring(dot) else ""
                var i = 1
                while (!usedNames.add("$base ($i)$ext")) i++
                name = "$base ($i)$ext"
            }
            val entry = ZipEntry(name)
            entry.time = source.lastModified()
            zos.putNextEntry(entry)
            FileInputStream(source).use { ins ->
                val buffer = ByteArray(BUFFER_SIZE)
                while (true) {
                    if (shouldCancel()) throw FileOperationException("操作已取消")
                    val read = ins.read(buffer)
                    if (read < 0) break
                    zos.write(buffer, 0, read)
                    onBytes(read.toLong())
                }
            }
            zos.closeEntry()
            count++
        }
        return count
    }
}
