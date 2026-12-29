package com.estelle.apkexplorer.core

import android.content.Context
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.os.Build
import java.io.File
import java.security.MessageDigest

/**
 * 用系統 PackageManager 讀取未安裝 APK 的 Manifest 資訊。
 * 與 AxmlDecoder 互補：這裡是結構化摘要，那邊是原始 XML 全文。
 */
object ManifestInfo {

    @Suppress("DEPRECATION")
    fun load(context: Context, apkFile: File): PackageSummary? {
        val pm = context.packageManager
        var flags = PackageManager.GET_ACTIVITIES or
            PackageManager.GET_SERVICES or
            PackageManager.GET_RECEIVERS or
            PackageManager.GET_PROVIDERS or
            PackageManager.GET_PERMISSIONS or
            PackageManager.GET_META_DATA
        flags = flags or if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            PackageManager.GET_SIGNING_CERTIFICATES
        } else {
            PackageManager.GET_SIGNATURES
        }
        val info: PackageInfo = try {
            pm.getPackageArchiveInfo(apkFile.absolutePath, flags)
        } catch (e: Exception) {
            null
        } ?: return null

        val appInfo = info.applicationInfo
        var label: String? = null
        var minSdk = 0
        var targetSdk = 0
        if (appInfo != null) {
            appInfo.sourceDir = apkFile.absolutePath
            appInfo.publicSourceDir = apkFile.absolutePath
            label = try {
                pm.getApplicationLabel(appInfo).toString()
            } catch (e: Exception) {
                appInfo.nonLocalizedLabel?.toString()
            }
            minSdk = appInfo.minSdkVersion
            targetSdk = appInfo.targetSdkVersion
        }
        val versionCode = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            info.longVersionCode
        } else {
            info.versionCode.toLong()
        }
        return PackageSummary(
            packageName = info.packageName ?: "",
            appLabel = label,
            versionName = info.versionName,
            versionCode = versionCode,
            minSdk = minSdk,
            targetSdk = targetSdk,
            permissions = info.requestedPermissions?.toList()?.sorted() ?: emptyList(),
            activities = info.activities?.map {
                ComponentInfo(it.name, it.enabled, it.permission, it.processName)
            } ?: emptyList(),
            services = info.services?.map {
                ComponentInfo(it.name, it.enabled, it.permission, it.processName)
            } ?: emptyList(),
            receivers = info.receivers?.map {
                ComponentInfo(it.name, it.enabled, it.permission, it.processName)
            } ?: emptyList(),
            providers = info.providers?.map {
                ComponentInfo(it.name, it.enabled, it.readPermission, it.processName)
            } ?: emptyList(),
            signingCertSha256 = signingCerts(info),
        )
    }

    @Suppress("DEPRECATION")
    private fun signingCerts(info: PackageInfo): List<String> {
        val certs: List<ByteArray> = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            info.signingInfo?.apkContentsSigners?.map { it.toByteArray() } ?: emptyList()
        } else {
            info.signatures?.map { it.toByteArray() } ?: emptyList()
        }
        val digest = MessageDigest.getInstance("SHA-256")
        return certs.map { bytes ->
            digest.digest(bytes).joinToString(":") { String.format("%02X", it) }
        }
    }
}
