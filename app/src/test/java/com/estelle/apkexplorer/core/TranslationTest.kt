package com.estelle.apkexplorer.core

import org.junit.Assert.*
import org.junit.Test
import java.io.File
import java.nio.file.Files

class TranslationTest {

    /** 假 transport：記錄請求、回罐頭回應，絕不真連網路。 */
    private class FakeTransport(
        var getHandler: (String) -> String = { throw AssertionError("未預期的 GET $it") },
        var postHandler: (String, Map<String, String>) -> String =
            { url, _ -> throw AssertionError("未預期的 POST $url") },
    ) : HttpTransport {
        val gets = mutableListOf<String>()
        val posts = mutableListOf<Pair<String, Map<String, String>>>()
        override fun get(url: String, headers: Map<String, String>): String {
            gets += url; return getHandler(url)
        }
        override fun postForm(url: String, headers: Map<String, String>, form: Map<String, String>): String {
            posts += url to form; return postHandler(url, form)
        }
    }

    private fun googleBody(translated: String, detected: String = "en") =
        """[[["$translated","Hello",null,null,10]],null,"$detected"]"""

    @Test fun googleUrlAndParse() {
        val fake = FakeTransport(getHandler = { googleBody("你好") })
        val t = GoogleTranslator(fake)
        val url = t.buildUrl("Hello world", "auto", "zh-TW")
        assertTrue(url.startsWith("https://translate.googleapis.com/translate_a/single?client=gtx"))
        assertTrue(url.contains("sl=auto")); assertTrue(url.contains("tl=zh-TW"))
        assertTrue(url.contains("q=Hello+world"))
        val r = t.translate("Hello", "auto", "zh-TW")
        assertEquals("你好", r.translatedText)
        assertEquals("en", r.detectedSourceLang)
        assertEquals(TranslateEngine.GOOGLE, r.engine)
        // 多段拼接
        val (joined, det) = t.parseResponse("""[[["你","Hel"],["好","lo"]],null,"en"]""")
        assertEquals("你好", joined); assertEquals("en", det)
        // 壞回應丟例外
        try { t.parseResponse("""{"error":1}"""); fail("應丟 TranslationException") }
        catch (e: TranslationException) { /* expected */ }
    }

    @Test fun googleChunking() {
        val long = "句。".repeat(2000) // 4000 字
        val chunks = GoogleTranslator.splitChunks(long)
        assertTrue(chunks.size >= 3)
        assertTrue(chunks.all { it.length <= GoogleTranslator.MAX_CHUNK })
        assertEquals(long, chunks.joinToString(""))
    }

    @Test fun bingSessionParseAndTranslate() {
        val html = """<script>var params_AbusePreventionHelper = [123456,"tok_abc",3600000]; IG:"ABC123";</script>
            <div data-iid="translator.5029"></div>"""
        val fake = FakeTransport(
            getHandler = { html },
            postHandler = { _, _ ->
                """[{"detectedLanguage":{"language":"en","score":1.0},
                    "translations":[{"text":"你好","to":"zh-Hant"}]}]"""
            })
        val t = BingTranslator(fake)
        val s = t.parseSession(html)
        assertEquals("123456", s.key); assertEquals("tok_abc", s.token)
        assertEquals("ABC123", s.ig); assertEquals("translator.5029", s.iid)
        val r = t.translate("Hello", "auto", "zh-TW")
        assertEquals("你好", r.translatedText)
        assertEquals("en", r.detectedSourceLang)
        assertEquals(1, fake.gets.size) // token 只抓一次
        val form = fake.posts.single().second
        assertEquals("auto-detect", form["fromLang"])
        assertEquals("zh-Hant", form["to"]) // zh-TW -> zh-Hant
        assertEquals("tok_abc", form["token"])
        // 第二次翻譯用快取 session，不再 GET
        t.translate("Hello", "en", "zh-CN")
        assertEquals(1, fake.gets.size)
        assertEquals("zh-Hans", fake.posts[1].second["to"])
    }

    @Test fun memoryAndGlossaryPersistence() {
        val dir = Files.createTempDirectory("tm-test").toFile()
        val memory = TranslationMemory()
        memory.putManual("Settings", "設定", "en", "zh-TW")
        memory.put(TranslationResult("Hello", "你好", "en", "zh-TW", TranslateEngine.GOOGLE, "en"))
        assertEquals("設定", memory.get("  Settings ", "en", "zh-TW")?.translatedText)
        assertEquals("你好", memory.get("Hello", "auto", "zh-TW")?.translatedText) // auto 命中
        val file = File(dir, "memory.tsv")
        memory.saveTo(file)
        val loaded = TranslationMemory()
        assertEquals(2, loaded.loadFrom(file))
        assertEquals(TranslateEngine.MANUAL, loaded.get("Settings", "en", "zh-TW")?.engine)
        assertTrue(loaded.remove("Settings", "en", "zh-TW"))
        assertNull(loaded.get("Settings", "en", "zh-TW"))

        val glossary = Glossary()
        glossary.add("Settings", "設定", "en", "zh-TW")
        glossary.add("App Settings", "應用程式設定", "en", "zh-TW")
        val (protectedText, map) = glossary.protect("Open App Settings now", "en", "zh-TW")
        assertFalse(protectedText.contains("Settings")) // 長詞優先整段保護
        assertEquals("開啟應用程式設定", glossary.restore("開啟${map.keys.single()}", map))
        assertEquals(1, glossary.check("Open Settings", "開啟設置", "en", "zh-TW").size)
        assertTrue(glossary.check("Open Settings", "開啟設定", "en", "zh-TW").isEmpty())
        val gFile = File(dir, "glossary.tsv")
        glossary.saveTo(gFile)
        assertEquals(2, Glossary().loadFrom(gFile))
    }

    @Test fun stringsXmlParseBuildAndPlaceholders() {
        val xml = """<?xml version="1.0" encoding="utf-8"?>
            <resources>
                <string name="app_name">My App</string>
                <string name="welcome">Hello %1${'$'}s, you have %d messages</string>
                <string name="api_key" translatable="false">abc123</string>
                <string name="quote">It\'s fine</string>
            </resources>"""
        val entries = AndroidStringsXml.parse(xml)
        assertEquals(4, entries.size)
        assertEquals("Hello %1\$s, you have %d messages", entries[1].value)
        assertFalse(entries[2].translatable)
        assertEquals("It's fine", entries[3].value)
        val built = AndroidStringsXml.build(entries,
            mapOf("app_name" to "我的應用", "welcome" to "你好 %1\$s，你有 %d 則訊息", "api_key" to "不該輸出"))
        assertTrue(built.contains("我的應用"))
        assertFalse(built.contains("不該輸出")) // translatable=false 不輸出

        val (guarded, map) = PlaceholderGuard.protect("Hello %1\$s <b>%d</b>\\n")
        assertFalse(guarded.contains("%1"))
        assertEquals("Hello %1\$s <b>%d</b>\\n", PlaceholderGuard.restore(guarded, map))
        assertTrue(PlaceholderGuard.isConsistent("Hi %s", "嗨 %s"))
        assertFalse(PlaceholderGuard.isConsistent("Hi %s", "嗨"))
    }

    @Test fun serviceDefaultGoogleMemoryAndBatch() {
        var calls = 0
        val fake = FakeTransport(getHandler = { url ->
            calls++
            // 模擬引擎：回傳固定譯文（佔位符 token 原樣保留在 q 之外驗證還原）
            val q = java.net.URLDecoder.decode(url.substringAfter("&q="), "UTF-8")
            googleBody("譯:$q")
        })
        val service = TranslationService(transport = fake)
        assertEquals(TranslateEngine.GOOGLE, service.engine) // Google 預設
        val r1 = service.translate("Hello", "en", "zh-TW")
        assertEquals("譯:Hello", r1.translatedText)
        val r2 = service.translate("Hello", "en", "zh-TW") // 記憶命中，不打網路
        assertEquals(TranslateEngine.MEMORY, r2.engine)
        assertEquals(1, calls)

        // strings 批次：跳過 translatable=false、佔位符還原、人工譯文優先
        service.memory.putManual("Welcome %1\$s", "歡迎 %1\$s", "en", "zh-TW")
        val entries = listOf(
            StringEntry("welcome", "Welcome %1\$s"),
            StringEntry("bye", "Goodbye"),
            StringEntry("key", "secret", translatable = false),
        )
        var progress = 0
        val out = service.translateStrings(entries, "en", "zh-TW",
            onProgress = { done, _, _ -> progress = done })
        assertEquals("歡迎 %1\$s", out["welcome"]) // 人工記憶命中
        assertTrue(out["bye"]!!.startsWith("譯:"))
        assertFalse(out.containsKey("key"))
        assertEquals(2, progress)
    }

    @Test fun manualSessionWorkflow() {
        val entries = listOf(
            StringEntry("a", "Apple"), StringEntry("b", "Banana %s"),
            StringEntry("c", "Cherry"), StringEntry("d", "skip", translatable = false))
        val session = ManualTranslationSession(entries, "en", "zh-TW")
        assertEquals(3, session.items.size)
        session.applyMachine("a", "蘋果（機器）")
        session.setTranslation("a", "蘋果") // 人工覆蓋機器
        session.applyMachine("a", "不該覆蓋")
        assertEquals("蘋果", session.item("a")!!.translation)
        session.setTranslation("b", "香蕉") // 漏 %s
        assertEquals(listOf("b"), session.placeholderWarnings().map { it.entry.name })
        assertEquals("c", session.nextUntranslated()!!.entry.name)
        assertEquals(2 to 3, session.progress())
        val memory = TranslationMemory()
        session.commitToMemory(memory)
        assertEquals("蘋果", memory.get("Apple", "en", "zh-TW")?.translatedText)
        assertTrue(session.toStringsXml().contains("<string name=\"a\">蘋果</string>"))
    }
}
