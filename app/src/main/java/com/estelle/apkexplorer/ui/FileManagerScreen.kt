package com.estelle.apkexplorer.ui

import android.content.Context
import android.os.Environment
import android.view.View
import android.widget.LinearLayout
import android.widget.ScrollView
import com.estelle.apkexplorer.core.ApkRepository
import com.estelle.apkexplorer.core.ConflictPolicy
import com.estelle.apkexplorer.core.FileOps
import com.estelle.apkexplorer.ui.ApkExplorerTheme.dp
import java.io.File

/**
 * 檔案總管（SD 全管理）：瀏覽、新增文件/資料夾、書籤、最近開啟、排序/隱藏檔
 * 設定、長按選單（複製路徑/檔名、屬性、壓縮/解壓、反編譯…由 Main 分派）。
 */
object FileManagerScreen {

    fun build(context: Context, host: UiHost): View {
        val scroll = ScrollView(context)
        val root = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(context.dp(16), context.dp(12), context.dp(16), context.dp(16))
        }
        val dir = host.browseDir
        val settings = host.appData.settings

        root.addView(UiWidgets.label(context, dir.absolutePath, 12.5f, ApkExplorerTheme.MutedLight))
        if (!host.hasAllFilesAccess()) {
            val warn = UiWidgets.card(context)
            warn.addView(UiWidgets.label(context, "尚未授權「所有檔案存取」，SD 內容可能看不全。", 13f, ApkExplorerTheme.StatusWarn))
            warn.addView(UiWidgets.button(context, "去授權全部 SD 管理", primary = true) { host.requestAllFilesAccess() })
            UiWidgets.addCard(root, warn)
        }

        root.addView(
            UiWidgets.buttonRow(
                context,
                UiWidgets.button(context, "上一層") {
                    dir.parentFile?.let { host.navigateDir(it) } ?: host.toast("已在最上層")
                },
                UiWidgets.button(context, "新增文件") {
                    host.input("新增文件", "檔名（例：note.txt）") { name ->
                        host.runIo("新增文件") {
                            val f = FileOps.createFile(dir, name, policy = ConflictPolicy.RENAME)
                            host.refresh()
                            "已建立：${f.absolutePath}"
                        }
                    }
                },
                UiWidgets.button(context, "新增資料夾") {
                    host.input("新增資料夾", "資料夾名") { name ->
                        host.runIo("新增資料夾") {
                            val f = FileOps.createFolder(dir, name, policy = ConflictPolicy.RENAME)
                            host.refresh()
                            "已建立：${f.absolutePath}"
                        }
                    }
                },
            ),
        )
        root.addView(
            UiWidgets.buttonRow(
                context,
                UiWidgets.button(context, "書籤") { showBookmarks(context, host) },
                UiWidgets.button(context, "最近開啟") { showRecents(context, host) },
                UiWidgets.button(context, "加入書籤") {
                    host.appData.bookmarks.addBookmark(dir.absolutePath)
                    host.toast("已加入書籤：${dir.name}")
                },
                UiWidgets.button(context, "SD 根目錄") {
                    host.navigateDir(Environment.getExternalStorageDirectory())
                },
            ),
        )
        root.addView(
            UiWidgets.label(
                context,
                "排序：${settings.fileSort}${if (settings.fileSortDescending) "（反序）" else ""} · " +
                    "隱藏檔：${if (settings.showHiddenFiles) "顯示" else "隱藏"}（設定頁可改）",
                11.5f, ApkExplorerTheme.MutedLight,
            ),
        )

        val sort = when (settings.fileSort) {
            "size" -> FileOps.ListSort.SIZE
            "modified" -> FileOps.ListSort.MODIFIED
            "extension" -> FileOps.ListSort.EXTENSION
            else -> FileOps.ListSort.NAME
        }
        val children = runCatching {
            FileOps.list(dir, settings.showHiddenFiles, sort, settings.fileSortDescending)
        }.getOrElse {
            root.addView(UiWidgets.label(context, "讀取失敗：${it.message}", 13f, ApkExplorerTheme.StatusError))
            scroll.addView(root)
            return scroll
        }
        if (children.isEmpty()) {
            root.addView(UiWidgets.label(context, "（空資料夾）", 13f, ApkExplorerTheme.MutedLight))
        }
        children.forEach { file ->
            val card = UiWidgets.card(
                context,
                onClick = { host.openFile(file) },
                onLongClick = { host.fileLongPress(file) },
            )
            val icon = when {
                file.isDirectory -> "📁"
                file.extension.equals("apk", true) -> "📦"
                file.extension.lowercase() in setOf("zip", "jar", "apks", "xapk", "aab") -> "🗜"
                file.extension.equals("so", true) -> "⚙"
                else -> "📄"
            }
            card.addView(UiWidgets.label(context, "$icon ${file.name}", 14f))
            val detail = if (file.isDirectory) {
                "資料夾 · ${file.listFiles()?.size ?: 0} 項"
            } else {
                "${file.extension.uppercase().ifEmpty { "FILE" }} · ${ApkRepository.formatSize(file.length())}"
            }
            card.addView(UiWidgets.label(context, detail, 11.5f, ApkExplorerTheme.MutedLight))
            UiWidgets.addCard(root, card)
        }
        scroll.addView(root)
        return scroll
    }

    private fun showBookmarks(context: Context, host: UiHost) {
        val items = host.appData.bookmarks.bookmarks()
        if (items.isEmpty()) { host.toast("尚無書籤"); return }
        host.choice("書籤", items.map { "${if (it.pinned) "📌 " else ""}${it.name}\n${it.path}" }) { i ->
            val f = items[i].file
            host.choice(items[i].name, listOf("開啟", "釘選/取消釘選", "移除書籤", "複製完整路徑")) { act ->
                when (act) {
                    0 -> host.openFile(f)
                    1 -> { host.appData.bookmarks.setPinned(items[i].path, !items[i].pinned); host.toast("已更新釘選") }
                    2 -> { host.appData.bookmarks.removeBookmark(items[i].path); host.toast("已移除書籤") }
                    3 -> com.estelle.apkexplorer.core.AndroidClipboard(context).copy("完整路徑", items[i].path)
                }
            }
        }
    }

    private fun showRecents(context: Context, host: UiHost) {
        val items = host.appData.bookmarks.recents()
        if (items.isEmpty()) { host.toast("尚無最近開啟"); return }
        host.choice("最近開啟", items.map { "${it.name}（${it.openCount} 次）\n${it.path}" }) { i ->
            host.openFile(items[i].file)
        }
    }
}
