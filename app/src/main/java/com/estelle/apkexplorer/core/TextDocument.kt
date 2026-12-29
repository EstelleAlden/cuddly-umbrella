package com.estelle.apkexplorer.core

import java.io.File
import java.nio.ByteBuffer
import java.nio.charset.Charset
import java.nio.charset.CodingErrorAction

/** 文檔編輯器核心：編碼偵測、行號模型、搜尋取代、讀寫。純 JVM、無 UI。 */

enum class LineEnding(val text: String) { LF("\n"), CRLF("\r\n"), CR("\r") }

data class DetectedEncoding(val charset: Charset, val hasBom: Boolean, val confidence: String)

data class TextMatch(
    val line: Int,          // 0-based 行號
    val column: Int,        // 0-based 欄（字元）
    val offset: Int,        // 全文 char offset
    val length: Int,
    val text: String,
)

object EncodingDetector {
    private val BOMS = listOf(
        byteArrayOf(0x00, 0x00, 0xFE.toByte(), 0xFF.toByte()) to "UTF-32BE",
        byteArrayOf(0xFF.toByte(), 0xFE.toByte(), 0x00, 0x00) to "UTF-32LE",
        byteArrayOf(0xEF.toByte(), 0xBB.toByte(), 0xBF.toByte()) to "UTF-8",
        byteArrayOf(0xFE.toByte(), 0xFF.toByte()) to "UTF-16BE",
        byteArrayOf(0xFF.toByte(), 0xFE.toByte()) to "UTF-16LE",
    )

    fun bomLength(bytes: ByteArray, charsetName: String): Int =
        BOMS.firstOrNull { it.second == charsetName && startsWith(bytes, it.first) }?.first?.size ?: 0

    private fun startsWith(bytes: ByteArray, prefix: ByteArray): Boolean =
        bytes.size >= prefix.size && prefix.indices.all { bytes[it] == prefix[it] }

    fun detect(bytes: ByteArray): DetectedEncoding {
        for ((bom, name) in BOMS) if (startsWith(bytes, bom))
            return DetectedEncoding(Charset.forName(name), true, "bom")
        if (bytes.isEmpty()) return DetectedEncoding(Charsets.UTF_8, false, "empty")
        // 無 BOM 的 UTF-16：NUL 分佈啟發式
        val sample = minOf(bytes.size, 4096)
        var nulEven = 0; var nulOdd = 0
        for (i in 0 until sample) if (bytes[i] == 0.toByte()) {
            if (i % 2 == 0) nulEven++ else nulOdd++
        }
        if (nulOdd > sample / 8 && nulEven == 0)
            return DetectedEncoding(Charsets.UTF_16LE, false, "nul-heuristic")
        if (nulEven > sample / 8 && nulOdd == 0)
            return DetectedEncoding(Charsets.UTF_16BE, false, "nul-heuristic")
        if (isValidUtf8(bytes)) return DetectedEncoding(Charsets.UTF_8, false, "utf8-valid")
        // 中文舊編碼：以嚴格解碼 + 常見字元評分在 Big5 / GB18030 間選
        val big5 = score(bytes, "Big5"); val gb = score(bytes, "GB18030")
        return when {
            big5 == null && gb == null ->
                DetectedEncoding(Charset.forName("windows-1252"), false, "fallback")
            gb == null || (big5 != null && big5 >= gb) ->
                DetectedEncoding(Charset.forName("Big5"), false, "cjk-heuristic")
            else -> DetectedEncoding(Charset.forName("GB18030"), false, "cjk-heuristic")
        }
    }

    fun isValidUtf8(bytes: ByteArray): Boolean = try {
        Charsets.UTF_8.newDecoder()
            .onMalformedInput(CodingErrorAction.REPORT)
            .onUnmappableCharacter(CodingErrorAction.REPORT)
            .decode(ByteBuffer.wrap(bytes)); true
    } catch (e: Exception) { false }

    private fun score(bytes: ByteArray, name: String): Int? = try {
        val text = Charset.forName(name).newDecoder()
            .onMalformedInput(CodingErrorAction.REPORT)
            .onUnmappableCharacter(CodingErrorAction.REPORT)
            .decode(ByteBuffer.wrap(bytes)).toString()
        // 常見繁/簡字元命中越多越可信；控制字元扣分
        val common = "的了是不我有和人這中大為上個國以要他時來用們生到作地於出就分對成會可主發年動同工也能下過子說產種面而方後多定行學法所民得經十三之進著等部度家電力裡如水化高自二理起小物現實加量都兩體制機當使點從業本去把性好應開它合還因由其些然前外天政四日那社義事平形相全表間樣與關各重新線內數正心反你明看原又麼利比或但質氣第向道命此變條只沒結解問意建月公無系軍很情者最立代想已通並提直題黨程展五果料象員革位入常文總次品式活設及管特件長求老頭基資邊流路級少圖山統接知較將組見計別她手角期根論運農指幾九區強放決西被幹做必戰先回則任取據處隊南給色光門即保治北造百規熱領七海口東導器壓志世金增爭濟階油思術極交受聯什認六共權收證改清己美再采轉更單風切打白教速花帶安場身車例真務具萬每目至達走積示議聲報鬥完類八離華名確才科張信馬節話米整空元況今集溫傳土許步群廣石記需段研界拉林律叫且究觀越織裝影算低持音眾書布復容兒須際商非驗連斷深難近礦千周委素技備半辦青省列習響約支般史感勞便團往酸歷市克何除消構府稱太準精值號率族維劃選標寫存候毛親快效斯院查江型眼王按格養易置派層片始卻專狀育廠京識適屬圓包火住調滿縣局照參紅細引聽該鐵價嚴"
        text.count { it in common } * 2 - text.count { it.code < 0x20 && it !in "\n\r\t" } * 5
    } catch (e: Exception) { null }

    fun decode(bytes: ByteArray, detected: DetectedEncoding = detect(bytes)): String {
        val skip = if (detected.hasBom) bomLength(bytes, detected.charset.name()) else 0
        return String(bytes, skip, bytes.size - skip, detected.charset)
    }

    fun encode(text: String, charset: Charset, withBom: Boolean): ByteArray {
        val body = text.toByteArray(charset)
        if (!withBom) return body
        val bom = BOMS.firstOrNull { it.second == charset.name() }?.first ?: return body
        return bom + body
    }
}

/**
 * 行號模型文件：以行清單保存（不含換行符），另記換行風格/結尾換行/編碼，
 * 存檔時原樣還原。提供行編輯、搜尋取代、undo/redo（快照式，上限 100 步）。
 */
class TextDocument private constructor(
    initialLines: List<String>,
    var charset: Charset,
    var hasBom: Boolean,
    var lineEnding: LineEnding,
    var endsWithNewline: Boolean,
) {
    private val lines = initialLines.toMutableList().ifEmpty { mutableListOf("") }
    private val undoStack = ArrayDeque<List<String>>()
    private val redoStack = ArrayDeque<List<String>>()
    var isModified: Boolean = false; private set

    val lineCount: Int get() = lines.size
    val charCount: Int get() = lines.sumOf { it.length } + (lines.size - 1).coerceAtLeast(0)

    fun line(index: Int): String {
        require(index in lines.indices) { "行號超出範圍: $index / ${lines.size}" }
        return lines[index]
    }
    fun allLines(): List<String> = lines.toList()
    /** 行號欄文字（1-based），供 UI 直接顯示。 */
    fun lineNumbers(): List<Int> = (1..lines.size).toList()
    fun text(): String = lines.joinToString(lineEnding.text) +
        if (endsWithNewline && lines.isNotEmpty()) lineEnding.text else ""

    private fun snapshot() {
        undoStack.addLast(lines.toList())
        if (undoStack.size > 100) undoStack.removeFirst()
        redoStack.clear()
        isModified = true
    }
    fun undo(): Boolean {
        if (undoStack.isEmpty()) return false
        redoStack.addLast(lines.toList())
        val prev = undoStack.removeLast()
        lines.clear(); lines.addAll(prev); isModified = true; return true
    }
    fun redo(): Boolean {
        if (redoStack.isEmpty()) return false
        undoStack.addLast(lines.toList())
        val next = redoStack.removeLast()
        lines.clear(); lines.addAll(next); isModified = true; return true
    }

    fun setLine(index: Int, content: String) {
        require(index in lines.indices) { "行號超出範圍" }
        require('\n' !in content && '\r' !in content) { "單行內容不可含換行；請用 insertLines" }
        snapshot(); lines[index] = content
    }
    fun insertLines(at: Int, contents: List<String>) {
        require(at in 0..lines.size) { "插入位置超出範圍" }
        contents.forEach { require('\n' !in it && '\r' !in it) { "單行內容不可含換行" } }
        if (contents.isEmpty()) return
        snapshot(); lines.addAll(at, contents)
    }
    fun deleteLines(from: Int, count: Int) {
        require(from in lines.indices && count > 0 && from + count <= lines.size) { "刪除範圍超出" }
        snapshot(); repeat(count) { lines.removeAt(from) }
        if (lines.isEmpty()) lines += ""
    }
    /** 在 (line, column) 插入可含換行的文字，回傳插入後游標位置 (line, column)。 */
    fun insertText(line: Int, column: Int, insert: String): Pair<Int, Int> {
        require(line in lines.indices) { "行號超出範圍" }
        val cur = lines[line]
        require(column in 0..cur.length) { "欄位超出範圍" }
        snapshot()
        val parts = insert.replace("\r\n", "\n").replace('\r', '\n').split('\n')
        if (parts.size == 1) {
            lines[line] = cur.substring(0, column) + insert + cur.substring(column)
            return line to column + insert.length
        }
        val head = cur.substring(0, column) + parts.first()
        val tail = parts.last() + cur.substring(column)
        lines[line] = head
        lines.addAll(line + 1, parts.subList(1, parts.size - 1) + tail)
        return (line + parts.size - 1) to parts.last().length
    }

    fun findAll(query: String, ignoreCase: Boolean = false, regex: Boolean = false,
                wholeWord: Boolean = false, limit: Int = 10_000): List<TextMatch> {
        require(query.isNotEmpty()) { "搜尋字串不可為空" }
        val pattern = when {
            regex -> Regex(query, if (ignoreCase) setOf(RegexOption.IGNORE_CASE) else emptySet())
            wholeWord -> Regex("\\b" + Regex.escape(query) + "\\b",
                if (ignoreCase) setOf(RegexOption.IGNORE_CASE) else emptySet())
            else -> null
        }
        val out = mutableListOf<TextMatch>()
        var offset = 0
        for ((li, content) in lines.withIndex()) {
            if (pattern != null) {
                for (m in pattern.findAll(content)) {
                    out += TextMatch(li, m.range.first, offset + m.range.first,
                        m.value.length, m.value)
                    if (out.size >= limit) return out
                }
            } else {
                var from = 0
                while (true) {
                    val idx = content.indexOf(query, from, ignoreCase)
                    if (idx < 0) break
                    out += TextMatch(li, idx, offset + idx, query.length,
                        content.substring(idx, idx + query.length))
                    if (out.size >= limit) return out
                    from = idx + query.length.coerceAtLeast(1)
                }
            }
            offset += content.length + 1 // 以 \n 計的邏輯 offset
        }
        return out
    }

    /** 全部取代（regex 模式支援 $1 群組參照），回傳取代處數。 */
    fun replaceAll(query: String, replacement: String, ignoreCase: Boolean = false,
                   regex: Boolean = false, wholeWord: Boolean = false): Int {
        require(query.isNotEmpty()) { "搜尋字串不可為空" }
        val matches = findAll(query, ignoreCase, regex, wholeWord, limit = Int.MAX_VALUE)
        if (matches.isEmpty()) return 0
        snapshot()
        if (regex || wholeWord) {
            val pattern = if (regex) Regex(query,
                if (ignoreCase) setOf(RegexOption.IGNORE_CASE) else emptySet())
            else Regex("\\b" + Regex.escape(query) + "\\b",
                if (ignoreCase) setOf(RegexOption.IGNORE_CASE) else emptySet())
            for (i in lines.indices) lines[i] = pattern.replace(lines[i], replacement)
        } else {
            for (i in lines.indices)
                lines[i] = lines[i].replace(query, replacement, ignoreCase)
        }
        return matches.size
    }

    fun toBytes(): ByteArray = EncodingDetector.encode(text(), charset, hasBom)

    fun saveTo(file: File) {
        file.parentFile?.mkdirs()
        file.writeBytes(toBytes())
        isModified = false
    }

    companion object {
        fun fromText(text: String, charset: Charset = Charsets.UTF_8,
                     hasBom: Boolean = false): TextDocument {
            val ending = when {
                "\r\n" in text -> LineEnding.CRLF
                '\r' in text && '\n' !in text -> LineEnding.CR
                else -> LineEnding.LF
            }
            val normalized = text.replace("\r\n", "\n").replace('\r', '\n')
            val ends = normalized.endsWith("\n")
            val body = if (ends) normalized.dropLast(1) else normalized
            val split = if (body.isEmpty() && !ends) listOf("") else body.split('\n')
            return TextDocument(split, charset, hasBom, ending, ends)
        }

        fun fromBytes(bytes: ByteArray, charset: Charset? = null): TextDocument {
            val detected = if (charset != null)
                DetectedEncoding(charset, EncodingDetector.bomLength(bytes, charset.name()) > 0, "forced")
            else EncodingDetector.detect(bytes)
            return fromText(EncodingDetector.decode(bytes, detected),
                detected.charset, detected.hasBom)
        }

        fun open(file: File, charset: Charset? = null): TextDocument {
            require(file.isFile) { "檔案不存在: ${file.path}" }
            return fromBytes(file.readBytes(), charset)
        }
    }
}
