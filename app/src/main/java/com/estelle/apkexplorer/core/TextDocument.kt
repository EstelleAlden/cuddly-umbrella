package com.estelle.apkexplorer.core

import java.io.File
import java.nio.ByteBuffer
import java.nio.charset.Charset
import java.nio.charset.CodingErrorAction

/** 文檔編輯器核心：編碼偵測、行號模型、搜尋取代、讀寫。純 JVM、無 UI。 */

enum class LineEnding(val text: String) { LF("\n"), CRLF("\r\n"), CR("\r") }

data class DetectedEncoding(val charset: Charset, val hasBom: Boolean, val confidence: String)

/** 安全解碼結果：[text] 已移除 BOM，[charset] 為實際使用的編碼。 */
data class DecodedText(
    val text: String,
    val charset: Charset,
    val hasBom: Boolean,
    val confidence: String,
)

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

        // XML / HTML 明確宣告的編碼優先；這類宣告本身是 ASCII 相容文字。
        declaredCharset(bytes)?.let { charset ->
            if (strictDecode(bytes, charset) != null) {
                return DetectedEncoding(charset, false, "declared")
            }
        }

        // 無 BOM 的 UTF-16/32 不能只數 NUL：中文 code point 的高位元組通常非 0，
        // 純看 NUL 比例會把以中文為主的 UTF-16 誤判成 Big5/GB18030 而整段亂碼。
        // 改把候選編碼真的解出來，以可列印字元、常見中文與控制字元評分。
        utfCandidate(bytes)?.let { return it }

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

    fun isValidUtf8(bytes: ByteArray): Boolean = strictDecode(bytes, Charsets.UTF_8) != null

    private fun strictDecode(bytes: ByteArray, charset: Charset): String? = try {
        charset.newDecoder()
            .onMalformedInput(CodingErrorAction.REPORT)
            .onUnmappableCharacter(CodingErrorAction.REPORT)
            .decode(ByteBuffer.wrap(bytes)).toString()
    } catch (e: Exception) { null }

    /** 從 XML declaration / HTML meta charset 取得宣告編碼（只看檔頭）。 */
    private fun declaredCharset(bytes: ByteArray): Charset? {
        val headBytes = bytes.copyOf(minOf(bytes.size, 1024))
        // 宣告若不是 ASCII 相容編碼，檔頭會含大量 NUL；交給 BOM/UTF 候選處理。
        if (headBytes.any { it == 0.toByte() }) return null
        val head = headBytes.toString(Charsets.US_ASCII)
        val match = Regex(
            """(?:encoding|charset)\s*=\s*["']?\s*([A-Za-z0-9._-]+)""",
            RegexOption.IGNORE_CASE,
        ).find(head) ?: return null
        val name = match.groupValues[1].trim()
        // ASCII 檔頭不可能宣告成 UTF-16/32 後仍是這串 ASCII；多半是範例文字。
        if (name.startsWith("utf-16", true) || name.startsWith("utf-32", true)) return null
        return runCatching { Charset.forName(name) }.getOrNull()
    }

    private fun utfCandidate(bytes: ByteArray): DetectedEncoding? {
        val sampleSize = minOf(bytes.size, 8192)
        val sample = bytes.copyOf(sampleSize - sampleSize % 4)
        if (sample.size < 4) return null
        val nulCount = sample.count { it == 0.toByte() }
        if (nulCount == 0) return null

        val candidates = listOf("UTF-32LE", "UTF-32BE", "UTF-16LE", "UTF-16BE")
        var best: Pair<DetectedEncoding, Int>? = null
        for (name in candidates) {
            val unit = if (name.startsWith("UTF-32")) 4 else 2
            if (sample.size % unit != 0) continue
            // UTF-32 的高位元組型態很明確，先用結構排除不可能的候選，
            // 避免一般 UTF-16 被誤當 UTF-32（反之亦然）。
            if (unit == 4) {
                val zeroHigh = (sample.indices step 4).count { i ->
                    if (name.endsWith("LE")) sample[i + 2] == 0.toByte() && sample[i + 3] == 0.toByte()
                    else sample[i] == 0.toByte() && sample[i + 1] == 0.toByte()
                }
                if (zeroHigh < sample.size / 4 * 3 / 4) continue
            }
            // 隨機二進位硬解 UTF-16 也常得到 CJK 字元，不能只看解碼分數。
            // 真正的中文/程式碼 UTF-16，高位元組多落在 ASCII(0)、CJK 標點(0x30)、
            // CJK(0x4E..0x9F)、假名/諺文或全形(0xFF)範圍；比例太低就排除。
            val units = sample.size / unit
            val plausibleHigh = (0 until units).count { u ->
                val high = when {
                    unit == 2 && name.endsWith("LE") -> sample[u * 2 + 1].toInt() and 0xFF
                    unit == 2 -> sample[u * 2].toInt() and 0xFF
                    name.endsWith("LE") -> sample[u * 4 + 1].toInt() and 0xFF
                    else -> sample[u * 4 + 2].toInt() and 0xFF
                }
                high == 0 || high == 0x30 || high in 0x4E..0x9F ||
                    high in 0xAC..0xD7 || high == 0xFF
            }
            if (plausibleHigh * 4 < units * 3) continue
            val charset = Charset.forName(name)
            val text = strictDecode(sample, charset) ?: continue
            if (!isDisplayableText(text)) continue
            val score = textQualityScore(text)
            // 至少要有明顯文字特徵；二進位資料即使能硬解也不應入選。
            if (score <= text.length) continue
            if (best == null || score > best.second) {
                best = DetectedEncoding(charset, false, "utf-heuristic") to score
            }
        }
        return best?.first
    }

    private fun textQualityScore(text: String): Int {
        if (text.isEmpty()) return Int.MIN_VALUE
        var score = 0
        for (ch in text) {
            score += when {
                ch == '\n' || ch == '\r' || ch == '\t' -> 2
                ch.code < 0x20 || ch.code == 0x7F -> -30
                ch == '\uFFFD' -> -30
                ch.code in 0xE000..0xF8FF -> -12 // 私用區多半是選錯 CJK 編碼
                ch in COMMON_CJK -> 5
                ch.code in 0x4E00..0x9FFF -> 2
                ch.code in 0x20..0x7E -> 2
                ch.isLetterOrDigit() -> 1
                else -> 0
            }
        }
        return score
    }

    private fun score(bytes: ByteArray, name: String): Int? {
        val text = strictDecode(bytes, Charset.forName(name)) ?: return null
        // 常見繁/簡字元命中越多越可信；私用區、假名與控制字元通常代表選錯編碼。
        // 例如 Big5 位元組用 GB18030 硬解常出現私用區字元，舊評分只看常見字會誤選。
        return textQualityScore(text) + text.count { it in COMMON_CJK } * 3 -
            text.count { it.code in 0x3040..0x30FF } * 4
    }

    fun decode(bytes: ByteArray, detected: DetectedEncoding = detect(bytes)): String {
        val skip = if (detected.hasBom) bomLength(bytes, detected.charset.name()) else 0
        return String(bytes, skip, bytes.size - skip, detected.charset)
    }

    /**
     * 把檔案/entry 位元組安全解成可顯示文字；二進位內容回傳 null。
     *
     * 這是解釋、翻譯、預覽與搜尋共用的入口。舊路徑直接
     * `bytes.toString(Charsets.UTF_8)`，遇到 Big5、GB18030、UTF-16，
     * 或把 dex/so/arsc 等二進位硬解時，就會產生整段亂碼再被解釋器回顯。
     *
     * @param truncated [bytes] 是否只是檔案前段；若是，尾端不完整字元會被移除，
     *                  不會留下一個假的 U+FFFD。
     */
    fun decodeTextOrNull(bytes: ByteArray, truncated: Boolean = false): DecodedText? {
        if (bytes.isEmpty()) return DecodedText("", Charsets.UTF_8, false, "empty")
        if (hasBinaryMagic(bytes)) return null

        val detected = detect(bytes)
        var text = decode(bytes, detected)
        if (truncated) text = text.trimEnd('\uFFFD')
        if (!isDisplayableText(text)) return null

        // 無 BOM 的單一位元組/CJK 編碼若含 C0 控制位元組，幾乎可確定是二進位。
        // UTF-16/32 的控制位元組是字元的一部分，已由候選評分與文字檢查把關。
        val charsetName = detected.charset.name()
        if (!charsetName.startsWith("UTF-16") && !charsetName.startsWith("UTF-32")) {
            val controls = bytes.count {
                val v = it.toInt() and 0xFF
                (v < 0x09 || v in 0x0B..0x0C || v in 0x0E..0x1F || v == 0x7F)
            }
            if (controls > 0 && controls * 200 > bytes.size) return null
            if (bytes.any { it == 0.toByte() }) return null
        }
        return DecodedText(text, detected.charset, detected.hasBom, detected.confidence)
    }

    /** 已知二進位格式簽名；即使副檔名被改掉也不當文字硬解。 */
    private fun hasBinaryMagic(bytes: ByteArray): Boolean {
        fun startsWith(vararg values: Int): Boolean =
            bytes.size >= values.size && values.indices.all { (bytes[it].toInt() and 0xFF) == values[it] }
        return startsWith(0x7F, 'E'.code, 'L'.code, 'F'.code) || // ELF / .so
            startsWith('d'.code, 'e'.code, 'x'.code, '\n'.code) || // DEX
            startsWith('P'.code, 'K'.code, 3, 4) || // ZIP/APK/JAR
            startsWith(0xCA, 0xFE, 0xBA, 0xBE) || // Java class
            startsWith(0x89, 'P'.code, 'N'.code, 'G'.code) ||
            startsWith(0xFF, 0xD8, 0xFF) || // JPEG
            startsWith('G'.code, 'I'.code, 'F'.code, '8'.code) ||
            startsWith('%'.code, 'P'.code, 'D'.code, 'F'.code) ||
            // Android binary XML / resources.arsc 的 ResChunk_header type（LE）。
            startsWith(0x03, 0x00) || startsWith(0x02, 0x00)
    }

    private fun isDisplayableText(text: String): Boolean {
        if (text.isEmpty()) return true
        var bad = 0
        var i = 0
        while (i < text.length) {
            val ch = text[i]
            when {
                ch == '\u0000' -> return false
                ch == '\uFFFD' -> bad++
                ch.code < 0x20 && ch !in "\n\r\t\u000C" -> bad++
                ch.code == 0x7F -> bad++
                ch.isHighSurrogate() -> {
                    if (i + 1 >= text.length || !text[i + 1].isLowSurrogate()) bad++ else i++
                }
                ch.isLowSurrogate() -> bad++
            }
            i++
        }
        // 容許極少量損壞字元，但不能把整段二進位/錯編碼當正常文字顯示。
        return bad == 0 || bad * 200 <= text.length
    }

    private const val COMMON_CJK =
        "的了是不我有和人這中大為上個國以要他時來用們生到作地於出就分對成會可主發年動同工也能下過子說產種面而方後多定行學法所民得經十三之進著等部度家電力裡如水化高自二理起小物現實加量都兩體制機當使點從業本去把性好應開它合還因由其些然前外天政四日那社義事平形相全表間樣與關各重新線內數正心反你明看原又麼利比或但質氣第向道命此變條只沒結解問意建月公無系軍很情者最立代想已通並提直題黨程展五果料象員革位入常文總次品式活設及管特件長求老頭基資邊流路級少圖山統接知較將組見計別她手角期根論運農指幾九區強放決西被幹做必戰先回則任取據處隊南給色光門即保治北造百規熱領七海口東導器壓志世金增爭濟階油思術極交受聯什認六共權收證改清己美再采轉更單風切打白教速花帶安場身車例真務具萬每目至達走積示議聲報鬥完類八離華名確才科張信馬節話米整空元況今集溫傳土許步群廣石記需段研界拉林律叫且究觀越織裝影算低持音眾書布復容兒須際商非驗連斷深難近礦千周委素技備半辦青省列習響約支般史感勞便團往酸歷市克何除消構府稱太準精值號率族維劃選標寫存候毛親快效斯院查江型眼王按格養易置派層片始卻專狀育廠京識適屬圓包火住調滿縣局照參紅細引聽該鐵價嚴" +
            "简体中文解释读取文件显示结果设置打开关闭保存删除复制移动压缩解压签名翻译程式码这裡个为与时来国说产种面后进经里电力么利应开它合还因由其些然前外天政四日那社义事平形相全表间样与关各重新线内数正心反你明看原又么"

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
