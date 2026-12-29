package com.estelle.apkexplorer.core

import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream

/**
 * APK（ZIP 容器）讀取與匯出核心。
 *
 * 安全原則：
 * - 不把 entry 解壓到檔案系統路徑（避免 Zip Slip），一律串流讀取／寫出。
 * - 預覽與搜尋都有大小上限；匯出用串流，不整檔載入記憶體。
 * - 只分析使用者自己選取的檔案，不做任何簽名繞過或破解。
 */
object ApkRepository {

    const val MAX_APK_BYTES: Long = 2L * 1024 * 1024 * 1024
    const val DEFAULT_PREVIEW_BYTES: Int = 512 * 1024

    data class CopyResult(val file: File, val displayName: String, val bytes: Long)

    /** 把 SAF 選到的 Uri 串流複製到 cache，之後才能用 ZipFile 隨機存取。 */
    fun copyUriToCache(
        context: Context,
        uri: Uri,
        onProgress: ((copied: Long, total: Long) -> Unit)? = null,
    ): CopyResult {
        var displayName = "selected.apk"
        var total = -1L
        context.contentResolver.query(uri, null, null, null, null)?.use { c ->
            if (c.moveToFirst()) {
                val nameIdx = c.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                if (nameIdx >= 0) c.getString(nameIdx)?.let { displayName = it }
                val sizeIdx = c.getColumnIndex(OpenableColumns.SIZE)
                if (sizeIdx >= 0 && !c.isNull(sizeIdx)) total = c.getLong(sizeIdx)
            }
        }
        if (total > MAX_APK_BYTES) {
            throw ApkParseException("檔案太大（${formatSize(total)}），上限 ${formatSize(MAX_APK_BYTES)}")
        }
        val dir = File(context.cacheDir, "apk-explorer").apply { mkdirs() }
        // 清掉舊的暫存，避免 cache 無限長大。
        dir.listFiles()?.forEach { it.delete() }
        val safeName = displayName.replace(Regex("""[^\w.\-]"""), "_")
            .ifBlank { "selected.apk" }
        val out = File(dir, safeName)
        val input = context.contentResolver.openInputStream(uri)
            ?: throw ApkParseException("無法開啟所選檔案")
        var copied = 0L
        input.use { ins ->
            out.outputStream().buffered().use { os ->
                val buf = ByteArray(128 * 1024)
                while (true) {
                    val n = ins.read(buf)
                    if (n < 0) break
                    copied += n
                    if (copied > MAX_APK_BYTES) {
                        out.delete()
                        throw ApkParseException("檔案太大，超過 ${formatSize(MAX_APK_BYTES)} 上限")
                    }
                    os.write(buf, 0, n)
                    onProgress?.invoke(copied, total)
                }
            }
        }
        return CopyResult(out, displayName, copied)
    }

    /** 解析 APK 的 entry 清單；不是 ZIP 或缺關鍵檔案時給警告／錯誤。 */
    fun load(file: File, displayName: String = file.name): LoadedApk {
        if (!file.isFile) throw ApkParseException("檔案不存在：${file.name}")
        val entries = mutableListOf<ApkEntryInfo>()
        try {
            ZipFile(file).use { zip ->
                val en = zip.entries()
                while (en.hasMoreElements()) {
                    val e = en.nextElement()
                    entries += e.toInfo()
                }
            }
        } catch (e: IOException) {
            throw ApkParseException("不是有效的 APK/ZIP 檔案：${e.message}", e)
        }
        if (entries.isEmpty()) throw ApkParseException("APK 內沒有任何檔案")
        val warnings = mutableListOf<String>()
        if (entries.none { it.path == "AndroidManifest.xml" }) {
            warnings += "找不到 AndroidManifest.xml，可能不是 APK（或為 split/APKS 容器）"
        }
        if (entries.none { LoadedApk.DEX_NAME.matches(it.name) }) {
            warnings += "找不到 classes*.dex，可能是資源包或 split APK"
        }
        val nested = entries.count { !it.isDirectory && it.extension == "apk" }
        if (nested > 0) warnings += "內含 $nested 個巢狀 APK（APKS/XAPK 容器），請先取出 base.apk 再分析"
        return LoadedApk(file, displayName, entries.sortedBy { it.path }, warnings)
    }

    private fun ZipEntry.toInfo(): ApkEntryInfo {
        val cleanPath = name.replace('\\', '/').trimStart('/')
        return ApkEntryInfo(
            path = cleanPath,
            name = cleanPath.trimEnd('/').substringAfterLast('/'),
            isDirectory = isDirectory || cleanPath.endsWith("/"),
            size = size,
            compressedSize = compressedSize,
            method = method,
            crc = crc,
            timeMillis = time,
        )
    }

    data class EntryBytes(val bytes: ByteArray, val truncated: Boolean, val totalSize: Long)

    /** 讀取單一 entry，最多 maxBytes；超過時 truncated=true。 */
    fun readEntry(apk: LoadedApk, path: String, maxBytes: Int = DEFAULT_PREVIEW_BYTES): EntryBytes {
        ZipFile(apk.file).use { zip ->
            val entry = zip.getEntry(path)
                ?: throw ApkParseException("找不到檔案：$path")
            val total = entry.size
            zip.getInputStream(entry).use { ins ->
                val bytes = readCapped(ins, maxBytes)
                return EntryBytes(bytes, total > bytes.size, total)
            }
        }
    }

    fun readCapped(ins: InputStream, maxBytes: Int): ByteArray {
        val out = java.io.ByteArrayOutputStream(minOf(maxBytes, 64 * 1024))
        val buf = ByteArray(32 * 1024)
        var remaining = maxBytes
        while (remaining > 0) {
            val n = ins.read(buf, 0, minOf(buf.size, remaining))
            if (n < 0) break
            out.write(buf, 0, n)
            remaining -= n
        }
        return out.toByteArray()
    }

    /** 串流匯出單一 entry 到使用者選的位置（SAF OutputStream）。 */
    fun exportEntry(apk: LoadedApk, path: String, out: OutputStream): Long {
        ZipFile(apk.file).use { zip ->
            val entry = zip.getEntry(path) ?: throw ApkParseException("找不到檔案：$path")
            if (entry.isDirectory) throw ApkParseException("這是資料夾，請用匯出資料夾")
            zip.getInputStream(entry).use { ins ->
                return ins.copyTo(out.buffered())
            }
        }
    }

    /**
     * 把某目錄（或整個 APK，dir=""）重新打包成 ZIP 串流匯出。
     * entry 名稱正規化並拒絕 ../，避免匯出的 zip 帶路徑穿越。
     */
    fun exportFolderAsZip(
        apk: LoadedApk,
        dir: String,
        out: OutputStream,
        onProgress: ((done: Int, total: Int) -> Unit)? = null,
    ): Int {
        val prefix = if (dir.isEmpty()) "" else dir.trimEnd('/') + "/"
        val targets = apk.entries.filter {
            !it.isDirectory && it.path.startsWith(prefix)
        }
        var done = 0
        ZipFile(apk.file).use { zip ->
            ZipOutputStream(out.buffered()).use { zos ->
                for (info in targets) {
                    val safe = info.path.removePrefix(prefix)
                        .split('/').filter { it.isNotEmpty() && it != ".." && it != "." }
                        .joinToString("/")
                    if (safe.isEmpty()) continue
                    val entry = zip.getEntry(info.path) ?: continue
                    zos.putNextEntry(ZipEntry(safe))
                    zip.getInputStream(entry).use { it.copyTo(zos) }
                    zos.closeEntry()
                    done++
                    onProgress?.invoke(done, targets.size)
                }
            }
        }
        return done
    }

    fun writeText(text: String, out: OutputStream) {
        out.bufferedWriter(Charsets.UTF_8).use { it.write(text) }
    }

    fun formatSize(bytes: Long): String {
        if (bytes < 0) return "未知"
        if (bytes < 1024) return "$bytes B"
        val units = arrayOf("KB", "MB", "GB")
        var v = bytes / 1024.0
        var i = 0
        while (v >= 1024 && i < units.lastIndex) { v /= 1024; i++ }
        return String.format("%.1f %s", v, units[i])
    }

    /**
     * 文字預覽判斷：以實際編碼偵測/二進位簽名為準，副檔名只作輔助。
     * 舊版只要副檔名像文字就回 true，之後 UI 又硬用 UTF-8 解碼，
     * Big5/GB18030/UTF-16 與偽裝成 .txt 的二進位都會變亂碼。
     */
    fun looksLikeText(name: String, bytes: ByteArray): Boolean {
        if (bytes.isEmpty()) return true
        if (EncodingDetector.decodeTextOrNull(bytes, truncated = true) != null) return true
        val ext = name.substringAfterLast('.', "").lowercase()
        return ext in TEXT_EXTENSIONS && bytes.none { it == 0.toByte() }
    }

    val TEXT_EXTENSIONS = setOf(
        "txt", "xml", "json", "properties", "smali", "kt", "java", "md",
        "html", "htm", "css", "js", "ts", "csv", "yml", "yaml", "toml",
        "ini", "cfg", "conf", "sh", "py", "gradle", "pro", "version",
    )

    val IMAGE_EXTENSIONS = setOf("png", "jpg", "jpeg", "webp", "gif", "bmp")

    /** 十六進位檢視（預設前 4KB），給二進位檔案預覽用。 */
    fun hexDump(bytes: ByteArray, maxBytes: Int = 4096): String {
        val sb = StringBuilder()
        val limit = minOf(bytes.size, maxBytes)
        var offset = 0
        while (offset < limit) {
            sb.append(String.format("%08x  ", offset))
            val row = bytes.slice(offset until minOf(offset + 16, limit))
            for (i in 0 until 16) {
                if (i < row.size) sb.append(String.format("%02x ", row[i]))
                else sb.append("   ")
                if (i == 7) sb.append(' ')
            }
            sb.append(" |")
            for (b in row) {
                val c = b.toInt() and 0xFF
                sb.append(if (c in 32..126) c.toChar() else '.')
            }
            sb.append("|\n")
            offset += 16
        }
        if (bytes.size > limit) sb.append("…（僅顯示前 $limit bytes）\n")
        return sb.toString()
    }
}
