package com.estelle.apkexplorer.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.file.Files

/**
 * jadx 整合 + 直接自動保存測試。本機無 jadx 快取：
 * 驗證反射隔離（不可用時乾淨退回 fallback）、Smali 骨架引擎、
 * 增量快取、專案自動保存/增量跳過、狀態防抖與備份回復。
 */
class DecompilerTest {

    private fun tempDir(): File = Files.createTempDirectory("apkexp-test").toFile()

    private fun writeDex(dir: File): File =
        File(dir, "classes.dex").apply { writeBytes(buildDex()) }

    @Test
    fun jadxReflectionIsolation() {
        // 本機 classpath 無 jadx：isAvailable 必須乾淨回 false 不丟例外，
        // 工廠退回 fallback，openSession 給明確錯誤而非 NoClassDefFoundError。
        if (!JadxEngine.isAvailable()) {
            assertEquals(SmaliSkeletonEngine.NAME, DecompilerFactory.bestAvailable().name)
            try {
                JadxEngine.openSession(listOf(File("x.dex")), DecompileOptions())
                fail("jadx 不可用時應丟 DecompileException")
            } catch (e: DecompileException) {
                assertTrue(e.message!!.contains("jadx-core"))
            }
        } else {
            assertEquals(JadxEngine.NAME, DecompilerFactory.bestAvailable().name)
        }
    }

    @Test
    fun smaliEngineDecompilesClass() {
        val dir = tempDir()
        val dex = writeDex(dir)
        SmaliSkeletonEngine.openSession(listOf(dex), DecompileOptions()).use { session ->
            assertEquals(listOf("Lcom/example/Foo;"), session.classDescriptors())
            // descriptor 與點分名都接受
            val byDescriptor = session.decompileClass("Lcom/example/Foo;")
            val byName = session.decompileClass("com.example.Foo")
            assertEquals(byDescriptor.source, byName.source)
            assertTrue(byName.source.contains(".class public Lcom/example/Foo;"))
            assertFalse(byName.isJavaSource)
            assertTrue(byName.warnings.isNotEmpty())
            try {
                session.decompileClass("com.example.Missing")
                fail("找不到類別應丟 DecompileException")
            } catch (_: DecompileException) {
            }
        }
    }

    @Test
    fun cacheRoundTripAndEviction() {
        val cache = DecompileCache(File(tempDir(), "cache"), maxEntries = 2)
        val options = DecompileOptions()
        fun result(name: String) = DecompiledClass(
            descriptor = "Lcom/example/$name;",
            dottedName = "com.example.$name",
            source = "class $name {} // 中文註解\n",
            engineName = JadxEngine.NAME,
            warnings = listOf("警告一", "警告二"),
        )
        val keyA = cache.key("fp1", "Lcom/example/A;", options, JadxEngine.NAME)
        // 指紋/選項不同 -> 不同鍵
        assertTrue(keyA != cache.key("fp2", "Lcom/example/A;", options, JadxEngine.NAME))
        assertTrue(
            keyA != cache.key(
                "fp1", "Lcom/example/A;",
                options.copy(deobfuscation = true), JadxEngine.NAME,
            ),
        )
        cache.put(keyA, result("A"))
        val hit = cache.get(keyA)!!
        assertTrue(hit.fromCache)
        assertEquals(result("A").source, hit.source)
        assertEquals(listOf("警告一", "警告二"), hit.warnings)
        assertTrue(hit.isJavaSource)

        // 超過上限淘汰最舊
        Thread.sleep(5)
        cache.put(cache.key("fp1", "Lcom/example/B;", options, JadxEngine.NAME), result("B"))
        Thread.sleep(5)
        cache.put(cache.key("fp1", "Lcom/example/C;", options, JadxEngine.NAME), result("C"))
        assertEquals(2, cache.entryCount())
        assertEquals(null, cache.get(keyA))
    }

    @Test
    fun autoSaveAndIncrementalSkip() {
        val dir = tempDir()
        val dex = writeDex(dir)
        val projectDir = File(dir, "project")
        val cache = DecompileCache(File(dir, "cache"))

        val session = SmaliSkeletonEngine.openSession(listOf(dex), DecompileOptions())
        val saver = ProjectAutoSaver(projectDir)
        val service = DecompileService(
            session, listOf(dex), DecompileOptions(), cache, saver,
        )
        val report = service.decompileAll()
        assertEquals(1, report.total)
        assertEquals(1, report.decompiled)
        assertEquals(1, report.saved)
        assertTrue(report.failed.isEmpty())

        // 直接自動保存：原始碼依套件路徑落檔 + manifest 索引
        val saved = File(projectDir, "src/com/example/Foo.java")
        assertTrue(saved.isFile)
        assertTrue(saved.readText().contains("Lcom/example/Foo;"))
        assertTrue(File(projectDir, "manifest.tsv").isFile)
        assertEquals(1, saver.savedCount())

        // 第二次（新 saver 讀 manifest）：指紋未變 -> 增量跳過，不重反編譯
        val saver2 = ProjectAutoSaver(projectDir)
        val service2 = DecompileService(
            SmaliSkeletonEngine.openSession(listOf(dex), DecompileOptions()),
            listOf(dex), DecompileOptions(), cache, saver2,
        )
        val report2 = service2.decompileAll()
        assertEquals(0, report2.decompiled)
        assertEquals(1, report2.skippedUpToDate)
        val again = service2.decompileClass("com.example.Foo")
        assertTrue(again.fromCache)
        assertEquals(saved.readText(), again.source)

        // 輸入變動（dex 內容改了）-> 指紋失效，重新反編譯
        dex.appendBytes(byteArrayOf(0))
        val service3 = DecompileService(
            SmaliSkeletonEngine.openSession(listOf(dex), DecompileOptions()),
            listOf(dex), DecompileOptions(), cache, ProjectAutoSaver(projectDir),
        )
        val report3 = service3.decompileAll()
        assertEquals(1, report3.decompiled)
        assertEquals(0, report3.skippedUpToDate)
    }

    @Test
    fun projectStateDebounceAndBackup() {
        val dir = tempDir()
        var now = 1_000_000L
        val saver = ProjectAutoSaver(File(dir, "project")) { now }

        saver.markStateDirty(mapOf("apk" to "/tmp/a.apk", "opened" to "com.example.Foo"))
        assertTrue(saver.flushStateIfDue(force = true))
        assertEquals("com.example.Foo", saver.loadState()["opened"])

        // 防抖：間隔內不寫，過期才寫
        saver.markStateDirty(mapOf("apk" to "/tmp/b.apk"))
        now += 500
        assertFalse(saver.flushStateIfDue(minIntervalMillis = 2000))
        assertEquals("/tmp/a.apk", saver.loadState()["apk"])
        now += 2000
        assertTrue(saver.flushStateIfDue(minIntervalMillis = 2000))
        assertEquals("/tmp/b.apk", saver.loadState()["apk"])

        // 主檔損壞 -> 退回 .bak（上一份狀態）
        File(dir, "project/project.state").writeText("壞掉\t\t\t")
        // 損壞內容仍可解析成 map 時不算失敗；改成目錄讓讀取真的失敗
        val stateFile = File(dir, "project/project.state")
        stateFile.delete()
        stateFile.mkdirs()
        assertEquals("/tmp/a.apk", saver.loadState()["apk"])
    }

    @Test
    fun relativePathForInnerClass() {
        val saver = ProjectAutoSaver(File(tempDir(), "project"))
        assertEquals(
            "src/com/example/Foo\$Inner.java",
            saver.relativePathFor("com.example.Foo\$Inner"),
        )
        assertEquals("src/Top.java", saver.relativePathFor("Top"))
    }

    // ---- 合成 DEX（同 CoreTest 佈局：com.example.Foo 一個類別） ----

    private fun uleb(v: Int): ByteArray {
        val out = ByteArrayOutputStream()
        var x = v
        do {
            var b = x and 0x7F
            x = x ushr 7
            if (x != 0) b = b or 0x80
            out.write(b)
        } while (x != 0)
        return out.toByteArray()
    }

    private fun buildDex(): ByteArray {
        val strings = listOf(
            "Lcom/example/Foo;", "Ljava/lang/Object;", "Ljava/lang/String;",
            "Foo.kt", "hello", "name", "getName", "L",
        )
        val stringData = strings.map { s ->
            uleb(s.length) + s.toByteArray(Charsets.UTF_8) + byteArrayOf(0)
        }
        val headerSize = 112
        val stringIdsOff = headerSize
        val typeIdsOff = stringIdsOff + strings.size * 4
        val typeCount = 3
        val protoIdsOff = typeIdsOff + typeCount * 4
        val fieldIdsOff = protoIdsOff + 12
        val methodIdsOff = fieldIdsOff + 8
        val classDefsOff = methodIdsOff + 8
        var dataOff = classDefsOff + 32
        val stringOffsets = mutableListOf<Int>()
        for (d in stringData) { stringOffsets += dataOff; dataOff += d.size }
        val classDataOff = dataOff
        val classData = uleb(0) + uleb(1) + uleb(1) + uleb(0) +
            uleb(0) + uleb(1) + uleb(0) + uleb(1) + uleb(0)
        val total = classDataOff + classData.size
        val buf = ByteBuffer.allocate(total).order(ByteOrder.LITTLE_ENDIAN)
        buf.put("dex\n039\u0000".toByteArray(Charsets.US_ASCII))
        buf.putInt(8, 0)
        buf.position(32)
        buf.putInt(total); buf.putInt(headerSize); buf.putInt(0x12345678)
        buf.putInt(0); buf.putInt(0); buf.putInt(0)
        buf.putInt(strings.size); buf.putInt(stringIdsOff)
        buf.putInt(typeCount); buf.putInt(typeIdsOff)
        buf.putInt(1); buf.putInt(protoIdsOff)
        buf.putInt(1); buf.putInt(fieldIdsOff)
        buf.putInt(1); buf.putInt(methodIdsOff)
        buf.putInt(1); buf.putInt(classDefsOff)
        buf.putInt(total - classDefsOff); buf.putInt(classDefsOff)
        for (off in stringOffsets) buf.putInt(off)
        buf.putInt(0); buf.putInt(1); buf.putInt(2)
        buf.putInt(7); buf.putInt(2); buf.putInt(0)
        buf.putShort(0); buf.putShort(2); buf.putInt(5)
        buf.putShort(0); buf.putShort(0); buf.putInt(6)
        buf.putInt(0)
        buf.putInt(0x1)
        buf.putInt(1)
        buf.putInt(0)
        buf.putInt(3)
        buf.putInt(0)
        buf.putInt(classDataOff)
        buf.putInt(0)
        for (d in stringData) buf.put(d)
        buf.put(classData)
        return buf.array()
    }
}
