package com.mochi.ledger.parser

import org.json.JSONObject
import java.time.Instant
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.temporal.ChronoUnit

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

/**
 * 语境锚定金额提取器：
 * 1) 优先尝试规则自定义非默认正则；
 * 2) 屏蔽「余额 / 可用余额 / 原价 / 优惠 / 立减 / 满减 / 抵扣 / 省 / 额度」等干扰金额；
 * 3) 按「实付/实扣」>「消费/付款/支付/扣款/收款/到账/退款」>「强货币符号」优先级提取；
 * 4) 支持 ¥/￥/RMB/CNY/USD/$/人民币/元、整数与 1~2 位小数。
 */
object AnchoredAmountExtractor {
    private const val NUM_BODY = "([0-9]+(?:,[0-9]{3})*(?:\\.[0-9]{1,2})?)"
    private const val CURRENCY_PREFIX = "(?:[¥￥\\$]|RMB|CNY|USD|人民币)\\s*"
    private const val SEP = "[:：]?\\s*(?:已|共|为)?\\s*"

    private val MONEY_SIGNAL_RE = Regex(
        "(?:[¥￥\\$]|RMB|CNY|USD|人民币)\\s*[0-9]+(?:,[0-9]{3})*(?:\\.[0-9]{1,2})?|[0-9]+(?:,[0-9]{3})*(?:\\.[0-9]{1,2})?\\s*元|金额[:：]?\\s*[0-9]+(?:,[0-9]{3})*(?:\\.[0-9]{1,2})?",
        RegexOption.IGNORE_CASE
    )

    private val INTERFERENCE_RE = Regex(
        "(?:可用余额|账户余额|活期余额|当前余额|余额|剩余额度|可用额度|信用额度|原价|优惠金额|已优惠|优惠|立减|满减|抵扣|已省|节省|省了?|返现|赠送|最高|满)\\s*[:：]?\\s*(?:人民币|RMB|CNY|USD|[¥￥\\$])?\\s*$NUM_BODY\\s*(?:元)?",
        RegexOption.IGNORE_CASE
    )

    private val TIER1_ANCHORS = listOf(
        Regex("(?:实付金额|实付|实扣金额|实扣|实际支付|实际扣款|实际付款|应付金额|应付)$SEP(?:$CURRENCY_PREFIX)?$NUM_BODY\\s*(?:元)?", RegexOption.IGNORE_CASE)
    )

    private val TIER2_ANCHORS = listOf(
        Regex("(?:退款金额|收款金额|付款金额|支付金额|扣款金额|交易金额|转账金额|消费金额|入账金额|出账金额|支出金额|金额)$SEP(?:$CURRENCY_PREFIX)?$NUM_BODY\\s*(?:元)?", RegexOption.IGNORE_CASE),
        Regex("(?:退款|原路退回|退回|支付成功|付款成功|支付完成|支付了?|付款了?|转账了?|已支付|交易成功|扣款成功|扣费成功|已扣费|已扣款|实收|收款|到账|扣款|扣费|转出|消费|支出|收入|入账|汇入|转入|还款成功)$SEP(?:$CURRENCY_PREFIX)?$NUM_BODY\\s*(?:元)?", RegexOption.IGNORE_CASE)
    )

    private val TIER3_STRONG = listOf(
        Regex("$CURRENCY_PREFIX$NUM_BODY", RegexOption.IGNORE_CASE),
        Regex("$NUM_BODY\\s*元")
    )

    fun hasMoneySignal(text: String): Boolean = MONEY_SIGNAL_RE.containsMatchIn(text)

    fun parseAmountCents(raw: String?): Long? {
        if (raw.isNullOrBlank()) return null
        val cleaned = raw
            .replace("CNY", "", ignoreCase = true)
            .replace("USD", "", ignoreCase = true)
            .replace("$", "")
            .trim()
        return MoneyUtils.parseToCents(cleaned)
    }

    fun extract(text: String, customPattern: String? = null, allowBareNumber: Boolean = false): Long? {
        if (text.isBlank()) return null
        val excludedRanges = collectInterferenceRanges(text)

        // 1) 若规则自带了非默认的定制正则，优先尝试
        if (!customPattern.isNullOrBlank() &&
            customPattern != NotificationParser.DEFAULT_AMOUNT_REGEX &&
            customPattern != NotificationParser.GENERIC_NUM_AMOUNT_REGEX
        ) {
            val customMatch = NotificationParser.safeFindAll(customPattern, text).firstOrNull { mr ->
                val raw = if (mr.groupValues.size > 1) mr.groupValues[1] else mr.value
                !overlapsExcluded(mr.range, excludedRanges) &&
                    Regex("[¥￥\\u0024元]|RMB|CNY|USD|人民币|金额", RegexOption.IGNORE_CASE).containsMatchIn(mr.value) &&
                    (parseAmountCents(raw) ?: 0L) > 0L
            }
            if (customMatch != null) {
                val raw = if (customMatch.groupValues.size > 1) customMatch.groupValues[1] else customMatch.value
                parseAmountCents(raw)?.takeIf { it > 0L }?.let { return it }
            }
        }

        // 2) Tier 1：实付 / 实扣 / 实际支付
        findAnchored(TIER1_ANCHORS, text, excludedRanges)?.let { return it }

        // 3) Tier 2：明确字段名或交易动词邻近金额
        findAnchored(TIER2_ANCHORS, text, excludedRanges)?.let { return it }

        // 4) Tier 3：强货币锚点（跳过干扰金额）
        findAnchored(TIER3_STRONG, text, excludedRanges)?.let { return it }

        // 5) 定向句式已切出纯金额片段时允许无货币符号数字
        if (allowBareNumber) {
            val bare = Regex("^\\s*$NUM_BODY\\s*$").find(text)
            if (bare != null) {
                parseAmountCents(bare.groupValues[1])?.takeIf { it > 0L }?.let { return it }
            }
        }
        return null
    }

    private fun collectInterferenceRanges(text: String): List<IntRange> {
        return INTERFERENCE_RE.findAll(text).map { mr ->
            // 仅屏蔽干扰词后面的数字部分范围，防止误伤同一句里紧跟的其它金额
            mr.groups[1]?.range ?: mr.range
        }.toList()
    }

    private fun overlapsExcluded(range: IntRange, excluded: List<IntRange>): Boolean {
        return excluded.any { ex -> range.first <= ex.last && range.last >= ex.first }
    }

    private fun findAnchored(patterns: List<Regex>, text: String, excluded: List<IntRange>): Long? {
        for (re in patterns) {
            for (mr in re.findAll(text)) {
                val numGroup = mr.groups[1] ?: continue
                if (overlapsExcluded(numGroup.range, excluded)) continue
                val cents = parseAmountCents(numGroup.value)
                if (cents != null && cents > 0L) return cents
            }
        }
        return null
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
                    merchantRegex = if (o.isNull("merchant_regex")) null else o.optString("merchant_regex", "").ifBlank { null },
                    payMethodRegex = if (o.isNull("pay_method_regex")) null else o.optString("pay_method_regex", "").ifBlank { null }
                )
            )
        }
        list.sortedByDescending { it.priority }
    }

    fun parse(packageName: String, title: String, content: String, postTime: Long?, fallbackNowMs: Long): ParseResult {
        val text = listOf(title, content).filter { it.isNotBlank() }.joinToString("\n")
        if (text.isBlank()) return ParseResult.Fail("EMPTY_TEXT")
        val refMs = postTime ?: fallbackNowMs
        val occurredAt = extractOccurredAt(text, refMs) ?: refMs
        // 非微信/支付宝包名的来源（短信发件号 955xx 或银行/电商 App）统一映射到 BANK_SMS 规则命名空间
        val pkgForRule = if (packageName == "com.tencent.mm" || packageName == "com.eg.android.AlipayGphone") packageName else "BANK_SMS"

        // 优先处理带明确方向的平台句式，避免把优惠金额或银行卡余额当成本次扣款。
        val platform = pkgForRule != "BANK_SMS"
        val isExplicitRefund = REFUND_STRONG_WORDS.any { it in text }
        if (platform && !internalKeywords.isInternal(text) && !isExplicitRefund) {
            val directed = Regex(
                "(?:您|你)?向\\s*(?![你您](?:\\s|转账|支付|付款))([^，。\\n]{1,40}?)\\s*(?:支付了?|付款了?|转账了?)\\s*[:：]?\\s*((?:[¥￥\\$]|RMB|CNY|USD|人民币)?\\s*[0-9,]+(?:\\.[0-9]{1,2})?\\s*元?)",
                RegexOption.IGNORE_CASE
            ).find(text)
            if (directed != null) {
                val cents = AnchoredAmountExtractor.extract(directed.groupValues[2], allowBareNumber = true)
                if (cents != null) {
                    return ParseResult.Ok(
                        ParsedTx(
                            kind = ParsedKind.EXPENSE,
                            amountCents = cents,
                            merchant = cleanMerchant(directed.groupValues[1]),
                            payMethod = extractGroup(text, "(?:支付方式|付款方式)[:：]?\\s*\\n?\\s*([^，。\\n]+)")?.let { cleanMerchant(it) },
                            orderNo = extractOrderNo(text),
                            occurredAt = occurredAt
                        ),
                        "directed_payment"
                    )
                }
            }
            if (listOf("自动扣费成功", "自动续费成功", "已扣费", "扣费成功", "转账成功").any { it in text }) {
                val cents = AnchoredAmountExtractor.extract(text)
                if (cents != null) {
                    return ParseResult.Ok(
                        ParsedTx(
                            kind = ParsedKind.EXPENSE,
                            amountCents = cents,
                            merchant = extractGroup(text, "(?:商户全称|商户|收款方|服务商)[:：]?\\s*\\n?\\s*([^，。\\n]+)")?.let { cleanMerchant(it) },
                            payMethod = extractGroup(text, "(?:支付方式|付款方式)[:：]?\\s*\\n?\\s*([^，。\\n]+)")?.let { cleanMerchant(it) },
                            orderNo = extractOrderNo(text),
                            occurredAt = occurredAt
                        ),
                        "confirmed_debit"
                    )
                }
            }
            val incoming = listOf(
                "收款到账", "收款成功", "收款金额", "微信收款", "收到转账", "向你转账",
                "转账到账", "转账已收款", "已收款", "已领取红包", "收到红包", "[微信红包]",
                "微信红包", "收钱到账", "二维码收款"
            )
            if (incoming.any { text.contains(it) }) {
                val cents = AnchoredAmountExtractor.extract(text)
                if (cents != null) {
                    return ParseResult.Ok(
                        ParsedTx(
                            kind = ParsedKind.INCOME,
                            amountCents = cents,
                            merchant = extractGroup(text, "(?:付款方|转账方|来自)[:：]?\\s*\\n?\\s*([^，。\\n ]+)")?.let { cleanMerchant(it) }
                                ?: inferMerchantFromTitle(title),
                            orderNo = extractOrderNo(text),
                            occurredAt = occurredAt
                        ),
                        "platform_income"
                    )
                }
            }
        }

        for (rule in rules) {
            if (rule.packageName != "*" && rule.packageName != pkgForRule) continue
            if (rule.requiredAny.isNotEmpty() && rule.requiredAny.none { text.contains(it, ignoreCase = true) }) continue
            if (rule.excludeAny.any { text.contains(it, ignoreCase = true) }) continue

            val amount = AnchoredAmountExtractor.extract(text, rule.amountRegex)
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

        // 若命中内部流转词但规则未覆盖（如零钱通转入/余额宝转出/还款），仍交由 DedupEngine 标 EXCLUDED
        if (internalKeywords.isInternal(text)) {
            val amount = AnchoredAmountExtractor.extract(text)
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

    private fun extractGroup(text: String, pattern: String?): String? {
        if (pattern.isNullOrBlank()) return null
        val m = safeFind(pattern, text) ?: return null
        return if (m.groupValues.size > 1) {
            m.groupValues.drop(1).firstOrNull { it.isNotBlank() }
        } else {
            m.value
        }
    }

    fun extractOrderNo(text: String): String? {
        val m = safeFind("(?:交易单号|交易号|订单号|商户单号|流水号)[:：]?\\s*([A-Za-z0-9_-]{10,48})", text) ?: return null
        val v = m.groupValues[1].trim()
        return if (v.any { it.isDigit() }) v else null
    }

    private fun extractOccurredAt(text: String, refMs: Long): Long? {
        val zone = ZoneId.of("Asia/Shanghai")
        // 1) yyyy-MM-dd HH:mm(:ss) 或 yyyy/MM/dd HH:mm(:ss)
        safeFind("(\\d{4}[-/]\\d{1,2}[-/]\\d{1,2}\\s+\\d{1,2}:\\d{2}(?::\\d{2})?)", text)?.let { mr ->
            val raw = mr.groupValues[1].replace('/', '-').replace(Regex("\\s+"), " ").trim()
            val patterns = listOf("yyyy-MM-dd HH:mm:ss", "yyyy-M-d H:mm:ss", "yyyy-MM-dd HH:mm", "yyyy-M-d H:mm")
            for (p in patterns) {
                try {
                    return LocalDateTime.parse(raw, DateTimeFormatter.ofPattern(p)).atZone(zone).toInstant().toEpochMilli()
                } catch (_: Exception) { }
            }
        }
        // 2) 中文完整日期：2026年12月27日 14:20(:30)
        safeFind("(\\d{4})年(\\d{1,2})月(\\d{1,2})日\\s*(\\d{1,2}):(\\d{2})(?::(\\d{2}))?", text)?.let { mr ->
            return runCatching {
                val (y, mo, d, h, mi, sec) = mr.destructured
                LocalDateTime.of(y.toInt(), mo.toInt(), d.toInt(), h.toInt(), mi.toInt(), sec.ifEmpty { "0" }.toInt())
                    .atZone(zone).toInstant().toEpochMilli()
            }.getOrNull()
        }
        // 3) 月日时间：12月27日 14:20 或 12-27 14:20
        val refDate = Instant.ofEpochMilli(refMs).atZone(zone).toLocalDate()
        safeFind("(\\d{1,2})[月\\-](\\d{1,2})日?\\s*(\\d{1,2}):(\\d{2})(?::(\\d{2}))?", text)?.let { mr ->
            return runCatching {
                val (mo, d, h, mi, sec) = mr.destructured
                var date = LocalDate.of(refDate.year, mo.toInt(), d.toInt())
                if (ChronoUnit.DAYS.between(refDate, date) > 2) date = date.minusYears(1)
                date.atTime(h.toInt(), mi.toInt(), sec.ifEmpty { "0" }.toInt()).atZone(zone).toInstant().toEpochMilli()
            }.getOrNull()
        }
        return null
    }

    private fun cleanMerchant(s: String): String? {
        var raw = s.trim()
        for (anchor in listOf(" 支付方式", " 付款方式", " 交易时间", " 支付时间", " 金额", " 备注", " 商户单号")) {
            val idx = raw.indexOf(anchor)
            if (idx > 0) raw = raw.substring(0, idx)
        }
        val t = raw.trim().trimEnd('。', '，', ',', ';', '；').trim()
        if (t.isEmpty() || t.length > 60) return null
        if (GENERIC_TITLES.any { t == it } || FIELD_LABELS.any { t == it || t == "$it：" || t == "$it:" }) return null
        return t
    }

    private fun inferMerchantFromTitle(title: String): String? {
        val t = PaymentNotification.normalizeTitle(title)
        if (t.isEmpty() || t in GENERIC_TITLES || t.length > 30) return null
        if (t.contains("支付") || t.contains("通知") || t.contains("凭证") || t.contains("到账")) return null
        return t
    }

    companion object {
        const val DEFAULT_AMOUNT_REGEX = "(?:¥|￥|RMB)\\s*([0-9]+(?:,[0-9]{3})*(?:\\.[0-9]{1,2})?)"
        const val GENERIC_NUM_AMOUNT_REGEX = "([0-9]+(?:,[0-9]{3})*(?:\\.[0-9]{1,2})?)\\s*元"
        val STRONG_AMOUNT_PATTERNS = listOf(
            "(?:[¥￥\\$]|RMB|CNY|USD|人民币)\\s*([0-9]+(?:,[0-9]{3})*(?:\\.[0-9]{1,2})?)",
            "金额[:：]?\\s*([0-9]+(?:,[0-9]{3})*(?:\\.[0-9]{1,2})?)",
            "([0-9]+(?:,[0-9]{3})*(?:\\.[0-9]{1,2})?)\\s*元"
        )
        private val REFUND_STRONG_WORDS = listOf("退款成功", "已退款", "退款到账", "原路退回", "退款 ¥", "退款￥", "退款金额")
        private val FIELD_LABELS = setOf("支付方式", "付款方式", "交易时间", "支付时间", "金额", "备注", "商户单号", "交易单号", "商户", "收款方")
        val GENERIC_TITLES = setOf("微信支付", "支付宝", "服务通知", "支付凭证", "微信支付凭证", "收款到账", "交易提醒", "扣款通知", "动账通知", "微信", "公众号", "服务号")

        fun safeFind(pattern: String, text: String): MatchResult? {
            return try {
                Regex(pattern).find(text)
            } catch (_: Exception) {
                null
            }
        }

        fun safeFindAll(pattern: String, text: String): Sequence<MatchResult> {
            return try {
                Regex(pattern).findAll(text)
            } catch (_: Exception) {
                emptySequence()
            }
        }

        private fun readStringList(arr: org.json.JSONArray?): List<String> {
            if (arr == null) return emptyList()
            return (0 until arr.length()).map { arr.optString(it) }.filter { it.isNotBlank() }
        }
    }
}
