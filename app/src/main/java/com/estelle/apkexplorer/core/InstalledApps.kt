package com.estelle.apkexplorer.core

import android.content.Context
import android.content.pm.ApplicationInfo
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.os.Build
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException

/** 已安裝程式資訊（列表與詳情共用）。 */
data class InstalledAppInfo(
    val packageName: String,
    val label: String,
    val versionName: String?,
    val versionCode: Long,
    val minSdk: Int,
    val targetSdk: Int,
    /** base APK 路徑（ApplicationInfo.sourceDir）。 */
    val apkPath: String,
    /** split APK 路徑（splitSourceDirs，無則空清單）。 */
    val splitApkPaths: List<String>,
    val dataDir: String?,
    val isSystem: Boolean,
    val isUpdatedSystem: Boolean,
    val enabled: Boolean,
    val uid: Int,
    val firstInstallTimeMillis: Long,
    val lastUpdateTimeMillis: Long,
    val installerPackage: String?,
    /** base APK 大小（讀不到為 0）。 */
    val apkSizeBytes: Long,
    /** base + 所有 split 總大小。 */
    val totalApkSizeBytes: Long,
    val permissions: List<String> = emptyList(),
) {
    val isSplit: Boolean get() = splitApkPaths.isNotEmpty()

    fun report(): String = buildString {
        appendLine("$label（$packageName）")
        appendLine("版本：${versionName ?: "?"}（$versionCode）")
        appendLine("SDK：min $minSdk / target $targetSdk")
        appendLine("類型：${when { isUpdatedSystem -> "系統程式（已更新）"; isSystem -> "系統程式"; else -> "使用者程式" }}")
        appendLine("APK：$apkPath")
        if (isSplit) appendLine("Split：${splitApkPaths.size} 個")
        appendLine("大小：${ApkRepository.formatSize(totalApkSizeBytes)}")
        installerPackage?.let { appendLine("安裝來源：$it") }
    }
}

enum class AppFilter { ALL, USER, SYSTEM, UPDATED_SYSTEM, DISABLED }

enum class AppSort { LABEL, PACKAGE, INSTALL_TIME, UPDATE_TIME, SIZE }

/**
 * 讀取已安裝程式：列表、查詢、APK 路徑、抽取（base + split）。
 *
 * Android 11+ 要列出全部程式需 `QUERY_ALL_PACKAGES` 權限（已宣告於
 * AndroidManifest）；沒有該權限時系統只回傳可見子集，不會丟例外。
 * 抽取只複製使用者裝置上已安裝程式的 APK 檔，不做任何破解處理。
 */
object InstalledApps {

    data class ExtractResult(
        val packageName: String,
        val files: List<File>,
        val totalBytes: Long,
    )

    /** 列出已安裝程式，可篩選、搜尋（名稱/套件名）、排序。 */
    fun list(
        context: Context,
        filter: AppFilter = AppFilter.ALL,
        sort: AppSort = AppSort.LABEL,
        query: String? = null,
        includePermissions: Boolean = false,
    ): List<InstalledAppInfo> {
        val pm = context.packageManager
        val flags = if (includePermissions) PackageManager.GET_PERMISSIONS else 0
        val packages = try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                pm.getInstalledPackages(PackageManager.PackageInfoFlags.of(flags.toLong()))
            } else {
                @Suppress("DEPRECATION")
                pm.getInstalledPackages(flags)
            }
        } catch (e: Exception) {
            throw FileOperationException("讀取已安裝程式失敗：${e.message}", e)
        }
        val apps = packages.mapNotNull { toInfo(pm, it, includePermissions) }
        return sortApps(filterApps(apps, filter, query), sort)
    }

    /** 查單一已安裝程式；未安裝回 null。 */
    fun get(
        context: Context,
        packageName: String,
        includePermissions: Boolean = false,
    ): InstalledAppInfo? {
        val pm = context.packageManager
        val flags = if (includePermissions) PackageManager.GET_PERMISSIONS else 0
        val info = try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                pm.getPackageInfo(packageName, PackageManager.PackageInfoFlags.of(flags.toLong()))
            } else {
                @Suppress("DEPRECATION")
                pm.getPackageInfo(packageName, flags)
            }
        } catch (e: PackageManager.NameNotFoundException) {
            return null
        }
        return toInfo(pm, info, includePermissions)
    }

    /**
     * 抽取已安裝程式的 APK 到 [destDir]：base 命名
     * `<名稱>_<套件名>_<版本>.apk`，split 沿用原檔名加套件名前綴。
     * [includeSplits]=false 只抽 base。
     */
    fun extractApk(
        context: Context,
        packageName: String,
        destDir: File,
        includeSplits: Boolean = true,
        policy: ConflictPolicy = ConflictPolicy.RENAME,
        onProgress: ((copiedBytes: Long, totalBytes: Long) -> Unit)? = null,
        shouldCancel: () -> Boolean = { false },
    ): ExtractResult {
        val app = get(context, packageName)
            ?: throw FileOperationException("找不到已安裝程式：$packageName")
        val sources = mutableListOf(File(app.apkPath) to extractFileName(app))
        if (includeSplits) {
            app.splitApkPaths.forEach { path ->
                val split = File(path)
                sources += split to "${app.packageName}_${split.name}"
            }
        }
        val files = extractFiles(sources, destDir, policy, onProgress, shouldCancel)
        return ExtractResult(packageName, files, files.sumOf { it.length() })
    }

    // ---- 純邏輯（可單元測試，不碰 Android API） ----

    fun filterApps(
        apps: List<InstalledAppInfo>,
        filter: AppFilter,
        query: String? = null,
    ): List<InstalledAppInfo> {
        val byType = when (filter) {
            AppFilter.ALL -> apps
            AppFilter.USER -> apps.filter { !it.isSystem }
            AppFilter.SYSTEM -> apps.filter { it.isSystem }
            AppFilter.UPDATED_SYSTEM -> apps.filter { it.isUpdatedSystem }
            AppFilter.DISABLED -> apps.filter { !it.enabled }
        }
        val q = query?.trim()?.lowercase().orEmpty()
        if (q.isEmpty()) return byType
        return byType.filter {
            it.label.lowercase().contains(q) || it.packageName.lowercase().contains(q)
        }
    }

    fun sortApps(apps: List<InstalledAppInfo>, sort: AppSort): List<InstalledAppInfo> =
        when (sort) {
            AppSort.LABEL -> apps.sortedBy { it.label.lowercase() }
            AppSort.PACKAGE -> apps.sortedBy { it.packageName }
            AppSort.INSTALL_TIME -> apps.sortedByDescending { it.firstInstallTimeMillis }
            AppSort.UPDATE_TIME -> apps.sortedByDescending { it.lastUpdateTimeMillis }
            AppSort.SIZE -> apps.sortedByDescending { it.totalApkSizeBytes }
        }

    /** 抽取檔名：`<名稱>_<套件名>_<版本>.apk`，不合法字元換成底線。 */
    fun extractFileName(app: InstalledAppInfo): String {
        fun sanitize(s: String): String =
            s.replace(Regex("""[/\\:*?"<>|\u0000-\u001F]"""), "_").trim().trim('.')
        val label = sanitize(app.label).ifEmpty { app.packageName }
        val version = sanitize(app.versionName ?: app.versionCode.toString())
        return "${label}_${app.packageName}_$version.apk"
    }

    /**
     * 把 (來源檔, 目標檔名) 清單複製到 [destDir]，原子寫入（暫存+換名），
     * 回傳實際產出的檔案。來源不存在直接丟例外，不產生半成品清單。
     */
    fun extractFiles(
        sources: List<Pair<File, String>>,
        destDir: File,
        policy: ConflictPolicy = ConflictPolicy.RENAME,
        onProgress: ((copiedBytes: Long, totalBytes: Long) -> Unit)? = null,
        shouldCancel: () -> Boolean = { false },
    ): List<File> {
        if (sources.isEmpty()) throw FileOperationException("沒有要抽取的 APK")
        sources.forEach { (src, _) ->
            if (!src.isFile) throw FileOperationException("APK 檔不存在：${src.absolutePath}")
        }
        if (!destDir.exists() && !destDir.mkdirs()) {
            throw FileOperationException("無法建立目標資料夾：${destDir.absolutePath}")
        }
        if (!destDir.isDirectory) {
            throw FileOperationException("目標不是資料夾：${destDir.absolutePath}")
        }
        val total = sources.sumOf { it.first.length() }
        var copied = 0L
        val results = mutableListOf<File>()
        for ((src, name) in sources) {
            if (shouldCancel()) throw FileOperationException("操作已取消")
            val validName = FileOps.validateName(name)
            val existing = File(destDir, validName)
            val target = when {
                !existing.exists() -> existing
                policy == ConflictPolicy.FAIL ->
                    throw FileOperationException("已存在同名項目：$validName")
                policy == ConflictPolicy.SKIP -> continue
                policy == ConflictPolicy.RENAME ->
                    File(destDir, FileOps.uniqueName(destDir, validName))
                else -> existing
            }
            val tmp = File(destDir, ".${target.name}.tmp-${System.nanoTime()}")
            try {
                FileInputStream(src).use { ins ->
                    FileOutputStream(tmp).use { out ->
                        val buffer = ByteArray(64 * 1024)
                        while (true) {
                            if (shouldCancel()) throw FileOperationException("操作已取消")
                            val read = ins.read(buffer)
                            if (read < 0) break
                            out.write(buffer, 0, read)
                            copied += read
                            onProgress?.invoke(copied, total)
                        }
                    }
                }
                if (target.exists()) FileOps.delete(target)
                if (!tmp.renameTo(target)) {
                    FileInputStream(tmp).use { ins ->
                        FileOutputStream(target).use { out -> ins.copyTo(out) }
                    }
                    tmp.delete()
                }
            } catch (e: FileOperationException) {
                tmp.delete()
                throw e
            } catch (e: IOException) {
                tmp.delete()
                throw FileOperationException(
                    "抽取 APK 失敗：${src.name}（${e.message}）", e
                )
            }
            target.setLastModified(src.lastModified())
            results += target
        }
        onProgress?.invoke(total, total)
        return results
    }

    // ---- 內部 ----

    private fun toInfo(
        pm: PackageManager,
        info: PackageInfo,
        includePermissions: Boolean,
    ): InstalledAppInfo? {
        val appInfo = info.applicationInfo ?: return null
        val label = try {
            pm.getApplicationLabel(appInfo).toString()
        } catch (e: Exception) {
            appInfo.nonLocalizedLabel?.toString() ?: info.packageName ?: ""
        }
        val apkPath = appInfo.sourceDir ?: return null
        val splits = appInfo.splitSourceDirs?.toList() ?: emptyList()
        val baseSize = fileLength(apkPath)
        val totalSize = baseSize + splits.sumOf { fileLength(it) }
        val installer = try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                pm.getInstallSourceInfo(info.packageName).installingPackageName
            } else {
                @Suppress("DEPRECATION")
                pm.getInstallerPackageName(info.packageName)
            }
        } catch (e: Exception) {
            null
        }
        return InstalledAppInfo(
            packageName = info.packageName ?: "",
            label = label,
            versionName = info.versionName,
            versionCode = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                info.longVersionCode
            } else {
                @Suppress("DEPRECATION")
                info.versionCode.toLong()
            },
            minSdk = appInfo.minSdkVersion,
            targetSdk = appInfo.targetSdkVersion,
            apkPath = apkPath,
            splitApkPaths = splits,
            dataDir = appInfo.dataDir,
            isSystem = appInfo.flags and ApplicationInfo.FLAG_SYSTEM != 0,
            isUpdatedSystem = appInfo.flags and ApplicationInfo.FLAG_UPDATED_SYSTEM_APP != 0,
            enabled = appInfo.enabled,
            uid = appInfo.uid,
            firstInstallTimeMillis = info.firstInstallTime,
            lastUpdateTimeMillis = info.lastUpdateTime,
            installerPackage = installer,
            apkSizeBytes = baseSize,
            totalApkSizeBytes = totalSize,
            permissions = if (includePermissions) {
                info.requestedPermissions?.toList() ?: emptyList()
            } else {
                emptyList()
            },
        )
    }

    private fun fileLength(path: String): Long = try {
        File(path).length()
    } catch (e: Exception) {
        0L
    }
}
