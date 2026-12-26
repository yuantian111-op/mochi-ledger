package com.mochi.ledger.domain.classify

import com.mochi.ledger.domain.model.CategoryModel
import com.mochi.ledger.domain.model.CategoryRuleModel
import com.mochi.ledger.domain.model.TxType
import java.time.Instant
import java.time.ZoneId
import java.time.ZonedDateTime

data class ClassifyResult(
    val categoryId: Long,
    val confidence: String, // HIGH / LOW
    val status: String,     // CONFIRMED / PENDING
    val matchedRuleId: Long? = null
)

object ClassifyEngine {

    /** 去括号门店后缀得到核心匹配词 */
    fun merchantCore(merchant: String): String {
        var s = merchant.trim()
        s = s.replace(Regex("[（(][^）)]{0,30}[）)]\\s*$"), "").trim()
        s = s.replace(Regex("\\s+"), " ")
        return s
    }

    fun matchRule(rule: CategoryRuleModel, merchant: String): Boolean {
        if (!rule.enabled || rule.pattern.isBlank() || rule.pattern.length > 200) return false
        val target = merchant.take(200)
        return try {
            when (rule.matchType) {
                "EXACT" -> merchantCore(target).equals(rule.pattern.trim(), ignoreCase = true) ||
                    target.equals(rule.pattern.trim(), ignoreCase = true)
                "CONTAINS" -> target.contains(rule.pattern, ignoreCase = true) ||
                    merchantCore(target).contains(rule.pattern, ignoreCase = true)
                "REGEX" -> Regex(rule.pattern, RegexOption.IGNORE_CASE).containsMatchIn(target)
                else -> false
            }
        } catch (_: Exception) {
            false
        }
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
        val targetType = if (type == TxType.INCOME) TxType.INCOME else TxType.EXPENSE
        val validCats = categories.filter { it.type == targetType && it.enabled }
        val catIds = validCats.map { it.id }.toSet()

        // P1 + P2：按优先级排序（priority DESC, USER 优先, hit_count DESC, id ASC）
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
        // 第二遍：商户名为泛称或缺失时，借助通知正文/商品线索匹配（EXACT 规则因整段不等自然不会误中，CONTAINS 规则发挥作用）
        if (rawContext.isNotBlank()) {
            val contextText = "$merchant $rawContext"
            for (r in sorted) {
                if (r.matchType == "CONTAINS" && matchRule(r, contextText)) {
                    return ClassifyResult(r.categoryId, "HIGH", "CONFIRMED", r.id)
                }
            }
        }

        // P3：启发式兜底
        val zdt: ZonedDateTime = Instant.ofEpochMilli(occurredAt).atZone(zone)
        val hour = zdt.hour
        val dayOfWeek = zdt.dayOfWeek.value // 1..5 为工作日
        val fallbackName = if (targetType == TxType.INCOME) "其他收入" else "其他支出"
        var guessId: Long? = validCats.firstOrNull { it.name == fallbackName }?.id

        if (targetType == TxType.EXPENSE) {
            if (dayOfWeek <= 5 && hour in 11..13) {
                val food = validCats.firstOrNull { it.name == "餐饮" }
                if (food != null) guessId = food.id
            } else if ((hour in 7..9 || hour in 17..19) && merchant.isNotBlank()) {
                val transport = validCats.firstOrNull { it.name == "交通" }
                if (transport != null) guessId = transport.id
            }
        }
        val id = guessId ?: validCats.firstOrNull()?.id ?: categories.firstOrNull()?.id ?: 1L
        return ClassifyResult(id, "LOW", "PENDING", null)
    }
}
