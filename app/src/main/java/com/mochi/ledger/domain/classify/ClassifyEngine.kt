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

    private val GENERIC_MERCHANTS = setOf(
        "财付通快捷", "财付通快捷支付", "财付通", "微信支付", "微信支付交易", "微信交易",
        "支付宝交易", "支付宝", "银行卡交易", "银联", "云闪付", "微信/支付宝账单",
        "商户消费", "快捷支付", "商户", "消费", "扣款", "银行"
    )

    /** 判断商户名是否为泛称（泛称不做按时段盲猜分类，也不参与跨单自学习） */
    fun isGenericMerchant(merchant: String?): Boolean {
        if (merchant.isNullOrBlank()) return true
        val core = merchantCore(merchant).replace(" ", "")
        if (core.isEmpty()) return true
        return GENERIC_MERCHANTS.any { core.equals(it, ignoreCase = true) }
    }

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

        if (type == TxType.EXPENSE && !isGenericMerchant(merchant)) {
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

    /**
     * 为分类快速选择/纠错弹窗推荐最可能的前 [limit] 个分类。
     * 排序优先级：
     * 1. 规则命中 / 商户名与分类名或历史规则局部相似；
     * 2. recentCategoryIds 出现频次（用户近期常用）；
     * 3. 时段轻度加权（饭点加餐饮/饮品，通勤加交通）；
     * 4. 常用分类补齐（优先非「其他支出/其他收入」）。
     */
    fun suggestTopCategories(
        merchant: String,
        type: TxType,
        occurredAt: Long,
        categories: List<CategoryModel>,
        rules: List<CategoryRuleModel>,
        recentCategoryIds: List<Long> = emptyList(),
        limit: Int = 3,
        zone: ZoneId = ZoneId.of("Asia/Shanghai")
    ): List<CategoryModel> {
        if (type == TxType.EXCLUDED || limit <= 0) return emptyList()
        val validCats = categories.filter { it.type == type && it.enabled }.distinctBy { it.id }
        if (validCats.isEmpty()) return emptyList()
        val catIds = validCats.map { it.id }.toSet()
        val generic = isGenericMerchant(merchant)
        val core = merchantCore(merchant).replace(" ", "")

        val enabledRules = rules.filter { it.enabled && it.categoryId in catIds }.sortedWith(
            compareByDescending<CategoryRuleModel> { it.priority }
                .thenByDescending { it.source == "USER" }
                .thenByDescending { it.hitCount }
                .thenBy { it.id }
        )

        // 1) 命中权重（3 = 精准规则命中，2 = 分类名或规则词局部相似，0 = 无）
        val matchTierMap = mutableMapOf<Long, Int>()
        val matchPriorityMap = mutableMapOf<Long, Int>()
        if (!generic && core.isNotEmpty()) {
            for (r in enabledRules) {
                if (matchRule(r, merchant)) {
                    val prevTier = matchTierMap[r.categoryId] ?: 0
                    val prio = r.priority * 10 + if (r.source == "USER") 5 else 0
                    if (prevTier < 3 || prio > (matchPriorityMap[r.categoryId] ?: Int.MIN_VALUE)) {
                        matchTierMap[r.categoryId] = 3
                        matchPriorityMap[r.categoryId] = prio
                    }
                }
            }
            if (core.length >= 2) {
                for (cat in validCats) {
                    if ((matchTierMap[cat.id] ?: 0) >= 3) continue
                    val catName = cat.name.trim()
                    if (catName.length >= 2 && (core.contains(catName, ignoreCase = true) || catName.contains(core, ignoreCase = true))) {
                        matchTierMap[cat.id] = 2
                        matchPriorityMap[cat.id] = maxOf(matchPriorityMap[cat.id] ?: 0, 200)
                    }
                }
                for (r in enabledRules) {
                    if ((matchTierMap[r.categoryId] ?: 0) >= 3) continue
                    val pat = r.pattern.trim()
                    if (r.matchType != "REGEX" && pat.length >= 2 &&
                        (pat.contains(core, ignoreCase = true) ||
                            (pat.length >= 3 && hasCommonSubstring(core, pat, 2)))
                    ) {
                        val prev = matchTierMap[r.categoryId] ?: 0
                        if (prev < 2) {
                            matchTierMap[r.categoryId] = 2
                            matchPriorityMap[r.categoryId] = maxOf(matchPriorityMap[r.categoryId] ?: 0, r.priority)
                        }
                    }
                }
            }
        }

        // 2) 近期使用频次
        val recentFreq = recentCategoryIds.filter { it in catIds }.groupingBy { it }.eachCount()

        // 3) 时段轻度加权
        val hour = Instant.ofEpochMilli(occurredAt).atZone(zone).hour
        fun timeBonus(cat: CategoryModel): Int {
            if (type != TxType.EXPENSE) return 0
            return when (hour) {
                in 11..13 -> when (cat.name) {
                    "餐饮" -> 25
                    "饮品" -> 15
                    else -> 0
                }
                in 7..9 -> when (cat.name) {
                    "交通" -> 25
                    "餐饮" -> 15
                    "饮品" -> 12
                    else -> 0
                }
                in 17..19 -> when (cat.name) {
                    "交通" -> 20
                    "餐饮" -> 25
                    "饮品" -> 10
                    else -> 0
                }
                in 14..16 -> when (cat.name) {
                    "饮品" -> 15
                    else -> 0
                }
                else -> 0
            }
        }

        fun isOther(cat: CategoryModel): Boolean =
            cat.name == "其他支出" || cat.name == "其他收入" || cat.name == "其他"

        return validCats.sortedWith(
            compareByDescending<CategoryModel> { matchTierMap[it.id] ?: 0 }
                .thenByDescending { matchPriorityMap[it.id] ?: 0 }
                .thenByDescending { recentFreq[it.id] ?: 0 }
                .thenByDescending { timeBonus(it) }
                .thenBy { if (isOther(it)) 1 else 0 }
                .thenBy { it.sortOrder }
                .thenBy { it.id }
        ).take(limit)
    }

    private fun hasCommonSubstring(a: String, b: String, minLen: Int): Boolean {
        val la = a.lowercase()
        val lb = b.lowercase()
        if (la.length < minLen || lb.length < minLen) return false
        for (i in 0..la.length - minLen) {
            val sub = la.substring(i, i + minLen)
            if (lb.contains(sub)) return true
        }
        return false
    }
}
