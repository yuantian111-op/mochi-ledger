package com.mochi.ledger.parser

import java.math.BigDecimal
import java.math.RoundingMode

object MoneyUtils {
    /** 解析含 ¥/￥/逗号/「元」的金额文本为整数分；失败返回 null */
    fun parseToCents(raw: String?): Long? {
        if (raw.isNullOrBlank()) return null
        val cleaned = raw.replace("¥", "").replace("￥", "")
            .replace("RMB", "", ignoreCase = true)
            .replace("人民币", "").replace("元", "")
            .replace(",", "").replace(" ", "").trim()
        if (cleaned.isEmpty()) return null
        return try {
            val bd = BigDecimal(cleaned).setScale(2, RoundingMode.HALF_UP)
            val cents = bd.movePointRight(2).longValueExact()
            if (cents > 0L) cents else null
        } catch (_: Exception) {
            null
        }
    }

    fun centsToPlainYuan(cents: Long): String {
        return BigDecimal.valueOf(cents).divide(BigDecimal(100)).setScale(2, RoundingMode.HALF_UP).toPlainString()
    }

    fun formatYuan(cents: Long, withSign: Boolean = false, symbol: String = "¥"): String {
        val absVal = kotlin.math.abs(cents)
        val bd = BigDecimal.valueOf(absVal).divide(BigDecimal(100)).setScale(2, RoundingMode.HALF_UP)
        val body = java.text.DecimalFormat("#,##0.00", java.text.DecimalFormatSymbols(java.util.Locale.US)).format(bd)
        val sign = when {
            !withSign -> if (cents < 0) "-" else ""
            cents > 0 -> "+"
            cents < 0 -> "-"
            else -> ""
        }
        return "$sign$symbol$body"
    }
}
