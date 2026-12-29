package com.estelle.apkexplorer.core

import java.nio.ByteBuffer
import java.nio.CharBuffer
import java.nio.charset.Charset
import java.nio.charset.CodingErrorAction

/**
 * 程式碼解釋核心：選取 Java / Kotlin / Smali 程式碼片段，產生中文說明。
 *
 * 規則型引擎（不連網、不呼叫 AI）：以關鍵字／模式偵測逐行解釋，
 * 涵蓋網路請求、檔案操作、加密、反射、Intent、權限、動態載入、
 * 程序執行、資料庫、WebView、裝置資訊、反除錯與混淆特徵等，
 * 並彙總風險提示（例如「下載並執行」「SSL 驗證被繞過」）。
 *
 * 誠實範圍：規則比對看的是表面特徵，不做真正的語意／資料流分析；
 * 解釋是「這行看起來在做什麼」，混淆或刻意偽裝的程式碼可能漏判，
 * 風險提示是提醒人工複查，不是惡意判定。
 */

/** 程式碼語言。UNKNOWN 表示自動偵測。 */
enum class CodeLanguage { JAVA, KOTLIN, SMALI, UNKNOWN }

/** 解釋分類。 */
enum class ExplainCategory(val label: String) {
    NETWORK("網路請求"),
    FILE_IO("檔案操作"),
    CRYPTO("加密／雜湊"),
    REFLECTION("反射"),
    INTENT("Intent／元件啟動"),
    PERMISSION("權限"),
    DYNAMIC_LOAD("動態載入程式碼"),
    PROCESS_EXEC("執行外部程序"),
    DATABASE("資料庫／儲存"),
    WEBVIEW("WebView"),
    UI("介面操作"),
    THREADING("執行緒／非同步"),
    LIFECYCLE("生命週期"),
    DEVICE_INFO("裝置資訊"),
    LOCATION("定位"),
    SMS_TELEPHONY("簡訊／電話"),
    ANTI_DEBUG("反除錯／環境偵測"),
    NATIVE("Native 呼叫"),
    OBFUSCATION("混淆特徵"),
    DECLARATION("宣告"),
    CONTROL_FLOW("流程控制"),
    STRING_OP("字串處理"),
    GENERAL("一般程式碼"),
}

/** 風險等級。 */
enum class RiskLevel(val label: String) {
    NONE("無"),
    INFO("資訊"),
    CAUTION("注意"),
    HIGH("高風險"),
}

/** 單行解釋。 */
data class LineExplanation(
    val lineNumber: Int,
    val code: String,
    val explanation: String,
    val categories: List<ExplainCategory>,
    val risk: RiskLevel,
)

/** 彙總風險提示。 */
data class RiskFinding(
    val category: ExplainCategory,
    val level: RiskLevel,
    val lineNumbers: List<Int>,
    val message: String,
)

/** 整段程式碼的解釋結果。 */
data class CodeExplanation(
    val language: CodeLanguage,
    /** 一段話總覽（中文）。 */
    val summary: String,
    val lines: List<LineExplanation>,
    val risks: List<RiskFinding>,
    /** 各分類出現行數（只含出現過的分類，依行數多到少）。 */
    val categoryCounts: Map<ExplainCategory, Int>,
    /** 混淆程度 0–100（啟發式評分，附原因）。 */
    val obfuscationScore: Int,
    val obfuscationReasons: List<String>,
) {
    /** 產生可直接顯示／複製的中文說明全文。 */
    fun toText(): String {
        val sb = StringBuilder()
        sb.appendLine("【程式碼解釋】語言：${language.name}")
        sb.appendLine(summary)
        if (obfuscationScore > 0) {
            sb.appendLine("混淆程度：$obfuscationScore/100（${obfuscationReasons.joinToString("；")}）")
        }
        if (risks.isNotEmpty()) {
            sb.appendLine()
            sb.appendLine("【風險提示】")
            for (r in risks) {
                sb.appendLine("- [${r.level.label}] ${r.message}（第 ${r.lineNumbers.joinToString(", ")} 行）")
            }
        }
        sb.appendLine()
        sb.appendLine("【逐行說明】")
        for (l in lines) {
            val tag = if (l.risk == RiskLevel.CAUTION || l.risk == RiskLevel.HIGH) " ⚠" else ""
            sb.appendLine("${l.lineNumber}: ${l.code.trim()}")
            sb.appendLine("    → ${l.explanation}$tag")
        }
        return sb.toString().trimEnd()
    }
}

object CodeExplainer {

    /**
     * 解釋一段程式碼。
     * @param language 指定語言；UNKNOWN 時自動偵測。
     * @param startLine 起始行號（選取片段在原檔中的行號，預設 1）。
     */
    fun explain(
        code: String,
        language: CodeLanguage = CodeLanguage.UNKNOWN,
        startLine: Int = 1,
    ): CodeExplanation {
        // 先修復常見的「UTF-8 被當 Latin-1/Windows-1252」雙重編碼亂碼，
        // 並把控制字元/落單 surrogate 轉成可見跳脫；否則 toText() 原樣回顯
        // 程式碼時，中文說明旁邊仍會是一整段亂碼。
        val normalizedCode = normalizeCodeForDisplay(code)
        val lang = if (language == CodeLanguage.UNKNOWN) detectLanguage(normalizedCode) else language
        val rawLines = normalizedCode.replace("\r\n", "\n").replace('\r', '\n').split("\n")
        // 去掉結尾因換行產生的空行，但保留中間空行（行號要對得上原檔）
        val trimmed = rawLines.dropLastWhile { it.isBlank() }
        val lines = mutableListOf<LineExplanation>()
        val hits = mutableListOf<RuleHit>()
        trimmed.forEachIndexed { idx, raw ->
            val lineNo = startLine + idx
            val result = explainLine(raw, lang)
            lines += LineExplanation(lineNo, raw, result.first, result.second, result.third)
            for (h in result.fourth) hits += h.copy(lineNumber = lineNo)
        }
        val counts = linkedMapOf<ExplainCategory, Int>()
        for (l in lines) for (c in l.categories) counts[c] = (counts[c] ?: 0) + 1
        val sortedCounts = counts.entries.sortedByDescending { it.value }
            .associate { it.key to it.value }
        val (score, reasons) = obfuscation(normalizedCode, lang)
        val risks = aggregateRisks(hits, lines)
        return CodeExplanation(
            language = lang,
            summary = buildSummary(lang, lines, sortedCounts, risks, score),
            lines = lines,
            risks = risks,
            categoryCounts = sortedCounts,
            obfuscationScore = score,
            obfuscationReasons = reasons,
        )
    }


    /**
     * 正規化要顯示的程式碼：移除 BOM、逐行修復雙重編碼亂碼、跳脫控制字元。
     * 逐行處理可避免正確中文與亂碼註解混在同一檔時整段修復失敗。
     */
    private fun normalizeCodeForDisplay(code: String): String =
        code.removePrefix("\uFEFF")
            .split("\n")
            .joinToString("\n") { sanitizeDisplayLine(repairMojibakeLine(it)) }

    private fun repairMojibakeLine(line: String): String {
        val markers = line.count { it in MOJIBAKE_MARKERS || it.code in 0x80..0x9F }
        if (markers < 2) return line
        val originalScore = mojibakeScore(line)
        var best: String? = null
        var bestScore = originalScore
        for (charsetName in listOf("ISO-8859-1", "windows-1252")) {
            val bytes = strictEncode(line, Charset.forName(charsetName)) ?: continue
            val candidate = strictDecodeUtf8(bytes) ?: continue
            val candidateCjk = candidate.count { it.code in 0x4E00..0x9FFF }
            val candidateScore = mojibakeScore(candidate)
            // 必須真的還原出中文且明顯變乾淨，才接受；避免誤傷歐文註解。
            if (candidateCjk >= 2 && candidateScore > bestScore + 4) {
                best = candidate
                bestScore = candidateScore
            }
        }
        return best ?: line
    }

    private fun mojibakeScore(text: String): Int {
        var score = 0
        for (ch in text) {
            score += when {
                ch.code in 0x4E00..0x9FFF -> 4
                ch in MOJIBAKE_MARKERS -> -3
                ch.code in 0x80..0x9F || ch == '\uFFFD' -> -10
                ch.code < 0x20 && ch !in "\t\r" -> -10
                else -> 0
            }
        }
        return score
    }

    private fun strictEncode(text: String, charset: Charset): ByteArray? = try {
        val buffer = charset.newEncoder()
            .onMalformedInput(CodingErrorAction.REPORT)
            .onUnmappableCharacter(CodingErrorAction.REPORT)
            .encode(CharBuffer.wrap(text))
        ByteArray(buffer.remaining()).also { buffer.get(it) }
    } catch (e: Exception) { null }

    private fun strictDecodeUtf8(bytes: ByteArray): String? = try {
        Charsets.UTF_8.newDecoder()
            .onMalformedInput(CodingErrorAction.REPORT)
            .onUnmappableCharacter(CodingErrorAction.REPORT)
            .decode(ByteBuffer.wrap(bytes)).toString()
    } catch (e: Exception) { null }

    private fun sanitizeDisplayLine(line: String): String {
        val sb = StringBuilder(line.length)
        var i = 0
        while (i < line.length) {
            val ch = line[i]
            when {
                ch == '\u0000' -> sb.append("\\0")
                ch == '\u001B' -> sb.append("\\u001B")
                ch.code < 0x20 && ch != '\t' && ch != '\r' ->
                    sb.append("\\u").append(ch.code.toString(16).uppercase().padStart(4, '0'))
                ch.code == 0x7F -> sb.append("\\u007F")
                ch.isHighSurrogate() -> {
                    if (i + 1 < line.length && line[i + 1].isLowSurrogate()) {
                        sb.append(ch).append(line[i + 1]); i++
                    } else sb.append('\uFFFD')
                }
                ch.isLowSurrogate() -> sb.append('\uFFFD')
                else -> sb.append(ch)
            }
            i++
        }
        return sb.toString()
    }

    private const val MOJIBAKE_MARKERS =
        "ÃÂâäåæçèéêëìíîïðñòóôõöøùúûüýþÿ€‚ƒ„…†‡ˆ‰Š‹ŒŽ‘’“”•–—˜™š›œžŸ¡¢£¤¥¦§¨©ª«¬®¯°±²³´µ¶·¸¹º»¼½¾¿"

    /** 自動偵測語言：Smali 特徵最明顯，其次 Kotlin 關鍵字，其餘視為 Java。 */
    fun detectLanguage(code: String): CodeLanguage {
        val smaliMarks = listOf(
            ".class ", ".method ", ".super ", "invoke-virtual", "invoke-static",
            "const-string", "move-result", ".registers", ".locals", "iget-", "sget-",
        )
        if (smaliMarks.count { code.contains(it) } >= 2) return CodeLanguage.SMALI
        val kotlinMarks = listOf(
            "fun ", "val ", "var ", "companion object", "lateinit ", "?.", "?:",
            "suspend fun", "data class", "object :", "by lazy",
        )
        // Kotlin 的 val/var/fun 需出現在行首或修飾詞後，避免誤判 Java 變數名
        val kotlinScore = kotlinMarks.count { code.contains(it) } +
            if (Regex("""(?m)^\s*(private\s+|public\s+|internal\s+)?(suspend\s+)?fun\s+\w+\s*\(""")
                    .containsMatchIn(code)) 2 else 0
        if (kotlinScore >= 2) return CodeLanguage.KOTLIN
        return CodeLanguage.JAVA
    }

    // ───────────────────────── 逐行解釋 ─────────────────────────

    private data class RuleHit(
        val category: ExplainCategory,
        val risk: RiskLevel,
        val lineNumber: Int = 0,
        /** 風險彙總訊息；null 表示只解釋、不進風險清單。 */
        val riskMessage: String? = null,
    )

    private class Rule(
        val pattern: Regex,
        val category: ExplainCategory,
        val risk: RiskLevel = RiskLevel.NONE,
        val riskMessage: String? = null,
        val explain: (MatchResult, String) -> String,
    )

    private fun rule(
        pattern: String,
        category: ExplainCategory,
        text: String,
        risk: RiskLevel = RiskLevel.NONE,
        riskMessage: String? = null,
    ) = Rule(Regex(pattern), category, risk, riskMessage) { _, _ -> text }

    private fun ruleFn(
        pattern: String,
        category: ExplainCategory,
        risk: RiskLevel = RiskLevel.NONE,
        riskMessage: String? = null,
        explain: (MatchResult, String) -> String,
    ) = Rule(Regex(pattern), category, risk, riskMessage, explain)

    /** 回傳 (解釋, 分類, 最高風險, 命中的規則)。 */
    private fun explainLine(
        raw: String,
        lang: CodeLanguage,
    ): Quadruple {
        val line = raw.trim()
        if (line.isEmpty()) {
            return Quadruple("空行", listOf(ExplainCategory.GENERAL), RiskLevel.NONE, emptyList())
        }
        if (isComment(line, lang)) {
            return Quadruple(
                "註解：${line.trimStart('/', '*', '#', ' ')}",
                listOf(ExplainCategory.GENERAL), RiskLevel.NONE, emptyList(),
            )
        }
        val explanations = mutableListOf<String>()
        val categories = mutableListOf<ExplainCategory>()
        val hits = mutableListOf<RuleHit>()
        var risk = RiskLevel.NONE
        for (r in RULES) {
            val m = r.pattern.find(line) ?: continue
            val text = r.explain(m, line)
            if (text.isNotEmpty() && text !in explanations) explanations += text
            if (r.category !in categories) categories += r.category
            if (r.risk.ordinal > risk.ordinal) risk = r.risk
            hits += RuleHit(r.category, r.risk, riskMessage = r.riskMessage)
        }
        if (explanations.isEmpty()) {
            val (text, cat) = structuralExplain(line, lang)
            explanations += text
            categories += cat
        }
        return Quadruple(explanations.joinToString("；"), categories, risk, hits)
    }

    private data class Quadruple(
        val first: String,
        val second: List<ExplainCategory>,
        val third: RiskLevel,
        val fourth: List<RuleHit>,
    )

    private fun isComment(line: String, lang: CodeLanguage): Boolean =
        line.startsWith("//") || line.startsWith("/*") || line.startsWith("*") ||
            (lang == CodeLanguage.SMALI && line.startsWith("#"))

    /** 沒有命中特定規則時，用結構（宣告／流程）給基本解釋。 */
    private fun structuralExplain(line: String, lang: CodeLanguage): Pair<String, ExplainCategory> {
        if (lang == CodeLanguage.SMALI) return smaliStructural(line)
        return when {
            Regex("""^(public|private|protected|internal)?\s*(static\s+)?(final\s+)?(class|interface|enum|object|data class)\s+(\w+)""")
                .find(line) != null -> {
                val m = Regex("""(class|interface|enum|object)\s+(\w+)""").find(line)!!
                "宣告${m.groupValues[1]}「${m.groupValues[2]}」" to ExplainCategory.DECLARATION
            }
            Regex("""^(public|private|protected|internal|override|suspend|\s)*fun\s+(\w+)""").find(line) != null -> {
                val name = Regex("""fun\s+(\w+)""").find(line)!!.groupValues[1]
                "宣告函式「$name」" to ExplainCategory.DECLARATION
            }
            Regex("""^(if|else if)\s*\(""").containsMatchIn(line) ->
                "條件判斷：條件成立才執行後面的程式碼" to ExplainCategory.CONTROL_FLOW
            line.startsWith("else") ->
                "條件不成立時走這個分支" to ExplainCategory.CONTROL_FLOW
            Regex("""^(for|while)\s*[(]""").containsMatchIn(line) || line.startsWith("for (") ->
                "迴圈：重複執行一段程式碼" to ExplainCategory.CONTROL_FLOW
            line.startsWith("return") ->
                "回傳結果並結束這個方法" to ExplainCategory.CONTROL_FLOW
            line.startsWith("throw ") ->
                "拋出例外（錯誤），交給上層處理" to ExplainCategory.CONTROL_FLOW
            line.startsWith("try") ->
                "開始嘗試執行，失敗時跳到 catch 處理" to ExplainCategory.CONTROL_FLOW
            line.startsWith("catch") ->
                "捕捉並處理前面發生的錯誤" to ExplainCategory.CONTROL_FLOW
            line.startsWith("import ") ->
                "匯入要使用的類別：${line.removePrefix("import ").trim()}" to ExplainCategory.DECLARATION
            line.startsWith("package ") ->
                "宣告套件（命名空間）：${line.removePrefix("package ").trim()}" to ExplainCategory.DECLARATION
            Regex("""^(val|var)\s+(\w+)""").find(line) != null -> {
                val m = Regex("""^(val|var)\s+(\w+)""").find(line)!!
                val kind = if (m.groupValues[1] == "val") "唯讀變數" else "可變變數"
                "宣告$kind「${m.groupValues[2]}」並賦值" to ExplainCategory.DECLARATION
            }
            Regex("""^[\w<>\[\].]+\s+(\w+)\s*=""").find(line) != null &&
                !line.contains("(") -> {
                val name = Regex("""^[\w<>\[\].]+\s+(\w+)\s*=""").find(line)!!.groupValues[1]
                "宣告變數「$name」並賦值" to ExplainCategory.DECLARATION
            }
            line == "}" || line == "};" || line == ")" ->
                "區塊結束" to ExplainCategory.CONTROL_FLOW
            line.endsWith("{") ->
                "開始一個程式碼區塊" to ExplainCategory.CONTROL_FLOW
            else -> "一般程式碼（執行運算或呼叫方法）" to ExplainCategory.GENERAL
        }
    }

    /** Smali 指令的基本解釋。 */
    private fun smaliStructural(line: String): Pair<String, ExplainCategory> {
        val op = line.substringBefore(' ').substringBefore('\t')
        return when {
            line.startsWith(".class") -> "宣告類別：${line.substringAfterLast(' ')}" to ExplainCategory.DECLARATION
            line.startsWith(".super") -> "父類別是 ${line.substringAfterLast(' ')}" to ExplainCategory.DECLARATION
            line.startsWith(".implements") -> "實作介面 ${line.substringAfterLast(' ')}" to ExplainCategory.DECLARATION
            line.startsWith(".method") -> "宣告方法：${line.substringAfterLast(' ')}" to ExplainCategory.DECLARATION
            line.startsWith(".field") -> "宣告欄位：${line.substringAfterLast(' ')}" to ExplainCategory.DECLARATION
            line.startsWith(".end") -> "區塊結束" to ExplainCategory.CONTROL_FLOW
            line.startsWith(".registers") || line.startsWith(".locals") ->
                "宣告這個方法使用的暫存器數量" to ExplainCategory.DECLARATION
            line.startsWith(".param") || line.startsWith(".local") ->
                "參數／區域變數的除錯資訊" to ExplainCategory.DECLARATION
            line.startsWith(".line") -> "對應原始碼行號（除錯資訊）" to ExplainCategory.GENERAL
            line.startsWith(".source") -> "原始碼檔名（除錯資訊）" to ExplainCategory.GENERAL
            op.startsWith("const-string") -> {
                val s = Regex(""""([^"]*)"""").find(line)?.groupValues?.get(1) ?: ""
                "把字串常數「$s」載入暫存器" to ExplainCategory.STRING_OP
            }
            op.startsWith("const") -> "把常數值載入暫存器" to ExplainCategory.GENERAL
            op.startsWith("move-result") -> "取得上一個方法呼叫的回傳值" to ExplainCategory.GENERAL
            op.startsWith("move") -> "在暫存器之間搬移資料" to ExplainCategory.GENERAL
            op.startsWith("return") -> "結束方法並回傳結果" to ExplainCategory.CONTROL_FLOW
            op.startsWith("if-") -> "條件跳躍：條件成立就跳到標籤處繼續執行" to ExplainCategory.CONTROL_FLOW
            op.startsWith("goto") -> "無條件跳躍到標籤處" to ExplainCategory.CONTROL_FLOW
            op.startsWith("iget") -> "讀取物件的欄位值" to ExplainCategory.GENERAL
            op.startsWith("iput") -> "寫入物件的欄位值" to ExplainCategory.GENERAL
            op.startsWith("sget") -> "讀取靜態欄位值" to ExplainCategory.GENERAL
            op.startsWith("sput") -> "寫入靜態欄位值" to ExplainCategory.GENERAL
            op.startsWith("new-instance") -> "建立新物件（尚未呼叫建構子）" to ExplainCategory.GENERAL
            op.startsWith("new-array") -> "建立新陣列" to ExplainCategory.GENERAL
            op.startsWith("check-cast") -> "型別轉換檢查" to ExplainCategory.GENERAL
            op.startsWith("instance-of") -> "檢查物件是否為某型別" to ExplainCategory.GENERAL
            op.startsWith("aget") -> "讀取陣列元素" to ExplainCategory.GENERAL
            op.startsWith("aput") -> "寫入陣列元素" to ExplainCategory.GENERAL
            op.startsWith("throw") -> "拋出例外" to ExplainCategory.CONTROL_FLOW
            op.startsWith("monitor-") -> "同步鎖操作（多執行緒互斥）" to ExplainCategory.THREADING
            line.startsWith(":") -> "跳躍標籤「$line」" to ExplainCategory.CONTROL_FLOW
            else -> "Smali 指令：$op" to ExplainCategory.GENERAL
        }
    }

    // ───────────────────────── 規則庫 ─────────────────────────
    // 順序即顯示順序；同一行可命中多條，解釋以「；」串接。

    private val RULES: List<Rule> = listOf(
        // ── 網路 ──
        ruleFn("""https?://[^\s"'<>]+""", ExplainCategory.NETWORK) { m, _ ->
            "程式碼中寫死了網址：${m.value}（連線目的地固定，無法由使用者更改）"
        },
        rule(
            """HttpURLConnection|openConnection\s*\(""", ExplainCategory.NETWORK,
            "建立 HTTP 連線，準備向伺服器送出請求",
        ),
        rule(
            """OkHttpClient|Retrofit|Volley|HttpClient""", ExplainCategory.NETWORK,
            "使用網路函式庫（OkHttp/Retrofit 等）發送請求",
        ),
        rule(
            """\.newCall\s*\(|enqueue\s*\(|\.execute\s*\(\s*\)""", ExplainCategory.NETWORK,
            "實際送出網路請求（同步 execute 或非同步 enqueue）",
        ),
        rule(
            """Socket\s*\(|ServerSocket""", ExplainCategory.NETWORK,
            "使用原始 Socket 連線（非 HTTP，可能自訂協定）",
            RiskLevel.CAUTION, "使用原始 Socket 連線，傳輸內容與目的地需人工確認",
        ),
        rule(
            """TrustManager|checkServerTrusted|HostnameVerifier|ALLOW_ALL|setHostnameVerifier""",
            ExplainCategory.NETWORK,
            "自訂 SSL 憑證驗證邏輯",
            RiskLevel.HIGH, "自訂 SSL 驗證：若 checkServerTrusted 為空實作或接受所有主機名，中間人攻擊可竊聽加密連線",
        ),
        rule(
            """DownloadManager|[Dd]ownload\w*\s*\(""", ExplainCategory.NETWORK,
            "下載檔案到裝置",
        ),
        rule(
            """WebSocket|ws://|wss://""", ExplainCategory.NETWORK,
            "建立 WebSocket 長連線（即時雙向通訊）",
        ),

        // ── 檔案 ──
        ruleFn("""new File\s*\(\s*"([^"]+)"""", ExplainCategory.FILE_IO) { m, _ ->
            "指定檔案路徑「${m.groupValues[1]}」"
        },
        rule(
            """FileInputStream|FileReader|openFileInput|readText\s*\(|readBytes\s*\(""",
            ExplainCategory.FILE_IO, "讀取檔案內容",
        ),
        rule(
            """FileOutputStream|FileWriter|openFileOutput|writeText\s*\(|writeBytes\s*\(""",
            ExplainCategory.FILE_IO, "寫入檔案內容（可能覆蓋原檔）",
        ),
        rule(
            """getExternalStorage|Environment\.|/sdcard/|/storage/emulated""",
            ExplainCategory.FILE_IO, "存取外部儲存空間（SD 卡／共用目錄，其他 App 也看得到）",
        ),
        rule(
            """\.delete\s*\(\s*\)|deleteFile|deleteRecursively""",
            ExplainCategory.FILE_IO, "刪除檔案或目錄",
            RiskLevel.CAUTION, "程式碼會刪除檔案，確認刪除範圍是否合理",
        ),
        rule(
            """MODE_WORLD_READABLE|MODE_WORLD_WRITEABLE""",
            ExplainCategory.FILE_IO, "以「所有 App 可讀寫」模式建立檔案",
            RiskLevel.HIGH, "MODE_WORLD_READABLE/WRITEABLE：檔案對所有 App 開放，敏感資料會外洩（新版 Android 已禁用）",
        ),

        // ── 加密 ──
        ruleFn("""Cipher\.getInstance\s*\(\s*"([^"]+)"""", ExplainCategory.CRYPTO) { m, _ ->
            val algo = m.groupValues[1]
            val weak = algo.startsWith("DES") || algo.contains("/ECB")
            "使用加密演算法 $algo" + if (weak) "（弱演算法／ECB 模式，不安全）" else ""
        },
        ruleFn("""MessageDigest\.getInstance\s*\(\s*"([^"]+)"""", ExplainCategory.CRYPTO) { m, _ ->
            val algo = m.groupValues[1]
            "計算雜湊值（$algo）" +
                if (algo.equals("MD5", true) || algo.equals("SHA-1", true)) "，此演算法已被破解，不適合安全用途" else ""
        },
        rule(
            """SecretKeySpec|IvParameterSpec""", ExplainCategory.CRYPTO,
            "直接在程式碼中指定加密金鑰／IV（寫死金鑰，任何人反編譯都能取出）",
            RiskLevel.CAUTION, "加密金鑰或 IV 寫死在程式碼中，反編譯即可取得，加密形同虛設",
        ),
        rule(
            """Base64\.(encode|decode)|android\.util\.Base64""", ExplainCategory.CRYPTO,
            "Base64 編碼／解碼（只是編碼不是加密，常用來藏字串）",
        ),
        rule(
            """KeyStore|KeyGenerator|KeyPairGenerator""", ExplainCategory.CRYPTO,
            "使用金鑰庫／產生金鑰對",
        ),
        rule(
            """Mac\.getInstance|Hmac""", ExplainCategory.CRYPTO,
            "計算 HMAC 訊息驗證碼（驗證資料未被竄改）",
        ),

        // ── 反射與動態載入 ──
        ruleFn("""Class\.forName\s*\(\s*"([^"]+)"""", ExplainCategory.REFLECTION) { m, _ ->
            "反射：依名稱動態載入類別「${m.groupValues[1]}」（編譯期看不到直接引用，常用來繞過靜態檢查）"
        },
        rule(
            """getDeclaredMethod|getMethod\s*\(|getDeclaredField|setAccessible\s*\(\s*true""",
            ExplainCategory.REFLECTION,
            "反射存取方法／欄位（setAccessible(true) 可繞過 private 限制）",
            RiskLevel.CAUTION, "反射存取（含繞過 private 限制），實際呼叫目標需追蹤字串來源",
        ),
        rule(
            """\.invoke\s*\(""", ExplainCategory.REFLECTION,
            "透過反射實際呼叫方法",
        ),
        rule(
            """DexClassLoader|PathClassLoader|InMemoryDexClassLoader|loadClass""",
            ExplainCategory.DYNAMIC_LOAD,
            "動態載入外部 DEX/JAR 程式碼並執行（載入的程式碼不在 APK 靜態分析範圍內）",
            RiskLevel.HIGH, "動態載入外部程式碼執行：若載入來源可被竄改或來自網路，等於遠端任意程式碼執行",
        ),
        rule(
            """System\.loadLibrary|System\.load\s*\(""", ExplainCategory.NATIVE,
            "載入 Native（.so）函式庫，後續行為在原生程式碼中，Java 層看不到",
            RiskLevel.INFO, "載入 Native 函式庫，關鍵邏輯可能藏在 .so 中",
        ),

        // ── 程序執行 ──
        ruleFn("""Runtime\.getRuntime\(\)\.exec\s*\(\s*"([^"]*)"""", ExplainCategory.PROCESS_EXEC,
            RiskLevel.HIGH, "執行系統指令：確認指令內容與參數來源，參數若來自外部輸入有注入風險") { m, _ ->
            "執行系統指令：「${m.groupValues[1]}」"
        },
        rule(
            """ProcessBuilder|Runtime\.getRuntime\(\)\.exec""", ExplainCategory.PROCESS_EXEC,
            "啟動外部程序執行指令",
            RiskLevel.CAUTION, "啟動外部程序，確認指令與參數來源",
        ),
        rule(
            "\"su[\\s\"]|/system/bin/su|which su|Superuser", ExplainCategory.PROCESS_EXEC,
            "嘗試取得 Root（su）權限",
            RiskLevel.HIGH, "嘗試使用 Root 權限，可存取系統與其他 App 的私有資料",
        ),

        // ── Intent 與元件 ──
        ruleFn("""Intent\s*\(\s*Intent\.(\w+)""", ExplainCategory.INTENT) { m, _ ->
            "建立 Intent，動作是 ${m.groupValues[1]}（請系統或其他 App 處理）"
        },
        rule(
            """startActivity|startActivityForResult""", ExplainCategory.INTENT,
            "開啟新的畫面（Activity）",
        ),
        rule(
            """startService|startForegroundService|bindService""", ExplainCategory.INTENT,
            "啟動背景服務（Service），即使離開畫面也會繼續執行",
        ),
        rule(
            """sendBroadcast|registerReceiver""", ExplainCategory.INTENT,
            "發送／接收系統廣播（例如開機、簡訊、網路變化通知）",
        ),
        rule(
            """ACTION_VIEW|ACTION_SEND|ACTION_DIAL|ACTION_CALL""", ExplainCategory.INTENT,
            "透過 Intent 請其他 App 開啟網頁／分享／撥號",
        ),
        rule(
            """setClassName|ComponentName""", ExplainCategory.INTENT,
            "指定要啟動的元件名稱（可能啟動其他 App 的畫面）",
        ),

        // ── 權限 ──
        ruleFn("""android\.permission\.(\w+)""", ExplainCategory.PERMISSION) { m, _ ->
            "涉及權限：${m.groupValues[1]}"
        },
        rule(
            """requestPermissions|checkSelfPermission|shouldShowRequestPermissionRationale""",
            ExplainCategory.PERMISSION, "在執行期向使用者請求／檢查危險權限",
        ),
        rule(
            """READ_CONTACTS|READ_SMS|RECORD_AUDIO|CAMERA|ACCESS_FINE_LOCATION|READ_CALL_LOG""",
            ExplainCategory.PERMISSION, "涉及敏感權限（聯絡人／簡訊／錄音／相機／精確定位／通話紀錄）",
            RiskLevel.CAUTION, "使用敏感權限，確認用途與資料去向是否合理",
        ),
        rule(
            """AccessibilityService|BIND_ACCESSIBILITY""", ExplainCategory.PERMISSION,
            "使用無障礙服務（可讀取畫面內容、模擬點擊）",
            RiskLevel.HIGH, "無障礙服務可監看畫面與自動操作，惡意程式常用來竊取輸入與繞過確認",
        ),
        rule(
            """DeviceAdminReceiver|BIND_DEVICE_ADMIN""", ExplainCategory.PERMISSION,
            "請求裝置管理員權限（可鎖定／清除裝置）",
            RiskLevel.HIGH, "裝置管理員權限可阻止解除安裝並遠端清除裝置，勒索軟體常用",
        ),
        rule(
            """SYSTEM_ALERT_WINDOW|canDrawOverlays""", ExplainCategory.PERMISSION,
            "在其他 App 上層繪製懸浮視窗",
            RiskLevel.CAUTION, "懸浮視窗可覆蓋其他 App 畫面，可能用於釣魚覆蓋攻擊",
        ),

        // ── 儲存 ──
        rule(
            """SharedPreferences|getSharedPreferences""", ExplainCategory.DATABASE,
            "使用 SharedPreferences 保存設定／小量資料（明文 XML）",
        ),
        rule(
            """SQLiteDatabase|execSQL|rawQuery|RoomDatabase|@Dao|@Entity""",
            ExplainCategory.DATABASE, "操作 SQLite 資料庫",
        ),
        ruleFn("""execSQL\s*\(\s*"([^"]{0,60})""", ExplainCategory.DATABASE) { m, _ ->
            "執行 SQL：「${m.groupValues[1]}…」"
        },
        rule(
            """ContentResolver|content://""", ExplainCategory.DATABASE,
            "透過 ContentProvider 存取資料（聯絡人、媒體庫等系統資料）",
        ),

        // ── WebView ──
        rule(
            """setJavaScriptEnabled\s*\(\s*true""", ExplainCategory.WEBVIEW,
            "啟用 WebView 的 JavaScript",
            RiskLevel.INFO, "WebView 啟用 JavaScript，載入不可信網頁時風險較高",
        ),
        rule(
            """addJavascriptInterface""", ExplainCategory.WEBVIEW,
            "把 Java 物件暴露給網頁 JavaScript 呼叫",
            RiskLevel.HIGH, "addJavascriptInterface：網頁 JS 可呼叫 App 原生方法，若載入外部網頁可能被利用執行任意操作",
        ),
        rule(
            """loadUrl\s*\(""", ExplainCategory.WEBVIEW,
            "在 WebView 中載入網址",
        ),
        rule(
            """onReceivedSslError|proceed\s*\(\s*\)""", ExplainCategory.WEBVIEW,
            "處理 WebView SSL 錯誤（proceed 表示忽略憑證錯誤繼續載入）",
            RiskLevel.HIGH, "忽略 SSL 憑證錯誤繼續載入，等於關閉 HTTPS 保護",
        ),

        // ── 裝置資訊 / 定位 / 簡訊 ──
        rule(
            """getDeviceId|getImei|getSubscriberId|getSimSerialNumber|ANDROID_ID|Build\.SERIAL""",
            ExplainCategory.DEVICE_INFO, "讀取裝置唯一識別碼（IMEI／Android ID 等）",
            RiskLevel.CAUTION, "讀取裝置唯一識別碼，常用於追蹤使用者，確認是否有上傳",
        ),
        rule(
            """Build\.(MODEL|MANUFACTURER|BRAND|VERSION)""", ExplainCategory.DEVICE_INFO,
            "讀取裝置型號／系統版本資訊",
        ),
        rule(
            """getLastKnownLocation|requestLocationUpdates|FusedLocationProvider|LocationManager""",
            ExplainCategory.LOCATION, "取得裝置定位（GPS／網路定位）",
            RiskLevel.CAUTION, "取得定位資訊，確認頻率與上傳去向",
        ),
        rule(
            """sendTextMessage|SmsManager""", ExplainCategory.SMS_TELEPHONY,
            "發送簡訊（可能產生費用）",
            RiskLevel.HIGH, "程式可直接發送簡訊，可能被用來訂閱付費服務或傳送驗證碼",
        ),
        rule(
            """getLine1Number|TelephonyManager""", ExplainCategory.SMS_TELEPHONY,
            "讀取電話號碼／電信資訊",
        ),
        rule(
            """ClipboardManager|getPrimaryClip|setPrimaryClip""", ExplainCategory.DEVICE_INFO,
            "讀取／寫入剪貼簿（可能含密碼、驗證碼、錢包地址）",
            RiskLevel.CAUTION, "存取剪貼簿內容，確認是否讀取使用者複製的敏感資料",
        ),

        // ── 反除錯 / 環境偵測 ──
        rule(
            """isDebuggerConnected|TracerPid|Debug\.isDebuggerConnected""",
            ExplainCategory.ANTI_DEBUG, "偵測是否被除錯器附加（反分析手段）",
            RiskLevel.CAUTION, "含反除錯偵測，程式可能在分析環境下改變行為",
        ),
        rule(
            """isEmulator|goldfish|ranchu|Genymotion|sdk_gphone""",
            ExplainCategory.ANTI_DEBUG, "偵測是否在模擬器中執行",
            RiskLevel.INFO, "含模擬器偵測，行為可能與真機不同",
        ),
        rule(
            """getPackageInfo.*GET_SIGNATURES|signingInfo|checkSignature""",
            ExplainCategory.ANTI_DEBUG, "檢查 App 簽名（防竄改／防重新打包）",
        ),

        // ── 生命週期 / UI / 執行緒 ──
        ruleFn("""override fun (onCreate|onStart|onResume|onPause|onStop|onDestroy)\b|void (onCreate|onStart|onResume|onPause|onStop|onDestroy)\s*\(""",
            ExplainCategory.LIFECYCLE) { m, _ ->
            val name = m.groupValues[1].ifEmpty { m.groupValues[2] }
            "生命週期回呼 $name：畫面${when (name) {
                "onCreate" -> "建立時"
                "onStart" -> "即將可見時"
                "onResume" -> "回到前景可互動時"
                "onPause" -> "失去焦點時"
                "onStop" -> "完全不可見時"
                else -> "銷毀時"
            }}執行"
        },
        rule(
            """setContentView|findViewById|binding\.|Toast\.makeText|AlertDialog""",
            ExplainCategory.UI, "操作畫面元件／顯示提示",
        ),
        rule(
            """Thread\s*\(|Executor|CoroutineScope|launch\s*\{|async\s*\{|Handler\s*\(""",
            ExplainCategory.THREADING, "在背景執行緒／協程執行工作（避免卡住畫面）",
        ),
        rule(
            """Thread\.sleep|SystemClock\.sleep""", ExplainCategory.THREADING,
            "讓執行緒暫停一段時間（延遲執行）",
        ),

        // ── 字串與混淆特徵 ──
        rule(
            """StringBuilder|StringBuffer|\.append\s*\(""", ExplainCategory.STRING_OP,
            "逐步組裝字串（動態拼字串時靜態分析看不到完整內容）",
        ),
        ruleFn("\"[A-Za-z0-9+/]{40,}={0,2}\"", ExplainCategory.OBFUSCATION,
            RiskLevel.INFO, "含長段 Base64 形式字串，可能是編碼藏匿的資料或程式碼") { _, _ ->
            "長段 Base64 形式字串（可能是藏起來的網址、密鑰或程式碼，解碼後才看得出內容）"
        },
        rule(
            """\\u[0-9a-fA-F]{4}(\\u[0-9a-fA-F]{4}){3,}""", ExplainCategory.OBFUSCATION,
            "連續 Unicode 跳脫字元組成的字串（刻意讓人看不懂原文）",
            RiskLevel.INFO, "以 Unicode 跳脫藏匿字串內容",
        ),
        rule(
            """char\[\]\s*\{|byte\[\]\s*\{\s*-?\d+\s*,\s*-?\d+""", ExplainCategory.OBFUSCATION,
            "以字元／位元組陣列組裝資料（避開字串搜尋）",
            RiskLevel.INFO, "以陣列組裝字串／資料，避開靜態字串檢查",
        ),
        rule(
            """\^\s*0x[0-9a-fA-F]+|\bxor\b""", ExplainCategory.OBFUSCATION,
            "XOR 運算（常用於簡單加密／解密藏匿資料）",
        ),

        // ── Smali 呼叫 ──
        ruleFn("""invoke-\w+\s+\{[^}]*\},\s*(L[\w/$]+;)->(\w+)\(""", ExplainCategory.GENERAL) { m, line ->
            val cls = m.groupValues[1].removePrefix("L").removeSuffix(";").replace('/', '.')
            val method = m.groupValues[2]
            "呼叫 $cls.$method() 方法" + smaliCallHint(cls, method, line)
        },
    )

    /** Smali 呼叫目標的額外中文提示（常見敏感 API）。 */
    private fun smaliCallHint(cls: String, method: String, line: String): String = when {
        cls == "java.lang.Runtime" && method == "exec" -> "（執行系統指令）"
        cls == "java.lang.Class" && method == "forName" -> "（反射載入類別）"
        cls.contains("DexClassLoader") -> "（動態載入外部程式碼）"
        cls.contains("Cipher") -> "（加密操作）"
        cls.contains("HttpURLConnection") || cls.contains("OkHttp") -> "（網路請求）"
        cls == "android.content.Context" && method.startsWith("start") -> "（啟動元件）"
        cls.contains("SmsManager") -> "（簡訊操作）"
        cls.contains("LocationManager") -> "（定位操作）"
        else -> ""
    }

    // ───────────────────────── 風險彙總 ─────────────────────────

    private fun aggregateRisks(
        hits: List<RuleHit>,
        lines: List<LineExplanation>,
    ): List<RiskFinding> {
        val findings = mutableListOf<RiskFinding>()
        // 同一訊息合併行號
        val byMessage = linkedMapOf<String, MutableList<RuleHit>>()
        for (h in hits) {
            val msg = h.riskMessage ?: continue
            if (h.risk == RiskLevel.NONE) continue
            byMessage.getOrPut(msg) { mutableListOf() } += h
        }
        for ((msg, hs) in byMessage) {
            findings += RiskFinding(
                category = hs.first().category,
                level = hs.maxByOrNull { it.risk.ordinal }!!.risk,
                lineNumbers = hs.map { it.lineNumber }.distinct().sorted(),
                message = msg,
            )
        }
        // 組合風險：單看每行還好，組合起來要特別注意
        fun linesOf(cat: ExplainCategory): List<Int> =
            lines.filter { cat in it.categories }.map { it.lineNumber }
        val network = linesOf(ExplainCategory.NETWORK)
        val dynamic = linesOf(ExplainCategory.DYNAMIC_LOAD)
        val exec = linesOf(ExplainCategory.PROCESS_EXEC)
        val download = lines.filter {
            it.explanation.contains("下載") || it.code.contains("DownloadManager")
        }.map { it.lineNumber }
        if (network.isNotEmpty() && dynamic.isNotEmpty()) {
            findings += RiskFinding(
                ExplainCategory.DYNAMIC_LOAD, RiskLevel.HIGH,
                (network + dynamic).distinct().sorted(),
                "組合風險：同時有網路連線與動態載入程式碼，可能是從伺服器下載程式碼後執行（遠端控制／熱更新後門常見手法）",
            )
        }
        if (download.isNotEmpty() && exec.isNotEmpty()) {
            findings += RiskFinding(
                ExplainCategory.PROCESS_EXEC, RiskLevel.HIGH,
                (download + exec).distinct().sorted(),
                "組合風險：下載檔案後又執行外部程序，可能是下載並執行惡意程式",
            )
        }
        val reflection = linesOf(ExplainCategory.REFLECTION)
        if (reflection.isNotEmpty() && linesOf(ExplainCategory.OBFUSCATION).isNotEmpty()) {
            findings += RiskFinding(
                ExplainCategory.REFLECTION, RiskLevel.CAUTION,
                (reflection + linesOf(ExplainCategory.OBFUSCATION)).distinct().sorted(),
                "組合風險：反射加上字串藏匿，實際呼叫目標被刻意隱藏，需動態追蹤才能確認",
            )
        }
        return findings.sortedByDescending { it.level.ordinal }
    }

    // ───────────────────────── 混淆評分 ─────────────────────────

    /** 啟發式混淆評分 0–100 與原因。 */
    private fun obfuscation(code: String, lang: CodeLanguage): Pair<Int, List<String>> {
        var score = 0
        val reasons = mutableListOf<String>()
        // 短識別字比例：a.b、x1 之類的類別/方法名
        val identifiers = Regex("""\b([A-Za-z_$][\w$]*)\s*\(""").findAll(code)
            .map { it.groupValues[1] }
            .filter { it !in KEYWORDS }
            .toList()
        if (identifiers.size >= 5) {
            val short = identifiers.count { it.length <= 2 }
            val ratio = short.toDouble() / identifiers.size
            if (ratio >= 0.5) {
                score += 40
                reasons += "過半方法名只有 1–2 個字元（${short}/${identifiers.size}），典型的名稱混淆"
            } else if (ratio >= 0.3) {
                score += 20
                reasons += "短方法名比例偏高（${short}/${identifiers.size}）"
            }
        }
        // 單字母套件路徑 com.a.b.c
        if (Regex("""\b[a-z](\.[a-z]){2,}\b""").containsMatchIn(code)) {
            score += 15
            reasons += "出現單字母套件路徑（如 a.b.c）"
        }
        // 長 Base64 字串
        val b64 = Regex("\"[A-Za-z0-9+/]{60,}={0,2}\"").findAll(code).count()
        if (b64 > 0) {
            score += minOf(25, 10 + b64 * 5)
            reasons += "含 $b64 段長 Base64 字串，內容被編碼藏匿"
        }
        // Unicode 跳脫藏字串
        if (Regex("""(\\u[0-9a-fA-F]{4}){4,}""").containsMatchIn(code)) {
            score += 15
            reasons += "以 Unicode 跳脫藏匿字串"
        }
        // XOR 解密迴圈跡象
        if (code.contains("xor") || Regex("""\^\s*0x[0-9a-fA-F]+""").containsMatchIn(code)) {
            score += 10
            reasons += "含 XOR 運算，疑似字串解密"
        }
        // 反射 + 動態載入
        if (code.contains("Class.forName") || code.contains("DexClassLoader")) {
            score += 10
            reasons += "使用反射／動態載入隱藏呼叫關係"
        }
        return minOf(100, score) to reasons
    }

    private val KEYWORDS = setOf(
        "if", "for", "while", "when", "catch", "switch", "return", "new",
        "synchronized", "sizeof", "assert",
    )

    // ───────────────────────── 總覽 ─────────────────────────

    private fun buildSummary(
        lang: CodeLanguage,
        lines: List<LineExplanation>,
        counts: Map<ExplainCategory, Int>,
        risks: List<RiskFinding>,
        obfuscationScore: Int,
    ): String {
        val meaningful = counts.keys.filter {
            it != ExplainCategory.GENERAL && it != ExplainCategory.DECLARATION &&
                it != ExplainCategory.CONTROL_FLOW
        }
        val sb = StringBuilder()
        sb.append("這段 ${lang.name} 程式碼共 ${lines.size} 行")
        if (meaningful.isNotEmpty()) {
            sb.append("，主要涉及：")
            sb.append(meaningful.take(5).joinToString("、") { "${it.label}（${counts[it]} 行）" })
            sb.append("。")
        } else {
            sb.append("，以宣告與流程控制為主，未偵測到敏感操作。")
        }
        val high = risks.count { it.level == RiskLevel.HIGH }
        val caution = risks.count { it.level == RiskLevel.CAUTION }
        when {
            high > 0 -> sb.append("偵測到 $high 項高風險行為")
                .append(if (caution > 0) "與 $caution 項需注意行為" else "")
                .append("，請看下方風險提示逐項複查。")
            caution > 0 -> sb.append("有 $caution 項需注意行為，請看下方風險提示。")
            risks.isNotEmpty() -> sb.append("有 ${risks.size} 項資訊提示。")
            else -> sb.append("未偵測到需特別注意的行為。")
        }
        if (obfuscationScore >= 50) {
            sb.append("程式碼混淆程度高，名稱與字串多被刻意隱藏，靜態閱讀困難，建議搭配動態追蹤。")
        } else if (obfuscationScore >= 25) {
            sb.append("程式碼有一定混淆跡象。")
        }
        return sb.toString()
    }
}
