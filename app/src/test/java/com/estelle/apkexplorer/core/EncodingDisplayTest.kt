package com.estelle.apkexplorer.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/** 中文解釋亂碼回歸測試：檔案/entry 解碼、顯示與解釋器輸入正規化。 */
class EncodingDisplayTest {

    @Test
    fun big5AndGb18030CodeDecodeBeforeExplain() {
        val traditional = "// 中文解釋：讀取檔案並顯示結果\nval title = \"繁體中文測試\"\n"
        val big5 = EncodingDetector.decodeTextOrNull(traditional.toByteArray(charset("Big5")))
        assertNotNull(big5)
        assertEquals("Big5", big5!!.charset.name())
        assertEquals(traditional, big5.text)
        val explained = CodeExplainer.explain(big5.text).toText()
        assertTrue(explained.contains("中文解釋：讀取檔案並顯示結果"))
        assertFalse(explained.contains('\uFFFD'))

        val simplified = "// 简体中文解释：读取文件并显示结果\nval title = \"简体中文测试\"\n"
        val gb = EncodingDetector.decodeTextOrNull(simplified.toByteArray(charset("GB18030")))
        assertNotNull(gb)
        assertEquals("GB18030", gb!!.charset.name())
        assertEquals(simplified, gb.text)
    }

    @Test
    fun utf16WithoutBomAndDeclaredXmlEncoding() {
        val code = "// 中文解釋中文解釋中文解釋\nval x = \"讀取檔案\"\n"
        val utf16le = EncodingDetector.decodeTextOrNull(code.toByteArray(Charsets.UTF_16LE))
        assertNotNull(utf16le)
        assertEquals("UTF-16LE", utf16le!!.charset.name())
        assertEquals(code, utf16le.text)

        val utf16be = EncodingDetector.decodeTextOrNull(code.toByteArray(Charsets.UTF_16BE))
        assertNotNull(utf16be)
        assertEquals("UTF-16BE", utf16be!!.charset.name())
        assertEquals(code, utf16be.text)

        val xml = "<?xml version=\"1.0\" encoding=\"Big5\"?>\n" +
            "<resources><string name=\"title\">繁體中文標題</string></resources>"
        val declared = EncodingDetector.decodeTextOrNull(xml.toByteArray(charset("Big5")))
        assertNotNull(declared)
        assertEquals("Big5", declared!!.charset.name())
        assertEquals(xml, declared.text)
        assertEquals(xml, AxmlDecoder.decode(xml.toByteArray(charset("Big5"))))
    }

    @Test
    fun binaryEntriesAreNotDecodedAsText() {
        assertNull(EncodingDetector.decodeTextOrNull("dex\n035\u0000".toByteArray(Charsets.US_ASCII) + ByteArray(64)))
        assertNull(EncodingDetector.decodeTextOrNull(byteArrayOf(0x7F, 'E'.code.toByte(), 'L'.code.toByte(), 'F'.code.toByte()) + ByteArray(64)))
        assertNull(EncodingDetector.decodeTextOrNull(byteArrayOf(0x02, 0x00, 0x0C, 0x00) + ByteArray(64)))
        assertNull(EncodingDetector.decodeTextOrNull(byteArrayOf(0x03, 0x00, 0x08, 0x00) + ByteArray(64)))
        assertNull(EncodingDetector.decodeTextOrNull(ByteArray(256) { (it * 37 % 256).toByte() }))
    }

    @Test
    fun truncatedPreviewDoesNotLeaveReplacementChar() {
        val text = "中文解釋測試"
        val utf8 = text.toByteArray(Charsets.UTF_8)
        val cutUtf8 = EncodingDetector.decodeTextOrNull(
            utf8.copyOf(utf8.size - 1), truncated = true,
        )
        assertNotNull(cutUtf8)
        assertFalse(cutUtf8!!.text.contains('\uFFFD'))

        val big5 = text.toByteArray(charset("Big5"))
        val cutBig5 = EncodingDetector.decodeTextOrNull(
            big5.copyOf(big5.size - 1), truncated = true,
        )
        assertNotNull(cutBig5)
        assertFalse(cutBig5!!.text.contains('\uFFFD'))
    }

    @Test
    fun explainerRepairsDoubleEncodedChineseAndEscapesControls() {
        val original = "// 中文解釋：讀取檔案\nval x = 1"
        val mojibake = original.toByteArray(Charsets.UTF_8)
            .toString(charset("ISO-8859-1"))
        val repaired = CodeExplainer.explain(mojibake).toText()
        assertTrue(repaired.contains("中文解釋：讀取檔案"))
        assertFalse(repaired.contains('\uFFFD'))

        val withControls = CodeExplainer.explain("val s = \"a\u0000b\u001Bc\"").toText()
        assertTrue(withControls.contains("\\0"))
        assertTrue(withControls.contains("\\u001B"))
        assertFalse(withControls.contains('\u0000'))
    }

    @Test
    fun searchDecodesBig5EntryText() {
        val apkFile = File.createTempFile("encoding-search", ".apk")
        try {
            ZipOutputStream(apkFile.outputStream()).use { zip ->
                zip.putNextEntry(ZipEntry("assets/code.txt"))
                zip.write("// 中文解釋關鍵字\nval x = 1\n".toByteArray(charset("Big5")))
                zip.closeEntry()
            }
            val apk = ApkRepository.load(apkFile, apkFile.name)
            val hits = SearchEngine.search(
                apk,
                emptyList(),
                SearchOptions(
                    query = "中文解釋關鍵字",
                    searchEntryNames = false,
                    searchDexStrings = false,
                    searchClassesAndMembers = false,
                ),
            )
            assertEquals(1, hits.size)
            assertTrue(hits.single().snippet!!.contains("中文解釋關鍵字"))
            assertFalse(hits.single().snippet!!.contains('\uFFFD'))
        } finally {
            apkFile.delete()
        }
    }
}
