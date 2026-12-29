package com.estelle.apkexplorer.core

import java.io.ByteArrayInputStream
import java.math.BigInteger
import java.security.MessageDigest
import java.security.PrivateKey
import java.security.Signature
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone

/**
 * 最小 DER 編解碼 + PKCS#7 SignedData（JAR v1 簽名的 .RSA/.EC 檔）。
 *
 * Android 與桌面 JVM 都沒有公開的 PKCS#7 API（sun.security.pkcs 桌面限定、
 * BouncyCastle 未打包），所以這裡手寫 DER：簽名時組 SignedData，
 * 驗證時解析 SignedData 並驗 authenticatedAttributes 的簽名與
 * messageDigest。只涵蓋 JAR 簽名需要的子集（detached content、
 * 單一 signer、RSA/ECDSA、SHA-1/SHA-256）。
 */
internal object Der {

    fun tlv(tag: Int, content: ByteArray): ByteArray {
        val out = ArrayList<Byte>(content.size + 6)
        out.add(tag.toByte())
        writeLength(out, content.size)
        for (b in content) out.add(b)
        return out.toByteArray()
    }

    private fun writeLength(out: MutableList<Byte>, length: Int) {
        if (length < 0x80) {
            out.add(length.toByte())
            return
        }
        val bytes = ArrayList<Byte>()
        var v = length
        while (v > 0) {
            bytes.add(0, (v and 0xFF).toByte())
            v = v ushr 8
        }
        out.add((0x80 or bytes.size).toByte())
        out.addAll(bytes)
    }

    fun sequence(vararg parts: ByteArray): ByteArray = tlv(0x30, concat(parts))

    /** DER SET OF：元素依編碼位元組排序。 */
    fun setOf(parts: List<ByteArray>): ByteArray {
        val sorted = parts.sortedWith { a, b -> compareUnsigned(a, b) }
        return tlv(0x31, concat(sorted.toTypedArray()))
    }

    fun compareUnsigned(a: ByteArray, b: ByteArray): Int {
        val n = minOf(a.size, b.size)
        for (i in 0 until n) {
            val d = (a[i].toInt() and 0xFF) - (b[i].toInt() and 0xFF)
            if (d != 0) return d
        }
        return a.size - b.size
    }

    fun oid(dotted: String): ByteArray {
        val arcs = dotted.split('.').map { it.toLong() }
        require(arcs.size >= 2) { "OID 至少兩個 arc: $dotted" }
        val body = ArrayList<Byte>()
        body.add((arcs[0] * 40 + arcs[1]).toByte())
        for (i in 2 until arcs.size) {
            var v = arcs[i]
            val stack = ArrayList<Byte>()
            stack.add((v and 0x7F).toByte())
            v = v ushr 7
            while (v > 0) {
                stack.add(0, ((v and 0x7F) or 0x80).toByte())
                v = v ushr 7
            }
            body.addAll(stack)
        }
        return tlv(0x06, body.toByteArray())
    }

    fun integer(value: BigInteger): ByteArray = tlv(0x02, value.toByteArray())

    fun integer(value: Long): ByteArray = integer(BigInteger.valueOf(value))

    fun octetString(bytes: ByteArray): ByteArray = tlv(0x04, bytes)

    fun nullValue(): ByteArray = byteArrayOf(0x05, 0x00)

    fun utcTime(date: Date): ByteArray {
        val fmt = SimpleDateFormat("yyMMddHHmmss'Z'", Locale.US)
        fmt.timeZone = TimeZone.getTimeZone("UTC")
        return tlv(0x17, fmt.format(date).toByteArray(Charsets.US_ASCII))
    }

    /** [n] EXPLICIT：外層 context tag 包住完整 TLV。 */
    fun explicit(tagNumber: Int, inner: ByteArray): ByteArray =
        tlv(0xA0 or tagNumber, inner)

    /** [n] IMPLICIT constructed：context tag 直接包內容（不含原 tag）。 */
    fun implicitConstructed(tagNumber: Int, content: ByteArray): ByteArray =
        tlv(0xA0 or tagNumber, content)

    fun concat(parts: Array<out ByteArray>): ByteArray {
        var total = 0
        for (p in parts) total += p.size
        val out = ByteArray(total)
        var pos = 0
        for (p in parts) {
            System.arraycopy(p, 0, out, pos, p.size)
            pos += p.size
        }
        return out
    }

    /** 解析後的 DER 節點，保留原始編碼供簽名驗證重建。 */
    class Node(
        val tagClass: Int,      // 0 universal, 2 context
        val constructed: Boolean,
        val tag: Int,
        val content: ByteArray, // TLV 的 value 部分
        val encoded: ByteArray, // 完整 TLV
        val children: List<Node>,
    ) {
        fun isUniversal(tag: Int): Boolean = tagClass == 0 && this.tag == tag
        fun isContext(tag: Int): Boolean = tagClass == 2 && this.tag == tag

        fun oidString(): String {
            val b = content
            if (b.isEmpty()) throw SigningException("DER OID 為空")
            val first = b[0].toInt() and 0xFF
            val sb = StringBuilder()
            sb.append(first / 40).append('.').append(first % 40)
            var value = 0L
            for (i in 1 until b.size) {
                val cur = b[i].toInt() and 0xFF
                value = (value shl 7) or (cur and 0x7F).toLong()
                if (cur and 0x80 == 0) {
                    sb.append('.').append(value)
                    value = 0
                }
            }
            return sb.toString()
        }

        fun intValue(): BigInteger = BigInteger(content)
    }

    fun parse(bytes: ByteArray): Node {
        val (node, next) = parseAt(bytes, 0, bytes.size)
        if (next != bytes.size) {
            throw SigningException("DER 資料尾端有多餘位元組 (${bytes.size - next})")
        }
        return node
    }

    private fun parseAt(bytes: ByteArray, offset: Int, end: Int): Pair<Node, Int> {
        if (offset + 2 > end) throw SigningException("DER 資料截斷")
        val first = bytes[offset].toInt() and 0xFF
        val tagClass = first ushr 6
        val constructed = first and 0x20 != 0
        var tag = first and 0x1F
        var pos = offset + 1
        if (tag == 0x1F) {
            tag = 0
            while (true) {
                if (pos >= end) throw SigningException("DER tag 截斷")
                val cur = bytes[pos++].toInt() and 0xFF
                tag = (tag shl 7) or (cur and 0x7F)
                if (cur and 0x80 == 0) break
            }
        }
        if (pos >= end) throw SigningException("DER length 截斷")
        val lenByte = bytes[pos++].toInt() and 0xFF
        val length: Int
        if (lenByte and 0x80 == 0) {
            length = lenByte
        } else {
            val count = lenByte and 0x7F
            if (count == 0 || count > 4 || pos + count > end) {
                throw SigningException("DER length 不支援或截斷")
            }
            var v = 0
            repeat(count) { v = (v shl 8) or (bytes[pos++].toInt() and 0xFF) }
            length = v
        }
        if (length < 0 || pos + length > end) throw SigningException("DER 內容截斷")
        val content = bytes.copyOfRange(pos, pos + length)
        val encoded = bytes.copyOfRange(offset, pos + length)
        val children = if (constructed) {
            val list = ArrayList<Node>()
            var p = 0
            while (p < content.size) {
                val (child, next) = parseAt(content, p, content.size)
                list.add(child)
                p = next
            }
            list
        } else {
            emptyList()
        }
        return Node(tagClass, constructed, tag, content, encoded, children) to (pos + length)
    }
}

internal object Oids {
    const val DATA = "1.2.840.113549.1.7.1"
    const val SIGNED_DATA = "1.2.840.113549.1.7.2"
    const val CONTENT_TYPE = "1.2.840.113549.1.9.3"
    const val MESSAGE_DIGEST = "1.2.840.113549.1.9.4"
    const val SIGNING_TIME = "1.2.840.113549.1.9.5"
    const val SHA1 = "1.3.14.3.2.26"
    const val SHA256 = "2.16.840.1.101.3.4.2.1"
    const val RSA_ENCRYPTION = "1.2.840.113549.1.1.1"
    const val ECDSA_WITH_SHA256 = "1.2.840.10045.4.3.2"
    const val ECDSA_WITH_SHA1 = "1.2.840.10045.4.1"
}

internal object Pkcs7 {

    data class ParsedSigner(
        val issuerDer: ByteArray,
        val serial: BigInteger,
        val digestAlgorithmOid: String,
        val signatureAlgorithmOid: String,
        /** authenticatedAttributes 的 SET OF 編碼（驗簽用），無屬性時 null。 */
        val authenticatedAttributesSetOf: ByteArray?,
        val messageDigest: ByteArray?,
        val contentTypeOid: String?,
        val signature: ByteArray,
    )

    data class Parsed(
        val certificates: List<X509Certificate>,
        val signers: List<ParsedSigner>,
    )

    /**
     * 產生 detached PKCS#7 SignedData，簽 [content]（即 .SF 檔內容）。
     * [digest] 決定 messageDigest 與簽名演算法（SHA-256 或 SHA-1）。
     */
    fun sign(
        content: ByteArray,
        privateKey: PrivateKey,
        certChain: List<X509Certificate>,
        digest: SigningDigest,
        signingTime: Date = Date(),
    ): ByteArray {
        require(certChain.isNotEmpty()) { "證書鏈不可為空" }
        val signerCert = certChain[0]
        val md = MessageDigest.getInstance(digest.jcaName)
        val contentDigest = md.digest(content)

        val attributes = listOf(
            Der.sequence(Der.oid(Oids.CONTENT_TYPE), Der.setOf(listOf(Der.oid(Oids.DATA)))),
            Der.sequence(Der.oid(Oids.SIGNING_TIME), Der.setOf(listOf(Der.utcTime(signingTime)))),
            Der.sequence(
                Der.oid(Oids.MESSAGE_DIGEST),
                Der.setOf(listOf(Der.octetString(contentDigest))),
            ),
        )
        val attributesSetOf = Der.setOf(attributes)

        val keyAlg = privateKey.algorithm.uppercase(Locale.US)
        val (signatureAlgOid, signatureAlgParams, jcaSignature) = when {
            keyAlg == "RSA" -> Triple(
                Oids.RSA_ENCRYPTION, Der.nullValue(),
                if (digest == SigningDigest.SHA256) "SHA256withRSA" else "SHA1withRSA",
            )
            keyAlg == "EC" -> Triple(
                if (digest == SigningDigest.SHA256) Oids.ECDSA_WITH_SHA256 else Oids.ECDSA_WITH_SHA1,
                null,
                if (digest == SigningDigest.SHA256) "SHA256withECDSA" else "SHA1withECDSA",
            )
            else -> throw SigningException("不支援的私鑰演算法: ${privateKey.algorithm}（僅 RSA/EC）")
        }

        val sig = Signature.getInstance(jcaSignature)
        sig.initSign(privateKey)
        sig.update(attributesSetOf)
        val signatureBytes = sig.sign()

        val digestAlgId = Der.sequence(Der.oid(digest.oid), Der.nullValue())
        val signerInfo = Der.sequence(
            Der.integer(1),
            Der.sequence(signerCert.issuerX500Principal.encoded, Der.integer(signerCert.serialNumber)),
            digestAlgId,
            // [0] IMPLICIT authenticatedAttributes：內容與 SET OF 相同、tag 不同
            Der.implicitConstructed(0, attributesSetOf.copyOfRange(headerSize(attributesSetOf), attributesSetOf.size)),
            if (signatureAlgParams != null) {
                Der.sequence(Der.oid(signatureAlgOid), signatureAlgParams)
            } else {
                Der.sequence(Der.oid(signatureAlgOid))
            },
            Der.octetString(signatureBytes),
        )

        val certsContent = Der.concat(certChain.map { it.encoded }.toTypedArray())
        val signedData = Der.sequence(
            Der.integer(1),
            Der.setOf(listOf(digestAlgId)),
            Der.sequence(Der.oid(Oids.DATA)),
            Der.implicitConstructed(0, certsContent),
            Der.setOf(listOf(signerInfo)),
        )
        return Der.sequence(Der.oid(Oids.SIGNED_DATA), Der.explicit(0, signedData))
    }

    private fun headerSize(tlv: ByteArray): Int {
        val lenByte = tlv[1].toInt() and 0xFF
        return if (lenByte and 0x80 == 0) 2 else 2 + (lenByte and 0x7F)
    }

    fun parse(bytes: ByteArray): Parsed {
        val root = Der.parse(bytes)
        if (!root.isUniversal(16) || root.children.size != 2) {
            throw SigningException("PKCS#7 ContentInfo 格式錯誤")
        }
        val contentType = root.children[0]
        if (!contentType.isUniversal(6) || contentType.oidString() != Oids.SIGNED_DATA) {
            throw SigningException("PKCS#7 不是 SignedData")
        }
        val explicit = root.children[1]
        if (!explicit.isContext(0) || explicit.children.size != 1) {
            throw SigningException("PKCS#7 SignedData 包裹格式錯誤")
        }
        val signedData = explicit.children[0]
        if (!signedData.isUniversal(16) || signedData.children.size < 4) {
            throw SigningException("PKCS#7 SignedData 格式錯誤")
        }

        val certificates = ArrayList<X509Certificate>()
        val signers = ArrayList<ParsedSigner>()
        val cf = CertificateFactory.getInstance("X.509")
        for (child in signedData.children.drop(3)) {
            when {
                child.isContext(0) -> {
                    // certificates [0] IMPLICIT：內容是連續的證書 SEQUENCE
                    for (certNode in child.children) {
                        val cert = cf.generateCertificate(
                            ByteArrayInputStream(certNode.encoded),
                        ) as X509Certificate
                        certificates.add(cert)
                    }
                }
                child.isUniversal(17) -> {
                    for (signerNode in child.children) signers.add(parseSignerInfo(signerNode))
                }
            }
        }
        if (signers.isEmpty()) throw SigningException("PKCS#7 無 signerInfo")
        return Parsed(certificates, signers)
    }

    private fun parseSignerInfo(node: Der.Node): ParsedSigner {
        if (!node.isUniversal(16) || node.children.size < 5) {
            throw SigningException("PKCS#7 signerInfo 格式錯誤")
        }
        val kids = node.children
        // version, issuerAndSerial, digestAlg, [0] attrs?, sigAlg, signature, [1] unauth?
        val issuerAndSerial = kids[1]
        if (issuerAndSerial.children.size != 2) {
            throw SigningException("PKCS#7 issuerAndSerial 格式錯誤")
        }
        val issuerDer = issuerAndSerial.children[0].encoded
        val serial = issuerAndSerial.children[1].intValue()
        val digestAlgOid = algorithmOid(kids[2])

        var index = 3
        var attrsSetOf: ByteArray? = null
        var messageDigest: ByteArray? = null
        var contentTypeOid: String? = null
        if (index < kids.size && kids[index].isContext(0)) {
            val attrsNode = kids[index]
            // [0] IMPLICIT 改回 SET OF tag 即為驗簽的原始編碼
            attrsSetOf = attrsNode.encoded.copyOf().also { it[0] = 0x31 }
            for (attr in attrsNode.children) {
                if (attr.children.size != 2) continue
                val oid = attr.children[0].oidString()
                val values = attr.children[1].children
                if (values.isEmpty()) continue
                when (oid) {
                    Oids.MESSAGE_DIGEST -> messageDigest = values[0].content
                    Oids.CONTENT_TYPE -> contentTypeOid = values[0].oidString()
                }
            }
            index++
        }
        if (index + 1 >= kids.size) throw SigningException("PKCS#7 signerInfo 缺簽名")
        val signatureAlgOid = algorithmOid(kids[index])
        val signature = kids[index + 1].content
        return ParsedSigner(
            issuerDer, serial, digestAlgOid, signatureAlgOid,
            attrsSetOf, messageDigest, contentTypeOid, signature,
        )
    }

    private fun algorithmOid(node: Der.Node): String {
        if (node.children.isEmpty() || !node.children[0].isUniversal(6)) {
            throw SigningException("PKCS#7 algorithmIdentifier 格式錯誤")
        }
        return node.children[0].oidString()
    }

    /**
     * 驗單一 signer 對 [content]（.SF 內容）的簽名。
     * 回傳 null 表示通過，否則回傳失敗原因。
     */
    fun verifySigner(
        parsed: Parsed,
        signer: ParsedSigner,
        content: ByteArray,
    ): String? {
        val cert = parsed.certificates.firstOrNull {
            it.serialNumber == signer.serial &&
                it.issuerX500Principal.encoded.contentEquals(signer.issuerDer)
        } ?: return "PKCS#7 內找不到 signer 證書（serial=${signer.serial}）"

        val digest = SigningDigest.fromOid(signer.digestAlgorithmOid)
            ?: return "不支援的 digest 演算法 OID: ${signer.digestAlgorithmOid}"

        val attrs = signer.authenticatedAttributesSetOf
        val signedBytes: ByteArray
        if (attrs != null) {
            if (signer.contentTypeOid != null && signer.contentTypeOid != Oids.DATA) {
                return "PKCS#7 contentType 不是 data"
            }
            val expected = signer.messageDigest
                ?: return "PKCS#7 缺 messageDigest 屬性"
            val actual = MessageDigest.getInstance(digest.jcaName).digest(content)
            if (!actual.contentEquals(expected)) {
                return "PKCS#7 messageDigest 與 .SF 內容不符"
            }
            signedBytes = attrs
        } else {
            signedBytes = content
        }

        val jcaSignature = when (signer.signatureAlgorithmOid) {
            Oids.RSA_ENCRYPTION ->
                if (digest == SigningDigest.SHA256) "SHA256withRSA" else "SHA1withRSA"
            Oids.ECDSA_WITH_SHA256 -> "SHA256withECDSA"
            Oids.ECDSA_WITH_SHA1 -> "SHA1withECDSA"
            else -> return "不支援的簽名演算法 OID: ${signer.signatureAlgorithmOid}"
        }
        return try {
            val sig = Signature.getInstance(jcaSignature)
            sig.initVerify(cert.publicKey)
            sig.update(signedBytes)
            if (sig.verify(signer.signature)) null else "PKCS#7 簽名驗證失敗"
        } catch (e: Exception) {
            "PKCS#7 簽名驗證失敗: ${e.message}"
        }
    }
}
