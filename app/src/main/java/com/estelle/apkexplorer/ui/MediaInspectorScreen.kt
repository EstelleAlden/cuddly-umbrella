package com.estelle.apkexplorer.ui

import android.content.Context
import android.graphics.Typeface
import android.view.View
import android.widget.LinearLayout
import android.widget.ScrollView
import com.estelle.apkexplorer.core.ApkRepository
import com.estelle.apkexplorer.core.HexDocument
import com.estelle.apkexplorer.core.MediaInfo
import com.estelle.apkexplorer.ui.ApkExplorerTheme.dp

/** 媒體/Hex 檢視：圖片音訊檔頭資訊 + Hex 預覽，點卡片開完整動作選單。 */
object MediaInspectorScreen {
    private val MEDIA_EXTS = setOf("png", "jpg", "jpeg", "gif", "webp", "bmp", "mp3", "wav", "ogg", "flac", "m4a", "mp4")

    fun build(context: Context, host: UiHost): View {
        val scroll = ScrollView(context)
        val root = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(context.dp(16), context.dp(12), context.dp(16), context.dp(16))
        }
        val analysis = host.analysis
        if (analysis == null) {
            root.addView(UiWidgets.label(context, "載入 APK 後，這裡列出圖片、音訊與 MP4 檔頭資訊與 Hex 預覽。", 13f, ApkExplorerTheme.MutedLight))
            scroll.addView(root)
            return scroll
        }
        val mediaEntries = analysis.apk.entries.filter { !it.isDirectory && it.extension in MEDIA_EXTS }
        if (mediaEntries.isEmpty()) {
            root.addView(UiWidgets.label(context, "此 APK 內未找到常見圖片、音訊或 MP4 資源。", 13f, ApkExplorerTheme.MutedLight))
        }
        mediaEntries.take(50).forEach { entry ->
            val card = UiWidgets.card(context, onClick = { host.entryAction(entry.path) })
            card.addView(UiWidgets.label(context, entry.path, 13f))
            val sample = runCatching { ApkRepository.readEntry(analysis.apk, entry.path, 256 * 1024) }.getOrNull()
            if (sample != null) {
                val info = MediaInfo.inspect(sample.bytes, sample.totalSize, entry.name)
                card.addView(
                    UiWidgets.label(context, info.toReport(), 11.5f, ApkExplorerTheme.MutedLight).apply {
                        typeface = Typeface.MONOSPACE
                    },
                )
                val hex = HexDocument.fromBytes(sample.bytes.copyOf(minOf(sample.bytes.size, 64)))
                card.addView(
                    UiWidgets.label(context, hex.dump(0, 64), 10.5f).apply { typeface = Typeface.MONOSPACE },
                )
            }
            UiWidgets.addCard(root, card)
        }
        if (mediaEntries.size > 50) {
            root.addView(UiWidgets.label(context, "只顯示前 50 個媒體檔，其餘請在 APK 分頁瀏覽。", 12f, ApkExplorerTheme.StatusWarn))
        }
        scroll.addView(root)
        return scroll
    }
}
