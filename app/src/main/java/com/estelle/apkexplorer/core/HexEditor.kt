package com.estelle.apkexplorer.core

import java.io.File

/**
 * 十六進位編輯器核心：byte 文件模型（不含 UI）。
 *
 * - 列檢視：偏移 / hex / ASCII 三欄，[row] 逐列取，UI 虛擬捲動用。
 * - 編輯：改 byte、改 nibble（半 byte）、插入、刪除、覆寫寫入。
 * - 搜尋：hex pattern 支援 `??` 萬用（例 "DE AD ?? EF"）、ASCII 字串搜尋。
 * - undo/redo 快照（上限步數）、修改區間追蹤、存檔（原子換名）。
 *
 * 記憶體模型：整檔載入，預設上限 256MB；更大的檔案請分段處理（SO 編輯走
 * SoEditor 的修補模式）。插入/刪除會位移後面所有偏移，呼叫端需留意。
 */
class HexDocument private constructor(
    private var data: ByteArray,
    val sourceFile: File?,
    private val maxUndo: Int,
) {
    val size: Int get() = data.size
    var isModified: Boolean = false
        private set

    private val undoStack = ArrayDeque<ByteArray>()
    private val redoStack = ArrayDeque<ByteArray>()

    /** 自開啟/存檔以來改過的偏移區間（合併後），供 UI 標色。 */
    private val modifiedRanges = ArrayList<IntRange>()

    companion object {
        const val DEFAULT_MAX_BYTES = 256 * 1024 * 1024
        const val DEFAULT_BYTES_PER_ROW = 16

        fun fromBytes(bytes: ByteArray, maxUndo: Int = 100): HexDocument =
            HexDocument(bytes.copyOf(), null, maxUndo)

        fun open(file: File, maxBytes: Int = DEFAULT_MAX_BYTES, maxUndo: Int = 100): HexDocument {
            if (!file.isFile) throw IllegalArgumentException("檔案不存在：${file.absolutePath}")
            if (file.length() > maxBytes) {
                throw IllegalArgumentException(
                    "檔案 ${file.length()} bytes 超過十六進位編輯上限 $maxBytes",
                )
            }
            return HexDocument(file.readBytes(), file, maxUndo)
        }

        /** "DE AD ?? EF" / "deadbeef" -> pattern，null 表示萬用 byte。 */
        fun parseHexPattern(text: String): List<Int?> {
            val cleaned = text.replace(Regex("[\\s,;:_-]"), "")
            require(cleaned.isNotEmpty() && cleaned.length % 2 == 0) {
                "hex pattern 需為偶數個字元：$text"
            }
            return cleaned.chunked(2).map { pair ->
                if (pair == "??") null
                else pair.toIntOrNull(16)
                    ?: throw IllegalArgumentException("hex pattern 含非法字元：$pair")
            }
        }
    }

    // ------------------------------------------------------------ 檢視

    fun byteAt(offset: Int): Int {
        require(offset in data.indices) { "偏移超出範圍：$offset（大小 $size）" }
        return data[offset].toInt() and 0xFF
    }

    fun bytesAt(offset: Int, length: Int): ByteArray {
        require(offset >= 0 && length >= 0 && offset + length <= size) {
            "讀取範圍超出：$offset+$length（大小 $size）"
        }
        return data.copyOfRange(offset, offset + length)
    }

    fun rowCount(bytesPerRow: Int = DEFAULT_BYTES_PER_ROW): Int =
        if (size == 0) 0 else (size + bytesPerRow - 1) / bytesPerRow

    data class HexRow(
        val offset: Int,
        val hex: String,
        val ascii: String,
        val bytes: ByteArray,
    )

    /** 第 [rowIndex] 列（0-based）：偏移、hex 欄（中間加寬間隔）、ASCII 欄。 */
    fun row(rowIndex: Int, bytesPerRow: Int = DEFAULT_BYTES_PER_ROW): HexRow {
        val offset = rowIndex * bytesPerRow
        require(offset in 0 until maxOf(size, 1)) { "列超出範圍：$rowIndex" }
        val slice = data.copyOfRange(offset, minOf(offset + bytesPerRow, size))
        val hex = buildString {
            for (i in 0 until bytesPerRow) {
                if (i > 0) append(if (i % 8 == 0) "  " else " ")
                if (i < slice.size) append("%02X".format(slice[i].toInt() and 0xFF))
                else append("  ")
            }
        }
        val ascii = slice.map { b ->
            val v = b.toInt() and 0xFF
            if (v in 0x20..0x7E) v.toChar() else '.'
        }.joinToString("")
        return HexRow(offset, hex, ascii, slice)
    }

    /** 整段 hex dump 文字（偏移 + hex + ASCII），大檔請用 [row] 分頁。 */
    fun dump(fromOffset: Int = 0, maxBytes: Int = 4096, bytesPerRow: Int = DEFAULT_BYTES_PER_ROW): String {
        val end = minOf(size, fromOffset + maxBytes)
        val sb = StringBuilder()
        var offset = fromOffset
        while (offset < end) {
            val r = row(offset / bytesPerRow, bytesPerRow)
            sb.append("%08X  %s  |%s|\n".format(r.offset, r.hex, r.ascii))
            offset += bytesPerRow
        }
        return sb.toString()
    }

    fun modifiedRanges(): List<IntRange> = modifiedRanges.toList()

    fun isModifiedAt(offset: Int): Boolean = modifiedRanges.any { offset in it }

    // ------------------------------------------------------------ 編輯

    private fun snapshot() {
        undoStack.addLast(data.copyOf())
        while (undoStack.size > maxUndo) undoStack.removeFirst()
        redoStack.clear()
    }

    private fun markModified(offset: Int, length: Int) {
        isModified = true
        if (length <= 0) return
        modifiedRanges += offset until offset + length
        modifiedRanges.sortBy { it.first }
        // 合併相鄰/重疊區間
        val merged = ArrayList<IntRange>()
        for (r in modifiedRanges) {
            val last = merged.lastOrNull()
            if (last != null && r.first <= last.last + 1) {
                merged[merged.lastIndex] = last.first..maxOf(last.last, r.last)
            } else merged += r
        }
        modifiedRanges.clear(); modifiedRanges.addAll(merged)
    }

    fun setByte(offset: Int, value: Int) {
        require(offset in data.indices) { "偏移超出範圍：$offset（大小 $size）" }
        require(value in 0..255) { "byte 值需 0..255：$value" }
        if ((data[offset].toInt() and 0xFF) == value) return
        snapshot()
        data[offset] = value.toByte()
        markModified(offset, 1)
    }

    /** 改半個 byte：[high] true 改高 nibble，false 改低 nibble。 */
    fun setNibble(offset: Int, high: Boolean, nibble: Int) {
        require(nibble in 0..15) { "nibble 需 0..15：$nibble" }
        val current = byteAt(offset)
        val updated = if (high) (nibble shl 4) or (current and 0x0F)
        else (current and 0xF0) or nibble
        setByte(offset, updated)
    }

    /** 覆寫寫入（不改變大小）；超出尾端丟例外，請改用 [insert]。 */
    fun write(offset: Int, bytes: ByteArray) {
        require(offset >= 0 && offset + bytes.size <= size) {
            "寫入範圍超出：$offset+${bytes.size}（大小 $size）"
        }
        if (bytes.isEmpty()) return
        snapshot()
        bytes.copyInto(data, offset)
        markModified(offset, bytes.size)
    }

    /** 在 [offset] 插入 bytes（offset 可等於 size 表示附加在尾端）。 */
    fun insert(offset: Int, bytes: ByteArray) {
        require(offset in 0..size) { "插入偏移超出範圍：$offset（大小 $size）" }
        if (bytes.isEmpty()) return
        snapshot()
        data = data.copyOfRange(0, offset) + bytes + data.copyOfRange(offset, size)
        markModified(offset, bytes.size)
    }

    fun delete(offset: Int, length: Int) {
        require(offset >= 0 && length >= 0 && offset + length <= size) {
            "刪除範圍超出：$offset+$length（大小 $size）"
        }
        if (length == 0) return
        snapshot()
        data = data.copyOfRange(0, offset) + data.copyOfRange(offset + length, size)
        isModified = true
    }

    /** 填滿區間（例：NOP 填充、清零）。 */
    fun fill(offset: Int, length: Int, value: Int) {
        require(value in 0..255) { "byte 值需 0..255：$value" }
        write(offset, ByteArray(length) { value.toByte() })
    }

    // ------------------------------------------------------------ 搜尋取代

    /** 搜尋 hex pattern（支援 ?? 萬用），回傳所有命中偏移。 */
    fun searchHex(patternText: String, fromOffset: Int = 0): List<Int> {
        val pattern = parseHexPattern(patternText)
        return searchPattern(pattern, fromOffset)
    }

    fun searchBytes(needle: ByteArray, fromOffset: Int = 0): List<Int> =
        searchPattern(needle.map { it.toInt() and 0xFF }, fromOffset)

    fun searchText(text: String, charset: java.nio.charset.Charset = Charsets.UTF_8): List<Int> =
        searchBytes(text.toByteArray(charset))

    private fun searchPattern(pattern: List<Int?>, fromOffset: Int): List<Int> {
        if (pattern.isEmpty() || pattern.size > size) return emptyList()
        val hits = ArrayList<Int>()
        var i = maxOf(0, fromOffset)
        val last = size - pattern.size
        while (i <= last) {
            var matched = true
            for (j in pattern.indices) {
                val p = pattern[j]
                if (p != null && (data[i + j].toInt() and 0xFF) != p) {
                    matched = false; break
                }
            }
            if (matched) {
                hits += i
                i += pattern.size
            } else i++
        }
        return hits
    }

    /**
     * 全部取代（同長度）：pattern 與 replacement 長度必須相同，
     * 萬用位置保留原 byte。回傳取代次數。
     */
    fun replaceHex(patternText: String, replacementText: String): Int {
        val pattern = parseHexPattern(patternText)
        val replacement = parseHexPattern(replacementText)
        require(pattern.size == replacement.size) {
            "取代需同長度：pattern ${pattern.size} bytes、replacement ${replacement.size} bytes"
        }
        val hits = searchPattern(pattern, 0)
        if (hits.isEmpty()) return 0
        snapshot()
        for (hit in hits) {
            for (j in replacement.indices) {
                val r = replacement[j]
                if (r != null) data[hit + j] = r.toByte()
            }
            markModified(hit, pattern.size)
        }
        return hits.size
    }

    // ------------------------------------------------------------ undo / 存檔

    fun canUndo(): Boolean = undoStack.isNotEmpty()
    fun canRedo(): Boolean = redoStack.isNotEmpty()

    fun undo(): Boolean {
        if (undoStack.isEmpty()) return false
        redoStack.addLast(data.copyOf())
        data = undoStack.removeLast()
        isModified = true
        return true
    }

    fun redo(): Boolean {
        if (redoStack.isEmpty()) return false
        undoStack.addLast(data.copyOf())
        data = redoStack.removeLast()
        isModified = true
        return true
    }

    fun toByteArray(): ByteArray = data.copyOf()

    /** 存到 [target]（暫存檔 + 原子換名）；存檔後清除修改標記。 */
    fun saveTo(target: File) {
        target.parentFile?.mkdirs()
        val tmp = File(target.parentFile, target.name + ".tmp-hex")
        tmp.writeBytes(data)
        if (target.exists()) target.delete()
        if (!tmp.renameTo(target)) {
            tmp.copyTo(target, overwrite = true)
            tmp.delete()
        }
        isModified = false
        modifiedRanges.clear()
    }

    fun save() {
        val file = sourceFile
            ?: throw IllegalStateException("此文件不是從檔案開啟，請用 saveTo 指定目標")
        saveTo(file)
    }
}
