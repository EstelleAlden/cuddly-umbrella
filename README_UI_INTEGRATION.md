# ApkExplorer Android UI 整合說明

這包 UI 依照 `EstelleAlden/cuddly-umbrella`（commit `f957305`）的真實核心 API 撰寫，**零 Jetpack Compose、零新增第三方依賴**，直接相容原專案 `minSdk 26 / compileSdk 36` 與 `kotlinx-coroutines-android:1.10.2`。

## 步驟
1. 將 `app/src/main/java/com/estelle/apkexplorer/ui/*.kt` 複製到原專案對應路徑。
2. 將 `colors_apkexplorer.xml` 放到 `app/src/main/res/values/`。
3. 在 `app/src/main/AndroidManifest.xml` 的 `<application>` 內加入：
```xml
<activity
    android:name=".ui.MainActivity"
    android:exported="true">
    <intent-filter>
        <action android:name="android.intent.action.MAIN" />
        <category android:name="android.intent.category.LAUNCHER" />
    </intent-filter>
</activity>
```

## 誠實範圍提醒（與原 repo README 一致）
- `MediaInfo.kt` 目前只解析檔頭、不解碼像素或音訊，且僅有 `IMAGE / AUDIO / UNKNOWN` 三類（`mp42/isom` 暫列為 `AUDIO`，只讀 `mvhd` 時長）。
- 若要顯示完整視訊資訊（寬高、fps、avc1/hvc1/opus 編碼、縮圖），建議對本機檔案額外接 Android 內建 `MediaMetadataRetriever` 並擴充 `Kind.VIDEO`。
- `jadx-core` 與 `smali/baksmali` 尚未打包進 APK，反編譯與 Smali 組譯預設退回骨架模式。
- `Signing.kt` 目前僅支援 v1 (JAR) 真簽，v2/v3 需接 `apksig` 才能在 Android 11+ 安裝 `targetSdk >= 30` APK。
