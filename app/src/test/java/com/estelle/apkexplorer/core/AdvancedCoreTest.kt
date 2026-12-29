package com.estelle.apkexplorer.core

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.file.Files
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream

class AdvancedCoreTest {

    private fun tempDir(): File = Files.createTempDirectory("advanced-test").toFile()

    // ------------------------------------------------------------ arsc 合成

    /** 建一個最小 resources.arsc：table header + 全域字串池（UTF-8）+ package（type/key 池）。 */
    private fun buildArsc(globalStrings: List<String>, keyStrings: List<String>): ByteArray {
        val globalPool = buildStringPool(globalStrings, utf8 = true)
        val typePool = buildStringPool(listOf("string"), utf8 = true)
        val keyPool = buildStringPool(keyStrings, utf8 = false)
        // package header 288 bytes
        val packageHeaderSize = 288
        val packageBody = typePool + keyPool
        val packageChunk = ByteBuffer.allocate(packageHeaderSize + packageBody.size)
            .order(ByteOrder.LITTLE_ENDIAN)
        packageChunk.putShort(0x0200); packageChunk.putShort(packageHeaderSize.toShort())
        packageChunk.putInt(packageHeaderSize + packageBody.size)
        packageChunk.putInt(0x7f) // package id
        // name 256 bytes 全零（position 12..268）
        packageChunk.position(268)
        packageChunk.putInt(packageHeaderSize) // typeStrings offset
        packageChunk.putInt(0) // lastPublicType
        packageChunk.putInt(packageHeaderSize + typePool.size) // keyStrings offset
        packageChunk.putInt(0) // lastPublicKey
        packageChunk.putInt(0) // typeIdOffset
        packageChunk.position(packageHeaderSize)
        packageChunk.put(packageBody)

        val tableHeaderSize = 12
        val total = tableHeaderSize + globalPool.size + packageChunk.array().size
        val table = ByteBuffer.allocate(total).order(ByteOrder.LITTLE_ENDIAN)
        table.putShort(0x0002); table.putShort(tableHeaderSize.toShort())
        table.putInt(total); table.putInt(1) // packageCount
        table.put(globalPool); table.put(packageChunk.array())
        return table.array()
    }

    private fun buildStringPool(strings: List<String>, utf8: Boolean): ByteArray {
        val encoded = strings.map { s ->
            if (utf8) {
                val bytes = s.toByteArray(Charsets.UTF_8)
                val out = java.io.ByteArrayOutputStream()
                fun len8(len: Int) {
                    if (len >= 0x80) { out.write((len shr 8) or 0x80); out.write(len and 0xFF) }
                    else out.write(len)
                }
                len8(s.length); len8(bytes.size); out.write(bytes); out.write(0)
                out.toByteArray()
            } else {
                val out = java.io.ByteArrayOutputStream()
                out.write(s.length and 0xFF); out.write((s.length shr 8) and 0xFF)
                out.write(s.toByteArray(Charsets.UTF_16LE)); out.write(0); out.write(0)
                out.toByteArray()
            }
        }
        val headerSize = 28
        val stringsStart = headerSize + strings.size * 4
        var dataSize = 0
        val offsets = encoded.map { val o = dataSize; dataSize += it.size; o }
        var total = stringsStart + dataSize
        total += (4 - total % 4) % 4
        val buf = ByteBuffer.allocate(total).order(ByteOrder.LITTLE_ENDIAN)
        buf.putShort(0x0001); buf.putShort(headerSize.toShort()); buf.putInt(total)
        buf.putInt(strings.size); buf.putInt(0)
        buf.putInt(if (utf8) 0x100 else 0)
        buf.putInt(stringsStart); buf.putInt(0)
        offsets.forEach { buf.putInt(it) }
        encoded.forEach { buf.put(it) }
        return buf.array()
    }

    @Test
    fun arscStringReplace() {
        val arsc = buildArsc(
            globalStrings = listOf("Hello", "你好世界", "Hello"),
            keyStrings = listOf("app_name", "title"),
        )
        val pools = ResourceEditor.listPools(arsc)
        assertEquals(3, pools.size)
        assertTrue(ResourceEditor.allStrings(arsc).contains("你好世界"))

        val result = ResourceEditor.replaceStrings(
            arsc,
            mapOf("Hello" to "您好呀，這是更長的替換文字", "title" to "標題", "不存在" to "x"),
        )
        assertEquals(3, result.replacedCount) // Hello x2 + title x1
        assertEquals(listOf("不存在"), result.notFound)
        val after = ResourceEditor.allStrings(result.bytes)
        assertTrue(after.contains("您好呀，這是更長的替換文字"))
        assertTrue(after.contains("標題"))
        assertFalse(after.contains("Hello"))
        // 池結構仍可解析、package 偏移修正後 key 池還找得到
        assertEquals(3, ResourceEditor.listPools(result.bytes).size)
        // 單串版找不到丟例外
        try {
            ResourceEditor.replaceString(arsc, "沒有這個", "x")
            fail("應該丟例外")
        } catch (e: ResourceEditor.ResourceException) {
            // expected
        }
    }

    // ------------------------------------------------------------ 十六進位

    @Test
    fun hexEditorBasics() {
        val doc = HexDocument.fromBytes(
            byteArrayOf(0xDE.toByte(), 0xAD.toByte(), 0xBE.toByte(), 0xEF.toByte(), 0x00, 0x41),
        )
        assertEquals(0xDE, doc.byteAt(0))
        val row = doc.row(0)
        assertTrue(row.hex.startsWith("DE AD BE EF"))
        assertTrue(row.ascii.endsWith("A"))
        // 萬用搜尋
        assertEquals(listOf(0), doc.searchHex("DE ?? BE EF"))
        assertEquals(listOf(5), doc.searchText("A"))
        // 改 nibble
        doc.setNibble(4, high = true, nibble = 0x4)
        doc.setNibble(4, high = false, nibble = 0x2)
        assertEquals(0x42, doc.byteAt(4))
        // 同長度取代
        assertEquals(1, doc.replaceHex("DE AD", "CA FE"))
        assertEquals(0xCA, doc.byteAt(0))
        // 插入/刪除/undo
        doc.insert(0, byteArrayOf(0x01))
        assertEquals(7, doc.size)
        assertTrue(doc.undo())
        assertEquals(6, doc.size)
        doc.delete(0, 2)
        assertEquals(0xBE, doc.byteAt(0))
        assertTrue(doc.isModified)
        // 存檔往返
        val dir = tempDir()
        val file = File(dir, "a.bin")
        doc.saveTo(file)
        assertFalse(doc.isModified)
        assertArrayEquals(doc.toByteArray(), file.readBytes())
    }

    // ------------------------------------------------------------ 媒體資訊

    @Test
    fun mediaInfoHeaders() {
        // PNG 100x50
        val png = ByteArray(33)
        byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A).copyInto(png)
        ByteBuffer.wrap(png).order(ByteOrder.BIG_ENDIAN).putInt(16, 100).putInt(20, 50)
        png[24] = 8; png[25] = 6
        val pngInfo = MediaInfo.inspect(png)
        assertEquals(MediaInfo.Kind.IMAGE, pngInfo.kind)
        assertEquals(100, pngInfo.width)
        assertEquals(50, pngInfo.height)

        // WAV 8000Hz mono 16bit, data 16000 bytes = 1 秒
        val wav = ByteBuffer.allocate(44 + 16000).order(ByteOrder.LITTLE_ENDIAN)
        wav.put("RIFF".toByteArray()); wav.putInt(36 + 16000)
        wav.put("WAVE".toByteArray()); wav.put("fmt ".toByteArray()); wav.putInt(16)
        wav.putShort(1); wav.putShort(1); wav.putInt(8000); wav.putInt(16000)
        wav.putShort(2); wav.putShort(16)
        wav.put("data".toByteArray()); wav.putInt(16000)
        val wavInfo = MediaInfo.inspect(wav.array())
        assertEquals(MediaInfo.Kind.AUDIO, wavInfo.kind)
        assertEquals(8000, wavInfo.sampleRateHz)
        assertEquals(1000L, wavInfo.durationMs)

        // MP3 ID3v2 TIT2 + frame header (MPEG1 L3 128kbps 44100)
        val title = "測試歌".toByteArray(Charsets.UTF_8)
        val framePayload = byteArrayOf(3) + title
        val tagBody = java.io.ByteArrayOutputStream().apply {
            write("TIT2".toByteArray()); write(
                ByteBuffer.allocate(4).order(ByteOrder.BIG_ENDIAN)
                    .putInt(framePayload.size).array(),
            ); write(byteArrayOf(0, 0)); write(framePayload)
        }.toByteArray()
        val mp3 = java.io.ByteArrayOutputStream().apply {
            write("ID3".toByteArray()); write(byteArrayOf(3, 0, 0))
            write(byteArrayOf(0, 0, 0, tagBody.size.toByte()))
            write(tagBody)
            // frame sync + MPEG1 Layer3 128kbps(1001) 44100(00) stereo
            write(byteArrayOf(0xFF.toByte(), 0xFB.toByte(), 0x90.toByte(), 0x00))
            write(ByteArray(4096))
        }.toByteArray()
        val mp3Info = MediaInfo.inspect(mp3, totalSize = 128_000)
        assertEquals("mp3", mp3Info.format)
        assertEquals("測試歌", mp3Info.title)
        assertEquals(128, mp3Info.bitrateKbps)
        assertEquals(44100, mp3Info.sampleRateHz)

        assertEquals(MediaInfo.Kind.UNKNOWN, MediaInfo.inspect(byteArrayOf(1, 2, 3)).kind)
    }

    // ------------------------------------------------------------ 重打包

    @Test
    fun repackUnsignedWithArscAndAlignment() {
        val dir = tempDir()
        val input = File(dir, "in.apk")
        val arsc = buildArsc(listOf("OldName"), listOf("app_name"))
        ZipOutputStream(input.outputStream()).use { zip ->
            fun entry(name: String, bytes: ByteArray, method: Int = ZipEntry.DEFLATED) {
                val e = ZipEntry(name)
                e.method = method
                if (method == ZipEntry.STORED) {
                    e.size = bytes.size.toLong()
                    e.crc = java.util.zip.CRC32().apply { update(bytes) }.value
                }
                zip.putNextEntry(e); zip.write(bytes); zip.closeEntry()
            }
            entry("AndroidManifest.xml", byteArrayOf(3, 0, 8, 0))
            entry("resources.arsc", arsc, ZipEntry.DEFLATED) // 故意壓縮，重打包應改 STORED
            entry("classes.dex", "dex\n035\u0000".toByteArray())
            entry("lib/arm64-v8a/libfoo.so", ByteArray(100) { 0x7F })
            entry("META-INF/CERT.SF", "old".toByteArray())
            entry("assets/remove.txt", "bye".toByteArray())
        }
        val output = File(dir, "out.apk")
        val result = ApkRepacker.repack(
            input, output,
            ApkRepacker.RepackOptions(
                replaceEntries = mapOf("assets/new.txt" to "hello".toByteArray()),
                removeEntries = setOf("assets/remove.txt"),
                arscReplacements = mapOf("OldName" to "NewName"),
            ),
        )
        assertFalse(result.signed)
        assertEquals(1, result.arscReplacedCount)
        assertEquals(listOf("assets/remove.txt"), result.entriesRemoved)
        ZipFile(output).use { zip ->
            assertNull(zip.getEntry("META-INF/CERT.SF"))
            assertNull(zip.getEntry("assets/remove.txt"))
            assertEquals(
                "hello",
                zip.getInputStream(zip.getEntry("assets/new.txt")).readBytes()
                    .toString(Charsets.UTF_8),
            )
            val arscEntry = zip.getEntry("resources.arsc")
            assertEquals(ZipEntry.STORED, arscEntry.method)
            val newArsc = zip.getInputStream(arscEntry).readBytes()
            assertTrue(ResourceEditor.allStrings(newArsc).contains("NewName"))
            val soEntry = zip.getEntry("lib/arm64-v8a/libfoo.so")
            assertEquals(ZipEntry.STORED, soEntry.method)
        }
        // .so 資料偏移 4096 對齊：掃 local header 驗證
        val bytes = output.readBytes()
        val soNameAt = indexOf(bytes, "lib/arm64-v8a/libfoo.so".toByteArray())
        assertTrue(soNameAt > 0)
        val headerAt = soNameAt - 30
        val extraLen = (bytes[headerAt + 28].toInt() and 0xFF) or
            ((bytes[headerAt + 29].toInt() and 0xFF) shl 8)
        val dataOffset = headerAt + 30 + "lib/arm64-v8a/libfoo.so".length + extraLen
        assertEquals(0, dataOffset % 4096)
    }

    private fun indexOf(haystack: ByteArray, needle: ByteArray): Int {
        outer@ for (i in 0..haystack.size - needle.size) {
            for (j in needle.indices) if (haystack[i + j] != needle[j]) continue@outer
            return i
        }
        return -1
    }

    // ------------------------------------------------------------ 批次 / 書籤

    @Test
    fun batchRenameAndRun() {
        val dir = tempDir()
        val files = (1..3).map { i ->
            File(dir, "photo$i.jpg").apply { writeText("x") }
        }
        val result = BatchProcessor.batchRename(files, "IMG_{index:03}{ext}")
        assertEquals(3, result.succeeded)
        assertTrue(File(dir, "IMG_001.jpg").isFile)
        assertTrue(File(dir, "IMG_003.jpg").isFile)

        var cancelled = false
        val runResult = BatchProcessor.run(listOf(1, 2, 3, 4),
            isCancelled = { cancelled }) { n ->
            if (n == 2) cancelled = true
            n * 10
        }
        assertTrue(runResult.cancelled)
        assertEquals(2, runResult.results.size)
    }

    @Test
    fun bookmarksAndRecents() {
        val dir = tempDir()
        var clock = 1000L
        val storeFile = File(dir, "bookmarks.tsv")
        val store = BookmarkStore(storeFile, maxRecent = 3) { clock }
        val a = File(dir, "a.apk").apply { writeText("a") }
        val b = File(dir, "b.apk").apply { writeText("b") }
        store.addBookmark(a.absolutePath, name = "我的 APK", pinned = true)
        store.addBookmark(b.absolutePath)
        assertEquals("我的 APK", store.bookmarks().first().name) // 釘選優先
        assertTrue(store.isBookmarked(a.absolutePath))

        clock = 2000; store.recordOpened(a.absolutePath)
        clock = 3000; store.recordOpened(b.absolutePath)
        clock = 4000; store.recordOpened(a.absolutePath)
        val recents = store.recents()
        assertEquals(a.absolutePath, recents[0].path) // 最近在前
        assertEquals(2, recents[0].openCount)

        // 持久化往返
        val reloaded = BookmarkStore(storeFile, maxRecent = 3) { clock }
        assertEquals(2, reloaded.bookmarks().size)
        assertEquals(2, reloaded.recents().size)
        assertEquals("我的 APK", reloaded.bookmarks().first().name)

        // prune 不存在的
        b.delete()
        assertEquals(2, reloaded.pruneMissing()) // 書籤 b + 最近 b
    }

    // ------------------------------------------------------------ Root（假執行器）

    @Test
    fun rootAccessWithFakeExecutor() {
        val commands = ArrayList<String>()
        val fake = object : ShellExecutor {
            override fun execute(command: String, asRoot: Boolean, timeoutMs: Long): ShellResult {
                commands += command
                return when {
                    command == "id -u" -> ShellResult(0, "0\n", "")
                    command.startsWith("ls -la") -> ShellResult(
                        0,
                        """
                        total 12
                        drwxr-xr-x 2 root root 4096 2026-01-01 00:00 sub
                        -rw-r--r-- 1 root root 1234 2026-01-01 00:00 file.txt
                        lrwxrwxrwx 1 root root 11 2026-01-01 00:00 link -> /data/target
                        """.trimIndent(), "",
                    )
                    command.startsWith("stat -c %s") -> ShellResult(0, "5\n", "")
                    command.startsWith("base64 '") ->
                        ShellResult(0, java.util.Base64.getEncoder().encodeToString("hello".toByteArray()), "")
                    else -> ShellResult(0, "", "")
                }
            }
        }
        val root = RootAccess(fake)
        assertTrue(root.checkRootGranted())
        val entries = root.list("/data/app")
        assertEquals(3, entries.size)
        assertTrue(entries.first().isDirectory)
        assertEquals("/data/target", entries.first { it.isSymlink }.linkTarget)
        assertEquals("hello", root.readBytes("/data/app/file.txt").toString(Charsets.UTF_8))
        // 引號跳脫
        assertEquals("'a'\\''b'", RootAccess.quote("a'b"))
        root.chmod("/data/app/file.txt", "755")
        assertTrue(commands.any { it == "chmod 755 '/data/app/file.txt'" })
        // 受保護路徑拒刪
        try {
            root.delete("/system")
            fail("應該拒刪")
        } catch (e: RootException) {
            // expected
        }
    }

    // ------------------------------------------------------------ Smali 文件

    @Test
    fun smaliDocumentEdit() {
        val text = """
            .class public Lcom/example/Foo;
            .super Ljava/lang/Object;
            .implements Lcom/example/Bar;

            .field public static final TAG:Ljava/lang/String;

            .method public constructor <init>()V
                .locals 0
                invoke-direct {p0}, Ljava/lang/Object;-><init>()V
                return-void
            .end method

            .method public greet()Ljava/lang/String;
                .locals 1
                const-string v0, "hi"
                return-object v0
            .end method
        """.trimIndent()
        val doc = SmaliDocument.parse(text)
        assertEquals("Lcom/example/Foo;", doc.classDescriptor)
        assertEquals("Ljava/lang/Object;", doc.superDescriptor)
        assertEquals(listOf("Lcom/example/Bar;"), doc.interfaces)
        assertEquals(1, doc.fields().size)
        assertEquals("TAG", doc.fields()[0].name)
        assertEquals(2, doc.methods().size)
        assertTrue(doc.validate().isEmpty())

        doc.replaceMethod(
            "greet()Ljava/lang/String;",
            """
            .method public greet()Ljava/lang/String;
                .locals 1
                const-string v0, "您好"
                return-object v0
            .end method
            """.trimIndent(),
        )
        assertTrue(doc.methodText("greet()Ljava/lang/String;")!!.contains("您好"))

        doc.addMethod(
            """
            .method public extra()V
                .locals 0
                return-void
            .end method
            """.trimIndent(),
        )
        assertEquals(3, doc.methods().size)
        assertTrue(doc.removeMethod("extra()V"))
        assertEquals(2, doc.methods().size)

        // 壞文件檢查
        val broken = SmaliDocument.parse(
            ".class public Lx/A;\n.method public a()V\n    return-void\n",
        )
        assertTrue(broken.validate().isNotEmpty())

        // 無引擎時組譯明確報錯、不假裝
        assertFalse(UnavailableSmaliEngine.isAvailable())
        try {
            UnavailableSmaliEngine.assemble(mapOf("x.smali" to text))
            fail("應該丟例外")
        } catch (e: SmaliException) {
            // expected
        }
    }
}
