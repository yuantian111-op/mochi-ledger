package com.mochi.ledger

import com.mochi.ledger.domain.dedup.DedupEngine
import com.mochi.ledger.domain.dedup.IngestInput
import com.mochi.ledger.domain.model.Channel
import com.mochi.ledger.domain.model.PKG_ALIPAY
import com.mochi.ledger.domain.model.PKG_WECHAT
import com.mochi.ledger.domain.model.SourceType
import com.mochi.ledger.domain.model.TxConfidence
import com.mochi.ledger.domain.model.TxStatus
import com.mochi.ledger.domain.model.TxType
import com.mochi.ledger.domain.stats.StatsEngine
import com.mochi.ledger.parser.CsvRow
import com.mochi.ledger.parser.ParseResult
import com.mochi.ledger.parser.ParsedKind
import com.mochi.ledger.parser.ParsedTx
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.time.LocalDateTime
import java.time.ZoneId

class CrossSourceDedupV096Test {
    private val zone = ZoneId.of("Asia/Shanghai")

    private fun ms(hour: Int = 14, min: Int = 0, sec: Int = 0): Long =
        LocalDateTime.of(2026, 12, 29, hour, min, sec).atZone(zone).toInstant().toEpochMilli()

    private fun bankInput(
        content: String,
        at: Long,
        key: String,
        title: String = "招商银行",
        pkg: String = "cmb.pb"
    ): IngestInput = IngestInput(
        sourceType = SourceType.BANK_SMS,
        packageName = pkg,
        notifKey = key,
        rawTitle = title,
        rawContent = content,
        capturedAt = at,
        postTime = at
    )

    private fun wechatNotif(
        content: String,
        at: Long,
        key: String,
        title: String = "微信支付"
    ): IngestInput = IngestInput(
        sourceType = SourceType.WECHAT_NOTIF,
        packageName = PKG_WECHAT,
        notifKey = key,
        rawTitle = title,
        rawContent = content,
        capturedAt = at,
        postTime = at
    )

    private fun alipayNotif(
        content: String,
        at: Long,
        key: String,
        title: String = "支付宝"
    ): IngestInput = IngestInput(
        sourceType = SourceType.ALIPAY_NOTIF,
        packageName = PKG_ALIPAY,
        notifKey = key,
        rawTitle = title,
        rawContent = content,
        capturedAt = at,
        postTime = at
    )

    private fun screenWechat(
        merchant: String,
        amountCents: Long,
        occurredAt: Long,
        capturedAt: Long,
        orderNo: String,
        summary: String,
        kind: ParsedKind = ParsedKind.EXPENSE
    ): IngestInput = IngestInput(
        sourceType = SourceType.SCREEN_WECHAT,
        packageName = PKG_WECHAT,
        rawTitle = merchant,
        rawContent = summary,
        capturedAt = capturedAt,
        postTime = occurredAt,
        preParsed = ParsedTx(kind, amountCents, merchant, null, orderNo, occurredAt),
        csvOrderNo = orderNo
    )

    @Test
    fun `场景1_银行与微信通知或OCR在4分钟内不同商户名双向合并为1笔`() {
        val bankVariants = listOf(
            "您尾号8888账户财付通快捷支付19.90元",
            "您尾号8888账户消费19.90元，商户：美团",
            "您尾号8888账户消费19.90元，商户：掌上生活"
        )
        val platformCases = listOf(
            "北京三快在线科技有限公司" to true,
            "瑞幸咖啡" to false
        )

        for (bankText in bankVariants) {
            for ((platMerchant, useNotif) in platformCases) {
                for (bankFirst in listOf(false, true)) {
                    val sim = TestHarness.SimulatedLedger()
                    val t = ms(14, 0, 0)
                    val bk = bankInput(bankText, t + 240_000L, "bk-$bankFirst")
                    val wx = if (useNotif) {
                        wechatNotif("支付成功 ¥19.90 商户全称：$platMerchant", t, "wx-$bankFirst")
                    } else {
                        screenWechat(
                            merchant = platMerchant,
                            amountCents = 1990L,
                            occurredAt = t,
                            capturedAt = t + 2_000L,
                            orderNo = "SCR_TEST_${platMerchant.hashCode()}",
                            summary = "支付成功 $platMerchant -19.90"
                        )
                    }

                    if (bankFirst) {
                        sim.ingest(bk)
                        sim.ingest(wx)
                    } else {
                        sim.ingest(wx)
                        sim.ingest(bk)
                    }

                    assertEquals(
                        1,
                        sim.txs.size,
                        "bankFirst=$bankFirst useNotif=$useNotif bank='$bankText' plat='$platMerchant' 应合并为1笔"
                    )
                    val merged = sim.txs.single()
                    assertEquals(Channel.WECHAT, merged.channel)
                    assertEquals(platMerchant, merged.merchant)
                    assertTrue(merged.payMethod?.contains("8888") == true, "应保留银行卡尾号8888，实际=${merged.payMethod}")
                }
            }
        }
    }

    @Test
    fun `场景2_银行支付宝快捷支付与网商银行支付宝通知双向合并且剥离交易提醒后缀`() {
        val parser = TestHarness.loadParser()
        val parsed = parser.parse(
            PKG_ALIPAY,
            "网商银行交易提醒",
            "支付宝支付 28.50元",
            ms(14, 10),
            ms(14, 10)
        )
        assertTrue(parsed is ParseResult.Ok)
        val ok = parsed as ParseResult.Ok
        assertEquals("alipay_expense_spend", ok.ruleId)
        assertEquals(2850L, ok.tx.amountCents)
        assertEquals("网商银行", ok.tx.merchant)

        for (bankFirst in listOf(false, true)) {
            val sim = TestHarness.SimulatedLedger()
            val t = ms(14, 10)
            val bk = bankInput("您尾号6666储蓄卡支付宝快捷支付28.50元", t + 120_000L, "bk-ali")
            val ali = alipayNotif("支付宝支付 28.50元", t, "ali-1", title = "网商银行交易提醒")

            if (bankFirst) {
                sim.ingest(bk)
                sim.ingest(ali)
            } else {
                sim.ingest(ali)
                sim.ingest(bk)
            }

            assertEquals(1, sim.txs.size, "bankFirst=$bankFirst 应合并为1笔")
            val merged = sim.txs.single()
            assertEquals(Channel.ALIPAY, merged.channel)
            assertEquals("网商银行", merged.merchant)
            assertFalse(merged.merchant.contains("交易提醒"))
            assertTrue(merged.payMethod?.contains("6666") == true)
        }
    }

    @Test
    fun `场景3_银行平台方向防串台_财付通不并支付宝且支付宝不并微信`() {
        // 财付通快捷支付 15.00 vs 支付宝 15.00（双向）
        for (bankFirst in listOf(false, true)) {
            val sim = TestHarness.SimulatedLedger()
            val t = ms(15, 0)
            val bk = bankInput("您尾号8888账户财付通快捷支付15.00元", t + 30_000L, "bk-wx")
            val ali = alipayNotif("付款成功 15.00元 商户：某商家", t, "ali-15")
            if (bankFirst) {
                sim.ingest(bk)
                sim.ingest(ali)
            } else {
                sim.ingest(ali)
                sim.ingest(bk)
            }
            assertEquals(2, sim.txs.size, "bankFirst=$bankFirst 财付通快捷支付绝不能与支付宝合并")
        }

        // 支付宝快捷支付 15.00 vs 微信 15.00（双向）
        for (bankFirst in listOf(false, true)) {
            val sim = TestHarness.SimulatedLedger()
            val t = ms(15, 10)
            val bk = bankInput("您尾号8888账户支付宝快捷支付15.00元", t + 30_000L, "bk-ali")
            val wx = wechatNotif("支付成功 ¥15.00 商户全称：某咖啡店", t, "wx-15")
            if (bankFirst) {
                sim.ingest(bk)
                sim.ingest(wx)
            } else {
                sim.ingest(wx)
                sim.ingest(bk)
            }
            assertEquals(2, sim.txs.size, "bankFirst=$bankFirst 支付宝快捷支付绝不能与微信合并")
        }
    }

    @Test
    fun `场景4_跨类型互转合并_银行普通收支与平台EXCLUDED双向合并为1笔EXCLUDED`() {
        // 4A: 招行 收款人民币0.01 (INCOME) + 微信 零钱提现 ¥0.01 (EXCLUDED)
        for (bankFirst in listOf(false, true)) {
            val sim = TestHarness.SimulatedLedger()
            val t = ms(16, 0)
            val bk = bankInput("您尾号8888账户收款人民币0.01元", t + 60_000L, "bk-in")
            val wx = wechatNotif("零钱提现 ¥0.01 到账银行卡：招行(8888)", t, "wx-wd")
            if (bankFirst) {
                sim.ingest(bk)
                sim.ingest(wx)
            } else {
                sim.ingest(wx)
                sim.ingest(bk)
            }
            assertEquals(1, sim.txs.size, "提现双向应合并为1笔 bankFirst=$bankFirst")
            val merged = sim.txs.single()
            assertEquals(TxType.EXCLUDED, merged.type)
            assertNull(merged.categoryId)
            assertEquals(TxStatus.CONFIRMED, merged.status)
            assertEquals(TxConfidence.HIGH, merged.confidence)
            assertFalse(merged.isSalary)
            assertEquals("零钱提现", merged.merchant)
            assertTrue(merged.payMethod?.contains("8888") == true)

            val summary = StatsEngine.summary(sim.txs, false)
            assertEquals(0L, summary.incomeOtherCents)
            assertEquals(0L, summary.netExpenseCents)
        }

        // 4B: 招行 快捷支付0.01 (EXPENSE) + 支付宝 余额充值 ¥0.01 (EXCLUDED)
        for (bankFirst in listOf(false, true)) {
            val sim = TestHarness.SimulatedLedger()
            val t = ms(16, 20)
            val bk = bankInput("您尾号9999储蓄卡快捷支付0.01元", t + 60_000L, "bk-exp")
            val ali = alipayNotif("余额充值 ¥0.01 交易成功", t, "ali-topup")
            if (bankFirst) {
                sim.ingest(bk)
                sim.ingest(ali)
            } else {
                sim.ingest(ali)
                sim.ingest(bk)
            }
            assertEquals(1, sim.txs.size, "余额充值双向应合并为1笔 bankFirst=$bankFirst")
            val merged = sim.txs.single()
            assertEquals(TxType.EXCLUDED, merged.type)
            assertNull(merged.categoryId)
            assertEquals(TxStatus.CONFIRMED, merged.status)
            assertEquals(TxConfidence.HIGH, merged.confidence)
            assertEquals(Channel.ALIPAY, merged.channel)
            assertEquals("余额充值", merged.merchant)
            assertTrue(merged.payMethod?.contains("9999") == true)

            val summary = StatsEngine.summary(sim.txs, false)
            assertEquals(0L, summary.netExpenseCents)
            assertEquals(0L, summary.incomeOtherCents)
        }
    }

    @Test
    fun `场景4C_userEdited目标不被跨类型EXCLUDED覆盖`() {
        val sim = TestHarness.SimulatedLedger()
        val t = ms(16, 40)
        sim.ingest(bankInput("您尾号8888账户收款人民币10.00元", t, "bk-edited"))
        assertEquals(1, sim.txs.size)
        val orig = sim.txs[0]
        sim.txs[0] = orig.copy(userEdited = true, merchant = "手动备注收入")

        sim.ingest(wechatNotif("零钱提现 ¥10.00 到账银行卡：招行(8888)", t + 20_000L, "wx-wd-10"))
        assertEquals(1, sim.txs.size)
        val merged = sim.txs[0]
        assertEquals(TxType.INCOME, merged.type)
        assertEquals("手动备注收入", merged.merchant)
    }

    @Test
    fun `场景5_SCR伪单号升级为账单详情页或CSV真实单号且不重复记账`() {
        // 5A: 微信支付成功页 SCR_ + 账单详情页真实单号
        val sim1 = TestHarness.SimulatedLedger()
        val t = ms(17, 0)
        sim1.ingest(
            screenWechat(
                merchant = "瑞幸咖啡",
                amountCents = 1990L,
                occurredAt = t,
                capturedAt = t + 1_000L,
                orderNo = "SCR_PAY_SUCCESS_001",
                summary = "支付成功 瑞幸咖啡 -19.90"
            )
        )
        assertEquals(1, sim1.txs.size)
        assertTrue(DedupEngine.isPseudoOrderNo(sim1.txs[0].orderNo))

        val detailOut = sim1.ingest(
            screenWechat(
                merchant = "瑞幸咖啡",
                amountCents = 1990L,
                occurredAt = t,
                capturedAt = t + 5_000L,
                orderNo = "420000123456789",
                summary = "账单详情 瑞幸咖啡 交易单号：420000123456789"
            )
        )
        assertEquals(TestHarness.Action.MERGE, detailOut.action)
        assertEquals(1, sim1.txs.size)
        assertEquals("420000123456789", sim1.txs[0].orderNo)

        // 5B: 微信支付成功页 SCR_ + 微信 CSV 官方单号
        val sim2 = TestHarness.SimulatedLedger()
        sim2.ingest(
            screenWechat(
                merchant = "蜜雪冰城",
                amountCents = 990L,
                occurredAt = t,
                capturedAt = t + 1_000L,
                orderNo = "SCR_PAY_SUCCESS_002",
                summary = "支付成功 蜜雪冰城 -9.90"
            )
        )
        val csvStats = sim2.importCsvRows(
            listOf(CsvRow(Channel.WECHAT, "420000987654321", t + 10_000L, ParsedKind.EXPENSE, false, 990L, "蜜雪冰城"))
        )
        assertEquals(0, csvStats["new"])
        assertEquals(1, csvStats["merge"])
        assertEquals(1, sim2.txs.size)
        assertEquals("420000987654321", sim2.txs[0].orderNo)
    }

    @Test
    fun `场景6_银行App加银行短信双到达合并为1笔而同包名连刷2笔保留2笔`() {
        val sim = TestHarness.SimulatedLedger()
        val t = ms(18, 0)
        sim.ingest(bankInput("您尾号8888账户消费支出32.00元", t, "app-1", title = "招商银行", pkg = "cmb.pb"))
        sim.ingest(bankInput("【招商银行】您尾号8888卡消费32.00元", t + 60_000L, "sms-1", title = "95555", pkg = "com.android.mms"))
        assertEquals(1, sim.txs.size, "不同包名的银行App与银行短信在60秒内应合并为1笔")

        // 同包名 cmb.pb 15秒内连刷2笔同额不同 notifKey，绝不误吞
        val sim2 = TestHarness.SimulatedLedger()
        sim2.ingest(bankInput("您尾号8888账户消费支出12.00元", t, "app-swipe-1", title = "招商银行", pkg = "cmb.pb"))
        sim2.ingest(bankInput("您尾号8888账户消费支出12.00元", t + 15_000L, "app-swipe-2", title = "招商银行", pkg = "cmb.pb"))
        assertEquals(2, sim2.txs.size, "同包名连刷2笔同额消费应保留2笔")

        // 不同包名但银行卡尾号不同，不误并
        val sim3 = TestHarness.SimulatedLedger()
        sim3.ingest(bankInput("您尾号8888账户消费支出20.00元", t, "app-card1", title = "招商银行", pkg = "cmb.pb"))
        sim3.ingest(bankInput("【招商银行】您尾号1234卡消费20.00元", t + 20_000L, "sms-card2", title = "95555", pkg = "com.android.mms"))
        assertEquals(2, sim3.txs.size, "不同银行卡尾号不能误并")
    }

    @Test
    fun `辅助纯函数校验_平台提示与泛型商户与数字短号`() {
        assertEquals(Channel.WECHAT, DedupEngine.detectBankPlatformHint("财付通快捷支付"))
        assertEquals(Channel.WECHAT, DedupEngine.detectBankPlatformHint("微信零钱"))
        assertEquals(Channel.ALIPAY, DedupEngine.detectBankPlatformHint("支付宝快捷支付"))
        assertEquals(Channel.ALIPAY, DedupEngine.detectBankPlatformHint("蚂蚁花呗"))
        assertEquals(Channel.ALIPAY, DedupEngine.detectBankPlatformHint("网商银行"))
        assertNull(DedupEngine.detectBankPlatformHint("微信与支付宝"))
        assertNull(DedupEngine.detectBankPlatformHint("普通刷卡消费"))

        assertTrue(DedupEngine.isGenericMerchant("95555"))
        assertTrue(DedupEngine.isGenericMerchant("95588"))
        assertTrue(DedupEngine.isGenericMerchant("106901234567"))
        assertTrue(DedupEngine.isGenericMerchant("掌上生活"))
        assertTrue(DedupEngine.isGenericMerchant("特约商户"))
        assertTrue(DedupEngine.isGenericMerchant("网联清算"))
        assertFalse(DedupEngine.isGenericMerchant("瑞幸咖啡"))

        assertTrue(DedupEngine.isPseudoOrderNo("SCR_12345"))
        assertFalse(DedupEngine.isPseudoOrderNo("420000123456789"))
        assertFalse(DedupEngine.isPseudoOrderNo(null))

        val parser = TestHarness.loadParser()
        val r = parser.parse(PKG_ALIPAY, "网商银行交易提醒", "支付宝支付 0.01元", ms(19, 0), ms(19, 0))
        assertNotNull(r as? ParseResult.Ok)
        val ok = r as ParseResult.Ok
        assertEquals("alipay_expense_spend", ok.ruleId)
        assertEquals("网商银行", ok.tx.merchant)
        assertEquals(1L, ok.tx.amountCents)
    }
}
