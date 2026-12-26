package com.mochi.ledger

import com.mochi.ledger.domain.cycle.CycleCalculator
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import java.time.LocalDate
import java.time.ZoneId

class CycleCalculatorTest {
    private val zone = ZoneId.of("Asia/Shanghai")
    private fun ms(y: Int, m: Int, d: Int, h: Int = 0, min: Int = 0, s: Int = 0, msPart: Int = 0): Long {
        return LocalDate.of(y, m, d).atTime(h, min, s, msPart * 1_000_000).atZone(zone).toInstant().toEpochMilli()
    }

    @Test
    fun `P-01 小月截断账期首尾相接无缺口无重叠`() {
        for (d in listOf(29, 30, 31)) {
            for (year in listOf(2026, 2028)) {
                var cur = CycleCalculator.windowFor(true, d, ms(year, 1, d, 12))
                // 连续走 12 个账期检查首尾严格相接
                for (step in 0 until 12) {
                    val next = CycleCalculator.shiftWindow(cur, 1, true, d)
                    assertEquals(cur.endMsExclusive, next.startMs, "D=$d year=$year step=$step 必须首尾相接")
                    val prev = CycleCalculator.shiftWindow(cur, -1, true, d)
                    assertEquals(prev.endMsExclusive, cur.startMs)
                    assertTrue(cur.startMs < cur.endMsExclusive)
                    cur = next
                }
            }
        }
        // 2026 D=31 区间验证
        val w1 = CycleCalculator.cycleContaining(ms(2026, 1, 31, 10), 31)
        assertEquals("01/31 – 02/27", w1.paydayRangeLabel())
        val w2 = CycleCalculator.windowFor(true, 31, w1.endMsExclusive)
        assertEquals("02/28 – 03/30", w2.paydayRangeLabel())
        val w3 = CycleCalculator.windowFor(true, 31, w2.endMsExclusive)
        assertEquals("03/31 – 04/29", w3.paydayRangeLabel())
    }

    @Test
    fun `P-02 跨年账期归属同一窗口`() {
        val wA = CycleCalculator.windowFor(true, 15, ms(2026, 12, 20, 12))
        val wB = CycleCalculator.windowFor(true, 15, ms(2027, 1, 10, 12))
        assertEquals(wA.cycleKey, wB.cycleKey)
        assertEquals(ms(2026, 12, 15), wA.startMs)
        assertEquals(ms(2027, 1, 15), wA.endMsExclusive)
    }

    @Test
    fun `P-03 月中修改发薪日不篡改历史时间戳`() {
        val txs = mutableListOf(ms(2026, 5, 11, 10), ms(2026, 5, 13, 10))
        val snapshot = txs.toList()
        // 今天 5/20（月中）：D=10 时账期为 [5/10, 6/10)，D=15 时账期变为 [5/15, 6/15)，聚合范围立即变化
        val w10 = CycleCalculator.windowFor(true, 10, ms(2026, 5, 20))
        val w15 = CycleCalculator.windowFor(true, 15, ms(2026, 5, 20))
        assertNotEquals(w10.cycleKey, w15.cycleKey)
        assertTrue(w10.contains(txs[0]) && w10.contains(txs[1]))
        assertFalse(w15.contains(txs[0]))
        assertFalse(w15.contains(txs[1]))
        assertEquals(snapshot, txs)
    }

    @Test
    fun `P-04 薪资关键词与门槛识别`() {
        val sim = TestHarness.SimulatedLedger()
        sim.salaryEnabled = true
        sim.salaryMinCents = 300_000L // 3000 元
        val t0 = ms(2026, 12, 15, 10)
        val r1 = sim.ingest(TestHarness.input("com.tencent.mm", "微信支付", "工资代发入账 12500.00元", t0, "n1"))
        val r2 = sim.ingest(TestHarness.input("com.tencent.mm", "微信支付", "微信红包收款 88.00元 收款到账", t0 + 60_000, "n2"))
        assertEquals(TestHarness.Action.NEW, r1.action)
        val tx1 = sim.txs.first { it.id == r1.txId }
        assertTrue(tx1.isSalary)
        assertEquals("工资薪资", sim.categories.first { it.id == tx1.categoryId }.name)
        val tx2 = sim.txs.first { it.id == r2.txId }
        assertFalse(tx2.isSalary)

        // 门槛拦截
        sim.salaryMinCents = 500_000L
        val r3 = sim.ingest(TestHarness.input("com.tencent.mm", "微信支付", "工资补贴 3000.00元", t0 + 120_000, "n3"))
        assertFalse(sim.txs.first { it.id == r3.txId }.isSalary)
    }

    @Test
    fun `P-05 半开区间毫秒边界不漏最后999毫秒`() {
        val tLast1 = ms(2027, 1, 14, 23, 59, 59, 500)
        val tLast2 = ms(2027, 1, 14, 23, 59, 59, 999)
        val tNext = ms(2027, 1, 15, 0, 0, 0, 0)
        val w1 = CycleCalculator.windowFor(true, 15, tLast1)
        val w2 = CycleCalculator.windowFor(true, 15, tLast2)
        val w3 = CycleCalculator.windowFor(true, 15, tNext)
        assertEquals(w1.cycleKey, w2.cycleKey)
        assertNotEquals(w1.cycleKey, w3.cycleKey)
        assertEquals(w1.endMsExclusive, w3.startMs)
    }

    @Test
    fun `P-06 四年跨闰年每日随机时刻性质测试`() {
        val days = mutableListOf<LocalDate>()
        var d = LocalDate.of(2024, 1, 1)
        val end = LocalDate.of(2028, 12, 31)
        while (!d.isAfter(end)) { days.add(d); d = d.plusDays(1) }

        for (payday in listOf(1, 15, 28, 29, 30, 31)) {
            val windows = days.map { date -> CycleCalculator.windowFor(true, payday, date.atTime(12, 0).atZone(zone).toInstant().toEpochMilli()) }
            for (i in days.indices) {
                val t1 = days[i].atStartOfDay(zone).toInstant().toEpochMilli()
                val w = CycleCalculator.windowFor(true, payday, t1)
                assertTrue(w.contains(t1), "起始零点必须属于本窗口 D=$payday date=${days[i]}")
                val tLast = days[i].atTime(23, 59, 59, 999_000_000).atZone(zone).toInstant().toEpochMilli()
                assertTrue(w.contains(tLast), "当天最后一毫秒必须属于同一日所在窗口 D=$payday")
                if (i + 1 < windows.size && windows[i].cycleKey != windows[i + 1].cycleKey) {
                    assertEquals(windows[i].endMsExclusive, windows[i + 1].startMs)
                }
            }
        }
    }
}
