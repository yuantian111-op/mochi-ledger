package com.mochi.ledger.parser

import org.json.JSONObject
import java.time.LocalDateTime
import java.time.ZoneId
import java.time.format.DateTimeFormatter

enum class ParsedKind { EXPENSE, INCOME, REFUND }

data class ParsedTx(
    val kind: ParsedKind,
    val amountCents: Long,
    val merchant: String?,
    val payMethod: String? = null,
    val orderNo: String? = null,
    val occurredAt: Long
)

sealed class ParseResult {
    data class Ok(val tx: ParsedTx, val ruleId: String) : ParseResult()
    data class Fail(val reason: String) : ParseResult()
}

data class ParserRule(
    val id: String,
    val packageName: String,
    val priority: Int,
    val kind: ParsedKind,
    val requiredAny: List<String>,
    val excludeAny: List<String>,
    val amountRegex: String,
    val merchantRegex: String?,
    val payMethodRegex: String?
)

data class InternalKeywords(
    val expenseKeywords: List<String>,
    val incomeKeywords: List<String>
) {
    fun isInternal(text: String): Boolean {
        return expenseKeywords.any { it.isNotBlank() && text.contains(it, ignoreCase = true) } ||
            incomeKeywords.any { it.isNotBlank() && text.contains(it, ignoreCase = true) }
    }

    companion object {
        fun fromJson(json: String): InternalKeywords {
            val obj = JSONObject(json)
            fun readArr(key: String): List<String> {
                val arr = obj.optJSONArray(key) ?: return emptyList()
                return (0 until arr.length()).map { arr.optString(it) }.filter { it.isNotBlank() }
            }
            return InternalKeywords(readArr("internal_expense_keywords"), readArr("internal_income_keywords"))
        }
    }
}

class NotificationParser(
    rulesJson: String,
    val internalKeywords: InternalKeywords = InternalKeywords(emptyList(), emptyList())
) {
    private val rules: List<ParserRule> = run {
        val root = JSONObject(rulesJson)
        val arr = root.getJSONArray("rules")
        val list = mutableListOf<ParserRule>()
        for (i in 0 until arr.length()) {
            val o = arr.getJSONObject(i)
            val kind = when (o.getString("kind")) {
                "EXPENSE" -> ParsedKind.EXPENSE
                "INCOME" -> ParsedKind.INCOME
                else -> ParsedKind.REFUND
            }
            list.add(
                ParserRule(
                    id = o.getString("id"),
                    packageName = o.optString("package_name", "*"),
                    priority = o.optInt("priority", 0),
                    kind = kind,
                    requiredAny = readStringList(o.optJSONArray("required_any")),
                    excludeAny = readStringList(o.optJSONArray("exclude_any")),
                    amountRegex = o.optString("amount_regex", DEFAULT_AMOUNT_REGEX),
                    merchantRegex = if (o.isNull("merchant_regex")) null else o.optString("merchant_regex", null),
                    payMethodRegex = if (o.isNull("pay_method_regex")) null else o.optString("pay_method_regex", null)
                )
            )
        }
        list.sortedByDescending { it.priority }
    }

    fun parse(packageName: String, title: String, content: String, postTime: Long?, fallbackNowMs: Long): ParseResult {
        val text = listOf(title, content).filter { it.isNotBlank() }.joinToString("\n")
        if (text.isBlank()) return ParseResult.Fail("EMPTY_TEXT")
        val occurredAt = extractOccurredAt(text) ?: postTime ?: fallbackNowMs
        // 非微信/支付宝包名的来源（短信发件号 955xx 或 BANK_SMS 标识）统一映射到 BANK_SMS 规则命名空间
        val pkgForRule = if (packageName == "com.tencent.mm" || packageName == "com.eg.android.AlipayGphone") packageName else "BANK_SMS"

        // 优先处理带明确方向的付款句式，避免把优惠金额或银行卡余额当成本次扣款。
        val platform = pkgForRule != "BANK_SMS"
        if (platform && !internalKeywords.isInternal(text) && !text.contains("退款")) {
            val directed = Regex("(?:您|你)?向\\s*([^，。\\n]{1,40}?)\\s*(?:支付了?|付款了?|转账了?)\\s*[:：]?\\s*([¥￥]?[0-9,]+(?:\\.[0-9]{1,2})?元?)").find(text)
            if (directed != null) {
                val value = directed.groupValues[2]
                val cents = findAmount(value, DEFAULT_AMOUNT_REGEX)
                if (cents != null) return ParseResult.Ok(ParsedTx(ParsedKind.EXPENSE, cents,
                    cleanMerchant(directed.groupValues[1]), extractGroup(text, "(?:支付方式|付款方式)[:：]?\\s*([^，。\\n]+)"),
                    extractOrderNo(text), occurredAt), "directed_payment")
            }
            if (listOf("自动扣费成功", "自动续费成功", "已扣费", "扣费成功", "转账成功").any { it in text }) {
                val cents = findAmount(text, DEFAULT_AMOUNT_REGEX)
                if (cents != null) return ParseResult.Ok(ParsedTx(ParsedKind.EXPENSE, cents,
                    extractGroup(text, "(?:商户|收款方|服务商)[:：]?\\s*([^，。\\n]+)")?.let { cleanMerchant(it) },
                    orderNo = extractOrderNo(text), occurredAt = occurredAt), "confirmed_debit")
            }
            val incoming = listOf("收款到账", "收款成功", "收款金额", "微信收款", "收到转账", "转账到账", "转账已收款", "已领取红包", "收到红包", "收钱到账", "二维码收款")
            if (incoming.any { text.contains(it) }) {
                val cents = findAmount(text, DEFAULT_AMOUNT_REGEX)
                if (cents != null) return ParseResult.Ok(ParsedTx(ParsedKind.INCOME, cents,
                    extractGroup(text, "(?:付款方|转账方|来自)[:：]?\\s*([^，。\\n ]+)")?.let { cleanMerchant(it) },
                    orderNo = extractOrderNo(text), occurredAt = occurredAt), "platform_income")
            }
        }
        for (rule in rules) {
            if (rule.packageName != "*" && rule.packageName != pkgForRule) continue
            if (rule.requiredAny.isNotEmpty() && rule.requiredAny.none { text.contains(it, ignoreCase = true) }) continue
            if (rule.excludeAny.any { text.contains(it, ignoreCase = true) }) continue

            val amount = findAmount(text, rule.amountRegex)
            if (amount == null || amount <= 0L) continue

            val merchant = extractGroup(text, rule.merchantRegex)?.let { cleanMerchant(it) }
                ?: inferMerchantFromTitle(title)
            val payMethod = extractGroup(text, rule.payMethodRegex)?.let { cleanMerchant(it) }
            val orderNo = extractOrderNo(text)

            return ParseResult.Ok(
                ParsedTx(
                    kind = rule.kind,
                    amountCents = amount,
                    merchant = merchant,
                    payMethod = payMethod,
                    orderNo = orderNo,
                    occurredAt = occurredAt
                ),
                rule.id
            )
        }

        // 若命中内部流转词但规则未覆盖（如零钱通/余额宝/还款），仍判为 INTERNAL 走定性（用 REFUND/EXPENSE 承载，由 DedupEngine 标 EXCLUDED）
        if (internalKeywords.isInternal(text)) {
            val amount = findAmount(text, DEFAULT_AMOUNT_REGEX) ?: findAmount(text, GENERIC_NUM_AMOUNT_REGEX)
            if (amount != null && amount > 0L) {
                return ParseResult.Ok(
                    ParsedTx(
                        kind = ParsedKind.EXPENSE,
                        amountCents = amount,
                        merchant = inferMerchantFromTitle(title),
                        occurredAt = occurredAt
                    ),
                    "internal_fallback"
                )
            }
        }
        return ParseResult.Fail("NO_MATCHING_RULE")
    }

    private fun findAmount(text: String, pattern: String): Long? {
        // 强货币锚点优先（顺序：¥/￥/RMB 前缀 -> 「金额：」前缀 -> 数字+「元」后缀），
        // 严禁裸数字匹配（否则会误抓「商户1」「7-ELEVEN」「3元店」里的数字当金额）
        for (p in STRONG_AMOUNT_PATTERNS) {
            val m = safeFind(p, text)
            if (m != null && m.groupValues.size > 1) {
                val cents = MoneyUtils.parseToCents(m.groupValues[1])
                if (cents != null && cents > 0L) return cents
            }
        }
        // 自定义规则正则兜底：仅当匹配到的整体字符串含 ¥/￥/元/RMB 锚点才认可，杜绝抓纯数字
        val m = safeFind(pattern, text)
        if (m != null && Regex("[¥￥元]|RMB", RegexOption.IGNORE_CASE).containsMatchIn(m.value)) {
            val raw = if (m.groupValues.size > 1) m.groupValues[1] else m.value
            val cents = MoneyUtils.parseToCents(raw)
            if (cents != null && cents > 0L) return cents
        }
        return null
    }

    private fun extractGroup(text: String, pattern: String?): String? {
        if (pattern.isNullOrBlank()) return null
        val m = safeFind(pattern, text) ?: return null
        return if (m.groupValues.size > 1) m.groupValues[1] else m.value
    }

    fun extractOrderNo(text: String): String? {
        val m = safeFind("(?:交易单号|交易号|订单号)[:：]?\\s*([0-9]{16,32})", text) ?: return null
        return m.groupValues[1]
    }

    private fun extractOccurredAt(text: String): Long? {
        val zone = ZoneId.of("Asia/Shanghai")
        val full = safeFind("(\\d{4}-\\d{1,2}-\\d{1,2}\\s+\\d{1,2}:\\d{2}(?::\\d{2})?)", text)
        if (full != null) {
            val raw = full.groupValues[1].replace(Regex("\\s+"), " ").trim()
            val patterns = listOf("yyyy-MM-dd HH:mm:ss", "yyyy-M-d H:mm:ss", "yyyy-MM-dd HH:mm", "yyyy-M-d H:mm")
            for (p in patterns) {
                try {
                    val dt = LocalDateTime.parse(raw, DateTimeFormatter.ofPattern(p))
                    return dt.atZone(zone).toInstant().toEpochMilli()
                } catch (_: Exception) { }
            }
        }
        return null
    }

    private fun cleanMerchant(s: String): String? {
        var raw = s.trim()
        // 后置截断残余字段锚点（防同一行空格分隔的其他字段混入商户名）
        for (anchor in listOf(" 支付方式", " 付款方式", " 交易时间", " 支付时间", " 金额", " 备注", " 商户单号")) {
            val idx = raw.indexOf(anchor)
            if (idx > 0) raw = raw.substring(0, idx)
        }
        val t = raw.trim().trimEnd('。', '，', ',', ';', '；').trim()
        if (t.isEmpty() || t.length > 60) return null
        if (GENERIC_TITLES.any { t == it }) return null
        return t
    }

    private fun inferMerchantFromTitle(title: String): String? {
        val t = title.trim()
        if (t.isEmpty() || t in GENERIC_TITLES || t.length > 30) return null
        if (t.contains("支付") || t.contains("通知") || t.contains("凭证") || t.contains("到账")) return null
        return t
    }

    companion object {
        const val DEFAULT_AMOUNT_REGEX = "(?:¥|￥|RMB)\\s*([0-9]+(?:,[0-9]{3})*(?:\\.[0-9]{1,2})?)"
        const val GENERIC_NUM_AMOUNT_REGEX = "([0-9]+(?:,[0-9]{3})*(?:\\.[0-9]{1,2})?)\\s*元"
        val STRONG_AMOUNT_PATTERNS = listOf(
            "(?:[¥￥]|RMB)\\s*([0-9]+(?:,[0-9]{3})*(?:\\.[0-9]{1,2})?)",
            "金额[:：]?\\s*([0-9]+(?:,[0-9]{3})*(?:\\.[0-9]{1,2})?)",
            "([0-9]+(?:,[0-9]{3})*(?:\\.[0-9]{1,2})?)\\s*元"
        )
        val GENERIC_TITLES = setOf("微信支付", "支付宝", "服务通知", "支付凭证", "微信支付凭证", "收款到账", "交易提醒", "扣款通知", "动账通知")

        fun safeFind(pattern: String, text: String): MatchResult? {
            return try {
                Regex(pattern).find(text)
            } catch (_: Exception) {
                null
            }
        }

        private fun readStringList(arr: org.json.JSONArray?): List<String> {
            if (arr == null) return emptyList()
            return (0 until arr.length()).map { arr.optString(it) }.filter { it.isNotBlank() }
        }
    }
}
