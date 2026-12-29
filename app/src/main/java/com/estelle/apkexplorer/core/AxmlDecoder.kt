package com.estelle.apkexplorer.core

import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * Android 二進位 XML（AXML）解碼器：把 APK 內的 AndroidManifest.xml
 * 還原成可讀 XML。純 Kotlin、無第三方依賴，含邊界檢查。
 *
 * 支援：UTF-8 / UTF-16 string pool、namespace、型別化屬性值
 * （string/int/bool/float/reference/color/dimension/fraction）。
 * 資源參照只顯示 @res/0x........，不做 resources.arsc 完整對照
 * （arsc 字串池另有 extractArscStrings 可檢視）。
 */
object AxmlDecoder {

    private const val CHUNK_STRING_POOL = 0x0001
    private const val CHUNK_XML = 0x0003
    private const val CHUNK_START_NS = 0x0100
    private const val CHUNK_END_NS = 0x0101
    private const val CHUNK_START_ELEMENT = 0x0102
    private const val CHUNK_END_ELEMENT = 0x0103
    private const val CHUNK_TEXT = 0x0104
    private const val NO_INDEX = -1

    fun isBinaryXml(bytes: ByteArray): Boolean {
        if (bytes.size < 8) return false
        val buf = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
        return (buf.getShort(0).toInt() and 0xFFFF) == CHUNK_XML
    }

    /** 解碼；若本身就是純文字 XML，依宣告/BOM/偵測編碼回傳原文。 */
    fun decode(bytes: ByteArray): String {
        if (!isBinaryXml(bytes)) {
            // 純文字 XML 可能宣告 Big5/GB18030 或使用 UTF-16；不可硬用 UTF-8，
            // 否則中文屬性值會在進解釋/預覽前就先變成亂碼。
            val text = EncodingDetector.decodeTextOrNull(bytes)?.text?.trimStart()
            if (text?.startsWith("<") == true) return text
            throw ApkParseException("不是二進位 XML（AXML）格式")
        }
        val buf = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
        var strings: List<String> = emptyList()
        val nsPrefixes = mutableMapOf<String, String>() // uri -> prefix
        val out = StringBuilder()
        out.append("<?xml version=\"1.0\" encoding=\"utf-8\"?>\n")
        var depth = 0
        var offset = 8 // 跳過檔案頭 chunk
        while (offset + 8 <= bytes.size) {
            val type = buf.getShort(offset).toInt() and 0xFFFF
            val headerSize = buf.getShort(offset + 2).toInt() and 0xFFFF
            val chunkSize = buf.getInt(offset + 4)
            if (chunkSize < 8 || offset + chunkSize > bytes.size + 8) {
                throw ApkParseException("AXML chunk 損壞（offset=$offset）")
            }
            when (type) {
                CHUNK_STRING_POOL -> strings = parseStringPool(buf, offset)
                CHUNK_START_NS -> {
                    val prefix = str(strings, buf.getInt(offset + 16))
                    val uri = str(strings, buf.getInt(offset + 20))
                    if (prefix != null && uri != null) nsPrefixes[uri] = prefix
                }
                CHUNK_END_NS -> {
                    val uri = str(strings, buf.getInt(offset + 20))
                    if (uri != null) nsPrefixes.remove(uri)
                }
                CHUNK_START_ELEMENT -> {
                    val name = str(strings, buf.getInt(offset + 20)) ?: "?"
                    val attrStart = buf.getShort(offset + 24).toInt() and 0xFFFF
                    val attrSize = buf.getShort(offset + 26).toInt() and 0xFFFF
                    val attrCount = buf.getShort(offset + 28).toInt() and 0xFFFF
                    out.append("  ".repeat(depth)).append('<').append(name)
                    if (depth == 0) {
                        for ((uri, prefix) in nsPrefixes) {
                            out.append("\n    xmlns:").append(prefix)
                                .append("=\"").append(escape(uri)).append('"')
                        }
                    }
                    var aOff = offset + 16 + attrStart
                    repeat(attrCount) {
                        if (aOff + 20 <= bytes.size) {
                            val aNs = str(strings, buf.getInt(aOff))
                            val aName = str(strings, buf.getInt(aOff + 4)) ?: "?"
                            val raw = str(strings, buf.getInt(aOff + 8))
                            val dataType = buf.get(aOff + 15).toInt() and 0xFF
                            val data = buf.getInt(aOff + 16)
                            val prefix = aNs?.let { nsPrefixes[it] }
                                ?: if (aNs?.contains("android") == true) "android" else null
                            val qName = if (prefix != null) "$prefix:$aName" else aName
                            val value = raw ?: typedValue(dataType, data, strings)
                            out.append(' ').append(qName).append("=\"")
                                .append(escape(value)).append('"')
                        }
                        aOff += if (attrSize > 0) attrSize else 20
                    }
                    out.append(">\n")
                    depth++
                }
                CHUNK_END_ELEMENT -> {
                    val name = str(strings, buf.getInt(offset + 20)) ?: "?"
                    depth = (depth - 1).coerceAtLeast(0)
                    out.append("  ".repeat(depth)).append("</").append(name).append(">\n")
                }
                CHUNK_TEXT -> {
                    val text = str(strings, buf.getInt(offset + 16))?.trim().orEmpty()
                    if (text.isNotEmpty()) {
                        out.append("  ".repeat(depth)).append(escape(text)).append('\n')
                    }
                }
                else -> Unit // resource map 等 chunk 直接跳過
            }
            if (chunkSize <= 0) break
            offset += chunkSize
        }
        return out.toString()
    }

    private fun str(strings: List<String>, index: Int): String? =
        if (index == NO_INDEX) null else strings.getOrNull(index)

    private fun typedValue(type: Int, data: Int, strings: List<String>): String =
        when (type) {
            0x00 -> ""
            0x01 -> "@res/0x${Integer.toHexString(data)}"
            0x02 -> "?attr/0x${Integer.toHexString(data)}"
            0x03 -> str(strings, data) ?: ""
            0x04 -> java.lang.Float.intBitsToFloat(data).toString()
            0x05 -> dimension(data)
            0x06 -> fraction(data)
            0x10 -> data.toString()
            0x11 -> "0x${Integer.toHexString(data)}"
            0x12 -> if (data != 0) "true" else "false"
            0x1c, 0x1d, 0x1e, 0x1f -> "#${String.format("%08x", data)}"
            else -> data.toString()
        }

    private fun dimension(data: Int): String {
        val units = arrayOf("px", "dp", "sp", "pt", "in", "mm")
        val unit = units.getOrElse(data and 0x0F) { "" }
        val value = complexToFloat(data)
        return "$value$unit"
    }

    private fun fraction(data: Int): String {
        val suffix = if ((data and 0x0F) == 1) "%p" else "%"
        return "${complexToFloat(data) * 100}$suffix"
    }

    private fun complexToFloat(data: Int): Float {
        val mantissa = (data shr 8) and 0xFFFFFF
        val radix = (data shr 4) and 0x03
        val multipliers = floatArrayOf(
            1.0f / (1 shl 23), 1.0f / (1 shl 15), 1.0f / (1 shl 7), 1.0f,
        )
        val signed = if (mantissa and 0x800000 != 0) mantissa - (1 shl 24) else mantissa
        return signed * multipliers[radix]
    }

    private fun escape(s: String): String = s
        .replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")
        .replace("\"", "&quot;")

    /**
     * 解析 string pool chunk（AXML 與 resources.arsc 共用格式）。
     * 回傳字串清單；格式錯誤時回傳空清單而非崩潰。
     */
    fun parseStringPool(buf: ByteBuffer, offset: Int): List<String> {
        return try {
            val chunkSize = buf.getInt(offset + 4)
            val stringCount = buf.getInt(offset + 8)
            val flags = buf.getInt(offset + 16)
            val stringsStart = buf.getInt(offset + 20)
            val utf8 = (flags and 0x100) != 0
            if (stringCount < 0 || stringCount > 1_000_000) return emptyList()
            val result = ArrayList<String>(stringCount)
            for (i in 0 until stringCount) {
                val rel = buf.getInt(offset + 28 + i * 4)
                val pos = offset + stringsStart + rel
                if (pos < 0 || pos >= offset + chunkSize || pos >= buf.capacity()) {
                    result += ""
                    continue
                }
                result += if (utf8) readUtf8String(buf, pos) else readUtf16String(buf, pos)
            }
            result
        } catch (e: Exception) {
            emptyList()
        }
    }

    private fun readUtf8String(buf: ByteBuffer, start: Int): String {
        var pos = start
        // 跳過 UTF-16 長度與 UTF-8 長度（各 1~2 bytes）
        repeat(2) {
            val b = buf.get(pos).toInt() and 0xFF; pos++
            if (b and 0x80 != 0) pos++
        }
        val bytes = mutableListOf<Byte>()
        while (pos < buf.capacity()) {
            val b = buf.get(pos); pos++
            if (b == 0.toByte()) break
            bytes += b
        }
        return bytes.toByteArray().toString(Charsets.UTF_8)
    }

    private fun readUtf16String(buf: ByteBuffer, start: Int): String {
        var pos = start
        var len = buf.getShort(pos).toInt() and 0xFFFF; pos += 2
        if (len and 0x8000 != 0) {
            len = ((len and 0x7FFF) shl 16) or (buf.getShort(pos).toInt() and 0xFFFF)
            pos += 2
        }
        if (len < 0 || pos + len * 2 > buf.capacity()) return ""
        val chars = CharArray(len)
        for (i in 0 until len) {
            chars[i] = buf.getShort(pos + i * 2).toInt().toChar()
        }
        return String(chars)
    }

    /**
     * 從 resources.arsc 掃描所有 string pool，回傳去重後的字串
     * （進階檢視用：可搜尋 app 內的資源字串）。
     */
    fun extractArscStrings(bytes: ByteArray, maxStrings: Int = 20_000): List<String> {
        val buf = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
        val found = linkedSetOf<String>()
        var offset = 0
        while (offset + 8 <= bytes.size && found.size < maxStrings) {
            val type = buf.getShort(offset).toInt() and 0xFFFF
            val headerSize = buf.getShort(offset + 2).toInt() and 0xFFFF
            val chunkSize = buf.getInt(offset + 4)
            if (chunkSize < 8) break
            if (type == CHUNK_STRING_POOL) {
                found += parseStringPool(buf, offset).filter { it.isNotBlank() }
            }
            // 容器 chunk（arsc 本體、package）往內走一層，其餘整段跳過。
            offset += if (type == 0x0002 || type == 0x0200) {
                if (headerSize > 0) headerSize else 8
            } else chunkSize
        }
        return found.take(maxStrings)
    }
}
