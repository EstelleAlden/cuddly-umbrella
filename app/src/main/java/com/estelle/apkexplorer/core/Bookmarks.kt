package com.estelle.apkexplorer.core

import java.io.File

/**
 * 書籤 / 最近開啟核心（不含 UI）：檔案總管的常用位置與歷史。
 *
 * - 書籤：自訂名稱、釘選排序、路徑去重。
 * - 最近開啟：自動記錄、去重移到最前、上限裁剪、可清不存在的。
 * - 持久化：TSV 檔（跳脫 tab/換行），原子寫入；格式壞行跳過不崩。
 * 時間來源可注入，方便測試。
 */
class BookmarkStore(
    private val storageFile: File,
    private val maxRecent: Int = 50,
    private val nowMillis: () -> Long = System::currentTimeMillis,
) {
    data class Bookmark(
        val path: String,
        val name: String,
        val pinned: Boolean,
        val addedAtMillis: Long,
    ) {
        val file: File get() = File(path)
        val exists: Boolean get() = file.exists()
    }

    data class RecentItem(
        val path: String,
        val openedAtMillis: Long,
        val openCount: Int,
    ) {
        val file: File get() = File(path)
        val name: String get() = file.name
        val exists: Boolean get() = file.exists()
    }

    private val bookmarks = ArrayList<Bookmark>()
    private val recents = ArrayList<RecentItem>()

    init {
        load()
    }

    // ------------------------------------------------------------ 書籤

    /** 新增或更新書籤（同路徑更新名稱/釘選）。 */
    @Synchronized
    fun addBookmark(path: String, name: String? = null, pinned: Boolean = false): Bookmark {
        val normalized = normalize(path)
        val existing = bookmarks.firstOrNull { it.path == normalized }
        val bookmark = Bookmark(
            path = normalized,
            name = name?.takeIf { it.isNotBlank() } ?: existing?.name ?: File(normalized).name,
            pinned = pinned || (existing?.pinned ?: false),
            addedAtMillis = existing?.addedAtMillis ?: nowMillis(),
        )
        bookmarks.removeAll { it.path == normalized }
        bookmarks += bookmark
        save()
        return bookmark
    }

    @Synchronized
    fun removeBookmark(path: String): Boolean {
        val removed = bookmarks.removeAll { it.path == normalize(path) }
        if (removed) save()
        return removed
    }

    @Synchronized
    fun setPinned(path: String, pinned: Boolean): Boolean {
        val index = bookmarks.indexOfFirst { it.path == normalize(path) }
        if (index < 0) return false
        bookmarks[index] = bookmarks[index].copy(pinned = pinned)
        save()
        return true
    }

    fun isBookmarked(path: String): Boolean =
        bookmarks.any { it.path == normalize(path) }

    /** 釘選優先，其餘依加入時間新到舊。 */
    @Synchronized
    fun bookmarks(): List<Bookmark> = bookmarks.sortedWith(
        compareByDescending<Bookmark> { it.pinned }
            .thenByDescending { it.addedAtMillis },
    )

    // ------------------------------------------------------------ 最近開啟

    /** 記錄一次開啟：已存在則移到最前並累計次數。 */
    @Synchronized
    fun recordOpened(path: String): RecentItem {
        val normalized = normalize(path)
        val existing = recents.firstOrNull { it.path == normalized }
        recents.removeAll { it.path == normalized }
        val item = RecentItem(
            path = normalized,
            openedAtMillis = nowMillis(),
            openCount = (existing?.openCount ?: 0) + 1,
        )
        recents.add(0, item)
        while (recents.size > maxRecent) recents.removeAt(recents.lastIndex)
        save()
        return item
    }

    @Synchronized
    fun recents(limit: Int = maxRecent): List<RecentItem> = recents.take(limit)

    @Synchronized
    fun removeRecent(path: String): Boolean {
        val removed = recents.removeAll { it.path == normalize(path) }
        if (removed) save()
        return removed
    }

    @Synchronized
    fun clearRecents() {
        recents.clear()
        save()
    }

    /** 清掉路徑已不存在的書籤與最近開啟，回傳清掉數量。 */
    @Synchronized
    fun pruneMissing(): Int {
        val before = bookmarks.size + recents.size
        bookmarks.removeAll { !File(it.path).exists() }
        recents.removeAll { !File(it.path).exists() }
        val removed = before - (bookmarks.size + recents.size)
        if (removed > 0) save()
        return removed
    }

    /** 整批取代書籤與最近開啟（備份匯入用），路徑去重、最近開啟裁到上限。 */
    @Synchronized
    fun replaceAll(newBookmarks: List<Bookmark>, newRecents: List<RecentItem>) {
        bookmarks.clear()
        bookmarks += newBookmarks.distinctBy { normalize(it.path) }
            .map { it.copy(path = normalize(it.path)) }
        recents.clear()
        recents += newRecents.distinctBy { normalize(it.path) }
            .map { it.copy(path = normalize(it.path)) }
            .sortedByDescending { it.openedAtMillis }
            .take(maxRecent)
        save()
    }

    // ------------------------------------------------------------ 持久化

    private fun normalize(path: String): String =
        File(path).absolutePath.replace('\\', '/')

    @Synchronized
    private fun save() {
        storageFile.parentFile?.mkdirs()
        val sb = StringBuilder()
        sb.appendLine("# ApkExplorer bookmarks v1")
        for (b in bookmarks) {
            sb.appendLine(
                listOf(
                    "B", escape(b.path), escape(b.name),
                    if (b.pinned) "1" else "0", b.addedAtMillis.toString(),
                ).joinToString("\t"),
            )
        }
        for (r in recents) {
            sb.appendLine(
                listOf(
                    "R", escape(r.path),
                    r.openedAtMillis.toString(), r.openCount.toString(),
                ).joinToString("\t"),
            )
        }
        val tmp = File(storageFile.parentFile, storageFile.name + ".tmp")
        tmp.writeText(sb.toString(), Charsets.UTF_8)
        if (storageFile.exists()) storageFile.delete()
        if (!tmp.renameTo(storageFile)) {
            tmp.copyTo(storageFile, overwrite = true)
            tmp.delete()
        }
    }

    private fun load() {
        if (!storageFile.isFile) return
        try {
            storageFile.readLines(Charsets.UTF_8).forEach { line ->
                if (line.isBlank() || line.startsWith("#")) return@forEach
                val parts = line.split('\t')
                try {
                    when (parts.getOrNull(0)) {
                        "B" -> if (parts.size >= 5) {
                            bookmarks += Bookmark(
                                path = unescape(parts[1]),
                                name = unescape(parts[2]),
                                pinned = parts[3] == "1",
                                addedAtMillis = parts[4].toLong(),
                            )
                        }
                        "R" -> if (parts.size >= 4) {
                            recents += RecentItem(
                                path = unescape(parts[1]),
                                openedAtMillis = parts[2].toLong(),
                                openCount = parts[3].toInt(),
                            )
                        }
                    }
                } catch (e: Exception) {
                    // 壞行跳過，不讓整個書籤檔失效
                }
            }
        } catch (e: Exception) {
            // 讀不到就當空的，之後 save 會重寫
        }
        while (recents.size > maxRecent) recents.removeAt(recents.lastIndex)
    }

    private fun escape(s: String): String = s
        .replace("\\", "\\\\").replace("\t", "\\t")
        .replace("\n", "\\n").replace("\r", "\\r")

    private fun unescape(s: String): String {
        val sb = StringBuilder()
        var i = 0
        while (i < s.length) {
            if (s[i] == '\\' && i + 1 < s.length) {
                when (s[i + 1]) {
                    't' -> sb.append('\t')
                    'n' -> sb.append('\n')
                    'r' -> sb.append('\r')
                    '\\' -> sb.append('\\')
                    else -> sb.append(s[i + 1])
                }
                i += 2
            } else {
                sb.append(s[i]); i++
            }
        }
        return sb.toString()
    }
}
