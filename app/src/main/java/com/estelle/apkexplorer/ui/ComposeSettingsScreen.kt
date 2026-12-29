package com.estelle.apkexplorer.ui

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.estelle.apkexplorer.core.ApkRepository
import java.io.File

/**
 * Compose 設定頁（新增選項）：App 設定、翻譯引擎、簽名設定、書籤/最近、
 * 備份與 App 資料用量，全部連到 AppDataStore 即改即存。
 */
@Composable
fun ComposeSettingsScreen(host: UiHost) {
    var settings by remember { mutableStateOf(host.appData.settings) }
    var signing by remember { mutableStateOf(host.appData.signing) }
    var refreshTick by remember { mutableStateOf(0) }

    fun update(transform: (com.estelle.apkexplorer.core.AppSettings) -> com.estelle.apkexplorer.core.AppSettings) {
        settings = host.appData.updateSettings(transform)
    }

    MaterialTheme {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .verticalScroll(rememberScrollState())
                .padding(16.dp),
        ) {
            Text("設定", style = MaterialTheme.typography.titleLarge)
            Text(
                "App 資料保存於 ${host.appData.dataDir.absolutePath}（${ApkRepository.formatSize(host.appData.usageBytes())}）",
                style = MaterialTheme.typography.bodySmall,
            )

            SectionTitle("檔案總管")
            ToggleRow("顯示隱藏檔", settings.showHiddenFiles) { v -> update { it.copy(showHiddenFiles = v) } }
            ToggleRow("刪除前確認", settings.confirmBeforeDelete) { v -> update { it.copy(confirmBeforeDelete = v) } }
            ToggleRow("反編譯直接自動保存", settings.autoSaveDecompile) { v -> update { it.copy(autoSaveDecompile = v) } }
            ChoiceRow(
                "排序方式",
                listOf("name" to "名稱", "size" to "大小", "modified" to "修改時間", "extension" to "副檔名"),
                settings.fileSort,
            ) { v -> update { it.copy(fileSort = v) } }
            ToggleRow("排序反序", settings.fileSortDescending) { v -> update { it.copy(fileSortDescending = v) } }

            SectionTitle("翻譯")
            ChoiceRow(
                "即時翻譯引擎（Google 預設）",
                listOf("GOOGLE" to "Google", "BING" to "Bing"),
                settings.translateEngine,
            ) { v -> update { it.copy(translateEngine = v) } }
            ChoiceRow(
                "目標語言",
                listOf("zh-TW" to "繁體中文", "zh-CN" to "簡體中文", "en" to "英文", "ja" to "日文", "ko" to "韓文"),
                settings.translateTargetLang,
            ) { v -> update { it.copy(translateTargetLang = v) } }
            Text(
                "翻譯記憶 ${host.appData.translationMemory.size} 條 · 詞彙表 ${host.appData.glossary.size} 條",
                style = MaterialTheme.typography.bodySmall,
            )
            Row(Modifier.fillMaxWidth().padding(vertical = 4.dp)) {
                OutlinedButton(onClick = { EditorDialogs.translate(host.activity, host) }) { Text("即時/人工翻譯") }
                OutlinedButton(
                    onClick = {
                        host.appData.translationMemory.clear()
                        host.appData.glossary.clear()
                        host.appData.saveTranslationData()
                        refreshTick++
                        host.toast("翻譯記憶與詞彙表已清除")
                    },
                    modifier = Modifier.padding(start = 8.dp),
                ) { Text("清除翻譯記憶") }
            }

            SectionTitle("自定義簽名設定（密碼不保存）")
            Text(
                if (signing.isConfigured) "keystore：${signing.keystorePath}\n別名：${signing.alias}"
                else "尚未設定 keystore（簽名時可選）",
                style = MaterialTheme.typography.bodySmall,
            )
            ToggleRow("簽 v1", signing.signV1) { v ->
                signing = host.appData.updateSigning { it.copy(signV1 = v) }
            }
            ToggleRow("簽 v2（引擎未打包，簽名時會略過並警告）", signing.signV2) { v ->
                signing = host.appData.updateSigning { it.copy(signV2 = v) }
            }
            ToggleRow("簽 v3（引擎未打包，簽名時會略過並警告）", signing.signV3) { v ->
                signing = host.appData.updateSigning { it.copy(signV3 = v) }
            }
            Row(Modifier.fillMaxWidth().padding(vertical = 4.dp)) {
                OutlinedButton(onClick = {
                    host.pickFile("*/*") { file ->
                        signing = host.appData.updateSigning { it.copy(keystorePath = file.absolutePath) }
                        host.toast("keystore 已設定，簽名時輸入密碼與別名")
                    }
                }) { Text("選 keystore") }
                OutlinedButton(
                    onClick = {
                        host.input("簽名別名", "alias", signing.alias) { alias ->
                            signing = host.appData.updateSigning { it.copy(alias = alias) }
                        }
                    },
                    modifier = Modifier.padding(start = 8.dp),
                ) { Text("設定別名") }
                OutlinedButton(
                    onClick = {
                        host.appData.clearSigning()
                        signing = host.appData.signing
                        host.toast("簽名設定已清除")
                    },
                    modifier = Modifier.padding(start = 8.dp),
                ) { Text("清除") }
            }

            SectionTitle("書籤 / 最近開啟")
            val bookmarks = remember(refreshTick) { host.appData.bookmarks.bookmarks() }
            val recents = remember(refreshTick) { host.appData.bookmarks.recents() }
            Text("書籤 ${bookmarks.size} 個 · 最近 ${recents.size} 個", style = MaterialTheme.typography.bodySmall)
            bookmarks.take(10).forEach { bookmark ->
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        "${if (bookmark.pinned) "📌 " else ""}${bookmark.name}",
                        modifier = Modifier.weight(1f),
                        style = MaterialTheme.typography.bodyMedium,
                    )
                    OutlinedButton(onClick = { host.openFile(File(bookmark.path)) }) { Text("開啟") }
                    OutlinedButton(
                        onClick = {
                            host.appData.bookmarks.removeBookmark(bookmark.path)
                            refreshTick++
                        },
                        modifier = Modifier.padding(start = 8.dp),
                    ) { Text("移除") }
                }
            }
            Row(Modifier.fillMaxWidth().padding(vertical = 4.dp)) {
                OutlinedButton(onClick = {
                    val removed = host.appData.bookmarks.pruneMissing()
                    refreshTick++
                    host.toast("已清掉 $removed 個不存在的項目")
                }) { Text("清理不存在項目") }
                OutlinedButton(
                    onClick = {
                        host.appData.bookmarks.clearRecents()
                        refreshTick++
                        host.toast("最近開啟已清除")
                    },
                    modifier = Modifier.padding(start = 8.dp),
                ) { Text("清除最近開啟") }
            }

            SectionTitle("備份 / 資料")
            Row(Modifier.fillMaxWidth().padding(vertical = 4.dp)) {
                Button(onClick = {
                    host.runIo("匯出備份") {
                        val target = File(host.outputDir(), host.appData.suggestedBackupFileName())
                        host.appData.exportBackup(target)
                        "已匯出：${target.absolutePath}"
                    }
                }) { Text("匯出備份") }
                OutlinedButton(
                    onClick = { host.switchTab("TOOLS") },
                    modifier = Modifier.padding(start = 8.dp),
                ) { Text("匯入備份（工具頁）") }
            }
            OutlinedButton(onClick = {
                host.confirm("清除 App 資料", "設定、書籤、翻譯記憶、專案索引都會清除（備份保留）。確定？") {
                    host.appData.clearAll(keepBackups = true)
                    settings = host.appData.settings
                    signing = host.appData.signing
                    refreshTick++
                    host.toast("App 資料已清除")
                }
            }) { Text("清除 App 資料") }
        }
    }
}

@Composable
private fun SectionTitle(text: String) {
    Text(
        text,
        style = MaterialTheme.typography.titleMedium,
        modifier = Modifier.padding(top = 20.dp, bottom = 6.dp),
    )
}

@Composable
private fun ToggleRow(label: String, checked: Boolean, onChange: (Boolean) -> Unit) {
    Row(
        Modifier.fillMaxWidth().padding(vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(label, modifier = Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium)
        Switch(checked = checked, onCheckedChange = onChange)
    }
}

@Composable
private fun ChoiceRow(
    label: String,
    options: List<Pair<String, String>>,
    selected: String,
    onSelect: (String) -> Unit,
) {
    Column(Modifier.fillMaxWidth().padding(vertical = 4.dp)) {
        Text(label, style = MaterialTheme.typography.bodyMedium)
        Row(Modifier.fillMaxWidth()) {
            options.forEach { (value, text) ->
                if (value == selected) {
                    Button(onClick = { onSelect(value) }, modifier = Modifier.padding(end = 6.dp)) { Text(text) }
                } else {
                    OutlinedButton(onClick = { onSelect(value) }, modifier = Modifier.padding(end = 6.dp)) { Text(text) }
                }
            }
        }
    }
}
