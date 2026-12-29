package com.estelle.apkexplorer.core

import java.io.File

/**
 * 批次處理核心（不含 UI）：通用批次執行器 + 常用批次操作。
 *
 * 通用：逐項執行、可取消、進度回報、失敗續跑或中止、結果彙總。
 * 專用：批次改名（樣板）、批次解壓、批次壓縮、批次 APK 簽名、
 * 批次 arsc 字串替換（配合重打包）。
 */
object BatchProcessor {

    data class ItemResult<T, R>(
        val item: T,
        val value: R?,
        val error: String?,
    ) {
        val success: Boolean get() = error == null
    }

    data class BatchResult<T, R>(
        val results: List<ItemResult<T, R>>,
        val cancelled: Boolean,
    ) {
        val succeeded: Int get() = results.count { it.success }
        val failed: Int get() = results.size - succeeded
        fun toReport(): String = buildString {
            appendLine("批次完成：成功 $succeeded、失敗 $failed${if (cancelled) "（已取消）" else ""}")
            results.filter { !it.success }.forEach {
                appendLine("失敗：${it.item} — ${it.error}")
            }
        }.trimEnd()
    }

    /**
     * 通用批次：[operation] 逐項執行。
     * [continueOnError] false 時第一個失敗就停（已完成結果保留）。
     */
    fun <T, R> run(
        items: List<T>,
        continueOnError: Boolean = true,
        isCancelled: () -> Boolean = { false },
        onProgress: (done: Int, total: Int, current: T) -> Unit = { _, _, _ -> },
        operation: (T) -> R,
    ): BatchResult<T, R> {
        val results = ArrayList<ItemResult<T, R>>()
        var cancelled = false
        for ((index, item) in items.withIndex()) {
            if (isCancelled()) {
                cancelled = true
                break
            }
            onProgress(index, items.size, item)
            try {
                results += ItemResult(item, operation(item), null)
            } catch (e: Exception) {
                results += ItemResult(item, null, e.message ?: e.javaClass.simpleName)
                if (!continueOnError) break
            }
        }
        onProgress(results.size, items.size, items.lastOrNull() ?: return BatchResult(results, cancelled))
        return BatchResult(results, cancelled)
    }

    // ------------------------------------------------------------ 批次改名

    /**
     * 批次改名：[pattern] 樣板支援 {name} 原名（不含副檔名）、{ext} 副檔名
     * （含點）、{index} 序號（[startIndex] 起）、{index:03} 補零序號。
     * 同名衝突自動編號（走 FileOps.uniqueName 邏輯的 RENAME 政策）。
     * 先全部算好新名再執行，避免改到一半互相覆蓋。
     */
    fun batchRename(
        files: List<File>,
        pattern: String,
        startIndex: Int = 1,
        isCancelled: () -> Boolean = { false },
        onProgress: (done: Int, total: Int, current: File) -> Unit = { _, _, _ -> },
    ): BatchResult<File, File> {
        val planned = files.mapIndexed { i, file ->
            val index = startIndex + i
            val ext = if (file.name.contains('.')) "." + file.name.substringAfterLast('.') else ""
            val base = if (ext.isEmpty()) file.name else file.name.removeSuffix(ext)
            var newName = pattern
                .replace("{name}", base)
                .replace("{ext}", ext)
            newName = Regex("""\{index(?::0(\d+))?\}""").replace(newName) { match ->
                val width = match.groupValues[1].toIntOrNull()
                if (width != null) index.toString().padStart(width, '0') else index.toString()
            }
            file to newName
        }
        return run(planned, isCancelled = isCancelled,
            onProgress = { done, total, current -> onProgress(done, total, current.first) }) { (file, newName) ->
            FileOps.validateName(newName)
            if (newName == file.name) return@run file
            val dir = file.parentFile ?: throw FileOperationException("檔案沒有父資料夾：${file.path}")
            val targetName = FileOps.uniqueName(dir, newName)
            FileOps.rename(file, targetName)
            File(dir, targetName)
        }.let { result ->
            BatchResult(
                result.results.map { ItemResult(it.item.first, it.value, it.error) },
                result.cancelled,
            )
        }
    }

    // ------------------------------------------------------------ 批次解壓 / 壓縮

    /** 批次解壓：每個 zip 解到 [destRoot]/<檔名不含副檔名>/。 */
    fun batchExtract(
        archives: List<File>,
        destRoot: File,
        conflictPolicy: ConflictPolicy = ConflictPolicy.RENAME,
        isCancelled: () -> Boolean = { false },
        onProgress: (done: Int, total: Int, current: File) -> Unit = { _, _, _ -> },
    ): BatchResult<File, ZipArchive.ExtractResult> =
        run(archives, isCancelled = isCancelled, onProgress = onProgress) { archive ->
            val folderName = archive.name.substringBeforeLast('.', archive.name)
            val dest = File(destRoot, folderName)
            ZipArchive.extract(archive, dest, policy = conflictPolicy)
        }

    /** 批次壓縮：每個來源各自壓成 [destDir]/<名稱>.zip。 */
    fun batchCompress(
        sources: List<File>,
        destDir: File,
        isCancelled: () -> Boolean = { false },
        onProgress: (done: Int, total: Int, current: File) -> Unit = { _, _, _ -> },
    ): BatchResult<File, ZipArchive.CompressResult> =
        run(sources, isCancelled = isCancelled, onProgress = onProgress) { source ->
            destDir.mkdirs()
            val zipName = FileOps.uniqueName(destDir, source.name + ".zip")
            ZipArchive.compress(listOf(source), File(destDir, zipName))
        }

    // ------------------------------------------------------------ 批次 APK

    /** 批次簽名：輸出到 [destDir]/<原名>-signed.apk。 */
    fun batchSignApks(
        apks: List<File>,
        destDir: File,
        key: SigningKey,
        options: SignOptions = SignOptions(),
        isCancelled: () -> Boolean = { false },
        onProgress: (done: Int, total: Int, current: File) -> Unit = { _, _, _ -> },
    ): BatchResult<File, SignResult> =
        run(apks, isCancelled = isCancelled, onProgress = onProgress) { apk ->
            destDir.mkdirs()
            val outName = FileOps.uniqueName(
                destDir, apk.name.substringBeforeLast('.', apk.name) + "-signed.apk",
            )
            ApkSignerCore.sign(apk, File(destDir, outName), key, options)
        }

    /**
     * 批次 arsc 字串替換 + 重打包（可選簽名）：
     * 輸出到 [destDir]/<原名>-repacked.apk。
     */
    fun batchArscReplace(
        apks: List<File>,
        destDir: File,
        replacements: Map<String, String>,
        signingKey: SigningKey? = null,
        isCancelled: () -> Boolean = { false },
        onProgress: (done: Int, total: Int, current: File) -> Unit = { _, _, _ -> },
    ): BatchResult<File, ApkRepacker.RepackResult> =
        run(apks, isCancelled = isCancelled, onProgress = onProgress) { apk ->
            destDir.mkdirs()
            val outName = FileOps.uniqueName(
                destDir, apk.name.substringBeforeLast('.', apk.name) + "-repacked.apk",
            )
            ApkRepacker.repack(
                apk, File(destDir, outName),
                ApkRepacker.RepackOptions(
                    arscReplacements = replacements,
                    signingKey = signingKey,
                ),
            )
        }

    /** 批次刪除（檔案/資料夾遞迴），回傳每項刪除數量。 */
    fun batchDelete(
        files: List<File>,
        isCancelled: () -> Boolean = { false },
        onProgress: (done: Int, total: Int, current: File) -> Unit = { _, _, _ -> },
    ): BatchResult<File, Int> =
        run(files, isCancelled = isCancelled, onProgress = onProgress) { FileOps.delete(it) }
}
