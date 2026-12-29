package com.estelle.apkexplorer.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.File
import java.nio.file.Files
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

class FileOpsTest {

    private fun tempDir(): File = Files.createTempDirectory("fileops-test").toFile()

    // ---- 新增文件 / 資料夾 ----

    @Test
    fun createFileAndFolder() {
        val dir = tempDir()
        val file = FileOps.createFile(dir, "筆記.txt", text = "你好")
        assertTrue(file.isFile)
        assertEquals("你好", file.readText(Charsets.UTF_8))

        val folder = FileOps.createFolder(dir, "新資料夾")
        assertTrue(folder.isDirectory)

        // 同名預設 FAIL
        try {
            FileOps.createFile(dir, "筆記.txt")
            fail("同名應丟例外")
        } catch (e: FileOperationException) {
            assertTrue(e.message!!.contains("已存在"))
        }
        // RENAME 自動編號
        val renamed = FileOps.createFile(dir, "筆記.txt", policy = ConflictPolicy.RENAME)
        assertEquals("筆記 (1).txt", renamed.name)
        // SKIP 資料夾回既有
        assertEquals(folder, FileOps.createFolder(dir, "新資料夾", ConflictPolicy.SKIP))
    }

    @Test
    fun invalidNamesRejected() {
        val dir = tempDir()
        for (bad in listOf("", "  ", ".", "..", "a/b", "a\\b", "a:b", "name.")) {
            try {
                FileOps.createFile(dir, bad)
                fail("不合法名稱應丟例外：'$bad'")
            } catch (e: FileOperationException) {
                // 預期
            }
        }
    }

    // ---- 複製 / 移動 / 重新命名 / 刪除 ----

    @Test
    fun copyMoveRenameDelete() {
        val dir = tempDir()
        val src = FileOps.createFolder(dir, "src")
        FileOps.createFile(src, "a.txt", text = "aaa")
        val sub = FileOps.createFolder(src, "sub")
        FileOps.createFile(sub, "b.bin", content = ByteArray(100) { it.toByte() })

        val dest = FileOps.createFolder(dir, "dest")
        var lastProgress = 0L
        val copied = FileOps.copy(src, dest, onProgress = { done, _ -> lastProgress = done })
        assertEquals(103L, copied.bytes)
        assertEquals(103L, lastProgress)
        assertTrue(File(dest, "src/sub/b.bin").isFile)
        assertEquals("aaa", File(dest, "src/a.txt").readText())

        // SKIP 衝突
        val skipped = FileOps.copy(src, dest, ConflictPolicy.SKIP)
        assertTrue(skipped.skipped)
        assertNull(skipped.destination)

        // 移動
        val dest2 = FileOps.createFolder(dir, "dest2")
        val moved = FileOps.move(File(dest, "src/a.txt"), dest2)
        assertTrue(File(dest2, "a.txt").isFile)
        assertFalse(File(dest, "src/a.txt").exists())
        assertEquals(3L, moved.bytes)

        // 重新命名
        val renamed = FileOps.rename(File(dest2, "a.txt"), "改名.txt")
        assertEquals("改名.txt", renamed.name)
        assertTrue(File(dest2, "改名.txt").isFile)

        // 刪除遞迴
        val count = FileOps.delete(File(dest, "src"))
        assertTrue(count >= 3)
        assertFalse(File(dest, "src").exists())
    }

    @Test
    fun copyIntoSelfRejected() {
        val dir = tempDir()
        val src = FileOps.createFolder(dir, "src")
        val inner = FileOps.createFolder(src, "inner")
        try {
            FileOps.copy(src, inner)
            fail("複製進自己應丟例外")
        } catch (e: FileOperationException) {
            assertTrue(e.message!!.contains("自己"))
        }
    }

    @Test
    fun listAndProperties() {
        val dir = tempDir()
        FileOps.createFolder(dir, "資料夾")
        FileOps.createFile(dir, "b.txt", text = "12345")
        FileOps.createFile(dir, ".hidden", text = "h")
        FileOps.createFile(dir, "a.apk", content = ByteArray(10))

        val visible = FileOps.list(dir)
        assertEquals(listOf("資料夾", "a.apk", "b.txt"), visible.map { it.name })
        val all = FileOps.list(dir, showHidden = true)
        assertEquals(4, all.size)

        val props = FileOps.properties(dir)
        assertTrue(props.isDirectory)
        assertEquals(3, props.fileCount)
        assertEquals(1, props.dirCount)
        assertEquals(16L, props.sizeBytes)

        val apkProps = FileOps.properties(File(dir, "a.apk"))
        assertEquals("application/vnd.android.package-archive", apkProps.mimeType)
        assertEquals("apk", apkProps.extension)
        assertEquals("text/plain", FileOps.mimeTypeFor("x.txt"))
        assertNull(FileOps.mimeTypeFor("x.unknownext"))
    }

    // ---- ZIP 壓縮 / 解壓縮 ----

    @Test
    fun zipRoundTrip() {
        val dir = tempDir()
        val src = FileOps.createFolder(dir, "專案")
        FileOps.createFile(src, "說明.txt", text = "中文內容".repeat(50))
        val sub = FileOps.createFolder(src, "子目錄")
        FileOps.createFile(sub, "data.bin", content = ByteArray(2048) { (it % 251).toByte() })
        FileOps.createFolder(src, "空資料夾")
        val single = FileOps.createFile(dir, "單檔.txt", text = "single")

        val zip = File(dir, "out.zip")
        val result = ZipArchive.compress(listOf(src, single), zip)
        assertTrue(zip.isFile)
        assertTrue(ZipArchive.isZipFile(zip))
        assertFalse(ZipArchive.isZipFile(single))
        assertTrue(result.entries >= 5)

        val entries = ZipArchive.list(zip)
        assertTrue(entries.any { it.path == "專案/說明.txt" })
        assertTrue(entries.any { it.path == "專案/空資料夾/" && it.isDirectory })
        assertTrue(entries.any { it.path == "單檔.txt" })

        val outDir = File(dir, "解壓")
        val extracted = ZipArchive.extract(zip, outDir)
        assertEquals(3, extracted.filesExtracted)
        assertTrue(extracted.skipped.isEmpty())
        assertEquals("中文內容".repeat(50), File(outDir, "專案/說明.txt").readText())
        assertTrue(File(outDir, "專案/空資料夾").isDirectory)
        assertEquals(2048L, File(outDir, "專案/子目錄/data.bin").length())

        // 單一 entry 解出
        val one = ZipArchive.extractEntry(zip, "單檔.txt", File(dir, "one.txt"))
        assertEquals("single", one.readText())
    }

    @Test
    fun zipSlipAndBombGuards() {
        val dir = tempDir()
        val evil = File(dir, "evil.zip")
        ZipOutputStream(evil.outputStream()).use { zos ->
            zos.putNextEntry(ZipEntry("../evil.txt"))
            zos.write("pwned".toByteArray())
            zos.closeEntry()
            zos.putNextEntry(ZipEntry("/abs.txt"))
            zos.write("abs".toByteArray())
            zos.closeEntry()
            zos.putNextEntry(ZipEntry("good.txt"))
            zos.write("ok".toByteArray())
            zos.closeEntry()
        }
        val outDir = File(dir, "out")
        val result = ZipArchive.extract(evil, outDir)
        assertEquals(1, result.filesExtracted)
        assertEquals(2, result.skipped.size)
        assertFalse(File(dir, "evil.txt").exists())
        assertEquals("ok", File(outDir, "good.txt").readText())

        // 總大小上限
        val big = File(dir, "big.zip")
        ZipOutputStream(big.outputStream()).use { zos ->
            zos.putNextEntry(ZipEntry("big.bin"))
            zos.write(ByteArray(10_000))
            zos.closeEntry()
        }
        try {
            ZipArchive.extract(big, File(dir, "out2"), maxTotalBytes = 1_000)
            fail("超過大小上限應丟例外")
        } catch (e: FileOperationException) {
            assertTrue(e.message!!.contains("上限"))
        }
    }

    @Test
    fun compressConflictAndSelfInclusion() {
        val dir = tempDir()
        val src = FileOps.createFolder(dir, "src")
        FileOps.createFile(src, "a.txt", text = "a")
        // zip 放在來源資料夾內：不應把自己壓進去
        val zipInside = File(src, "inside.zip")
        val result = ZipArchive.compress(listOf(src), zipInside)
        assertTrue(zipInside.isFile)
        val names = ZipArchive.list(zipInside).map { it.path }
        assertFalse(names.any { it.contains("inside.zip") })
        assertTrue(result.entries >= 2)

        // 同名 FAIL
        try {
            ZipArchive.compress(listOf(src), zipInside)
            fail("同名應丟例外")
        } catch (e: FileOperationException) {
            assertTrue(e.message!!.contains("已存在"))
        }
    }

    // ---- 已安裝程式（純邏輯部分） ----

    private fun fakeApp(
        pkg: String,
        label: String,
        system: Boolean = false,
        updated: Boolean = false,
        enabled: Boolean = true,
        size: Long = 1000,
        installTime: Long = 100,
    ) = InstalledAppInfo(
        packageName = pkg,
        label = label,
        versionName = "1.2.3",
        versionCode = 123,
        minSdk = 26,
        targetSdk = 36,
        apkPath = "/data/app/$pkg/base.apk",
        splitApkPaths = listOf("/data/app/$pkg/split_config.arm64.apk"),
        dataDir = "/data/data/$pkg",
        isSystem = system,
        isUpdatedSystem = updated,
        enabled = enabled,
        uid = 10001,
        firstInstallTimeMillis = installTime,
        lastUpdateTimeMillis = installTime + 10,
        installerPackage = "com.android.vending",
        apkSizeBytes = size,
        totalApkSizeBytes = size + 100,
    )

    @Test
    fun installedAppsFilterSortQuery() {
        val apps = listOf(
            fakeApp("com.example.b", "Beta 程式", size = 500, installTime = 200),
            fakeApp("com.example.a", "Alpha", size = 900, installTime = 300),
            fakeApp("com.android.settings", "設定", system = true, updated = true, size = 100),
            fakeApp("com.example.off", "停用程式", enabled = false, size = 50, installTime = 50),
        )
        assertEquals(3, InstalledApps.filterApps(apps, AppFilter.USER).size)
        assertEquals(1, InstalledApps.filterApps(apps, AppFilter.SYSTEM).size)
        assertEquals(1, InstalledApps.filterApps(apps, AppFilter.UPDATED_SYSTEM).size)
        assertEquals(1, InstalledApps.filterApps(apps, AppFilter.DISABLED).size)
        assertEquals(
            listOf("com.example.a"),
            InstalledApps.filterApps(apps, AppFilter.ALL, "alpha").map { it.packageName }
        )
        assertEquals(
            listOf("com.android.settings"),
            InstalledApps.filterApps(apps, AppFilter.ALL, "settings").map { it.packageName }
        )
        assertEquals(
            "com.example.a",
            InstalledApps.sortApps(apps, AppSort.SIZE).first().packageName
        )
        assertEquals(
            "com.example.a",
            InstalledApps.sortApps(apps, AppSort.INSTALL_TIME).first().packageName
        )
        assertTrue(apps[0].isSplit)
    }

    @Test
    fun extractApkNamingAndFiles() {
        val dir = tempDir()
        val app = fakeApp("com.example.a", "Alpha/程式:測試")
        // 不合法字元換底線
        assertEquals(
            "Alpha_程式_測試_com.example.a_1.2.3.apk",
            InstalledApps.extractFileName(app)
        )

        val base = FileOps.createFile(dir, "base.apk", content = ByteArray(64) { 1 })
        val split = FileOps.createFile(dir, "split.apk", content = ByteArray(32) { 2 })
        val dest = File(dir, "extracted")
        val files = InstalledApps.extractFiles(
            listOf(base to InstalledApps.extractFileName(app), split to "com.example.a_split.apk"),
            dest,
        )
        assertEquals(2, files.size)
        assertEquals(64L, files[0].length())
        assertEquals(32L, files[1].length())

        // RENAME 衝突自動編號
        val again = InstalledApps.extractFiles(
            listOf(base to InstalledApps.extractFileName(app)), dest
        )
        assertTrue(again[0].name.contains("(1)"))

        // 來源不存在丟例外
        try {
            InstalledApps.extractFiles(listOf(File(dir, "nope.apk") to "x.apk"), dest)
            fail("來源不存在應丟例外")
        } catch (e: FileOperationException) {
            assertTrue(e.message!!.contains("不存在"))
        }
    }
}
