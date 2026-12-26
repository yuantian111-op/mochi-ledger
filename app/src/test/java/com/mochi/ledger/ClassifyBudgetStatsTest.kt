package com.mochi.ledger

import com.mochi.ledger.domain.budget.BudgetEngine
import com.mochi.ledger.domain.classify.ClassifyEngine
import com.mochi.ledger.domain.model.*
import com.mochi.ledger.domain.stats.StatsEngine
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import java.time.LocalDate
import java.time.ZoneId
import kotlin.random.Random

class ClassifyBudgetStatsTest {
    private val zone = ZoneId.of("Asia/Shanghai")
    private fun ts(y: Int, m: Int, d: Int, h: Int, min: Int): Long =
        LocalDate.of(y, m, d).atTime(h, min).atZone(zone).toInstant().toEpochMilli()

    @Test
    fun `C-01 用户规则优先于内置词库且改一次即自学习`() {
        val (cats, rules) = TestHarness.loadCategoriesAndRules()
        val drinkId = cats.first { it.name == "饮品" }.id
        val foodId = cats.first { it.name == "餐饮" }.id

        val r0 = ClassifyEngine.classify("瑞幸咖啡(高新店)", TxType.EXPENSE, ts(2026, 12, 21, 12, 0), cats, rules)
        assertEquals(drinkId, r0.categoryId)
        assertEquals("HIGH", r0.confidence)

        // 用户手动改到餐饮并沉淀规则
        val userRule = CategoryRuleModel(
            id = 9999L, matchType = "CONTAINS", pattern = "瑞幸咖啡", categoryId = foodId,
            priority = 100, source = "USER"
        )
        val r1 = ClassifyEngine.classify("瑞幸咖啡(某分店)", TxType.EXPENSE, ts(2026, 12, 22, 9, 0), cats, rules + userRule)
        assertEquals(foodId, r1.categoryId)
        assertEquals("CONFIRMED", r1.status)
    }

    @Test
    fun `C-02 未命中词库进入低置信度待确认`() {
        val (cats, rules) = TestHarness.loadCategoriesAndRules()
        val r1 = ClassifyEngine.classify("无名小店XYZ", TxType.EXPENSE, ts(2026, 12, 21, 12, 15), cats, rules)
        assertEquals("餐饮", cats.first { it.id == r1.categoryId }.name)
        assertEquals("LOW", r1.confidence)
        assertEquals("PENDING", r1.status)

        val r2 = ClassifyEngine.classify("奇怪铺子QWE", TxType.EXPENSE, ts(2026, 12, 20, 3, 0), cats, rules)
        assertEquals("其他支出", cats.first { it.id == r2.categoryId }.name)
        assertEquals("PENDING", r2.status)
    }

    @Test
    fun `C-03 与 C-04 预算80与100提醒去重及回落重置`() {
        var b = BudgetModel(id = 1L, scope = "TOTAL", amountCents = 100_000L)
        val cycle = "2026-12"

        var r = BudgetEngine.evaluateAlerts(b, 50_000L, cycle)
        assertNull(r.alertToSend); b = r.updatedBudget

        r = BudgetEngine.evaluateAlerts(b, 85_000L, cycle)
        assertEquals("80", r.alertToSend); b = r.updatedBudget

        r = BudgetEngine.evaluateAlerts(b, 86_000L, cycle)
        assertNull(r.alertToSend)

        r = BudgetEngine.evaluateAlerts(b, 110_000L, cycle)
        assertEquals("100", r.alertToSend); b = r.updatedBudget

        // 上调预算到 2000 元，比例回落到 55%
        b = b.copy(amountCents = 200_000L)
        r = BudgetEngine.evaluateAlerts(b, 110_000L, cycle)
        assertNull(r.alertToSend)
        assertNull(r.updatedBudget.lastAlert80Key)
        assertNull(r.updatedBudget.lastAlert100Key)
        b = r.updatedBudget

        // 再花到 85% 允许重新触发 80%
        r = BudgetEngine.evaluateAlerts(b, 170_000L, cycle)
        assertEquals("80", r.alertToSend)
    }

    @Test
    fun `C-05 分类净支出恒等式与0预算保护`() {
        val (cats, _) = TestHarness.loadCategoriesAndRules()
        val expCats = cats.filter { it.type == TxType.EXPENSE }
        val list = listOf(
            TxModel(id = 1, amountCents = 10000, type = TxType.EXPENSE, categoryId = expCats[0].id, merchant = "A", channel = Channel.WECHAT, occurredAt = 1),
            TxModel(id = 2, amountCents = 3000, type = TxType.INCOME, categoryId = expCats[0].id, merchant = "A", channel = Channel.WECHAT, occurredAt = 2, refundOfTxId = 1),
            TxModel(id = 3, amountCents = 5000, type = TxType.EXPENSE, categoryId = expCats[1].id, merchant = "B", channel = Channel.WECHAT, occurredAt = 3),
            TxModel(id = 4, amountCents = 99900, type = TxType.EXCLUDED, categoryId = null, merchant = "还款", channel = Channel.WECHAT, occurredAt = 4),
            TxModel(id = 5, amountCents = 2000, type = TxType.INCOME, isSalary = false, categoryId = cats.first { it.type == TxType.INCOME }.id, merchant = "红包", channel = Channel.WECHAT, occurredAt = 5)
        )
        val sumCats = expCats.sumOf { StatsEngine.categoryNetExpense(list, it.id) }
        val sumGlobal = StatsEngine.summary(list, false).netExpenseCents
        assertEquals(sumGlobal, sumCats)
        assertEquals(12000L, sumGlobal) // 100-30+50 = 120 元

        val p0 = BudgetEngine.progress(0L, 12000L)
        assertFalse(p0.enabled)
        assertEquals(0f, p0.barRatio)
    }

    @Test
    fun `薪资开关切换时展示收入口径一致且退款不虚增`() {
        val list = listOf(
            TxModel(id = 1, amountCents = 10000, type = TxType.EXPENSE, categoryId = 1, merchant = "A", channel = Channel.WECHAT, occurredAt = 1),
            TxModel(id = 2, amountCents = 2000, type = TxType.INCOME, categoryId = 2, merchant = "红包", channel = Channel.WECHAT, occurredAt = 2, isSalary = false),
            TxModel(id = 3, amountCents = 500000, type = TxType.INCOME, categoryId = 3, merchant = "公司", channel = Channel.BANK, occurredAt = 3, isSalary = true),
            TxModel(id = 4, amountCents = 3000, type = TxType.INCOME, categoryId = 1, merchant = "退", channel = Channel.WECHAT, occurredAt = 4, refundOfTxId = 1)
        )
        val sOn = StatsEngine.summary(list, true)
        val sOff = StatsEngine.summary(list, false)
        assertEquals(2000L, sOn.incomeOtherCents)
        assertEquals(500000L, sOn.incomeSalaryCents)
        assertEquals(502000L, sOff.displayIncomeCents)
        assertEquals(7000L, sOn.netExpenseCents)
        assertEquals(sOn.netExpenseCents, sOff.netExpenseCents)
    }
}
