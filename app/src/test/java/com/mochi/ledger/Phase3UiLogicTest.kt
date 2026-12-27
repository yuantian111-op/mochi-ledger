package com.mochi.ledger

import com.mochi.ledger.domain.cycle.CycleCalculator
import com.mochi.ledger.domain.model.Channel
import com.mochi.ledger.domain.model.TxModel
import com.mochi.ledger.domain.model.TxStatus
import com.mochi.ledger.domain.model.TxType
import com.mochi.ledger.ui.screens.buildDailyGroups
import com.mochi.ledger.ui.screens.filterHomeTransactions
import com.mochi.ledger.ui.screens.formatCycleProgressLabel
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.time.LocalDateTime

class Phase3UiLogicTest {
    private val zone = CycleCalculator.ZONE_SHANGHAI

    private fun ms(y: Int, m: Int, d: Int, h: Int = 12, min: Int = 0, sec: Int = 0, nano: Int = 0): Long =
        LocalDateTime.of(y, m, d, h, min, sec, nano).atZone(zone).toInstant().toEpochMilli()

    private fun sampleTx(
        id: Long,
        amountCents: Long,
        type: TxType = TxType.EXPENSE,
        merchant: String = "测试商户",
        categoryId: Long? = 1L,
        payMethod: String? = "微信零钱",
        note: String = "",
        status: TxStatus = TxStatus.CONFIRMED,
        occurredAt: Long = ms(2026, 3, 10, 12, 0),
        refundOfTxId: Long? = null
    ) = TxModel(
        id = id,
        amountCents = amountCents,
        type = type,
        categoryId = categoryId,
        merchant = merchant,
        channel = Channel.WECHAT,
        payMethod = payMethod,
        occurredAt = occurredAt,
        status = status,
        refundOfTxId = refundOfTxId,
        note = note
    )

    @Test
    fun `账期进度标签覆盖未开始、首日、末日、已结束且不溢出`() {
        val start = ms(2026, 3, 1, 0, 0)
        val end = ms(2026, 4, 1, 0, 0) // 31 天自然月

        assertEquals("尚未开始", formatCycleProgressLabel(start, end, start - 1L))
        assertEquals("账期第 1/31 天", formatCycleProgressLabel(start, end, start))
        assertEquals("账期第 1/31 天", formatCycleProgressLabel(start, end, ms(2026, 3, 1, 23, 59, 59, 999_000_000)))
        assertEquals("账期第 15/31 天", formatCycleProgressLabel(start, end, ms(2026, 3, 15, 10, 0)))
        assertEquals("账期第 31/31 天", formatCycleProgressLabel(start, end, end - 1L))
        assertEquals("已结束 · 共 31 天", formatCycleProgressLabel(start, end, end))
        assertEquals("已结束 · 共 31 天", formatCycleProgressLabel(start, end, end + 86_400_000L * 5))
    }

    @Test
    fun `首页搜索支持商户、分类、备注、支付方式不区分大小写与待确认联合筛选`() {
        val catNames = mapOf(1L to "餐饮美食", 2L to "交通出行", 3L to "Coffee & Tea")
        val list = listOf(
            sampleTx(1, 3200, merchant = "Starbucks Coffee", categoryId = 3L, payMethod = "CMB Credit", note = "早餐", status = TxStatus.PENDING),
            sampleTx(2, 1800, merchant = "美团外卖", categoryId = 1L, payMethod = "微信零钱", note = "午饭加蛋", status = TxStatus.CONFIRMED),
            sampleTx(3, 500, merchant = "地铁", categoryId = 2L, payMethod = "支付宝花呗", note = "通勤", status = TxStatus.PENDING),
            sampleTx(4, 2400, merchant = "便利蜂", categoryId = 1L, payMethod = "Visa Card", note = "夜宵", status = TxStatus.CONFIRMED)
        )

        // 商户（大小写不敏感）
        assertEquals(listOf(1L), filterHomeTransactions(list, catNames, pendingOnly = false, query = "starbucks").map { it.id })
        // 分类名
        assertEquals(listOf(2L, 4L), filterHomeTransactions(list, catNames, pendingOnly = false, query = "餐饮").map { it.id })
        // 备注
        assertEquals(listOf(2L), filterHomeTransactions(list, catNames, pendingOnly = false, query = "加蛋").map { it.id })
        // 支付方式（大小写不敏感）
        assertEquals(listOf(4L), filterHomeTransactions(list, catNames, pendingOnly = false, query = "visa").map { it.id })
        // 联合待确认筛选
        assertEquals(listOf(1L), filterHomeTransactions(list, catNames, pendingOnly = true, query = "coffee").map { it.id })
        assertTrue(filterHomeTransactions(list, catNames, pendingOnly = true, query = "美团").isEmpty())
        // 空白关键词退化为仅按 pendingOnly 过滤
        assertEquals(listOf(1L, 3L), filterHomeTransactions(list, catNames, pendingOnly = true, query = "   ").map { it.id })
    }

    @Test
    fun `按天分组排序正确且日净支出含退款抵扣与排除项口径一致`() {
        val now = ms(2026, 3, 12, 18, 0)
        val list = listOf(
            sampleTx(1, 10000, type = TxType.EXPENSE, merchant = "京东", occurredAt = ms(2026, 3, 12, 9, 0)),
            sampleTx(2, 2500, type = TxType.INCOME, merchant = "京东退款", occurredAt = ms(2026, 3, 12, 11, 0), refundOfTxId = 1L),
            sampleTx(3, 5000, type = TxType.EXCLUDED, merchant = "转账", occurredAt = ms(2026, 3, 12, 13, 0)),
            sampleTx(4, 3000, type = TxType.EXPENSE, merchant = "奶茶", occurredAt = ms(2026, 3, 11, 16, 0)),
            sampleTx(5, 1500, type = TxType.EXPENSE, merchant = "早点", occurredAt = ms(2026, 3, 10, 8, 0))
        )

        val groups = buildDailyGroups(list, paydayEnabled = false, nowMs = now, zone = zone)
        assertEquals(listOf("2026-03-12", "2026-03-11", "2026-03-10"), groups.map { it.dayKey })
        assertTrue(groups[0].dayLabel.startsWith("今天"))
        assertTrue(groups[1].dayLabel.startsWith("昨天"))
        assertEquals(listOf(3L, 2L, 1L), groups[0].items.map { it.id })
        // 100.00 - 25.00(退款冲抵) = 75.00，EXCLUDED 不计入
        assertEquals(7500L, groups[0].netExpenseCents)
        assertEquals(3000L, groups[1].netExpenseCents)
        assertEquals(1500L, groups[2].netExpenseCents)
    }
}
