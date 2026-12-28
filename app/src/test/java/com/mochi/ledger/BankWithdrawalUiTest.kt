package com.mochi.ledger

import com.mochi.ledger.capture.UnlistedPackageStat
import com.mochi.ledger.domain.cycle.CycleCalculator
import com.mochi.ledger.domain.model.Channel
import com.mochi.ledger.domain.model.PKG_ALIPAY
import com.mochi.ledger.domain.model.PKG_WECHAT
import com.mochi.ledger.domain.model.TxModel
import com.mochi.ledger.domain.model.TxType
import com.mochi.ledger.ui.components.resolveExcludedBadgeText
import com.mochi.ledger.ui.components.resolveExcludedDisplayLabel
import com.mochi.ledger.ui.screens.DiagnosticUiFormatter
import com.mochi.ledger.ui.screens.SANDBOX_PRESETS
import com.mochi.ledger.ui.screens.resolveHomeFooterHint
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.time.LocalDateTime

class BankWithdrawalUiTest {
    private val zone = CycleCalculator.ZONE_SHANGHAI

    private fun ms(y: Int, m: Int, d: Int, h: Int, min: Int, sec: Int): Long =
        LocalDateTime.of(y, m, d, h, min, sec).atZone(zone).toInstant().toEpochMilli()

    private fun excludedTx(
        id: Long,
        merchant: String,
        note: String = "",
        type: TxType = TxType.EXCLUDED
    ) = TxModel(
        id = id,
        amountCents = 10000L,
        type = type,
        categoryId = null,
        merchant = merchant,
        channel = Channel.WECHAT,
        occurredAt = ms(2026, 12, 28, 14, 20, 0),
        note = note
    )

    @Test
    fun `DiagnosticUiFormatter formats unlisted package line and summarizes counts`() {
        val stat = UnlistedPackageStat(
            packageName = "com.vivo.message",
            count = 3,
            lastSeenAtMs = ms(2026, 12, 28, 14, 25, 10)
        )
        assertEquals(
            "com.vivo.message · 3 次 · 最近 14:25:10",
            DiagnosticUiFormatter.formatUnlistedPackageLine(stat)
        )

        val emptyTimeStat = UnlistedPackageStat(
            packageName = "cmb.pb",
            count = 1,
            lastSeenAtMs = 0L
        )
        assertEquals(
            "cmb.pb · 1 次 · 最近 --:--:--",
            DiagnosticUiFormatter.formatUnlistedPackageLine(emptyTimeStat)
        )

        assertEquals(
            "暂无非白名单通知记录",
            DiagnosticUiFormatter.summarizeUnlistedPackages(emptyList())
        )
        assertEquals(
            "共 2 个来源，累计 4 条通知",
            DiagnosticUiFormatter.summarizeUnlistedPackages(listOf(stat, emptyTimeStat))
        )
    }

    @Test
    fun `SANDBOX_PRESETS covers bank quick pay fallback SMS and withdrawal presets`() {
        val byLabel = SANDBOX_PRESETS.associateBy { it.label }

        // 原有预设保持存在
        assertTrue(byLabel.containsKey("微信消费（无元）"))
        assertTrue(byLabel.containsKey("支付宝花呗+积分"))

        val bankQuickPay = byLabel["银行快捷支付"]
        assertNotNull(bankQuickPay)
        assertEquals("cmb.pb", bankQuickPay?.packageName)
        assertEquals("招商银行", bankQuickPay?.title)
        assertTrue(bankQuickPay?.body?.contains("快捷支付(微信支付)28.50元") == true)

        val unknownBankSms = byLabel["未知银行短信兜底"]
        assertNotNull(unknownBankSms)
        assertEquals("com.custom.bankapp", unknownBankSms?.packageName)
        assertEquals("银行动账提醒", unknownBankSms?.title)
        assertTrue(unknownBankSms?.body?.contains("支取人民币56.00元") == true)

        val wechatWithdraw = byLabel["微信零钱提现到账"]
        assertNotNull(wechatWithdraw)
        assertEquals(PKG_WECHAT, wechatWithdraw?.packageName)
        assertEquals("微信支付", wechatWithdraw?.title)
        assertTrue(wechatWithdraw?.body?.contains("零钱提现已到账") == true)

        val bankDeposit = byLabel["银行卡提现存入"]
        assertNotNull(bankDeposit)
        assertEquals("com.android.mms", bankDeposit?.packageName)
        assertEquals("95555", bankDeposit?.title)
        assertTrue(bankDeposit?.body?.contains("财付通提现存入100.00元") == true)

        // 确认支付宝包名常量未受影响
        assertEquals(PKG_ALIPAY, byLabel["支付宝消费"]?.packageName)
    }

    @Test
    fun `excluded display label and badge distinguish internal transfers from manual exclusions`() {
        val withdrawTx = excludedTx(1L, merchant = "零钱提现", note = "提现到招商银行")
        assertEquals("内部互转·不计收支", resolveExcludedDisplayLabel(withdrawTx))
        assertEquals("内部互转", resolveExcludedBadgeText(withdrawTx))

        val creditCardRepayTx = excludedTx(2L, merchant = "招商银行信用卡", note = "自动还款")
        assertEquals("内部互转·不计收支", resolveExcludedDisplayLabel(creditCardRepayTx))
        assertEquals("内部互转", resolveExcludedBadgeText(creditCardRepayTx))

        val noteTransferTx = excludedTx(3L, merchant = "个人账户", note = "转入零钱通")
        assertEquals("内部互转·不计收支", resolveExcludedDisplayLabel(noteTransferTx))
        assertEquals("内部互转", resolveExcludedBadgeText(noteTransferTx))

        val yuebaoTx = excludedTx(4L, merchant = "余额宝转出")
        assertEquals("内部互转·不计收支", resolveExcludedDisplayLabel(yuebaoTx))
        assertEquals("内部互转", resolveExcludedBadgeText(yuebaoTx))

        val manualExcludedTx = excludedTx(5L, merchant = "瑞幸咖啡", note = "帮同事代买")
        assertEquals("不计收支", resolveExcludedDisplayLabel(manualExcludedTx))
        assertEquals("不计入", resolveExcludedBadgeText(manualExcludedTx))

        val normalExpense = excludedTx(6L, merchant = "信用卡年费", type = TxType.EXPENSE)
        assertEquals("不计收支", resolveExcludedDisplayLabel(normalExpense))
        assertEquals("不计入", resolveExcludedBadgeText(normalExpense))
    }

    @Test
    fun `home footer hint explains excluded internal transfers only when present`() {
        val normalOnly = listOf(excludedTx(1L, merchant = "麦当劳", type = TxType.EXPENSE))
        assertEquals(
            "左滑账单可「改分类 / 不计入」，点按进入详情",
            resolveHomeFooterHint(normalOnly)
        )

        val withExcluded = normalOnly + excludedTx(2L, merchant = "零钱提现")
        assertEquals(
            "提现/还款等内部互转已记录但不计入净支出，左滑可「恢复计入」；普通账单左滑可「改分类 / 不计入」",
            resolveHomeFooterHint(withExcluded)
        )
    }
}
