# ApkExplorer（APK 反編譯檔案總管）

進階級安卓 APK 反編譯工具，**像檔案總管一樣**操作：SD 全管理瀏覽、
點 APK 反編譯、長按選單（複製完整路徑/檔案名、屬性、壓縮/解壓、簽名…）。
核心純 Kotlin、無第三方解析依賴；UI 為 Views + Compose 設定頁，
`minSdk 26 / compileSdk 36`，Gradle 與簽名設定比照 cuddly-umbrella
（`ANDROID_` 前綴 secrets）。

## UI 分頁（2026-12-29 整合 UI zip 並補齊選項）

- **檔案**：SD 檔案總管（全部檔案存取授權入口、新增文件/資料夾、書籤、
  最近開啟、排序/隱藏檔設定、複製/移動貼上、長按全選單）。
- **APK**：APK 內目錄導航、Manifest、分析報告、全域搜尋、entry 預覽/
  匯出/編輯（文檔/Hex/SO 另存）、媒體資訊、arsc 字串、翻譯、中文解釋。
- **程式**：已安裝程式篩選/搜尋/排序、點選反編譯、抽取 APK（含 split）、詳情。
- **DEX**：類別搜尋、點類別反編譯並自動保存、Smali 骨架、欄位/方法、解釋；
  全部反編譯逐類別即時落檔。
- **媒體**：圖片/音訊/MP4 檔頭資訊 + Hex 預覽，點卡片開 entry 選單。
- **工具**：報告/Manifest 匯出、解壓、簽名提取/驗證/自定義簽名（密碼不保存）、
  重打包、arsc 字串、strings.xml 批次翻譯、文檔/Hex/SO 編輯器、即時翻譯
  （Google 預設/Bing/人工）、程式碼中文解釋、批次改名/解壓/壓縮、Root 狀態/瀏覽、
  App 資料備份匯出/匯入。
- **設定（Compose）**：檔案總管/翻譯引擎/簽名設定、書籤最近管理、備份、資料清除，
  全部即改即存到 App 私有目錄。

輸出檔案預設存 `Download/ApkExplorer`（無全檔案權限時存 App 外部目錄）。

## 功能

- **APK 解析**（`ApkRepository`）：SAF Uri 串流複製到 cache、ZIP entry 清單、
  檔案樹推導（`LoadedApk.childrenOf`）、大小上限的 entry 讀取、hex dump、
  文字/圖片判斷。不解壓到檔案系統，避免 Zip Slip。
- **Manifest**（`ManifestInfo` + `AxmlDecoder`）：PackageManager 結構化摘要
  （套件/版本/SDK/權限/四大元件/簽名證書 SHA-256），以及二進位 AXML
  還原成可讀 XML（UTF-8/UTF-16 string pool、型別化屬性值）。
  `resources.arsc` 字串池可抽取檢視。
- **DEX**（`DexParser`）：多 dex、string/type/proto/field/method 表、
  類別清單（父類別/介面/來源檔）、欄位與方法宣告、存取旗標、
  Smali 宣告骨架匯出。
- **搜尋**（`SearchEngine`）：entry 名稱、文字 entry 內容（行號+片段）、
  DEX 字串、類別/方法/欄位名稱；可取消、進度回報、結果上限。
- **SO 編輯**（`SoEditor` / `ElfParser`）：ELF 32/64、LE/BE 解析（header、
  program/section headers、`.dynsym`/`.symtab` 符號、`.dynamic` 的
  NEEDED/SONAME）、ASCII/UTF-16LE 字串列表、hex dump/搜尋/修補、
  同長度字串替換（較短 NUL 補齊、較長拒絕，不破壞檔案佈局）、匯出檔案。
- **文檔編輯器核心**（`TextDocument` / `EncodingDetector`）：編碼偵測
  （BOM、XML/HTML 宣告、UTF-8 驗證、UTF-16/32 候選評分、Big5/GB18030 評分；
  `decodeTextOrNull` 供解釋/翻譯/預覽/搜尋共用，二進位內容不硬解成文字）、行號模型
  （行編輯/插入/刪除、1-based 行號）、換行風格與結尾換行保留、
  搜尋取代（大小寫/全字/regex 群組參照）、undo/redo、原編碼存檔。
- **翻譯**（`TranslationService` / `GoogleTranslator` / `BingTranslator`）：
  即時翻譯預設 Google（gtx 公開端點）、可切 Bing（網頁端點，自動抓
  key/token 並快取、失效重抓）；長文自動分段、語言代碼對照
  （zh-TW↔zh-Hant 等）。人工翻譯：翻譯記憶（命中不打網路、人工譯文
  覆蓋機器結果、TSV 存讀）、詞彙表（術語保護/還原、漏用檢查、存讀）、
  手動編輯工作階段（逐筆編輯、進度、佔位符警告、匯出 strings.xml、
  寫回記憶）。strings 批次：解析/產出 Android strings.xml、跳過
  `translatable=false`、格式佔位符（%1$s、%d、{0}、HTML 標籤）保護還原、
  進度/取消。網路層 `HttpTransport` 可注入，測試不真連。
- **jadx 反編譯**（`Decompiler.kt`）：DEX bytecode 轉 Java 原始碼介面。
  `JadxEngine` 經反射呼叫 jadx-core（`io.github.skylot:jadx-core:1.5.0`，
  build.gradle.kts 以 compileOnly 宣告），核心不直接 import jadx 類別；
  執行期偵測不到 jadx 時自動退回 `SmaliSkeletonEngine`（Smali 宣告骨架）。
  選項：showInconsistentCode、deobfuscation、skipResources、threads。
  輸入可為 APK 或多個 .dex，類別以 descriptor 或點分名指定。
- **直接自動保存**（`AutoSave.kt`）：反編譯結果一產出就落檔。
  `DecompileService.decompileAll` 逐類別即時保存到專案 `src/<套件路徑>/`
  （原子寫入，中途取消/崩潰已完成的不丟）；`DecompileCache` 增量快取
  （輸入指紋+類別+選項+引擎為鍵，命中不重反編譯，LRU 淘汰）；
  `manifest.tsv` 索引讓指紋未變的類別整批跳過；專案狀態防抖自動保存
  + `.bak` 備份回復。
- **自定義簽名**（`Signing.kt` / `Pkcs7.kt`）：使用者自選 keystore
  （JKS/PKCS12/BKS，magic bytes 自動偵測或指定格式）、別名清單、
  store/key 密碼取私鑰；證書資訊（主體/發行者/序號/有效期/演算法/
  公鑰大小/SHA-256・SHA-1 指紋/自簽名/CA）。APK 簽名：v1（JAR）
  完整實作——MANIFEST.MF digest、.SF、PKCS#7 SignedData 手寫 DER
  （RSA/EC、SHA-256/SHA-1、72 bytes 折行、剝除舊簽名、保留壓縮方式），
  不依賴 BouncyCastle；v2/v3 為介面 `ApkV2V3SigningEngine`
  （預設不可用、要求時明確丟例外）+ APK Signing Block 偵測
  （v2/v3/v3.1 block id）。簽名驗證：entry digest、.SF 的 manifest/
  section digest、PKCS#7 messageDigest 與簽名、未涵蓋 entry、
  竄改偵測、簽名者證書清單。已用官方 apksigner/jarsigner 交叉驗證
  互通（我們簽的 apksigner 驗過、apksigner 簽的我們驗過）。
- **已安裝程式**（`InstalledApps`）：PackageManager 列表（全部/使用者/
  系統/已更新系統/停用篩選、名稱與套件名搜尋、名稱/套件/安裝時間/
  更新時間/大小排序）、單一查詢、base 與 split APK 路徑、大小、
  安裝來源、權限清單；抽取 APK（base 命名
  `<名稱>_<套件名>_<版本>.apk`、split 一併抽、原子寫入、進度/取消）。
  Android 11+ 列全部程式需 `QUERY_ALL_PACKAGES`（已宣告於 Manifest）。
- **檔案總管常用功能**（`FileOps`）：新增文件（可帶文字/二進位內容）/
  新增資料夾（名稱驗證、衝突政策 FAIL/OVERWRITE/SKIP/RENAME 自動編號）、
  複製/移動（遞迴、進度、取消、禁止複製進自己、跨裝置退回複製+刪除）、
  重新命名、遞迴刪除（拒刪根目錄、符號連結只刪連結）、列表
  （資料夾優先、隱藏檔、名稱/大小/時間/副檔名排序）、屬性
  （遞迴大小與檔案/資料夾數、權限、MIME 對照、文字報告）。
- **解壓縮/壓縮**（`ZipArchive`）：ZIP entry 列表、整包解壓
  （Zip Slip 路徑越界跳過並記錄、entry 數與總大小 zip bomb 上限、
  衝突政策、保留修改時間、進度/取消）、單一 entry 解出、多來源壓縮
  （檔案/資料夾混合、空資料夾保留、壓縮等級、includeRootFolder、
  同名自動編號、輸出在來源內自動略過、暫存檔原子換名）。
- **資源編輯**（`ResourceEditor`）：resources.arsc 字串池精確替換。
  遞迴走 chunk 樹只重建 string pool（UTF-8/UTF-16 皆可），其餘 chunk
  原樣複製；package 的 typeStrings/keyStrings 偏移自動修正，字串索引不變
  所以 type entry 參照不用動；style 資料保留。列池/全字串清單供檢視搜尋。
- **DEX / Smali 編輯**（`SmaliEditor.kt`）：`SmaliDocument` 單類別文件模型
  （.class/.super/.implements、欄位/方法區塊清單、方法替換/新增/刪除、
  基本語法檢查）；`SmaliAssemblerEngine` 組譯/反組譯介面，
  `ReflectiveSmaliEngine` 反射嘗試 smali/baksmali（com.android.tools.smali
  或 org.jf.*），沒打包時乾淨退回並明確報錯；`DexEditSession` 逐類別
  編輯、存 smali 資料夾、有引擎時組回新 dex。
- **APK 重打包一鍵流程**（`ApkRepacker`）：讀包 -> 取代/新增/刪除 entry、
  arsc 字串替換 -> 重新打包 -> 簽名 -> 自我驗證，階段回報與取消。
  保留原壓縮方式，resources.arsc 與 .so 強制 STORED，自寫 ZIP writer
  做 STORED 對齊（一般 4 bytes、.so 預設 4096 page 對齊，zipalign 效果），
  舊簽名剝除，暫存檔成功才換名。
- **圖片/音訊預覽資訊**（`MediaInfo`）：只解析檔頭/metadata 不解碼。
  PNG/JPEG（含 EXIF 方向）/GIF/WebP/BMP 尺寸與動畫判斷；
  MP3（ID3v2 標題/演出者/專輯、首幀 bitrate/取樣率、時長估算）、
  WAV/OGG Vorbis/FLAC/M4A 時長與取樣資訊。
- **十六進位編輯器**（`HexDocument`）：列檢視（偏移/hex/ASCII）、
  改 byte/nibble、覆寫/插入/刪除/填滿、hex pattern 搜尋（`??` 萬用）
  與同長度取代、修改區間追蹤、undo/redo、原子存檔；整檔載入上限 256MB。
- **批次處理**（`BatchProcessor`）：通用批次執行器（進度/取消/失敗續跑
  或中止/彙總），批次改名樣板（{name}/{ext}/{index:03}）、批次解壓/壓縮、
  批次 APK 簽名、批次 arsc 替換重打包、批次刪除。
- **書籤/最近開啟**（`BookmarkStore`）：書籤（自訂名、釘選、去重）、
  最近開啟（去重移到最前、次數累計、上限裁剪、清不存在的），
  TSV 持久化原子寫入，壞行跳過。
- **Root 檔案存取**（`RootAccess`）：su 偵測與授權確認、root 指令執行
  （逾時/exit code/stderr）、列表（ls -la 解析）、讀寫 bytes（base64）、
  複製/移動/刪除（拒刪系統一級目錄）/mkdir/chmod/chown、抽取到一般路徑；
  路徑 shell 引號跳脫，執行器可注入方便測試。
- **程式碼解釋**（`CodeExplainer`）：選取 Java/Kotlin/Smali 片段產生中文說明。
  規則型引擎（不連網）：逐行偵測網路請求、檔案操作、加密、反射、Intent、
  權限、動態載入、程序執行、資料庫、WebView、裝置資訊、反除錯與混淆特徵，
  抽出網址/權限名/演算法等關鍵細節寫進解釋；彙總風險提示（含組合風險，
  如網路+動態載入＝疑似下載程式碼執行）與混淆程度評分（0–100 附原因）；
  `explain(code, language, startLine)` 回傳結構化結果，`toText()` 產生全文說明。
- **App 資料保存**（`AppDataStore`）：設定、書籤、最近開啟、翻譯記憶、
  詞彙表、簽名設定、專案狀態統一存 App 私有目錄
  （`context.filesDir/apkexplorer/`：settings.json / signing.json /
  bookmarks.tsv / translation-memory.tsv / glossary.tsv / projects.json /
  backups/）。簽名設定只存 keystore 路徑/別名/選項，**密碼絕不落檔**；
  整包備份匯出/匯入 JSON（REPLACE 清空套用、MERGE 合併；匯入時混入的
  密碼類欄位一律剔除並警告），原子寫入，單檔損壞退回預設不崩。
- **簽名提取**（`SignatureExtractor`）：從 APK 提取簽名證書與指紋
  （SHA-256/SHA-1/MD5，冒號格式與純 hex），來源涵蓋 v1 PKCS#7 內嵌證書
  與 v2/v3/v3.1 Signing Block signer 證書（長度前綴巢狀解析、隨機存取
  不整檔載入），同證書多方案以指紋去重合併；PKCS#7 區塊原檔匯出
  （CERT.RSA 等）、證書匯出 PEM（.pem）/DER（.cer）、PEM 編解碼、
  提取報告。只解析證書不做密碼學驗證（驗證見 `ApkSignatureVerifier`）。
- **長按選單/屬性**（`FileAttributes` / `LongPressMenu`）：屬性模型含
  可複製欄位（檔案名、完整路徑、所在目錄、主檔名、副檔名、大小、
  修改時間、MD5/SHA-256 選算），完整路徑與檔案名一鍵複製；
  剪貼簿介面 `Clipboard`（Android 實作 `AndroidClipboard`、測試用
  `InMemoryClipboard`）；APK 內 entry 虛擬路徑屬性（`<apk>!/<entry>`）；
  長按選單依類型產生（APK 加反編譯/提取簽名/簽名/安裝、ZIP 加解壓、
  SO/文字加對應編輯，複製路徑/檔名/屬性永遠在列）。
- **匯出**：單檔、資料夾/整包重新打包 ZIP、解碼 Manifest、
  Smali 骨架、文字分析報告（`ApkAnalyzer.buildReport`），全部串流寫出。

## 用法（之後 UI 呼叫方式）

```kotlin
// IO dispatcher 上執行
val analysis = ApkAnalyzer.analyzeUri(context, uri) { stage -> /* 進度 */ }
val rootNodes = analysis.apk.childrenOf("")
val hits = SearchEngine.search(analysis.apk, analysis.dexFiles, SearchOptions("關鍵字"))
ApkRepository.exportEntry(analysis.apk, "classes.dex", outputStream)
```

## 誠實範圍

- DEX 結構解析本身是宣告骨架；方法本體還原靠 jadx 引擎。
  jadx-core 是桌面 JVM 函式庫，目前 compileOnly 宣告、**未打包進 APK**，
  裝置上預設走 Smali 骨架 fallback。要在裝置上真的跑 jadx，需把
  compileOnly 改 implementation 並實機驗證相容性與體積；
  本機無 jadx 快取，反射呼叫路徑只驗證了「不可用時乾淨退回」，
  未真跑 jadx 反編譯。
- 資源編輯只換 arsc 字串池內容，不增刪資源、不改 type/config/entry
  結構；資源參照顯示仍為 `@res/0x........`，未做 arsc 完整對照表。
- smali/baksmali 未打包進 APK：裝置上只能編輯與檢查 smali 文字、
  存成資料夾，組譯回 dex 需加入 smali 依賴並實機驗證；反射呼叫
  路徑本機只驗證了「不可用時乾淨退回」。
- 重打包不做資源編譯（aapt2）、不改 AndroidManifest 結構；
  簽名仍只有 v1 真簽（見下），純 v1 包 targetSdk>=30 在 Android 11+
  裝不上。STORED 對齊由自寫 writer 保證，簽名步驟重寫 ZIP 後
  對齊可能遺失（Signing 警告會提醒）。
- Root 存取需裝置已 root 且使用者授權 su；不自動 remount 系統分割區。
- 媒體預覽只給資訊不解碼；MP3 時長為 CBR 近似，VBR 會偏差。
- 只分析使用者自己選取的檔案；不做簽名繞過、去廣告或破解。
- 自定義簽名目前只有 v1 真簽；v2/v3 是介面 + 區塊偵測，未接 apksig
  前簽不出 v2/v3，驗證也只偵測 v2/v3 存在、不做密碼學驗證。
  targetSdk >= 30 的 APK 在 Android 11+ 必須有 v2+ 才能安裝，純 v1
  只適合舊 targetSdk 或分析。簽名重寫 ZIP 不做 zipalign，STORED
  entry 對齊可能遺失（結果 warnings 會提醒）。
- KeyStore 格式依環境 provider：Android 內建 PKCS12/BKS、不支援 JKS；
  桌面 JVM 內建 JKS/PKCS12、BKS 需 BouncyCastle。載入失敗會指出原因。
  PKCS12 的 key 密碼慣例上與 store 密碼相同。
- Google/Bing 翻譯用的是公開網頁非官方端點，免金鑰但可能改版/限流；
  解析失敗丟 `TranslationException`，可切引擎或改人工翻譯。
  strings 批次只處理 `<string>`，string-array/plurals 未涵蓋。
- 程式碼解釋是規則型表面特徵比對，不做語意/資料流分析；
  刻意偽裝或重度混淆的程式碼可能漏判，風險提示是提醒人工複查，
  不是惡意判定。

## 簽名（CI）

GitHub Secrets（比照 cuddly-umbrella 的 `ANDROID_` 前綴）：
`ANDROID_KEYSTORE_BASE64`、`ANDROID_KEYSTORE_PASSWORD`、
`ANDROID_KEY_ALIAS`、`ANDROID_KEY_PASSWORD`。
無 keystore 時本機用 debug 簽名，CI 有 secrets 時用正式簽名。

## 測試

`app/src/test/.../CoreTest.kt`：合成 DEX/AXML 解析、descriptor 轉換、檔案樹。
`SoTextTest.kt`：合成 ELF64 解析、SO 字串/hex 編輯匯出、編碼偵測、文檔搜尋取代/undo。
`TranslationTest.kt`：假 transport 驗 Google/Bing URL 組裝與回應解析（不真連）、
翻譯記憶/詞彙表存讀、strings.xml 解析產出、佔位符保護、批次與人工工作階段。
`DecompilerTest.kt`：jadx 反射隔離退回、Smali 骨架引擎、增量快取往返/淘汰、
自動保存落檔與增量跳過、輸入變動指紋失效、專案狀態防抖與 .bak 回復。
`FileOpsTest.kt`：新增文件/資料夾與名稱驗證、複製/移動/改名/刪除與
衝突政策、列表排序與屬性統計、ZIP 壓縮/解壓往返（含中文檔名、空資料夾）、
Zip Slip 與 zip bomb 上限、壓縮自我包含略過、已安裝程式篩選/排序/搜尋
與 APK 抽取命名/複製（純邏輯，PackageManager 部分待實機驗證）。
`SigningTest.kt`：keytool 產生 PKCS12/JKS/EC 金鑰庫載入與自動偵測、
錯密碼/別名、BKS 往返（有 BouncyCastle 時）、v1 簽名後驗證、
舊簽名剝除、長 entry 名稱折行、竄改偵測、未簽名 APK、
v2 要求無引擎時丟例外且不留輸出、簽名區塊偵測。
`AdvancedCoreTest.kt`：合成 arsc 字串替換（含 package 偏移修正）、
十六進位編輯/萬用搜尋/取代/undo、PNG/WAV/MP3 檔頭資訊、
重打包（arsc 替換、STORED 強制、.so 4096 對齊、舊簽名剝除）、
批次改名與取消、書籤/最近開啟持久化與 prune、
Root 假執行器（ls 解析、base64 讀檔、引號跳脫、拒刪系統目錄）、
Smali 文件解析/方法編輯/檢查與無引擎報錯。
`CodeExplainerTest.kt`：Java/Kotlin/Smali 語言偵測、逐行中文解釋
（網址/權限/演算法抽取、弱加密指出）、風險彙總與組合風險、
混淆評分、行號偏移與全文輸出。
`AppDataTest.kt`：私有目錄佈局與跨實例持久化、預設值、簽名不存密碼
（含匯入剔除）、備份匯出/匯入 REPLACE 與 MERGE、專案 touch/刪除、
損壞檔退回預設、無效備份拒絕、清空保留備份、JSON 跳脫往返。
`SignatureExtractorTest.kt`：keytool 產生金鑰簽 v1 後提取證書/指紋、
PKCS#7 區塊匯出再解析、證書 PEM/DER 匯出往返、合成 v2 Signing Block
證書提取與 v1 去重、未簽名/不存在/非 ZIP 處理。
`FileAttributesTest.kt`：完整路徑/檔案名一鍵複製、可複製欄位與校驗碼、
資料夾屬性、APK entry 虛擬路徑屬性、長按選單依類型產生、複製動作分派。
`EncodingDisplayTest.kt`：Big5/GB18030/UTF-16 與宣告編碼解碼後進中文解釋、
二進位 entry 攔截、截斷預覽不留 U+FFFD、雙重編碼亂碼修復、Big5 搜尋片段。
全套 84 項測試（Kotlin 2.0.20 + android-35 android.jar 本機編譯執行）。
