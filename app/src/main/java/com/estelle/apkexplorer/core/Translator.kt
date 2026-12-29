package com.estelle.apkexplorer.core

import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder

/**
 * 即時翻譯核心：Google（預設）/ Bing 公開網頁端點，純 JVM、無 UI、無第三方依賴。
 *
 * 注意：兩個端點都是公開網頁版的非官方介面（Google `gtx`、Bing Translator 網頁），
 * 免金鑰但可能改版、限流或要求驗證；解析失敗會丟 [TranslationException]，
 * 呼叫端可切換引擎或改人工翻譯。網路層抽成 [HttpTransport] 可注入，
 * 單元測試用假 transport 驗證 URL 組裝與回應解析，不真連。
 */

enum class TranslateEngine { GOOGLE, BING, MANUAL, MEMORY }

class TranslationException(message: String, cause: Throwable? = null) : Exception(message, cause)

data class TranslationResult(
    val sourceText: String,
    val translatedText: String,
    val sourceLang: String,
    val targetLang: String,
    val engine: TranslateEngine,
    val detectedSourceLang: String? = null,
)

/** 可注入的 HTTP 層；實作負責逾時與編碼，介面只回傳回應本文。 */
interface HttpTransport {
    fun get(url: String, headers: Map<String, String> = emptyMap()): String
    fun postForm(url: String, headers: Map<String, String> = emptyMap(), form: Map<String, String>): String
}

/** 預設實作：HttpURLConnection。Android 與 JVM 皆可用，不需額外依賴。 */
class UrlConnectionTransport(
    private val connectTimeoutMs: Int = 10_000,
    private val readTimeoutMs: Int = 15_000,
) : HttpTransport {
    override fun get(url: String, headers: Map<String, String>): String =
        request(url, "GET", headers, null)

    override fun postForm(url: String, headers: Map<String, String>, form: Map<String, String>): String {
        val body = form.entries.joinToString("&") { (k, v) -> "${enc(k)}=${enc(v)}" }
        return request(
            url, "POST",
            headers + ("Content-Type" to "application/x-www-form-urlencoded"),
            body.toByteArray(Charsets.UTF_8),
        )
    }

    private fun request(url: String, method: String, headers: Map<String, String>, body: ByteArray?): String {
        val conn = URL(url).openConnection() as HttpURLConnection
        try {
            conn.requestMethod = method
            conn.connectTimeout = connectTimeoutMs
            conn.readTimeout = readTimeoutMs
            conn.setRequestProperty("User-Agent", USER_AGENT)
            headers.forEach { (k, v) -> conn.setRequestProperty(k, v) }
            if (body != null) {
                conn.doOutput = true
                conn.outputStream.use { it.write(body) }
            }
            val code = conn.responseCode
            val stream = if (code in 200..299) conn.inputStream else conn.errorStream
            val text = stream?.bufferedReader(Charsets.UTF_8)?.use { it.readText() } ?: ""
            if (code !in 200..299) throw TranslationException("HTTP $code: ${text.take(200)}")
            return text
        } catch (e: IOException) {
            throw TranslationException("網路請求失敗：${e.message}", e)
        } finally {
            conn.disconnect()
        }
    }

    companion object {
        const val USER_AGENT =
            "Mozilla/5.0 (Linux; Android 14) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120.0 Mobile Safari/537.36"
        internal fun enc(s: String): String = URLEncoder.encode(s, "UTF-8")
    }
}

interface Translator {
    val engine: TranslateEngine
    /** 同步翻譯（呼叫端放 IO dispatcher）；[sourceLang] 可為 "auto"。 */
    fun translate(text: String, sourceLang: String = "auto", targetLang: String): TranslationResult
    fun translateBatch(texts: List<String>, sourceLang: String = "auto", targetLang: String): List<TranslationResult> =
        texts.map { translate(it, sourceLang, targetLang) }
}

/** 語言代碼正規化與各引擎對照。 */
object LangCodes {
    fun normalize(code: String): String = when (code.trim().lowercase().replace('_', '-')) {
        "auto", "" -> "auto"
        "zh-tw", "zh-hant", "zh-hk", "zh-mo" -> "zh-TW"
        "zh-cn", "zh-hans", "zh-sg", "zh" -> "zh-CN"
        else -> code.trim()
    }

    /** Bing 用 zh-Hant / zh-Hans，其餘多與 Google 相同。 */
    fun forBing(code: String): String = when (normalize(code)) {
        "zh-TW" -> "zh-Hant"
        "zh-CN" -> "zh-Hans"
        "auto" -> "auto-detect"
        else -> normalize(code)
    }

    fun forGoogle(code: String): String = normalize(code)
}

/**
 * Google 翻譯公開端點（gtx）：GET translate.googleapis.com/translate_a/single
 * 回應為巢狀陣列：[[["譯文","原文",...],...], null, "偵測語言", ...]
 */
class GoogleTranslator(private val transport: HttpTransport = UrlConnectionTransport()) : Translator {
    override val engine = TranslateEngine.GOOGLE

    override fun translate(text: String, sourceLang: String, targetLang: String): TranslationResult {
        if (text.isBlank()) return TranslationResult(text, text, sourceLang, targetLang, engine)
        val chunks = splitChunks(text)
        var detected: String? = null
        val out = StringBuilder()
        for (chunk in chunks) {
            val body = transport.get(buildUrl(chunk, sourceLang, targetLang))
            val (translated, det) = parseResponse(body)
            if (detected == null) detected = det
            out.append(translated)
        }
        return TranslationResult(text, out.toString(), LangCodes.normalize(sourceLang),
            LangCodes.normalize(targetLang), engine, detected)
    }

    fun buildUrl(text: String, sourceLang: String, targetLang: String): String =
        "https://translate.googleapis.com/translate_a/single?client=gtx" +
            "&sl=${LangCodes.forGoogle(sourceLang)}&tl=${LangCodes.forGoogle(targetLang)}" +
            "&dt=t&q=${UrlConnectionTransport.enc(text)}"

    /** 解析 gtx 回應；回傳 (譯文, 偵測到的來源語言)。 */
    fun parseResponse(body: String): Pair<String, String?> {
        val root = MiniJson.parse(body) as? List<*>
            ?: throw TranslationException("Google 回應格式異常")
        val segments = root.getOrNull(0) as? List<*>
            ?: throw TranslationException("Google 回應缺少譯文段落")
        val sb = StringBuilder()
        for (seg in segments) {
            val arr = seg as? List<*> ?: continue
            (arr.getOrNull(0) as? String)?.let { sb.append(it) }
        }
        if (sb.isEmpty()) throw TranslationException("Google 回應譯文為空")
        return sb.toString() to (root.getOrNull(2) as? String)
    }

    companion object {
        const val MAX_CHUNK = 1800

        /** 長文分段：優先在換行、句號處切，避免切斷句子；段落原樣拼接。 */
        fun splitChunks(text: String, max: Int = MAX_CHUNK): List<String> {
            if (text.length <= max) return listOf(text)
            val chunks = mutableListOf<String>()
            var rest = text
            while (rest.length > max) {
                val window = rest.substring(0, max)
                var cut = maxOf(window.lastIndexOf('\n'), window.lastIndexOf('。'),
                    window.lastIndexOf(". "), window.lastIndexOf(' '))
                if (cut < max / 2) cut = max - 1
                chunks += rest.substring(0, cut + 1)
                rest = rest.substring(cut + 1)
            }
            if (rest.isNotEmpty()) chunks += rest
            return chunks
        }
    }
}

/**
 * Bing 翻譯公開網頁端點：先 GET bing.com/translator 抓 key/token，
 * 再 POST ttranslatev3。token 快取，失效時重抓一次。
 * 回應：[{"detectedLanguage":{"language":"en"},"translations":[{"text":"譯文","to":"zh-Hant"}]}]
 */
class BingTranslator(private val transport: HttpTransport = UrlConnectionTransport()) : Translator {
    override val engine = TranslateEngine.BING

    @Volatile private var cached: BingSession? = null

    data class BingSession(val key: String, val token: String, val ig: String, val iid: String)

    override fun translate(text: String, sourceLang: String, targetLang: String): TranslationResult {
        if (text.isBlank()) return TranslationResult(text, text, sourceLang, targetLang, engine)
        val session = cached ?: fetchSession().also { cached = it }
        return try {
            doTranslate(text, sourceLang, targetLang, session)
        } catch (e: TranslationException) {
            // token 可能過期：重抓一次再試，仍失敗就往上丟
            cached = null
            doTranslate(text, sourceLang, targetLang, fetchSession().also { cached = it })
        }
    }

    private fun doTranslate(text: String, sourceLang: String, targetLang: String, s: BingSession): TranslationResult {
        val url = "https://www.bing.com/ttranslatev3?isVertical=1&IG=${s.ig}&IID=${s.iid}"
        val body = transport.postForm(url, form = buildForm(text, sourceLang, targetLang, s))
        val (translated, detected) = parseResponse(body)
        return TranslationResult(text, translated, LangCodes.normalize(sourceLang),
            LangCodes.normalize(targetLang), engine, detected)
    }

    fun buildForm(text: String, sourceLang: String, targetLang: String, s: BingSession): Map<String, String> =
        linkedMapOf(
            "fromLang" to LangCodes.forBing(sourceLang),
            "to" to LangCodes.forBing(targetLang),
            "text" to text,
            "key" to s.key,
            "token" to s.token,
        )

    fun fetchSession(): BingSession {
        val html = transport.get("https://www.bing.com/translator")
        return parseSession(html)
    }

    /** 從 translator 頁面 HTML 抽 key/token/IG/IID。 */
    fun parseSession(html: String): BingSession {
        val params = Regex("""params_AbusePreventionHelper\s*=\s*\[(\d+),"([^"]+)"""")
            .find(html) ?: throw TranslationException("Bing 頁面找不到 token（端點可能已改版）")
        val ig = Regex("""IG:"([0-9A-Fa-f]+)"""").find(html)?.groupValues?.get(1) ?: ""
        val iid = Regex("""data-iid="([^"]+)"""").find(html)?.groupValues?.get(1) ?: "translator.5028"
        return BingSession(params.groupValues[1], params.groupValues[2], ig, iid)
    }

    fun parseResponse(body: String): Pair<String, String?> {
        val root = MiniJson.parse(body) as? List<*>
            ?: throw TranslationException("Bing 回應格式異常：${body.take(120)}")
        val first = root.getOrNull(0) as? Map<*, *>
            ?: throw TranslationException("Bing 回應缺少結果")
        val translations = first["translations"] as? List<*>
            ?: throw TranslationException("Bing 回應缺少 translations")
        val text = (translations.getOrNull(0) as? Map<*, *>)?.get("text") as? String
            ?: throw TranslationException("Bing 譯文為空")
        val detected = (first["detectedLanguage"] as? Map<*, *>)?.get("language") as? String
        return text to detected
    }
}

/** 極簡 JSON 解析器（物件/陣列/字串/數字/布林/null），避免依賴 org.json。 */
internal object MiniJson {
    fun parse(text: String): Any? {
        val p = Parser(text)
        val v = p.value()
        p.ws()
        if (!p.end()) throw TranslationException("JSON 尾端有多餘內容")
        return v
    }

    private class Parser(private val s: String) {
        private var i = 0
        fun end() = i >= s.length
        fun ws() { while (i < s.length && s[i].isWhitespace()) i++ }

        fun value(): Any? {
            ws()
            if (end()) throw TranslationException("JSON 意外結束")
            return when (s[i]) {
                '{' -> obj()
                '[' -> arr()
                '"' -> str()
                't' -> lit("true", true)
                'f' -> lit("false", false)
                'n' -> lit("null", null)
                else -> num()
            }
        }

        private fun lit(word: String, v: Any?): Any? {
            if (!s.startsWith(word, i)) throw TranslationException("JSON 字面值異常 @$i")
            i += word.length
            return v
        }

        private fun obj(): Map<String, Any?> {
            i++; ws()
            val map = LinkedHashMap<String, Any?>()
            if (!end() && s[i] == '}') { i++; return map }
            while (true) {
                ws(); val k = str(); ws()
                if (end() || s[i] != ':') throw TranslationException("JSON 物件缺 ':' @$i")
                i++
                map[k] = value()
                ws()
                if (end()) throw TranslationException("JSON 物件未結束")
                when (s[i]) { ',' -> i++; '}' -> { i++; return map }
                    else -> throw TranslationException("JSON 物件分隔異常 @$i") }
            }
        }

        private fun arr(): List<Any?> {
            i++; ws()
            val list = mutableListOf<Any?>()
            if (!end() && s[i] == ']') { i++; return list }
            while (true) {
                list += value()
                ws()
                if (end()) throw TranslationException("JSON 陣列未結束")
                when (s[i]) { ',' -> i++; ']' -> { i++; return list }
                    else -> throw TranslationException("JSON 陣列分隔異常 @$i") }
            }
        }

        private fun str(): String {
            if (s[i] != '"') throw TranslationException("JSON 字串異常 @$i")
            i++
            val sb = StringBuilder()
            while (i < s.length) {
                when (val c = s[i++]) {
                    '"' -> return sb.toString()
                    '\\' -> {
                        if (i >= s.length) break
                        when (val e = s[i++]) {
                            '"' -> sb.append('"'); '\\' -> sb.append('\\'); '/' -> sb.append('/')
                            'b' -> sb.append('\b'); 'f' -> sb.append('\u000C')
                            'n' -> sb.append('\n'); 'r' -> sb.append('\r'); 't' -> sb.append('\t')
                            'u' -> {
                                if (i + 4 > s.length) throw TranslationException("JSON \\u 截斷")
                                sb.append(s.substring(i, i + 4).toInt(16).toChar()); i += 4
                            }
                            else -> throw TranslationException("JSON 跳脫異常 \\$e")
                        }
                    }
                    else -> sb.append(c)
                }
            }
            throw TranslationException("JSON 字串未結束")
        }

        private fun num(): Double {
            val start = i
            while (i < s.length && s[i] in "-+0123456789.eE") i++
            if (start == i) throw TranslationException("JSON 數值異常 @$i")
            return s.substring(start, i).toDoubleOrNull()
                ?: throw TranslationException("JSON 數值無法解析 @$start")
        }
    }
}
