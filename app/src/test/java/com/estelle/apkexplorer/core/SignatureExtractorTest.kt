package com.estelle.apkexplorer.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Assume.assumeTrue
import org.junit.BeforeClass
import org.junit.Test
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.file.Files
import java.security.cert.CertificateFactory
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

class SignatureExtractorTest {

    companion object {
        private lateinit var dir: File
        private lateinit var signedApk: File
        private lateinit var signerFingerprint: String
        private lateinit var signerDer: ByteArray
        private const val STORE_PASS = "storepass"
        private const val ALIAS = "testkey"

        @BeforeClass
        @JvmStatic
        fun setUp() {
            val keytool = File(System.getProperty("java.home"), "bin/keytool")
            assumeTrue("需要 keytool 產生測試金鑰庫", keytool.isFile)
            dir = Files.createTempDirectory("sig-extract-test").toFile()
            val store = File(dir, "test.p12")
            val process = ProcessBuilder(
                keytool.absolutePath,
                "-genkeypair", "-alias", ALIAS,
                "-keyalg", "RSA", "-keysize", "2048",
                "-dname", "CN=Extract Test, O=Test, C=TW",
                "-validity", "3650",
                "-keystore", store.absolutePath,
                "-storetype", "PKCS12",
                "-storepass", STORE_PASS, "-keypass", STORE_PASS,
            ).redirectErrorStream(true).start()
            val output = process.inputStream.readBytes().decodeToString()
            if (process.waitFor() != 0) fail("keytool 失敗: $output")

            val unsigned = File(dir, "unsigned.apk")
            ZipOutputStream(unsigned.outputStream().buffered()).use { out ->
                out.putNextEntry(ZipEntry("AndroidManifest.xml"))
                out.write(ByteArray(64) { 0x03 })
                out.closeEntry()
                out.putNextEntry(ZipEntry("classes.dex"))
                out.write("dex\n035\u0000fake".toByteArray())
                out.closeEntry()
            }
            val key = KeyStoreLoader.load(store, STORE_PASS.toCharArray())
                .loadKey(ALIAS, STORE_PASS.toCharArray())
            signerFingerprint = key.certificateInfo.sha256Fingerprint
            signerDer = key.certificateChain[0].encoded
            signedApk = File(dir, "signed.apk")
            ApkSignerCore.sign(unsigned, signedApk, key)
        }

        /** 把 v2 Signing Block 塞進 ZIP 的 central directory 之前（合成測試包）。 */
        private fun apkWithV2Block(certDer: ByteArray): File {
            fun lenPrefixed(payload: ByteArray): ByteArray =
                ByteBuffer.allocate(4 + payload.size).order(ByteOrder.LITTLE_ENDIAN)
                    .putInt(payload.size).put(payload).array()

            // signedData: digests(空序列) + certificates[cert] + additionalAttrs(空)
            val digests = lenPrefixed(ByteArray(0))
            val certificates = lenPrefixed(lenPrefixed(certDer))
            val attrs = lenPrefixed(ByteArray(0))
            val signedData = lenPrefixed(digests + certificates + attrs)
            val signatures = lenPrefixed(ByteArray(0))
            val publicKey = lenPrefixed(ByteArray(0))
            val signer = lenPrefixed(signedData + signatures + publicKey)
            val v2Value = signer

            // pair: uint64 length(id+value) + uint32 id + value
            val pair = ByteBuffer.allocate(8 + 4 + v2Value.size)
                .order(ByteOrder.LITTLE_ENDIAN)
                .putLong((4 + v2Value.size).toLong())
                .putInt(ApkSigningBlock.ID_V2)
                .put(v2Value).array()
            // block: uint64 size + pairs + uint64 size + magic（size 不含第一個 uint64）
            val blockSize = (pair.size + 8 + 16).toLong()
            val block = ByteBuffer.allocate(8 + pair.size + 8 + 16)
                .order(ByteOrder.LITTLE_ENDIAN)
                .putLong(blockSize).put(pair).putLong(blockSize)
                .put("APK Sig Block 42".toByteArray(Charsets.US_ASCII)).array()

            // 讀原 APK，找 central directory 起點插入 block 並修正 EOCD offset
            val original = signedApk.readBytes()
            var eocd = -1
            for (i in original.size - 22 downTo 0) {
                if (original[i] == 0x50.toByte() && original[i + 1] == 0x4B.toByte() &&
                    original[i + 2] == 0x05.toByte() && original[i + 3] == 0x06.toByte()
                ) { eocd = i; break }
            }
            val cdOffset = ByteBuffer.wrap(original, eocd + 16, 4)
                .order(ByteOrder.LITTLE_ENDIAN).int
            val out = ByteArray(original.size + block.size)
            System.arraycopy(original, 0, out, 0, cdOffset)
            System.arraycopy(block, 0, out, cdOffset, block.size)
            System.arraycopy(original, cdOffset, out, cdOffset + block.size, original.size - cdOffset)
            ByteBuffer.wrap(out, eocd + block.size + 16, 4)
                .order(ByteOrder.LITTLE_ENDIAN).putInt(cdOffset + block.size)

            val file = File(dir, "signed-v2.apk")
            file.writeBytes(out)
            return file
        }
    }

    @Test
    fun extractV1CertificateAndFingerprints() {
        val result = SignatureExtractor.extract(signedApk)
        assertTrue(result.isSigned)
        assertEquals(1, result.certificates.size)
        val cert = result.certificates.single()
        assertEquals(signerFingerprint, cert.sha256Fingerprint)
        assertTrue(cert.info.subject.contains("Extract Test"))
        assertEquals(setOf(SignatureScheme.V1), cert.schemes)
        assertEquals("META-INF/CERT.RSA", cert.sourceEntry)
        assertTrue(cert.sha1Fingerprint.matches(Regex("([0-9A-F]{2}:){19}[0-9A-F]{2}")))
        assertTrue(cert.md5Fingerprint.matches(Regex("([0-9A-F]{2}:){15}[0-9A-F]{2}")))
        assertEquals(
            signerFingerprint.replace(":", "").lowercase(),
            cert.fingerprintHex(),
        )
        assertTrue(result.toReport().contains(signerFingerprint))
    }

    @Test
    fun exportPkcs7BlockAndCertificates() {
        val outDir = File(dir, "export1")
        val blocks = SignatureExtractor.exportPkcs7Blocks(signedApk, outDir)
        assertEquals(1, blocks.size)
        assertEquals("CERT.RSA", blocks[0].name)
        assertTrue(blocks[0].length() > 0)
        // 匯出的 PKCS#7 可再解析、證書指紋一致
        val reparsed = Pkcs7.parse(blocks[0].readBytes())
        assertEquals(
            signerFingerprint,
            CertificateInfo.from(reparsed.certificates.single()).sha256Fingerprint,
        )

        val pemFiles = SignatureExtractor.exportCertificates(signedApk, outDir)
        assertEquals(1, pemFiles.size)
        assertTrue(pemFiles[0].name.endsWith(".pem"))
        val pem = pemFiles[0].readText()
        assertTrue(pem.startsWith("-----BEGIN CERTIFICATE-----"))
        assertTrue(pem.trimEnd().endsWith("-----END CERTIFICATE-----"))
        // PEM 解回 DER 與原證書相同，且可被 CertificateFactory 讀
        val der = SignatureExtractor.pemDecode(pem)
        assertTrue(der.contentEquals(signerDer))
        val cert = CertificateFactory.getInstance("X.509")
            .generateCertificate(der.inputStream())
        assertEquals(
            signerFingerprint,
            CertificateInfo.from(cert as java.security.cert.X509Certificate).sha256Fingerprint,
        )

        val derFiles = SignatureExtractor.exportCertificates(
            signedApk, File(dir, "export-der"), CertificateExportFormat.DER,
        )
        assertTrue(derFiles[0].name.endsWith(".cer"))
        assertTrue(derFiles[0].readBytes().contentEquals(signerDer))
    }

    @Test
    fun extractV2SigningBlockCertificateDedup() {
        val apk = apkWithV2Block(signerDer)
        val result = SignatureExtractor.extract(apk)
        assertTrue(result.signingBlock.hasV2)
        // 同一證書 v1+v2 去重成一張，方案合併
        assertEquals(1, result.certificates.size)
        assertEquals(
            setOf(SignatureScheme.V1, SignatureScheme.V2),
            result.certificates.single().schemes,
        )
        assertEquals(signerFingerprint, result.primaryCertificate?.sha256Fingerprint)
    }

    @Test
    fun unsignedApkReportsNoCertificate() {
        val unsigned = File(dir, "plain.apk")
        ZipOutputStream(unsigned.outputStream().buffered()).use { out ->
            out.putNextEntry(ZipEntry("classes.dex"))
            out.write("dex".toByteArray())
            out.closeEntry()
        }
        val result = SignatureExtractor.extract(unsigned)
        assertFalse(result.isSigned)
        assertTrue(result.certificates.isEmpty())
        assertTrue(result.pkcs7Blocks.isEmpty())
        assertTrue(result.warnings.any { it.contains("未找到") })
        assertTrue(SignatureExtractor.exportPkcs7Blocks(unsigned, File(dir, "none")).isEmpty())
        assertTrue(SignatureExtractor.exportCertificates(unsigned, File(dir, "none2")).isEmpty())
    }

    @Test
    fun missingOrInvalidApkThrows() {
        try {
            SignatureExtractor.extract(File(dir, "nope.apk"))
            fail("不存在應丟例外")
        } catch (e: SigningException) {
            assertTrue(e.message!!.contains("不存在"))
        }
        val notZip = File(dir, "notzip.apk").also { it.writeText("hello") }
        try {
            SignatureExtractor.extract(notZip)
            fail("非 ZIP 應丟例外")
        } catch (e: SigningException) {
            // 預期
        }
    }

    @Test
    fun pemRoundTrip() {
        val pem = SignatureExtractor.pemEncode(signerDer)
        assertTrue(SignatureExtractor.pemDecode(pem).contentEquals(signerDer))
        // 折行 64 字元
        assertTrue(pem.lines().filter { it.isNotEmpty() && !it.startsWith("-----") }
            .all { it.length <= 64 })
    }
}
