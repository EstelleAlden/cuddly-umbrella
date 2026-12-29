package com.estelle.apkexplorer.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

class FileAttributesTest {

    private fun tempDir(): File = Files.createTempDirectory("file-attrs").toFile()

    @Test
    fun copyFullPathAndFileNameOneTap() {
        val dir = tempDir()
        val file = File(dir, "我的 App.apk").also { it.writeBytes(ByteArray(2048)) }
        val attrs = FileAttributes.of(file)
        val clipboard = InMemoryClipboard()

        assertEquals(file.absolutePath, attrs.copyFullPath(clipboard))
        assertEquals(file.absolutePath, clipboard.paste())
        assertEquals("完整路徑", clipboard.label)

        assertEquals("我的 App.apk", attrs.copyFileName(clipboard))
        assertEquals("我的 App.apk", clipboard.paste())
        assertEquals(2, clipboard.copyCount)
    }

    @Test
    fun attributeFieldsCopyable() {
        val dir = tempDir()
        val file = File(dir, "classes.dex").also { it.writeText("dex-content") }
        val attrs = FileAttributes.of(file, includeChecksum = true)
        val clipboard = InMemoryClipboard()

        // 欄位齊全
        val keys = attrs.fields.map { it.key }
        assertTrue(keys.containsAll(listOf("name", "path", "parent", "size", "modified", "md5", "sha256")))
        assertEquals(dir.absolutePath, attrs.parentPath)
        assertEquals("classes", attrs.field("baseName")?.value)
        assertEquals("dex", attrs.field("extension")?.value)

        // 可複製欄位
        assertTrue(attrs.copyField(clipboard, "sha256"))
        assertTrue(clipboard.paste()!!.matches(Regex("[0-9a-f]{64}")))
        assertTrue(attrs.copyField(clipboard, "md5"))
        assertTrue(clipboard.paste()!!.matches(Regex("[0-9a-f]{32}")))
        // 大小欄位複製原始 bytes 數
        assertTrue(attrs.copyField(clipboard, "size"))
        assertEquals(file.length().toString(), clipboard.paste())
        // 不可複製/不存在欄位
        assertFalse(attrs.copyField(clipboard, "permissions"))
        assertFalse(attrs.copyField(clipboard, "不存在"))

        // 整份屬性複製
        val all = attrs.copyAll(clipboard)
        assertTrue(all.contains("完整路徑：${file.absolutePath}"))
        assertEquals(all, clipboard.paste())
    }

    @Test
    fun directoryAttributes() {
        val dir = tempDir()
        File(dir, "a.txt").writeText("a")
        File(dir, "sub").mkdirs()
        File(dir, "sub/b.txt").writeText("bb")
        val attrs = FileAttributes.of(dir)
        assertTrue(attrs.isDirectory)
        assertEquals("2 個檔案、1 個資料夾", attrs.field("contents")?.value)
        assertEquals("資料夾", attrs.field("type")?.value)
    }

    @Test
    fun apkEntryAttributes() {
        val apk = File("/storage/emulated/0/Download/app.apk")
        val entry = ApkEntryInfo(
            path = "res/layout/main.xml",
            name = "main.xml",
            isDirectory = false,
            size = 1234,
            compressedSize = 500,
            method = 8,
            crc = 0,
            timeMillis = 1_700_000_000_000L,
        )
        val attrs = FileAttributes.ofApkEntry(apk, entry)
        val clipboard = InMemoryClipboard()
        assertEquals("main.xml", attrs.fileName)
        assertEquals("/storage/emulated/0/Download/app.apk!/res/layout/main.xml", attrs.fullPath)
        assertEquals(attrs.fullPath, attrs.copyFullPath(clipboard))
        assertEquals("main.xml", attrs.copyFileName(clipboard))
        assertTrue(attrs.copyField(clipboard, "entryPath"))
        assertEquals("res/layout/main.xml", clipboard.paste())
        assertTrue(attrs.copyField(clipboard, "apkPath"))
        assertEquals("/storage/emulated/0/Download/app.apk", clipboard.paste())
    }

    @Test
    fun longPressMenuByFileType() {
        val dir = tempDir()
        fun actions(name: String, isDir: Boolean = false): List<LongPressAction> {
            val f = File(dir, name)
            if (isDir) f.mkdirs() else f.writeText("x")
            return LongPressMenu.build(f).map { it.action }
        }

        val apk = actions("app.apk")
        assertTrue(apk.containsAll(listOf(
            LongPressAction.COPY_FULL_PATH, LongPressAction.COPY_FILE_NAME,
            LongPressAction.DECOMPILE, LongPressAction.EXTRACT_SIGNATURE,
            LongPressAction.SIGN, LongPressAction.INSTALL,
            LongPressAction.EXTRACT, LongPressAction.PROPERTIES,
        )))

        val zip = actions("backup.zip")
        assertTrue(LongPressAction.EXTRACT in zip)
        assertFalse(LongPressAction.DECOMPILE in zip)

        val so = actions("libfoo.so")
        assertTrue(LongPressAction.EDIT_SO in so)

        val txt = actions("strings.xml")
        assertTrue(LongPressAction.EDIT_TEXT in txt)
        assertTrue(LongPressAction.TRANSLATE in txt)

        val folder = actions("folder", isDir = true)
        assertTrue(folder.containsAll(listOf(
            LongPressAction.COPY_FULL_PATH, LongPressAction.COPY_FILE_NAME,
            LongPressAction.COMPRESS, LongPressAction.BOOKMARK,
            LongPressAction.DELETE, LongPressAction.PROPERTIES,
        )))
        assertFalse(LongPressAction.EDIT_HEX in folder)

        // 每種都有複製路徑/檔名/屬性
        for (menu in listOf(apk, zip, so, txt, folder)) {
            assertTrue(LongPressAction.COPY_FULL_PATH in menu)
            assertTrue(LongPressAction.COPY_FILE_NAME in menu)
            assertTrue(LongPressAction.PROPERTIES in menu)
        }
    }

    @Test
    fun handleCopyAction() {
        val dir = tempDir()
        val file = File(dir, "a.apk").also { it.writeText("x") }
        val clipboard = InMemoryClipboard()

        assertTrue(LongPressMenu.handleCopyAction(LongPressAction.COPY_FULL_PATH, file, clipboard))
        assertEquals(file.absolutePath, clipboard.paste())
        assertTrue(LongPressMenu.handleCopyAction(LongPressAction.COPY_FILE_NAME, file, clipboard))
        assertEquals("a.apk", clipboard.paste())
        // 其他動作交給 UI
        assertFalse(LongPressMenu.handleCopyAction(LongPressAction.DELETE, file, clipboard))
        assertEquals("a.apk", clipboard.paste())
    }
}
