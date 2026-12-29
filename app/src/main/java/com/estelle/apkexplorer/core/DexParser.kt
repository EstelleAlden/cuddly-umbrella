package com.estelle.apkexplorer.core

import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * DEX 解析器（純 Kotlin）：header、string/type/proto/field/method id 表、
 * class_defs 與 class_data，產出類別／欄位／方法清單與 Smali 骨架。
 *
 * 誠實範圍：這是結構解析，不是完整反編譯器——方法本體 bytecode
 * 不還原成 Java/Kotlin；骨架只含宣告，方便定位與搜尋。
 * 所有讀取都做邊界檢查，損壞的 DEX 丟 ApkParseException 而非崩潰。
 */
object DexParser {

    fun parse(dexName: String, bytes: ByteArray): DexFileInfo {
        if (bytes.size < 112) throw ApkParseException("$dexName 太小，不是 DEX")
        val buf = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
        val magic = bytes.take(4).toByteArray().toString(Charsets.US_ASCII)
        if (magic != "dex\n") throw ApkParseException("$dexName 不是 DEX 格式（magic=$magic）")
        val version = bytes.slice(4..6).toByteArray().toString(Charsets.US_ASCII)
        val endian = buf.getInt(40)
        if (endian != 0x12345678) throw ApkParseException("$dexName endian 不支援")

        val stringIdsSize = buf.getInt(56); val stringIdsOff = buf.getInt(60)
        val typeIdsSize = buf.getInt(64); val typeIdsOff = buf.getInt(68)
        val protoIdsSize = buf.getInt(72); val protoIdsOff = buf.getInt(76)
        val fieldIdsSize = buf.getInt(80); val fieldIdsOff = buf.getInt(84)
        val methodIdsSize = buf.getInt(88); val methodIdsOff = buf.getInt(92)
        val classDefsSize = buf.getInt(96); val classDefsOff = buf.getInt(100)

        fun checkRange(off: Int, count: Int, itemSize: Int, what: String) {
            if (count < 0 || count > 5_000_000) throw ApkParseException("$dexName $what 數量異常：$count")
            if (count > 0 && (off < 0 || off.toLong() + count.toLong() * itemSize > bytes.size)) {
                throw ApkParseException("$dexName $what 超出檔案範圍")
            }
        }
        checkRange(stringIdsOff, stringIdsSize, 4, "string_ids")
        checkRange(typeIdsOff, typeIdsSize, 4, "type_ids")
        checkRange(protoIdsOff, protoIdsSize, 12, "proto_ids")
        checkRange(fieldIdsOff, fieldIdsSize, 8, "field_ids")
        checkRange(methodIdsOff, methodIdsSize, 8, "method_ids")
        checkRange(classDefsOff, classDefsSize, 32, "class_defs")

        val strings = List(stringIdsSize) { i ->
            val off = buf.getInt(stringIdsOff + i * 4)
            readDexString(bytes, off)
        }
        fun stringAt(idx: Int): String = strings.getOrElse(idx) { "" }

        val types = List(typeIdsSize) { i ->
            stringAt(buf.getInt(typeIdsOff + i * 4))
        }
        fun typeAt(idx: Int): String = types.getOrElse(idx) { "?" }

        data class Proto(val returnType: String, val params: List<String>)
        val protos = List(protoIdsSize) { i ->
            val base = protoIdsOff + i * 12
            val returnType = typeAt(buf.getInt(base + 4))
            val paramsOff = buf.getInt(base + 8)
            val params = if (paramsOff == 0) emptyList() else readTypeList(buf, paramsOff)
                .map { typeAt(it) }
            Proto(returnType, params)
        }
        fun protoDescriptor(idx: Int): String {
            val p = protos.getOrNull(idx) ?: return "()V"
            return "(" + p.params.joinToString("") + ")" + p.returnType
        }

        val fieldRefs = List(fieldIdsSize) { i ->
            val base = fieldIdsOff + i * 8
            FieldRef(
                type = typeAt(buf.getShort(base + 2).toInt() and 0xFFFF),
                name = stringAt(buf.getInt(base + 4)),
            )
        }
        val methodRefs = List(methodIdsSize) { i ->
            val base = methodIdsOff + i * 8
            MethodRef(
                proto = protoDescriptor(buf.getShort(base + 2).toInt() and 0xFFFF),
                name = stringAt(buf.getInt(base + 4)),
            )
        }

        val classes = mutableListOf<DexClassInfo>()
        for (i in 0 until classDefsSize) {
            val base = classDefsOff + i * 32
            val classIdx = buf.getInt(base)
            val access = buf.getInt(base + 4)
            val superIdx = buf.getInt(base + 8)
            val interfacesOff = buf.getInt(base + 12)
            val sourceIdx = buf.getInt(base + 16)
            val classDataOff = buf.getInt(base + 24)

            val fields = mutableListOf<DexMember>()
            val methods = mutableListOf<DexMember>()
            if (classDataOff != 0) {
                try {
                    parseClassData(
                        bytes, classDataOff, fieldRefs, methodRefs, fields, methods,
                    )
                } catch (e: Exception) {
                    // 單一類別資料損壞不拖垮整份 DEX，保留類別本身。
                    if (e is ApkParseException) throw e
                }
            }
            classes += DexClassInfo(
                dexName = dexName,
                descriptor = typeAt(classIdx),
                accessFlags = access,
                superDescriptor = if (superIdx == -1) null else typeAt(superIdx),
                interfaces = if (interfacesOff == 0) emptyList()
                    else readTypeList(buf, interfacesOff).map { typeAt(it) },
                sourceFile = if (sourceIdx == -1) null else stringAt(sourceIdx),
                fields = fields,
                methods = methods,
            )
        }
        return DexFileInfo(
            dexName = dexName,
            version = version,
            strings = strings,
            typeCount = typeIdsSize,
            methodRefCount = methodIdsSize,
            fieldRefCount = fieldIdsSize,
            classes = classes.sortedBy { it.descriptor },
        )
    }

    private fun readTypeList(buf: ByteBuffer, off: Int): List<Int> {
        if (off < 0 || off + 4 > buf.capacity()) return emptyList()
        val size = buf.getInt(off)
        if (size < 0 || size > 10_000 || off + 4 + size * 2 > buf.capacity()) return emptyList()
        return List(size) { buf.getShort(off + 4 + it * 2).toInt() and 0xFFFF }
    }

    internal data class FieldRef(val type: String, val name: String)
    internal data class MethodRef(val proto: String, val name: String)

    private fun parseClassData(
        bytes: ByteArray,
        startOff: Int,
        fieldRefs: List<FieldRef>,
        methodRefs: List<MethodRef>,
        outFields: MutableList<DexMember>,
        outMethods: MutableList<DexMember>,
    ) {
        val reader = UlebReader(bytes, startOff)
        val staticFields = reader.next()
        val instanceFields = reader.next()
        val directMethods = reader.next()
        val virtualMethods = reader.next()
        if (staticFields + instanceFields > 100_000 ||
            directMethods + virtualMethods > 100_000) {
            throw ApkParseException("DEX class_data 成員數量異常")
        }
        var fieldIdx = 0
        repeat(staticFields + instanceFields) {
            fieldIdx += reader.next()
            val access = reader.next()
            val ref = fieldRefs.getOrNull(fieldIdx)
            outFields += DexMember(
                name = ref?.name ?: "field_$fieldIdx",
                descriptor = ref?.type ?: "?",
                accessFlags = access,
                isMethod = false,
            )
        }
        var methodIdx = 0
        repeat(directMethods + virtualMethods) {
            methodIdx += reader.next()
            val access = reader.next()
            val codeOff = reader.next()
            val ref = methodRefs.getOrNull(methodIdx)
            outMethods += DexMember(
                name = ref?.name ?: "method_$methodIdx",
                descriptor = ref?.proto ?: "()V",
                accessFlags = access,
                isMethod = true,
                codeOffset = codeOff,
            )
        }
    }

    class UlebReader(private val bytes: ByteArray, start: Int) {
        var pos: Int = start
            private set
        fun next(): Int {
            var result = 0
            var shift = 0
            while (true) {
                if (pos >= bytes.size) throw ApkParseException("DEX uleb128 超出範圍")
                val b = bytes[pos++].toInt() and 0xFF
                result = result or ((b and 0x7F) shl shift)
                if (b and 0x80 == 0) break
                shift += 7
                if (shift > 28) throw ApkParseException("DEX uleb128 過長")
            }
            return result
        }
    }

    /** DEX 字串：uleb128 長度 + MUTF-8（NUL 為 C0 80，surrogate 各自編碼）。 */
    fun readDexString(bytes: ByteArray, offset: Int): String {
        if (offset < 0 || offset >= bytes.size) return ""
        val reader = UlebReader(bytes, offset)
        val utf16Len = try { reader.next() } catch (e: Exception) { return "" }
        var pos = reader.pos
        val sb = StringBuilder(utf16Len.coerceAtMost(4096))
        var produced = 0
        while (pos < bytes.size && produced < utf16Len) {
            val b = bytes[pos].toInt() and 0xFF
            when {
                b == 0 -> break
                b < 0x80 -> { sb.append(b.toChar()); pos += 1 }
                b and 0xE0 == 0xC0 && pos + 1 < bytes.size -> {
                    val b2 = bytes[pos + 1].toInt() and 0xFF
                    sb.append((((b and 0x1F) shl 6) or (b2 and 0x3F)).toChar())
                    pos += 2
                }
                b and 0xF0 == 0xE0 && pos + 2 < bytes.size -> {
                    val b2 = bytes[pos + 1].toInt() and 0xFF
                    val b3 = bytes[pos + 2].toInt() and 0xFF
                    sb.append(
                        (((b and 0x0F) shl 12) or ((b2 and 0x3F) shl 6) or (b3 and 0x3F)).toChar()
                    )
                    pos += 3
                }
                else -> { sb.append('�'); pos += 1 }
            }
            produced++
        }
        return sb.toString()
    }

    fun descriptorToDotted(descriptor: String): String {
        var d = descriptor
        var arrays = 0
        while (d.startsWith("[")) { arrays++; d = d.drop(1) }
        val base = when (d) {
            "V" -> "void"; "Z" -> "boolean"; "B" -> "byte"; "C" -> "char"
            "S" -> "short"; "I" -> "int"; "J" -> "long"; "F" -> "float"; "D" -> "double"
            else -> if (d.startsWith("L") && d.endsWith(";")) {
                d.substring(1, d.length - 1).replace('/', '.')
            } else d.replace('/', '.')
        }
        return base + "[]".repeat(arrays)
    }

    fun prettyType(descriptor: String): String = descriptorToDotted(descriptor)

    /** (Ljava/lang/String;I)Ljava/lang/String; -> (String, int) -> String 風格。 */
    fun prettyProto(descriptor: String): String {
        val close = descriptor.indexOf(')')
        if (!descriptor.startsWith("(") || close < 0) return descriptor
        val paramsRaw = descriptor.substring(1, close)
        val returnRaw = descriptor.substring(close + 1)
        val params = mutableListOf<String>()
        var i = 0
        while (i < paramsRaw.length) {
            var j = i
            while (j < paramsRaw.length && paramsRaw[j] == '[') j++
            if (j >= paramsRaw.length) break
            if (paramsRaw[j] == 'L') {
                val semi = paramsRaw.indexOf(';', j)
                if (semi < 0) break
                params += prettyType(paramsRaw.substring(i, semi + 1))
                i = semi + 1
            } else {
                params += prettyType(paramsRaw.substring(i, j + 1))
                i = j + 1
            }
        }
        return "(" + params.joinToString(", ") + ") -> " + prettyType(returnRaw)
    }

    fun modifiers(access: Int, isMethod: Boolean): String {
        val parts = mutableListOf<String>()
        if (access and 0x0001 != 0) parts += "public"
        if (access and 0x0002 != 0) parts += "private"
        if (access and 0x0004 != 0) parts += "protected"
        if (access and 0x0008 != 0) parts += "static"
        if (access and 0x0010 != 0) parts += "final"
        if (access and 0x0200 != 0) parts += "interface"
        if (access and 0x0400 != 0) parts += "abstract"
        if (access and 0x2000 != 0) parts += "annotation"
        if (access and 0x4000 != 0) parts += "enum"
        if (isMethod && access and 0x0100 != 0) parts += "native"
        if (isMethod && access and 0x0020 != 0) parts += "synchronized"
        if (!isMethod && access and 0x0040 != 0) parts += "volatile"
        if (!isMethod && access and 0x0080 != 0) parts += "transient"
        return parts.joinToString(" ")
    }

    /** 產生 Smali 宣告骨架（不含方法本體 bytecode）。 */
    fun smaliSkeleton(cls: DexClassInfo): String {
        val sb = StringBuilder()
        sb.append("# Smali 骨架（僅宣告，方法本體未反編譯）\n")
        sb.append("# 來源：").append(cls.dexName).append('\n')
        cls.sourceFile?.let { sb.append(".source \"").append(it).append("\"\n") }
        sb.append(".class ")
        if (cls.modifiers.isNotEmpty()) sb.append(cls.modifiers).append(' ')
        sb.append(cls.descriptor).append('\n')
        cls.superDescriptor?.let { sb.append(".super ").append(it).append('\n') }
        for (iface in cls.interfaces) sb.append(".implements ").append(iface).append('\n')
        if (cls.fields.isNotEmpty()) {
            sb.append("\n# 欄位\n")
            for (f in cls.fields) {
                sb.append(".field ")
                if (f.modifiers.isNotEmpty()) sb.append(f.modifiers).append(' ')
                sb.append(f.name).append(':').append(f.descriptor).append('\n')
            }
        }
        if (cls.methods.isNotEmpty()) {
            sb.append("\n# 方法\n")
            for (m in cls.methods) {
                sb.append(".method ")
                if (m.modifiers.isNotEmpty()) sb.append(m.modifiers).append(' ')
                sb.append(m.name).append(m.descriptor).append('\n')
                sb.append("    # code_offset=").append(m.codeOffset).append('\n')
                sb.append(".end method\n")
            }
        }
        return sb.toString()
    }
}
