package com.estelle.apkexplorer.core

import java.io.File

/**
 * 人工翻譯核心：翻譯記憶、詞彙表、手動編輯工作階段、Android strings.xml 批次翻譯。
 * 純 JVM、無 UI。機器翻譯（Google/Bing）結果可存入記憶，人工修訂後以 MANUAL 覆蓋，
 * 之後同句直接命中記憶，不再打網路。
 */

data class TranslationEntry(
    val sourceText: String,
    val translatedText: String,
    val sourceLang: String,
    val targetLang: String,
    val engine: TranslateEngine,
    val updatedAt: Long = System.currentTimeMillis(),
    val note: String = "",
)

/**
 * 翻譯記憶：以 (來源語言, 目標語言, 正規化原文) 為鍵。
 * 可存/讀檔案（TSV + 跳脫，一行一筆），方便備份與跨專案共用。
 */
class TranslationMemory {
    private val entries = LinkedHashMap<String, TranslationEntry>()

    val size: Int get() = entries.size

    private fun key(source: String, sourceLang: String, targetLang: String) =
        "${LangCodes.normalize(sourceLang)}\t${LangCodes.normalize(targetLang)}\t${normalizeText(source)}"

    fun put(entry: TranslationEntry) {
        entries[key(entry.sourceText, entry.sourceLang, entry.targetLang)] = entry
    }

    fun put(result: TranslationResult) = put(
        TranslationEntry(result.sourceText, result.translatedText,
            result.detectedSourceLang ?: result.sourceLang, result.targetLang, result.engine))

    /** 人工譯文：永遠覆蓋機器結果。 */
    fun putManual(source: String, translated: String, sourceLang: String, targetLang: String, note: String = "") =
        put(TranslationEntry(source, translated, sourceLang, targetLang, TranslateEngine.MANUAL, note = note))

    fun get(source: String, sourceLang: String, targetLang: String): TranslationEntry? =
        entries[key(source, sourceLang, targetLang)]
            // auto 來源時，任何已存的來源語言都可命中同目標語言
            ?: if (LangCodes.normalize(sourceLang) == "auto")
                entries.values.firstOrNull {
                    it.targetLang == LangCodes.normalize(targetLang) &&
                        normalizeText(it.sourceText) == normalizeText(source)
                } else null

    fun remove(source: String, sourceLang: String, targetLang: String): Boolean =
        entries.remove(key(source, sourceLang, targetLang)) != null

    fun all(): List<TranslationEntry> = entries.values.toList()

    fun clear() = entries.clear()

    fun saveTo(file: File) {
        file.parentFile?.mkdirs()
        file.writeText(all().joinToString("\n") { e ->
            listOf(e.sourceLang, e.targetLang, e.engine.name, e.updatedAt.toString(),
                esc(e.sourceText), esc(e.translatedText), esc(e.note)).joinToString("\t")
        } + if (entries.isEmpty()) "" else "\n", Charsets.UTF_8)
    }

    fun loadFrom(file: File): Int {
        if (!file.exists()) return 0
        var count = 0
        file.readLines(Charsets.UTF_8).forEach { line ->
            if (line.isBlank()) return@forEach
            val p = line.split("\t")
            if (p.size < 6) return@forEach
            put(TranslationEntry(unesc(p[4]), unesc(p[5]), p[0], p[1],
                runCatching { TranslateEngine.valueOf(p[2]) }.getOrDefault(TranslateEngine.MANUAL),
                p[3].toLongOrNull() ?: 0L, if (p.size > 6) unesc(p[6]) else ""))
            count++
        }
        return count
    }

    companion object {
        fun normalizeText(s: String): String = s.trim().replace(Regex("\\s+"), " ")
        private fun esc(s: String) = s.replace("\\", "\\\\").replace("\t", "\\t")
            .replace("\n", "\\n").replace("\r", "\\r")
        private fun unesc(s: String): String {
            val sb = StringBuilder(); var i = 0
            while (i < s.length) {
                if (s[i] == '\\' && i + 1 < s.length) {
                    when (s[i + 1]) {
                        't' -> sb.append('\t'); 'n' -> sb.append('\n')
                        'r' -> sb.append('\r'); '\\' -> sb.append('\\')
                        else -> { sb.append(s[i]); sb.append(s[i + 1]) }
                    }
                    i += 2
                } else sb.append(s[i++])
            }
            return sb.toString()
        }
    }
}

/**
 * 詞彙表：固定術語譯法。翻譯前可把原文術語換成佔位符保護、譯後還原成指定譯法，
 * 也可檢查譯文是否漏用術語譯法（人工校對用）。
 */
class Glossary {
    data class Term(val source: String, val target: String, val sourceLang: String, val targetLang: String)

    private val terms = mutableListOf<Term>()
    val size: Int get() = terms.size

    fun add(source: String, target: String, sourceLang: String, targetLang: String) {
        terms.removeAll { it.source == source && it.sourceLang == LangCodes.normalize(sourceLang) &&
            it.targetLang == LangCodes.normalize(targetLang) }
        terms += Term(source, target, LangCodes.normalize(sourceLang), LangCodes.normalize(targetLang))
    }

    /** 全部術語（備份匯出用）。 */
    fun all(): List<Term> = terms.toList()

    fun clear() = terms.clear()

    fun termsFor(sourceLang: String, targetLang: String): List<Term> =
        terms.filter { it.targetLang == LangCodes.normalize(targetLang) &&
            (LangCodes.normalize(sourceLang) == "auto" || it.sourceLang == LangCodes.normalize(sourceLang)) }
            .sortedByDescending { it.source.length } // 長詞優先，避免短詞先吃掉

    /** 把原文中的術語換成佔位符，回傳 (處理後文字, 還原函式所需的對照)。 */
    fun protect(text: String, sourceLang: String, targetLang: String): Pair<String, Map<String, String>> {
        var out = text
        val map = LinkedHashMap<String, String>()
        var n = 0
        for (term in termsFor(sourceLang, targetLang)) {
            if (term.source.isEmpty() || !out.contains(term.source)) continue
            val token = "\uE000${n++}\uE001"
            out = out.replace(term.source, token)
            map[token] = term.target
        }
        return out to map
    }

    fun restore(text: String, map: Map<String, String>): String =
        map.entries.fold(text) { acc, (token, target) -> acc.replace(token, target) }

    /** 檢查：原文出現的術語，譯文是否用了指定譯法。回傳未遵守的術語。 */
    fun check(source: String, translated: String, sourceLang: String, targetLang: String): List<Term> =
        termsFor(sourceLang, targetLang).filter { source.contains(it.source) && !translated.contains(it.target) }

    fun saveTo(file: File) {
        file.parentFile?.mkdirs()
        file.writeText(terms.joinToString("\n") {
            listOf(it.sourceLang, it.targetLang, it.source, it.target).joinToString("\t")
        } + if (terms.isEmpty()) "" else "\n", Charsets.UTF_8)
    }

    fun loadFrom(file: File): Int {
        if (!file.exists()) return 0
        var count = 0
        file.readLines(Charsets.UTF_8).forEach { line ->
            val p = line.split("\t")
            if (p.size == 4) { add(p[2], p[3], p[0], p[1]); count++ }
        }
        return count
    }
}

/** Android strings.xml 的一筆字串。 */
data class StringEntry(
    val name: String,
    val value: String,
    val translatable: Boolean = true,
    val formatted: Boolean = true,
)

object AndroidStringsXml {
    private val STRING_RE = Regex(
        """<string\s+([^>]*)>(.*?)</string>""", RegexOption.DOT_MATCHES_ALL)
    private val ATTR_RE = Regex("""(\w+)="([^"]*)"""")

    /** 解析 strings.xml 的 <string>（string-array/plurals 不在此批次範圍）。 */
    fun parse(xml: String): List<StringEntry> = STRING_RE.findAll(xml).map { m ->
        val attrs = ATTR_RE.findAll(m.groupValues[1]).associate { it.groupValues[1] to it.groupValues[2] }
        StringEntry(
            name = attrs["name"] ?: "",
            value = unescapeXml(m.groupValues[2].trim()),
            translatable = attrs["translatable"] != "false",
            formatted = attrs["formatted"] != "false",
        )
    }.filter { it.name.isNotEmpty() }.toList()

    /** 產出 values-<lang>/strings.xml 內容；只輸出有譯文且可翻譯的項目。 */
    fun build(entries: List<StringEntry>, translations: Map<String, String>): String {
        val sb = StringBuilder("<?xml version=\"1.0\" encoding=\"utf-8\"?>\n<resources>\n")
        for (e in entries) {
            if (!e.translatable) continue
            val t = translations[e.name] ?: continue
            val formatted = if (!e.formatted) " formatted=\"false\"" else ""
            sb.append("    <string name=\"${e.name}\"$formatted>${escapeXml(t)}</string>\n")
        }
        return sb.append("</resources>\n").toString()
    }

    fun escapeXml(s: String): String = s.replace("&", "&amp;").replace("<", "&lt;")
        .replace(">", "&gt;").replace("'", "\\'").replace("\"", "\\\"")

    fun unescapeXml(s: String): String = s.replace("\\'", "'").replace("\\\"", "\"")
        .replace("&lt;", "<").replace("&gt;", ">").replace("&amp;", "&")
}

/**
 * 格式佔位符保護：%1$s、%d、%%、{0}、\n、HTML 標籤在送翻譯前換成私用區 token，
 * 譯後還原，避免引擎改壞格式字串導致 App 崩潰。
 */
object PlaceholderGuard {
    private val PATTERN = Regex(
        """%\d+\$[a-zA-Z]|%[a-zA-Z%]|\{\d+\}|\\[ntr]|</?[a-zA-Z][^>]*>""")

    fun protect(text: String): Pair<String, Map<String, String>> {
        val map = LinkedHashMap<String, String>()
        var n = 0
        val out = PATTERN.replace(text) { m ->
            val token = "\uE100${n++}\uE101"
            map[token] = m.value
            token
        }
        return out to map
    }

    fun restore(text: String, map: Map<String, String>): String =
        map.entries.fold(text) { acc, (token, original) -> acc.replace(token, original) }

    /** 譯文佔位符是否與原文一致（人工/機器譯文校驗）。 */
    fun placeholdersOf(text: String): List<String> = PATTERN.findAll(text).map { it.value }.sorted().toList()
    fun isConsistent(source: String, translated: String): Boolean =
        placeholdersOf(source) == placeholdersOf(translated)
}

enum class EntryStatus { UNTRANSLATED, MACHINE, MANUAL, REVIEWED }

/** 人工翻譯工作階段：一批字串逐筆編輯、追蹤進度、匯出。 */
class ManualTranslationSession(val entries: List<StringEntry>, val sourceLang: String, val targetLang: String) {
    class Item(val entry: StringEntry) {
        var translation: String = ""
        var status: EntryStatus = EntryStatus.UNTRANSLATED
        var note: String = ""
    }

    val items: List<Item> = entries.filter { it.translatable }.map { Item(it) }
    private val byName = items.associateBy { it.entry.name }

    fun item(name: String): Item? = byName[name]

    /** 手動編輯譯文（標記 MANUAL）。 */
    fun setTranslation(name: String, text: String, note: String = "") {
        val item = byName[name] ?: throw IllegalArgumentException("找不到字串：$name")
        item.translation = text
        item.status = if (text.isBlank()) EntryStatus.UNTRANSLATED else EntryStatus.MANUAL
        if (note.isNotEmpty()) item.note = note
    }

    /** 套用機器翻譯結果（不覆蓋已人工編輯的項目）。 */
    fun applyMachine(name: String, text: String) {
        val item = byName[name] ?: return
        if (item.status == EntryStatus.MANUAL || item.status == EntryStatus.REVIEWED) return
        item.translation = text
        item.status = if (text.isBlank()) EntryStatus.UNTRANSLATED else EntryStatus.MACHINE
    }

    fun markReviewed(name: String) { byName[name]?.status = EntryStatus.REVIEWED }

    fun nextUntranslated(): Item? = items.firstOrNull { it.status == EntryStatus.UNTRANSLATED }
    fun progress(): Pair<Int, Int> = items.count { it.translation.isNotBlank() } to items.size

    /** 佔位符不一致的項目（匯出前警告）。 */
    fun placeholderWarnings(): List<Item> =
        items.filter { it.translation.isNotBlank() && !PlaceholderGuard.isConsistent(it.entry.value, it.translation) }

    fun translations(): Map<String, String> =
        items.filter { it.translation.isNotBlank() }.associate { it.entry.name to it.translation }

    fun toStringsXml(): String = AndroidStringsXml.build(entries, translations())

    /** 把人工/已審譯文寫回翻譯記憶，供之後批次命中。 */
    fun commitToMemory(memory: TranslationMemory) {
        items.filter { it.translation.isNotBlank() &&
            (it.status == EntryStatus.MANUAL || it.status == EntryStatus.REVIEWED) }
            .forEach { memory.putManual(it.entry.value, it.translation, sourceLang, targetLang, it.note) }
    }
}

/**
 * 翻譯服務門面：預設 Google，可切 Bing；先查翻譯記憶，命中不打網路；
 * 機器結果自動存入記憶；詞彙表術語保護後送譯、譯後還原指定譯法。
 */
class TranslationService(
    private val transport: HttpTransport = UrlConnectionTransport(),
    val memory: TranslationMemory = TranslationMemory(),
    val glossary: Glossary = Glossary(),
    var engine: TranslateEngine = TranslateEngine.GOOGLE,
) {
    private val google by lazy { GoogleTranslator(transport) }
    private val bing by lazy { BingTranslator(transport) }

    private fun machine(): Translator = when (engine) {
        TranslateEngine.BING -> bing
        else -> google // GOOGLE 為預設；MANUAL/MEMORY 不走機器時也以 Google 兜底
    }

    fun translate(text: String, sourceLang: String = "auto", targetLang: String,
                  useMemory: Boolean = true): TranslationResult {
        if (useMemory) memory.get(text, sourceLang, targetLang)?.let {
            return TranslationResult(text, it.translatedText, it.sourceLang, it.targetLang,
                TranslateEngine.MEMORY, it.sourceLang)
        }
        val (protectedText, termMap) = glossary.protect(text, sourceLang, targetLang)
        val result = machine().translate(protectedText, sourceLang, targetLang)
        val restored = glossary.restore(result.translatedText, termMap)
        val final = result.copy(sourceText = text, translatedText = restored)
        memory.put(final)
        return final
    }

    /**
     * strings 批次翻譯：跳過 translatable=false；佔位符保護；
     * 記憶命中直接用；可取消、進度回報。回傳 name -> 譯文。
     */
    fun translateStrings(
        entries: List<StringEntry>,
        sourceLang: String = "auto",
        targetLang: String,
        onProgress: ((done: Int, total: Int, name: String) -> Unit)? = null,
        isCancelled: () -> Boolean = { false },
    ): Map<String, String> {
        val todo = entries.filter { it.translatable && it.value.isNotBlank() }
        val out = LinkedHashMap<String, String>()
        todo.forEachIndexed { index, entry ->
            if (isCancelled()) return out
            // 先以原文查記憶（人工譯文存的是原文，含佔位符）
            memory.get(entry.value, sourceLang, targetLang)?.let {
                out[entry.name] = it.translatedText
                onProgress?.invoke(index + 1, todo.size, entry.name)
                return@forEachIndexed
            }
            val (guarded, placeholders) = PlaceholderGuard.protect(entry.value)
            val result = translate(guarded, sourceLang, targetLang)
            out[entry.name] = PlaceholderGuard.restore(result.translatedText, placeholders)
            onProgress?.invoke(index + 1, todo.size, entry.name)
        }
        return out
    }
}
