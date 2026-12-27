package com.mochi.ledger.data.sync

import android.content.Context
import android.net.Uri
import com.mochi.ledger.parser.ZipCryptoDecryptor
import java.io.ByteArrayOutputStream

object DownloadSyncHelper {
    const val MAX_RAW_FILE_BYTES = 50 * 1024 * 1024
    const val MAX_ZIP_ENTRY_BYTES = 20 * 1024 * 1024
    const val MAX_ZIP_TOTAL_BYTES = 20L * 1024 * 1024
    const val MAX_ZIP_ENTRY_COUNT = 64

    fun readFileBytes(context: Context, uri: Uri): ByteArray {
        return context.contentResolver.openInputStream(uri)?.use { input ->
            ByteArrayOutputStream().use { output ->
                val buffer = ByteArray(32 * 1024)
                while (true) {
                    val n = input.read(buffer)
                    if (n < 0) break
                    require(output.size() + n <= MAX_RAW_FILE_BYTES) { "文件过大，请选择 50 MB 以内的文件" }
                    output.write(buffer, 0, n)
                }
                output.toByteArray()
            }
        } ?: throw IllegalArgumentException("无法读取文件内容")
    }

    fun isZipBytes(bytes: ByteArray): Boolean {
        return bytes.size >= 4 && bytes[0] == 0x50.toByte() && bytes[1] == 0x4B.toByte() && bytes[2] == 0x03.toByte() && bytes[3] == 0x04.toByte()
    }

    fun isZip(raw: ByteArray): Boolean = isZipBytes(raw)

    /** 校验 ZIP 条目路径，阻止绝对路径、盘符及 `..` 目录穿越 */
    fun validateZipEntryPath(entryName: String): String {
        val normalized = entryName.replace('\\', '/')
        if (normalized.isBlank() || normalized.contains('\u0000')) {
            throw IllegalArgumentException("压缩包内包含无效文件名")
        }
        if (normalized.startsWith("/") || Regex("^[A-Za-z]:").containsMatchIn(normalized)) {
            throw IllegalArgumentException("压缩包内包含不安全的绝对路径：$entryName")
        }
        val segments = normalized.split('/')
        if (segments.any { it == ".." }) {
            throw IllegalArgumentException("压缩包内包含不安全的目录穿越路径：$entryName")
        }
        return normalized
    }

    fun unwrapToCsvBytes(raw: ByteArray, zipPassword: String = ""): ByteArray {
        if (!isZipBytes(raw)) return raw
        val files = ZipCryptoDecryptor.extractFiles(
            zipBytes = raw,
            password = zipPassword,
            maxEntryBytes = MAX_ZIP_ENTRY_BYTES,
            maxTotalBytes = MAX_ZIP_TOTAL_BYTES,
            maxEntryCount = MAX_ZIP_ENTRY_COUNT
        )
        var total = 0L
        for ((name, data) in files) {
            validateZipEntryPath(name)
            require(data.size <= MAX_ZIP_ENTRY_BYTES) { "压缩包内单文件超过 20 MB 安全上限：$name" }
            total += data.size
            require(total <= MAX_ZIP_TOTAL_BYTES) { "压缩包解压总大小超过 20 MB 安全上限" }
        }
        val picked = ZipCryptoDecryptor.pickBillCsv(files)
            ?: throw IllegalArgumentException("压缩包内未找到账单 CSV 文件")
        return picked.second
    }
}
