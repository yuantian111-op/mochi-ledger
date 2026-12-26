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

    fun extractFiles(zipBytes: ByteArray, password: String): Map<String, ByteArray> {
        val eocd = findEocd(zipBytes)
        val entryCount = u16(zipBytes, eocd + 10)
        val cdOffset = u32(zipBytes, eocd + 16).toInt()
        if (cdOffset <= 0 || cdOffset >= zipBytes.size) throw ZipFormatException("ZIP 中央目录偏移异常")

        val result = linkedMapOf<String, ByteArray>()
        var pos = cdOffset
        for (idx in 0 until entryCount) {
            if (pos + 46 > zipBytes.size || u32(zipBytes, pos) != 0x02014b50L) {
                throw ZipFormatException("ZIP 中央目录条目损坏")
            }
            val flag = u16(zipBytes, pos + 8)
            val method = u16(zipBytes, pos + 10)
            val modTime = u16(zipBytes, pos + 12)
            val crcExpected = u32(zipBytes, pos + 16)
            val compSize = u32(zipBytes, pos + 20).toInt()
            val uncompSize = u32(zipBytes, pos + 24).toInt()
            val fnLen = u16(zipBytes, pos + 28)
            val extraLen = u16(zipBytes, pos + 30)
            val commentLen = u16(zipBytes, pos + 32)
            val localOffset = u32(zipBytes, pos + 42).toInt()

            val nameBytes = zipBytes.copyOfRange(pos + 46, pos + 46 + fnLen)
            val isUtf8 = (flag and 0x800) != 0
            val name = String(nameBytes, if (isUtf8) Charsets.UTF_8 else charset("GB18030")).replace('\\', '/')
            pos += 46 + fnLen + extraLen + commentLen

            if (name.endsWith("/")) continue // 跳过目录项
            if ((flag and 0x1) == 0) {
                // 未加密条目（部分 zip 混合打包），直接按未加密方式读取
                result[name] = readEntry(zipBytes, localOffset, compSize, method, uncompSize, crcExpected, flag, modTime, null)
            } else {
                result[name] = readEntry(zipBytes, localOffset, compSize, method, uncompSize, crcExpected, flag, modTime, password.toByteArray(Charsets.UTF_8))
            }
        }
        return result
    }

    private fun readEntry(
        data: ByteArray, localOffset: Int, compSize: Int, method: Int, uncompSize: Int,
        crcExpected: Long, flag: Int, modTime: Int, password: ByteArray?
    ): ByteArray {
        if (localOffset + 30 > data.size || u32(data, localOffset) != 0x04034b50L) {
            throw ZipFormatException("ZIP 本地文件头损坏")
        }
        val lfn = u16(data, localOffset + 26)
        val lex = u16(data, localOffset + 28)
        val dataStart = localOffset + 30 + lfn + lex
        val dataEnd = dataStart + compSize
        if (dataEnd > data.size) throw ZipFormatException("ZIP 条目数据越界")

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
            0 -> rawPayload
            8 -> {
                try {
                    val inflater = Inflater(true)
                    InflaterInputStream(ByteArrayInputStream(rawPayload), inflater).use { ins ->
                        val out = ByteArrayOutputStreamCompat(uncompSize)
                        val buf = ByteArray(4096)
                        var n = ins.read(buf)
                        while (n >= 0) {
                            out.write(buf, 0, n)
                            n = ins.read(buf)
                        }
                        out.toByteArray()
                    }
                } catch (e: Exception) {
                    throw ZipFormatException("解压数据流失败：${e.message}")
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
