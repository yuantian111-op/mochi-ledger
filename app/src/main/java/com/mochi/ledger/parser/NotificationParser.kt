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
        "(?:[¥￥\\$]|RMB|CNY|USD|人民币)\\s*[0-9]+(?:,[0-9]{3})*(?:\\.[0-9]{1,2})?" +
            "|[0-9]+(?:,[0-9]{3})*(?:\\.[0-9]{1,2})?\\s*元" +
            "|金额[:：]?\\s*[0-9]+(?:,[0-9]{3})*(?:\\.[0-9]{1,2})?" +
            "|(?:实付|实扣|付款|支付|消费|支出|扣款|扣费|转出|收款|收钱|到账|退款|退回|提现|存入|进账|出账|支取|取款|汇出|扣划|代扣|贷记|借记|快捷支付|网上支付|网银支付|手机支付|扫码支付|转账|缴费|刷卡|代付|入账|转入|汇入)(?:成功|完成)?\\s*[:：]?\\s*(?:了|共|为)?\\s*(?:[0-9]{1,3}(?:,[0-9]{3})+|[0-9]{1,7})(?:\\.[0-9]{1,2})?(?![0-9%年月日时分秒天笔条次个张折位/:\\-])" +
            "|(?:付款给|支付给|转账给)\\s*[^，。\\n:：]{1,24}?\\s*(?:[0-9]{1,3}(?:,[0-9]{3})+|[0-9]{1,7})(?:\\.[0-9]{1,2})?(?![0-9%年月日时分秒天笔条次个张折位/:\\-])" +
            "|(?<![0-9A-Za-z])-\\s*[0-9]+(?:,[0-9]{3})*\\.[0-9]{2}(?![0-9])",
        RegexOption.IGNORE_CASE
    )

    private val INTERFERENCE_RE = Regex(
        "(?:交易后余额|卡内余额|账面余额|可取余额|剩余本金|可用余额|账户余额|活期余额|当前余额|余额|剩余额度|可用额度|信用额度|原价|优惠金额|已优惠|优惠券|优惠|最高立减|立减|满减|抵扣|预计可省|已省|节省|省了?|返现|赠送|金币|积分|最高|满)\\s*[:：]?\\s*(?:人民币|RMB|CNY|USD|[¥￥\\$])?\\s*$NUM_BODY\\s*(?:元)?",
        RegexOption.IGNORE_CASE
    )

    private val TIER1_ANCHORS = listOf(
        Regex("(?:实付金额|实付|实扣金额|实扣|实际支付|实际扣款|实际付款|应付金额|应付)$SEP(?:$CURRENCY_PREFIX)?$NUM_BODY\\s*(?:元)?", RegexOption.IGNORE_CASE)
    )

    private val TIER2_ANCHORS = listOf(
        Regex("(?:退款金额|收款金额|付款金额|支付金额|扣款金额|交易金额|转账金额|消费金额|入账金额|出账金额|支出金额|提现金额|金额)$SEP(?:$CURRENCY_PREFIX)?$NUM_BODY\\s*(?:元)?", RegexOption.IGNORE_CASE),
        Regex("(?:退款|原路退回|退回|成功支付|成功付款|支付成功|付款成功|支付完成|花呗消费|花呗付款|刷卡消费|刷卡|消费了|支付了?|付款了?|转账了?|已付款|已支付|交易成功|扣款成功|扣费成功|已扣费|已扣款|实收|收款|到账|扣款|扣费|转出|消费|支出|收入|入账|汇入|转入|还款成功|提现|存入|进账|出账|支取|取款|汇出|扣划|代扣|贷记|借记|快捷支付|网上支付|网银支付|手机支付|扫码支付|转账|缴费|代付)$SEP(?:$CURRENCY_PREFIX)?$NUM_BODY\\s*(?:元)?", RegexOption.IGNORE_CASE)
    )

    private val TIER3_STRONG = listOf(
        Regex("$CURRENCY_PREFIX$NUM_BODY", RegexOption.IGNORE_CASE),
        Regex("$NUM_BODY\\s*元"),
        Regex("(?<![0-9A-Za-z])-\\s*([0-9]+(?:,[0-9]{3})*\\.[0-9]{2})(?![0-9])")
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
            val payTo = Regex(
                "(?:付款给|支付给|转账给)\\s*([^，。\\n：:¥￥\\$]{1,30}?)\\s*[:：]?\\s*((?:[¥￥\\$]|RMB|CNY|USD|人民币)?\\s*[0-9]+(?:,[0-9]{3})*(?:\\.[0-9]{1,2})?\\s*元?)",
                RegexOption.IGNORE_CASE
            ).find(text)
            if (payTo != null) {
                val cents = AnchoredAmountExtractor.extract(payTo.groupValues[2], allowBareNumber = true)
                if (cents != null) {
                    return ParseResult.Ok(
                        ParsedTx(
                            kind = ParsedKind.EXPENSE,
                            amountCents = cents,
                            merchant = cleanMerchant(payTo.groupValues[1]),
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
            val explicitExpense = listOf(
                "付款成功", "支付成功", "已付款", "已支付", "扣款成功", "成功付款", "成功支付"
            )
            if (incoming.any { text.contains(it) } && explicitExpense.none { text.contains(it) }) {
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
            if (rule.requiredAny.isNotEmpty() && rule.requiredAny.none { matchesCardSafeToken(text, it) }) continue
            if (rule.excludeAny.any { matchesCardSafeToken(text, it) }) continue

            val amount = AnchoredAmountExtractor.extract(text, rule.amountRegex)
            if (amount == null || amount <= 0L) continue

            val merchant = extractMerchant(text, rule.merchantRegex)
                ?: inferMerchantFromTitle(title)
                ?: if (internalKeywords.isInternal(text)) inferInternalMerchant(text, pkgForRule) else null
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

        // 若命中内部流转词但规则未覆盖（如零钱通转入/余额宝转出/提现/还款），仍交由 DedupEngine 标 EXCLUDED
        if (internalKeywords.isInternal(text)) {
            val amount = AnchoredAmountExtractor.extract(text)
            if (amount != null && amount > 0L) {
                val payMethod = extractGroup(text, "(?:收款银行|到账银行卡|支付方式|付款方式)[:：]?\\s*\\n?\\s*([^\\n，。；]+)")?.let { cleanMerchant(it) }
                    ?: extractGroup(text, "尾号\\s*[0-9]{3,6}")?.let { cleanMerchant(it) }
                val orderNo = extractOrderNo(text)
                val merchant = inferMerchantFromTitle(title) ?: inferInternalMerchant(text, pkgForRule)
                return ParseResult.Ok(
                    ParsedTx(
                        kind = ParsedKind.EXPENSE,
                        amountCents = amount,
                        merchant = merchant,
                        payMethod = payMethod,
                        orderNo = orderNo,
                        occurredAt = occurredAt
                    ),
                    "internal_fallback"
                )
            }
        }
        return ParseResult.Fail("NO_MATCHING_RULE")
    }

    private fun matchesCardSafeToken(text: String, token: String): Boolean {
        return when (token) {
            "借记" -> text.replace("借记卡", "").replace("借记账户", "").contains("借记", ignoreCase = true)
            "贷记" -> text.replace("贷记卡", "").replace("贷记账户", "").contains("贷记", ignoreCase = true)
            else -> text.contains(token, ignoreCase = true)
        }
    }

    private fun inferInternalMerchant(text: String, pkgForRule: String): String? {
        return when {
            text.contains("信用卡还款") -> "信用卡还款"
            text.contains("花呗还款") -> "花呗还款"
            text.contains("白条还款") -> "白条还款"
            text.contains("余额充值") -> "余额充值"
            text.contains("零钱充值") || text.contains("充值零钱") -> "零钱充值"
            text.contains("零钱提现") -> "零钱提现"
            text.contains("银行卡提现") -> "银行卡提现"
            text.contains("提现") -> if (pkgForRule == "com.tencent.mm") "零钱提现" else "银行卡提现"
            text.contains("零钱通") -> "零钱通"
            text.contains("余额宝") -> "余额宝"
            text.contains("还款") -> "还款"
            else -> null
        }
    }

    private fun extractMerchant(text: String, pattern: String?): String? {
        if (pattern.isNullOrBlank()) return null
        val branches = splitTopLevelAlternation(pattern)
        for (branch in branches) {
            val candidate = extractGroup(text, branch)?.let { cleanMerchant(it) }
            if (candidate != null) return candidate
        }
        return null
    }

    private fun splitTopLevelAlternation(pattern: String): List<String> {
        val parts = mutableListOf<String>()
        var start = 0
        var depth = 0
        var inCharClass = false
        var escaped = false
        for (i in pattern.indices) {
            val ch = pattern[i]
            if (escaped) {
                escaped = false
                continue
            }
            when (ch) {
                '\\' -> escaped = true
                '[' -> inCharClass = true
                ']' -> inCharClass = false
                '(' -> if (!inCharClass) depth++
                ')' -> if (!inCharClass && depth > 0) depth--
                '|' -> if (!inCharClass && depth == 0) {
                    val seg = pattern.substring(start, i)
                    if (seg.isNotBlank()) parts.add(seg)
                    start = i + 1
                }
            }
        }
        val tail = pattern.substring(start)
        if (tail.isNotBlank()) parts.add(tail)
        return parts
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

    private fun isNonTxDateContext(text: String, matchStart: Int): Boolean {
        val lookbackStart = (matchStart - 10).coerceAtLeast(0)
        val prefix = text.substring(lookbackStart, matchStart)
        return NON_TX_DATE_SKIP_RE.containsMatchIn(prefix)
    }

    private fun hasTradeTimeLabelPrefix(text: String, matchStart: Int): Boolean {
        val lookbackStart = (matchStart - 10).coerceAtLeast(0)
        val prefix = text.substring(lookbackStart, matchStart)
        return TRADE_TIME_LABEL_PREFIX_RE.containsMatchIn(prefix)
    }

    private fun isAcceptableNotifDate(ts: Long, refMs: Long, isLabeled: Boolean, zone: ZoneId): Boolean {
        if (isLabeled) {
            val year = Instant.ofEpochMilli(ts).atZone(zone).year
            val refYear = Instant.ofEpochMilli(refMs).atZone(zone).year
            return year in 2018..(refYear + 1)
        }
        return kotlin.math.abs(ts - refMs) <= MAX_NOTIF_DATE_DRIFT_MS
    }

    private fun extractOccurredAt(text: String, refMs: Long): Long? {
        val zone = ZoneId.of("Asia/Shanghai")
        val candidates = mutableListOf<Pair<Boolean, Long>>()

        // 1) yyyy-MM-dd HH:mm(:ss) 或 yyyy/MM/dd HH:mm(:ss)
        for (mr in safeFindAll("(\\d{4}[-/]\\d{1,2}[-/]\\d{1,2}\\s+\\d{1,2}:\\d{2}(?::\\d{2})?)", text)) {
            if (isNonTxDateContext(text, mr.range.first)) continue
            val isLabeled = hasTradeTimeLabelPrefix(text, mr.range.first)
            val raw = mr.groupValues[1].replace('/', '-').replace(Regex("\\s+"), " ").trim()
            val patterns = listOf("yyyy-MM-dd HH:mm:ss", "yyyy-M-d H:mm:ss", "yyyy-MM-dd HH:mm", "yyyy-M-d H:mm")
            var parsed: Long? = null
            for (p in patterns) {
                try {
                    parsed = LocalDateTime.parse(raw, DateTimeFormatter.ofPattern(p)).atZone(zone).toInstant().toEpochMilli()
                    break
                } catch (_: Exception) { }
            }
            if (parsed != null && isAcceptableNotifDate(parsed, refMs, isLabeled, zone)) {
                if (isLabeled) return parsed
                candidates.add(false to parsed)
            }
        }
        // 2) 中文完整日期：2026年12月27日 14:20(:30)
        for (mr in safeFindAll("(\\d{4})年(\\d{1,2})月(\\d{1,2})日\\s*(\\d{1,2}):(\\d{2})(?::(\\d{2}))?", text)) {
            if (isNonTxDateContext(text, mr.range.first)) continue
            val isLabeled = hasTradeTimeLabelPrefix(text, mr.range.first)
            val parsed = runCatching {
                val (y, mo, d, h, mi, sec) = mr.destructured
                LocalDateTime.of(y.toInt(), mo.toInt(), d.toInt(), h.toInt(), mi.toInt(), sec.ifEmpty { "0" }.toInt())
                    .atZone(zone).toInstant().toEpochMilli()
            }.getOrNull()
            if (parsed != null && isAcceptableNotifDate(parsed, refMs, isLabeled, zone)) {
                if (isLabeled) return parsed
                candidates.add(false to parsed)
            }
        }
        // 3) 月日时间：12月27日 14:20 或 12-27 14:20（前加 (?<!\d) 边界防从单号截出假月日）
        val refDate = Instant.ofEpochMilli(refMs).atZone(zone).toLocalDate()
        for (mr in safeFindAll("(?<!\\d)(\\d{1,2})[月\\-](\\d{1,2})日?\\s*(\\d{1,2}):(\\d{2})(?::(\\d{2}))?", text)) {
            if (isNonTxDateContext(text, mr.range.first)) continue
            val isLabeled = hasTradeTimeLabelPrefix(text, mr.range.first)
            val parsed = runCatching {
                val (mo, d, h, mi, sec) = mr.destructured
                var date = LocalDate.of(refDate.year, mo.toInt(), d.toInt())
                if (ChronoUnit.DAYS.between(refDate, date) > 2) date = date.minusYears(1)
                date.atTime(h.toInt(), mi.toInt(), sec.ifEmpty { "0" }.toInt()).atZone(zone).toInstant().toEpochMilli()
            }.getOrNull()
            if (parsed != null && isAcceptableNotifDate(parsed, refMs, isLabeled, zone)) {
                if (isLabeled) return parsed
                candidates.add(false to parsed)
            }
        }
        return candidates.firstOrNull()?.second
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
        var t = PaymentNotification.normalizeTitle(title)
        if (t.isEmpty()) return null
        var stripped = true
        while (stripped && t.isNotEmpty()) {
            stripped = false
            for (suffix in TITLE_REMINDER_SUFFIXES) {
                if (t.endsWith(suffix)) {
                    t = t.removeSuffix(suffix).trim()
                    stripped = true
                    break
                }
            }
        }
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
        private const val MAX_NOTIF_DATE_DRIFT_MS = 48L * 3_600_000L
        private val NON_TX_DATE_SKIP_RE = Regex("有效期|截止|到期|活动|预计")
        private val TRADE_TIME_LABEL_PREFIX_RE = Regex("(?:交易时间|支付时间|付款时间|转账时间|收款时间|扣款时间|提现时间|申请时间|到账时间|创建时间)[:：\\s]*$")
        private val REFUND_STRONG_WORDS = listOf("退款成功", "已退款", "退款到账", "原路退回", "退款 ¥", "退款￥", "退款金额")
        private val TITLE_REMINDER_SUFFIXES = listOf("交易提醒", "动账提醒", "交易通知", "消费提醒", "动账通知")
        private val FIELD_LABELS = setOf("支付方式", "付款方式", "交易时间", "支付时间", "金额", "备注", "商户单号", "交易单号", "商户", "收款方")
        val GENERIC_TITLES = setOf("微信支付", "支付宝", "服务通知", "支付凭证", "微信支付凭证", "收款到账", "交易提醒", "扣款通知", "动账通知", "微信", "公众号", "服务号", "异地")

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
