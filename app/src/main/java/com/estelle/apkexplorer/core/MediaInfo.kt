package com.estelle.apkexplorer.core

import java.io.File

/**
 * 圖片 / 音訊預覽資訊核心：只解析檔頭與 metadata，不解碼像素/音訊
 * （實際顯示交給 UI 的 BitmapFactory / MediaPlayer）。
 *
 * 圖片：PNG / JPEG（含 EXIF 方向）/ GIF / WebP（VP8/VP8L/VP8X）/ BMP。
 * 音訊：MP3（ID3v2 標籤 + 首幀 bitrate/sampleRate + 時長估算）/
 * WAV / OGG Vorbis / FLAC / M4A（mvhd 時長）。
 * 解析失敗回傳 kind=UNKNOWN 並在 warnings 說明，不丟例外（預覽不該崩）。
 */
object MediaInfo {

    enum class Kind { IMAGE, AUDIO, UNKNOWN }

    data class Info(
        val kind: Kind,
        /** png / jpeg / gif / webp / bmp / mp3 / wav / ogg / flac / m4a / unknown */
        val format: String,
        val width: Int? = null,
        val height: Int? = null,
        /** EXIF 方向 1..8（JPEG），其餘 null。 */
        val orientation: Int? = null,
        val animated: Boolean = false,
        val durationMs: Long? = null,
        val bitrateKbps: Int? = null,
        val sampleRateHz: Int? = null,
        val channels: Int? = null,
        val title: String? = null,
        val artist: String? = null,
        val album: String? = null,
        val extra: Map<String, String> = emptyMap(),
        val warnings: List<String> = emptyList(),
    ) {
        fun toReport(): String = buildString {
            appendLine("格式: $format（$kind）")
            if (width != null) appendLine("尺寸: ${width}x$height")
            orientation?.let { appendLine("EXIF 方向: $it") }
            if (animated) appendLine("動畫: 是")
            durationMs?.let { appendLine("時長: ${it / 1000.0} 秒") }
            bitrateKbps?.let { appendLine("位元率: $it kbps") }
            sampleRateHz?.let { appendLine("取樣率: $it Hz") }
            channels?.let { appendLine("聲道: $it") }
            title?.let { appendLine("標題: $it") }
            artist?.let { appendLine("演出者: $it") }
            album?.let { appendLine("專輯: $it") }
            extra.forEach { (k, v) -> appendLine("$k: $v") }
            warnings.forEach { appendLine("警告: $it") }
        }.trimEnd()
    }

    private const val HEAD_BYTES = 512 * 1024

    fun inspect(file: File): Info {
        if (!file.isFile) {
            return Info(Kind.UNKNOWN, "unknown", warnings = listOf("檔案不存在：${file.absolutePath}"))
        }
        val head = file.inputStream().use { it.readNBytesCompat(HEAD_BYTES) }
        return inspect(head, file.length(), file.name)
    }

    fun inspect(bytes: ByteArray, totalSize: Long = bytes.size.toLong(), name: String = ""): Info {
        return try {
            when {
                isPng(bytes) -> png(bytes)
                isJpeg(bytes) -> jpeg(bytes)
                isGif(bytes) -> gif(bytes)
                isWebP(bytes) -> webp(bytes)
                isBmp(bytes) -> bmp(bytes)
                isFlac(bytes) -> flac(bytes)
                isOgg(bytes) -> ogg(bytes)
                isWav(bytes) -> wav(bytes, totalSize)
                isMp3(bytes) -> mp3(bytes, totalSize)
                isMp4Family(bytes) -> m4a(bytes)
                else -> Info(
                    Kind.UNKNOWN, "unknown",
                    warnings = listOf("無法辨識的媒體格式${if (name.isNotEmpty()) "：$name" else ""}"),
                )
            }
        } catch (e: Exception) {
            Info(Kind.UNKNOWN, "unknown", warnings = listOf("解析失敗：${e.message}"))
        }
    }

    private fun java.io.InputStream.readNBytesCompat(n: Int): ByteArray {
        val buf = ByteArray(n)
        var read = 0
        while (read < n) {
            val r = read(buf, read, n - read)
            if (r < 0) break
            read += r
        }
        return buf.copyOf(read)
    }

    // ------------------------------------------------------------ 圖片

    private fun isPng(b: ByteArray) = b.size >= 24 &&
        b[0] == 0x89.toByte() && b[1] == 'P'.code.toByte() &&
        b[2] == 'N'.code.toByte() && b[3] == 'G'.code.toByte()

    private fun png(b: ByteArray): Info {
        val width = be32(b, 16); val height = be32(b, 20)
        val bitDepth = if (b.size > 24) b[24].toInt() and 0xFF else null
        val colorType = if (b.size > 25) b[25].toInt() and 0xFF else null
        val colorName = when (colorType) {
            0 -> "灰階"; 2 -> "RGB"; 3 -> "索引色"; 4 -> "灰階+Alpha"; 6 -> "RGBA"
            else -> "未知($colorType)"
        }
        // acTL chunk 表示 APNG 動畫
        val animated = indexOfAscii(b, "acTL", 8, minOf(b.size, 4096)) >= 0
        return Info(
            Kind.IMAGE, "png", width, height, animated = animated,
            extra = mapOf(
                "位元深度" to (bitDepth?.toString() ?: "?"),
                "色彩類型" to colorName,
            ),
        )
    }

    private fun isJpeg(b: ByteArray) = b.size >= 4 &&
        b[0] == 0xFF.toByte() && b[1] == 0xD8.toByte()

    private fun jpeg(b: ByteArray): Info {
        var pos = 2
        var width: Int? = null; var height: Int? = null
        var orientation: Int? = null
        val warnings = ArrayList<String>()
        while (pos + 4 <= b.size) {
            if (b[pos] != 0xFF.toByte()) break
            val marker = b[pos + 1].toInt() and 0xFF
            if (marker == 0xD9 || marker == 0xDA) break // EOI / SOS 之後是影像資料
            val segLen = be16(b, pos + 2)
            if (segLen < 2 || pos + 2 + segLen > b.size) break
            when {
                marker in 0xC0..0xCF && marker != 0xC4 && marker != 0xC8 && marker != 0xCC -> {
                    height = be16(b, pos + 5)
                    width = be16(b, pos + 7)
                }
                marker == 0xE1 && segLen > 6 &&
                    b.copyOfRange(pos + 4, pos + 10).contentEquals("Exif\u0000\u0000".toByteArray(Charsets.US_ASCII)) -> {
                    orientation = parseExifOrientation(b, pos + 10, pos + 2 + segLen)
                }
            }
            pos += 2 + segLen
        }
        if (width == null) warnings += "找不到 JPEG SOF 段，尺寸未知"
        return Info(Kind.IMAGE, "jpeg", width, height, orientation, warnings = warnings)
    }

    /** TIFF IFD0 找 Orientation tag 0x0112。 */
    private fun parseExifOrientation(b: ByteArray, tiffStart: Int, end: Int): Int? {
        if (tiffStart + 8 > end) return null
        val little = b[tiffStart] == 'I'.code.toByte() && b[tiffStart + 1] == 'I'.code.toByte()
        fun u16(off: Int): Int = if (little) le16(b, off) else be16(b, off)
        fun u32(off: Int): Int = if (little) le32(b, off) else be32(b, off)
        val ifd0 = tiffStart + u32(tiffStart + 4)
        if (ifd0 + 2 > end) return null
        val count = u16(ifd0)
        for (i in 0 until count) {
            val entry = ifd0 + 2 + i * 12
            if (entry + 12 > end) break
            if (u16(entry) == 0x0112) {
                val value = u16(entry + 8)
                return if (value in 1..8) value else null
            }
        }
        return null
    }

    private fun isGif(b: ByteArray) = b.size >= 13 &&
        b.copyOfRange(0, 6).toString(Charsets.US_ASCII).let { it == "GIF87a" || it == "GIF89a" }

    private fun gif(b: ByteArray): Info {
        val width = le16(b, 6); val height = le16(b, 8)
        // 粗略動畫判斷：出現多個 image descriptor 0x2C（掃前段）
        var frames = 0
        for (i in 13 until minOf(b.size, 256 * 1024)) {
            if (b[i] == 0x2C.toByte()) frames++
            if (frames > 1) break
        }
        return Info(Kind.IMAGE, "gif", width, height, animated = frames > 1)
    }

    private fun isWebP(b: ByteArray) = b.size >= 21 &&
        b.copyOfRange(0, 4).toString(Charsets.US_ASCII) == "RIFF" &&
        b.copyOfRange(8, 12).toString(Charsets.US_ASCII) == "WEBP"

    private fun webp(b: ByteArray): Info {
        val chunk = b.copyOfRange(12, 16).toString(Charsets.US_ASCII)
        var width: Int? = null; var height: Int? = null
        var animated = false
        when (chunk) {
            "VP8X" -> {
                if (b.size >= 30) {
                    val flags = b[20].toInt() and 0xFF
                    animated = (flags and 0x02) != 0
                    width = le24(b, 24) + 1
                    height = le24(b, 27) + 1
                }
            }
            "VP8L" -> {
                if (b.size >= 25) {
                    val bits = le32(b, 21)
                    width = (bits and 0x3FFF) + 1
                    height = ((bits shr 14) and 0x3FFF) + 1
                }
            }
            "VP8 " -> {
                // frame tag(3) + magic(3) + scaling/dimensions(4)
                if (b.size >= 30) {
                    width = le16(b, 26) and 0x3FFF
                    height = le16(b, 28) and 0x3FFF
                }
            }
        }
        return Info(
            Kind.IMAGE, "webp", width, height, animated = animated,
            extra = mapOf("編碼" to chunk.trim()),
        )
    }

    private fun isBmp(b: ByteArray) = b.size >= 26 &&
        b[0] == 'B'.code.toByte() && b[1] == 'M'.code.toByte()

    private fun bmp(b: ByteArray): Info {
        val headerSize = le32(b, 14)
        val width: Int; val height: Int; val bpp: Int?
        if (headerSize >= 40) {
            width = le32(b, 18); height = kotlin.math.abs(le32(b, 22))
            bpp = if (b.size >= 30) le16(b, 28) else null
        } else {
            width = le16(b, 18); height = le16(b, 20); bpp = null
        }
        return Info(
            Kind.IMAGE, "bmp", width, height,
            extra = if (bpp != null) mapOf("位元深度" to bpp.toString()) else emptyMap(),
        )
    }

    // ------------------------------------------------------------ 音訊

    private fun isFlac(b: ByteArray) = b.size >= 42 &&
        b.copyOfRange(0, 4).toString(Charsets.US_ASCII) == "fLaC"

    private fun flac(b: ByteArray): Info {
        // STREAMINFO 在第一個 metadata block（offset 8 起 34 bytes）
        val sampleRate = (be32(b, 18) shr 12) and 0xFFFFF
        val channels = ((be32(b, 18) shr 9) and 0x7) + 1
        val totalSamples = ((b[21].toLong() and 0x0F) shl 32) or (be32(b, 22).toLong() and 0xFFFFFFFFL)
        val duration = if (sampleRate > 0 && totalSamples > 0) {
            totalSamples * 1000 / sampleRate
        } else null
        return Info(
            Kind.AUDIO, "flac", durationMs = duration,
            sampleRateHz = if (sampleRate > 0) sampleRate else null,
            channels = channels,
        )
    }

    private fun isOgg(b: ByteArray) = b.size >= 35 &&
        b.copyOfRange(0, 4).toString(Charsets.US_ASCII) == "OggS"

    private fun ogg(b: ByteArray): Info {
        var sampleRate: Int? = null; var channels: Int? = null
        var title: String? = null; var artist: String? = null
        val vorbisAt = indexOfAscii(b, "\u0001vorbis", 0, minOf(b.size, 8192))
        if (vorbisAt >= 0 && vorbisAt + 16 <= b.size) {
            channels = b[vorbisAt + 11].toInt() and 0xFF
            sampleRate = le32(b, vorbisAt + 12)
        }
        // Vorbis comment：TITLE=/ARTIST=（大小寫不敏感掃描）
        val text = b.copyOfRange(0, minOf(b.size, 128 * 1024)).toString(Charsets.UTF_8)
        title = Regex("(?i)TITLE=([^\u0000\n]+)").find(text)?.groupValues?.get(1)?.trim()
        artist = Regex("(?i)ARTIST=([^\u0000\n]+)").find(text)?.groupValues?.get(1)?.trim()
        return Info(
            Kind.AUDIO, "ogg", sampleRateHz = sampleRate, channels = channels,
            title = title, artist = artist,
            warnings = if (vorbisAt < 0) listOf("非 Vorbis 編碼（可能是 Opus），資訊有限") else emptyList(),
        )
    }

    private fun isWav(b: ByteArray) = b.size >= 44 &&
        b.copyOfRange(0, 4).toString(Charsets.US_ASCII) == "RIFF" &&
        b.copyOfRange(8, 12).toString(Charsets.US_ASCII) == "WAVE"

    private fun wav(b: ByteArray, totalSize: Long): Info {
        var channels: Int? = null; var sampleRate: Int? = null
        var byteRate: Int? = null; var dataBytes: Long? = null
        var pos = 12
        while (pos + 8 <= b.size) {
            val id = b.copyOfRange(pos, pos + 4).toString(Charsets.US_ASCII)
            val chunkSize = le32(b, pos + 4).toLong() and 0xFFFFFFFFL
            when (id) {
                "fmt " -> if (pos + 24 <= b.size) {
                    channels = le16(b, pos + 10)
                    sampleRate = le32(b, pos + 12)
                    byteRate = le32(b, pos + 16)
                }
                "data" -> {
                    dataBytes = if (chunkSize == 0xFFFFFFFFL) {
                        totalSize - (pos + 8)
                    } else chunkSize
                    break
                }
            }
            pos += 8 + chunkSize.toInt() + (chunkSize.toInt() and 1)
            if (chunkSize > b.size) break
        }
        val duration = if (byteRate != null && byteRate > 0 && dataBytes != null) {
            dataBytes * 1000 / byteRate
        } else null
        return Info(
            Kind.AUDIO, "wav", durationMs = duration,
            bitrateKbps = byteRate?.let { it * 8 / 1000 },
            sampleRateHz = sampleRate, channels = channels,
        )
    }

    private fun isMp3(b: ByteArray): Boolean {
        if (b.size >= 3 && b.copyOfRange(0, 3).toString(Charsets.US_ASCII) == "ID3") return true
        return b.size >= 2 && b[0] == 0xFF.toByte() && (b[1].toInt() and 0xE0) == 0xE0
    }

    private fun mp3(b: ByteArray, totalSize: Long): Info {
        var title: String? = null; var artist: String? = null; var album: String? = null
        var audioStart = 0
        if (b.size >= 10 && b.copyOfRange(0, 3).toString(Charsets.US_ASCII) == "ID3") {
            val major = b[3].toInt() and 0xFF
            val tagSize = ((b[6].toInt() and 0x7F) shl 21) or ((b[7].toInt() and 0x7F) shl 14) or
                ((b[8].toInt() and 0x7F) shl 7) or (b[9].toInt() and 0x7F)
            audioStart = 10 + tagSize
            var pos = 10
            val end = minOf(b.size, audioStart)
            while (pos + 10 <= end) {
                val id = b.copyOfRange(pos, pos + 4).toString(Charsets.US_ASCII)
                if (id.isBlank() || id[0] == '\u0000') break
                val frameSize = if (major >= 4) {
                    ((b[pos + 4].toInt() and 0x7F) shl 21) or ((b[pos + 5].toInt() and 0x7F) shl 14) or
                        ((b[pos + 6].toInt() and 0x7F) shl 7) or (b[pos + 7].toInt() and 0x7F)
                } else be32(b, pos + 4)
                if (frameSize < 0 || pos + 10 + frameSize > end) break
                if (id in listOf("TIT2", "TPE1", "TALB") && frameSize > 1) {
                    val text = decodeId3Text(b, pos + 10, frameSize)
                    when (id) {
                        "TIT2" -> title = text
                        "TPE1" -> artist = text
                        "TALB" -> album = text
                    }
                }
                pos += 10 + frameSize
            }
        }
        // 找第一個 MPEG audio frame 算 bitrate/sampleRate
        var bitrate: Int? = null; var sampleRate: Int? = null; var channels: Int? = null
        var i = audioStart
        val scanEnd = minOf(b.size - 4, audioStart + 65536)
        while (i < scanEnd) {
            if (b[i] == 0xFF.toByte() && (b[i + 1].toInt() and 0xE0) == 0xE0) {
                val parsed = parseMp3FrameHeader(b, i)
                if (parsed != null) {
                    bitrate = parsed.first; sampleRate = parsed.second; channels = parsed.third
                    break
                }
            }
            i++
        }
        val duration = if (bitrate != null && bitrate > 0) {
            (totalSize - audioStart) * 8 / bitrate // kbps -> ms 近似（CBR）
        } else null
        return Info(
            Kind.AUDIO, "mp3", durationMs = duration, bitrateKbps = bitrate,
            sampleRateHz = sampleRate, channels = channels,
            title = title, artist = artist, album = album,
            warnings = if (bitrate == null) listOf("找不到 MPEG frame，時長/位元率未知") else emptyList(),
        )
    }

    private fun decodeId3Text(b: ByteArray, start: Int, size: Int): String {
        val encoding = b[start].toInt() and 0xFF
        val payload = b.copyOfRange(start + 1, start + size)
        val charset = when (encoding) {
            0 -> Charsets.ISO_8859_1
            1 -> Charsets.UTF_16
            2 -> Charsets.UTF_16BE
            else -> Charsets.UTF_8
        }
        return payload.toString(charset).trim('\u0000', ' ')
    }

    /** 回傳 (bitrateKbps, sampleRateHz, channels)，非合法 frame 回 null。 */
    private fun parseMp3FrameHeader(b: ByteArray, off: Int): Triple<Int, Int, Int>? {
        val h = be32(b, off)
        val versionBits = (h shr 19) and 0x3
        val layerBits = (h shr 17) and 0x3
        val bitrateIdx = (h shr 12) and 0xF
        val sampleIdx = (h shr 10) and 0x3
        val channelMode = (h shr 6) and 0x3
        if (versionBits == 1 || layerBits == 0 || bitrateIdx == 0 || bitrateIdx == 15 || sampleIdx == 3) {
            return null
        }
        val sampleRate = when (versionBits) {
            3 -> intArrayOf(44100, 48000, 32000)[sampleIdx]      // MPEG1
            2 -> intArrayOf(22050, 24000, 16000)[sampleIdx]      // MPEG2
            else -> intArrayOf(11025, 12000, 8000)[sampleIdx]    // MPEG2.5
        }
        // Layer III bitrate 表（最常見）；其他 layer 近似用同一張表標示
        val bitrate = if (versionBits == 3) {
            intArrayOf(0, 32, 40, 48, 56, 64, 80, 96, 112, 128, 160, 192, 224, 256, 320)[bitrateIdx]
        } else {
            intArrayOf(0, 8, 16, 24, 32, 40, 48, 56, 64, 80, 96, 112, 128, 144, 160)[bitrateIdx]
        }
        val channels = if (channelMode == 3) 1 else 2
        return Triple(bitrate, sampleRate, channels)
    }

    private fun isMp4Family(b: ByteArray) = b.size >= 12 &&
        b.copyOfRange(4, 8).toString(Charsets.US_ASCII) == "ftyp"

    private fun m4a(b: ByteArray): Info {
        val brand = b.copyOfRange(8, 12).toString(Charsets.US_ASCII).trim()
        var duration: Long? = null
        val mvhdAt = indexOfAscii(b, "mvhd", 0, b.size)
        if (mvhdAt >= 0 && mvhdAt + 24 <= b.size) {
            val version = b[mvhdAt + 4].toInt() and 0xFF
            if (version == 1 && mvhdAt + 36 <= b.size) {
                val timescale = be32(b, mvhdAt + 24).toLong() and 0xFFFFFFFFL
                val dur = (be32(b, mvhdAt + 28).toLong() shl 32) or
                    (be32(b, mvhdAt + 32).toLong() and 0xFFFFFFFFL)
                if (timescale > 0) duration = dur * 1000 / timescale
            } else {
                val timescale = be32(b, mvhdAt + 16).toLong() and 0xFFFFFFFFL
                val dur = be32(b, mvhdAt + 20).toLong() and 0xFFFFFFFFL
                if (timescale > 0) duration = dur * 1000 / timescale
            }
        }
        val isAudioBrand = brand.startsWith("M4A") || brand.startsWith("M4B") ||
            brand.startsWith("mp42") || brand.startsWith("isom")
        return Info(
            if (isAudioBrand) Kind.AUDIO else Kind.UNKNOWN,
            if (brand.startsWith("M4")) "m4a" else "mp4",
            durationMs = duration,
            extra = mapOf("brand" to brand),
            warnings = if (duration == null) listOf("mvhd 不在檔頭範圍，時長未知") else emptyList(),
        )
    }

    // ------------------------------------------------------------ 位元組工具

    private fun be16(b: ByteArray, off: Int): Int =
        ((b[off].toInt() and 0xFF) shl 8) or (b[off + 1].toInt() and 0xFF)

    private fun be32(b: ByteArray, off: Int): Int =
        ((b[off].toInt() and 0xFF) shl 24) or ((b[off + 1].toInt() and 0xFF) shl 16) or
            ((b[off + 2].toInt() and 0xFF) shl 8) or (b[off + 3].toInt() and 0xFF)

    private fun le16(b: ByteArray, off: Int): Int =
        (b[off].toInt() and 0xFF) or ((b[off + 1].toInt() and 0xFF) shl 8)

    private fun le24(b: ByteArray, off: Int): Int =
        (b[off].toInt() and 0xFF) or ((b[off + 1].toInt() and 0xFF) shl 8) or
            ((b[off + 2].toInt() and 0xFF) shl 16)

    private fun le32(b: ByteArray, off: Int): Int =
        (b[off].toInt() and 0xFF) or ((b[off + 1].toInt() and 0xFF) shl 8) or
            ((b[off + 2].toInt() and 0xFF) shl 16) or ((b[off + 3].toInt() and 0xFF) shl 24)

    private fun indexOfAscii(b: ByteArray, needle: String, from: Int, until: Int): Int {
        val n = needle.toByteArray(Charsets.US_ASCII)
        val end = minOf(until, b.size) - n.size
        var i = from
        while (i <= end) {
            var matched = true
            for (j in n.indices) if (b[i + j] != n[j]) { matched = false; break }
            if (matched) return i
            i++
        }
        return -1
    }
}
