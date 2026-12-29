package com.estelle.apkexplorer.core

import org.junit.Assert.*
import org.junit.Test
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder

class SoTextTest {

    /** 合成 ELF64 LE AArch64 .so：.rodata 字串、.dynsym/.dynstr、.dynamic NEEDED/SONAME、.shstrtab */
    private fun buildElf(): ByteArray {
        val shstr = "\u0000.text\u0000.rodata\u0000.dynsym\u0000.dynstr\u0000.dynamic\u0000.shstrtab\u0000"
            .toByteArray(Charsets.US_ASCII)
        fun nameOff(s: String) = shstr.decodeToString().indexOf(s)
        val dynstr = "\u0000libfoo.so\u0000libbar.so\u0000Java_com_example_Native_hello\u0000helper\u0000"
            .toByteArray(Charsets.US_ASCII)
        fun dynOff(s: String) = dynstr.decodeToString().indexOf(s)
        val rodata = "hello-secret-token\u0000".toByteArray(Charsets.US_ASCII) +
            "W\u0000i\u0000d\u0000e\u0000\u0000\u0000".toByteArray(Charsets.US_ASCII)
        // dynsym: null + hello(GLOBAL FUNC, defined) + helper(WEAK FUNC, undef)
        val dynsym = ByteBuffer.allocate(24 * 3).order(ByteOrder.LITTLE_ENDIAN)
        dynsym.position(24)
        dynsym.putInt(dynOff("Java_com_example_Native_hello")); dynsym.put(0x12); dynsym.put(0)
        dynsym.putShort(1); dynsym.putLong(0x1000); dynsym.putLong(64)
        dynsym.putInt(dynOff("helper")); dynsym.put(0x22); dynsym.put(0)
        dynsym.putShort(0); dynsym.putLong(0); dynsym.putLong(0)
        // dynamic: NEEDED libbar, SONAME libfoo, NULL
        val dynamic = ByteBuffer.allocate(16 * 3).order(ByteOrder.LITTLE_ENDIAN)
        dynamic.putLong(1); dynamic.putLong(dynOff("libbar.so").toLong())
        dynamic.putLong(14); dynamic.putLong(dynOff("libfoo.so").toLong())
        dynamic.putLong(0); dynamic.putLong(0)

        val ehsize = 64; val textOff = ehsize; val text = byteArrayOf(0xC0.toByte(), 0x03, 0x5F, 0xD6.toByte())
        val roOff = textOff + text.size
        val dynsymOff = roOff + rodata.size
        val dynstrOff = dynsymOff + dynsym.array().size
        val dynamicOff = dynstrOff + dynstr.size
        val shstrOff = dynamicOff + dynamic.array().size
        val shoff = shstrOff + shstr.size
        val shnum = 7; val shstrndx = 6
        val buf = ByteBuffer.allocate(shoff + 64 * shnum).order(ByteOrder.LITTLE_ENDIAN)
        // e_ident
        buf.put(0x7F); buf.put('E'.code.toByte()); buf.put('L'.code.toByte()); buf.put('F'.code.toByte())
        buf.put(2); buf.put(1); buf.put(1); buf.put(0)
        buf.position(16)
        buf.putShort(3); buf.putShort(0xB7); buf.putInt(1)      // DYN, AArch64, version
        buf.putLong(0x1000); buf.putLong(0); buf.putLong(shoff.toLong())
        buf.putInt(0); buf.putShort(64); buf.putShort(0); buf.putShort(0)
        buf.putShort(64); buf.putShort(shnum.toShort()); buf.putShort(shstrndx.toShort())
        buf.position(textOff); buf.put(text)
        buf.position(roOff); buf.put(rodata)
        buf.position(dynsymOff); buf.put(dynsym.array())
        buf.position(dynstrOff); buf.put(dynstr)
        buf.position(dynamicOff); buf.put(dynamic.array())
        buf.position(shstrOff); buf.put(shstr)
        fun sh(i: Int, name: String, type: Long, flags: Long, addr: Long, off: Int,
               size: Int, link: Int, info: Int, entsize: Long) {
            buf.position(shoff + 64 * i)
            buf.putInt(if (name.isEmpty()) 0 else nameOff(name)); buf.putInt(type.toInt())
            buf.putLong(flags); buf.putLong(addr); buf.putLong(off.toLong())
            buf.putLong(size.toLong()); buf.putInt(link); buf.putInt(info)
            buf.putLong(8); buf.putLong(entsize)
        }
        sh(0, "", 0, 0, 0, 0, 0, 0, 0, 0)
        sh(1, ".text", 1, 0x6, 0x1000, textOff, text.size, 0, 0, 0)
        sh(2, ".rodata", 1, 0x2, 0x2000, roOff, rodata.size, 0, 0, 0)
        sh(3, ".dynsym", 11, 0x2, 0x3000, dynsymOff, dynsym.array().size, 4, 1, 24)
        sh(4, ".dynstr", 3, 0x2, 0x4000, dynstrOff, dynstr.size, 0, 0, 0)
        sh(5, ".dynamic", 6, 0x3, 0x5000, dynamicOff, dynamic.array().size, 4, 0, 16)
        sh(6, ".shstrtab", 3, 0, 0, shstrOff, shstr.size, 0, 0, 0)
        return buf.array()
    }

    @Test fun parseElf() {
        val info = ElfParser.parse(buildElf())
        assertTrue(info.is64Bit); assertTrue(info.littleEndian)
        assertEquals("AArch64", info.machineName); assertEquals("DYN", info.typeName)
        assertEquals(listOf("", ".text", ".rodata", ".dynsym", ".dynstr", ".dynamic", ".shstrtab"),
            info.sections.map { it.name })
        assertTrue(info.sections[1].isExecutable)
        val hello = info.symbols.first { it.name.contains("hello") }
        assertEquals("GLOBAL", hello.bindName); assertEquals("FUNC", hello.typeName)
        assertTrue(hello.isDefined); assertEquals(0x1000L, hello.value)
        assertEquals("WEAK", info.symbols.first { it.name == "helper" }.bindName)
        assertEquals(listOf("libbar.so"), info.neededLibraries)
        assertEquals("libfoo.so", info.soname)
    }

    @Test fun soEditStringsAndHex() {
        val ed = SoEditor(buildElf())
        assertTrue(ed.strings().any { it.value == "hello-secret-token" })
        assertTrue(ed.strings().any { it.value == "Wide" && it.encoding == "utf16le" })
        assertEquals(1, ed.replaceString("hello-secret-token", "bye"))
        assertFalse(ed.strings().any { it.value.contains("secret") })
        assertEquals(1, ed.replaceString("Wide", "Tall", utf16 = true))
        assertTrue(ed.strings().any { it.value == "Tall" })
        try { ed.replaceString("bye", "much-longer-string"); fail("應拒絕變長") }
        catch (e: IllegalArgumentException) { assertTrue(e.message!!.contains("較長")) }
        val off = ed.findHex("c0035fd6").single()
        val before = ed.patchHex(off, "00 00 80 d2")
        assertEquals(0xC0.toByte(), before[0])
        assertTrue(ed.hexDump(off, 16).contains("00 00 80 d2"))
        val tmp = File.createTempFile("libfoo", ".so")
        ed.exportTo(tmp)
        assertEquals(ed.size.toLong(), tmp.length())
        assertTrue(ElfParser.isElf(tmp.readBytes()))
        tmp.delete()
    }

    @Test fun textEncodingAndLines() {
        val utf16 = byteArrayOf(0xFF.toByte(), 0xFE.toByte()) +
            "第一行\r\nsecond line\r\n".toByteArray(Charsets.UTF_16LE)
        val doc = TextDocument.fromBytes(utf16)
        assertEquals("UTF-16LE", doc.charset.name()); assertTrue(doc.hasBom)
        assertEquals(LineEnding.CRLF, doc.lineEnding)
        assertEquals(2, doc.lineCount); assertEquals("第一行", doc.line(0))
        assertArrayEquals(utf16, doc.toBytes())

        val big5 = "繁體中文測試文件內容，這是為了編碼偵測而寫的長句子。".toByteArray(charset("Big5"))
        assertEquals("Big5", EncodingDetector.detect(big5).charset.name())
        assertEquals("UTF-8", EncodingDetector.detect("héllo 世界".toByteArray()).charset.name())
    }

    @Test fun textSearchReplaceUndo() {
        val doc = TextDocument.fromText("foo bar foo\nFoo baz\nlast foo")
        assertEquals(3, doc.findAll("foo").size)
        assertEquals(4, doc.findAll("foo", ignoreCase = true).size)
        val m = doc.findAll("baz").single()
        assertEquals(1, m.line); assertEquals(4, m.column)
        assertEquals(3, doc.replaceAll("foo", "qux"))
        assertEquals("qux bar qux", doc.line(0))
        assertTrue(doc.undo()); assertEquals("foo bar foo", doc.line(0))
        assertTrue(doc.redo()); assertEquals("qux bar qux", doc.line(0))
        assertEquals(4, doc.replaceAll("qux|baz", "X", regex = true))
        doc.insertLines(1, listOf("inserted"))
        assertEquals(4, doc.lineCount); assertEquals("inserted", doc.line(1))
        val cursor = doc.insertText(0, doc.line(0).length, "\nnew")
        assertEquals(1 to 3, cursor); assertEquals("new", doc.line(1))
        doc.deleteLines(0, 1); assertEquals("new", doc.line(0))
        assertEquals(listOf(1, 2, 3, 4), doc.lineNumbers())
    }
}
