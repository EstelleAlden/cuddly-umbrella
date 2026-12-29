package com.estelle.apkexplorer.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder

class CoreTest {

    @Test
    fun descriptorConversion() {
        assertEquals("com.example.Foo", DexParser.descriptorToDotted("Lcom/example/Foo;"))
        assertEquals("java.lang.String[]", DexParser.descriptorToDotted("[Ljava/lang/String;"))
        assertEquals("int", DexParser.descriptorToDotted("I"))
        assertEquals(
            "(java.lang.String, int) -> void",
            DexParser.prettyProto("(Ljava/lang/String;I)V"),
        )
    }

    @Test
    fun parseSyntheticDex() {
        val dex = DexParser.parse("classes.dex", buildDex())
        assertEquals(1, dex.classes.size)
        val cls = dex.classes[0]
        assertEquals("com.example.Foo", cls.dottedName)
        assertEquals("Ljava/lang/Object;", cls.superDescriptor)
        assertEquals("Foo.kt", cls.sourceFile)
        assertEquals(1, cls.fields.size)
        assertEquals("name", cls.fields[0].name)
        assertEquals("Ljava/lang/String;", cls.fields[0].descriptor)
        assertEquals(1, cls.methods.size)
        assertEquals("getName", cls.methods[0].name)
        assertEquals("()Ljava/lang/String;", cls.methods[0].descriptor)
        assertTrue(dex.strings.contains("hello"))
        val smali = DexParser.smaliSkeleton(cls)
        assertTrue(smali.contains(".class public Lcom/example/Foo;"))
        assertTrue(smali.contains(".method public getName()Ljava/lang/String;"))
    }

    @Test
    fun decodeSyntheticAxml() {
        val xml = AxmlDecoder.decode(buildAxml())
        assertTrue(xml.contains("<manifest"))
        assertTrue(xml.contains("android:package=\"com.example.foo\"") ||
            xml.contains("package=\"com.example.foo\""))
        assertTrue(xml.contains("android:versionCode=\"42\"") ||
            xml.contains("versionCode=\"42\""))
        assertTrue(xml.contains("</manifest>"))
    }

    @Test
    fun fileTreeChildren() {
        val apk = LoadedApk(
            java.io.File("x.apk"), "x.apk",
            listOf(
                ApkEntryInfo("AndroidManifest.xml", "AndroidManifest.xml", false, 10, 5, 8, 0, 0),
                ApkEntryInfo("res/layout/main.xml", "main.xml", false, 20, 5, 8, 0, 0),
                ApkEntryInfo("res/drawable/icon.png", "icon.png", false, 30, 5, 8, 0, 0),
                ApkEntryInfo("classes.dex", "classes.dex", false, 40, 5, 8, 0, 0),
            ),
        )
        val root = apk.childrenOf("")
        assertEquals(listOf("res", "AndroidManifest.xml", "classes.dex"), root.map { it.name })
        assertEquals(50L, root[0].size)
        assertEquals(2, root[0].fileCount)
        assertEquals(listOf("drawable", "layout"), apk.childrenOf("res").map { it.name })
        assertEquals(1, apk.dexEntries.size)
    }

    // ---- 合成 DEX ----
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
        // string data
        val stringData = strings.map { s ->
            uleb(s.length) + s.toByteArray(Charsets.UTF_8) + byteArrayOf(0)
        }
        val headerSize = 112
        val stringIdsOff = headerSize
        val typeIdsOff = stringIdsOff + strings.size * 4
        val typeCount = 3 // Foo, Object, String -> string idx 0,1,2
        val protoIdsOff = typeIdsOff + typeCount * 4
        val fieldIdsOff = protoIdsOff + 12
        val methodIdsOff = fieldIdsOff + 8
        val classDefsOff = methodIdsOff + 8
        var dataOff = classDefsOff + 32
        val stringOffsets = mutableListOf<Int>()
        for (d in stringData) { stringOffsets += dataOff; dataOff += d.size }
        val classDataOff = dataOff
        // class_data: 0 static,1 instance,1 direct,0 virtual;
        // field idx0 access public(1); method idx0 access public(1) code 0
        val classData = uleb(0) + uleb(1) + uleb(1) + uleb(0) +
            uleb(0) + uleb(1) + uleb(0) + uleb(1) + uleb(0)
        val total = classDataOff + classData.size
        val buf = ByteBuffer.allocate(total).order(ByteOrder.LITTLE_ENDIAN)
        buf.put("dex\n039\u0000".toByteArray(Charsets.US_ASCII))
        buf.putInt(8, 0) // checksum
        buf.position(32)
        buf.putInt(total); buf.putInt(headerSize); buf.putInt(0x12345678)
        buf.putInt(0); buf.putInt(0); buf.putInt(0) // link, map
        buf.putInt(strings.size); buf.putInt(stringIdsOff)
        buf.putInt(typeCount); buf.putInt(typeIdsOff)
        buf.putInt(1); buf.putInt(protoIdsOff)
        buf.putInt(1); buf.putInt(fieldIdsOff)
        buf.putInt(1); buf.putInt(methodIdsOff)
        buf.putInt(1); buf.putInt(classDefsOff)
        buf.putInt(total - classDefsOff); buf.putInt(classDefsOff) // data size/off (近似)
        for (off in stringOffsets) buf.putInt(off)
        buf.putInt(0); buf.putInt(1); buf.putInt(2) // types
        // proto: shorty "L"(7), return String type(2), params 0
        buf.putInt(7); buf.putInt(2); buf.putInt(0)
        // field: class Foo(0), type String(2), name "name"(5)
        buf.putShort(0); buf.putShort(2); buf.putInt(5)
        // method: class Foo(0), proto 0, name "getName"(6)
        buf.putShort(0); buf.putShort(0); buf.putInt(6)
        // class_def
        buf.putInt(0) // class type
        buf.putInt(0x1) // public
        buf.putInt(1) // super Object
        buf.putInt(0) // interfaces
        buf.putInt(3) // source Foo.kt
        buf.putInt(0) // annotations
        buf.putInt(classDataOff)
        buf.putInt(0) // static values
        for (d in stringData) buf.put(d)
        buf.put(classData)
        return buf.array()
    }

    // ---- 合成 AXML：<manifest package="com.example.foo" versionCode=42/> ----
    private fun buildAxml(): ByteArray {
        val strings = listOf(
            "manifest", "package", "com.example.foo", "versionCode",
            "http://schemas.android.com/apk/res/android", "android",
        )
        // UTF-16 string pool
        val poolData = ByteArrayOutputStream()
        val offsets = mutableListOf<Int>()
        for (s in strings) {
            offsets += poolData.size()
            val bb = ByteBuffer.allocate(2 + s.length * 2 + 2).order(ByteOrder.LITTLE_ENDIAN)
            bb.putShort(s.length.toShort())
            for (c in s) bb.putShort(c.code.toShort())
            bb.putShort(0)
            poolData.write(bb.array())
        }
        val poolHeader = 28
        val stringsStart = poolHeader + strings.size * 4
        var poolSize = stringsStart + poolData.size()
        if (poolSize % 4 != 0) poolSize += 4 - poolSize % 4
        val pool = ByteBuffer.allocate(poolSize).order(ByteOrder.LITTLE_ENDIAN)
        pool.putShort(0x0001); pool.putShort(poolHeader.toShort()); pool.putInt(poolSize)
        pool.putInt(strings.size); pool.putInt(0); pool.putInt(0)
        pool.putInt(stringsStart); pool.putInt(0)
        for (o in offsets) pool.putInt(o)
        pool.put(poolData.toByteArray())

        fun chunk(type: Int, size: Int): ByteBuffer {
            val b = ByteBuffer.allocate(size).order(ByteOrder.LITTLE_ENDIAN)
            b.putShort(type.toShort()); b.putShort(16); b.putInt(size)
            b.putInt(0); b.putInt(-1) // line, comment
            return b
        }
        // start namespace: prefix=5 uri=4
        val startNs = chunk(0x0100, 24); startNs.putInt(5); startNs.putInt(4)
        // start element manifest, attrs: package(raw=2), versionCode(int 42, ns=4)
        val startElSize = 36 + 2 * 20
        val startEl = ByteBuffer.allocate(startElSize).order(ByteOrder.LITTLE_ENDIAN)
        startEl.putShort(0x0102); startEl.putShort(16); startEl.putInt(startElSize)
        startEl.putInt(0); startEl.putInt(-1)
        startEl.putInt(-1); startEl.putInt(0) // ns, name=manifest
        startEl.putShort(20); startEl.putShort(20); startEl.putShort(2)
        startEl.putShort(0); startEl.putShort(0); startEl.putShort(0)
        // attr package
        startEl.putInt(-1); startEl.putInt(1); startEl.putInt(2)
        startEl.putShort(8); startEl.put(0); startEl.put(0x03); startEl.putInt(2)
        // attr android:versionCode = 42
        startEl.putInt(4); startEl.putInt(3); startEl.putInt(-1)
        startEl.putShort(8); startEl.put(0); startEl.put(0x10); startEl.putInt(42)
        val endEl = chunk(0x0103, 24); endEl.putInt(-1); endEl.putInt(0)
        val endNs = chunk(0x0101, 24); endNs.putInt(5); endNs.putInt(4)

        val body = pool.array() + startNs.array() + startEl.array() +
            endEl.array() + endNs.array()
        val total = 8 + body.size
        val out = ByteBuffer.allocate(total).order(ByteOrder.LITTLE_ENDIAN)
        out.putShort(0x0003); out.putShort(8); out.putInt(total)
        out.put(body)
        return out.array()
    }
}
