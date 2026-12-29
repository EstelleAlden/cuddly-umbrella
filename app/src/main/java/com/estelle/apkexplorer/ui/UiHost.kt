package com.estelle.apkexplorer.ui

import android.app.Activity
import android.content.Context
import android.graphics.Typeface
import android.view.View
import android.widget.LinearLayout
import android.widget.TextView
import com.estelle.apkexplorer.core.ApkAnalyzer
import com.estelle.apkexplorer.core.AppDataStore
import com.estelle.apkexplorer.ui.ApkExplorerTheme.dp
import java.io.File

/** UI 畫面與 MainActivity 之間的橋：畫面只發出動作，狀態與核心呼叫集中在 Main。 */
interface UiHost {
    val activity: Activity
    val appData: AppDataStore
    val analysis: ApkAnalyzer.Analysis?
    val browseDir: File
    val apkDir: String
    fun status(message: String)
    fun toast(message: String)
    /** 背景執行核心工作；回傳文字會以對話框顯示，null 只更新狀態列。 */
    fun runIo(title: String, block: () -> String?)
    fun showText(title: String, text: String, monospace: Boolean = false)
    fun input(
        title: String, hint: String = "", initial: String = "",
        multiline: Boolean = false, password: Boolean = false,
        onOk: (String) -> Unit,
    )
    fun choice(title: String, items: List<String>, onPick: (Int) -> Unit)
    fun confirm(title: String, message: String, onOk: () -> Unit)
    fun refresh()
    fun switchTab(tab: String)
    fun navigateDir(dir: File)
    fun navigateApkDir(dir: String)
    fun openFile(file: File)
    fun openApk(file: File)
    fun pickApk()
    fun pickFile(mimeType: String, onPick: (File) -> Unit)
    fun requestAllFilesAccess()
    fun hasAllFilesAccess(): Boolean
    fun outputDir(): File
    fun entryAction(entryPath: String)
    fun classAction(descriptor: String)
    fun fileLongPress(file: File)
    fun installApk(file: File)
    fun signApkDialog(file: File)
    fun outputFile(baseName: String): File
}

/** 共用小元件（沿用 UI 包的 Views 風格與主題色）。 */
object UiWidgets {
    fun label(context: Context, text: String, size: Float = 13f, color: Int = ApkExplorerTheme.InkLight, bold: Boolean = false): TextView =
        TextView(context).apply {
            this.text = text
            textSize = size
            setTextColor(color)
            if (bold) typeface = Typeface.DEFAULT_BOLD
        }

    fun button(context: Context, text: String, primary: Boolean = false, onClick: () -> Unit): TextView =
        TextView(context).apply {
            this.text = text
            textSize = 13f
            gravity = android.view.Gravity.CENTER
            setTextColor(if (primary) 0xFFFFFFFF.toInt() else ApkExplorerTheme.Accent)
            setPadding(context.dp(12), context.dp(8), context.dp(12), context.dp(8))
            background = ApkExplorerTheme.roundedBox(
                context,
                if (primary) ApkExplorerTheme.Accent else ApkExplorerTheme.SurfaceLight,
                if (primary) null else ApkExplorerTheme.BorderLight,
                radiusDp = 8,
            )
            setOnClickListener { onClick() }
        }

    fun card(context: Context, onClick: (() -> Unit)? = null, onLongClick: (() -> Unit)? = null): LinearLayout =
        LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(context.dp(12), context.dp(10), context.dp(12), context.dp(10))
            background = ApkExplorerTheme.roundedBox(
                context, ApkExplorerTheme.SurfaceLight, ApkExplorerTheme.BorderLight, radiusDp = 8,
            )
            if (onClick != null) setOnClickListener { onClick() }
            if (onLongClick != null) setOnLongClickListener { onLongClick(); true }
        }

    fun addCard(parent: LinearLayout, card: View) {
        val lp = LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = parent.context.dp(8) }
        parent.addView(card, lp)
    }

    fun sectionTitle(context: Context, text: String): TextView =
        label(context, text, 14f, ApkExplorerTheme.Accent, bold = true).apply {
            setPadding(0, context.dp(10), 0, context.dp(6))
        }

    /** 一列按鈕（自動等寬）。 */
    fun buttonRow(context: Context, vararg buttons: TextView): LinearLayout =
        LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            buttons.forEachIndexed { i, b ->
                val lp = LinearLayout.LayoutParams(0, -2, 1f)
                if (i > 0) lp.leftMargin = context.dp(8)
                addView(b, lp)
            }
            setPadding(0, context.dp(4), 0, context.dp(8))
        }
}
