package com.estelle.apkexplorer.core

import android.content.Context
import android.net.Uri
import java.io.File
import java.io.OutputStream

/**
 * 進階分析門面：一次完成選檔後的所有解析，供之後 UI 直接呼叫。
 * 全部同步 API，呼叫端請放 IO dispatcher（或用 analyzeAsync 包裝）。
 */
object ApkAnalyzer {

    data class Analysis(
        val apk: LoadedApk,
        val summary: PackageSummary?,
        val decodedManifest: String?,
        val dexFiles: List<DexFileInfo>,
        val errors: List<String>,
    ) {
        val allClasses: List<DexClassInfo> get() = dexFiles.flatMap { it.classes }
        fun findClass(descriptor: String): DexClassInfo? =
            allClasses.firstOrNull { it.descriptor == descriptor }
    }

    fun analyzeFile(
        context: Context?,
        file: File,
        displayName: String = file.name,
        onStage: ((String) -> Unit)? = null,
    ): Analysis {
        val errors = mutableListOf<String>()
        onStage?.invoke("讀取檔案清單")
        val apk = ApkRepository.load(file, displayName)

        onStage?.invoke("解析 Manifest")
        val summary = if (context != null) {
            try {
                ManifestInfo.load(context, file)
            } catch (e: Exception) {
                errors += "Manifest 摘要讀取失敗：${e.message}"
                null
            }
        } else null

        val decodedManifest = try {
            if (apk.hasManifest) {
                val bytes = ApkRepository.readEntry(
                    apk, "AndroidManifest.xml", 4 * 1024 * 1024,
                ).bytes
                AxmlDecoder.decode(bytes)
            } else null
        } catch (e: Exception) {
            errors += "AndroidManifest.xml 解碼失敗：${e.message}"
            null
        }

        val dexFiles = mutableListOf<DexFileInfo>()
        for (dexEntry in apk.dexEntries) {
            onStage?.invoke("解析 ${dexEntry.name}")
            try {
                // DEX 需要完整內容；上限 256MB 防異常檔案。
                if (dexEntry.size > 256L * 1024 * 1024) {
                    errors += "${dexEntry.name} 過大（${ApkRepository.formatSize(dexEntry.size)}），略過"
                    continue
                }
                val bytes = ApkRepository.readEntry(
                    apk, dexEntry.path, dexEntry.size.toInt().coerceAtLeast(1),
                ).bytes
                dexFiles += DexParser.parse(dexEntry.name, bytes)
            } catch (e: Exception) {
                errors += "${dexEntry.name} 解析失敗：${e.message}"
            }
        }
        return Analysis(apk, summary, decodedManifest, dexFiles, errors)
    }

    fun analyzeUri(
        context: Context,
        uri: Uri,
        onStage: ((String) -> Unit)? = null,
        onCopyProgress: ((Long, Long) -> Unit)? = null,
    ): Analysis {
        onStage?.invoke("複製檔案")
        val copied = ApkRepository.copyUriToCache(context, uri, onCopyProgress)
        return analyzeFile(context, copied.file, copied.displayName, onStage)
    }

    /** 產生可匯出的文字分析報告。 */
    fun buildReport(analysis: Analysis): String {
        val apk = analysis.apk
        val sb = StringBuilder()
        sb.appendLine("APK 分析報告")
        sb.appendLine("檔案：${apk.displayName}")
        sb.appendLine("檔案數：${apk.entries.count { !it.isDirectory }}")
        sb.appendLine("解壓後總大小：${ApkRepository.formatSize(apk.totalUncompressedSize)}")
        if (apk.warnings.isNotEmpty()) {
            sb.appendLine("\n警告：")
            apk.warnings.forEach { sb.appendLine("- $it") }
        }
        analysis.summary?.let { s ->
            sb.appendLine("\n== Manifest 摘要 ==")
            sb.appendLine("套件：${s.packageName}")
            sb.appendLine("名稱：${s.appLabel ?: "（未知）"}")
            sb.appendLine("版本：${s.versionName ?: "?"} (${s.versionCode})")
            sb.appendLine("SDK：min ${s.minSdk} / target ${s.targetSdk}")
            sb.appendLine("權限（${s.permissions.size}）：")
            s.permissions.forEach { sb.appendLine("- $it") }
            sb.appendLine("Activities：${s.activities.size}")
            s.activities.forEach { sb.appendLine("- ${it.name}") }
            sb.appendLine("Services：${s.services.size}")
            s.services.forEach { sb.appendLine("- ${it.name}") }
            sb.appendLine("Receivers：${s.receivers.size}")
            s.receivers.forEach { sb.appendLine("- ${it.name}") }
            sb.appendLine("Providers：${s.providers.size}")
            s.providers.forEach { sb.appendLine("- ${it.name}") }
            if (s.signingCertSha256.isNotEmpty()) {
                sb.appendLine("簽名證書 SHA-256：")
                s.signingCertSha256.forEach { sb.appendLine("- $it") }
            }
        }
        if (analysis.dexFiles.isNotEmpty()) {
            sb.appendLine("\n== DEX ==")
            for (dex in analysis.dexFiles) {
                sb.appendLine(
                    "${dex.dexName} v${dex.version}：${dex.classes.size} 類別、" +
                        "${dex.strings.size} 字串、${dex.methodRefCount} 方法參照、" +
                        "${dex.fieldRefCount} 欄位參照"
                )
            }
            val packages = analysis.allClasses
                .groupingBy { it.packageName }.eachCount()
                .entries.sortedByDescending { it.value }.take(30)
            sb.appendLine("\n類別最多的套件（前 30）：")
            packages.forEach { sb.appendLine("- ${it.key.ifEmpty { "(default)" }}：${it.value}") }
        }
        val natives = apk.entries.filter { it.extension == "so" }
        if (natives.isNotEmpty()) {
            sb.appendLine("\n== Native 函式庫（${natives.size}）==")
            natives.forEach {
                sb.appendLine("- ${it.path}（${ApkRepository.formatSize(it.size)}）")
            }
        }
        if (analysis.errors.isNotEmpty()) {
            sb.appendLine("\n== 解析錯誤 ==")
            analysis.errors.forEach { sb.appendLine("- $it") }
        }
        return sb.toString()
    }

    fun exportReport(analysis: Analysis, out: OutputStream) {
        ApkRepository.writeText(buildReport(analysis), out)
    }

    fun exportClassSkeleton(cls: DexClassInfo, out: OutputStream) {
        ApkRepository.writeText(DexParser.smaliSkeleton(cls), out)
    }

    fun exportDecodedManifest(analysis: Analysis, out: OutputStream) {
        val text = analysis.decodedManifest
            ?: throw ApkParseException("沒有可匯出的解碼 Manifest")
        ApkRepository.writeText(text, out)
    }
}
