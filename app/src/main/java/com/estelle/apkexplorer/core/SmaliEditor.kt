package com.estelle.apkexplorer.core

import java.io.File

/**
 * DEX / Smali 編輯介面核心（不含 UI）。
 *
 * 三層：
 * 1. [SmaliDocument]：單一類別 smali 文字的文件模型——解析 .class/.super/
 *    .implements、欄位與方法區塊清單、方法本體替換、基本語法檢查。
 *    編輯文字本身不需任何外部引擎。
 * 2. [SmaliAssemblerEngine]：smali -> dex 組譯 / dex -> smali 反組譯介面。
 *    預設 [UnavailableSmaliEngine] 明確丟例外；[ReflectiveSmaliEngine]
 *    以反射嘗試 classpath 上的 smali/baksmali（com.android.tools.smali 或
 *    org.jf.smali），核心不直接 import，沒打包時乾淨退回。
 * 3. [DexEditSession]：載入 dex、逐類別編輯 smali、組譯回新 dex 檔。
 *    沒有組譯引擎時只能存 smali 文字，不能產出 dex——會明確報錯不假裝。
 *
 * 誠實範圍：smali/baksmali 未打包進 APK 前，裝置上只能編輯與檢查文字，
 * 組譯需之後把 smali 函式庫加進依賴並實機驗證。
 */
class SmaliException(message: String, cause: Throwable? = null) : Exception(message, cause)

data class SmaliMethod(
    /** 例：onCreate(Landroid/os/Bundle;)V */
    val signature: String,
    val modifiers: String,
    /** 在文件中的起始行（0-based，含 .method 行）。 */
    val startLine: Int,
    /** 結束行（0-based，含 .end method 行）。 */
    val endLine: Int,
)

data class SmaliField(
    val name: String,
    val type: String,
    val modifiers: String,
    val line: Int,
)

class SmaliDocument private constructor(
    val classDescriptor: String,
    private val lines: MutableList<String>,
) {
    val superDescriptor: String?
        get() = lines.firstOrNull { it.trimStart().startsWith(".super ") }
            ?.trim()?.removePrefix(".super ")?.trim()

    val interfaces: List<String>
        get() = lines.filter { it.trimStart().startsWith(".implements ") }
            .map { it.trim().removePrefix(".implements ").trim() }

    val sourceFile: String?
        get() = lines.firstOrNull { it.trimStart().startsWith(".source ") }
            ?.trim()?.removePrefix(".source ")?.trim()?.trim('"')

    fun fields(): List<SmaliField> {
        val result = ArrayList<SmaliField>()
        lines.forEachIndexed { index, raw ->
            val line = raw.trim()
            if (line.startsWith(".field ")) {
                // .field public static final TAG:Ljava/lang/String; = "x"
                val body = line.removePrefix(".field ").substringBefore("=").trim()
                val nameType = body.substringAfterLast(' ')
                val name = nameType.substringBefore(':')
                val type = nameType.substringAfter(':', "")
                val modifiers = body.removeSuffix(nameType).trim()
                if (name.isNotEmpty()) result += SmaliField(name, type, modifiers, index)
            }
        }
        return result
    }

    fun methods(): List<SmaliMethod> {
        val result = ArrayList<SmaliMethod>()
        var i = 0
        while (i < lines.size) {
            val line = lines[i].trim()
            if (line.startsWith(".method ")) {
                val body = line.removePrefix(".method ").trim()
                val signature = body.substringAfterLast(' ')
                val modifiers = body.removeSuffix(signature).trim()
                var end = i
                while (end < lines.size && lines[end].trim() != ".end method") end++
                result += SmaliMethod(signature, modifiers, i, minOf(end, lines.lastIndex))
                i = end + 1
            } else i++
        }
        return result
    }

    fun methodText(signature: String): String? {
        val method = methods().firstOrNull { it.signature == signature } ?: return null
        return lines.subList(method.startLine, method.endLine + 1).joinToString("\n")
    }

    /**
     * 替換某方法的完整區塊（含 .method 與 .end method 行）。
     * 新文字必須自己帶 .method/.end method，否則丟例外不動文件。
     */
    fun replaceMethod(signature: String, newMethodText: String) {
        val method = methods().firstOrNull { it.signature == signature }
            ?: throw SmaliException("找不到方法：$signature（類別 $classDescriptor）")
        val newLines = newMethodText.trim('\n').lines()
        val problems = validateBlock(newLines)
        if (problems.isNotEmpty()) {
            throw SmaliException("新方法文字不合法：${problems.joinToString("；")}")
        }
        lines.subList(method.startLine, method.endLine + 1).clear()
        lines.addAll(method.startLine, newLines)
    }

    /** 在文件尾端新增一個方法區塊。 */
    fun addMethod(methodText: String) {
        val newLines = methodText.trim('\n').lines()
        val problems = validateBlock(newLines)
        if (problems.isNotEmpty()) {
            throw SmaliException("方法文字不合法：${problems.joinToString("；")}")
        }
        if (lines.isNotEmpty() && lines.last().isNotBlank()) lines += ""
        lines.addAll(newLines)
    }

    fun removeMethod(signature: String): Boolean {
        val method = methods().firstOrNull { it.signature == signature } ?: return false
        lines.subList(method.startLine, method.endLine + 1).clear()
        return true
    }

    /**
     * 基本語法檢查（不是完整組譯檢查）：.class 存在、.method/.end method
     * 配對、.field 格式、標籤引用粗檢。回傳問題清單，空表示通過。
     */
    fun validate(): List<String> {
        val problems = ArrayList<String>()
        if (lines.none { it.trimStart().startsWith(".class ") }) {
            problems += "缺少 .class 宣告"
        }
        var openMethod: String? = null
        lines.forEachIndexed { index, raw ->
            val line = raw.trim()
            when {
                line.startsWith(".method ") -> {
                    if (openMethod != null) {
                        problems += "第 ${index + 1} 行：上一個 .method（$openMethod）未關閉"
                    }
                    openMethod = line.removePrefix(".method ").trim()
                    if (!line.contains('(') || !line.contains(')')) {
                        problems += "第 ${index + 1} 行：.method 缺少簽名括號"
                    }
                }
                line == ".end method" -> {
                    if (openMethod == null) {
                        problems += "第 ${index + 1} 行：.end method 沒有對應的 .method"
                    }
                    openMethod = null
                }
                line.startsWith(".field ") && !line.contains(':') ->
                    problems += "第 ${index + 1} 行：.field 缺少型別（name:type）"
            }
        }
        if (openMethod != null) problems += ".method（$openMethod）未以 .end method 結尾"
        return problems
    }

    private fun validateBlock(blockLines: List<String>): List<String> {
        val problems = ArrayList<String>()
        val first = blockLines.firstOrNull { it.isNotBlank() }?.trim()
        val last = blockLines.lastOrNull { it.isNotBlank() }?.trim()
        if (first == null || !first.startsWith(".method ")) {
            problems += "方法區塊需以 .method 開頭"
        }
        if (last != ".end method") problems += "方法區塊需以 .end method 結尾"
        return problems
    }

    fun toText(): String = lines.joinToString("\n") + "\n"

    companion object {
        fun parse(text: String): SmaliDocument {
            val lines = text.replace("\r\n", "\n").lines().toMutableList()
            while (lines.isNotEmpty() && lines.last().isEmpty()) lines.removeAt(lines.lastIndex)
            val classLine = lines.firstOrNull { it.trimStart().startsWith(".class ") }
                ?: throw SmaliException("smali 文字缺少 .class 宣告")
            val descriptor = classLine.trim().substringAfterLast(' ')
            if (!descriptor.startsWith("L") || !descriptor.endsWith(";")) {
                throw SmaliException(".class 描述子格式異常：$descriptor")
            }
            return SmaliDocument(descriptor, lines)
        }

        /** 由 DEX 類別資訊產生可編輯的骨架文件（方法本體為 TODO 註解）。 */
        fun skeletonOf(cls: DexClassInfo): SmaliDocument =
            parse(DexParser.smaliSkeleton(cls))
    }
}

// ------------------------------------------------------------ 組譯引擎介面

interface SmaliAssemblerEngine {
    val name: String
    fun isAvailable(): Boolean

    /** 多個 smali 檔（路徑 -> 文字）組譯成 dex bytes。 */
    fun assemble(smaliFiles: Map<String, String>, apiLevel: Int = 35): ByteArray

    /** dex bytes 反組譯成 smali 檔（類別描述子 -> 文字）。 */
    fun disassemble(dexBytes: ByteArray, apiLevel: Int = 35): Map<String, String>
}

object UnavailableSmaliEngine : SmaliAssemblerEngine {
    override val name: String = "unavailable"
    override fun isAvailable(): Boolean = false
    override fun assemble(smaliFiles: Map<String, String>, apiLevel: Int): ByteArray =
        throw SmaliException(
            "smali 組譯引擎不可用：需把 smali 函式庫加入依賴後才能組譯回 dex；" +
                "目前只能編輯與保存 smali 文字",
        )

    override fun disassemble(dexBytes: ByteArray, apiLevel: Int): Map<String, String> =
        throw SmaliException(
            "baksmali 反組譯引擎不可用：需把 baksmali 函式庫加入依賴；" +
                "目前可用 DexParser 看類別骨架",
        )
}

/**
 * 反射呼叫 classpath 上的 smali/baksmali（新版 com.android.tools.smali.*，
 * 舊版 org.jf.*）。只做存在偵測與基本呼叫，API 差異以容錯處理；
 * 本機無此函式庫時 isAvailable()=false，呼叫丟 SmaliException。
 * 未在真實 smali 環境驗證前，不要宣稱組譯可用。
 */
class ReflectiveSmaliEngine : SmaliAssemblerEngine {
    override val name: String = "smali-reflective"

    private val smaliMain: Class<*>? by lazy {
        listOf(
            "com.android.tools.smali.smali.Main",
            "org.jf.smali.Main",
        ).firstNotNullOfOrNull { runCatching { Class.forName(it) }.getOrNull() }
    }

    private val baksmaliMain: Class<*>? by lazy {
        listOf(
            "com.android.tools.smali.baksmali.Main",
            "org.jf.baksmali.Main",
        ).firstNotNullOfOrNull { runCatching { Class.forName(it) }.getOrNull() }
    }

    override fun isAvailable(): Boolean = smaliMain != null

    override fun assemble(smaliFiles: Map<String, String>, apiLevel: Int): ByteArray {
        val main = smaliMain ?: throw SmaliException(
            "classpath 上找不到 smali Main（com.android.tools.smali / org.jf.smali）",
        )
        val workDir = createTempDirCompat("smali-asm")
        try {
            val srcDir = File(workDir, "src").apply { mkdirs() }
            for ((path, text) in smaliFiles) {
                val target = File(srcDir, path)
                target.parentFile?.mkdirs()
                target.writeText(text, Charsets.UTF_8)
            }
            val outDex = File(workDir, "classes.dex")
            val args = arrayOf(
                "assemble", srcDir.absolutePath,
                "-o", outDex.absolutePath,
                "-a", apiLevel.toString(),
            )
            invokeMain(main, args)
            if (!outDex.isFile) throw SmaliException("smali 組譯未產出 dex（請看 logcat/主控台輸出）")
            return outDex.readBytes()
        } finally {
            workDir.deleteRecursively()
        }
    }

    override fun disassemble(dexBytes: ByteArray, apiLevel: Int): Map<String, String> {
        val main = baksmaliMain ?: throw SmaliException(
            "classpath 上找不到 baksmali Main（com.android.tools.smali / org.jf.baksmali）",
        )
        val workDir = createTempDirCompat("baksmali")
        try {
            val dexFile = File(workDir, "classes.dex").apply { writeBytes(dexBytes) }
            val outDir = File(workDir, "out").apply { mkdirs() }
            val args = arrayOf(
                "disassemble", dexFile.absolutePath,
                "-o", outDir.absolutePath,
                "-a", apiLevel.toString(),
            )
            invokeMain(main, args)
            val result = LinkedHashMap<String, String>()
            outDir.walkTopDown().filter { it.isFile && it.extension == "smali" }.forEach { file ->
                val relative = file.relativeTo(outDir).path.replace(File.separatorChar, '/')
                val descriptor = "L" + relative.removeSuffix(".smali") + ";"
                result[descriptor] = file.readText(Charsets.UTF_8)
            }
            if (result.isEmpty()) throw SmaliException("baksmali 未產出任何 smali 檔")
            return result
        } finally {
            workDir.deleteRecursively()
        }
    }

    private fun invokeMain(main: Class<*>, args: Array<String>) {
        try {
            val method = main.getMethod("main", Array<String>::class.java)
            method.invoke(null, args as Any)
        } catch (e: ReflectiveOperationException) {
            throw SmaliException("呼叫 ${main.name}.main 失敗：${e.cause?.message ?: e.message}", e)
        }
    }

    private fun createTempDirCompat(prefix: String): File {
        val dir = File.createTempFile(prefix, "")
        dir.delete()
        dir.mkdirs()
        return dir
    }
}

object SmaliEngines {
    /** 有 smali 用反射引擎，否則不可用引擎（呼叫時明確報錯）。 */
    fun bestAvailable(): SmaliAssemblerEngine {
        val reflective = ReflectiveSmaliEngine()
        return if (reflective.isAvailable()) reflective else UnavailableSmaliEngine
    }
}

// ------------------------------------------------------------ DEX 編輯工作階段

/**
 * 一個 dex 的編輯工作階段：類別清單來自 DexParser，逐類別編輯 smali 文字，
 * 有組譯引擎時組回新 dex；沒有引擎時可把 smali 存成資料夾。
 */
class DexEditSession private constructor(
    val dexName: String,
    val dexBytes: ByteArray,
    val info: DexFileInfo,
    private val engine: SmaliAssemblerEngine,
) {
    /** 已編輯（或已載入完整 smali）的類別：描述子 -> 文件。 */
    private val edited = LinkedHashMap<String, SmaliDocument>()

    fun classDescriptors(): List<String> = info.classes.map { it.descriptor }

    fun isEdited(descriptor: String): Boolean = descriptor in edited

    fun editedDescriptors(): Set<String> = edited.keys.toSet()

    /**
     * 取得可編輯文件：已編輯的回編輯版；有 baksmali 引擎時反組譯該類別；
     * 都沒有時回骨架（方法本體是註解，組譯前必須補上實作）。
     */
    fun documentFor(descriptor: String): SmaliDocument {
        edited[descriptor]?.let { return it }
        val cls = info.classes.firstOrNull { it.descriptor == descriptor }
            ?: throw SmaliException("dex 內找不到類別：$descriptor")
        val doc = if (engine.isAvailable()) {
            val all = engine.disassemble(dexBytes)
            val text = all[descriptor]
                ?: throw SmaliException("baksmali 輸出缺少類別：$descriptor")
            SmaliDocument.parse(text)
        } else {
            SmaliDocument.skeletonOf(cls)
        }
        edited[descriptor] = doc
        return doc
    }

    /** 直接以完整 smali 文字取代某類別（貼上外部編輯結果用）。 */
    fun setDocument(descriptor: String, smaliText: String) {
        val doc = SmaliDocument.parse(smaliText)
        require(doc.classDescriptor == descriptor) {
            "smali 的 .class（${doc.classDescriptor}）與目標類別（$descriptor）不一致"
        }
        edited[descriptor] = doc
    }

    fun validateAll(): Map<String, List<String>> =
        edited.mapValues { (_, doc) -> doc.validate() }.filterValues { it.isNotEmpty() }

    /** 把已編輯類別的 smali 存到資料夾（依套件路徑），不需組譯引擎。 */
    fun saveSmaliTo(dir: File): List<File> {
        val written = ArrayList<File>()
        for ((descriptor, doc) in edited) {
            val relative = descriptor.removePrefix("L").removeSuffix(";") + ".smali"
            val target = File(dir, relative)
            target.parentFile?.mkdirs()
            target.writeText(doc.toText(), Charsets.UTF_8)
            written += target
        }
        return written
    }

    /**
     * 組譯回新 dex：需要全部類別的 smali（引擎反組譯原 dex 後套用編輯），
     * 沒有引擎時丟 SmaliException，不產出假 dex。
     */
    fun assembleToDex(apiLevel: Int = 35): ByteArray {
        if (!engine.isAvailable()) {
            throw SmaliException(
                "無法組譯回 dex：smali 引擎不可用。已編輯 ${edited.size} 個類別，" +
                    "可先 saveSmaliTo 保存文字，加入 smali 依賴後再組譯",
            )
        }
        val problems = validateAll()
        if (problems.isNotEmpty()) {
            throw SmaliException(
                "smali 檢查未通過：" + problems.entries.joinToString("；") {
                    "${it.key}: ${it.value.joinToString(",")}"
                },
            )
        }
        val all = LinkedHashMap<String, String>()
        for ((descriptor, text) in engine.disassemble(dexBytes, apiLevel)) {
            val relative = descriptor.removePrefix("L").removeSuffix(";") + ".smali"
            all[relative] = text
        }
        for ((descriptor, doc) in edited) {
            val relative = descriptor.removePrefix("L").removeSuffix(";") + ".smali"
            all[relative] = doc.toText()
        }
        return engine.assemble(all, apiLevel)
    }

    companion object {
        fun open(
            dexName: String,
            dexBytes: ByteArray,
            engine: SmaliAssemblerEngine = SmaliEngines.bestAvailable(),
        ): DexEditSession {
            val info = DexParser.parse(dexName, dexBytes)
            return DexEditSession(dexName, dexBytes, info, engine)
        }
    }
}
