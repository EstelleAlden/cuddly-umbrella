plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("org.jetbrains.kotlin.plugin.compose")
}
android {
    namespace = "com.estelle.apkexplorer"
    compileSdk = 36
    defaultConfig {
        applicationId = "com.estelle.apkexplorer"
        minSdk = 26
        targetSdk = 36
        versionCode = 1000 + (System.getenv("GITHUB_RUN_NUMBER")?.toIntOrNull() ?: 0)
        versionName = "1.0." + (System.getenv("GITHUB_RUN_NUMBER") ?: "0")
    }
    signingConfigs {
        create("release") {
            val ks = System.getenv("KEYSTORE_PATH")
            if (!ks.isNullOrBlank()) {
                storeFile = file(ks)
                storePassword = System.getenv("KEYSTORE_PASSWORD")
                keyAlias = System.getenv("KEY_ALIAS")
                keyPassword = System.getenv("KEY_PASSWORD")
            }
        }
    }
    buildTypes {
        val hasReleaseKey = !System.getenv("KEYSTORE_PATH").isNullOrBlank()
        release {
            isMinifyEnabled = false
            signingConfig = if (hasReleaseKey) signingConfigs.getByName("release")
                            else signingConfigs.getByName("debug")
        }
        debug {
            signingConfig = if (hasReleaseKey) signingConfigs.getByName("release")
                            else signingConfigs.getByName("debug")
        }
    }
    compileOptions { sourceCompatibility = JavaVersion.VERSION_17; targetCompatibility = JavaVersion.VERSION_17 }
    buildFeatures { compose = true }
    kotlin { compilerOptions { jvmTarget = org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17 } }
}
dependencies {
    implementation(platform("androidx.compose:compose-bom:2025.01.01"))
    implementation("androidx.activity:activity-compose:1.10.0")
    implementation("androidx.compose.material3:material3")
    implementation("androidx.compose.material:material-icons-extended-android")
    implementation("androidx.compose.ui:ui")
    implementation("androidx.core:core-ktx:1.15.0")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.10.2")
    // jadx DEX bytecode 反編譯引擎。核心經反射呼叫（Decompiler.kt 的
    // JadxEngine），不直接 import jadx 類別，所以用 compileOnly 宣告：
    // 編譯期有依賴、APK 預設不打包，執行期偵測不到就自動退回
    // SmaliSkeletonEngine。要在裝置上真的跑 jadx，把 compileOnly 改
    // implementation 並實機驗證（jadx-core 是桌面 JVM 函式庫，
    // Android 相容性與體積需實測）。
    compileOnly("io.github.skylot:jadx-core:1.5.0")
    testImplementation("junit:junit:4.13.2")
}
