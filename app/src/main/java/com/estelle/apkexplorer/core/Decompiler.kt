package com.estelle.apkexplorer.core

import java.io.File
import java.lang.reflect.InvocationTargetException

/**
 * DEX bytecode 反編譯介面層。
 *
 * 引擎有兩個：
 * - [JadxEngine]：jadx-core（`io.github.skylot:jadx-core`，build.gradle.kts
 *   以 compileOnly 宣告）。全部經反射呼叫，核心不直接 import jadx 類別，
 *   所以本機/CI 沒有 jadx 快取、或執行期沒打包 jadx 時，核心照樣編譯與運作，
 *   只是 [JadxEngine.isAvailable] 回 false。
 * - [SmaliSkeletonEngine]：內建 fallback，用 [DexParser] 產出 Smali 宣告骨架，
 *   永遠可用，但不還原方法本體。
 *
 * 誠實範圍：jadx-core 是桌面 JVM 函式庫，在 Android 上可能碰到缺失的
 * java.* API；要真的在裝置上跑 jadx，需把 compileOnly 改 implementation
 * 打包並在實機驗證（體積與相容性都要實測）。介面與自動保存流程
 * （見 AutoSave.kt 的 DecompileService）不依賴 jadx 是否存在。
 */

class DecompileException(message: String, cause: Throwable? = null) :
    Exception(message, cause)

data class DecompileOptions(
    /** jadx: showInconsistentCode，顯示不一致/警告程式碼而非丟棄。 */
    val showInconsistentCode: Boolean = true,
    /** jadx: deobfuscation，混淆名稱還原（預設關，避免改名與原 APK 對不上）。 */
    val deobfuscation: Boolean = false,
    /** jadx: skipResources，只反編譯程式碼不處理資源。 */
    val skipResources: Boolean = true,
    /** jadx: threadsCount，<=0 用 jadx 預設。 */
    val threads: Int = 0,
) {
    /** 快取鍵用：選項不同視為不同結果。 */
    fun fingerprint(): String =
        "sic=$showInconsistentCode,deob=$deobfuscation,skipRes=$skipResources"
}

data class DecompiledClass(
    /** DEX descriptor，如 Lcom/example/Foo; */
    val descriptor: String,
    /** 點分全名，如 com.example.Foo（內部類別含 $）。 */
    val dottedName: String,
    /** Java 原始碼（fallback 引擎時為 Smali 骨架）。 */
    val source: String,
    /** 產出此結果的引擎名稱。 */
    val engineName: String,
    /** 是否來自增量快取（未重新反編譯）。 */
    val fromCache: Boolean = false,
    /** 反編譯警告（jadx 錯誤數、fallback 說明等）。 */
    val warnings: List<String> = emptyList(),
) {
    val isJavaSource: Boolean get() = engineName == JadxEngine.NAME
}

/** 一次載入輸入（APK 或多個 .dex）後的反編譯工作階段。用完 close。 */
interface DecompileSession : AutoCloseable {
    val engineName: String
    /** 全部類別 descriptor 清單（排序後）。 */
    fun classDescriptors(): List<String>
    /** 反編譯單一類別；接受 descriptor 或點分全名。找不到丟 DecompileException。 */
    fun decompileClass(descriptorOrName: String): DecompiledClass
    override fun close() {}
}

interface DecompilerEngine {
    val name: String
    /** 執行期是否可用（jadx 類別是否存在）。 */
    fun isAvailable(): Boolean
    fun openSession(inputs: List<File>, options: DecompileOptions): DecompileSession
}

/** descriptor / 點分名互轉與正規化（接受兩種輸入）。 */
object ClassNames {
    fun toDescriptor(name: String): String {
        val n = name.trim()
        return if (n.startsWith("L") && n.endsWith(";")) n
        else "L" + n.replace('.', '/') + ";"
    }

    fun toDotted(descriptor: String): String = DexParser.descriptorToDotted(descriptor)
}

/**
 * jadx-core 反射引擎。只用 jadx 公開 API：
 * JadxArgs.setInputFiles / setShowInconsistentCode / setDeobfuscationOn /
 * setSkipResources / setThreadsCount、JadxDecompiler.load / getClasses /
 * getErrorsCount、JavaClass.getFullName / getCode。
 * 每個 setter 都容錯：jadx 版本不同缺方法時跳過該選項，不整體失敗。
 */
object JadxEngine : DecompilerEngine {
    const val NAME = "jadx"
    private const val DECOMPILER_CLASS = "jadx.api.JadxDecompiler"
    private const val ARGS_CLASS = "jadx.api.JadxArgs"

    override val name: String = NAME

    override fun isAvailable(): Boolean = try {
        Class.forName(DECOMPILER_CLASS)
        Class.forName(ARGS_CLASS)
        true
    } catch (_: Throwable) {
        false
    }

    override fun openSession(inputs: List<File>, options: DecompileOptions): DecompileSession {
        if (!isAvailable()) {
            throw DecompileException(
                "jadx-core 不在執行期 classpath（compileOnly 宣告未打包），" +
                    "請改用 SmaliSkeletonEngine 或把依賴改 implementation",
            )
        }
        if (inputs.isEmpty()) throw DecompileException("沒有反編譯輸入檔")
        inputs.forEach {
            if (!it.isFile) throw DecompileException("輸入檔不存在：${it.path}")
        }
        return try {
            val argsClass = Class.forName(ARGS_CLASS)
            val args = argsClass.getDeclaredConstructor().newInstance()
            call(args, "setInputFiles", listOf(inputs), List::class.java)
            callOptional(args, "setShowInconsistentCode", options.showInconsistentCode)
            callOptional(args, "setDeobfuscationOn", options.deobfuscation)
            callOptional(args, "setSkipResources", options.skipResources)
            if (options.threads > 0) callOptional(args, "setThreadsCount", options.threads)

            val decompilerClass = Class.forName(DECOMPILER_CLASS)
            val decompiler = decompilerClass
                .getDeclaredConstructor(argsClass).newInstance(args)
            call(decompiler, "load")
            JadxSession(decompiler)
        } catch (e: DecompileException) {
            throw e
        } catch (e: Throwable) {
            throw DecompileException("jadx 載入失敗：${rootMessage(e)}", unwrap(e))
        }
    }

    private class JadxSession(private val decompiler: Any) : DecompileSession {
        override val engineName: String = NAME

        // descriptor -> JavaClass 物件（反射持有，不 import jadx 型別）
        private val classesByDescriptor: Map<String, Any> by lazy {
            val list = call(decompiler, "getClasses") as? List<*> ?: emptyList<Any>()
            list.filterNotNull().associateBy { cls ->
                val full = call(cls, "getFullName") as? String ?: ""
                ClassNames.toDescriptor(full)
            }
        }

        override fun classDescriptors(): List<String> =
            classesByDescriptor.keys.sorted()

        override fun decompileClass(descriptorOrName: String): DecompiledClass {
            val descriptor = ClassNames.toDescriptor(descriptorOrName)
            val cls = classesByDescriptor[descriptor]
                ?: throw DecompileException("jadx 找不到類別：$descriptorOrName")
            val code = try {
                call(cls, "getCode") as? String
            } catch (e: Throwable) {
                throw DecompileException(
                    "jadx 反編譯 $descriptor 失敗：${rootMessage(e)}", unwrap(e),
                )
            } ?: throw DecompileException("jadx 對 $descriptor 回傳空程式碼")
            val warnings = mutableListOf<String>()
            val errors = (callOptional(decompiler, "getErrorsCount") as? Number)?.toInt() ?: 0
            if (errors > 0) warnings += "jadx 累計錯誤 $errors 處（程式碼可能含警告註解）"
            return DecompiledClass(
                descriptor = descriptor,
                dottedName = ClassNames.toDotted(descriptor),
                source = code,
                engineName = NAME,
                warnings = warnings,
            )
        }

        override fun close() {
            // JadxDecompiler 實作 Closeable；舊版沒有就略過。
            try {
                (decompiler as? AutoCloseable)?.close()
            } catch (_: Throwable) {
                // 關閉失敗不影響已取得的結果。
            }
        }
    }

    private fun call(target: Any, method: String, vararg args: Any?): Any? =
        call(target, method, args.toList(), null)

    private fun call(
        target: Any,
        method: String,
        args: List<Any?>,
        paramType: Class<*>?,
    ): Any? {
        val types = if (paramType != null) arrayOf(paramType)
        else args.map { arg ->
            when (arg) {
                is Boolean -> java.lang.Boolean.TYPE
                is Int -> Integer.TYPE
                else -> arg?.javaClass ?: Any::class.java
            }
        }.toTypedArray()
        val m = target.javaClass.getMethod(method, *types)
        return m.invoke(target, *args.toTypedArray())
    }

    /** 選配方法：不存在或失敗回 null，不拖垮整體。 */
    private fun callOptional(target: Any, method: String, vararg args: Any?): Any? =
        try {
            call(target, method, args.toList(), null)
        } catch (_: Throwable) {
            null
        }

    private fun unwrap(e: Throwable): Throwable =
        (e as? InvocationTargetException)?.targetException ?: e

    private fun rootMessage(e: Throwable): String =
        unwrap(e).message ?: unwrap(e).javaClass.simpleName
}

/**
 * 內建 fallback：DEX 結構解析 + Smali 宣告骨架。輸入可為 .dex 檔，
 * 或 APK（自動抽 classes*.dex entry 到暫存解析，不落地解壓整包）。
 */
object SmaliSkeletonEngine : DecompilerEngine {
    const val NAME = "smali-skeleton"
    override val name: String = NAME
    override fun isAvailable(): Boolean = true

    override fun openSession(inputs: List<File>, options: DecompileOptions): DecompileSession {
        if (inputs.isEmpty()) throw DecompileException("沒有反編譯輸入檔")
        val classes = linkedMapOf<String, DexClassInfo>()
        for (input in inputs) {
            if (!input.isFile) throw DecompileException("輸入檔不存在：${input.path}")
            val dexBytes: List<Pair<String, ByteArray>> = when {
                input.name.lowercase().endsWith(".dex") ->
                    listOf(input.name to input.readBytes())
                else -> extractDexEntries(input)
            }
            if (dexBytes.isEmpty()) {
                throw DecompileException("${input.name} 內找不到 classes*.dex")
            }
            for ((dexName, bytes) in dexBytes) {
                val info = try {
                    DexParser.parse(dexName, bytes)
                } catch (e: Exception) {
                    throw DecompileException("DEX 解析失敗 $dexName：${e.message}", e)
                }
                for (cls in info.classes) classes[cls.descriptor] = cls
            }
        }
        return object : DecompileSession {
            override val engineName: String = NAME
            override fun classDescriptors(): List<String> = classes.keys.sorted()
            override fun decompileClass(descriptorOrName: String): DecompiledClass {
                val descriptor = ClassNames.toDescriptor(descriptorOrName)
                val cls = classes[descriptor]
                    ?: throw DecompileException("找不到類別：$descriptorOrName")
                return DecompiledClass(
                    descriptor = descriptor,
                    dottedName = cls.dottedName,
                    source = DexParser.smaliSkeleton(cls),
                    engineName = NAME,
                    warnings = listOf(
                        "jadx 不可用，顯示 Smali 宣告骨架（方法本體未反編譯）",
                    ),
                )
            }
        }
    }

    private fun extractDexEntries(apk: File): List<Pair<String, ByteArray>> {
        val out = mutableListOf<Pair<String, ByteArray>>()
        java.util.zip.ZipFile(apk).use { zip ->
            val entries = zip.entries().toList()
                .filter { LoadedApk.DEX_NAME.matches(File(it.name).name) }
                .sortedBy { it.name }
            for (entry in entries) {
                // 單一 dex 上限 256MB，防異常檔案吃爆記憶體。
                if (entry.size > 256L * 1024 * 1024) {
                    throw DecompileException("${entry.name} 過大（${entry.size} bytes）")
                }
                out += File(entry.name).name to
                    zip.getInputStream(entry).use { it.readBytes() }
            }
        }
        return out
    }
}

object DecompilerFactory {
    /** jadx 可用就用 jadx，否則 fallback 骨架引擎。 */
    fun bestAvailable(): DecompilerEngine =
        if (JadxEngine.isAvailable()) JadxEngine else SmaliSkeletonEngine
}
