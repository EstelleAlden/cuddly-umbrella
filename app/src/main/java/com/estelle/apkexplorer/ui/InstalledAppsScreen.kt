package com.estelle.apkexplorer.ui

import android.content.Context
import android.view.View
import android.widget.LinearLayout
import android.widget.ScrollView
import com.estelle.apkexplorer.core.AndroidClipboard
import com.estelle.apkexplorer.core.AppFilter
import com.estelle.apkexplorer.core.AppSort
import com.estelle.apkexplorer.core.ApkRepository
import com.estelle.apkexplorer.core.InstalledApps
import com.estelle.apkexplorer.ui.ApkExplorerTheme.dp
import java.io.File

/** 已安裝程式：篩選/搜尋/排序、點選反編譯、長按抽取 APK/詳情/複製。 */
object InstalledAppsScreen {
    private var filter = AppFilter.USER
    private var sort = AppSort.LABEL
    private var query: String? = null
    private var cache: List<com.estelle.apkexplorer.core.InstalledAppInfo>? = null
    private var loading = false

    fun build(context: Context, host: UiHost): View {
        val scroll = ScrollView(context)
        val root = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(context.dp(16), context.dp(12), context.dp(16), context.dp(16))
        }
        root.addView(
            UiWidgets.buttonRow(
                context,
                UiWidgets.button(context, "篩選：${filterLabel()}") {
                    val labels = listOf("全部", "使用者", "系統", "已更新系統", "已停用")
                    host.choice("篩選", labels) { i ->
                        filter = AppFilter.entries[i]; cache = null; host.refresh()
                    }
                },
                UiWidgets.button(context, "排序") {
                    val labels = listOf("名稱", "套件名", "安裝時間", "更新時間", "大小")
                    host.choice("排序", labels) { i ->
                        sort = AppSort.entries[i]; cache = null; host.refresh()
                    }
                },
                UiWidgets.button(context, "搜尋") {
                    host.input("搜尋程式", "名稱或套件名", query ?: "") { q ->
                        query = q.ifBlank { null }; cache = null; host.refresh()
                    }
                },
                UiWidgets.button(context, "重新整理") { cache = null; host.refresh() },
            ),
        )
        val apps = cache
        if (apps == null) {
            root.addView(UiWidgets.label(context, "讀取已安裝程式中…", 13f, ApkExplorerTheme.MutedLight))
            if (!loading) {
                loading = true
                host.runIo("讀取已安裝程式") {
                    cache = InstalledApps.list(context, filter, sort, query)
                    loading = false
                    host.refresh()
                    null
                }
            }
            scroll.addView(root)
            return scroll
        }
        root.addView(UiWidgets.label(context, "共 ${apps.size} 個程式（點選反編譯、長按更多）", 12f, ApkExplorerTheme.MutedLight))
        apps.take(300).forEach { app ->
            val card = UiWidgets.card(
                context,
                onClick = { host.openApk(File(app.apkPath)) },
                onLongClick = {
                    host.choice(
                        app.label,
                        listOf("反編譯", "抽取 APK（含 split）", "詳情", "複製套件名", "複製 APK 路徑", "加入書籤"),
                    ) { act ->
                        when (act) {
                            0 -> host.openApk(File(app.apkPath))
                            1 -> host.runIo("抽取 APK") {
                                val r = InstalledApps.extractApk(context, app.packageName, host.outputDir())
                                "已抽取 ${r.files.size} 檔到 ${host.outputDir().absolutePath}\n" +
                                    r.files.joinToString("\n") { it.name }
                            }
                            2 -> host.runIo("程式詳情") {
                                InstalledApps.get(context, app.packageName, includePermissions = true)?.report()
                                    ?: app.report()
                            }
                            3 -> AndroidClipboard(context).copy("套件名", app.packageName)
                            4 -> AndroidClipboard(context).copy("APK 路徑", app.apkPath)
                            5 -> { host.appData.bookmarks.addBookmark(app.apkPath, app.label); host.toast("已加入書籤") }
                        }
                    }
                },
            )
            card.addView(UiWidgets.label(context, app.label, 14f))
            card.addView(
                UiWidgets.label(
                    context,
                    "${app.packageName} · v${app.versionName ?: "?"} · ${ApkRepository.formatSize(app.totalApkSizeBytes)}" +
                        if (app.isSplit) " · split×${app.splitApkPaths.size}" else "",
                    11.5f, ApkExplorerTheme.MutedLight,
                ),
            )
            UiWidgets.addCard(root, card)
        }
        if (apps.size > 300) {
            root.addView(UiWidgets.label(context, "只顯示前 300 個，請用搜尋縮小範圍。", 12f, ApkExplorerTheme.StatusWarn))
        }
        scroll.addView(root)
        return scroll
    }

    private fun filterLabel(): String = when (filter) {
        AppFilter.ALL -> "全部"
        AppFilter.USER -> "使用者"
        AppFilter.SYSTEM -> "系統"
        AppFilter.UPDATED_SYSTEM -> "已更新系統"
        AppFilter.DISABLED -> "已停用"
    }
}
