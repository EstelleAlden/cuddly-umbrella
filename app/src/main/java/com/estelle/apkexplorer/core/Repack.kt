package com.estelle.apkexplorer.core

import java.io.File
import java.io.OutputStream
import java.util.zip.CRC32
import java.util.zip.Deflater
import java.util.zip.ZipEntry
import java.util.zip.ZipFile

/**
 * APK 重打包一鍵流程核心（不含 UI）：
 * 解包（串流讀 entry，不落地解壓）-> 套用修改 -> 重新打包 -> 簽名 -> 驗證。
 *
 * 修改方式（[RepackOptions]）：
 * - replaceEntries：以新內容取代既有 entry（或新增）。
 * - addFiles：把本機檔案加進 APK 指定路徑。
 * - removeEntries：刪除 entry。
 * - arscReplacements：resources.arsc 字串池精確替換（走 ResourceEditor）。
 * - 簽名：給 [SigningKey] 就簽（v1，v2/v3 依引擎可用性），不給就產出未簽名包。
 *
 * 打包細節：
 * - 保留原 entry 的壓縮方式；resources.arsc 與 .so 強制 STORED
 *   （Android 需 mmap，壓縮的 arsc 會讓資源載入失敗/變慢）。
 * - 自寫 ZIP writer：STORED entry 資料偏移對齊（一般 4 bytes、.so 可選
 *   4096 page 對齊），等同 zipalign 的基本效果。
 * - 舊簽名檔（META-INF 下的 .SF/.RSA/MANIFEST.MF）一律剝除，簽名步驟重產。
 * - 輸出先寫暫存檔，成功才換名；任一步失敗不留半截成品。
 *
 * 誠實範圍：v2/v3 簽名仍依 ApkV2V3SigningEngine（預設不可用）；
 * 純 v1 包 targetSdk>=30 在 Android 11+ 裝不上，結果 warnings 會提醒。
 * 不做資源編譯（aapt2）、不改 AndroidManifest 結構。
 */
object ApkRepacker {

    data class RepackOptions(
        val replaceEntries: Map<String, ByteArray> = emptyMap(),
        /** APK 內路徑 -> 本機檔案。 */
        val addFiles: Map<String, File> = emptyMap(),
        val removeEntries: Set<String> = emptySet(),
        val arscReplacements: Map<String, String> = emptyMap(),
        val signingKey: SigningKey? = null,
        val signOptions: SignOptions = SignOptions(),
        val v2v3Engine: ApkV2V3SigningEngine = UnavailableV2V3Engine,
        /** .so STORED 對齊 bytes（4096 = page 對齊；0 表示只做 4 bytes）。 */
        val soAlignment: Int = 4096,
        val compressionLevel: Int = Deflater.DEFAULT_COMPRESSION,
    )

    enum class Stage { READ, MODIFY, PACK, SIGN, VERIFY, DONE }

    data class RepackResult(
        val outputFile: File,
        val entriesPacked: Int,
        val entriesReplaced: List<String>,
        val entriesAdded: List<String>,
        val entriesRemoved: List<String>,
        val arscReplacedCount: Int,
        val signed: Boolean,
        val schemesApplied: List<String>,
        val warnings: List<String>,
    ) {
        fun toReport(): String = buildString {
            appendLine("重打包完成：${outputFile.absolutePath}")
            appendLine("entry 數：$entriesPacked")
            if (entriesReplaced.isNotEmpty()) appendLine("取代：${entriesReplaced.joinToString()}")
            if (entriesAdded.isNotEmpty()) appendLine("新增：${entriesAdded.joinToString()}")
            if (entriesRemoved.isNotEmpty()) appendLine("刪除：${entriesRemoved.joinToString()}")
            if (arscReplacedCount > 0) appendLine("arsc 字串替換：$arscReplacedCount 處")
            appendLine(if (signed) "簽名：${schemesApplied.joinToString()}" else "簽名：未簽名")
            warnings.forEach { appendLine("警告：$it") }
        }.trimEnd()
    }

    class RepackException(message: String, cause: Throwable? = null) : Exception(message, cause)

    /**
     * 一鍵重打包。[onStage] 回報階段；[isCancelled] 回 true 時中止並丟例外，
     * 不產出成品。
     */
    fun repack(
        inputApk: File,
        outputApk: File,
        options: RepackOptions = RepackOptions(),
        onStage: (Stage) -> Unit = {},
        isCancelled: () -> Boolean = { false },
    ): RepackResult {
        if (!inputApk.isFile) throw RepackException("輸入 APK 不存在：${inputApk.absolutePath}")
        if (inputApk.canonicalPath == outputApk.canonicalPath) {
            throw RepackException("輸出不可與輸入同檔，請另存新檔")
        }
        fun checkCancelled() {
            if (isCancelled()) throw RepackException("使用者取消重打包")
        }
        val warnings = ArrayList<String>()
        val replaced = ArrayList<String>()
        val added = ArrayList<String>()
        val removed = ArrayList<String>()
        var arscReplaced = 0

        onStage(Stage.READ)
        // 讀原 entry 清單與壓縮方式
        data class Original(val name: String, val method: Int, val time: Long)
        val originals = ArrayList<Original>()
        ZipFile(inputApk).use { zip ->
            val entries = zip.entries()
            while (entries.hasMoreElements()) {
                val e = entries.nextElement()
                originals += Original(e.name, e.method, e.time)
            }
        }
        if (originals.none { it.name == "AndroidManifest.xml" }) {
            warnings += "輸入檔沒有 AndroidManifest.xml，可能不是 APK"
        }

        onStage(Stage.MODIFY)
        checkCancelled()
        // 決定最終 entry 集合：name -> 內容來源
        val finalEntries = LinkedHashMap<String, EntrySource>()
        for (original in originals) {
            if (original.name.endsWith("/")) continue // 目錄 entry 不需要
            if (ApkSignerCore.isSignatureFile(original.name)) continue // 舊簽名剝除
            if (original.name in options.removeEntries) {
                removed += original.name
                continue
            }
            finalEntries[original.name] = EntrySource.FromOriginal(original.method, original.time)
        }
        for ((path, bytes) in options.replaceEntries) {
            validateEntryPath(path)
            if (path in finalEntries) replaced += path else added += path
            finalEntries[path] = EntrySource.FromBytes(bytes)
        }
        for ((path, file) in options.addFiles) {
            validateEntryPath(path)
            if (!file.isFile) throw RepackException("要加入的檔案不存在：${file.absolutePath}")
            if (path in finalEntries) replaced += path else added += path
            finalEntries[path] = EntrySource.FromFile(file)
        }
        for (path in options.removeEntries) {
            if (path !in removed && originals.none { it.name == path }) {
                warnings += "要刪除的 entry 不存在，已略過：$path"
            }
        }

        onStage(Stage.PACK)
        outputApk.parentFile?.mkdirs()
        val unsignedTemp = File.createTempFile("apkexplorer-repack-", ".apk", outputApk.parentFile)
        try {
            ZipFile(inputApk).use { zip ->
                AlignedZipWriter(unsignedTemp.outputStream(), options.compressionLevel).use { writer ->
                    for ((name, source) in finalEntries) {
                        checkCancelled()
                        var bytes: ByteArray = when (source) {
                            is EntrySource.FromOriginal -> {
                                val entry = zip.getEntry(name)
                                    ?: throw RepackException("讀不到原 entry：$name")
                                zip.getInputStream(entry).use { it.readBytes() }
                            }
                            is EntrySource.FromBytes -> source.bytes
                            is EntrySource.FromFile -> source.file.readBytes()
                        }
                        if (name == "resources.arsc" && options.arscReplacements.isNotEmpty()) {
                            val result = ResourceEditor.replaceStrings(bytes, options.arscReplacements)
                            bytes = result.bytes
                            arscReplaced = result.replacedCount
                            if (result.notFound.isNotEmpty()) {
                                warnings += "arsc 找不到要替換的字串：${result.notFound.joinToString()}"
                            }
                        }
                        val method = decideMethod(name, source)
                        val alignment = when {
                            method != ZipEntry.STORED -> 1
                            name.endsWith(".so") && options.soAlignment > 0 -> options.soAlignment
                            else -> 4
                        }
                        writer.writeEntry(name, bytes, method, alignment)
                    }
                }
            }
            if (options.arscReplacements.isNotEmpty() && "resources.arsc" !in finalEntries) {
                warnings += "APK 內沒有 resources.arsc，字串替換未套用"
            }

            val key = options.signingKey
            var schemes = emptyList<String>()
            if (key != null) {
                onStage(Stage.SIGN)
                checkCancelled()
                val signResult = ApkSignerCore.sign(
                    unsignedTemp, outputApk, key, options.signOptions, options.v2v3Engine,
                )
                schemes = signResult.schemesApplied
                warnings += signResult.warnings

                onStage(Stage.VERIFY)
                val verification = ApkSignatureVerifier.verify(outputApk)
                if (!verification.v1Verified || verification.hasErrors) {
                    warnings += "簽名後自我驗證未通過：${verification.errors.joinToString("；")}"
                }
            } else {
                moveReplacing(unsignedTemp, outputApk)
                warnings += "未簽名：安裝前需先簽名（自定義簽名或 debug 簽名）"
            }
            onStage(Stage.DONE)
            return RepackResult(
                outputFile = outputApk,
                entriesPacked = finalEntries.size,
                entriesReplaced = replaced,
                entriesAdded = added,
                entriesRemoved = removed,
                arscReplacedCount = arscReplaced,
                signed = key != null,
                schemesApplied = schemes,
                warnings = warnings,
            )
        } finally {
            unsignedTemp.delete()
        }
    }

    private sealed class EntrySource {
        data class FromOriginal(val method: Int, val time: Long) : EntrySource()
        data class FromBytes(val bytes: ByteArray) : EntrySource()
        data class FromFile(val file: File) : EntrySource()
    }

    private fun decideMethod(name: String, source: EntrySource): Int {
        // arsc 與 .so 必須 STORED（mmap）；其餘保留原方式，新 entry 用 DEFLATED。
        if (name == "resources.arsc" || name.endsWith(".so")) return ZipEntry.STORED
        return when (source) {
            is EntrySource.FromOriginal ->
                if (source.method == ZipEntry.STORED) ZipEntry.STORED else ZipEntry.DEFLATED
            else -> ZipEntry.DEFLATED
        }
    }

    private fun validateEntryPath(path: String) {
        require(path.isNotBlank() && !path.startsWith("/") && !path.contains("..")) {
            "entry 路徑不合法：$path"
        }
    }

    private fun moveReplacing(from: File, to: File) {
        if (to.exists()) to.delete()
        if (!from.renameTo(to)) {
            from.copyTo(to, overwrite = true)
            from.delete()
        }
    }
}

/**
 * 支援 STORED 對齊的 ZIP writer（zipalign 基本效果）。
 * DEFLATED entry 用 raw deflate；不寫 data descriptor，大小/CRC 先算好。
 */
internal class AlignedZipWriter(
    private val out: OutputStream,
    private val compressionLevel: Int,
) : java.io.Closeable {

    private data class Central(
        val nameBytes: ByteArray,
        val method: Int,
        val crc: Long,
        val compressedSize: Long,
        val size: Long,
        val localHeaderOffset: Long,
    )

    private val centrals = ArrayList<Central>()
    private var offset = 0L
    private var closed = false

    fun writeEntry(name: String, bytes: ByteArray, method: Int, alignment: Int) {
        check(!closed) { "writer 已關閉" }
        val nameBytes = name.toByteArray(Charsets.UTF_8)
        val crc = CRC32().apply { update(bytes) }.value
        val stored = method == ZipEntry.STORED
        val payload = if (stored) bytes else deflate(bytes)
        val actualMethod = if (stored) ZipEntry.STORED else ZipEntry.DEFLATED

        // local header 30 bytes + name + extra；extra 補齊讓資料偏移對齊
        val headerSize = 30 + nameBytes.size
        val extraSize = if (alignment > 1) {
            val dataOffset = offset + headerSize
            val pad = ((alignment - (dataOffset % alignment)) % alignment).toInt()
            // extra field 至少 4 bytes（id+size），不足時多繞一圈對齊
            when {
                pad == 0 -> 0
                pad < 4 -> pad + alignment
                else -> pad
            }
        } else 0

        val localOffset = offset
        writeInt32(0x04034b50) // local file header signature
        writeShort(20) // version needed
        writeShort(0x0800) // flags: UTF-8 檔名
        writeShort(actualMethod)
        writeShort(0) // mod time
        writeShort(0x21) // mod date 1980-01-01
        writeInt32(crc.toInt())
        writeInt32(payload.size)
        writeInt32(bytes.size)
        writeShort(nameBytes.size)
        writeShort(extraSize)
        write(nameBytes)
        if (extraSize > 0) {
            // alignment extra field id 0xd935（zipalign 用），內容全零
            writeShort(0xd935)
            writeShort(extraSize - 4)
            repeat(extraSize - 4) { writeByte(0) }
        }
        write(payload)
        centrals += Central(
            nameBytes, actualMethod, crc, payload.size.toLong(),
            bytes.size.toLong(), localOffset,
        )
    }

    override fun close() {
        if (closed) return
        closed = true
        val centralStart = offset
        for (c in centrals) {
            writeInt32(0x02014b50) // central directory signature
            writeShort(20) // version made by
            writeShort(20) // version needed
            writeShort(0x0800)
            writeShort(c.method)
            writeShort(0)
            writeShort(0x21)
            writeInt32(c.crc.toInt())
            writeInt32(c.compressedSize.toInt())
            writeInt32(c.size.toInt())
            writeShort(c.nameBytes.size)
            writeShort(0) // extra
            writeShort(0) // comment
            writeShort(0) // disk number
            writeShort(0) // internal attrs
            writeInt32(0) // external attrs
            writeInt32(c.localHeaderOffset.toInt())
            write(c.nameBytes)
        }
        val centralSize = offset - centralStart
        writeInt32(0x06054b50) // end of central directory
        writeShort(0); writeShort(0)
        writeShort(centrals.size); writeShort(centrals.size)
        writeInt32(centralSize.toInt())
        writeInt32(centralStart.toInt())
        writeShort(0) // comment length
        out.flush()
        out.close()
    }

    private fun deflate(bytes: ByteArray): ByteArray {
        val deflater = Deflater(compressionLevel, true)
        try {
            deflater.setInput(bytes)
            deflater.finish()
            val buffer = ByteArray(maxOf(1024, bytes.size / 2))
            val result = java.io.ByteArrayOutputStream()
            while (!deflater.finished()) {
                val n = deflater.deflate(buffer)
                if (n > 0) result.write(buffer, 0, n)
            }
            return result.toByteArray()
        } finally {
            deflater.end()
        }
    }

    private fun writeByte(v: Int) {
        out.write(v and 0xFF); offset++
    }

    private fun write(bytes: ByteArray) {
        out.write(bytes); offset += bytes.size
    }

    private fun writeShort(v: Int) {
        writeByte(v); writeByte(v shr 8)
    }

    private fun writeInt32(v: Int) {
        writeByte(v); writeByte(v shr 8); writeByte(v shr 16); writeByte(v shr 24)
    }
}
