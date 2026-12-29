package com.estelle.apkexplorer.ui

import android.Manifest
import android.app.Activity
import android.app.AlertDialog
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.provider.Settings
import android.text.InputType
import android.view.Gravity
import android.view.View
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.compose.ui.platform.ComposeView
import androidx.core.content.FileProvider
import com.estelle.apkexplorer.core.AndroidClipboard
import com.estelle.apkexplorer.core.ApkAnalyzer
import com.estelle.apkexplorer.core.ApkRepository
import com.estelle.apkexplorer.core.AppDataStore
import com.estelle.apkexplorer.core.AxmlDecoder
import com.estelle.apkexplorer.core.ConflictPolicy
import com.estelle.apkexplorer.core.DecompileOptions
import com.estelle.apkexplorer.core.DecompileService
import com.estelle.apkexplorer.core.DecompilerFactory
import com.estelle.apkexplorer.core.DexParser
import com.estelle.apkexplorer.core.EncodingDetector
import com.estelle.apkexplorer.core.FileAttributes
import com.estelle.apkexplorer.core.FileOps
import com.estelle.apkexplorer.core.LongPressAction
import com.estelle.apkexplorer.core.LongPressMenu
import com.estelle.apkexplorer.core.MediaInfo
import com.estelle.apkexplorer.core.ProjectAutoSaver
import com.estelle.apkexplorer.core.SignatureExtractor
import com.estelle.apkexplorer.core.ZipArchive
import com.estelle.apkexplorer.ui.ApkExplorerTheme.dp
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

/**
 * 主畫面：檔案總管 / APK / 已安裝 / DEX / 媒體 / 工具 / 設定（Compose）。
 * UI 包原有四分頁保留並擴充，全部選項連到核心功能。
 */
class MainActivity : ComponentActivity(), UiHost {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private lateinit var contentFrame: FrameLayout
    private lateinit var statusLabel: TextView
    private lateinit var bottomBar: LinearLayout
    override lateinit var appData: AppDataStore
        private set
    override var analysis: ApkAnalyzer.Analysis? = null
        private set
    override var browseDir: File = Environment.getExternalStorageDirectory()
        private set
    override var apkDir: String = ""
        private set
    override val activity: Activity get() = this

    private enum class Tab(val label: String) {
        FILES("檔案"), APK("APK"), APPS("程式"), DEX("DEX"),
        MEDIA("媒體"), TOOLS("工具"), SETTINGS("設定")
    }

    private var activeTab = Tab.FILES
    private var pendingPick: ((File) -> Unit)? = null
    private var clipboardFile: File? = null
    private var clipboardMove = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        onBackPressedDispatcher.addCallback(this, object : androidx.activity.OnBackPressedCallback(true) {
            override fun handleOnBackPressed() { if (!handleBack()) { isEnabled=false; onBackPressedDispatcher.onBackPressed() } }
        })
        migrateOldBookmarks()
        appData = AppDataStore(filesDir)
        val lastDir = appData.settings.lastBrowseDir
        if (lastDir.isNotBlank() && File(lastDir).isDirectory) browseDir = File(lastDir)
        requestLegacyPermissions()

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(ApkExplorerTheme.CanvasLight)
        }
        val topBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setBackgroundColor(ApkExplorerTheme.SurfaceLight)
            setPadding(dp(16), dp(12), dp(16), dp(12))
            addView(UiWidgets.label(context, "ApkExplorer", 18f).apply {
                typeface = android.graphics.Typeface.DEFAULT_BOLD
            }, LinearLayout.LayoutParams(0, -2, 1f))
            addView(UiWidgets.button(context, "開啟 APK", primary = true) { pickApk() })
        }
        statusLabel = UiWidgets.label(this, "檔案總管：點 APK 反編譯，長按更多功能。", 12f, ApkExplorerTheme.MutedLight).apply {
            setPadding(dp(16), dp(6), dp(16), dp(6))
        }
        contentFrame = FrameLayout(this)
        bottomBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setBackgroundColor(ApkExplorerTheme.SurfaceLight)
            setPadding(dp(4), dp(6), dp(4), dp(8))
        }
        root.addView(topBar, LinearLayout.LayoutParams(-1, -2))
        root.addView(divider())
        root.addView(statusLabel, LinearLayout.LayoutParams(-1, -2))
        root.addView(contentFrame, LinearLayout.LayoutParams(-1, 0, 1f))
        root.addView(divider())
        root.addView(bottomBar, LinearLayout.LayoutParams(-1, -2))
        setContentView(root)
        renderTab()
        handleViewIntent(intent)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        handleViewIntent(intent)
    }

    private fun handleViewIntent(intent: Intent?) {
        val uri = intent?.data ?: return
        if (intent.action == Intent.ACTION_VIEW) analyzeUri(uri)
    }

    private fun migrateOldBookmarks() {
        // UI 包原版把書籤存在 filesDir/bookmarks.tsv；核心 AppDataStore 在
        // filesDir/apkexplorer/bookmarks.tsv，衝突以核心為準並搬移舊檔。
        val old = File(filesDir, "bookmarks.tsv")
        val target = File(File(filesDir, "apkexplorer"), "bookmarks.tsv")
        if (old.isFile && !target.exists()) {
            target.parentFile?.mkdirs()
            runCatching { old.copyTo(target) }
        }
    }

    private fun requestLegacyPermissions() {
        if (Build.VERSION.SDK_INT in 26..32 &&
            checkSelfPermission(Manifest.permission.READ_EXTERNAL_STORAGE) != PackageManager.PERMISSION_GRANTED
        ) {
            requestPermissions(arrayOf(Manifest.permission.READ_EXTERNAL_STORAGE), REQ_PERMISSION)
        }
    }

    override fun hasAllFilesAccess(): Boolean =
        Build.VERSION.SDK_INT < Build.VERSION_CODES.R || Environment.isExternalStorageManager()

    override fun requestAllFilesAccess() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            runCatching {
                startActivity(
                    Intent(
                        Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION,
                        Uri.parse("package:$packageName"),
                    ),
                )
            }.onFailure {
                startActivity(Intent(Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION))
            }
        } else {
            requestLegacyPermissions()
        }
    }

    override fun onResume() {
        super.onResume()
        if (::contentFrame.isInitialized) renderTab()
    }

    // ------------------------------------------------------------ UiHost

    override fun status(message: String) {
        runOnUiThread { statusLabel.text = message }
    }

    override fun toast(message: String) {
        runOnUiThread { Toast.makeText(this, message, Toast.LENGTH_LONG).show() }
    }

    override fun runIo(title: String, block: () -> String?) {
        status("$title…")
        scope.launch {
            runCatching { withContext(Dispatchers.IO) { block() } }
                .onSuccess { result ->
                    status("$title 完成")
                    if (!result.isNullOrBlank()) showText(title, result, monospace = true)
                }
                .onFailure { err ->
                    status("$title 失敗：${err.message}")
                    showText("$title 失敗", err.message ?: err.javaClass.simpleName)
                }
        }
    }

    override fun showText(title: String, text: String, monospace: Boolean) {
        runOnUiThread {
            val textView = TextView(this).apply {
                this.text = text
                textSize = 12.5f
                if (monospace) typeface = android.graphics.Typeface.MONOSPACE
                setTextColor(ApkExplorerTheme.InkLight)
                setPadding(dp(20), dp(12), dp(20), dp(12))
                setTextIsSelectable(true)
            }
            AlertDialog.Builder(this)
                .setTitle(title)
                .setView(ScrollView(this).apply { addView(textView) })
                .setPositiveButton("關閉", null)
                .setNeutralButton("複製") { _, _ -> AndroidClipboard(this).copy(title, text) }
                .show()
        }
    }

    override fun input(
        title: String, hint: String, initial: String,
        multiline: Boolean, password: Boolean, onOk: (String) -> Unit,
    ) {
        runOnUiThread {
            val edit = EditText(this).apply {
                this.hint = hint
                setText(initial)
                if (multiline) {
                    inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE
                    minLines = 6
                    gravity = Gravity.TOP
                }
                if (password) {
                    inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
                }
            }
            AlertDialog.Builder(this)
                .setTitle(title)
                .setView(edit)
                .setPositiveButton("確定") { _, _ -> onOk(edit.text.toString()) }
                .setNegativeButton("取消", null)
                .show()
        }
    }

    override fun choice(title: String, items: List<String>, onPick: (Int) -> Unit) {
        runOnUiThread {
            AlertDialog.Builder(this)
                .setTitle(title)
                .setItems(items.toTypedArray()) { _, which -> onPick(which) }
                .setNegativeButton("取消", null)
                .show()
        }
    }

    override fun confirm(title: String, message: String, onOk: () -> Unit) {
        runOnUiThread {
            AlertDialog.Builder(this)
                .setTitle(title)
                .setMessage(message)
                .setPositiveButton("確定") { _, _ -> onOk() }
                .setNegativeButton("取消", null)
                .show()
        }
    }

    override fun refresh() = runOnUiThread { renderTab() }

    override fun switchTab(tab: String) {
        activeTab = runCatching { Tab.valueOf(tab) }.getOrDefault(Tab.FILES)
        renderTab()
    }

    override fun navigateDir(dir: File) {
        browseDir = dir
        appData.updateSettings { it.copy(lastBrowseDir = dir.absolutePath) }
        activeTab = Tab.FILES
        renderTab()
    }

    override fun navigateApkDir(dir: String) {
        apkDir = dir
        renderTab()
    }

    override fun outputDir(): File {
        val base = if (hasAllFilesAccess()) {
            File(Environment.getExternalStorageDirectory(), "Download/ApkExplorer")
        } else {
            File(getExternalFilesDir(null) ?: filesDir, "ApkExplorer")
        }
        base.mkdirs()
        return base
    }

    override fun outputFile(baseName: String): File {
        val dir = outputDir()
        return File(dir, FileOps.uniqueName(dir, baseName.ifBlank { "output" }))
    }

    override fun pickApk() = pickFile("application/vnd.android.package-archive") { openApk(it) }

    override fun pickFile(mimeType: String, onPick: (File) -> Unit) {
        pendingPick = onPick
        val intent = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            type = mimeType
        }
        startActivityForResult(intent, REQ_PICK_FILE)
    }

    @Deprecated("ActivityResultContracts 可替代")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode != REQ_PICK_FILE || resultCode != RESULT_OK) return
        val uri = data?.data ?: return
        val callback = pendingPick
        pendingPick = null
        status("複製選取檔案…")
        scope.launch {
            runCatching {
                withContext(Dispatchers.IO) { ApkRepository.copyUriToCache(this@MainActivity, uri).file }
            }.onSuccess { file -> callback?.invoke(file) }
                .onFailure { toast("選檔失敗：${it.message}") }
        }
    }

    // ------------------------------------------------------------ 開啟檔案

    override fun openFile(file: File) {
        if (!file.exists()) { toast("不存在：${file.absolutePath}"); return }
        appData.bookmarks.recordOpened(file.absolutePath)
        when {
            file.isDirectory -> navigateDir(file)
            file.extension.equals("apk", true) -> openApk(file)
            file.extension.lowercase() in setOf("zip", "jar", "apks", "xapk", "aab") -> zipAction(file)
            file.extension.equals("so", true) ->
                EditorDialogs.soEditor(this, this, file.name, file.readBytes()) { out ->
                    runIo("保存 SO") { file.writeBytes(out); "已保存：${file.absolutePath}" }
                }
            file.extension.lowercase() in TEXT_EXTS -> EditorDialogs.textFileEditor(this, this, file)
            file.extension.lowercase() in MEDIA_EXTS -> runIo("媒體資訊") {
                val bytes = file.inputStream().use { it.readNBytesCompat(256 * 1024) }
                MediaInfo.inspect(bytes, file.length(), file.name).toReport()
            }
            else -> fileLongPress(file)
        }
    }

    override fun openApk(file: File) {
        status("分析 APK：${file.name}…")
        scope.launch {
            runCatching {
                withContext(Dispatchers.IO) {
                    ApkAnalyzer.analyzeFile(this@MainActivity, file) { stage ->
                        runOnUiThread { statusLabel.text = "分析中：$stage" }
                    }
                }
            }.onSuccess { result ->
                analysis = result
                apkDir = ""
                appData.bookmarks.recordOpened(file.absolutePath)
                status("${result.apk.displayName} · ${result.apk.entries.size} 項檔案")
                activeTab = Tab.APK
                renderTab()
            }.onFailure { err ->
                status("解析失敗：${err.message}")
                toast(err.message ?: "解析失敗")
            }
        }
    }

    private fun analyzeUri(uri: Uri) {
        status("分析選取的 APK…")
        scope.launch {
            runCatching {
                withContext(Dispatchers.IO) {
                    ApkAnalyzer.analyzeUri(
                        this@MainActivity, uri,
                        onStage = { stage -> runOnUiThread { statusLabel.text = "分析中：$stage" } },
                    )
                }
            }.onSuccess { result ->
                analysis = result
                apkDir = ""
                appData.bookmarks.recordOpened(result.apk.file.absolutePath)
                status("${result.apk.displayName} · ${result.apk.entries.size} 項檔案")
                activeTab = Tab.APK
                renderTab()
            }.onFailure { toast("解析失敗：${it.message}") }
        }
    }

    private fun zipAction(file: File) {
        choice(
            file.name,
            listOf("解壓縮", "列出內容", "當 APK 反編譯", "屬性", "複製完整路徑"),
        ) { act ->
            when (act) {
                0 -> runIo("解壓縮") {
                    val dest = File(outputDir(), file.nameWithoutExtension + "-extracted")
                    val r = ZipArchive.extract(file, dest)
                    "已解壓 ${r.filesExtracted} 檔到 ${dest.absolutePath}"
                }
                1 -> runIo("ZIP 內容") {
                    ZipArchive.list(file).take(500).joinToString("\n") {
                        "${it.path} · ${ApkRepository.formatSize(it.size)}"
                    }
                }
                2 -> openApk(file)
                3 -> showAttributes(file)
                4 -> AndroidClipboard(this).copy("完整路徑", file.absolutePath)
            }
        }
    }

    // ------------------------------------------------------------ 長按選單

    override fun fileLongPress(file: File) {
        val items = LongPressMenu.build(file).toMutableList()
        if (clipboardFile != null) {
            items.add(1, com.estelle.apkexplorer.core.LongPressMenuItem(
                LongPressAction.COPY, "貼上到此處（${clipboardFile!!.name}）",
            ))
        }
        choice(file.name, items.map { it.label }) { index ->
            val item = items[index]
            if (item.label.startsWith("貼上")) { pasteHere(file); return@choice }
            if (LongPressMenu.handleCopyAction(item.action, file, AndroidClipboard(this))) {
                toast("已複製")
                return@choice
            }
            when (item.action) {
                LongPressAction.OPEN -> openFile(file)
                LongPressAction.RENAME -> input("重新命名", "新名稱", file.name) { newName ->
                    runIo("重新命名") {
                        val renamed = FileOps.rename(file, newName)
                        refresh()
                        "已改名：${renamed.name}"
                    }
                }
                LongPressAction.COPY -> { clipboardFile = file; clipboardMove = false; toast("已複製，長按目標資料夾貼上") }
                LongPressAction.MOVE -> { clipboardFile = file; clipboardMove = true; toast("已剪下，長按目標資料夾貼上") }
                LongPressAction.DELETE -> {
                    val doDelete = {
                        runIo("刪除") {
                            val count = FileOps.delete(file)
                            refresh()
                            "已刪除 $count 項"
                        }
                    }
                    if (appData.settings.confirmBeforeDelete) {
                        confirm("刪除", "確定刪除 ${file.name}？") { doDelete() }
                    } else doDelete()
                }
                LongPressAction.COMPRESS -> runIo("壓縮") {
                    val zip = outputFile(file.name + ".zip")
                    val r = ZipArchive.compress(listOf(file), zip)
                    "已壓縮 ${r.entries} 項到 ${zip.absolutePath}"
                }
                LongPressAction.EXTRACT -> runIo("解壓縮") {
                    val dest = File(outputDir(), file.nameWithoutExtension + "-extracted")
                    val r = ZipArchive.extract(file, dest)
                    "已解壓 ${r.filesExtracted} 檔到 ${dest.absolutePath}"
                }
                LongPressAction.DECOMPILE -> openApk(file)
                LongPressAction.EXTRACT_SIGNATURE -> runIo("提取簽名") {
                    val extracted = SignatureExtractor.extract(file)
                    SignatureExtractor.exportCertificates(file, outputDir())
                    SignatureExtractor.exportPkcs7Blocks(file, outputDir())
                    extracted.toReport() + "\n\n證書/PKCS7 已匯出到 ${outputDir().absolutePath}"
                }
                LongPressAction.SIGN -> signApkDialog(file)
                LongPressAction.INSTALL -> installApk(file)
                LongPressAction.EDIT_TEXT -> EditorDialogs.textFileEditor(this, this, file)
                LongPressAction.EDIT_HEX -> EditorDialogs.hexEditor(this, this, file.name, file.readBytes()) { out ->
                    runIo("保存 Hex") { file.writeBytes(out); "已保存：${file.absolutePath}" }
                }
                LongPressAction.EDIT_SO -> EditorDialogs.soEditor(this, this, file.name, file.readBytes()) { out ->
                    runIo("保存 SO") { file.writeBytes(out); "已保存：${file.absolutePath}" }
                }
                LongPressAction.TRANSLATE -> runIo("讀取檔案") {
                    val decoded = decodeFileText(file, 4000)
                    if (decoded == null) {
                        "這是二進位檔案，不能直接翻譯；請改用 Hex／SO／DEX 類別等對應工具。"
                    } else {
                        runOnUiThread { EditorDialogs.translate(this, this, decoded) }
                        null
                    }
                }
                LongPressAction.BOOKMARK -> {
                    appData.bookmarks.addBookmark(file.absolutePath)
                    toast("已加入書籤")
                }
                LongPressAction.PROPERTIES -> showAttributes(file)
                else -> Unit
            }
        }
    }

    private fun pasteHere(target: File) {
        val source = clipboardFile ?: return
        val destDir = if (target.isDirectory) target else browseDir
        runIo(if (clipboardMove) "移動" else "複製") {
            val result = if (clipboardMove) {
                FileOps.move(source, destDir, ConflictPolicy.RENAME)
            } else {
                FileOps.copy(source, destDir, ConflictPolicy.RENAME)
            }
            clipboardFile = null
            refresh()
            "已${if (clipboardMove) "移動" else "複製"}到 ${result.destination?.absolutePath}"
        }
    }

    private fun showAttributes(file: File) {
        runIo("屬性") {
            val attrs = FileAttributes.of(file, includeChecksum = !file.isDirectory && file.length() < 64L * 1024 * 1024)
            attrs.toText()
        }
        // 屬性欄位一鍵複製（完整路徑/檔案名）
        choice(
            "複製屬性",
            listOf("複製完整路徑", "複製檔案名", "複製全部屬性"),
        ) { act ->
            val clipboard = AndroidClipboard(this)
            when (act) {
                0 -> clipboard.copy("完整路徑", file.absolutePath)
                1 -> clipboard.copy("檔案名", file.name)
                2 -> runIo("屬性") {
                    FileAttributes.of(file).copyAll(clipboard)
                    "全部屬性已複製"
                }
            }
            if (act < 2) toast("已複製")
        }
    }

    // ------------------------------------------------------------ APK entry / 類別

    override fun entryAction(entryPath: String) {
        val current = analysis ?: return
        val entry = current.apk.entry(entryPath) ?: return
        val ext = entry.extension
        val actions = mutableListOf(
            "預覽", "匯出檔案", "複製 APK 內路徑", "屬性",
        )
        if (ext in TEXT_EXTS || entryPath == "AndroidManifest.xml") actions += "文檔編輯（另存）"
        if (ext == "so") actions += "SO 編輯（另存）"
        actions += "Hex 編輯（另存）"
        if (ext in MEDIA_EXTS) actions += "媒體資訊"
        if (entryPath == "resources.arsc") actions += "arsc 字串列表"
        if (ext == "dex") actions += "DEX 類別"
        actions += "翻譯內容"
        actions += "程式碼中文解釋"
        choice(entryPath.substringAfterLast('/'), actions) { index ->
            when (actions[index]) {
                "預覽" -> previewEntry(entryPath)
                "匯出檔案" -> runIo("匯出") {
                    val target = outputFile(entry.name)
                    target.outputStream().use { ApkRepository.exportEntry(current.apk, entryPath, it) }
                    "已匯出：${target.absolutePath}"
                }
                "複製 APK 內路徑" -> {
                    AndroidClipboard(this).copy("APK 內路徑", entryPath)
                    toast("已複製")
                }
                "屬性" -> showText(
                    "屬性",
                    FileAttributes.ofApkEntry(current.apk.file, entry).toText(),
                    monospace = true,
                )
                "文檔編輯（另存）" -> runIo("讀取 entry") {
                    val bytes = readEntryFull(entryPath)
                    runOnUiThread {
                        val content = if (entryPath == "AndroidManifest.xml" && AxmlDecoder.isBinaryXml(bytes)) {
                            (current.decodedManifest ?: "").toByteArray(Charsets.UTF_8)
                        } else bytes
                        EditorDialogs.textEditor(this, this, entry.name, content, null)
                    }
                    null
                }
                "SO 編輯（另存）" -> runIo("讀取 SO") {
                    val bytes = readEntryFull(entryPath)
                    runOnUiThread { EditorDialogs.soEditor(this, this, entry.name, bytes, null) }
                    null
                }
                "Hex 編輯（另存）" -> runIo("讀取 entry") {
                    val bytes = readEntryFull(entryPath)
                    runOnUiThread { EditorDialogs.hexEditor(this, this, entry.name, bytes, null) }
                    null
                }
                "媒體資訊" -> MediaInfoSheet.showEntryDialog(this, current, entryPath)
                "arsc 字串列表" -> runIo("arsc 字串") {
                    ToolsScreen.arscStringsText(readEntryFull(entryPath))
                }
                "DEX 類別" -> switchTab("DEX")
                "翻譯內容" -> runIo("讀取 entry") {
                    val text = entryTextForDisplay(entryPath, 4000)
                    if (text == null) {
                        "這是二進位 entry，不能直接翻譯；DEX 請到 DEX 分頁選類別，" +
                            "resources.arsc 請用「arsc 字串列表」，.so 請用 SO 編輯。"
                    } else {
                        runOnUiThread { EditorDialogs.translate(this, this, text) }
                        null
                    }
                }
                "程式碼中文解釋" -> runIo("讀取 entry") {
                    val text = entryTextForDisplay(entryPath, 8000)
                    if (text == null) {
                        "這是二進位 entry，不能把原始位元組當程式碼解釋；" +
                            "DEX 請到 DEX 分頁選類別，resources.arsc 請用「arsc 字串列表」，.so 請用 SO 編輯。"
                    } else {
                        runOnUiThread { EditorDialogs.explain(this, this, text) }
                        null
                    }
                }
            }
        }
    }

    private fun readEntryFull(entryPath: String): ByteArray {
        val current = analysis ?: throw IllegalStateException("尚未載入 APK")
        val entry = current.apk.entry(entryPath) ?: throw IllegalStateException("找不到 $entryPath")
        require(entry.size <= 64L * 1024 * 1024) { "entry 過大（${ApkRepository.formatSize(entry.size)}），請先匯出" }
        return ApkRepository.readEntry(current.apk, entryPath, entry.size.toInt().coerceAtLeast(1)).bytes
    }

    /**
     * 取得可安全送進翻譯/中文解釋的 entry 文字。
     *
     * 舊版對所有 entry 直接 `toString(Charsets.UTF_8)`：Big5、GB18030、
     * UTF-16 會亂碼；classes.dex、.so、resources.arsc、二進位 Manifest
     * 更會把整段二進位硬解後塞進解釋器。這裡依格式分流：
     * Manifest 用已解碼 XML、DEX 用 Smali 骨架、一般文字用編碼偵測，
     * 其餘二進位回傳 null，由呼叫端提示改用對應工具。
     */
    private fun entryTextForDisplay(entryPath: String, maxChars: Int): String? {
        val current = analysis ?: return null
        val entry = current.apk.entry(entryPath) ?: return null
        if (entryPath == "AndroidManifest.xml") {
            current.decodedManifest?.let { return safeTake(it, maxChars) }
        }
        if (entry.extension == "dex") {
            val classes = current.dexFiles
                .firstOrNull { it.dexName == entry.name }?.classes.orEmpty()
            if (classes.isEmpty()) return null
            val sb = StringBuilder()
            for (cls in classes) {
                if (sb.isNotEmpty()) sb.append("\n\n")
                sb.append(DexParser.smaliSkeleton(cls))
                if (sb.length >= maxChars) break
            }
            return safeTake(sb.toString(), maxChars)
        }
        if (entry.extension in setOf("so", "arsc", "apk", "zip", "jar", "class") ||
            entryPath == "resources.arsc"
        ) return null

        // 只讀足夠產生 maxChars 的前段；UTF-16 每字 2 bytes，512KB 綽綽有餘，
        // 也避免為了預覽/解釋把 64MB entry 全部載入記憶體。
        val cap = minOf(entry.size, 512L * 1024L).toInt().coerceAtLeast(1)
        val sample = ApkRepository.readEntry(current.apk, entryPath, cap)
        val decoded = EncodingDetector.decodeTextOrNull(sample.bytes, sample.truncated)
            ?: return null
        return safeTake(decoded.text, maxChars)
    }

    /** 讀取 SD 檔案文字（翻譯用）：編碼偵測 + 二進位攔截 + 安全截斷。 */
    private fun decodeFileText(file: File, maxChars: Int): String? {
        if (!file.isFile) return null
        val cap = minOf(file.length(), 512L * 1024L).toInt().coerceAtLeast(1)
        val bytes = file.inputStream().use { it.readNBytesCompat(cap) }
        val decoded = EncodingDetector.decodeTextOrNull(
            bytes, truncated = file.length() > bytes.size,
        ) ?: return null
        return safeTake(decoded.text, maxChars)
    }

    /** 截斷字串但不切開 surrogate pair，避免尾端出現假亂碼。 */
    private fun safeTake(text: String, maxChars: Int): String {
        if (text.length <= maxChars) return text
        var end = maxChars.coerceAtLeast(0)
        if (end > 0 && text[end - 1].isHighSurrogate()) end--
        return text.substring(0, end)
    }

    private fun previewEntry(entryPath: String) {
        val current = analysis ?: return
        runIo("預覽") {
            val sample = ApkRepository.readEntry(current.apk, entryPath, 512 * 1024)
            val entry = current.apk.entry(entryPath)
            when {
                entryPath == "AndroidManifest.xml" -> current.decodedManifest ?: "（解碼失敗）"
                entry != null && entry.extension in MEDIA_EXTS ->
                    MediaInfo.inspect(sample.bytes, sample.totalSize, entry.name).toReport()
                else -> EncodingDetector.decodeTextOrNull(sample.bytes, sample.truncated)
                    ?.let { decoded ->
                        decoded.text + if (sample.truncated) "\n…（已截斷）" else ""
                    } ?: ApkRepository.hexDump(sample.bytes, 4096)
            }
        }
    }

    override fun classAction(descriptor: String) {
        val current = analysis ?: return
        val cls = current.findClass(descriptor)
        choice(
            cls?.dottedName ?: descriptor,
            listOf("反編譯並自動保存", "Smali 骨架", "欄位/方法清單", "程式碼中文解釋", "複製類別名"),
        ) { act ->
            when (act) {
                0 -> runIo("反編譯") {
                    val projectDir = File(
                        outputDir(),
                        current.apk.displayName.substringBeforeLast('.') + "-src",
                    )
                    val saver = if (appData.settings.autoSaveDecompile) ProjectAutoSaver(projectDir) else null
                    val session = DecompilerFactory.bestAvailable()
                        .openSession(listOf(current.apk.file), DecompileOptions())
                    val service = DecompileService(session, listOf(current.apk.file), autoSaver = saver)
                    val result = service.decompileClass(descriptor)
                    result.source + "\n\n// 引擎：${result.engineName}" +
                        if (saver != null) "\n// 已自動保存到 ${projectDir.absolutePath}" else ""
                }
                1 -> showText(
                    "Smali 骨架",
                    cls?.let { DexParser.smaliSkeleton(it) } ?: "找不到類別",
                    monospace = true,
                )
                2 -> showText(
                    "欄位/方法",
                    buildString {
                        cls?.fields?.forEach { appendLine("欄位 ${it.modifiers} ${it.name}: ${it.prettyDescriptor}") }
                        cls?.methods?.forEach { appendLine("方法 ${it.modifiers} ${it.name}${it.prettyDescriptor}") }
                    }.ifEmpty { "（無）" },
                    monospace = true,
                )
                3 -> EditorDialogs.explain(
                    this, this,
                    cls?.let { DexParser.smaliSkeleton(it) } ?: "",
                )
                4 -> {
                    AndroidClipboard(this).copy("類別名", cls?.dottedName ?: descriptor)
                    toast("已複製")
                }
            }
        }
    }

    // ------------------------------------------------------------ 安裝 / 簽名

    override fun installApk(file: File) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O &&
            !packageManager.canRequestPackageInstalls()
        ) {
            toast("請先授權安裝未知程式")
            runCatching {
                startActivity(
                    Intent(
                        Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                        Uri.parse("package:$packageName"),
                    ),
                )
            }
            return
        }
        runCatching {
            val uri = FileProvider.getUriForFile(this, "$packageName.fileprovider", file)
            val intent = Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(uri, "application/vnd.android.package-archive")
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            startActivity(intent)
        }.onFailure { toast("安裝啟動失敗：${it.message}") }
    }

    override fun signApkDialog(file: File) = ToolsScreen.signDialog(this, this, file)

    // ------------------------------------------------------------ 分頁渲染

    private fun renderTab() {
        if (!::contentFrame.isInitialized) return
        contentFrame.removeAllViews()
        val view: View = when (activeTab) {
            Tab.FILES -> FileManagerScreen.build(this, this)
            Tab.APK -> ApkBrowserScreen.build(this, this)
            Tab.APPS -> InstalledAppsScreen.build(this, this)
            Tab.DEX -> DexSmaliScreen.build(this, this)
            Tab.MEDIA -> MediaInspectorScreen.build(this, this)
            Tab.TOOLS -> ToolsScreen.build(this, this)
            Tab.SETTINGS -> ComposeView(this).apply {
                setContent { ComposeSettingsScreen(this@MainActivity) }
            }
        }
        contentFrame.addView(view, FrameLayout.LayoutParams(-1, -1))
        renderBottomBar()
    }

    private fun renderBottomBar() {
        bottomBar.removeAllViews()
        Tab.entries.forEach { tab ->
            val item = TextView(this).apply {
                text = tab.label
                gravity = Gravity.CENTER
                textSize = 12.5f
                setTextColor(
                    if (tab == activeTab) ApkExplorerTheme.Accent else ApkExplorerTheme.MutedLight,
                )
                if (tab == activeTab) typeface = android.graphics.Typeface.DEFAULT_BOLD
                setPadding(dp(4), dp(10), dp(4), dp(10))
                setOnClickListener {
                    activeTab = tab
                    renderTab()
                }
            }
            bottomBar.addView(item, LinearLayout.LayoutParams(0, -2, 1f))
        }
    }

    private fun divider(): View = View(this).apply {
        setBackgroundColor(ApkExplorerTheme.BorderLight)
        layoutParams = LinearLayout.LayoutParams(-1, dp(1))
    }

    fun handleBack(): Boolean = when {
        activeTab == Tab.FILES && browseDir.parentFile != null &&
            browseDir.absolutePath != Environment.getExternalStorageDirectory().absolutePath -> {
            navigateDir(browseDir.parentFile!!); true
        }
        activeTab == Tab.APK && apkDir.isNotEmpty() -> {
            navigateApkDir(apkDir.trimEnd('/').substringBeforeLast('/', "")); true
        }
        else -> false
    }

    override fun onDestroy() {
        scope.cancel()
        super.onDestroy()
    }

    companion object {
        private const val REQ_PICK_FILE = 1001
        private const val REQ_PERMISSION = 1002
        private val TEXT_EXTS = setOf(
            "txt", "xml", "json", "md", "kt", "java", "smali", "properties",
            "gradle", "kts", "yml", "yaml", "ini", "cfg", "log", "csv", "html", "css", "js",
        )
        private val MEDIA_EXTS = setOf(
            "png", "jpg", "jpeg", "gif", "webp", "bmp", "mp3", "wav", "ogg", "flac", "m4a", "mp4",
        )
    }
}

/** InputStream.readNBytes 是 API 33+，minSdk 26 自行實作。 */
private fun java.io.InputStream.readNBytesCompat(max: Int): ByteArray {
    val buffer = ByteArray(max)
    var total = 0
    while (total < max) {
        val read = read(buffer, total, max - total)
        if (read < 0) break
        total += read
    }
    return buffer.copyOf(total)
}
