package com.mochi.ledger.parser

/**
 * 「一键补全当月账单」的纯 Kotlin 账期边界过滤逻辑：
 * 账单列表按时间倒序（上→下 从新到旧），遇到任何一条早于账期起点的记录即认为翻到了上月，停止翻页，且只保留账期内的条目。
 */
data class MonthlyFilterResult(
    val inMonth: List<ScreenBillItem>,
    val reachedBeforeMonth: Boolean,
    val skippedClosedInMonth: Int
)

object MonthlySyncFilter {
    fun filter(items: List<ScreenBillItem>, monthStartMs: Long): MonthlyFilterResult {
        if (items.isEmpty()) return MonthlyFilterResult(emptyList(), false, 0)
        val inMonthAll = items.filter { it.occurredAt >= monthStartMs }
        val reached = items.any { it.occurredAt < monthStartMs }
        val valid = inMonthAll.filter { !it.skip }
        val closed = inMonthAll.count { it.skip }
        return MonthlyFilterResult(valid, reached, closed)
    }
}
