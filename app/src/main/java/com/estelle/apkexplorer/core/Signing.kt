package com.estelle.apkexplorer.core

import java.io.ByteArrayInputStream
import java.io.File
import java.io.InputStream
import java.io.RandomAccessFile
import java.security.KeyStore
import java.security.KeyStoreException
import java.security.MessageDigest
import java.security.NoSuchAlgorithmException
import java.security.PrivateKey
import java.security.cert.X509Certificate
import java.security.interfaces.ECPublicKey
import java.security.interfaces.RSAPublicKey
import java.util.Base64
import java.util.Date
import java.util.Locale
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream

/**
 * 自定義簽名核心：使用者自選 keystore（JKS/PKCS12/BKS）+ 別名/密碼，
 * 對 APK 做 v1（JAR）簽名、偵測 v2/v3 簽名區塊、驗證簽名、讀證書資訊。
 *
 * 範圍誠實說明：
 * - v1 簽名是完整實作（MANIFEST.MF/.SF/PKCS#7 手寫 DER，見 Pkcs7.kt），
 *   不依賴 BouncyCastle，Android 與桌面 JVM 都能跑。
 * - v2/v3 目前只有介面（[ApkV2V3SigningEngine]）與簽名區塊偵測，
 *   預設引擎不可用；要真的簽 v2/v3 需接 apksig 函式庫再實作介面。
 *   注意：targetSdk >= 30 的 APK 在 Android 11+ 必須有 v2+ 簽名才能安裝，
 *   純 v1 簽名只適合舊 targetSdk 或分析用途。
 * - KeyStore 格式支援依執行環境 provider：Android 內建 PKCS12/BKS、
 *   不支援 JKS；桌面 JVM 內建 JKS/PKCS12、BKS 需 BouncyCastle。
 *   載入失敗會明確指出是哪種情況，不會默默換格式。
 * - 簽名重寫 ZIP，不做 zipalign：STORED entry 的對齊可能遺失，
 *   結果 warnings 會提醒。
 */

class SigningException(message: String, cause: Throwable? = null) :
    Exception(message, cause)

enum class KeyStoreFormat(val jcaType: String) {
    JKS("JKS"),
    JCEKS("JCEKS"),
    PKCS12("PKCS12"),
    BKS("BKS"),
}

enum class SigningDigest(
    val jcaName: String,
    /** MANIFEST.MF / .SF 裡的屬性名前綴，如 SHA-256-Digest。 */
    val manifestAttribute: String,
    val oid: String,
) {
    SHA256("SHA-256", "SHA-256-Digest", Oids.SHA256),
    SHA1("SHA-1", "SHA1-Digest", Oids.SHA1),
    ;

    companion object {
        fun fromOid(oid: String): SigningDigest? = values().firstOrNull { it.oid == oid }
    }
}

// ---------------------------------------------------------------- 證書資訊

data class CertificateInfo(
    val subject: String,
    val issuer: String,
    val serialNumberHex: String,
    val notBeforeMillis: Long,
    val notAfterMillis: Long,
    val signatureAlgorithm: String,
    val publicKeyAlgorithm: String,
    val publicKeySizeBits: Int?,
    val sha256Fingerprint: String,
    val sha1Fingerprint: String,
    val selfSigned: Boolean,
    val isCa: Boolean,
    val version: Int,
) {
    fun isValidAt(timeMillis: Long): Boolean =
        timeMillis in notBeforeMillis..notAfterMillis

    fun isExpired(nowMillis: Long = System.currentTimeMillis()): Boolean =
        nowMillis > notAfterMillis

    fun toReport(): String = buildString {
        appendLine("主體: $subject")
        appendLine("發行者: $issuer")
        appendLine("序號: $serialNumberHex")
        appendLine("有效期: ${Date(notBeforeMillis)} ~ ${Date(notAfterMillis)}")
        appendLine("簽名演算法: $signatureAlgorithm")
        appendLine(
            "公鑰: $publicKeyAlgorithm" +
                (publicKeySizeBits?.let { " $it bits" } ?: ""),
        )
        appendLine("SHA-256 指紋: $sha256Fingerprint")
        appendLine("SHA-1 指紋: $sha1Fingerprint")
        appendLine("自簽名: $selfSigned, CA: $isCa, 版本: v$version")
    }.trimEnd()

    companion object {
        fun from(cert: X509Certificate): CertificateInfo {
            val encoded = cert.encoded
            val keySize = when (val key = cert.publicKey) {
                is RSAPublicKey -> key.modulus.bitLength()
                is ECPublicKey -> key.params?.order?.bitLength()
                else -> null
            }
            val selfSigned = cert.subjectX500Principal == cert.issuerX500Principal &&
                try {
                    cert.verify(cert.publicKey)
                    true
                } catch (e: Exception) {
                    false
                }
            return CertificateInfo(
                subject = cert.subjectX500Principal.name,
                issuer = cert.issuerX500Principal.name,
                serialNumberHex = cert.serialNumber.toString(16).uppercase(Locale.US),
                notBeforeMillis = cert.notBefore.time,
                notAfterMillis = cert.notAfter.time,
                signatureAlgorithm = cert.sigAlgName,
                publicKeyAlgorithm = cert.publicKey.algorithm,
                publicKeySizeBits = keySize,
                sha256Fingerprint = fingerprint(encoded, "SHA-256"),
                sha1Fingerprint = fingerprint(encoded, "SHA-1"),
                selfSigned = selfSigned,
                isCa = cert.basicConstraints >= 0,
                version = cert.version,
            )
        }

        fun fingerprint(encoded: ByteArray, algorithm: String): String =
            MessageDigest.getInstance(algorithm).digest(encoded)
                .joinToString(":") { "%02X".format(it.toInt() and 0xFF) }
    }
}

// ---------------------------------------------------------------- KeyStore

data class KeyStoreEntryInfo(
    val alias: String,
    val isKeyEntry: Boolean,
    val isCertificateEntry: Boolean,
    val certificate: CertificateInfo?,
)

/** 已載入的 keystore。密碼不保留在物件裡，取私鑰時再傳入。 */
class LoadedKeyStore internal constructor(
    val format: KeyStoreFormat,
    private val keyStore: KeyStore,
) {
    fun aliases(): List<String> = keyStore.aliases().toList().sorted()

    fun entries(): List<KeyStoreEntryInfo> = aliases().map { alias ->
        KeyStoreEntryInfo(
            alias = alias,
            isKeyEntry = keyStore.isKeyEntry(alias),
            isCertificateEntry = keyStore.isCertificateEntry(alias),
            certificate = certificate(alias)?.let { CertificateInfo.from(it) },
        )
    }

    fun certificate(alias: String): X509Certificate? =
        keyStore.getCertificate(alias) as? X509Certificate

    fun certificateChain(alias: String): List<X509Certificate> {
        val chain = keyStore.getCertificateChain(alias)
        if (!chain.isNullOrEmpty()) {
            return chain.filterIsInstance<X509Certificate>()
        }
        return listOfNotNull(certificate(alias))
    }

    /**
     * 以 [keyPassword] 取出別名的私鑰與證書鏈。
     * key 密碼與 store 密碼相同時，UI 把同一個密碼傳進來即可。
     * 注意 PKCS12 慣例上 key 密碼與 store 密碼相同（keytool 產生的
     * PKCS12 即如此，不同的 key 密碼會被忽略）；JKS/BKS 可不同。
     */
    fun loadKey(alias: String, keyPassword: CharArray): SigningKey {
        if (!keyStore.containsAlias(alias)) {
            throw SigningException("keystore 內無別名: $alias（現有: ${aliases()}）")
        }
        if (!keyStore.isKeyEntry(alias)) {
            throw SigningException("別名 $alias 不是私鑰 entry，無法簽名")
        }
        val key = try {
            keyStore.getKey(alias, keyPassword)
        } catch (e: Exception) {
            throw SigningException("取出私鑰失敗（key 密碼錯誤？）: ${e.message}", e)
        } ?: throw SigningException("別名 $alias 取不到私鑰")
        val privateKey = key as? PrivateKey
            ?: throw SigningException("別名 $alias 不是 PrivateKey（${key.algorithm}）")
        val chain = certificateChain(alias)
        if (chain.isEmpty()) {
            throw SigningException("別名 $alias 無證書鏈，無法簽名")
        }
        return SigningKey(alias, privateKey, chain)
    }
}

class SigningKey(
    val alias: String,
    val privateKey: PrivateKey,
    val certificateChain: List<X509Certificate>,
) {
    val certificate: X509Certificate get() = certificateChain[0]
    val certificateInfo: CertificateInfo get() = CertificateInfo.from(certificate)

    /** PKCS#7 區塊檔副檔名：RSA 用 .RSA、EC 用 .EC。 */
    val signatureBlockExtension: String
        get() = when (privateKey.algorithm.uppercase(Locale.US)) {
            "RSA" -> "RSA"
            "EC" -> "EC"
            "DSA" -> "DSA"
            else -> "RSA"
        }
}

object KeyStoreLoader {

    /**
     * 載入 keystore。[format] 為 null 時依 magic bytes 自動偵測，
     * 偵測不出來就依序試 PKCS12、BKS、JKS。
     * 呼叫端負責在用完後清除 [storePassword]。
     */
    fun load(
        bytes: ByteArray,
        storePassword: CharArray,
        format: KeyStoreFormat? = null,
    ): LoadedKeyStore {
        if (bytes.isEmpty()) throw SigningException("keystore 檔案為空")
        val candidates = when {
            format != null -> listOf(format)
            else -> {
                val detected = detectFormat(bytes)
                if (detected != null) {
                    listOf(detected)
                } else {
                    listOf(KeyStoreFormat.PKCS12, KeyStoreFormat.BKS, KeyStoreFormat.JKS)
                }
            }
        }
        val errors = ArrayList<String>()
        for (candidate in candidates) {
            try {
                val ks = newKeyStore(candidate)
                ks.load(ByteArrayInputStream(bytes), storePassword)
                return LoadedKeyStore(candidate, ks)
            } catch (e: SigningException) {
                errors.add("${candidate.name}: ${e.message}")
                // 指定格式或已偵測出格式時不換其他格式亂試
                if (candidates.size == 1) throw e
            } catch (e: Exception) {
                errors.add("${candidate.name}: ${e.message}")
                if (candidates.size == 1) {
                    throw SigningException(
                        "載入 ${candidate.name} keystore 失敗（密碼錯誤或檔案損壞）: ${e.message}",
                        e,
                    )
                }
            }
        }
        throw SigningException(
            "無法載入 keystore（格式不明或密碼錯誤）: " + errors.joinToString("; "),
        )
    }

    fun load(
        file: File,
        storePassword: CharArray,
        format: KeyStoreFormat? = null,
    ): LoadedKeyStore {
        if (!file.isFile) throw SigningException("keystore 檔案不存在: ${file.path}")
        return load(file.readBytes(), storePassword, format)
    }

    /** 依 magic bytes 偵測格式，偵測不出回 null（BKS 無固定 magic）。 */
    fun detectFormat(bytes: ByteArray): KeyStoreFormat? {
        if (bytes.size < 4) return null
        val magic = ((bytes[0].toInt() and 0xFF) shl 24) or
            ((bytes[1].toInt() and 0xFF) shl 16) or
            ((bytes[2].toInt() and 0xFF) shl 8) or
            (bytes[3].toInt() and 0xFF)
        return when {
            magic == 0xFEEDFEED.toInt() -> KeyStoreFormat.JKS
            magic == 0xCECECECE.toInt() -> KeyStoreFormat.JCEKS
            bytes[0] == 0x30.toByte() -> KeyStoreFormat.PKCS12 // DER SEQUENCE
            else -> null
        }
    }

    private fun newKeyStore(format: KeyStoreFormat): KeyStore = try {
        KeyStore.getInstance(format.jcaType)
    } catch (e: KeyStoreException) {
        throw SigningException(providerHint(format), e)
    } catch (e: NoSuchAlgorithmException) {
        throw SigningException(providerHint(format), e)
    }

    private fun providerHint(format: KeyStoreFormat): String = when (format) {
        KeyStoreFormat.JKS, KeyStoreFormat.JCEKS ->
            "此環境無 ${format.name} provider（Android 內建不支援 JKS，" +
                "請先轉成 PKCS12 或 BKS 再選）"
        KeyStoreFormat.BKS ->
            "此環境無 BKS provider（Android 內建支援 BKS，" +
                "桌面 JVM 需 BouncyCastle）"
        KeyStoreFormat.PKCS12 -> "此環境無 PKCS12 provider"
    }
}

// ------------------------------------------------------- v2/v3 介面與偵測

/**
 * APK Signature Scheme v2/v3 簽名引擎介面。
 * 之後接 apksig（com.android.tools.build:apksig）時實作此介面即可，
 * [ApkSignerCore] 會在 v1 簽完後把檔案交給引擎加簽名區塊。
 */
interface ApkV2V3SigningEngine {
    val name: String
    fun isAvailable(): Boolean

    /** 對已完成 v1 簽名的 [input] 加 v2/v3 簽名區塊，寫到 [output]。 */
    fun sign(input: File, output: File, key: SigningKey, v2: Boolean, v3: Boolean)
}

/** 預設引擎：尚未接 apksig，明確回報不可用，不假裝簽了。 */
object UnavailableV2V3Engine : ApkV2V3SigningEngine {
    override val name: String = "none"
    override fun isAvailable(): Boolean = false
    override fun sign(input: File, output: File, key: SigningKey, v2: Boolean, v3: Boolean) {
        throw SigningException(
            "v2/v3 簽名引擎未接上（需整合 apksig 函式庫），目前只能簽 v1",
        )
    }
}

data class SigningBlockInfo(
    val present: Boolean,
    val blockIds: List<Int>,
    val sizeBytes: Long,
) {
    val hasV2: Boolean get() = ApkSigningBlock.ID_V2 in blockIds
    val hasV3: Boolean get() = ApkSigningBlock.ID_V3 in blockIds
    val hasV31: Boolean get() = ApkSigningBlock.ID_V3_1 in blockIds
}

/** APK Signing Block 偵測（只讀結構，不驗證內容）。 */
object ApkSigningBlock {
    const val ID_V2 = 0x7109871a
    const val ID_V3 = 0xf05368c0.toInt()
    const val ID_V3_1 = 0x1b93ad61
    private val MAGIC = "APK Sig Block 42".toByteArray(Charsets.US_ASCII)

    fun inspect(apk: File): SigningBlockInfo {
        val absent = SigningBlockInfo(false, emptyList(), 0)
        if (!apk.isFile || apk.length() < 22) return absent
        RandomAccessFile(apk, "r").use { raf ->
            val cdOffset = findCentralDirectoryOffset(raf) ?: return absent
            if (cdOffset < 24) return absent
            val footer = ByteArray(24)
            raf.seek(cdOffset - 24)
            raf.readFully(footer)
            if (!footer.copyOfRange(8, 24).contentEquals(MAGIC)) return absent
            val blockSize = littleEndianLong(footer, 0)
            if (blockSize < 24 || blockSize + 8 > cdOffset) return absent
            val blockStart = cdOffset - (blockSize + 8)
            val head = ByteArray(8)
            raf.seek(blockStart)
            raf.readFully(head)
            if (littleEndianLong(head, 0) != blockSize) return absent

            val ids = ArrayList<Int>()
            var pos = blockStart + 8
            val pairsEnd = cdOffset - 24
            while (pos + 12 <= pairsEnd) {
                val pairHead = ByteArray(12)
                raf.seek(pos)
                raf.readFully(pairHead)
                val pairLength = littleEndianLong(pairHead, 0)
                if (pairLength < 4 || pos + 8 + pairLength > pairsEnd) break
                ids.add(littleEndianInt(pairHead, 8))
                pos += 8 + pairLength
            }
            return SigningBlockInfo(true, ids, blockSize + 8)
        }
    }

    private fun findCentralDirectoryOffset(raf: RandomAccessFile): Long? {
        val length = raf.length()
        val scanSize = minOf(length, 22 + 65535).toInt()
        val tail = ByteArray(scanSize)
        raf.seek(length - scanSize)
        raf.readFully(tail)
        // EOCD 簽名 0x06054b50，由尾端往前找
        for (i in scanSize - 22 downTo 0) {
            if (tail[i] == 0x50.toByte() && tail[i + 1] == 0x4B.toByte() &&
                tail[i + 2] == 0x05.toByte() && tail[i + 3] == 0x06.toByte()
            ) {
                val commentLength = littleEndianShort(tail, i + 20)
                if (i + 22 + commentLength == scanSize) {
                    return littleEndianInt(tail, i + 16).toLong() and 0xFFFFFFFFL
                }
            }
        }
        return null
    }

    private fun littleEndianShort(b: ByteArray, off: Int): Int =
        (b[off].toInt() and 0xFF) or ((b[off + 1].toInt() and 0xFF) shl 8)

    private fun littleEndianInt(b: ByteArray, off: Int): Int =
        (b[off].toInt() and 0xFF) or ((b[off + 1].toInt() and 0xFF) shl 8) or
            ((b[off + 2].toInt() and 0xFF) shl 16) or ((b[off + 3].toInt() and 0xFF) shl 24)

    private fun littleEndianLong(b: ByteArray, off: Int): Long =
        (littleEndianInt(b, off).toLong() and 0xFFFFFFFFL) or
            (littleEndianInt(b, off + 4).toLong() shl 32)
}

// ---------------------------------------------------------------- v1 簽名

data class SignOptions(
    val v1: Boolean = true,
    val v2: Boolean = false,
    val v3: Boolean = false,
    val digest: SigningDigest = SigningDigest.SHA256,
    /** .SF/.RSA 檔名主體，JAR 規格限大寫英數、底線、連字號，最多 8 字。 */
    val signerName: String = "CERT",
    val stripExistingSignatures: Boolean = true,
    val createdBy: String = "ApkExplorer",
)

data class SignResult(
    val outputFile: File,
    val schemesApplied: List<String>,
    val signerCertificate: CertificateInfo,
    val signedEntryCount: Int,
    val warnings: List<String>,
)

object ApkSignerCore {

    private val SIGNATURE_FILE = Regex(
        """META-INF/[^/]+\.(SF|RSA|DSA|EC)""", RegexOption.IGNORE_CASE,
    )

    fun isSignatureFile(name: String): Boolean =
        name.equals("META-INF/MANIFEST.MF", ignoreCase = true) ||
            SIGNATURE_FILE.matches(name)

    /**
     * 對 [input] APK 簽名寫到 [output]（不可同檔）。
     * v2/v3 需 [v2v3Engine] 可用，否則在寫任何檔案前就丟例外。
     */
    fun sign(
        input: File,
        output: File,
        key: SigningKey,
        options: SignOptions = SignOptions(),
        v2v3Engine: ApkV2V3SigningEngine = UnavailableV2V3Engine,
    ): SignResult {
        if (!input.isFile) throw SigningException("輸入 APK 不存在: ${input.path}")
        if (input.canonicalPath == output.canonicalPath) {
            throw SigningException("輸出不可與輸入同檔，請另存新檔")
        }
        if (!options.v1 && !options.v2 && !options.v3) {
            throw SigningException("至少要選一種簽名 scheme")
        }
        val signerName = options.signerName.uppercase(Locale.US)
        if (!Regex("""[A-Z0-9_-]{1,8}""").matches(signerName)) {
            throw SigningException("signerName 限大寫英數/底線/連字號、最多 8 字: $signerName")
        }
        val wantV2V3 = options.v2 || options.v3
        if (wantV2V3 && !v2v3Engine.isAvailable()) {
            throw SigningException(
                "要求 v2/v3 簽名但引擎不可用（${v2v3Engine.name}）；" +
                    "目前只能簽 v1，或先接 apksig 實作 ApkV2V3SigningEngine",
            )
        }
        output.parentFile?.mkdirs()

        val warnings = ArrayList<String>()
        val schemes = ArrayList<String>()
        val v1Temp = File.createTempFile("apkexplorer-v1-", ".apk", output.parentFile)
        try {
            val entryCount = signV1(input, v1Temp, key, options, signerName, warnings)
            if (options.v1) schemes.add("v1")
            if (wantV2V3) {
                val engineTemp =
                    File.createTempFile("apkexplorer-v2v3-", ".apk", output.parentFile)
                try {
                    v2v3Engine.sign(v1Temp, engineTemp, key, options.v2, options.v3)
                    moveReplacing(engineTemp, output)
                } finally {
                    engineTemp.delete()
                }
                if (options.v2) schemes.add("v2")
                if (options.v3) schemes.add("v3")
            } else {
                moveReplacing(v1Temp, output)
                warnings.add(
                    "僅 v1 簽名：targetSdk >= 30 的 APK 在 Android 11+ " +
                        "必須有 v2+ 簽名才能安裝",
                )
            }
            return SignResult(
                outputFile = output,
                schemesApplied = schemes,
                signerCertificate = key.certificateInfo,
                signedEntryCount = entryCount,
                warnings = warnings,
            )
        } finally {
            v1Temp.delete()
        }
    }

    private fun moveReplacing(from: File, to: File) {
        if (to.exists()) to.delete()
        if (!from.renameTo(to)) {
            from.copyTo(to, overwrite = true)
            from.delete()
        }
    }

    private fun signV1(
        input: File,
        output: File,
        key: SigningKey,
        options: SignOptions,
        signerName: String,
        warnings: MutableList<String>,
    ): Int {
        ZipFile(input).use { zip ->
            val entries = zip.entries().toList()
            val existingSig = entries.filter { isSignatureFile(it.name) }
            if (existingSig.isNotEmpty() && !options.stripExistingSignatures) {
                throw SigningException(
                    "APK 已有簽名檔 ${existingSig.map { it.name }}，" +
                        "請啟用 stripExistingSignatures 或先移除舊簽名",
                )
            }
            val toSign = entries.filter { !it.isDirectory && !isSignatureFile(it.name) }
            if (toSign.isEmpty()) throw SigningException("APK 內無可簽名的 entry")

            // 第一趟：算每個 entry 的 digest
            val digests = LinkedHashMap<String, String>()
            for (entry in toSign) {
                val md = MessageDigest.getInstance(options.digest.jcaName)
                zip.getInputStream(entry).use { stream -> pump(stream) { md.update(it) } }
                digests[entry.name] = Base64.getEncoder().encodeToString(md.digest())
            }

            val manifest = JarManifest.buildManifest(
                digests = digests,
                digest = options.digest,
                createdBy = options.createdBy,
                androidSignedSchemes = buildList {
                    if (options.v2) add(2)
                    if (options.v3) add(3)
                },
            )
            val sf = JarManifest.buildSignatureFile(manifest, options.digest, options.createdBy)
            val pkcs7 = Pkcs7.sign(sf, key.privateKey, key.certificateChain, options.digest)

            var hasStored = false
            ZipOutputStream(output.outputStream().buffered()).use { out ->
                writeEntry(out, "META-INF/MANIFEST.MF", manifest.bytes)
                writeEntry(out, "META-INF/$signerName.SF", sf)
                writeEntry(
                    out,
                    "META-INF/$signerName.${key.signatureBlockExtension}",
                    pkcs7,
                )
                // 第二趟：複製 entry，保留壓縮方式
                for (entry in entries) {
                    if (isSignatureFile(entry.name)) continue
                    val copy = ZipEntry(entry.name)
                    copy.time = entry.time
                    if (entry.method == ZipEntry.STORED) {
                        hasStored = true
                        copy.method = ZipEntry.STORED
                        copy.size = entry.size
                        copy.compressedSize = entry.size
                        copy.crc = entry.crc
                    } else {
                        copy.method = ZipEntry.DEFLATED
                    }
                    out.putNextEntry(copy)
                    if (!entry.isDirectory) {
                        zip.getInputStream(entry).use { it.copyTo(out) }
                    }
                    out.closeEntry()
                }
            }
            if (hasStored) {
                warnings.add(
                    "未做 zipalign：STORED entry（如 resources.arsc）對齊可能遺失，" +
                        "安裝前建議 zipalign -p 4",
                )
            }
            if (options.digest == SigningDigest.SHA1) {
                warnings.add("使用 SHA-1 digest（弱演算法，僅相容舊裝置）")
            }
            return toSign.size
        }
    }

    private fun writeEntry(out: ZipOutputStream, name: String, bytes: ByteArray) {
        val entry = ZipEntry(name)
        entry.method = ZipEntry.DEFLATED
        out.putNextEntry(entry)
        out.write(bytes)
        out.closeEntry()
    }

    internal fun pump(stream: InputStream, sink: (ByteArray) -> Unit) {
        val buffer = ByteArray(64 * 1024)
        while (true) {
            val read = stream.read(buffer)
            if (read < 0) break
            if (read == buffer.size) sink(buffer) else sink(buffer.copyOf(read))
        }
    }
}

// ------------------------------------------------------------- MANIFEST.MF

internal object JarManifest {

    class Section(
        val attributes: LinkedHashMap<String, String>,
        /** section 原始位元組（含結尾空行），.SF 的 section digest 用。 */
        val rawBytes: ByteArray,
    ) {
        val name: String? get() = attributes["Name"]
    }

    class Built(
        val bytes: ByteArray,
        val mainSection: Section,
        val entrySections: List<Section>,
    )

    fun buildManifest(
        digests: Map<String, String>,
        digest: SigningDigest,
        createdBy: String,
        androidSignedSchemes: List<Int>,
    ): Built {
        val mainAttrs = LinkedHashMap<String, String>()
        mainAttrs["Manifest-Version"] = "1.0"
        mainAttrs["Created-By"] = createdBy
        if (androidSignedSchemes.isNotEmpty()) {
            mainAttrs["X-Android-APK-Signed"] = androidSignedSchemes.joinToString(",")
        }
        val mainRaw = sectionBytes(mainAttrs)
        val entrySections = digests.map { (name, value) ->
            val attrs = linkedMapOf("Name" to name, digest.manifestAttribute to value)
            Section(attrs, sectionBytes(attrs))
        }
        val bytes = Der.concat(
            (listOf(mainRaw) + entrySections.map { it.rawBytes }).toTypedArray(),
        )
        return Built(bytes, Section(mainAttrs, mainRaw), entrySections)
    }

    fun buildSignatureFile(
        manifest: Built,
        digest: SigningDigest,
        createdBy: String,
    ): ByteArray {
        fun digestBase64(bytes: ByteArray): String = Base64.getEncoder().encodeToString(
            MessageDigest.getInstance(digest.jcaName).digest(bytes),
        )
        val mainAttrs = linkedMapOf(
            "Signature-Version" to "1.0",
            "Created-By" to createdBy,
            "${digest.manifestAttribute}-Manifest" to digestBase64(manifest.bytes),
            "${digest.manifestAttribute}-Manifest-Main-Attributes" to
                digestBase64(manifest.mainSection.rawBytes),
        )
        val parts = ArrayList<ByteArray>()
        parts.add(sectionBytes(mainAttrs))
        for (section in manifest.entrySections) {
            val attrs = linkedMapOf(
                "Name" to (section.name ?: ""),
                digest.manifestAttribute to digestBase64(section.rawBytes),
            )
            parts.add(sectionBytes(attrs))
        }
        return Der.concat(parts.toTypedArray())
    }

    /** 屬性段落：每行 CRLF、72 bytes 折行（續行前加一個空格）、空行結尾。 */
    fun sectionBytes(attributes: Map<String, String>): ByteArray {
        val out = StringBuilder()
        for ((name, value) in attributes) {
            appendWrapped(out, "$name: $value")
        }
        out.append("\r\n")
        return out.toString().toByteArray(Charsets.UTF_8)
    }

    private fun appendWrapped(out: StringBuilder, line: String) {
        val bytes = line.toByteArray(Charsets.UTF_8)
        if (bytes.size <= 72) {
            out.append(line).append("\r\n")
            return
        }
        // 以 UTF-8 位元組切，避開多位元組字元中間
        var pos = 0
        var first = true
        while (pos < bytes.size) {
            val limit = if (first) 72 else 71 // 續行前導空格佔 1 byte
            var end = minOf(pos + limit, bytes.size)
            while (end > pos && end < bytes.size &&
                (bytes[end].toInt() and 0xC0) == 0x80
            ) {
                end-- // 不切在 UTF-8 續接位元組上
            }
            if (!first) out.append(' ')
            out.append(String(bytes, pos, end - pos, Charsets.UTF_8))
            out.append("\r\n")
            pos = end
            first = false
        }
    }

    /** 解析 MANIFEST.MF/.SF：回傳 main section 與 entry sections（含原始位元組）。 */
    fun parse(bytes: ByteArray): Built {
        val sections = ArrayList<Section>()
        var sectionStart = 0
        var i = 0
        var lineStart = 0
        fun finishSection(endExclusive: Int) {
            if (endExclusive > sectionStart) {
                val raw = bytes.copyOfRange(sectionStart, endExclusive)
                sections.add(Section(parseAttributes(raw), raw))
            }
        }
        while (i < bytes.size) {
            if (bytes[i] == '\n'.code.toByte()) {
                val lineEnd = i + 1
                val lineLength = lineEnd - lineStart
                val isBlank = lineLength == 1 ||
                    (lineLength == 2 && bytes[lineStart] == '\r'.code.toByte())
                if (isBlank) {
                    finishSection(lineEnd)
                    sectionStart = lineEnd
                }
                lineStart = lineEnd
            }
            i++
        }
        if (sectionStart < bytes.size) finishSection(bytes.size)
        if (sections.isEmpty()) throw SigningException("MANIFEST.MF 為空或格式錯誤")
        return Built(bytes, sections[0], sections.drop(1))
    }

    private fun parseAttributes(raw: ByteArray): LinkedHashMap<String, String> {
        val text = String(raw, Charsets.UTF_8)
        val attrs = LinkedHashMap<String, String>()
        var currentName: String? = null
        for (rawLine in text.split("\r\n", "\n")) {
            if (rawLine.isEmpty()) continue
            if (rawLine.startsWith(" ") && currentName != null) {
                attrs[currentName] = attrs[currentName] + rawLine.substring(1)
                continue
            }
            val colon = rawLine.indexOf(':')
            if (colon <= 0) continue
            val name = rawLine.substring(0, colon).trim()
            var value = rawLine.substring(colon + 1)
            if (value.startsWith(" ")) value = value.substring(1)
            attrs[name] = value
            currentName = name
        }
        return attrs
    }
}

// ------------------------------------------------------------------ 驗證

data class SignatureVerification(
    val apkFile: File,
    val v1Present: Boolean,
    /** v1 全部檢查（entry digest、.SF、PKCS#7）通過。 */
    val v1Verified: Boolean,
    val signingBlock: SigningBlockInfo,
    val signers: List<CertificateInfo>,
    val errors: List<String>,
    val warnings: List<String>,
) {
    val hasErrors: Boolean get() = errors.isNotEmpty()

    fun toReport(): String = buildString {
        appendLine("檔案: ${apkFile.name}")
        appendLine("v1 (JAR): ${if (v1Present) if (v1Verified) "已驗證" else "驗證失敗" else "無"}")
        appendLine(
            "簽名區塊: " + if (signingBlock.present) {
                "有（v2=${signingBlock.hasV2}, v3=${signingBlock.hasV3}, " +
                    "v3.1=${signingBlock.hasV31}，僅偵測未驗證）"
            } else {
                "無"
            },
        )
        for (signer in signers) {
            appendLine("簽名者: ${signer.subject}")
            appendLine("  SHA-256 指紋: ${signer.sha256Fingerprint}")
        }
        for (e in errors) appendLine("錯誤: $e")
        for (w in warnings) appendLine("警告: $w")
    }.trimEnd()
}

object ApkSignatureVerifier {

    private val DIGEST_ATTRIBUTES = mapOf(
        "SHA-256-Digest" to "SHA-256",
        "SHA-384-Digest" to "SHA-384",
        "SHA-512-Digest" to "SHA-512",
        "SHA1-Digest" to "SHA-1",
        "SHA-1-Digest" to "SHA-1",
    )

    fun verify(apk: File): SignatureVerification {
        if (!apk.isFile) throw SigningException("APK 不存在: ${apk.path}")
        val errors = ArrayList<String>()
        val warnings = ArrayList<String>()
        val signers = LinkedHashMap<String, CertificateInfo>()

        val block = try {
            ApkSigningBlock.inspect(apk)
        } catch (e: Exception) {
            warnings.add("簽名區塊偵測失敗: ${e.message}")
            SigningBlockInfo(false, emptyList(), 0)
        }
        if (block.present) {
            warnings.add("v2/v3 簽名區塊僅偵測存在，未做密碼學驗證")
        }

        var v1Present = false
        var v1Verified = false
        ZipFile(apk).use { zip ->
            val entries = zip.entries().toList()
            val byName = entries.associateBy { it.name }
            val manifestEntry = entries.firstOrNull {
                it.name.equals("META-INF/MANIFEST.MF", ignoreCase = true)
            }
            val sfEntries = entries.filter {
                it.name.uppercase(Locale.US).let { n ->
                    n.startsWith("META-INF/") && n.endsWith(".SF") && '/' !in n.substring(9)
                }
            }
            if (manifestEntry == null || sfEntries.isEmpty()) {
                if (manifestEntry == null) {
                    errors.add("無 META-INF/MANIFEST.MF（未做 v1 簽名）")
                } else {
                    errors.add("有 MANIFEST.MF 但無 .SF 簽名檔")
                }
                return SignatureVerification(
                    apk, false, false, block, emptyList(), errors, warnings,
                )
            }
            v1Present = true

            val manifestBytes = zip.getInputStream(manifestEntry).readBytes()
            val manifest = try {
                JarManifest.parse(manifestBytes)
            } catch (e: SigningException) {
                errors.add(e.message ?: "MANIFEST.MF 解析失敗")
                return SignatureVerification(
                    apk, true, false, block, emptyList(), errors, warnings,
                )
            }

            // entry digest 檢查
            val manifestDigests = HashMap<String, Pair<String, String>>() // name -> (jca, base64)
            for (section in manifest.entrySections) {
                val name = section.name ?: continue
                val attr = section.attributes.keys.firstOrNull { it in DIGEST_ATTRIBUTES }
                if (attr == null) {
                    errors.add("MANIFEST.MF section $name 無 digest 屬性")
                } else {
                    manifestDigests[name] =
                        DIGEST_ATTRIBUTES.getValue(attr) to section.attributes.getValue(attr)
                }
            }
            for (entry in entries) {
                if (entry.isDirectory || ApkSignerCore.isSignatureFile(entry.name)) continue
                val expected = manifestDigests[entry.name]
                if (expected == null) {
                    errors.add("entry 未被 v1 簽名涵蓋: ${entry.name}")
                    continue
                }
                val md = MessageDigest.getInstance(expected.first)
                zip.getInputStream(entry).use { stream ->
                    ApkSignerCore.pump(stream) { md.update(it) }
                }
                val actual = Base64.getEncoder().encodeToString(md.digest())
                if (actual != expected.second) {
                    errors.add("entry digest 不符（內容被改過？）: ${entry.name}")
                }
                if (expected.first == "SHA-1") {
                    warnings.add("entry 使用 SHA-1 digest: ${entry.name}")
                }
            }
            for (name in manifestDigests.keys) {
                if (name !in byName) errors.add("MANIFEST.MF 列了不存在的 entry: $name")
            }

            // 每個 signer：.SF + PKCS#7
            for (sfEntry in sfEntries) {
                val base = sfEntry.name.substringBeforeLast('.')
                val blockEntry = listOf("RSA", "EC", "DSA")
                    .firstNotNullOfOrNull { ext -> byName["$base.$ext"] }
                if (blockEntry == null) {
                    errors.add("${sfEntry.name} 無對應 PKCS#7 區塊檔（.RSA/.EC）")
                    continue
                }
                val sfBytes = zip.getInputStream(sfEntry).readBytes()
                verifySignatureFile(sfEntry.name, sfBytes, manifest, errors)
                try {
                    val parsed = Pkcs7.parse(zip.getInputStream(blockEntry).readBytes())
                    for (cert in parsed.certificates) {
                        val info = CertificateInfo.from(cert)
                        signers[info.sha256Fingerprint] = info
                        if (info.isExpired()) {
                            warnings.add("簽名證書已過期: ${info.subject}")
                        }
                    }
                    for (signer in parsed.signers) {
                        val failure = Pkcs7.verifySigner(parsed, signer, sfBytes)
                        if (failure != null) {
                            errors.add("${blockEntry.name}: $failure")
                        }
                    }
                } catch (e: Exception) {
                    errors.add("${blockEntry.name} PKCS#7 解析/驗證失敗: ${e.message}")
                }
            }
            v1Verified = errors.isEmpty()
        }
        return SignatureVerification(
            apk, v1Present, v1Verified, block,
            signers.values.toList(), errors, warnings,
        )
    }

    private fun verifySignatureFile(
        sfName: String,
        sfBytes: ByteArray,
        manifest: JarManifest.Built,
        errors: MutableList<String>,
    ) {
        val sf = try {
            JarManifest.parse(sfBytes)
        } catch (e: SigningException) {
            errors.add("$sfName 解析失敗: ${e.message}")
            return
        }
        // main attributes：整份 MANIFEST.MF digest
        val manifestDigestAttr = sf.mainSection.attributes.keys
            .firstOrNull { it.endsWith("-Digest-Manifest") }
        if (manifestDigestAttr == null) {
            errors.add("$sfName 缺 *-Digest-Manifest 屬性")
        } else {
            val jca = DIGEST_ATTRIBUTES[manifestDigestAttr.removeSuffix("-Manifest")]
            if (jca == null) {
                errors.add("$sfName 不支援的 digest 屬性: $manifestDigestAttr")
            } else {
                val actual = Base64.getEncoder().encodeToString(
                    MessageDigest.getInstance(jca).digest(manifest.bytes),
                )
                if (actual != sf.mainSection.attributes[manifestDigestAttr]) {
                    errors.add("$sfName 的 MANIFEST.MF digest 不符")
                }
            }
        }
        // entry sections：對應 manifest section 原始位元組的 digest
        val manifestSectionsByName = manifest.entrySections
            .mapNotNull { s -> s.name?.let { it to s } }.toMap()
        for (section in sf.entrySections) {
            val name = section.name ?: continue
            val manifestSection = manifestSectionsByName[name]
            if (manifestSection == null) {
                errors.add("$sfName 列了 MANIFEST.MF 沒有的 section: $name")
                continue
            }
            val attr = section.attributes.keys.firstOrNull { it in DIGEST_ATTRIBUTES }
            if (attr == null) {
                errors.add("$sfName section $name 無 digest 屬性")
                continue
            }
            val actual = Base64.getEncoder().encodeToString(
                MessageDigest.getInstance(DIGEST_ATTRIBUTES.getValue(attr))
                    .digest(manifestSection.rawBytes),
            )
            if (actual != section.attributes[attr]) {
                errors.add("$sfName section digest 不符: $name")
            }
        }
    }

    /** 只讀簽名者證書資訊（v1 PKCS#7 內嵌證書），不做完整驗證。 */
    fun certificates(apk: File): List<CertificateInfo> {
        if (!apk.isFile) throw SigningException("APK 不存在: ${apk.path}")
        val result = LinkedHashMap<String, CertificateInfo>()
        ZipFile(apk).use { zip ->
            for (entry in zip.entries()) {
                val upper = entry.name.uppercase(Locale.US)
                val isBlock = upper.startsWith("META-INF/") &&
                    '/' !in upper.substring(9) &&
                    (upper.endsWith(".RSA") || upper.endsWith(".EC") ||
                        upper.endsWith(".DSA"))
                if (!isBlock) continue
                val parsed = Pkcs7.parse(zip.getInputStream(entry).readBytes())
                for (cert in parsed.certificates) {
                    val info = CertificateInfo.from(cert)
                    result[info.sha256Fingerprint] = info
                }
            }
        }
        return result.values.toList()
    }
}
