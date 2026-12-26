package com.mochi.ledger.data.backup

import java.security.SecureRandom
import javax.crypto.AEADBadTagException
import javax.crypto.Cipher
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.PBEKeySpec

object BackupCrypto {
    private val MAGIC = byteArrayOf('M'.code.toByte(), 'C'.code.toByte(), 'B'.code.toByte(), 'K'.code.toByte(), '0'.code.toByte(), '1'.code.toByte())
    const val SALT_LEN = 16
    const val IV_LEN = 12
    const val ITERATIONS = 120_000
    const val HEADER_LEN = 6 + SALT_LEN + IV_LEN // 34 字节

    private val random = SecureRandom()

    private fun deriveKey(password: CharArray, salt: ByteArray): ByteArray {
        val spec = PBEKeySpec(password, salt, ITERATIONS, 256)
        return SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256").generateSecret(spec).encoded
    }

    fun encrypt(plainText: String, password: CharArray): ByteArray {
        require(password.isNotEmpty()) { "备份口令不能为空" }
        val salt = ByteArray(SALT_LEN).also { random.nextBytes(it) }
        val iv = ByteArray(IV_LEN).also { random.nextBytes(it) }
        val keyBytes = deriveKey(password, salt)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, javax.crypto.spec.SecretKeySpec(keyBytes, "AES"), GCMParameterSpec(128, iv))
        val cipherBytes = cipher.doFinal(plainText.toByteArray(Charsets.UTF_8))
        return MAGIC + salt + iv + cipherBytes
    }

    @Throws(AEADBadTagException::class, IllegalArgumentException::class)
    fun decrypt(container: ByteArray, password: CharArray): String {
        if (container.size < HEADER_LEN + 16) throw IllegalArgumentException("备份文件长度不足或已损坏")
        for (i in MAGIC.indices) {
            if (container[i] != MAGIC[i]) throw IllegalArgumentException("不是有效的 MCBK01 备份文件（文件头不匹配）")
        }
        val salt = container.copyOfRange(6, 6 + SALT_LEN)
        val iv = container.copyOfRange(6 + SALT_LEN, HEADER_LEN)
        val cipherBytes = container.copyOfRange(HEADER_LEN, container.size)
        val keyBytes = deriveKey(password, salt)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, javax.crypto.spec.SecretKeySpec(keyBytes, "AES"), GCMParameterSpec(128, iv))
        val plain = cipher.doFinal(cipherBytes) // 口令错误时抛 AEADBadTagException
        return String(plain, Charsets.UTF_8)
    }
}
