package com.mochi.ledger.domain.classify

import com.mochi.ledger.domain.model.CategoryModel
import com.mochi.ledger.domain.model.CategoryRuleModel
import com.mochi.ledger.domain.model.TxType
import java.time.Instant
import java.time.ZoneId
import java.time.ZonedDateTime
import java.util.concurrent.ConcurrentHashMap

data class ClassifyResult(
    val categoryId: Long?,
    val confidence: String, // HIGH / LOW
    val status: String,     // CONFIRMED / PENDING
    val matchedRuleId: Long? = null
)

object ClassifyEngine {
    private const val MAX_REGEX_CACHE = 256
    private val regexCache = ConcurrentHashMap<String, Regex?>()
    private val invalidRegexSentinel = Regex("a^") // 永不匹配，用于标记编译失败的坏正则

    /** 去括号门店后缀得到核心匹配词 */
    fun merchantCore(merchant: String): String {
        var s = merchant.trim()
        s = s.replace(Regex("[（(][^）)]{0,30}[）)]\\s*$"), "").trim()
        s = s.replace(Regex("\\s+"), " ")
        return s
    }

    private fun compileRegexCached(pattern: String): Regex? {
        val cached = regexCache[pattern]
        if (cached != null) return if (cached === invalidRegexSentinel) null else cached
        val compiled = runCatching { Regex(pattern, RegexOption.IGNORE_CASE) }.getOrNull()
        if (regexCache.size >= MAX_REGEX_CACHE) {
            regexCache.clear()
        }
        regexCache[pattern] = compiled ?: invalidRegexSentinel
        return compiled
    }

    fun matchRule(rule: CategoryRuleModel, merchant: String): Boolean {
        if (!rule.enabled || rule.pattern.isBlank() || rule.pattern.length > 200) return false
        val target = merchant.take(200)
        return runCatching {
            when (rule.matchType) {
                "EXACT" -> merchantCore(target).equals(rule.pattern.trim(), ignoreCase = true) ||
                    target.equals(rule.pattern.trim(), ignoreCase = true)
                "CONTAINS" -> target.contains(rule.pattern, ignoreCase = true) ||
                    merchantCore(target).contains(rule.pattern, ignoreCase = true)
                "REGEX" -> {
                    val rx = compileRegexCached(rule.pattern) ?: return@runCatching false
                    rx.containsMatchIn(target)
                }
                else -> false
            }
        }.getOrDefault(false)
    }

    fun classify(
        merchant: String,
        type: TxType,
        occurredAt: Long,
        categories: List<CategoryModel>,
        rules: List<CategoryRuleModel>,
        zone: ZoneId = ZoneId.of("Asia/Shanghai"),
        rawContext: String = ""
    ): ClassifyResult {
        if (type == TxType.EXCLUDED) {
            return ClassifyResult(categoryId = null, confidence = "HIGH", status = "CONFIRMED", matchedRuleId = null)
        }

        val validCats = categories.filter { it.type == type && it.enabled }
        val catIds = validCats.map { it.id }.toSet()

        // P1 + P2：严格按交易收支类型隔离规则目标分类，禁用或跨类型规则直接跳过
        val sorted = rules.filter { it.enabled && it.categoryId in catIds }.sortedWith(
            compareByDescending<CategoryRuleModel> { it.priority }
                .thenByDescending { it.source == "USER" }
                .thenByDescending { it.hitCount }
                .thenBy { it.id }
        )

        // 第一遍：按商户名匹配（最精准）
        for (r in sorted) {
            if (matchRule(r, merchant)) {
                return ClassifyResult(r.categoryId, "HIGH", "CONFIRMED", r.id)
            }
        }
        // 第二遍：商户名为泛称或缺失时，借助通知正文/商品线索匹配（仅 CONTAINS）
        if (rawContext.isNotBlank()) {
            val contextText = "$merchant $rawContext"
            for (r in sorted) {
                if (r.matchType == "CONTAINS" && matchRule(r, contextText)) {
                    return ClassifyResult(r.categoryId, "HIGH", "CONFIRMED", r.id)
                }
            }
        }

        // P3：同类型启用的默认兜底分类（EXPENSE -> 其他支出/其他；INCOME -> 其他收入/其他；均找不到则返回 null）
        val zdt: ZonedDateTime = Instant.ofEpochMilli(occurredAt).atZone(zone)
        val hour = zdt.hour
        val dayOfWeek = zdt.dayOfWeek.value // 1..5 为工作日
        var guessId: Long? = when (type) {
            TxType.EXPENSE -> validCats.firstOrNull { it.name == "其他支出" || it.name == "其他" }?.id
            TxType.INCOME -> validCats.firstOrNull { it.name == "其他收入" || it.name == "其他" }?.id
            TxType.EXCLUDED -> null
        }

        if (type == TxType.EXPENSE) {
            if (dayOfWeek <= 5 && hour in 11..13) {
                val food = validCats.firstOrNull { it.name == "餐饮" }
                if (food != null) guessId = food.id
            } else if ((hour in 7..9 || hour in 17..19) && merchant.isNotBlank()) {
                val transport = validCats.firstOrNull { it.name == "交通" }
                if (transport != null) guessId = transport.id
            }
        }
        return ClassifyResult(guessId, "LOW", "PENDING", null)
    }
}
