package com.mochi.ledger.parser

/**
 * 从通知文本中提取微信支付账单 ZIP 的解压码（通常为 6 位数字）。
 * 仅匹配带「解压码/解压密码/提取码」等明确关键词的数字，避免把短信验证码等其他数字误当密码。
 */
object ZipPasscodeExtractor {
    private val PATTERNS = listOf(
        Regex("(?:解压码|解压密码|解压缩密码|提取码|解压口令)[^0-9]{0,12}([0-9]{4,8})"),
        Regex("密码[^0-9]{0,8}([0-9]{6})")
    )

    fun extract(text: String): String? {
        if (text.isBlank()) return null
        for (p in PATTERNS) {
            val m = p.find(text)
            if (m != null) return m.groupValues[1]
        }
        return null
    }
}
