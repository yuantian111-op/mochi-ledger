package com.mochi.ledger.parser

import java.io.ByteArrayInputStream
import java.util.zip.CRC32
import java.util.zip.Inflater
import java.util.zip.InflaterInputStream

class ZipPasswordException(message: String) : Exception(message)
class ZipFormatException(message: String) : Exception(message)

/**
 * 纯 Kotlin 实现 PKZIP 传统加密（ZipCrypto）ZIP 包解压。
 * 零第三方依赖，支持 Store(0) 与 Deflate(8)，兼容 UTF-8 与 GBK 文件名、数据描述符 flag(bit 3)。
 * 通过解析中央目录获取偏移与 CRC/压缩后大小，不依赖本地头中的 size 字段。
 */
object ZipCryptoDecryptor {
    const val DEFAULT_MAX_ENTRY_BYTES = 20 * 1024 * 1024
    const val DEFAULT_MAX_TOTAL_BYTES = 20L * 1024 * 1024
    const val DEFAULT_MAX_ENTRY_COUNT = 64

    private val CRC_TABLE = IntArray(256) { n ->
        var c = n
        repeat(8) { c = if (c and 1 != 0) (0xEDB88320.toInt() xor (c ushr 1)) else (c ushr 1) }
        c
    }

    private fun crc32Byte(crc: Int, b: Int): Int = (crc ushr 8) xor CRC_TABLE[(crc xor b) and 0xFF]

    private class Keys(password: ByteArray) {
        var k0 = 0x12345678
        var k1 = 0x23456789
        var k2 = 0x34567890

        init {
            for (b in password) update(b.toInt() and 0xFF)
        }

        private fun update(b: Int) {
            k0 = crc32Byte(k0, b)
            k1 = ((k1 + (k0 and 0xFF)) * 134775813 + 1) and 0xFFFFFFFF.toInt()
            k2 = crc32Byte(k2, (k1 ushr 24) and 0xFF)
        }

        fun decryptByte(c: Int): Int {
            val temp = (k2 or 2) and 0xFFFF
            val plain = c xor ((temp * (temp xor 1)) ushr 8) and 0xFF
            update(plain)
            return plain
        }
    }

    private fun u16(b: ByteArray, off: Int): Int =
        (b[off].toInt() and 0xFF) or ((b[off + 1].toInt() and 0xFF) shl 8)

    private fun u32(b: ByteArray, off: Int): Long {
        var v = 0L
        for (i in 3 downTo 0) v = (v shl 8) or (b[off + i].toLong() and 0xFF)
        return v
    }

    private fun findEocd(data: ByteArray): Int {
        val minPos = (data.size - 65557).coerceAtLeast(0)
        var i = data.size - 22
        while (i >= minPos) {
            if (u32(data, i) == 0x06054b50L) return i
            i--
        }
        throw ZipFormatException("不是有效的 ZIP 文件（找不到中央目录结尾标识）")
    }

    private fun validateEntryPath(name: String) {
        if (name.isBlank() || name.contains('\u0000')) {
            throw ZipFormatException("ZIP 条目文件名无效")
        }
        if (name.startsWith("/") || Regex("^[A-Za-z]:").containsMatchIn(name)) {
            throw ZipFormatException("ZIP 条目包含不安全的绝对路径：$name")
        }
        if (name.split('/').any { it == ".." }) {
            throw ZipFormatException("ZIP 条目包含不安全的路径穿越：$name")
        }
    }

    fun extractFiles(
        zipBytes: ByteArray,
        password: String,
        maxEntryBytes: Int = DEFAULT_MAX_ENTRY_BYTES,
        maxTotalBytes: Long = DEFAULT_MAX_TOTAL_BYTES,
        maxEntryCount: Int = DEFAULT_MAX_ENTRY_COUNT
    ): Map<String, ByteArray> {
        val eocd = findEocd(zipBytes)
        val entryCount = u16(zipBytes, eocd + 10)
        if (entryCount > maxEntryCount) {
            throw ZipFormatException("ZIP 条目数量超过安全上限（最多 $maxEntryCount 个）")
        }
        val cdOffsetLong = u32(zipBytes, eocd + 16)
        if (cdOffsetLong <= 0L || cdOffsetLong >= zipBytes.size.toLong()) {
            throw ZipFormatException("ZIP 中央目录偏移异常")
        }
        val cdOffset = cdOffsetLong.toInt()

        val result = linkedMapOf<String, ByteArray>()
        var totalUncompressedBytes = 0L
        var pos = cdOffset
        for (idx in 0 until entryCount) {
            if (pos + 46 > zipBytes.size || u32(zipBytes, pos) != 0x02014b50L) {
                throw ZipFormatException("ZIP 中央目录条目损坏")
            }
            val flag = u16(zipBytes, pos + 8)
            val method = u16(zipBytes, pos + 10)
            val modTime = u16(zipBytes, pos + 12)
            val crcExpected = u32(zipBytes, pos + 16)
            val compSizeLong = u32(zipBytes, pos + 20)
            val uncompSizeLong = u32(zipBytes, pos + 24)
            val fnLen = u16(zipBytes, pos + 28)
            val extraLen = u16(zipBytes, pos + 30)
            val commentLen = u16(zipBytes, pos + 32)
            val localOffsetLong = u32(zipBytes, pos + 42)
            if (compSizeLong > Int.MAX_VALUE || localOffsetLong > Int.MAX_VALUE) {
                throw ZipFormatException("ZIP 条目长度异常")
            }
            if (pos + 46 + fnLen > zipBytes.size) {
                throw ZipFormatException("ZIP 文件名长度越界")
            }

            val nameBytes = zipBytes.copyOfRange(pos + 46, pos + 46 + fnLen)
            val isUtf8 = (flag and 0x800) != 0
            val name = String(nameBytes, if (isUtf8) Charsets.UTF_8 else charset("GB18030")).replace('\\', '/')
            pos += 46 + fnLen + extraLen + commentLen

            validateEntryPath(name)
            if (name.endsWith("/")) continue // 跳过目录项
            if (uncompSizeLong > maxEntryBytes.toLong()) {
                throw ZipFormatException("ZIP 单文件解压大小超过上限（${maxEntryBytes / (1024 * 1024)} MB）：$name")
            }
            val remainingTotal = (maxTotalBytes - totalUncompressedBytes).coerceAtLeast(0L)
            val allowedEntryBytes = minOf(maxEntryBytes.toLong(), remainingTotal).toInt()
            if (allowedEntryBytes <= 0 && uncompSizeLong > 0L) {
                throw ZipFormatException("ZIP 解压总大小超过上限（${maxTotalBytes / (1024 * 1024)} MB）")
            }

            val plain = if ((flag and 0x1) == 0) {
                // 未加密条目（部分 zip 混合打包），直接按未加密方式读取
                readEntry(zipBytes, localOffsetLong.toInt(), compSizeLong.toInt(), method, uncompSizeLong.toInt(), crcExpected, flag, modTime, null, allowedEntryBytes)
            } else {
                readEntry(zipBytes, localOffsetLong.toInt(), compSizeLong.toInt(), method, uncompSizeLong.toInt(), crcExpected, flag, modTime, password.toByteArray(Charsets.UTF_8), allowedEntryBytes)
            }
            totalUncompressedBytes += plain.size.toLong()
            if (totalUncompressedBytes > maxTotalBytes) {
                throw ZipFormatException("ZIP 解压总大小超过上限（${maxTotalBytes / (1024 * 1024)} MB）")
            }
            result[name] = plain
        }
        return result
    }

    private fun readEntry(
        data: ByteArray, localOffset: Int, compSize: Int, method: Int, uncompSize: Int,
        crcExpected: Long, flag: Int, modTime: Int, password: ByteArray?, maxAllowedBytes: Int
    ): ByteArray {
        if (localOffset < 0 || localOffset + 30 > data.size || u32(data, localOffset) != 0x04034b50L) {
            throw ZipFormatException("ZIP 本地文件头损坏")
        }
        val lfn = u16(data, localOffset + 26)
        val lex = u16(data, localOffset + 28)
        val dataStartLong = localOffset.toLong() + 30L + lfn.toLong() + lex.toLong()
        val dataEndLong = dataStartLong + compSize.toLong()
        if (dataStartLong < 0L || dataEndLong > data.size.toLong()) {
            throw ZipFormatException("ZIP 条目数据越界")
        }
        val dataStart = dataStartLong.toInt()
        val dataEnd = dataEndLong.toInt()

        val rawPayload: ByteArray
        if (password != null) {
            if (compSize < 13) throw ZipFormatException("加密条目长度异常")
            val keys = Keys(password)
            val headerDec = ByteArray(12)
            for (i in 0 until 12) headerDec[i] = keys.decryptByte(data[dataStart + i].toInt() and 0xFF).toByte()
            val checkByte = if ((flag and 0x08) != 0) (modTime shr 8) and 0xFF else ((crcExpected ushr 24) and 0xFFL).toInt()
            if ((headerDec[11].toInt() and 0xFF) != checkByte) {
                throw ZipPasswordException("解压密码不正确（校验字节不匹配）")
            }
            val payload = ByteArray(compSize - 12)
            for (i in 0 until payload.size) {
                payload[i] = keys.decryptByte(data[dataStart + 12 + i].toInt() and 0xFF).toByte()
            }
            rawPayload = payload
        } else {
            rawPayload = data.copyOfRange(dataStart, dataEnd)
        }

        val plain: ByteArray = when (method) {
            0 -> {
                if (rawPayload.size > maxAllowedBytes) {
                    throw ZipFormatException("ZIP 解压内容超过安全上限，疑似 Zip Bomb")
                }
                rawPayload
            }
            8 -> {
                val inflater = Inflater(true)
                try {
                    ByteArrayInputStream(rawPayload).use { bais ->
                        InflaterInputStream(bais, inflater).use { ins ->
                            val out = ByteArrayOutputStreamCompat(minOf(uncompSize, maxAllowedBytes))
                            val buf = ByteArray(4096)
                            var written = 0L
                            while (true) {
                                val n = ins.read(buf)
                                if (n < 0) break
                                written += n.toLong()
                                if (written > maxAllowedBytes.toLong()) {
                                    throw ZipFormatException("ZIP 解压内容超过安全上限，疑似 Zip Bomb")
                                }
                                out.write(buf, 0, n)
                            }
                            out.toByteArray()
                        }
                    }
                } catch (e: ZipFormatException) {
                    throw e
                } catch (e: Exception) {
                    throw ZipFormatException("解压数据流失败：${e.message}")
                } finally {
                    inflater.end()
                }
            }
            else -> throw ZipFormatException("暂不支持的 ZIP 压缩方式：$method（仅支持标准 Deflate/Store）")
        }

        val crc = CRC32()
        crc.update(plain)
        if (crc.value != crcExpected) {
            throw ZipPasswordException("文件 CRC 校验失败（密码错误或文件损坏）")
        }
        return plain
    }

    /** 从解压出的文件中挑选最合适的账单 CSV（优先含表头特征的 CSV） */
    fun pickBillCsv(files: Map<String, ByteArray>): Pair<String, ByteArray>? {
        if (files.isEmpty()) return null
        val candidates = files.entries.filter { it.key.endsWith(".csv", ignoreCase = true) }.ifEmpty { files.entries.toList() }
        for ((name, bytes) in candidates) {
            val head = String(bytes.copyOfRange(0, minOf(bytes.size, 4096)), Charsets.UTF_8)
            val (encName, decoded) = CsvBillParser.decodeCsvBytes(bytes.copyOfRange(0, minOf(bytes.size, 16384)))
            val sample = if (decoded.length >= 32) decoded else String(bytes, charset(if (encName.startsWith("GB")) "GB18030" else "UTF-8"))
            if (sample.contains("交易单号") || sample.contains("交易号")) return name to bytes
        }
        return candidates.firstOrNull()?.let { it.key to it.value }
    }

    private class ByteArrayOutputStreamCompat(sizeHint: Int) {
        private val baos = java.io.ByteArrayOutputStream(sizeHint.coerceAtLeast(256).coerceAtMost(16 * 1024 * 1024))
        fun write(b: ByteArray, off: Int, len: Int) = baos.write(b, off, len)
        fun toByteArray(): ByteArray = baos.toByteArray()
    }
}
