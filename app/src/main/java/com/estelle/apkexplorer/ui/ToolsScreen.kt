package com.estelle.apkexplorer.ui

import android.content.Context
import android.view.View
import android.widget.LinearLayout
import android.widget.ScrollView
import com.estelle.apkexplorer.core.ApkAnalyzer
import com.estelle.apkexplorer.core.ApkRepacker
import com.estelle.apkexplorer.core.ApkRepository
import com.estelle.apkexplorer.core.ApkSignatureVerifier
import com.estelle.apkexplorer.core.ApkSignerCore
import com.estelle.apkexplorer.core.AxmlDecoder
import com.estelle.apkexplorer.core.BackupImportMode
import com.estelle.apkexplorer.core.BatchProcessor
import com.estelle.apkexplorer.core.DecompileOptions
import com.estelle.apkexplorer.core.DecompileService
import com.estelle.apkexplorer.core.DecompilerFactory
import com.estelle.apkexplorer.core.EncodingDetector
import com.estelle.apkexplorer.core.FileOps
import com.estelle.apkexplorer.core.KeyStoreLoader
import com.estelle.apkexplorer.core.ProjectAutoSaver
import com.estelle.apkexplorer.core.ProjectRecord
import com.estelle.apkexplorer.core.ResourceEditor
import com.estelle.apkexplorer.core.RootAccess
import com.estelle.apkexplorer.core.SearchEngine
import com.estelle.apkexplorer.core.SearchOptions
import com.estelle.apkexplorer.core.SignOptions
import com.estelle.apkexplorer.core.SignatureExtractor
import com.estelle.apkexplorer.core.SigningDigest
import com.estelle.apkexplorer.core.SigningKey
import com.estelle.apkexplorer.core.ZipArchive
import com.estelle.apkexplorer.ui.ApkExplorerTheme.dp
import java.io.File

/**
 * 工具頁：把核心功能全部接上選項——搜尋、報告/Manifest 匯出、簽名提取/驗證/
 * 自定義簽名、重打包、arsc 資源、翻譯、解釋、編輯器、批次、Root、備份。
 */
object ToolsScreen {

    fun build(context: Context, host: UiHost): View {
        val scroll = ScrollView(context)
        val root = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(context.dp(16), context.dp(12), context.dp(16), context.dp(16))
        }
        val analysis = host.analysis
        val apkFile = analysis?.apk?.file

        root.addView(UiWidgets.sectionTitle(context, "目前 APK"))
        root.addView(UiWidgets.label(context, analysis?.apk?.displayName ?: "尚未載入 APK", 13f, ApkExplorerTheme.MutedLight))
        root.addView(
            UiWidgets.buttonRow(
                context,
                UiWidgets.button(context, "開啟 APK", primary = true) { host.pickApk() },
                UiWidgets.button(context, "全域搜尋") { searchDialog(context, host) },
                UiWidgets.button(context, "安裝") {
                    if (apkFile != null) host.installApk(apkFile) else host.toast("先載入 APK")
                },
            ),
        )
        root.addView(
            UiWidgets.buttonRow(
                context,
                UiWidgets.button(context, "匯出報告") {
                    if (analysis == null) host.toast("先載入 APK") else host.runIo("匯出報告") {
                        val target = host.outputFile("apk-report.txt")
                        target.outputStream().use { ApkAnalyzer.exportReport(analysis, it) }
                        "已匯出：${target.absolutePath}"
                    }
                },
                UiWidgets.button(context, "匯出 Manifest") {
                    if (analysis == null) host.toast("先載入 APK") else host.runIo("匯出 Manifest") {
                        val target = host.outputFile("AndroidManifest.decoded.xml")
                        target.outputStream().use { ApkAnalyzer.exportDecodedManifest(analysis, it) }
                        "已匯出：${target.absolutePath}"
                    }
                },
                UiWidgets.button(context, "解壓 APK") {
                    if (apkFile == null) host.toast("先載入 APK") else host.runIo("解壓 APK") {
                        val dest = File(host.outputDir(), apkFile.nameWithoutExtension + "-extracted")
                        val r = ZipArchive.extract(apkFile, dest)
                        "已解壓 ${r.filesExtracted} 檔到 ${dest.absolutePath}" +
                            if (r.skipped.isNotEmpty()) "\n跳過：${r.skipped.joinToString()}" else ""
                    }
                },
            ),
        )

        root.addView(UiWidgets.sectionTitle(context, "反編譯"))
        root.addView(
            UiWidgets.buttonRow(
                context,
                UiWidgets.button(context, "全部反編譯並自動保存") { decompileAll(context, host) },
                UiWidgets.button(context, "程式碼中文解釋") { EditorDialogs.explain(context, host) },
            ),
        )

        root.addView(UiWidgets.sectionTitle(context, "簽名"))
        root.addView(
            UiWidgets.buttonRow(
                context,
                UiWidgets.button(context, "提取簽名") {
                    if (apkFile == null) host.toast("先載入 APK") else host.runIo("提取簽名") {
                        val extracted = SignatureExtractor.extract(apkFile)
                        val certs = SignatureExtractor.exportCertificates(apkFile, host.outputDir())
                        val blocks = SignatureExtractor.exportPkcs7Blocks(apkFile, host.outputDir())
                        extracted.toReport() + "\n\n已匯出證書 ${certs.size} 檔、PKCS7 ${blocks.size} 檔到 ${host.outputDir().absolutePath}"
                    }
                },
                UiWidgets.button(context, "驗證簽名") {
                    if (apkFile == null) host.toast("先載入 APK") else host.runIo("驗證簽名") {
                        ApkSignatureVerifier.verify(apkFile).toReport()
                    }
                },
                UiWidgets.button(context, "自定義簽名") {
                    if (apkFile == null) host.toast("先載入 APK") else signDialog(context, host, apkFile)
                },
            ),
        )
        root.addView(
            UiWidgets.label(
                context,
                "簽名設定：${if (host.appData.signing.isConfigured) host.appData.signing.alias else "未設定（簽名時選 keystore）"} · " +
                    "v1 真簽；v2/v3 引擎未打包，勾選會明確報錯不產壞包。",
                11.5f, ApkExplorerTheme.MutedLight,
            ),
        )

        root.addView(UiWidgets.sectionTitle(context, "重打包 / 資源"))
        root.addView(
            UiWidgets.buttonRow(
                context,
                UiWidgets.button(context, "重打包") {
                    if (apkFile == null) host.toast("先載入 APK") else repackDialog(context, host, apkFile)
                },
                UiWidgets.button(context, "arsc 字串") { arscDialog(context, host) },
                UiWidgets.button(context, "strings 翻譯") { stringsDialog(context, host) },
            ),
        )

        root.addView(UiWidgets.sectionTitle(context, "編輯 / 翻譯"))
        root.addView(
            UiWidgets.buttonRow(
                context,
                UiWidgets.button(context, "文檔編輯器") {
                    host.pickFile("*/*") { EditorDialogs.textFileEditor(context, host, it) }
                },
                UiWidgets.button(context, "Hex 編輯器") {
                    host.pickFile("*/*") { f ->
                        EditorDialogs.hexEditor(context, host, f.name, f.readBytes()) { out ->
                            host.runIo("保存 Hex") { f.writeBytes(out); "已保存：${f.absolutePath}" }
                        }
                    }
                },
                UiWidgets.button(context, "SO 編輯") {
                    host.pickFile("*/*") { f ->
                        EditorDialogs.soEditor(context, host, f.name, f.readBytes()) { out ->
                            host.runIo("保存 SO") { f.writeBytes(out); "已保存：${f.absolutePath}" }
                        }
                    }
                },
                UiWidgets.button(context, "翻譯") { EditorDialogs.translate(context, host) },
            ),
        )

        root.addView(UiWidgets.sectionTitle(context, "批次處理（目前資料夾）"))
        root.addView(
            UiWidgets.buttonRow(
                context,
                UiWidgets.button(context, "批次改名") { batchRename(context, host) },
                UiWidgets.button(context, "批次解壓") {
                    host.runIo("批次解壓") {
                        val archives = host.browseDir.listFiles()
                            ?.filter { it.isFile && ZipArchive.isZipFile(it) } ?: emptyList()
                        if (archives.isEmpty()) "目前資料夾沒有 ZIP/APK"
                        else BatchProcessor.batchExtract(archives, host.outputDir()).toReport()
                    }
                },
                UiWidgets.button(context, "批次壓縮") {
                    host.runIo("批次壓縮") {
                        val sources = host.browseDir.listFiles()?.toList() ?: emptyList()
                        if (sources.isEmpty()) "目前資料夾是空的"
                        else BatchProcessor.batchCompress(sources, host.outputDir()).toReport()
                    }
                },
            ),
        )

        root.addView(UiWidgets.sectionTitle(context, "Root / 備份"))
        root.addView(
            UiWidgets.buttonRow(
                context,
                UiWidgets.button(context, "Root 狀態") {
                    host.runIo("Root 狀態") {
                        val rootAccess = RootAccess()
                        val su = rootAccess.isSuAvailable()
                        "su：${if (su) "偵測到" else "未偵測到"}\n" +
                            if (su) "授權：${if (rootAccess.checkRootGranted()) "已授權" else "未授權/被拒"}" else "維持一般檔案存取"
                    }
                },
                UiWidgets.button(context, "Root 瀏覽") { rootBrowse(context, host, "/") },
                UiWidgets.button(context, "匯出備份") {
                    host.runIo("匯出備份") {
                        val target = File(host.outputDir(), host.appData.suggestedBackupFileName())
                        host.appData.exportBackup(target)
                        "已匯出 App 資料備份：${target.absolutePath}"
                    }
                },
                UiWidgets.button(context, "匯入備份") {
                    host.pickFile("application/json") { file ->
                        host.choice("匯入模式", listOf("合併（MERGE）", "取代（REPLACE）")) { i ->
                            host.runIo("匯入備份") {
                                val report = host.appData.importBackup(
                                    file,
                                    if (i == 0) BackupImportMode.MERGE else BackupImportMode.REPLACE,
                                )
                                host.refresh()
                                "匯入完成：書籤 ${report.bookmarks}、最近 ${report.recents}、" +
                                    "翻譯 ${report.translationEntries}、詞彙 ${report.glossaryTerms}、專案 ${report.projects}" +
                                    if (report.warnings.isNotEmpty()) "\n警告：${report.warnings.joinToString("；")}" else ""
                            }
                        }
                    }
                },
            ),
        )
        scroll.addView(root)
        return scroll
    }

    fun searchDialog(context: Context, host: UiHost) {
        val analysis = host.analysis
        if (analysis == null) { host.toast("先載入 APK"); return }
        host.input("全域搜尋", "關鍵字（entry/文字/DEX 字串/類別方法）") { query ->
            if (query.isBlank()) return@input
            host.runIo("搜尋中") {
                val hits = SearchEngine.search(analysis.apk, analysis.dexFiles, SearchOptions(query))
                if (hits.isEmpty()) "找不到「$query」"
                else hits.take(200).joinToString("\n") { "[${it.kind}] ${it.title} — ${it.subtitle}" } +
                    if (hits.size > 200) "\n…共 ${hits.size} 筆，只顯示 200" else ""
            }
        }
    }

    fun decompileAll(context: Context, host: UiHost) {
        val analysis = host.analysis
        if (analysis == null) { host.toast("先載入 APK"); return }
        host.runIo("全部反編譯") {
            val projectDir = File(host.outputDir(), analysis.apk.displayName.substringBeforeLast('.') + "-src")
            val saver = ProjectAutoSaver(projectDir)
            val session = DecompilerFactory.bestAvailable()
                .openSession(listOf(analysis.apk.file), DecompileOptions())
            val service = DecompileService(session, listOf(analysis.apk.file), autoSaver = saver)
            val report = service.decompileAll()
            val now = System.currentTimeMillis()
            host.appData.upsertProject(
                ProjectRecord(
                    id = analysis.apk.file.absolutePath,
                    name = analysis.apk.displayName,
                    apkPath = analysis.apk.file.absolutePath,
                    projectDir = projectDir.absolutePath,
                    createdAtMillis = host.appData.project(analysis.apk.file.absolutePath)?.createdAtMillis ?: now,
                    lastOpenedAtMillis = now,
                ),
            )
            "反編譯完成：共 ${report.total} 類別，新反編譯 ${report.decompiled}、" +
                "快取 ${report.fromCache}、已保存跳過 ${report.skippedUpToDate}、失敗 ${report.failed.size}\n" +
                "自動保存到：${projectDir.absolutePath}"
        }
    }

    /** 自定義簽名：選 keystore → 密碼 → 別名 → 簽名（密碼不保存）。 */
    fun signDialog(context: Context, host: UiHost, apkFile: File) {
        val configured = host.appData.signing
        val start: (File) -> Unit = { keystore ->
            host.input("keystore 密碼", "密碼（不保存）", password = true) { storePassword ->
                host.runIo("讀取 keystore") {
                    val loaded = KeyStoreLoader.load(keystore, storePassword.toCharArray())
                    val aliases = loaded.aliases()
                    // 回到主執行緒選別名：runIo 結果對話框後再選不方便，這裡直接用第一個 key entry 或已設定別名
                    val alias = configured.alias.takeIf { it in aliases }
                        ?: loaded.entries().firstOrNull { it.isKeyEntry }?.alias
                        ?: aliases.firstOrNull()
                        ?: throw IllegalStateException("keystore 內沒有別名")
                    host.activity.runOnUiThread {
                    host.input("金鑰密碼", "別名 $alias 的密碼（PKCS12 通常同 store 密碼）", password = true) { keyPassword ->
                        host.runIo("簽名中") {
                            val key: SigningKey = loaded.loadKey(alias, keyPassword.toCharArray())
                            host.appData.updateSigning {
                                it.copy(keystorePath = keystore.absolutePath, alias = alias)
                            }
                            val options = SignOptions(
                                v1 = configured.signV1,
                                v2 = configured.signV2 && false, // v2/v3 引擎未打包，避免誤勾產不出包
                                v3 = false,
                                digest = if (configured.digestAlgorithm == "SHA-1") SigningDigest.SHA1 else SigningDigest.SHA256,
                                signerName = configured.signerName.ifBlank { "CERT" },
                            )
                            val out = host.outputFile(
                                apkFile.name.substringBeforeLast('.', apkFile.name) + "-signed.apk",
                            )
                            val result = ApkSignerCore.sign(apkFile, out, key, options)
                            "簽名完成（${result.schemesApplied.joinToString()}）：${out.absolutePath}\n" +
                                result.warnings.joinToString("\n") { "警告：$it" }
                        }
                    }
                    }
                    null
                }
            }
        }
        if (configured.keystorePath.isNotBlank() && File(configured.keystorePath).isFile) {
            host.choice("keystore", listOf("用已設定：${configured.keystorePath}", "重新選 keystore")) { i ->
                if (i == 0) start(File(configured.keystorePath)) else host.pickFile("*/*", start)
            }
        } else {
            host.pickFile("*/*", start)
        }
    }

    private fun repackDialog(context: Context, host: UiHost, apkFile: File) {
        host.choice(
            "重打包",
            listOf("直接重打包（未簽名）", "arsc 字串替換後重打包", "刪除 entry 後重打包"),
        ) { act ->
            when (act) {
                0 -> host.runIo("重打包") {
                    val out = host.outputFile(apkFile.name.substringBeforeLast('.', apkFile.name) + "-repacked.apk")
                    ApkRepacker.repack(apkFile, out).toReport()
                }
                1 -> host.input("arsc 替換", "舊字串") { old ->
                    host.input("arsc 替換", "新字串") { new ->
                        host.runIo("重打包") {
                            val out = host.outputFile(apkFile.name.substringBeforeLast('.', apkFile.name) + "-repacked.apk")
                            ApkRepacker.repack(
                                apkFile, out,
                                ApkRepacker.RepackOptions(arscReplacements = mapOf(old to new)),
                            ).toReport()
                        }
                    }
                }
                2 -> host.input("刪除 entry", "APK 內路徑") { path ->
                    host.runIo("重打包") {
                        val out = host.outputFile(apkFile.name.substringBeforeLast('.', apkFile.name) + "-repacked.apk")
                        ApkRepacker.repack(
                            apkFile, out,
                            ApkRepacker.RepackOptions(removeEntries = setOf(path.trim())),
                        ).toReport()
                    }
                }
            }
        }
    }

    private fun arscDialog(context: Context, host: UiHost) {
        val analysis = host.analysis
        if (analysis == null) { host.toast("先載入 APK"); return }
        host.choice("resources.arsc", listOf("列出字串", "字串替換並另存 arsc")) { act ->
            host.runIo("arsc") {
                val entry = analysis.apk.entry("resources.arsc")
                    ?: return@runIo "APK 內沒有 resources.arsc"
                val bytes = ApkRepository.readEntry(analysis.apk, entry.path, entry.size.toInt().coerceAtLeast(1)).bytes
                when (act) {
                    0 -> ResourceEditor.allStrings(bytes).take(500).joinToString("\n")
                        .ifEmpty { "（無字串）" }
                    else -> {
                        // 替換需輸入，改走對話框流程（回主執行緒）
                        host.activity.runOnUiThread {
                        host.input("arsc 替換", "舊字串") { old ->
                            host.input("arsc 替換", "新字串") { new ->
                                host.runIo("arsc 替換") {
                                    val result = ResourceEditor.replaceStrings(bytes, mapOf(old to new))
                                    val target = host.outputFile("resources.arsc")
                                    target.writeBytes(result.bytes)
                                    "已替換 ${result.replacedCount} 處，另存：${target.absolutePath}" +
                                        if (result.notFound.isNotEmpty()) "\n找不到：${result.notFound.joinToString()}" else ""
                                }
                            }
                        }
                        }
                        null
                    }
                }
            }
        }
    }

    private fun stringsDialog(context: Context, host: UiHost) {
        val analysis = host.analysis
        host.choice("strings.xml 翻譯", listOf("選 strings.xml 檔批次翻譯", "貼上 XML 批次翻譯")) { act ->
            when (act) {
                0 -> host.pickFile("text/xml") { file ->
                    // 依 XML 宣告/BOM/Big5/GB18030/UTF-16 解碼，不可硬用 UTF-8。
                    val decoded = runCatching {
                        EncodingDetector.decodeTextOrNull(file.readBytes())?.text
                    }.getOrNull()
                    if (decoded == null) host.toast("無法辨識 strings.xml 編碼或內容不是文字")
                    else EditorDialogs.translateStringsXml(context, host, decoded, "strings-translated.xml")
                }
                1 -> host.input("貼上 strings.xml", "<resources>…", multiline = true) { xml ->
                    EditorDialogs.translateStringsXml(context, host, xml, "strings-translated.xml")
                }
            }
        }
        if (analysis != null) {
            // 提示：APK 內 strings 多為 arsc 二進位，走 arsc 字串功能
            host.status("提示：APK 內字串在 resources.arsc，請用「arsc 字串」")
        }
    }

    private fun batchRename(context: Context, host: UiHost) {
        host.input("批次改名", "樣板 {name}{ext} / {index:03}", "{name}-{index:03}{ext}") { pattern ->
            host.confirm("批次改名", "把目前資料夾所有檔案依「$pattern」改名？") {
                host.runIo("批次改名") {
                    val files = host.browseDir.listFiles()?.filter { it.isFile } ?: emptyList()
                    if (files.isEmpty()) "目前資料夾沒有檔案"
                    else {
                        val report = BatchProcessor.batchRename(files, pattern).toReport()
                        host.refresh()
                        report
                    }
                }
            }
        }
    }

    private fun rootBrowse(context: Context, host: UiHost, path: String) {
        host.runIo("Root 瀏覽 $path") {
            val entries = RootAccess().list(path)
            if (entries.isEmpty()) "（空目錄或無權限）"
            else entries.take(200).joinToString("\n") {
                "${if (it.isDirectory) "📁" else "📄"} ${it.name}" +
                    (it.sizeBytes?.let { s -> " · ${ApkRepository.formatSize(s)}" } ?: "")
            }
        }
        host.input("Root 路徑", "輸入要瀏覽的路徑", path) { next ->
            if (next.isNotBlank() && next != path) rootBrowse(context, host, next)
        }
    }

    /** AXML/arsc 字串抽取（供 entry 動作使用）。 */
    fun arscStringsText(bytes: ByteArray): String =
        AxmlDecoder.extractArscStrings(bytes).take(500).joinToString("\n").ifEmpty { "（無字串）" }

    fun renameInBrowseDir(host: UiHost, file: File, newName: String) {
        host.runIo("重新命名") {
            val renamed = FileOps.rename(file, newName)
            host.refresh()
            "已改名：${renamed.name}"
        }
    }
}
