package com.estelle.apkexplorer.core

import java.io.ByteArrayInputStream
import java.io.File
import java.security.MessageDigest
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate
import java.util.Base64
import java.util.Locale
import java.util.zip.ZipFile

/**
 * 簽名提取核心（不含 UI）：從 APK 提取簽名證書、指紋，匯出 PKCS#7
 * 區塊與證書檔案。
 *
 * 來源涵蓋三種簽名方案：
 * - v1（JAR）：META-INF 下 .RSA/.EC/.DSA 的 PKCS#7 SignedData 內嵌證書，
 *   區塊檔本身可原樣匯出。
 * - v2 / v3 / v3.1：APK Signing Block 內 signer 的 signed data 證書序列
 *   （長度前綴巢狀結構，只解析證書，不做密碼學驗證）。
 * 同一證書出現在多個方案時以 SHA-256 指紋去重，來源方案合併記錄。
 */

enum class SignatureScheme { V1, V2, V3, V3_1 }

enum class CertificateExportFormat(val extension: String) {
    PEM("pem"),
    DER("cer"),
}

/** 一張提取出的簽名證書。 */
class ExtractedCertificate(
    val info: CertificateInfo,
    /** X.509 DER 編碼原 bytes。 */
    val derBytes: ByteArray,
    /** 出現在哪些簽名方案。 */
    val schemes: Set<SignatureScheme>,
    /** v1 來源 entry 名稱（如 META-INF/CERT.RSA）；只有 v2/v3 時為 null。 */
    val sourceEntry: String?,
) {
    /** SHA-256 指紋（冒號分隔大寫，如 AA:BB:…）。 */
    val sha256Fingerprint: String get() = info.sha256Fingerprint
    val sha1Fingerprint: String get() = info.sha1Fingerprint
    val md5Fingerprint: String get() = CertificateInfo.fingerprint(derBytes, "MD5")

    /** 無分隔小寫 hex（比對/檔名用）。 */
    fun fingerprintHex(algorithm: String = "SHA-256"): String =
        MessageDigest.getInstance(algorithm).digest(derBytes)
            .joinToString("") { "%02x".format(it.toInt() and 0xFF) }

    fun toPem(): String = SignatureExtractor.pemEncode(derBytes)

    override fun equals(other: Any?): Boolean =
        other is ExtractedCertificate && other.sha256Fingerprint == sha256Fingerprint

    override fun hashCode(): Int = sha256Fingerprint.hashCode()
}

/** v1 PKCS#7 簽名區塊檔（META-INF 下 .RSA 等原 bytes）。 */
class Pkcs7Block(
    val entryName: String,
    val bytes: ByteArray,
    /** 區塊內嵌證書的 SHA-256 指紋清單。 */
    val certificateFingerprints: List<String>,
) {
    /** signer 名稱（CERT.RSA -> CERT）。 */
    val signerName: String get() =
        entryName.substringAfterLast('/').substringBeforeLast('.')
}

/** 一個 APK 的簽名提取結果。 */
data class ExtractedSignature(
    val apkName: String,
    val certificates: List<ExtractedCertificate>,
    val pkcs7Blocks: List<Pkcs7Block>,
    val signingBlock: SigningBlockInfo,
    val warnings: List<String> = emptyList(),
) {
    val isSigned: Boolean get() = certificates.isNotEmpty()

    /** 主要簽名者（第一張證書），未簽名時 null。 */
    val primaryCertificate: ExtractedCertificate? get() = certificates.firstOrNull()

    fun toReport(): String = buildString {
        appendLine("APK: $apkName")
        appendLine(
            "簽名方案: " + listOfNotNull(
                if (pkcs7Blocks.isNotEmpty()) "v1" else null,
                if (signingBlock.hasV2) "v2" else null,
                if (signingBlock.hasV3) "v3" else null,
                if (signingBlock.hasV31) "v3.1" else null,
            ).ifEmpty { listOf("無") }.joinToString(", "),
        )
        appendLine("證書數量: ${certificates.size}")
        certificates.forEachIndexed { index, cert ->
            appendLine()
            appendLine("--- 證書 ${index + 1}（${cert.schemes.joinToString(", ")}）---")
            appendLine(cert.info.toReport())
            appendLine("MD5 指紋: ${cert.md5Fingerprint}")
            cert.sourceEntry?.let { appendLine("來源: $it") }
        }
        if (pkcs7Blocks.isNotEmpty()) {
            appendLine()
            appendLine("PKCS#7 區塊: " + pkcs7Blocks.joinToString(", ") {
                "${it.entryName} (${it.bytes.size} bytes)"
            })
        }
        warnings.forEach { appendLine("警告: $it") }
    }.trimEnd()
}

object SignatureExtractor {

    private val PKCS7_EXTENSIONS = listOf(".RSA", ".EC", ".DSA")

    /**
     * 提取 APK 全部簽名證書與 PKCS#7 區塊。
     * 單一區塊解析失敗記警告繼續，不整體失敗；APK 不存在/不是 ZIP 才丟例外。
     */
    fun extract(apk: File): ExtractedSignature {
        if (!apk.isFile) throw SigningException("APK 不存在: ${apk.path}")
        val warnings = mutableListOf<String>()
        val certsByFingerprint = LinkedHashMap<String, ExtractedCertificate>()
        val blocks = ArrayList<Pkcs7Block>()

        fun addCert(cert: X509Certificate, scheme: SignatureScheme, sourceEntry: String?) {
            val info = CertificateInfo.from(cert)
            val existing = certsByFingerprint[info.sha256Fingerprint]
            certsByFingerprint[info.sha256Fingerprint] = if (existing == null) {
                ExtractedCertificate(info, cert.encoded, setOf(scheme), sourceEntry)
            } else {
                ExtractedCertificate(
                    existing.info, existing.derBytes,
                    existing.schemes + scheme,
                    existing.sourceEntry ?: sourceEntry,
                )
            }
        }

        // ---- v1：META-INF PKCS#7 區塊
        try {
            ZipFile(apk).use { zip ->
                for (entry in zip.entries()) {
                    val upper = entry.name.uppercase(Locale.US)
                    val isBlock = upper.startsWith("META-INF/") &&
                        '/' !in upper.substring(9) &&
                        PKCS7_EXTENSIONS.any { upper.endsWith(it) }
                    if (!isBlock) continue
                    val bytes = zip.getInputStream(entry).readBytes()
                    try {
                        val parsed = Pkcs7.parse(bytes)
                        parsed.certificates.forEach { addCert(it, SignatureScheme.V1, entry.name) }
                        blocks += Pkcs7Block(
                            entryName = entry.name,
                            bytes = bytes,
                            certificateFingerprints = parsed.certificates.map {
                                CertificateInfo.from(it).sha256Fingerprint
                            },
                        )
                    } catch (e: Exception) {
                        warnings += "${entry.name} PKCS#7 解析失敗: ${e.message}"
                    }
                }
            }
        } catch (e: SigningException) {
            throw e
        } catch (e: Exception) {
            throw SigningException("無法開啟 APK（不是有效 ZIP？）: ${e.message}", e)
        }

        // ---- v2/v3/v3.1：APK Signing Block 證書
        val signingBlock = ApkSigningBlock.inspect(apk)
        if (signingBlock.present) {
            for ((scheme, blockId) in listOf(
                SignatureScheme.V2 to ApkSigningBlock.ID_V2,
                SignatureScheme.V3 to ApkSigningBlock.ID_V3,
                SignatureScheme.V3_1 to ApkSigningBlock.ID_V3_1,
            )) {
                if (blockId !in signingBlock.blockIds) continue
                try {
                    val value = readSigningBlockValue(apk, blockId)
                    if (value == null) {
                        warnings += "$scheme 簽名區塊讀取失敗"
                        continue
                    }
                    parseSignerCertificates(value, scheme).forEach { addCert(it, scheme, null) }
                } catch (e: Exception) {
                    warnings += "$scheme 證書解析失敗: ${e.message}"
                }
            }
        }

        if (certsByFingerprint.isEmpty()) {
            warnings += "未找到任何簽名證書（未簽名或簽名方案不支援解析）"
        }
        return ExtractedSignature(
            apkName = apk.name,
            certificates = certsByFingerprint.values.toList(),
            pkcs7Blocks = blocks,
            signingBlock = signingBlock,
            warnings = warnings,
        )
    }

    /** 只取證書清單的便利入口。 */
    fun certificates(apk: File): List<ExtractedCertificate> = extract(apk).certificates

    // ------------------------------------------------------------ 匯出

    /**
     * 匯出全部 PKCS#7 區塊到目錄（原檔名，如 CERT.RSA）。
     * 回傳寫出的檔案；無 v1 區塊時回空清單。
     */
    fun exportPkcs7Blocks(apk: File, outputDir: File): List<File> {
        val extracted = extract(apk)
        outputDir.mkdirs()
        return extracted.pkcs7Blocks.map { block ->
            val target = File(outputDir, File(block.entryName).name)
            writeAtomically(target, block.bytes)
            target
        }
    }

    /**
     * 匯出全部證書到目錄，檔名 signer-<序號>-<SHA256前8碼>.<副檔名>。
     * PEM 為文字（-----BEGIN CERTIFICATE-----），DER 為 .cer 二進位。
     */
    fun exportCertificates(
        apk: File,
        outputDir: File,
        format: CertificateExportFormat = CertificateExportFormat.PEM,
    ): List<File> {
        val extracted = extract(apk)
        outputDir.mkdirs()
        return extracted.certificates.mapIndexed { index, cert ->
            val name = "signer-${index + 1}-${cert.fingerprintHex().take(8)}.${format.extension}"
            val target = File(outputDir, name)
            exportCertificate(cert, target, format)
            target
        }
    }

    /** 匯出單張證書到指定檔案。 */
    fun exportCertificate(
        cert: ExtractedCertificate,
        target: File,
        format: CertificateExportFormat = CertificateExportFormat.PEM,
    ): File {
        val bytes = when (format) {
            CertificateExportFormat.PEM -> cert.toPem().toByteArray(Charsets.US_ASCII)
            CertificateExportFormat.DER -> cert.derBytes
        }
        writeAtomically(target, bytes)
        return target
    }

    /** DER -> PEM（64 字元折行）。 */
    fun pemEncode(derBytes: ByteArray): String {
        val base64 = Base64.getMimeEncoder(64, "\n".toByteArray(Charsets.US_ASCII))
            .encodeToString(derBytes)
        return "-----BEGIN CERTIFICATE-----\n$base64\n-----END CERTIFICATE-----\n"
    }

    /** PEM -> DER（匯入/比對用，容忍多餘空白與標頭行）。 */
    fun pemDecode(pem: String): ByteArray {
        val body = pem.lineSequence()
            .map { it.trim() }
            .filter { it.isNotEmpty() && !it.startsWith("-----") && ':' !in it }
            .joinToString("")
        if (body.isEmpty()) throw SigningException("PEM 內容為空")
        return try {
            Base64.getDecoder().decode(body)
        } catch (e: IllegalArgumentException) {
            throw SigningException("PEM Base64 解碼失敗: ${e.message}", e)
        }
    }

    // ------------------------------------------------------------ Signing Block 解析

    /** 讀出指定 id 的 Signing Block pair value（不含長度/id），隨機存取不整檔載入。 */
    private fun readSigningBlockValue(apk: File, wantedId: Int): ByteArray? {
        java.io.RandomAccessFile(apk, "r").use { raf ->
            val cdOffset = findCentralDirectoryOffset(raf) ?: return null
            if (cdOffset < 24 || cdOffset > raf.length()) return null
            val footer = ByteArray(24)
            raf.seek(cdOffset - 24)
            raf.readFully(footer)
            val magic = "APK Sig Block 42".toByteArray(Charsets.US_ASCII)
            if (!footer.copyOfRange(8, 24).contentEquals(magic)) return null
            val blockSize = readLongLE(footer, 0)
            val blockStart = cdOffset - (blockSize + 8)
            if (blockStart < 0) return null

            var pos = blockStart + 8
            val pairsEnd = cdOffset - 24
            val head = ByteArray(12)
            while (pos + 12 <= pairsEnd) {
                raf.seek(pos)
                raf.readFully(head)
                val pairLength = readLongLE(head, 0)
                if (pairLength < 4 || pos + 8 + pairLength > pairsEnd) break
                val id = readIntLE(head, 8)
                if (id == wantedId) {
                    val valueLength = pairLength - 4
                    if (valueLength > MAX_SIGNING_BLOCK_VALUE) {
                        throw SigningException("$wantedId 簽名區塊過大: $valueLength bytes")
                    }
                    val value = ByteArray(valueLength.toInt())
                    raf.seek(pos + 12)
                    raf.readFully(value)
                    return value
                }
                pos += 8 + pairLength
            }
            return null
        }
    }

    private fun findCentralDirectoryOffset(raf: java.io.RandomAccessFile): Long? {
        val length = raf.length()
        val scanSize = minOf(length, 22 + 65535).toInt()
        if (scanSize < 22) return null
        val tail = ByteArray(scanSize)
        raf.seek(length - scanSize)
        raf.readFully(tail)
        for (i in scanSize - 22 downTo 0) {
            if (tail[i] == 0x50.toByte() && tail[i + 1] == 0x4B.toByte() &&
                tail[i + 2] == 0x05.toByte() && tail[i + 3] == 0x06.toByte()
            ) {
                val commentLength = readShortLE(tail, i + 20)
                if (i + 22 + commentLength == scanSize) {
                    return readIntLE(tail, i + 16).toLong() and 0xFFFFFFFFL
                }
            }
        }
        return null
    }

    private const val MAX_SIGNING_BLOCK_VALUE = 64L * 1024 * 1024

    /**
     * 解析 v2/v3 signer 序列中的證書。
     * 結構（全部 uint32 LE 長度前綴）：
     * signer[] -> signer -> signedData / signatures / publicKey
     * signedData -> digests / certificates[] / (v3: minSdk, maxSdk) / additionalAttrs
     * certificates[] 每筆是一張 X.509 DER。
     */
    private fun parseSignerCertificates(value: ByteArray, scheme: SignatureScheme): List<X509Certificate> {
        val certs = ArrayList<X509Certificate>()
        val cf = CertificateFactory.getInstance("X.509")
        val signers = LengthPrefixedReader(value)
        while (signers.hasRemaining()) {
            val signer = LengthPrefixedReader(signers.next())
            val signedData = LengthPrefixedReader(signer.next())
            signedData.next() // digests
            val certificates = LengthPrefixedReader(signedData.next())
            while (certificates.hasRemaining()) {
                val der = certificates.next()
                val cert = cf.generateCertificate(ByteArrayInputStream(der)) as X509Certificate
                certs += cert
            }
            // v3 的 min/max SDK 與 additional attrs、signer 的 signatures/publicKey 不需解析
        }
        return certs
    }

    /** uint32 LE 長度前綴序列讀取器，邊界檢查。 */
    private class LengthPrefixedReader(private val bytes: ByteArray) {
        private var pos = 0

        fun hasRemaining(): Boolean = pos < bytes.size

        fun next(): ByteArray {
            if (pos + 4 > bytes.size) throw SigningException("Signing Block 長度前綴截斷")
            val length = readIntLE(bytes, pos).toLong() and 0xFFFFFFFFL
            pos += 4
            if (length > bytes.size - pos) {
                throw SigningException("Signing Block 欄位長度 $length 超出範圍")
            }
            val out = bytes.copyOfRange(pos, pos + length.toInt())
            pos += length.toInt()
            return out
        }
    }

    private fun writeAtomically(file: File, bytes: ByteArray) {
        file.parentFile?.mkdirs()
        val tmp = File(file.parentFile, file.name + ".tmp")
        tmp.writeBytes(bytes)
        if (file.exists()) file.delete()
        if (!tmp.renameTo(file)) {
            tmp.copyTo(file, overwrite = true)
            tmp.delete()
        }
    }

    private fun readShortLE(b: ByteArray, off: Int): Int =
        (b[off].toInt() and 0xFF) or ((b[off + 1].toInt() and 0xFF) shl 8)

    private fun readIntLE(b: ByteArray, off: Int): Int =
        (b[off].toInt() and 0xFF) or ((b[off + 1].toInt() and 0xFF) shl 8) or
            ((b[off + 2].toInt() and 0xFF) shl 16) or ((b[off + 3].toInt() and 0xFF) shl 24)

    private fun readLongLE(b: ByteArray, off: Int): Long =
        (readIntLE(b, off).toLong() and 0xFFFFFFFFL) or
            (readIntLE(b, off + 4).toLong() shl 32)
}
