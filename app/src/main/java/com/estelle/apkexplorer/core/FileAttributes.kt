package com.estelle.apkexplorer.core

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import java.io.File
import java.security.MessageDigest
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 長按選單 / 屬性核心（不含 UI）：檔案屬性模型含可複製欄位，
 * 完整路徑與檔案名一鍵複製（剪貼簿介面可注入，測試用假實作）。
 *
 * UI 用法：長按檔案 -> [LongPressMenu.build] 取得選單項目顯示；
 * 點「屬性」-> [FileAttributes.of] 取得欄位清單逐列顯示，
 * copyable 欄位旁放複製鈕，點了呼叫 [FileAttributes.copyField]。
 */

// ------------------------------------------------------------ 剪貼簿

/** 剪貼簿介面：核心不綁 Android，UI 注入實作。 */
interface Clipboard {
    /** 複製文字到剪貼簿，label 為剪貼簿標籤（如「完整路徑」）。 */
    fun copy(label: String, text: String)

    /** 讀剪貼簿文字，無內容回 null。 */
    fun paste(): String?
}

/** Android 系統剪貼簿實作（UI 傳入 context）。 */
class AndroidClipboard(context: Context) : Clipboard {
    private val manager =
        context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager

    override fun copy(label: String, text: String) {
        manager.setPrimaryClip(ClipData.newPlainText(label, text))
    }

    override fun paste(): String? =
        manager.primaryClip?.takeIf { it.itemCount > 0 }
            ?.getItemAt(0)?.coerceToText(null)?.toString()
}

/** 記憶體剪貼簿（測試 / 桌面預覽用）。 */
class InMemoryClipboard : Clipboard {
    var label: String? = null
        private set
    var text: String? = null
        private set
    var copyCount: Int = 0
        private set

    override fun copy(label: String, text: String) {
        this.label = label
        this.text = text
        copyCount++
    }

    override fun paste(): String? = text
}

// ------------------------------------------------------------ 屬性模型

/** 屬性的一列：label 顯示名、value 顯示值、copyable 時可一鍵複製 copyValue。 */
data class AttributeField(
    val key: String,
    val label: String,
    val value: String,
    val copyable: Boolean = false,
    /** 實際複製內容（預設同 value；如大小顯示「1.2 MB」但複製原始 bytes 數）。 */
    val copyValue: String = value,
)

/**
 * 檔案屬性：完整路徑、檔案名、父目錄、大小、時間、權限、MIME、
 * 校驗碼（選算）等，全部整理成可顯示/可複製的欄位清單。
 */
class FileAttributes private constructor(
    val properties: FileProperties,
    val fields: List<AttributeField>,
) {
    val fileName: String get() = properties.name
    val fullPath: String get() = properties.path
    val parentPath: String get() = File(properties.path).parent ?: ""
    val isDirectory: Boolean get() = properties.isDirectory

    fun field(key: String): AttributeField? = fields.firstOrNull { it.key == key }

    /** 一鍵複製完整路徑。回傳複製的文字。 */
    fun copyFullPath(clipboard: Clipboard): String {
        clipboard.copy("完整路徑", fullPath)
        return fullPath
    }

    /** 一鍵複製檔案名。回傳複製的文字。 */
    fun copyFileName(clipboard: Clipboard): String {
        clipboard.copy("檔案名", fileName)
        return fileName
    }

    /** 複製指定欄位（copyable 才複製），回傳是否已複製。 */
    fun copyField(clipboard: Clipboard, key: String): Boolean {
        val field = field(key) ?: return false
        if (!field.copyable) return false
        clipboard.copy(field.label, field.copyValue)
        return true
    }

    /** 全部屬性文字（一鍵複製整份屬性用）。 */
    fun toText(): String = fields.joinToString("\n") { "${it.label}：${it.value}" }

    fun copyAll(clipboard: Clipboard): String {
        val text = toText()
        clipboard.copy("檔案屬性", text)
        return text
    }

    companion object {
        /**
         * 建立檔案/資料夾屬性。[includeChecksum] 為 true 且是檔案時
         * 計算 MD5/SHA-256（大檔耗時，UI 應在 IO 執行並可選）。
         */
        fun of(file: File, includeChecksum: Boolean = false): FileAttributes {
            val props = FileOps.properties(file)
            val fields = ArrayList<AttributeField>()
            fields += AttributeField("name", "檔案名", props.name, copyable = true)
            fields += AttributeField("path", "完整路徑", props.path, copyable = true)
            File(props.path).parent?.let {
                fields += AttributeField("parent", "所在目錄", it, copyable = true)
            }
            if (!props.isDirectory && props.extension.isNotEmpty()) {
                fields += AttributeField(
                    "baseName", "主檔名",
                    props.name.removeSuffix(".${props.extension}"),
                    copyable = true,
                )
                fields += AttributeField("extension", "副檔名", props.extension, copyable = true)
            }
            fields += AttributeField(
                "type", "類型",
                when {
                    props.isDirectory -> "資料夾"
                    props.mimeType != null -> props.mimeType
                    else -> "檔案"
                },
                copyable = props.mimeType != null,
            )
            fields += AttributeField(
                "size", "大小",
                "${ApkRepository.formatSize(props.sizeBytes)}（${props.sizeBytes} bytes）",
                copyable = true,
                copyValue = props.sizeBytes.toString(),
            )
            if (props.isDirectory) {
                fields += AttributeField(
                    "contents", "內容",
                    "${props.fileCount} 個檔案、${props.dirCount} 個資料夾",
                )
            }
            fields += AttributeField(
                "modified", "修改時間",
                formatTime(props.lastModifiedMillis),
                copyable = true,
            )
            fields += AttributeField(
                "permissions", "權限",
                "${if (props.canRead) "r" else "-"}${if (props.canWrite) "w" else "-"}${if (props.canExecute) "x" else "-"}",
            )
            if (props.isHidden) {
                fields += AttributeField("hidden", "隱藏檔", "是")
            }
            if (includeChecksum && !props.isDirectory && file.isFile) {
                fields += AttributeField(
                    "md5", "MD5", checksum(file, "MD5"), copyable = true,
                )
                fields += AttributeField(
                    "sha256", "SHA-256", checksum(file, "SHA-256"), copyable = true,
                )
            }
            return FileAttributes(props, fields)
        }

        /**
         * APK 內部 entry 的屬性（虛擬路徑）：完整路徑顯示為
         * `<apk路徑>!/<entry路徑>`，檔案名為 entry 最後一段，皆可複製。
         */
        fun ofApkEntry(apkFile: File, entry: ApkEntryInfo): FileAttributes {
            val virtualPath = "${apkFile.absolutePath}!/${entry.path}"
            val props = FileProperties(
                name = entry.name,
                path = virtualPath,
                isDirectory = entry.isDirectory,
                isHidden = entry.name.startsWith("."),
                sizeBytes = entry.size,
                fileCount = 0,
                dirCount = 0,
                lastModifiedMillis = entry.timeMillis,
                canRead = true,
                canWrite = false,
                canExecute = false,
                extension = entry.extension,
                mimeType = FileOps.mimeTypeFor(entry.name),
            )
            val fields = ArrayList<AttributeField>()
            fields += AttributeField("name", "檔案名", props.name, copyable = true)
            fields += AttributeField("path", "完整路徑", virtualPath, copyable = true)
            fields += AttributeField("entryPath", "APK 內路徑", entry.path, copyable = true)
            fields += AttributeField(
                "apkPath", "APK 路徑", apkFile.absolutePath, copyable = true,
            )
            fields += AttributeField(
                "size", "大小",
                "${ApkRepository.formatSize(entry.size)}（${entry.size} bytes）",
                copyable = true,
                copyValue = entry.size.toString(),
            )
            if (entry.compressedSize >= 0 && entry.compressedSize != entry.size) {
                fields += AttributeField(
                    "compressedSize", "壓縮後大小",
                    "${ApkRepository.formatSize(entry.compressedSize)}（${entry.compressedSize} bytes）",
                )
            }
            if (entry.timeMillis > 0) {
                fields += AttributeField(
                    "modified", "修改時間", formatTime(entry.timeMillis), copyable = true,
                )
            }
            props.mimeType?.let {
                fields += AttributeField("type", "類型", it, copyable = true)
            }
            return FileAttributes(props, fields)
        }

        private fun formatTime(millis: Long): String =
            SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.getDefault()).format(Date(millis))

        private fun checksum(file: File, algorithm: String): String {
            val digest = MessageDigest.getInstance(algorithm)
            file.inputStream().buffered().use { input ->
                val buffer = ByteArray(64 * 1024)
                while (true) {
                    val read = input.read(buffer)
                    if (read < 0) break
                    digest.update(buffer, 0, read)
                }
            }
            return digest.digest().joinToString("") { "%02x".format(it.toInt() and 0xFF) }
        }
    }
}

// ------------------------------------------------------------ 長按選單

/** 長按選單動作識別（UI 依 id 分派到各核心功能）。 */
enum class LongPressAction {
    OPEN,
    COPY_FULL_PATH,     // 複製完整路徑
    COPY_FILE_NAME,     // 複製檔案名
    RENAME,
    COPY,               // 複製檔案
    MOVE,
    DELETE,
    COMPRESS,           // 壓縮成 ZIP
    EXTRACT,            // 解壓縮（ZIP/APK）
    DECOMPILE,          // 反編譯（APK）
    EXTRACT_SIGNATURE,  // 提取簽名（APK）
    SIGN,               // 簽名（APK）
    INSTALL,            // 安裝（APK）
    EDIT_TEXT,          // 文檔編輯
    EDIT_HEX,           // 十六進位編輯
    EDIT_SO,            // SO 編輯
    TRANSLATE,          // 翻譯
    BOOKMARK,           // 加入書籤
    PROPERTIES,         // 屬性
}

data class LongPressMenuItem(
    val action: LongPressAction,
    val label: String,
    val enabled: Boolean = true,
)

/**
 * 長按選單產生器：依檔案類型（資料夾/APK/ZIP/SO/文字/一般）組出
 * 適用項目，複製完整路徑/檔案名與屬性永遠在列。
 */
object LongPressMenu {

    private val TEXT_EXTENSIONS = setOf(
        "txt", "xml", "json", "md", "kt", "java", "smali", "properties",
        "gradle", "kts", "yml", "yaml", "ini", "cfg", "log", "csv", "html", "css", "js",
    )

    fun build(file: File): List<LongPressMenuItem> {
        val name = file.name.lowercase(Locale.US)
        val extension = name.substringAfterLast('.', "")
        val isApk = extension == "apk"
        val isZip = extension in setOf("zip", "jar", "apks", "xapk", "aab")
        val isSo = extension == "so"
        val isText = extension in TEXT_EXTENSIONS

        val items = ArrayList<LongPressMenuItem>()
        items += LongPressMenuItem(LongPressAction.OPEN, "開啟")
        items += LongPressMenuItem(LongPressAction.COPY_FULL_PATH, "複製完整路徑")
        items += LongPressMenuItem(LongPressAction.COPY_FILE_NAME, "複製檔案名")
        if (isApk) {
            items += LongPressMenuItem(LongPressAction.DECOMPILE, "反編譯")
            items += LongPressMenuItem(LongPressAction.EXTRACT_SIGNATURE, "提取簽名")
            items += LongPressMenuItem(LongPressAction.SIGN, "簽名")
            items += LongPressMenuItem(LongPressAction.INSTALL, "安裝")
        }
        if (isApk || isZip) {
            items += LongPressMenuItem(LongPressAction.EXTRACT, "解壓縮")
        }
        if (isSo) {
            items += LongPressMenuItem(LongPressAction.EDIT_SO, "SO 編輯")
        }
        if (isText) {
            items += LongPressMenuItem(LongPressAction.EDIT_TEXT, "文檔編輯")
            items += LongPressMenuItem(LongPressAction.TRANSLATE, "翻譯")
        }
        if (!file.isDirectory) {
            items += LongPressMenuItem(LongPressAction.EDIT_HEX, "十六進位編輯")
        }
        items += LongPressMenuItem(LongPressAction.RENAME, "重新命名")
        items += LongPressMenuItem(LongPressAction.COPY, "複製")
        items += LongPressMenuItem(LongPressAction.MOVE, "移動")
        items += LongPressMenuItem(LongPressAction.COMPRESS, "壓縮")
        items += LongPressMenuItem(LongPressAction.BOOKMARK, "加入書籤")
        items += LongPressMenuItem(LongPressAction.DELETE, "刪除")
        items += LongPressMenuItem(LongPressAction.PROPERTIES, "屬性")
        return items
    }

    /**
     * 執行選單中不需 UI 的動作（複製路徑/檔名）。
     * 回傳 true 表示已處理；其他動作回 false 交給 UI 分派。
     */
    fun handleCopyAction(action: LongPressAction, file: File, clipboard: Clipboard): Boolean =
        when (action) {
            LongPressAction.COPY_FULL_PATH -> {
                clipboard.copy("完整路徑", file.absolutePath); true
            }
            LongPressAction.COPY_FILE_NAME -> {
                clipboard.copy("檔案名", file.name); true
            }
            else -> false
        }
}
