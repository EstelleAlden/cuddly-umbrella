package com.estelle.apkexplorer.ui

import android.content.Context
import android.view.View
import android.widget.LinearLayout
import android.widget.ScrollView
import com.estelle.apkexplorer.core.ApkAnalyzer
import com.estelle.apkexplorer.core.ApkRepository
import com.estelle.apkexplorer.ui.ApkExplorerTheme.dp

/**
 * APK 內檔案總管：目錄導航（childrenOf，不解壓避免 Zip Slip）、
 * 點檔案開動作選單、長按同選單、Manifest/報告/搜尋入口。
 */
object ApkBrowserScreen {

    fun build(context: Context, host: UiHost): View {
        val scroll = ScrollView(context)
        val container = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(context.dp(16), context.dp(12), context.dp(16), context.dp(16))
        }
        val analysis = host.analysis
        if (analysis == null) {
            container.addView(UiWidgets.label(context, "請先開啟 APK 檔案（右上角或檔案總管點 APK）。", 13f, ApkExplorerTheme.MutedLight))
            container.addView(UiWidgets.button(context, "開啟 APK", primary = true) { host.pickApk() })
            scroll.addView(container)
            return scroll
        }
        val summary = analysis.summary
        if (summary != null) {
            container.addView(
                UiWidgets.label(
                    context,
                    "${summary.appLabel ?: summary.packageName} · v${summary.versionName ?: "?"} · SDK ${summary.minSdk}–${summary.targetSdk}",
                    13f,
                ),
            )
            container.addView(UiWidgets.label(context, summary.packageName, 11.5f, ApkExplorerTheme.MutedLight))
        }
        if (analysis.errors.isNotEmpty()) {
            container.addView(
                UiWidgets.label(context, "解析警告：${analysis.errors.joinToString("；")}", 11.5f, ApkExplorerTheme.StatusWarn),
            )
        }
        container.addView(
            UiWidgets.buttonRow(
                context,
                UiWidgets.button(context, "Manifest") {
                    host.showText("AndroidManifest.xml", analysis.decodedManifest ?: "（解碼失敗或不存在）", monospace = true)
                },
                UiWidgets.button(context, "分析報告") {
                    host.showText("APK 分析報告", ApkAnalyzer.buildReport(analysis), monospace = true)
                },
                UiWidgets.button(context, "全域搜尋") { ToolsScreen.searchDialog(context, host) },
            ),
        )
        val dir = host.apkDir
        container.addView(UiWidgets.label(context, "APK 內：/$dir", 12.5f, ApkExplorerTheme.MutedLight))
        if (dir.isNotEmpty()) {
            container.addView(
                UiWidgets.button(context, "上一層") {
                    host.navigateApkDir(dir.trimEnd('/').substringBeforeLast('/', ""))
                },
            )
        }
        val nodes = analysis.apk.childrenOf(dir)
        if (nodes.isEmpty()) {
            container.addView(UiWidgets.label(context, "（空目錄）", 13f, ApkExplorerTheme.MutedLight))
        }
        nodes.forEach { node ->
            val card = UiWidgets.card(
                context,
                onClick = {
                    if (node.isDirectory) host.navigateApkDir(node.path.trimEnd('/'))
                    else host.entryAction(node.path)
                },
                onLongClick = { if (!node.isDirectory) host.entryAction(node.path) },
            )
            card.addView(UiWidgets.label(context, if (node.isDirectory) "📁 ${node.name}/" else "📄 ${node.name}", 14f))
            val kind = if (node.isDirectory) "${node.fileCount} 個檔案" else (node.entry?.extension?.uppercase() ?: "FILE")
            card.addView(UiWidgets.label(context, "$kind · ${ApkRepository.formatSize(node.size)}", 11.5f, ApkExplorerTheme.MutedLight))
            UiWidgets.addCard(container, card)
        }
        scroll.addView(container)
        return scroll
    }
}
