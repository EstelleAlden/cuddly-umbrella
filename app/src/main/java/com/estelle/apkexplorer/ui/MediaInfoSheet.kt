package com.estelle.apkexplorer.ui

import android.app.AlertDialog
import android.content.Context
import android.graphics.Typeface
import android.widget.ScrollView
import android.widget.TextView
import com.estelle.apkexplorer.core.ApkAnalyzer
import com.estelle.apkexplorer.core.ApkRepository
import com.estelle.apkexplorer.core.MediaInfo
import com.estelle.apkexplorer.ui.ApkExplorerTheme.dp

/**
 * 展示 MediaInfo.inspect() 的純檔頭解析結果（不解碼像素或音訊）。
 * 注意：MediaInfo.kt 目前定義 IMAGE / AUDIO / UNKNOWN；遇到 MP4 (isom/mp42)
 * 只會讀取 mvhd 時長並暫歸 AUDIO，若要完整視訊軌寬高 / FPS / 編碼資訊，
 * 建議在 UI 層對本機檔案額外接 Android MediaMetadataRetriever 或擴充 Kind.VIDEO。
 */
object MediaInfoSheet {

    fun showEntryDialog(context: Context, analysis: ApkAnalyzer.Analysis, entryPath: String) {
        val entryBytes = ApkRepository.readEntry(analysis.apk, entryPath, maxBytes = 512 * 1024)
        val info = MediaInfo.inspect(entryBytes.bytes, entryBytes.totalSize, entryPath)

        val message = buildString {
            appendLine(info.toReport())
            if (info.format == "mp4" || entryPath.lowercase().endsWith(".mp4")) {
                appendLine()
                appendLine("說明：MediaInfo.kt 目前不含 Kind.VIDEO，尚未解析 avc1/hvc1 編碼與解析度。")
            }
        }

        val textView = TextView(context).apply {
            text = message
            textSize = 12.5f
            typeface = Typeface.MONOSPACE
            setTextColor(ApkExplorerTheme.InkLight)
            setPadding(context.dp(20), context.dp(12), context.dp(20), context.dp(12))
        }

        AlertDialog.Builder(context)
            .setTitle(entryPath.substringAfterLast('/'))
            .setView(ScrollView(context).apply { addView(textView) })
            .setPositiveButton("關閉", null)
            .show()
    }
}
