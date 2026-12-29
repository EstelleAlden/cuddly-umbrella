package com.estelle.apkexplorer.ui

import android.content.Context
import android.view.View

/** 相容保留：原 UI 包的工具頁已擴充為 ToolsScreen（全部核心選項接上）。 */
object RepackToolsScreen {
    fun build(context: Context, host: UiHost): View = ToolsScreen.build(context, host)
}
