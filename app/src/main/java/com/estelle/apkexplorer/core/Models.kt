package com.estelle.apkexplorer.core

import java.io.File

/** APK 內單一 ZIP entry 的唯讀資訊。path 一律使用 '/' 分隔。 */
data class ApkEntryInfo(
    val path: String,
    val name: String,
    val isDirectory: Boolean,
    val size: Long,
    val compressedSize: Long,
    val method: Int,
    val crc: Long,
    val timeMillis: Long,
) {
    val extension: String get() = name.substringAfterLast('.', "").lowercase()
    val parentPath: String get() = path.trimEnd('/').substringBeforeLast('/', "")
}

/** 檔案樹節點：由扁平 entry 清單推導，UI 之後可直接消費。 */
data class FileNode(
    val path: String,
    val name: String,
    val isDirectory: Boolean,
    val size: Long,
    val fileCount: Int,
    val entry: ApkEntryInfo? = null,
)

data class LoadedApk(
    val file: File,
    val displayName: String,
    val entries: List<ApkEntryInfo>,
    val warnings: List<String> = emptyList(),
) {
    val totalUncompressedSize: Long get() = entries.sumOf { it.size.coerceAtLeast(0) }
    val dexEntries: List<ApkEntryInfo>
        get() = entries.filter { !it.isDirectory && DEX_NAME.matches(it.name) }
            .sortedBy { it.name }
    val hasManifest: Boolean get() = entries.any { it.path == "AndroidManifest.xml" }
    val nestedApks: List<ApkEntryInfo>
        get() = entries.filter { !it.isDirectory && it.extension == "apk" }

    fun entry(path: String): ApkEntryInfo? = entries.firstOrNull { it.path == path }

    /** 列出某目錄（"" 為根目錄）的直接子節點，資料夾優先、名稱排序。 */
    fun childrenOf(dir: String): List<FileNode> {
        val prefix = if (dir.isEmpty()) "" else dir.trimEnd('/') + "/"
        val folders = linkedMapOf<String, MutableList<ApkEntryInfo>>()
        val files = mutableListOf<ApkEntryInfo>()
        for (e in entries) {
            if (e.path == prefix.trimEnd('/')) continue
            if (!e.path.startsWith(prefix)) continue
            val rest = e.path.removePrefix(prefix)
            if (rest.isEmpty()) continue
            val slash = rest.indexOf('/')
            if (slash < 0) {
                if (!e.isDirectory) files += e
            } else {
                folders.getOrPut(rest.substring(0, slash)) { mutableListOf() } += e
            }
        }
        val folderNodes = folders.map { (name, list) ->
            FileNode(
                path = prefix + name,
                name = name,
                isDirectory = true,
                size = list.sumOf { it.size.coerceAtLeast(0) },
                fileCount = list.count { !it.isDirectory },
            )
        }
        val fileNodes = files.map {
            FileNode(it.path, it.name, false, it.size, 1, it)
        }
        return (folderNodes.sortedBy { it.name.lowercase() } +
            fileNodes.sortedBy { it.name.lowercase() })
    }

    companion object {
        val DEX_NAME = Regex("""classes\d*\.dex""")
    }
}

data class ComponentInfo(
    val name: String,
    val enabled: Boolean,
    val permission: String? = null,
    val processName: String? = null,
)

/** PackageManager 讀到的封包摘要（Manifest 資訊的結構化版本）。 */
data class PackageSummary(
    val packageName: String,
    val appLabel: String?,
    val versionName: String?,
    val versionCode: Long,
    val minSdk: Int,
    val targetSdk: Int,
    val permissions: List<String>,
    val activities: List<ComponentInfo>,
    val services: List<ComponentInfo>,
    val receivers: List<ComponentInfo>,
    val providers: List<ComponentInfo>,
    val signingCertSha256: List<String>,
)

data class DexMember(
    val name: String,
    /** 欄位型別 descriptor，或方法 proto 描述，如 (Ljava/lang/String;)V */
    val descriptor: String,
    val accessFlags: Int,
    val isMethod: Boolean,
    val codeOffset: Int = 0,
) {
    val modifiers: String get() = DexParser.modifiers(accessFlags, isMethod)
    val prettyDescriptor: String
        get() = if (isMethod) DexParser.prettyProto(descriptor)
                else DexParser.prettyType(descriptor)
}

data class DexClassInfo(
    val dexName: String,
    val descriptor: String,
    val accessFlags: Int,
    val superDescriptor: String?,
    val interfaces: List<String>,
    val sourceFile: String?,
    val fields: List<DexMember>,
    val methods: List<DexMember>,
) {
    val dottedName: String get() = DexParser.descriptorToDotted(descriptor)
    val simpleName: String get() = dottedName.substringAfterLast('.')
    val packageName: String get() = dottedName.substringBeforeLast('.', "")
    val modifiers: String get() = DexParser.modifiers(accessFlags, isMethod = false)
}

data class DexFileInfo(
    val dexName: String,
    val version: String,
    val strings: List<String>,
    val typeCount: Int,
    val methodRefCount: Int,
    val fieldRefCount: Int,
    val classes: List<DexClassInfo>,
)

enum class SearchKind { ENTRY_TEXT, DEX_STRING, DEX_CLASS, DEX_METHOD, DEX_FIELD, ENTRY_NAME }

data class SearchHit(
    val kind: SearchKind,
    val title: String,
    val subtitle: String,
    val entryPath: String? = null,
    val classDescriptor: String? = null,
    val dexName: String? = null,
    val lineNumber: Int? = null,
    val snippet: String? = null,
)

data class SearchOptions(
    val query: String,
    val ignoreCase: Boolean = true,
    val searchEntryNames: Boolean = true,
    val searchEntryText: Boolean = true,
    val searchDexStrings: Boolean = true,
    val searchClassesAndMembers: Boolean = true,
    val maxResults: Int = 500,
    /** 單一文字 entry 搜尋上限，避免超大檔案吃記憶體。 */
    val maxEntryBytes: Long = 2L * 1024 * 1024,
    val maxTotalTextBytes: Long = 64L * 1024 * 1024,
)

class ApkParseException(message: String, cause: Throwable? = null) :
    Exception(message, cause)
