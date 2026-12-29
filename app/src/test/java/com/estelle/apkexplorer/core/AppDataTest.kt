package com.estelle.apkexplorer.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.File
import java.nio.file.Files

class AppDataTest {

    private fun tempDir(): File = Files.createTempDirectory("apkexplorer-appdata").toFile()

    private fun populatedStore(dir: File): AppDataStore {
        val store = AppDataStore(dir) { 1_700_000_000_000L }
        store.updateSettings {
            it.copy(
                theme = "dark",
                translateEngine = "BING",
                showHiddenFiles = true,
                lastBrowseDir = "/storage/emulated/0/Download",
                extra = mapOf("editorFontSize" to "14"),
            )
        }
        store.updateSigning {
            it.copy(
                keystorePath = "/storage/emulated/0/Download/my.keystore",
                alias = "mykey",
                signerName = "ESTELLE",
            )
        }
        store.bookmarks.addBookmark("/storage/emulated/0/Download", "下載", pinned = true)
        store.bookmarks.recordOpened("/storage/emulated/0/Download/app.apk")
        store.bookmarks.recordOpened("/storage/emulated/0/Download/app.apk")
        store.translationMemory.putManual("Settings", "設定", "en", "zh-TW")
        store.glossary.add("download", "下載", "en", "zh-TW")
        store.saveTranslationData()
        store.upsertProject(
            ProjectRecord(
                id = "p1", name = "範例 App",
                apkPath = "/storage/emulated/0/Download/app.apk",
                projectDir = "/data/projects/p1",
                createdAtMillis = 1000, lastOpenedAtMillis = 2000,
                state = mapOf("openClass" to "com.example.Main"),
            ),
        )
        return store
    }

    @Test
    fun privateDirLayoutAndPersistenceAcrossInstances() {
        val dir = tempDir()
        populatedStore(dir)

        // 統一存私有目錄下的 apkexplorer/
        val dataDir = File(dir, "apkexplorer")
        assertTrue(File(dataDir, "settings.json").isFile)
        assertTrue(File(dataDir, "signing.json").isFile)
        assertTrue(File(dataDir, "bookmarks.tsv").isFile)
        assertTrue(File(dataDir, "translation-memory.tsv").isFile)
        assertTrue(File(dataDir, "glossary.tsv").isFile)
        assertTrue(File(dataDir, "projects.json").isFile)
        assertTrue(File(dataDir, "backups").isDirectory)

        // 新實例讀回全部
        val reopened = AppDataStore(dir)
        assertEquals("dark", reopened.settings.theme)
        assertEquals("BING", reopened.settings.translateEngine)
        assertTrue(reopened.settings.showHiddenFiles)
        assertEquals("14", reopened.settings.extra["editorFontSize"])
        assertEquals("mykey", reopened.signing.alias)
        assertTrue(reopened.signing.isConfigured)
        assertEquals(1, reopened.bookmarks.bookmarks().size)
        assertTrue(reopened.bookmarks.bookmarks()[0].pinned)
        assertEquals(2, reopened.bookmarks.recents()[0].openCount)
        assertEquals("設定", reopened.translationMemory.get("Settings", "en", "zh-TW")?.translatedText)
        assertEquals(1, reopened.glossary.size)
        assertEquals("com.example.Main", reopened.project("p1")?.state?.get("openClass"))
        assertTrue(reopened.usageBytes() > 0)
    }

    @Test
    fun defaultsWhenNoData() {
        val store = AppDataStore(tempDir())
        assertEquals("GOOGLE", store.settings.translateEngine) // 預設 Google
        assertEquals("zh-TW", store.settings.translateTargetLang)
        assertFalse(store.signing.isConfigured)
        assertTrue(store.projects().isEmpty())
        assertTrue(store.bookmarks.bookmarks().isEmpty())
    }

    @Test
    fun signingNeverStoresPassword() {
        val dir = tempDir()
        val store = populatedStore(dir)
        val signingJson = store.signingFile.readText()
        assertFalse(signingJson.lowercase().contains("password"))

        // 備份也不含密碼欄位
        val backup = store.exportBackupJson()
        assertFalse(backup.lowercase().contains("password"))
        assertFalse(backup.lowercase().contains("secret"))

        // 匯入混有密碼的備份：剔除 + 警告，不保存
        val poisoned = backup.replace(
            "\"alias\": \"mykey\"",
            "\"alias\": \"mykey\", \"keystorePassword\": \"hunter2\", \"keyPassword\": \"hunter3\"",
        )
        assertTrue(poisoned.contains("hunter2"))
        val target = AppDataStore(tempDir())
        val report = target.importBackupJson(poisoned, BackupImportMode.REPLACE)
        assertEquals("mykey", target.signing.alias)
        assertTrue(report.warnings.any { it.contains("密碼") })
        assertFalse(target.signingFile.readText().contains("hunter"))
        assertFalse(target.exportBackupJson().contains("hunter"))
    }

    @Test
    fun backupExportImportReplaceRoundTrip() {
        val source = populatedStore(tempDir())
        val backupFile = source.exportBackup()
        assertTrue(backupFile.isFile)
        assertTrue(backupFile.name.startsWith("apkexplorer-backup-"))
        assertTrue(backupFile.name.endsWith(".json"))

        val targetDir = tempDir()
        val target = AppDataStore(targetDir)
        // 先塞雜資料，REPLACE 應清掉
        target.bookmarks.addBookmark("/tmp/old", "舊書籤")
        target.translationMemory.putManual("Old", "舊", "en", "zh-TW")
        target.saveTranslationData()

        val report = target.importBackup(backupFile, BackupImportMode.REPLACE)
        assertEquals(1, report.bookmarks)
        assertEquals(1, report.recents)
        assertEquals(1, report.translationEntries)
        assertEquals(1, report.glossaryTerms)
        assertEquals(1, report.projects)
        assertEquals("dark", target.settings.theme)
        assertEquals("ESTELLE", target.signing.signerName)
        assertNull(target.translationMemory.get("Old", "en", "zh-TW"))
        assertFalse(target.bookmarks.isBookmarked("/tmp/old"))

        // 匯入後重開實例仍在
        val reopened = AppDataStore(targetDir)
        assertEquals("設定", reopened.translationMemory.get("Settings", "en", "zh-TW")?.translatedText)
        assertEquals(1, reopened.projects().size)
    }

    @Test
    fun backupImportMergeKeepsExisting() {
        val source = populatedStore(tempDir())
        val backup = source.exportBackupJson()

        val target = AppDataStore(tempDir())
        target.updateSettings { it.copy(theme = "light", language = "en") }
        target.bookmarks.addBookmark("/storage/emulated/0/DCIM", "相簿")
        target.translationMemory.putManual("Hello", "你好", "en", "zh-TW")
        target.saveTranslationData()
        target.upsertProject(ProjectRecord("p2", "另一個", "/a.apk", "/data/p2", 1, 2))

        val report = target.importBackupJson(backup, BackupImportMode.MERGE)
        assertEquals(1, report.projects)
        // 書籤合併：舊的還在、備份的也進來
        assertEquals(2, target.bookmarks.bookmarks().size)
        assertTrue(target.bookmarks.isBookmarked("/storage/emulated/0/DCIM"))
        // 翻譯記憶合併
        assertEquals("你好", target.translationMemory.get("Hello", "en", "zh-TW")?.translatedText)
        assertEquals("設定", target.translationMemory.get("Settings", "en", "zh-TW")?.translatedText)
        // 專案合併
        assertEquals(2, target.projects().size)
        // 設定以備份欄位覆蓋
        assertEquals("dark", target.settings.theme)
    }

    @Test
    fun projectTouchAndRemove() {
        var now = 1000L
        val store = AppDataStore(tempDir()) { now }
        store.upsertProject(ProjectRecord("a", "A", "/a.apk", "/data/a", 100, 100))
        store.upsertProject(ProjectRecord("b", "B", "/b.apk", "/data/b", 100, 500))
        assertEquals("b", store.projects()[0].id) // 最後開啟新到舊

        now = 9000L
        val touched = store.touchProject("a", mapOf("tab" to "dex"))
        assertEquals(9000L, touched?.lastOpenedAtMillis)
        assertEquals("dex", touched?.state?.get("tab"))
        assertEquals("a", store.projects()[0].id)
        assertNull(store.touchProject("不存在"))

        assertTrue(store.removeProject("a"))
        assertFalse(store.removeProject("a"))
        assertEquals(1, store.projects().size)
    }

    @Test
    fun corruptFilesFallBackToDefaults() {
        val dir = tempDir()
        val store = populatedStore(dir)
        store.settingsFile.writeText("{ 這不是 JSON")
        store.signingFile.writeText("???")
        store.projectsFile.writeText("[1,2")

        val reopened = AppDataStore(dir) // 不崩，退回預設
        assertEquals("system", reopened.settings.theme)
        assertFalse(reopened.signing.isConfigured)
        assertTrue(reopened.projects().isEmpty())
        // 書籤/翻譯不受影響
        assertEquals(1, reopened.bookmarks.bookmarks().size)
        assertEquals(1, reopened.translationMemory.size)
    }

    @Test
    fun invalidBackupRejected() {
        val store = AppDataStore(tempDir())
        try {
            store.importBackupJson("""{"format":"other","version":1}""")
            fail("應丟 AppDataException")
        } catch (e: AppDataException) {
            assertTrue(e.message!!.contains("不是 ApkExplorer 備份"))
        }
        try {
            store.importBackupJson("""{"format":"apkexplorer-backup","version":99}""")
            fail("應丟 AppDataException")
        } catch (e: AppDataException) {
            assertTrue(e.message!!.contains("版本"))
        }
        try {
            store.importBackupJson("not json")
            fail("應丟 AppDataException")
        } catch (e: AppDataException) {
            // 預期
        }
        try {
            store.importBackup(File("/不存在/backup.json"))
            fail("應丟 AppDataException")
        } catch (e: AppDataException) {
            // 預期
        }
    }

    @Test
    fun clearAllKeepsBackupsByDefault() {
        val dir = tempDir()
        val store = populatedStore(dir)
        val backup = store.exportBackup()
        store.clearAll()
        assertEquals("system", store.settings.theme)
        assertFalse(store.signing.isConfigured)
        assertTrue(store.bookmarks.bookmarks().isEmpty())
        assertEquals(0, store.translationMemory.size)
        assertTrue(store.projects().isEmpty())
        assertTrue(backup.isFile) // 備份保留，可匯入回復

        val report = store.importBackup(backup, BackupImportMode.REPLACE)
        assertEquals(1, report.projects)
        assertEquals("dark", store.settings.theme)
    }

    @Test
    fun jsonEscapingRoundTrip() {
        val store = AppDataStore(tempDir())
        store.translationMemory.putManual(
            "Quote \"and\" newline\n tab\t emoji 🌸",
            "引號\"換行\n定位\t表情🌸",
            "en", "zh-TW",
        )
        store.saveTranslationData()
        val backup = store.exportBackupJson()

        val target = AppDataStore(tempDir())
        target.importBackupJson(backup, BackupImportMode.REPLACE)
        val entry = target.translationMemory.all().single()
        assertEquals("引號\"換行\n定位\t表情🌸", entry.translatedText)
        assertTrue(entry.sourceText.contains("🌸"))
    }
}
