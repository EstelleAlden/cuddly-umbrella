package com.estelle.apkexplorer.core

/**
 * 全域搜尋核心：entry 名稱、文字 entry 內容、DEX 字串、類別／成員名稱。
 * 同步執行（呼叫端放 IO dispatcher），支援進度回報與取消旗標。
 */
object SearchEngine {

    fun search(
        apk: LoadedApk,
        dexFiles: List<DexFileInfo>,
        options: SearchOptions,
        isCancelled: () -> Boolean = { false },
        onProgress: ((done: Int, total: Int) -> Unit)? = null,
    ): List<SearchHit> {
        val query = options.query.trim()
        if (query.isEmpty()) return emptyList()
        val hits = mutableListOf<SearchHit>()
        fun full() = hits.size >= options.maxResults
        fun matches(text: String): Boolean =
            if (options.ignoreCase) text.contains(query, ignoreCase = true)
            else text.contains(query)

        if (options.searchEntryNames) {
            for (e in apk.entries) {
                if (full() || isCancelled()) return hits
                if (!e.isDirectory && matches(e.path)) {
                    hits += SearchHit(
                        SearchKind.ENTRY_NAME, e.name, e.path, entryPath = e.path,
                    )
                }
            }
        }

        if (options.searchClassesAndMembers) {
            for (dex in dexFiles) {
                for (cls in dex.classes) {
                    if (full() || isCancelled()) return hits
                    if (matches(cls.dottedName)) {
                        hits += SearchHit(
                            SearchKind.DEX_CLASS, cls.dottedName,
                            "${dex.dexName} · ${cls.methods.size} 方法 · ${cls.fields.size} 欄位",
                            classDescriptor = cls.descriptor, dexName = dex.dexName,
                        )
                    }
                    for (m in cls.methods) {
                        if (full()) return hits
                        if (matches(m.name)) {
                            hits += SearchHit(
                                SearchKind.DEX_METHOD,
                                "${cls.simpleName}.${m.name}${m.prettyDescriptor}",
                                cls.dottedName,
                                classDescriptor = cls.descriptor, dexName = dex.dexName,
                            )
                        }
                    }
                    for (f in cls.fields) {
                        if (full()) return hits
                        if (matches(f.name)) {
                            hits += SearchHit(
                                SearchKind.DEX_FIELD,
                                "${cls.simpleName}.${f.name}: ${f.prettyDescriptor}",
                                cls.dottedName,
                                classDescriptor = cls.descriptor, dexName = dex.dexName,
                            )
                        }
                    }
                }
            }
        }

        if (options.searchDexStrings) {
            for (dex in dexFiles) {
                for (s in dex.strings) {
                    if (full() || isCancelled()) return hits
                    if (s.length >= 2 && matches(s)) {
                        hits += SearchHit(
                            SearchKind.DEX_STRING,
                            s.take(120),
                            "${dex.dexName} 字串池",
                            dexName = dex.dexName,
                            snippet = s.take(300),
                        )
                    }
                }
            }
        }

        if (options.searchEntryText) {
            val textEntries = apk.entries.filter {
                !it.isDirectory && it.size in 1..options.maxEntryBytes &&
                    it.extension in ApkRepository.TEXT_EXTENSIONS
            }
            var totalRead = 0L
            for ((index, e) in textEntries.withIndex()) {
                if (full() || isCancelled()) return hits
                if (totalRead > options.maxTotalTextBytes) break
                onProgress?.invoke(index + 1, textEntries.size)
                val bytes = try {
                    ApkRepository.readEntry(apk, e.path, options.maxEntryBytes.toInt()).bytes
                } catch (ex: Exception) {
                    continue
                }
                totalRead += bytes.size
                // 依 BOM/宣告/Big5/GB18030/UTF-16 偵測解碼；二進位內容直接跳過，
                // 避免搜尋結果 snippet 出現 UTF-8 硬解的亂碼。
                val text = EncodingDetector.decodeTextOrNull(bytes)?.text ?: continue
                text.lineSequence().forEachIndexed { lineIdx, line ->
                    if (!full() && matches(line)) {
                        hits += SearchHit(
                            SearchKind.ENTRY_TEXT,
                            e.name,
                            "${e.path}:${lineIdx + 1}",
                            entryPath = e.path,
                            lineNumber = lineIdx + 1,
                            snippet = line.trim().take(300),
                        )
                    }
                }
            }
        }
        return hits
    }
}
