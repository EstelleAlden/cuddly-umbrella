package com.estelle.apkexplorer.core

import java.io.File
import java.util.Base64
import java.util.concurrent.TimeUnit

/**
 * Root 檔案存取介面核心（不含 UI）。
 *
 * - [ShellExecutor] 可注入：正式走 ProcessBuilder（su / sh），測試用假的。
 * - [RootAccess]：偵測 su、執行 root 指令（逾時、exit code、stdout/stderr）、
 *   root 檔案操作（列表/讀/寫/複製/刪除/chmod/mkdir），路徑一律 shell 引號跳脫。
 * - 讀寫二進位走 base64，避免 shell 弄壞 bytes。
 *
 * 誠實範圍：需要裝置已 root 且使用者在 su 管理器授權；沒授權時指令會失敗，
 * 回傳明確錯誤，不假裝成功。寫入系統分割區還需 remount，屬呼叫端責任，
 * 本核心不自動 remount（避免誤傷系統）。
 */
class RootException(message: String, cause: Throwable? = null) : Exception(message, cause)

data class ShellResult(
    val exitCode: Int,
    val stdout: String,
    val stderr: String,
    val timedOut: Boolean = false,
) {
    val success: Boolean get() = exitCode == 0 && !timedOut
}

interface ShellExecutor {
    /** 執行一條 shell 指令（已組好的字串），[asRoot] 時經 su。 */
    fun execute(command: String, asRoot: Boolean, timeoutMs: Long): ShellResult
}

/** ProcessBuilder 實作：root 走 `su -c`，一般走 `sh -c`。 */
class ProcessShellExecutor : ShellExecutor {
    override fun execute(command: String, asRoot: Boolean, timeoutMs: Long): ShellResult {
        val argv = if (asRoot) listOf("su", "-c", command) else listOf("sh", "-c", command)
        val process = try {
            ProcessBuilder(argv).redirectErrorStream(false).start()
        } catch (e: Exception) {
            return ShellResult(-1, "", "無法啟動 ${argv[0]}：${e.message}")
        }
        // 非同步讀取避免 pipe 塞滿死鎖
        var stdout = ""
        var stderr = ""
        val outThread = Thread {
            stdout = process.inputStream.readBytes().toString(Charsets.UTF_8)
        }.apply { isDaemon = true; start() }
        val errThread = Thread {
            stderr = process.errorStream.readBytes().toString(Charsets.UTF_8)
        }.apply { isDaemon = true; start() }
        val finished = process.waitFor(timeoutMs, TimeUnit.MILLISECONDS)
        if (!finished) {
            process.destroyForcibly()
            outThread.join(1000); errThread.join(1000)
            return ShellResult(-1, stdout, stderr, timedOut = true)
        }
        outThread.join(2000); errThread.join(2000)
        return ShellResult(process.exitValue(), stdout, stderr)
    }
}

class RootAccess(
    private val executor: ShellExecutor = ProcessShellExecutor(),
    private val defaultTimeoutMs: Long = 15_000,
) {
    /** su 是否存在（不保證已授權）。 */
    fun isSuAvailable(): Boolean {
        val result = executor.execute("command -v su", asRoot = false, timeoutMs = 5_000)
        if (result.success && result.stdout.isNotBlank()) return true
        return listOf(
            "/system/bin/su", "/system/xbin/su", "/sbin/su", "/su/bin/su",
        ).any { File(it).exists() }
    }

    /** 真的跑一次 root 指令確認授權（會跳 su 授權框，屬使用者決定）。 */
    fun checkRootGranted(timeoutMs: Long = defaultTimeoutMs): Boolean {
        val result = executor.execute("id -u", asRoot = true, timeoutMs = timeoutMs)
        return result.success && result.stdout.trim() == "0"
    }

    /** 執行 root 指令，失敗丟 [RootException]（含 stderr）。 */
    fun exec(command: String, timeoutMs: Long = defaultTimeoutMs): ShellResult {
        val result = executor.execute(command, asRoot = true, timeoutMs = timeoutMs)
        if (result.timedOut) throw RootException("root 指令逾時（${timeoutMs}ms）：$command")
        if (!result.success) {
            throw RootException(
                "root 指令失敗（exit=${result.exitCode}）：$command" +
                    if (result.stderr.isNotBlank()) "\n${result.stderr.trim()}" else "",
            )
        }
        return result
    }

    data class RootFileEntry(
        val name: String,
        val path: String,
        val isDirectory: Boolean,
        val sizeBytes: Long?,
        val permissions: String?,
        val isSymlink: Boolean,
        val linkTarget: String?,
    )

    /** 列目錄（ls -la 解析；解析不了的行跳過）。 */
    fun list(dirPath: String): List<RootFileEntry> {
        val result = exec("ls -la ${quote(dirPath)}")
        val entries = ArrayList<RootFileEntry>()
        for (line in result.stdout.lines()) {
            val entry = parseLsLine(line, dirPath) ?: continue
            if (entry.name == "." || entry.name == "..") continue
            entries += entry
        }
        return entries.sortedWith(
            compareByDescending<RootFileEntry> { it.isDirectory }
                .thenBy { it.name.lowercase() },
        )
    }

    private fun parseLsLine(line: String, dirPath: String): RootFileEntry? {
        // drwxr-xr-x 2 root root 4096 2026-01-01 00:00 name
        // -rw-r--r-- 1 root root 1234 2026-01-01 00:00 file.txt
        // lrwxrwxrwx 1 root root 11 2026-01-01 00:00 link -> /target
        val trimmed = line.trim()
        if (trimmed.isEmpty() || trimmed.startsWith("total")) return null
        val parts = trimmed.split(Regex("\\s+"))
        if (parts.size < 8) return null
        val perms = parts[0]
        if (perms.length < 10) return null
        // 日期欄位置找名稱起點（toybox/busybox 欄位數略有差異）
        val dateIndex = parts.indexOfFirst { Regex("""\d{4}-\d{2}-\d{2}""").matches(it) }
        if (dateIndex < 0 || dateIndex + 2 >= parts.size) return null
        var name = parts.drop(dateIndex + 2).joinToString(" ")
        var linkTarget: String? = null
        val arrow = name.indexOf(" -> ")
        if (arrow >= 0) {
            linkTarget = name.substring(arrow + 4)
            name = name.substring(0, arrow)
        }
        val base = dirPath.trimEnd('/')
        return RootFileEntry(
            name = name,
            path = "$base/$name",
            isDirectory = perms[0] == 'd',
            sizeBytes = parts.getOrNull(dateIndex - 1)?.toLongOrNull(),
            permissions = perms,
            isSymlink = perms[0] == 'l',
            linkTarget = linkTarget,
        )
    }

    fun exists(path: String): Boolean =
        executor.execute("test -e ${quote(path)}", asRoot = true, timeoutMs = defaultTimeoutMs)
            .success

    /** 讀檔 bytes（base64 傳輸，上限保護）。 */
    fun readBytes(path: String, maxBytes: Int = 64 * 1024 * 1024): ByteArray {
        val sizeResult = exec("stat -c %s ${quote(path)}")
        val size = sizeResult.stdout.trim().toLongOrNull()
        if (size != null && size > maxBytes) {
            throw RootException("檔案 $size bytes 超過 root 讀取上限 $maxBytes：$path")
        }
        val result = exec("base64 ${quote(path)}", timeoutMs = maxOf(defaultTimeoutMs, 60_000))
        val cleaned = result.stdout.replace(Regex("\\s"), "")
        return try {
            Base64.getDecoder().decode(cleaned)
        } catch (e: IllegalArgumentException) {
            throw RootException("root 讀檔 base64 解碼失敗：$path", e)
        }
    }

    /** 寫檔 bytes（base64 經 stdin 概念以 echo 管線送入，避免引號問題）。 */
    fun writeBytes(path: String, bytes: ByteArray) {
        val encoded = Base64.getEncoder().encodeToString(bytes)
        // 分段 echo 避免單一指令過長（shell 參數上限）
        val chunks = encoded.chunked(8192)
        val tmpPath = "$path.apkexplorer-tmp"
        exec("rm -f ${quote(tmpPath)}")
        for ((index, chunk) in chunks.withIndex()) {
            val redirect = if (index == 0) ">" else ">>"
            exec("printf %s ${quote(chunk)} $redirect ${quote(tmpPath + ".b64")}")
        }
        exec("base64 -d ${quote(tmpPath + ".b64")} > ${quote(tmpPath)}")
        exec("rm -f ${quote(tmpPath + ".b64")}")
        exec("mv ${quote(tmpPath)} ${quote(path)}")
    }

    fun copy(sourcePath: String, destPath: String) {
        exec("cp -a ${quote(sourcePath)} ${quote(destPath)}")
    }

    fun move(sourcePath: String, destPath: String) {
        exec("mv ${quote(sourcePath)} ${quote(destPath)}")
    }

    /** 刪除（遞迴）；拒刪根目錄與一級系統目錄，避免災難。 */
    fun delete(path: String) {
        val normalized = path.trimEnd('/').ifEmpty { "/" }
        val protectedPaths = setOf(
            "/", "/system", "/data", "/vendor", "/product", "/odm", "/proc", "/sys", "/dev",
        )
        if (normalized in protectedPaths) {
            throw RootException("拒絕刪除受保護路徑：$normalized")
        }
        exec("rm -rf ${quote(normalized)}")
    }

    fun mkdirs(path: String) {
        exec("mkdir -p ${quote(path)}")
    }

    /** chmod 八進位模式，如 "755" / "644"。 */
    fun chmod(path: String, mode: String) {
        require(Regex("[0-7]{3,4}").matches(mode)) { "chmod 模式需 3~4 位八進位：$mode" }
        exec("chmod $mode ${quote(path)}")
    }

    fun chown(path: String, owner: String, group: String? = null) {
        require(Regex("[A-Za-z0-9_.-]+").matches(owner)) { "owner 不合法：$owner" }
        val spec = if (group != null) {
            require(Regex("[A-Za-z0-9_.-]+").matches(group)) { "group 不合法：$group" }
            "$owner:$group"
        } else owner
        exec("chown $spec ${quote(path)}")
    }

    /** 把 root 路徑複製到一般可存取位置（抽取系統 app 等），並放寬權限。 */
    fun pullToFile(rootPath: String, destFile: File) {
        destFile.parentFile?.mkdirs()
        exec("cp ${quote(rootPath)} ${quote(destFile.absolutePath)}")
        exec("chmod 644 ${quote(destFile.absolutePath)}")
    }

    companion object {
        /** POSIX shell 單引號跳脫。 */
        fun quote(value: String): String =
            "'" + value.replace("'", "'\\''") + "'"
    }
}
