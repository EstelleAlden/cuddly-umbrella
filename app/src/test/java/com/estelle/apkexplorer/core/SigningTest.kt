package com.estelle.apkexplorer.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Assume.assumeTrue
import org.junit.BeforeClass
import org.junit.Test
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.KeyStore
import java.security.Provider
import java.security.Security
import java.util.zip.CRC32
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream

class SigningTest {

    companion object {
        private lateinit var dir: File
        private lateinit var pkcs12: File
        private lateinit var jks: File
        private lateinit var ecPkcs12: File
        private const val STORE_PASS = "storepass"
        private const val KEY_PASS = "keypass"
        private const val ALIAS = "testkey"

        @BeforeClass
        @JvmStatic
        fun generateKeyStores() {
            val keytool = File(System.getProperty("java.home"), "bin/keytool")
            assumeTrue("需要 keytool 產生測試金鑰庫", keytool.isFile)
            dir = java.nio.file.Files.createTempDirectory("signing-test").toFile()
            pkcs12 = File(dir, "test.p12")
            jks = File(dir, "test.jks")
            ecPkcs12 = File(dir, "ec.p12")
            genKey(pkcs12, "PKCS12", "RSA", "2048")
            genKey(jks, "JKS", "RSA", "2048")
            genKey(ecPkcs12, "PKCS12", "EC", "256")
        }

        private fun genKey(store: File, type: String, alg: String, size: String) {
            val cmd = listOf(
                File(System.getProperty("java.home"), "bin/keytool").absolutePath,
                "-genkeypair", "-alias", ALIAS,
                "-keyalg", alg, "-keysize", size,
                "-dname", "CN=ApkExplorer Test, O=Test, C=TW",
                "-validity", "3650",
                "-keystore", store.absolutePath,
                "-storetype", type,
                "-storepass", STORE_PASS, "-keypass", KEY_PASS,
            )
            val process = ProcessBuilder(cmd).redirectErrorStream(true).start()
            val output = process.inputStream.readBytes().decodeToString()
            val exit = process.waitFor()
            if (exit != 0) fail("keytool 產生 $type 金鑰庫失敗: $output")
        }

        private fun syntheticApk(file: File, withOldSignature: Boolean = false) {
            ZipOutputStream(file.outputStream().buffered()).use { out ->
                fun add(name: String, bytes: ByteArray, stored: Boolean = false) {
                    val entry = ZipEntry(name)
                    if (stored) {
                        val crc = CRC32().apply { update(bytes) }
                        entry.method = ZipEntry.STORED
                        entry.size = bytes.size.toLong()
                        entry.compressedSize = bytes.size.toLong()
                        entry.crc = crc.value
                    }
                    out.putNextEntry(entry)
                    out.write(bytes)
                    out.closeEntry()
                }
                add("AndroidManifest.xml", ByteArray(64) { 0x03 })
                add("classes.dex", "dex\n035\u0000fake-dex-content".toByteArray())
                add("resources.arsc", ByteArray(128) { it.toByte() }, stored = true)
                add("res/layout/a-very-long-entry-name-to-force-manifest-line-wrapping-0123456789.xml", "<x/>".toByteArray())
                add("META-INF/services/com.example.Service", "com.example.Impl\n".toByteArray())
                if (withOldSignature) {
                    add("META-INF/MANIFEST.MF", "Manifest-Version: 1.0\r\n\r\n".toByteArray())
                    add("META-INF/OLD.SF", "Signature-Version: 1.0\r\n\r\n".toByteArray())
                    add("META-INF/OLD.RSA", byteArrayOf(1, 2, 3))
                }
            }
        }
    }

    private fun loadPkcs12Key(): SigningKey {
        val store = KeyStoreLoader.load(pkcs12, STORE_PASS.toCharArray())
        assertEquals(KeyStoreFormat.PKCS12, store.format)
        // PKCS12 的 key 密碼即 store 密碼（keytool 忽略不同的 -keypass）
        return store.loadKey(ALIAS, STORE_PASS.toCharArray())
    }

    @Test
    fun loadPkcs12AndJksWithAutoDetect() {
        val p12 = KeyStoreLoader.load(pkcs12, STORE_PASS.toCharArray())
        assertEquals(KeyStoreFormat.PKCS12, p12.format)
        assertEquals(listOf(ALIAS), p12.aliases())
        val entry = p12.entries().single()
        assertTrue(entry.isKeyEntry)
        val cert = entry.certificate!!
        assertTrue(cert.subject.contains("ApkExplorer Test"))
        assertEquals("RSA", cert.publicKeyAlgorithm)
        assertEquals(2048, cert.publicKeySizeBits)
        assertTrue(cert.selfSigned)
        assertFalse(cert.isExpired())
        assertTrue(cert.sha256Fingerprint.matches(Regex("([0-9A-F]{2}:){31}[0-9A-F]{2}")))

        val jksStore = KeyStoreLoader.load(jks, STORE_PASS.toCharArray())
        assertEquals(KeyStoreFormat.JKS, jksStore.format)
        assertNotNull(jksStore.loadKey(ALIAS, KEY_PASS.toCharArray()))

        // 明確指定格式
        val explicit = KeyStoreLoader.load(
            pkcs12.readBytes(), STORE_PASS.toCharArray(), KeyStoreFormat.PKCS12,
        )
        assertEquals(KeyStoreFormat.PKCS12, explicit.format)
    }

    @Test
    fun wrongPasswordAndAliasFail() {
        try {
            KeyStoreLoader.load(pkcs12, "wrong".toCharArray())
            fail("錯 store 密碼應丟例外")
        } catch (expected: SigningException) {
            // ok
        }
        val store = KeyStoreLoader.load(pkcs12, STORE_PASS.toCharArray())
        try {
            store.loadKey("no-such-alias", KEY_PASS.toCharArray())
            fail("錯別名應丟例外")
        } catch (expected: SigningException) {
            assertTrue(expected.message!!.contains("no-such-alias"))
        }
        try {
            store.loadKey(ALIAS, "wrong".toCharArray())
            fail("錯 key 密碼應丟例外")
        } catch (expected: SigningException) {
            // ok
        }
    }

    @Test
    fun bksRoundTripWhenProviderAvailable() {
        // Android 內建 BKS；桌面 JVM 需 BouncyCastle，測試 classpath 有才跑
        val bcClass = try {
            Class.forName("org.bouncycastle.jce.provider.BouncyCastleProvider")
        } catch (e: ClassNotFoundException) {
            null
        }
        if (bcClass != null && Security.getProvider("BC") == null) {
            Security.addProvider(
                bcClass.getDeclaredConstructor().newInstance() as Provider,
            )
        }
        assumeTrue(
            "此環境無 BKS provider，跳過",
            try {
                KeyStore.getInstance("BKS"); true
            } catch (e: Exception) {
                false
            },
        )
        // 把 PKCS12 的私鑰搬進 BKS 再用 loader 讀回
        val key = loadPkcs12Key()
        val bks = KeyStore.getInstance("BKS")
        bks.load(null, STORE_PASS.toCharArray())
        bks.setKeyEntry(
            ALIAS, key.privateKey, KEY_PASS.toCharArray(),
            key.certificateChain.toTypedArray(),
        )
        val bksFile = File(dir, "test.bks")
        bksFile.outputStream().use { bks.store(it, STORE_PASS.toCharArray()) }

        val loaded = KeyStoreLoader.load(
            bksFile, STORE_PASS.toCharArray(), KeyStoreFormat.BKS,
        )
        assertEquals(KeyStoreFormat.BKS, loaded.format)
        val loadedKey = loaded.loadKey(ALIAS, KEY_PASS.toCharArray())
        assertEquals(
            key.certificateInfo.sha256Fingerprint,
            loadedKey.certificateInfo.sha256Fingerprint,
        )
    }

    @Test
    fun signV1AndVerify() {
        val input = File(dir, "unsigned.apk").also { syntheticApk(it, withOldSignature = true) }
        val output = File(dir, "signed.apk")
        val key = loadPkcs12Key()

        val result = ApkSignerCore.sign(input, output, key)
        assertEquals(listOf("v1"), result.schemesApplied)
        assertEquals(5, result.signedEntryCount)
        assertTrue(result.warnings.any { it.contains("zipalign") })
        assertTrue(result.warnings.any { it.contains("v2") })

        ZipFile(output).use { zip ->
            val names = zip.entries().toList().map { it.name }
            assertTrue("META-INF/MANIFEST.MF" in names)
            assertTrue("META-INF/CERT.SF" in names)
            assertTrue("META-INF/CERT.RSA" in names)
            assertFalse("META-INF/OLD.SF" in names)
            assertFalse("META-INF/OLD.RSA" in names)
            // 非簽名 META-INF 內容保留且被簽
            assertTrue("META-INF/services/com.example.Service" in names)
            val manifest = zip.getInputStream(zip.getEntry("META-INF/MANIFEST.MF"))
                .readBytes().decodeToString()
            assertTrue(manifest.contains("SHA-256-Digest:"))
            // 長 entry 名稱有折行（續行以空格開頭）
            assertTrue(manifest.lines().any { it.startsWith(" ") })
        }

        val verification = ApkSignatureVerifier.verify(output)
        assertTrue(verification.toReport(), verification.v1Present)
        assertTrue(verification.toReport(), verification.v1Verified)
        assertFalse(verification.hasErrors)
        assertEquals(1, verification.signers.size)
        assertEquals(
            key.certificateInfo.sha256Fingerprint,
            verification.signers[0].sha256Fingerprint,
        )
        assertFalse(verification.signingBlock.present)

        val certs = ApkSignatureVerifier.certificates(output)
        assertEquals(1, certs.size)
        assertEquals(key.certificateInfo.subject, certs[0].subject)
    }

    @Test
    fun signWithEcKey() {
        val input = File(dir, "ec-unsigned.apk").also { syntheticApk(it) }
        val output = File(dir, "ec-signed.apk")
        val store = KeyStoreLoader.load(ecPkcs12, STORE_PASS.toCharArray())
        val key = store.loadKey(ALIAS, STORE_PASS.toCharArray())
        ApkSignerCore.sign(input, output, key)
        ZipFile(output).use { zip ->
            assertNotNull(zip.getEntry("META-INF/CERT.EC"))
        }
        val verification = ApkSignatureVerifier.verify(output)
        assertTrue(verification.toReport(), verification.v1Verified)
    }

    @Test
    fun tamperedApkFailsVerification() {
        val input = File(dir, "tamper-unsigned.apk").also { syntheticApk(it) }
        val signed = File(dir, "tamper-signed.apk")
        ApkSignerCore.sign(input, signed, loadPkcs12Key())

        // 重打包並改掉 classes.dex 內容，保留簽名檔
        val tampered = File(dir, "tampered.apk")
        ZipFile(signed).use { zip ->
            ZipOutputStream(tampered.outputStream().buffered()).use { out ->
                for (entry in zip.entries()) {
                    val bytes = if (entry.name == "classes.dex") {
                        "evil".toByteArray()
                    } else {
                        zip.getInputStream(entry).readBytes()
                    }
                    out.putNextEntry(ZipEntry(entry.name))
                    out.write(bytes)
                    out.closeEntry()
                }
            }
        }
        val verification = ApkSignatureVerifier.verify(tampered)
        assertTrue(verification.v1Present)
        assertFalse(verification.v1Verified)
        assertTrue(
            verification.errors.toString(),
            verification.errors.any { it.contains("classes.dex") },
        )
    }

    @Test
    fun unsignedApkVerification() {
        val input = File(dir, "plain.apk").also { syntheticApk(it) }
        val verification = ApkSignatureVerifier.verify(input)
        assertFalse(verification.v1Present)
        assertFalse(verification.v1Verified)
        assertTrue(verification.hasErrors)
        assertTrue(ApkSignatureVerifier.certificates(input).isEmpty())
    }

    @Test
    fun v2RequestWithoutEngineFailsBeforeWriting() {
        val input = File(dir, "v2-unsigned.apk").also { syntheticApk(it) }
        val output = File(dir, "v2-signed.apk")
        output.delete()
        try {
            ApkSignerCore.sign(
                input, output, loadPkcs12Key(),
                SignOptions(v1 = true, v2 = true, v3 = true),
            )
            fail("無 v2/v3 引擎應丟例外")
        } catch (expected: SigningException) {
            assertTrue(expected.message!!.contains("v2/v3"))
        }
        assertFalse("失敗時不應留下輸出檔", output.exists())
    }

    @Test
    fun signingBlockDetection() {
        val input = File(dir, "block.apk").also { syntheticApk(it) }
        val withBlock = File(dir, "with-block.apk")
        insertFakeSigningBlock(input, withBlock, listOf(ApkSigningBlock.ID_V2, ApkSigningBlock.ID_V3))

        val info = ApkSigningBlock.inspect(withBlock)
        assertTrue(info.present)
        assertTrue(info.hasV2)
        assertTrue(info.hasV3)
        assertFalse(info.hasV31)

        val verification = ApkSignatureVerifier.verify(withBlock)
        assertTrue(verification.signingBlock.hasV2)
        assertTrue(verification.warnings.any { it.contains("未做密碼學驗證") })
    }

    /** 在 central directory 前插入假的 APK Signing Block 並修正 EOCD offset。 */
    private fun insertFakeSigningBlock(input: File, output: File, ids: List<Int>) {
        val bytes = input.readBytes()
        // 找 EOCD（合成 zip 無 comment，EOCD 在最後 22 bytes）
        val eocd = bytes.size - 22
        val cdOffset = ByteBuffer.wrap(bytes, eocd + 16, 4)
            .order(ByteOrder.LITTLE_ENDIAN).int

        val pairs = ids.fold(ByteArray(0)) { acc, id ->
            val value = byteArrayOf(1, 2, 3, 4)
            val pair = ByteBuffer.allocate(8 + 4 + value.size)
                .order(ByteOrder.LITTLE_ENDIAN)
                .putLong((4 + value.size).toLong())
                .putInt(id)
                .put(value)
                .array()
            acc + pair
        }
        val blockSize = (pairs.size + 24).toLong() // pairs + footer(24)，不含開頭 size 欄
        val block = ByteBuffer.allocate(8 + pairs.size + 24)
            .order(ByteOrder.LITTLE_ENDIAN)
            .putLong(blockSize)
            .put(pairs)
            .putLong(blockSize)
            .put("APK Sig Block 42".toByteArray(Charsets.US_ASCII))
            .array()

        val out = ByteArray(bytes.size + block.size)
        System.arraycopy(bytes, 0, out, 0, cdOffset)
        System.arraycopy(block, 0, out, cdOffset, block.size)
        System.arraycopy(bytes, cdOffset, out, cdOffset + block.size, bytes.size - cdOffset)
        // 修正 EOCD 的 central directory offset
        ByteBuffer.wrap(out, eocd + block.size + 16, 4)
            .order(ByteOrder.LITTLE_ENDIAN)
            .putInt(cdOffset + block.size)
        output.writeBytes(out)
    }
}
