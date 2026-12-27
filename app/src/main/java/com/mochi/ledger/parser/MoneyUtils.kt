package com.mochi.ledger.parser

import java.math.BigDecimal
import java.math.RoundingMode

object MoneyUtils {
    /** 解析含 ¥/￥/RMB/CNY/逗号/「元」的金额文本为整数正分；失败或 <=0 返回 null */
    fun parseToCents(raw: String?): Long? {
        val cleaned = normalizeAmountToken(raw) ?: return null
        return try {
            val bd = BigDecimal(cleaned).setScale(2, RoundingMode.HALF_UP)
            val cents = bd.movePointRight(2).longValueExact()
            if (cents > 0L) cents else null
        } catch (_: Exception) {
            null
        }
    }

    /** 统一金额解析（CSV/截屏等场景）：支持千分位、¥/￥/RMB/CNY、前导正负号与 Unicode 减号，返回正整数分 */
    fun parseAbsToCents(raw: String?): Long? {
        val cleaned = normalizeAmountToken(raw)?.removePrefix("+")?.removePrefix("-") ?: return null
        if (cleaned.isEmpty()) return null
        return try {
            val bd = BigDecimal(cleaned).setScale(2, RoundingMode.HALF_UP)
            val cents = kotlin.math.abs(bd.movePointRight(2).longValueExact())
            if (cents > 0L) cents else null
        } catch (_: Exception) {
            null
        }
    }

    private fun normalizeAmountToken(raw: String?): String? {
        if (raw.isNullOrBlank()) return null
        val cleaned = raw
            .replace("¥", "")
            .replace("￥", "")
            .replace("RMB", "", ignoreCase = true)
            .replace("CNY", "", ignoreCase = true)
            .replace("人民币", "")
            .replace("元", "")
            .replace(",", "")
            .replace("\u2212", "-")
            .replace("\u00A0", "")
            .replace("\u3000", "")
            .replace(" ", "")
            .trim()
        return cleaned.ifEmpty { null }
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
