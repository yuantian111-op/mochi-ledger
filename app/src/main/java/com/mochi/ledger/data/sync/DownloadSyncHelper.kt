package com.mochi.ledger.data.sync

import android.content.Context
import android.net.Uri
import com.mochi.ledger.parser.ZipCryptoDecryptor
object DownloadSyncHelper {
    fun readFileBytes(context: Context, uri: Uri): ByteArray {
        return context.contentResolver.openInputStream(uri)?.use { input ->
            val output = java.io.ByteArrayOutputStream()
            val buffer = ByteArray(32 * 1024)
            while (true) {
                val n = input.read(buffer)
                if (n < 0) break
                require(output.size() + n <= 50 * 1024 * 1024) { "文件过大，请选择 50 MB 以内的文件" }
                output.write(buffer, 0, n)
            }
            output.toByteArray()
        }
            ?: throw IllegalArgumentException("无法读取文件内容")
    }

    fun isZipBytes(bytes: ByteArray): Boolean {
        return bytes.size >= 4 && bytes[0] == 0x50.toByte() && bytes[1] == 0x4B.toByte() && bytes[2] == 0x03.toByte() && bytes[3] == 0x04.toByte()
    }

    fun isZip(raw: ByteArray): Boolean = isZipBytes(raw)

    fun unwrapToCsvBytes(raw: ByteArray, zipPassword: String = ""): ByteArray {
        if (!isZipBytes(raw)) return raw
        val files = ZipCryptoDecryptor.extractFiles(raw, zipPassword)
        val picked = ZipCryptoDecryptor.pickBillCsv(files)
            ?: throw IllegalArgumentException("压缩包内未找到账单 CSV 文件")
        return picked.second
    }
}
