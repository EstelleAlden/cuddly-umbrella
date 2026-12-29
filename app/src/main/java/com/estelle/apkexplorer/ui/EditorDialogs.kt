package com.estelle.apkexplorer.ui

import android.app.AlertDialog
import android.content.Context
import android.graphics.Typeface
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import com.estelle.apkexplorer.core.CodeExplainer
import com.estelle.apkexplorer.core.HexDocument
import com.estelle.apkexplorer.core.SoEditor
import com.estelle.apkexplorer.core.TextDocument
import com.estelle.apkexplorer.core.TranslateEngine
import com.estelle.apkexplorer.core.TranslationService
import com.estelle.apkexplorer.ui.ApkExplorerTheme.dp
import java.io.File

/** 文檔編輯 / Hex 編輯 / SO 編輯 / 翻譯 / 程式碼中文解釋 對話框（接核心）。 */
object EditorDialogs {

    private fun editorView(context: Context, initial: String, monospace: Boolean = true): Pair<ScrollView, EditText> {
        val edit = EditText(context).apply {
            setText(initial)
            textSize = 12.5f
            if (monospace) typeface = Typeface.MONOSPACE
            gravity = android.view.Gravity.TOP
            setPadding(context.dp(16), context.dp(12), context.dp(16), context.dp(12))
        }
        return ScrollView(context).apply { addView(edit) } to edit
    }

    /**
     * 文檔編輯器：編碼偵測、行數、搜尋取代、翻譯、解釋、保存。
     * [onSave] 為 null 時只能另存到輸出目錄（APK 內 entry）。
     */
    fun textEditor(context: Context, host: UiHost, title: String, bytes: ByteArray, onSave: ((ByteArray) -> Unit)?) {
        val doc = runCatching { TextDocument.fromBytes(bytes) }.getOrElse {
            host.toast("文檔開啟失敗：${it.message}"); return
        }
        val (view, edit) = editorView(context, doc.text())
        AlertDialog.Builder(context)
            .setTitle("$title（${doc.charset.name()}${if (doc.hasBom) " BOM" else ""} · ${doc.lineCount} 行）")
            .setView(view)
            .setPositiveButton("保存") { _, _ ->
                val updated = TextDocument.fromText(edit.text.toString(), doc.charset, doc.hasBom)
                val out = updated.toBytes()
                if (onSave != null) onSave(out)
                else {
                    val target = host.outputFile(title.substringAfterLast('/'))
                    target.writeBytes(out)
                    host.toast("已另存：${target.absolutePath}")
                }
            }
            .setNeutralButton("更多") { _, _ ->
                val current = edit.text.toString()
                host.choice(
                    "文檔工具",
                    listOf("搜尋", "取代全部", "翻譯全文", "程式碼中文解釋", "複製全文"),
                ) { act ->
                    when (act) {
                        0 -> host.input("搜尋", "關鍵字") { q ->
                            val hits = TextDocument.fromText(current).findAll(q)
                            host.showText("搜尋「$q」", if (hits.isEmpty()) "找不到" else
                                hits.joinToString("\n") { "第 ${it.line + 1} 行第 ${it.column + 1} 欄：${it.text}" })
                        }
                        1 -> host.input("取代全部", "舊文字") { old ->
                            host.input("取代全部", "新文字") { new ->
                                val d = TextDocument.fromText(current)
                                val n = d.replaceAll(old, new)
                                host.toast("已取代 $n 處，請重新開啟編輯器查看")
                                textEditor(context, host, title, d.toBytes(), onSave)
                            }
                        }
                        2 -> translate(context, host, current)
                        3 -> explain(context, host, current)
                        4 -> com.estelle.apkexplorer.core.AndroidClipboard(context).copy(title, current)
                    }
                }
            }
            .setNegativeButton("取消", null)
            .show()
    }

    fun textFileEditor(context: Context, host: UiHost, file: File) {
        if (file.length() > 8L * 1024 * 1024) { host.toast("檔案過大，請用 Hex 編輯"); return }
        textEditor(context, host, file.name, file.readBytes()) { out ->
            host.runIo("保存文檔") { file.writeBytes(out); host.refresh(); "已保存：${file.absolutePath}" }
        }
    }

    /** Hex 編輯器：dump、搜尋、取代、保存。 */
    fun hexEditor(context: Context, host: UiHost, title: String, bytes: ByteArray, onSave: ((ByteArray) -> Unit)?) {
        val doc = runCatching { HexDocument.fromBytes(bytes) }.getOrElse {
            host.toast("Hex 開啟失敗：${it.message}"); return
        }
        host.showText("$title（${doc.size} bytes）", doc.dump(0, 4096), monospace = true)
        host.choice("Hex 工具", listOf("搜尋 hex", "取代 hex（同長度）", "改 byte", "匯出修改後檔案")) { act ->
            when (act) {
                0 -> host.input("搜尋 hex", "例：DE AD ?? EF") { pattern ->
                    host.runIo("Hex 搜尋") {
                        val hits = doc.searchHex(pattern)
                        if (hits.isEmpty()) "找不到" else "命中偏移：\n" + hits.joinToString("\n") { "0x${it.toString(16)}" }
                    }
                }
                1 -> host.input("取代 hex", "舊 pattern") { old ->
                    host.input("取代 hex", "新 pattern（同長度）") { new ->
                        host.runIo("Hex 取代") {
                            val n = doc.replaceHex(old, new)
                            saveHex(host, title, doc, onSave)
                            "已取代 $n 處並保存"
                        }
                    }
                }
                2 -> host.input("改 byte", "偏移（十進位或 0x）") { offText ->
                    host.input("改 byte", "新值 hex（例：90）") { valueText ->
                        host.runIo("改 byte") {
                            val offset = offText.trim().removePrefix("0x").toInt(16)
                            doc.setByte(offset, valueText.trim().toInt(16))
                            saveHex(host, title, doc, onSave)
                            "已修改 0x${offset.toString(16)} 並保存"
                        }
                    }
                }
                3 -> host.runIo("匯出") {
                    val target = host.outputFile(title.substringAfterLast('/'))
                    doc.saveTo(target)
                    "已匯出：${target.absolutePath}"
                }
            }
        }
    }

    private fun saveHex(host: UiHost, title: String, doc: HexDocument, onSave: ((ByteArray) -> Unit)?) {
        if (onSave != null) onSave(doc.toByteArray())
        else doc.saveTo(host.outputFile(title.substringAfterLast('/')))
    }

    /** SO 編輯：ELF 報告、字串列表、字串替換、hex 修補、匯出。 */
    fun soEditor(context: Context, host: UiHost, title: String, bytes: ByteArray, onSave: ((ByteArray) -> Unit)?) {
        val editor = runCatching { SoEditor(bytes) }.getOrElse {
            host.toast("SO 解析失敗：${it.message}"); return
        }
        host.showText(title, editor.report(), monospace = true)
        host.choice("SO 工具", listOf("字串列表", "字串替換（同長度）", "Hex 修補", "匯出修改後 .so")) { act ->
            when (act) {
                0 -> host.runIo("SO 字串") {
                    editor.strings().take(500).joinToString("\n") {
                        "0x${it.offset.toString(16)} [${it.encoding}] ${it.value}"
                    }.ifEmpty { "（無字串）" }
                }
                1 -> host.input("字串替換", "舊字串") { old ->
                    host.input("字串替換", "新字串（不可較長）") { new ->
                        host.runIo("SO 字串替換") {
                            val n = editor.replaceString(old, new)
                            if (onSave != null) onSave(editor.bytes())
                            else editor.exportTo(host.outputFile(title.substringAfterLast('/')))
                            "已替換 $n 處並保存"
                        }
                    }
                }
                2 -> host.input("Hex 修補", "偏移（0x…）") { offText ->
                    host.input("Hex 修補", "hex（例：90 90）") { hex ->
                        host.runIo("SO Hex 修補") {
                            editor.patchHex(offText.trim().removePrefix("0x").toInt(16), hex)
                            if (onSave != null) onSave(editor.bytes())
                            else editor.exportTo(host.outputFile(title.substringAfterLast('/')))
                            "已修補並保存"
                        }
                    }
                }
                3 -> host.runIo("匯出 SO") {
                    val target = host.outputFile(title.substringAfterLast('/'))
                    editor.exportTo(target)
                    "已匯出：${target.absolutePath}"
                }
            }
        }
    }

    /** 即時翻譯（Google 預設 / Bing 可切）+ 人工翻譯存入記憶。 */
    fun translate(context: Context, host: UiHost, initial: String = "") {
        val settings = host.appData.settings
        host.input("翻譯（${settings.translateEngine}）", "要翻譯的文字", initial, multiline = true) { text ->
            if (text.isBlank()) return@input
            host.choice(
                "翻譯方式",
                listOf("Google 即時翻譯", "Bing 即時翻譯", "人工翻譯（存入記憶）"),
            ) { act ->
                when (act) {
                    0, 1 -> host.runIo("翻譯中") {
                        val service = TranslationService(
                            memory = host.appData.translationMemory,
                            glossary = host.appData.glossary,
                            engine = if (act == 0) TranslateEngine.GOOGLE else TranslateEngine.BING,
                        )
                        val result = service.translate(
                            text, settings.translateSourceLang, settings.translateTargetLang,
                        )
                        host.appData.saveTranslationData()
                        "原文：${result.sourceText}\n\n譯文（${result.engine}）：\n${result.translatedText}"
                    }
                    2 -> host.input("人工翻譯", "輸入譯文", multiline = true) { translated ->
                        host.appData.translationMemory.putManual(
                            text, translated, settings.translateSourceLang, settings.translateTargetLang,
                        )
                        host.appData.saveTranslationData()
                        host.toast("人工譯文已存入翻譯記憶")
                    }
                }
            }
        }
    }

    /** 程式碼中文解釋。 */
    fun explain(context: Context, host: UiHost, initial: String = "") {
        host.input("程式碼中文解釋", "貼上 Java/Kotlin/Smali 片段", initial, multiline = true) { code ->
            if (code.isBlank()) return@input
            host.runIo("解釋程式碼") { CodeExplainer.explain(code).toText() }
        }
    }

    /** strings.xml 批次翻譯（機器 + 人工記憶優先），結果另存。 */
    fun translateStringsXml(context: Context, host: UiHost, xml: String, baseName: String) {
        val settings = host.appData.settings
        host.runIo("批次翻譯 strings.xml") {
            val entries = com.estelle.apkexplorer.core.AndroidStringsXml.parse(xml)
            val service = TranslationService(
                memory = host.appData.translationMemory,
                glossary = host.appData.glossary,
                engine = runCatching { TranslateEngine.valueOf(settings.translateEngine) }
                    .getOrDefault(TranslateEngine.GOOGLE),
            )
            val translations = service.translateStrings(
                entries, settings.translateSourceLang, settings.translateTargetLang,
            )
            host.appData.saveTranslationData()
            val out = com.estelle.apkexplorer.core.AndroidStringsXml.build(entries, translations)
            val target = host.outputFile(baseName)
            target.writeText(out, Charsets.UTF_8)
            "已翻譯 ${translations.size}/${entries.size} 條，另存：${target.absolutePath}"
        }
    }
}
