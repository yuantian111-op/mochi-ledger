package com.mochi.ledger

import com.mochi.ledger.domain.model.Channel
import com.mochi.ledger.domain.model.TxModel
import com.mochi.ledger.domain.model.TxType
import com.mochi.ledger.ui.screens.computeTopMerchants
import com.mochi.ledger.ui.screens.filterCategoryTransactions
import com.mochi.ledger.ui.screens.validateRulePattern
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class Phase3ScreensLogicTest {

    private fun tx(
        id: Long,
        amountCents: Long,
        type: TxType,
        merchant: String,
        categoryId: Long? = 1L,
        occurredAt: Long = id * 1000L,
        refundOfTxId: Long? = null,
        isPendingRefund: Boolean = false
    ) = TxModel(
        id = id,
        amountCents = amountCents,
        type = type,
        categoryId = categoryId,
        merchant = merchant,
        channel = Channel.WECHAT,
        occurredAt = occurredAt,
        refundOfTxId = refundOfTxId,
        isPendingRefund = isPendingRefund
    )

    @Test
    fun `computeTopMerchants deducts refund offsets excludes excluded and zeroed merchants`() {
        val txs = listOf(
            tx(1L, 10000L, TxType.EXPENSE, "盒马"),
            tx(2L, 5000L, TxType.EXPENSE, "盒马"),
            tx(3L, 3000L, TxType.INCOME, "盒马退款", refundOfTxId = 1L), // 按原单关联归入盒马扣减
            tx(4L, 8000L, TxType.EXPENSE, "全额退商户"),
            tx(5L, 9000L, TxType.INCOME, "全额退商户", refundOfTxId = 4L), // 扣减后钳位 0 并过滤
            tx(6L, 20000L, TxType.EXCLUDED, "不计入商户"),
            tx(7L, 50000L, TxType.INCOME, "工资", refundOfTxId = null),
            tx(8L, 4000L, TxType.INCOME, "待确认退款", refundOfTxId = null, isPendingRefund = true),
            tx(9L, 6000L, TxType.EXPENSE, "瑞幸"),
            tx(10L, 4000L, TxType.EXPENSE, "麦当劳")
        )

        val top = computeTopMerchants(txs, limit = 5)
        assertEquals(3, top.size)
        assertEquals(Triple("盒马", 12000L, 2), top[0])
        assertEquals(Triple("瑞幸", 6000L, 1), top[1])
        assertEquals(Triple("麦当劳", 4000L, 1), top[2])
    }

    @Test
    fun `computeTopMerchants respects limit and same merchant refund without parent in window`() {
        val txs = listOf(
            tx(10L, 5000L, TxType.EXPENSE, "美团"),
            tx(11L, 2000L, TxType.INCOME, "美团", refundOfTxId = 999L),
            tx(12L, 4000L, TxType.EXPENSE, "星巴克"),
            tx(13L, 1000L, TxType.EXPENSE, "全家")
        )

        val top2 = computeTopMerchants(txs, limit = 2)
        assertEquals(2, top2.size)
        assertEquals(Triple("星巴克", 4000L, 1), top2[0])
        assertEquals(Triple("美团", 3000L, 1), top2[1])
    }

    @Test
    fun `validateRulePattern validates blank length and regex syntax`() {
        assertNotNull(validateRulePattern("CONTAINS", ""))
        assertNotNull(validateRulePattern("CONTAINS", "   "))
        assertNotNull(validateRulePattern("CONTAINS", "a".repeat(201)))

        assertNull(validateRulePattern("CONTAINS", "星巴克"))
        assertNull(validateRulePattern("EXACT", "瑞幸咖啡"))
        assertNull(validateRulePattern("REGEX", "^(瑞幸|星巴克).*咖啡$"))

        val regexErr1 = validateRulePattern("REGEX", "[unclosed")
        assertNotNull(regexErr1)
        assertTrue(regexErr1!!.startsWith("正则表达式"))

        val regexErr2 = validateRulePattern("REGEX", "(abc")
        assertNotNull(regexErr2)
    }

    @Test
    fun `filterCategoryTransactions includes category expenses and cross-category linked refunds`() {
        val txs = listOf(
            tx(1L, 5000L, TxType.EXPENSE, "餐饮店", categoryId = 10L, occurredAt = 1000L),
            tx(2L, 1500L, TxType.INCOME, "餐饮退款", categoryId = 99L, occurredAt = 3000L, refundOfTxId = 1L),
            tx(3L, 2000L, TxType.EXPENSE, "打车", categoryId = 20L, occurredAt = 2000L),
            tx(4L, 500L, TxType.INCOME, "打车退款", categoryId = 10L, occurredAt = 4000L, refundOfTxId = 3L),
            tx(5L, 8000L, TxType.EXCLUDED, "不计入餐饮", categoryId = 10L, occurredAt = 5000L),
            tx(6L, 3000L, TxType.INCOME, "普通收入", categoryId = 10L, occurredAt = 6000L),
            tx(7L, 800L, TxType.INCOME, "跨窗口餐饮退款", categoryId = 10L, occurredAt = 7000L, refundOfTxId = 888L)
        )

        val result = filterCategoryTransactions(txs, 10L)
        assertEquals(listOf(7L, 2L, 1L), result.map { it.id })
    }
}
