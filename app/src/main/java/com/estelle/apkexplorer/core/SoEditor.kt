package com.estelle.apkexplorer.core

import java.io.File

/** ELF (.so) 解析與編輯核心。純 JVM、無 UI 依賴；所有偏移皆做邊界檢查。 */

data class ElfSection(
    val index: Int, val name: String, val type: Long, val flags: Long,
    val address: Long, val offset: Long, val size: Long,
    val link: Int, val info: Int, val alignment: Long, val entrySize: Long,
) { val isExecutable get() = flags and 0x4L != 0L; val isWritable get() = flags and 0x1L != 0L }

data class ElfProgramHeader(
    val index: Int, val type: Long, val flags: Int,
    val offset: Long, val virtualAddress: Long, val physicalAddress: Long,
    val fileSize: Long, val memorySize: Long, val alignment: Long,
)

data class ElfSymbol(
    val name: String, val value: Long, val size: Long,
    val bind: Int, val type: Int, val visibility: Int,
    val sectionIndex: Int, val table: String,
) {
    val bindName get() = when (bind) { 0 -> "LOCAL"; 1 -> "GLOBAL"; 2 -> "WEAK"; else -> "BIND$bind" }
    val typeName get() = when (type) {
        0 -> "NOTYPE"; 1 -> "OBJECT"; 2 -> "FUNC"; 3 -> "SECTION"; 4 -> "FILE"
        5 -> "COMMON"; 6 -> "TLS"; 10 -> "GNU_IFUNC"; else -> "TYPE$type"
    }
    val isDefined get() = sectionIndex != 0
}

data class ElfString(val offset: Int, val value: String, val encoding: String)

data class ElfInfo(
    val is64Bit: Boolean, val littleEndian: Boolean, val osAbi: Int,
    val type: Int, val machine: Int, val version: Long, val entryPoint: Long,
    val programHeaders: List<ElfProgramHeader>, val sections: List<ElfSection>,
    val symbols: List<ElfSymbol>, val neededLibraries: List<String>,
    val soname: String?,
) {
    val machineName get() = when (machine) {
        0x28 -> "ARM"; 0xB7 -> "AArch64"; 0x03 -> "x86"; 0x3E -> "x86-64"
        0x08 -> "MIPS"; 0xF3 -> "RISC-V"; else -> "machine-$machine"
    }
    val typeName get() = when (type) {
        1 -> "REL"; 2 -> "EXEC"; 3 -> "DYN"; 4 -> "CORE"; else -> "type-$type"
    }
}

object ElfParser {
    private const val SHT_SYMTAB = 2L
    private const val SHT_STRTAB = 3L
    private const val SHT_DYNAMIC = 6L
    private const val SHT_DYNSYM = 11L
    private const val DT_NULL = 0L
    private const val DT_NEEDED = 1L
    private const val DT_STRTAB = 5L
    private const val DT_SONAME = 14L

    fun isElf(bytes: ByteArray): Boolean =
        bytes.size >= 16 && bytes[0] == 0x7F.toByte() &&
            bytes[1] == 'E'.code.toByte() && bytes[2] == 'L'.code.toByte() &&
            bytes[3] == 'F'.code.toByte()

    fun parse(bytes: ByteArray): ElfInfo {
        require(isElf(bytes)) { "不是 ELF 檔案（magic 不符）" }
        val is64 = when (bytes[4].toInt()) { 1 -> false; 2 -> true
            else -> throw IllegalArgumentException("未知 ELF class: ${bytes[4]}") }
        val le = when (bytes[5].toInt()) { 1 -> true; 2 -> false
            else -> throw IllegalArgumentException("未知 ELF data encoding: ${bytes[5]}") }
        val r = Reader(bytes, le)
        val osAbi = bytes[7].toInt() and 0xFF
        val type = r.u16(16); val machine = r.u16(18); val version = r.u32(20)
        val entry: Long; val phoff: Long; val shoff: Long
        val ehsize: Int; val phentsize: Int; val phnumRaw: Int
        val shentsize: Int; val shnumRaw: Int; val shstrndxRaw: Int
        if (is64) {
            entry = r.u64(24); phoff = r.u64(32); shoff = r.u64(40)
            ehsize = r.u16(52); phentsize = r.u16(54); phnumRaw = r.u16(56)
            shentsize = r.u16(58); shnumRaw = r.u16(60); shstrndxRaw = r.u16(62)
        } else {
            entry = r.u32(24); phoff = r.u32(28); shoff = r.u32(32)
            ehsize = r.u16(40); phentsize = r.u16(42); phnumRaw = r.u16(44)
            shentsize = r.u16(46); shnumRaw = r.u16(48); shstrndxRaw = r.u16(50)
        }
        require(ehsize == 0 || ehsize <= bytes.size) { "ELF header 大小異常" }

        // section headers（先讀原始欄位，名稱稍後用 shstrtab 補）
        data class RawSh(val nameOff: Long, val type: Long, val flags: Long, val addr: Long,
            val off: Long, val size: Long, val link: Int, val info: Int,
            val align: Long, val entsize: Long)
        fun readSh(i: Int): RawSh {
            val base = shoff + i.toLong() * shentsize
            return if (is64) RawSh(r.u32(base), r.u32(base + 4), r.u64(base + 8), r.u64(base + 16),
                r.u64(base + 24), r.u64(base + 32), r.u32(base + 40).toInt(), r.u32(base + 44).toInt(),
                r.u64(base + 48), r.u64(base + 56))
            else RawSh(r.u32(base), r.u32(base + 4), r.u32(base + 8), r.u32(base + 12),
                r.u32(base + 16), r.u32(base + 20), r.u32(base + 24).toInt(), r.u32(base + 28).toInt(),
                r.u32(base + 32), r.u32(base + 36))
        }
        var shnum = shnumRaw; var shstrndx = shstrndxRaw
        val rawSections = mutableListOf<RawSh>()
        if (shoff > 0 && shentsize > 0) {
            if (shnum == 0 || shstrndx == 0xFFFF) { // 擴充編號存在 section 0
                val s0 = readSh(0)
                if (shnum == 0) shnum = s0.size.toInt()
                if (shstrndx == 0xFFFF) shstrndx = s0.link
            }
            require(shnum in 0..100_000) { "section 數量異常: $shnum" }
            for (i in 0 until shnum) rawSections += readSh(i)
        }
        fun strAt(tabOff: Long, tabSize: Long, nameOff: Long): String {
            if (nameOff < 0 || nameOff >= tabSize) return ""
            val start = tabOff + nameOff
            if (start < 0 || start >= bytes.size) return ""
            var end = start.toInt()
            val limit = minOf(bytes.size.toLong(), tabOff + tabSize).toInt()
            while (end < limit && bytes[end] != 0.toByte()) end++
            return String(bytes, start.toInt(), end - start.toInt(), Charsets.UTF_8)
        }
        val shstr = rawSections.getOrNull(shstrndx)
        val sections = rawSections.mapIndexed { i, s ->
            ElfSection(i, if (shstr != null) strAt(shstr.off, shstr.size, s.nameOff) else "",
                s.type, s.flags, s.addr, s.off, s.size, s.link, s.info, s.align, s.entsize)
        }

        val phdrs = mutableListOf<ElfProgramHeader>()
        if (phoff > 0 && phentsize > 0) {
            require(phnumRaw in 0..10_000) { "program header 數量異常" }
            for (i in 0 until phnumRaw) {
                val b = phoff + i.toLong() * phentsize
                phdrs += if (is64) ElfProgramHeader(i, r.u32(b), r.u32(b + 4).toInt(),
                    r.u64(b + 8), r.u64(b + 16), r.u64(b + 24), r.u64(b + 32), r.u64(b + 40), r.u64(b + 48))
                else ElfProgramHeader(i, r.u32(b), r.u32(b + 24).toInt(),
                    r.u32(b + 4), r.u32(b + 8), r.u32(b + 12), r.u32(b + 16), r.u32(b + 20), r.u32(b + 28))
            }
        }

        val symbols = mutableListOf<ElfSymbol>()
        for (sec in sections) {
            if (sec.type != SHT_SYMTAB && sec.type != SHT_DYNSYM) continue
            val strSec = sections.getOrNull(sec.link) ?: continue
            if (strSec.type != SHT_STRTAB) continue
            val entsize = if (sec.entrySize > 0) sec.entrySize else if (is64) 24 else 16
            val count = if (entsize > 0) (sec.size / entsize).toInt() else 0
            require(count in 0..2_000_000) { "symbol 數量異常" }
            for (i in 0 until count) {
                val b = sec.offset + i.toLong() * entsize
                val nameOff: Long; val info: Int; val other: Int; val shndx: Int
                val value: Long; val size: Long
                if (is64) {
                    nameOff = r.u32(b); info = r.u8(b + 4); other = r.u8(b + 5)
                    shndx = r.u16(b + 6); value = r.u64(b + 8); size = r.u64(b + 16)
                } else {
                    nameOff = r.u32(b); value = r.u32(b + 4); size = r.u32(b + 8)
                    info = r.u8(b + 12); other = r.u8(b + 13); shndx = r.u16(b + 14)
                }
                val name = strAt(strSec.offset, strSec.size, nameOff)
                if (name.isEmpty() && i == 0) continue
                symbols += ElfSymbol(name, value, size, info ushr 4, info and 0xF,
                    other and 0x3, shndx, if (sec.type == SHT_DYNSYM) ".dynsym" else ".symtab")
            }
        }

        // .dynamic：DT_NEEDED / DT_SONAME（字串表優先用 section link，否則 DT_STRTAB 位址換算）
        val needed = mutableListOf<String>(); var soname: String? = null
        for (sec in sections) {
            if (sec.type != SHT_DYNAMIC) continue
            val strSec = sections.getOrNull(sec.link)?.takeIf { it.type == SHT_STRTAB }
            val entsize = if (sec.entrySize > 0) sec.entrySize else if (is64) 16 else 8
            val count = (sec.size / entsize).toInt()
            var dynStrAddr = -1L
            val entries = mutableListOf<Pair<Long, Long>>()
            for (i in 0 until count) {
                val b = sec.offset + i.toLong() * entsize
                val tag = if (is64) r.i64(b) else r.i32(b).toLong()
                val value = if (is64) r.u64(b + 8) else r.u32(b + 4)
                entries += tag to value
                if (tag == DT_STRTAB) dynStrAddr = value
                if (tag == DT_NULL) break
            }
            fun dynStr(off: Long): String {
                if (strSec != null) return strAt(strSec.offset, strSec.size, off)
                // 虛擬位址 -> 檔案偏移（用 PT_LOAD segment 換算）
                val seg = phdrs.firstOrNull { it.type == 1L &&
                    dynStrAddr >= it.virtualAddress && dynStrAddr < it.virtualAddress + it.fileSize }
                    ?: return ""
                val fileOff = seg.offset + (dynStrAddr - seg.virtualAddress)
                return strAt(fileOff, bytes.size - fileOff, off)
            }
            for ((tag, value) in entries) when (tag) {
                DT_NEEDED -> dynStr(value).takeIf { it.isNotEmpty() }?.let { needed += it }
                DT_SONAME -> soname = dynStr(value).takeIf { it.isNotEmpty() }
            }
        }
        return ElfInfo(is64, le, osAbi, type, machine, version, entry,
            phdrs, sections, symbols, needed, soname)
    }

    /** 抽取可列印字串（ASCII 與 UTF-16LE），回傳檔案偏移。 */
    fun extractStrings(bytes: ByteArray, minLength: Int = 4, limit: Int = 50_000): List<ElfString> {
        val out = mutableListOf<ElfString>()
        var i = 0
        while (i < bytes.size && out.size < limit) {
            if (isPrintable(bytes[i])) {
                var j = i
                while (j < bytes.size && isPrintable(bytes[j])) j++
                if (j - i >= minLength)
                    out += ElfString(i, String(bytes, i, j - i, Charsets.US_ASCII), "ascii")
                i = j
            } else i++
        }
        i = 0
        while (i + 1 < bytes.size && out.size < limit) {
            if (isPrintable(bytes[i]) && bytes[i + 1] == 0.toByte() && (i == 0 || bytes[i - 1] == 0.toByte())) {
                var j = i
                while (j + 1 < bytes.size && isPrintable(bytes[j]) && bytes[j + 1] == 0.toByte()) j += 2
                if ((j - i) / 2 >= minLength)
                    out += ElfString(i, String(bytes, i, j - i, Charsets.UTF_16LE), "utf16le")
                i = j
            } else i++
        }
        return out.sortedBy { it.offset }
    }

    private fun isPrintable(b: Byte): Boolean {
        val v = b.toInt() and 0xFF
        return v in 0x20..0x7E || v == 0x09
    }

    internal class Reader(private val bytes: ByteArray, private val le: Boolean) {
        private fun check(off: Long, len: Int) {
            require(off >= 0 && off + len <= bytes.size) { "ELF 偏移超出檔案範圍: $off+$len" }
        }
        fun u8(off: Long): Int { check(off, 1); return bytes[off.toInt()].toInt() and 0xFF }
        fun u16(off: Long): Int {
            check(off, 2); val i = off.toInt()
            val a = bytes[i].toInt() and 0xFF; val b = bytes[i + 1].toInt() and 0xFF
            return if (le) a or (b shl 8) else (a shl 8) or b
        }
        fun u32(off: Long): Long {
            check(off, 4); val i = off.toInt(); var v = 0L
            if (le) for (k in 3 downTo 0) v = (v shl 8) or (bytes[i + k].toLong() and 0xFF)
            else for (k in 0..3) v = (v shl 8) or (bytes[i + k].toLong() and 0xFF)
            return v
        }
        fun i32(off: Long): Int = u32(off).toInt()
        fun u64(off: Long): Long {
            check(off, 8); val i = off.toInt(); var v = 0L
            if (le) for (k in 7 downTo 0) v = (v shl 8) or (bytes[i + k].toLong() and 0xFF)
            else for (k in 0..7) v = (v shl 8) or (bytes[i + k].toLong() and 0xFF)
            return v
        }
        fun i64(off: Long): Long = u64(off)
    }
}

/**
 * SO 編輯器：在原始 bytes 副本上做 hex 修補與字串替換，匯出新 bytes/檔案。
 * 字串替換不改變檔案長度（避免破壞 section/segment 偏移）：
 * 新字串較短時以 NUL 補齊；較長直接拒絕並說明。
 */
class SoEditor(original: ByteArray) {
    private val data: ByteArray = original.copyOf()
    val info: ElfInfo = ElfParser.parse(data)
    val size: Int get() = data.size
    private val patches = mutableListOf<String>()
    val patchLog: List<String> get() = patches.toList()

    fun bytes(): ByteArray = data.copyOf()

    fun readBytes(offset: Int, length: Int): ByteArray {
        require(offset >= 0 && length >= 0 && offset + length <= data.size) { "讀取範圍超出檔案" }
        return data.copyOfRange(offset, offset + length)
    }

    /** hex dump：偏移、16 進位、ASCII 三欄。 */
    fun hexDump(offset: Int = 0, length: Int = 256): String {
        val end = minOf(data.size, offset + length)
        require(offset in 0..data.size) { "offset 超出檔案" }
        val sb = StringBuilder()
        var i = offset
        while (i < end) {
            val rowEnd = minOf(i + 16, end)
            sb.append("%08x  ".format(i))
            for (j in i until i + 16) {
                if (j < rowEnd) sb.append("%02x ".format(data[j].toInt() and 0xFF)) else sb.append("   ")
                if (j == i + 7) sb.append(' ')
            }
            sb.append(" |")
            for (j in i until rowEnd) {
                val v = data[j].toInt() and 0xFF
                sb.append(if (v in 0x20..0x7E) v.toChar() else '.')
            }
            sb.append("|\n")
            i += 16
        }
        return sb.toString()
    }

    /** 以 hex 字串修補（如 "90 90" / "9090" / "0x90,0x90"）。回傳修補前 bytes。 */
    fun patchHex(offset: Int, hex: String): ByteArray {
        val clean = hex.replace(Regex("(?i)0x"), "").replace(Regex("[\\s,;:_-]"), "")
        require(clean.isNotEmpty() && clean.length % 2 == 0 && clean.all { it.isDigit() || it in 'a'..'f' || it in 'A'..'F' }) {
            "hex 格式錯誤: $hex"
        }
        val patch = ByteArray(clean.length / 2) { clean.substring(it * 2, it * 2 + 2).toInt(16).toByte() }
        return patchBytes(offset, patch)
    }

    fun patchBytes(offset: Int, patch: ByteArray): ByteArray {
        require(patch.isNotEmpty()) { "修補內容不可為空" }
        require(offset >= 0 && offset + patch.size <= data.size) { "修補範圍超出檔案" }
        val before = data.copyOfRange(offset, offset + patch.size)
        patch.copyInto(data, offset)
        patches += "patch @0x${offset.toString(16)} ${patch.size} bytes"
        return before
    }

    /** 搜尋 byte 樣式（hex 字串），回傳所有偏移。 */
    fun findHex(hex: String, limit: Int = 1000): List<Int> {
        val clean = hex.replace(Regex("(?i)0x"), "").replace(Regex("[\\s,;:_-]"), "")
        require(clean.isNotEmpty() && clean.length % 2 == 0) { "hex 格式錯誤" }
        val needle = ByteArray(clean.length / 2) { clean.substring(it * 2, it * 2 + 2).toInt(16).toByte() }
        return findBytes(needle, limit)
    }

    fun findBytes(needle: ByteArray, limit: Int = 1000): List<Int> {
        if (needle.isEmpty() || needle.size > data.size) return emptyList()
        val out = mutableListOf<Int>()
        var i = 0
        while (i <= data.size - needle.size && out.size < limit) {
            var ok = true
            for (k in needle.indices) if (data[i + k] != needle[k]) { ok = false; break }
            if (ok) { out += i; i += needle.size } else i++
        }
        return out
    }

    fun strings(minLength: Int = 4): List<ElfString> = ElfParser.extractStrings(data, minLength)

    /**
     * 同長度（或較短）字串替換。ASCII 與 UTF-16LE 皆可；
     * 回傳實際替換處數。找不到回 0；新字串較長拋例外（不移動檔案佈局）。
     */
    fun replaceString(old: String, new: String, utf16: Boolean = false): Int {
        require(old.isNotEmpty()) { "舊字串不可為空" }
        val charset = if (utf16) Charsets.UTF_16LE else Charsets.UTF_8
        val oldBytes = old.toByteArray(charset)
        val newBytes = new.toByteArray(charset)
        require(newBytes.size <= oldBytes.size) {
            "新字串較長（${newBytes.size} > ${oldBytes.size} bytes），同長度替換無法容納；請縮短或改用 hex 修補"
        }
        val offsets = findBytes(oldBytes, limit = 100_000)
        for (off in offsets) {
            newBytes.copyInto(data, off)
            for (k in newBytes.size until oldBytes.size) data[off + k] = 0
        }
        if (offsets.isNotEmpty())
            patches += "replaceString \"$old\" -> \"$new\" x${offsets.size}"
        return offsets.size
    }

    /** 在指定偏移替換字串（通常來自 strings() 列表），同樣不得變長。 */
    fun replaceStringAt(offset: Int, old: String, new: String, utf16: Boolean = false) {
        val charset = if (utf16) Charsets.UTF_16LE else Charsets.UTF_8
        val oldBytes = old.toByteArray(charset); val newBytes = new.toByteArray(charset)
        require(newBytes.size <= oldBytes.size) { "新字串較長，無法同長度替換" }
        require(offset >= 0 && offset + oldBytes.size <= data.size) { "偏移超出檔案" }
        require(oldBytes.indices.all { data[offset + it] == oldBytes[it] }) {
            "偏移 0x${offset.toString(16)} 處內容與舊字串不符"
        }
        newBytes.copyInto(data, offset)
        for (k in newBytes.size until oldBytes.size) data[offset + k] = 0
        patches += "replaceStringAt @0x${offset.toString(16)} \"$old\" -> \"$new\""
    }

    fun exportTo(file: File) {
        file.parentFile?.mkdirs()
        file.writeBytes(data)
    }

    fun report(): String = buildString {
        appendLine("ELF ${if (info.is64Bit) 64 else 32}-bit ${if (info.littleEndian) "LE" else "BE"} " +
            "${info.typeName} ${info.machineName} entry=0x${info.entryPoint.toString(16)} size=$size")
        info.soname?.let { appendLine("SONAME: $it") }
        if (info.neededLibraries.isNotEmpty())
            appendLine("NEEDED: ${info.neededLibraries.joinToString(", ")}")
        appendLine("Sections (${info.sections.size}):")
        for (s in info.sections)
            appendLine("  [${s.index}] ${s.name} type=${s.type} off=0x${s.offset.toString(16)} size=${s.size}")
        appendLine("Symbols (${info.symbols.size}):")
        for (s in info.symbols.take(200))
            appendLine("  ${s.table} ${s.bindName} ${s.typeName} 0x${s.value.toString(16)} ${s.name}")
        if (patches.isNotEmpty()) { appendLine("Patches:"); patches.forEach { appendLine("  $it") } }
    }
}
