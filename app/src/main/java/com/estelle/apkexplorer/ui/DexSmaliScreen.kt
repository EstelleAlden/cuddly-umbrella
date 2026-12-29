package com.estelle.apkexplorer.ui

import android.content.Context
import android.view.View
import android.widget.LinearLayout
import android.widget.ScrollView
import com.estelle.apkexplorer.core.DecompileOptions
import com.estelle.apkexplorer.core.JadxEngine
import com.estelle.apkexplorer.core.SmaliEngines
import com.estelle.apkexplorer.ui.ApkExplorerTheme.dp

/** DEX 類別瀏覽：搜尋、點類別反編譯（自動保存）、全部反編譯、Smali 骨架。 */
object DexSmaliScreen {
    private var query: String = ""

    fun build(context: Context, host: UiHost): View {
        val scroll = ScrollView(context)
        val root = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(context.dp(16), context.dp(12), context.dp(16), context.dp(16))
        }
        val jadxAvailable = JadxEngine.isAvailable()
        val smaliAvailable = SmaliEngines.bestAvailable().isAvailable()
        root.addView(
            UiWidgets.label(
                context,
                "反編譯引擎：${if (jadxAvailable) "jadx" else "Smali 骨架（jadx 未打包）"} · " +
                    "Smali 組譯：${if (smaliAvailable) "可用" else "未打包"} · 選項 ${DecompileOptions().fingerprint()}",
                12f,
                if (jadxAvailable) ApkExplorerTheme.StatusOk else ApkExplorerTheme.StatusWarn,
            ),
        )
        val analysis = host.analysis
        if (analysis == null) {
            root.addView(UiWidgets.label(context, "載入 APK 後即可瀏覽 DEX 類別、欄位、方法。", 13f, ApkExplorerTheme.MutedLight))
            scroll.addView(root)
            return scroll
        }
        root.addView(
            UiWidgets.buttonRow(
                context,
                UiWidgets.button(context, "搜尋類別") {
                    host.input("搜尋類別", "類別名關鍵字", query) { q -> query = q; host.refresh() }
                },
                UiWidgets.button(context, "全部反編譯並自動保存", primary = true) {
                    ToolsScreen.decompileAll(context, host)
                },
            ),
        )
        if (query.isNotBlank()) {
            root.addView(UiWidgets.label(context, "篩選：$query", 12f, ApkExplorerTheme.MutedLight))
        }
        analysis.dexFiles.forEach { dex ->
            root.addView(
                UiWidgets.label(
                    context,
                    "${dex.dexName} v${dex.version} · ${dex.classes.size} 類別 · ${dex.strings.size} 字串",
                    13f, ApkExplorerTheme.Accent, bold = true,
                ),
            )
            val shown = dex.classes.filter {
                query.isBlank() || it.dottedName.contains(query, ignoreCase = true)
            }
            shown.take(200).forEach { cls ->
                val card = UiWidgets.card(context, onClick = { host.classAction(cls.descriptor) })
                card.addView(UiWidgets.label(context, "${cls.modifiers} ${cls.dottedName}", 12.5f))
                card.addView(
                    UiWidgets.label(
                        context,
                        "${cls.methods.size} 方法 · ${cls.fields.size} 欄位" +
                            (cls.superDescriptor?.let { " · 父類別 $it" } ?: ""),
                        11.5f, ApkExplorerTheme.MutedLight,
                    ),
                )
                UiWidgets.addCard(root, card)
            }
            if (shown.size > 200) {
                root.addView(UiWidgets.label(context, "只顯示前 200 個，請搜尋縮小範圍。", 12f, ApkExplorerTheme.StatusWarn))
            }
        }
        scroll.addView(root)
        return scroll
    }
}
