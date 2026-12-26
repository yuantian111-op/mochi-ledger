package com.mochi.ledger

import com.mochi.ledger.parser.MonthlySyncFilter
import com.mochi.ledger.parser.ParsedKind
import com.mochi.ledger.parser.ScreenBillItem
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import java.time.LocalDate
import java.time.ZoneId

class MonthlySyncFilterTest {
    private val zone = ZoneId.of("Asia/Shanghai")
    private fun ts(m: Int, d: Int, h: Int = 12): Long =
        LocalDate.of(2026, m, d).atTime(h, 0).atZone(zone).toInstant().toEpochMilli()

    private fun item(t: Long, skip: Boolean = false, amt: Long = 1000) = ScreenBillItem(
        merchant = "店", amountCents = amt, kind = ParsedKind.EXPENSE, skip = skip,
        occurredAt = t, note = "", rawSummary = "", pseudoOrderNo = "SCR_x"
    )

    @Test
    fun `当月条目全部保留 不触发停止`() {
        val start = ts(12, 1, 0)
        val page = listOf(item(ts(12, 26)), item(ts(12, 20)), item(ts(12, 15)))
        val r = MonthlySyncFilter.filter(page, start)
        assertEquals(3, r.inMonth.size)
        assertFalse(r.reachedBeforeMonth)
    }

    @Test
    fun `翻到上月条目的同屏只保留当月并立刻标记到达边界`() {
        val start = ts(12, 1, 0)
        val page = listOf(item(ts(12, 2)), item(ts(12, 1, 1)), item(ts(11, 30, 23), amt = 5500), item(ts(11, 20), amt = 8800))
        val r = MonthlySyncFilter.filter(page, start)
        assertEquals(2, r.inMonth.size)
        assertTrue(r.inMonth.all { it.occurredAt >= start })
        assertTrue(r.reachedBeforeMonth)
    }

    @Test
    fun `整屏都是上月条目时当月为空并停止`() {
        val start = ts(12, 1, 0)
        val page = listOf(item(ts(11, 28)), item(ts(11, 15)))
        val r = MonthlySyncFilter.filter(page, start)
        assertTrue(r.inMonth.isEmpty())
        assertTrue(r.reachedBeforeMonth)
    }

    @Test
    fun `当月内的交易关闭条目不计入有效但计入关闭统计且不影响边界判断`() {
        val start = ts(12, 1, 0)
        val page = listOf(item(ts(12, 10)), item(ts(12, 9), skip = true))
        val r = MonthlySyncFilter.filter(page, start)
        assertEquals(1, r.inMonth.size)
        assertEquals(1, r.skippedClosedInMonth)
        assertFalse(r.reachedBeforeMonth)
    }

    @Test
    fun `空页面不标记到达边界以便继续尝试滚动`() {
        val r = MonthlySyncFilter.filter(emptyList(), ts(12, 1, 0))
        assertTrue(r.inMonth.isEmpty())
        assertFalse(r.reachedBeforeMonth)
    }
}
