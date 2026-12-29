package com.estelle.apkexplorer.core

import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * 資源編輯核心：resources.arsc（與二進位 AXML）字串池替換。
 *
 * 做法：遞迴走 chunk 樹，只重建 string pool chunk，其餘 chunk 原樣複製；
 * 容器 chunk（RES_TABLE / RES_TABLE_PACKAGE）更新 size，package 另外修正
 * typeStrings / keyStrings 偏移（池大小改變會位移後面的池）。
 * 字串索引不變，所以 type entry 的參照不用動。
 *
 * 誠實範圍：只換字串池內容，不增刪資源、不改 type/config/entry 結構；
 * 樣式（style span）資料原樣保留。替換採精確比對（整串相等）。
 */
object ResourceEditor {

    private const val CHUNK_STRING_POOL = 0x0001
    private const val CHUNK_TABLE = 0x0002
    private const val CHUNK_PACKAGE = 0x0200
    private const val FLAG_UTF8 = 0x100
    private const val FLAG_SORTED = 0x1

    data class PoolInfo(
        /** 池在檔案中的偏移。 */
        val offset: Int,
        val stringCount: Int,
        val styleCount: Int,
        val utf8: Boolean,
        val strings: List<String>,
    )

    data class ReplaceResult(
        val bytes: ByteArray,
        /** 實際被換掉的字串出現次數（跨所有池）。 */
        val replacedCount: Int,
        /** 有命中的池數量。 */
        val poolsTouched: Int,
        /** 要求替換但找不到的原文。 */
        val notFound: List<String>,
    )

    class ResourceException(message: String) : Exception(message)

    /** 列出 arsc/axml 內所有 string pool（全域池、package 的 type/key 池）。 */
    fun listPools(bytes: ByteArray): List<PoolInfo> {
        val pools = ArrayList<PoolInfo>()
        walkPools(bytes, 0, bytes.size) { offset, poolBytes ->
            val buf = ByteBuffer.wrap(poolBytes).order(ByteOrder.LITTLE_ENDIAN)
            val flags = buf.getInt(16)
            pools += PoolInfo(
                offset = offset,
                stringCount = buf.getInt(8),
                styleCount = buf.getInt(12),
                utf8 = (flags and FLAG_UTF8) != 0,
                strings = AxmlDecoder.parseStringPool(
                    ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN), offset,
                ),
            )
        }
        return pools
    }

    /** 所有池的字串去重清單（檢視/搜尋用）。 */
    fun allStrings(bytes: ByteArray): List<String> =
        listPools(bytes).flatMap { it.strings }.distinct()

    /**
     * 精確替換字串：[replacements] 原文 -> 新文。
     * 回傳新 bytes；找不到的原文列在 notFound，不丟例外。
     */
    fun replaceStrings(bytes: ByteArray, replacements: Map<String, String>): ReplaceResult {
        if (replacements.isEmpty()) {
            return ReplaceResult(bytes.copyOf(), 0, 0, emptyList())
        }
        var replaced = 0
        var poolsTouched = 0
        val found = HashSet<String>()
        val out = rebuildChunk(bytes, 0, bytes.size) { pool ->
            var touched = false
            val newStrings = pool.strings.map { s ->
                val replacement = replacements[s]
                if (replacement != null) {
                    replaced++; found += s; touched = true; replacement
                } else s
            }
            if (touched) poolsTouched++
            if (touched) newStrings else null
        }
        return ReplaceResult(
            bytes = out,
            replacedCount = replaced,
            poolsTouched = poolsTouched,
            notFound = replacements.keys.filter { it !in found },
        )
    }

    /** 單一字串替換的便利版；找不到丟例外，方便呼叫端確認真的換到。 */
    fun replaceString(bytes: ByteArray, old: String, new: String): ByteArray {
        val result = replaceStrings(bytes, mapOf(old to new))
        if (result.replacedCount == 0) {
            throw ResourceException("arsc 字串池找不到原文，無法替換：$old")
        }
        return result.bytes
    }

    // ------------------------------------------------------------ chunk 走訪

    private fun walkPools(
        bytes: ByteArray, start: Int, end: Int,
        visit: (offset: Int, poolBytes: ByteArray) -> Unit,
    ) {
        var offset = start
        while (offset + 8 <= end) {
            val buf = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
            val type = buf.getShort(offset).toInt() and 0xFFFF
            val headerSize = buf.getShort(offset + 2).toInt() and 0xFFFF
            val chunkSize = buf.getInt(offset + 4)
            if (chunkSize < 8 || offset + chunkSize > end) break
            when (type) {
                CHUNK_STRING_POOL ->
                    visit(offset, bytes.copyOfRange(offset, offset + chunkSize))
                CHUNK_TABLE, CHUNK_PACKAGE ->
                    if (headerSize in 8..chunkSize) {
                        walkPools(bytes, offset + headerSize, offset + chunkSize, visit)
                    }
            }
            offset += chunkSize
        }
    }

    /**
     * 重建 [start, end) 內的 chunk 序列。
     * [transformPool] 回傳新字串清單表示重建該池，null 表示原樣保留。
     */
    private fun rebuildChunk(
        bytes: ByteArray, start: Int, end: Int,
        transformPool: (PoolInfo) -> List<String>?,
    ): ByteArray {
        val out = java.io.ByteArrayOutputStream()
        var offset = start
        while (offset + 8 <= end) {
            val buf = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
            val type = buf.getShort(offset).toInt() and 0xFFFF
            val headerSize = buf.getShort(offset + 2).toInt() and 0xFFFF
            val chunkSize = buf.getInt(offset + 4)
            if (chunkSize < 8 || offset + chunkSize > end) {
                // 尾端殘料原樣複製，不猜測結構。
                out.write(bytes, offset, end - offset)
                return out.toByteArray()
            }
            val chunk = bytes.copyOfRange(offset, offset + chunkSize)
            when (type) {
                CHUNK_STRING_POOL -> {
                    val flags = ByteBuffer.wrap(chunk).order(ByteOrder.LITTLE_ENDIAN).getInt(16)
                    val pool = PoolInfo(
                        offset = offset,
                        stringCount = ByteBuffer.wrap(chunk).order(ByteOrder.LITTLE_ENDIAN).getInt(8),
                        styleCount = ByteBuffer.wrap(chunk).order(ByteOrder.LITTLE_ENDIAN).getInt(12),
                        utf8 = (flags and FLAG_UTF8) != 0,
                        strings = AxmlDecoder.parseStringPool(
                            ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN), offset,
                        ),
                    )
                    val newStrings = transformPool(pool)
                    out.write(if (newStrings == null) chunk else rebuildPool(chunk, newStrings))
                }
                CHUNK_TABLE, CHUNK_PACKAGE -> {
                    if (headerSize in 8..chunkSize) {
                        val body = rebuildChunk(bytes, offset + headerSize, offset + chunkSize, transformPool)
                        val header = chunk.copyOfRange(0, headerSize)
                        val newSize = headerSize + body.size
                        ByteBuffer.wrap(header).order(ByteOrder.LITTLE_ENDIAN)
                            .putInt(4, newSize)
                        if (type == CHUNK_PACKAGE) {
                            fixPackagePoolOffsets(header, body)
                        }
                        out.write(header); out.write(body)
                    } else {
                        out.write(chunk)
                    }
                }
                else -> out.write(chunk)
            }
            offset += chunkSize
        }
        if (offset < end) out.write(bytes, offset, end - offset)
        return out.toByteArray()
    }

    /**
     * package header 內的 typeStrings(268) / keyStrings(276) 是相對 package
     * 起點的偏移；池重建後大小改變，依 body 內前兩個 string pool 的新位置修正。
     * header 太短（舊格式）時不動。
     */
    private fun fixPackagePoolOffsets(header: ByteArray, body: ByteArray) {
        if (header.size < 284) return
        val poolOffsets = ArrayList<Int>()
        var offset = 0
        val buf = ByteBuffer.wrap(body).order(ByteOrder.LITTLE_ENDIAN)
        while (offset + 8 <= body.size && poolOffsets.size < 2) {
            val type = buf.getShort(offset).toInt() and 0xFFFF
            val chunkSize = buf.getInt(offset + 4)
            if (chunkSize < 8 || offset + chunkSize > body.size) break
            if (type == CHUNK_STRING_POOL) poolOffsets += header.size + offset
            offset += chunkSize
        }
        val hbuf = ByteBuffer.wrap(header).order(ByteOrder.LITTLE_ENDIAN)
        if (poolOffsets.size >= 1 && hbuf.getInt(268) != 0) {
            hbuf.putInt(268, poolOffsets[0])
        }
        if (poolOffsets.size >= 2 && hbuf.getInt(276) != 0) {
            hbuf.putInt(276, poolOffsets[1])
        }
    }

    /** 以新字串清單重建 string pool chunk，保留 flags（去掉 SORTED）與 style 資料。 */
    private fun rebuildPool(original: ByteArray, newStrings: List<String>): ByteArray {
        val buf = ByteBuffer.wrap(original).order(ByteOrder.LITTLE_ENDIAN)
        val headerSize = buf.getShort(2).toInt() and 0xFFFF
        val styleCount = buf.getInt(12)
        val flags = buf.getInt(16)
        val stylesStart = buf.getInt(24)
        val utf8 = (flags and FLAG_UTF8) != 0
        require(headerSize >= 28) { "string pool header 異常：$headerSize" }

        val encoded = newStrings.map { if (utf8) encodeUtf8(it) else encodeUtf16(it) }
        val stringsStart = headerSize + (newStrings.size + styleCount) * 4
        var stringsBytes = 0
        val offsets = IntArray(newStrings.size)
        for (i in encoded.indices) {
            offsets[i] = stringsBytes
            stringsBytes += encoded[i].size
        }
        // style 資料原樣保留（span 參照的是字串索引，不受內容長度影響）。
        val styleBytes: ByteArray = if (styleCount > 0 && stylesStart in 1 until original.size) {
            original.copyOfRange(stylesStart, original.size)
        } else ByteArray(0)
        val newStylesStart = if (styleBytes.isEmpty()) 0 else stringsStart + stringsBytes
        var total = stringsStart + stringsBytes + styleBytes.size
        val padding = (4 - total % 4) % 4
        total += padding

        val out = ByteBuffer.allocate(total).order(ByteOrder.LITTLE_ENDIAN)
        out.putShort(CHUNK_STRING_POOL.toShort())
        out.putShort(headerSize.toShort())
        out.putInt(total)
        out.putInt(newStrings.size)
        out.putInt(styleCount)
        out.putInt(flags and FLAG_SORTED.inv()) // 換過內容後不保證排序
        out.putInt(stringsStart)
        out.putInt(newStylesStart)
        // headerSize 可能 > 28（保留欄位原樣複製）
        if (headerSize > 28) out.put(original, 28, headerSize - 28)
        for (off in offsets) out.putInt(off)
        // style offsets 原樣複製
        if (styleCount > 0) {
            val styleOffsetsAt = 28 + buf.getInt(8) * 4
            for (i in 0 until styleCount) {
                val v = if (styleOffsetsAt + i * 4 + 4 <= original.size) {
                    buf.getInt(styleOffsetsAt + i * 4)
                } else 0
                out.putInt(v)
            }
        }
        for (e in encoded) out.put(e)
        if (styleBytes.isNotEmpty()) out.put(styleBytes)
        repeat(padding) { out.put(0) }
        return out.array()
    }

    /** UTF-8 池編碼：utf16 長度 + utf8 長度（各 1~2 bytes）+ bytes + NUL。 */
    private fun encodeUtf8(s: String): ByteArray {
        val bytes = s.toByteArray(Charsets.UTF_8)
        val out = java.io.ByteArrayOutputStream()
        writeLength8(out, s.length)
        writeLength8(out, bytes.size)
        out.write(bytes); out.write(0)
        return out.toByteArray()
    }

    private fun writeLength8(out: java.io.ByteArrayOutputStream, len: Int) {
        if (len >= 0x80) {
            out.write((len shr 8) or 0x80)
            out.write(len and 0xFF)
        } else {
            out.write(len)
        }
    }

    /** UTF-16 池編碼：長度（>=0x8000 用兩單位）+ UTF-16LE + NUL。 */
    private fun encodeUtf16(s: String): ByteArray {
        val out = java.io.ByteArrayOutputStream()
        val len = s.length
        fun putShort(v: Int) {
            out.write(v and 0xFF); out.write((v shr 8) and 0xFF)
        }
        if (len >= 0x8000) {
            putShort((len shr 16) or 0x8000)
            putShort(len and 0xFFFF)
        } else {
            putShort(len)
        }
        out.write(s.toByteArray(Charsets.UTF_16LE))
        putShort(0)
        return out.toByteArray()
    }
}
