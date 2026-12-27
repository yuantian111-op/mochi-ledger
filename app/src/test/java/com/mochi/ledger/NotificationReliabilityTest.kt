package com.mochi.ledger

import com.mochi.ledger.capture.NotificationContentExtractor
import com.mochi.ledger.capture.RawNotificationPayload
import com.mochi.ledger.domain.model.*
import com.mochi.ledger.parser.PaymentNotification
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test

class NotificationReliabilityTest {
    private val parser = TestHarness.loadParser()
    private val now = 1_798_000_000_000L
    private fun input(body: String, title: String = "微信支付", pkg: String = PKG_WECHAT, key: String = "test", time: Long = now) =
        PaymentNotification.build(pkg, title, body, key, time, time, setOf("cmb.pb"), parser)

    @Test fun `N01 付款句式提取商户和实际金额而不是优惠金额`() {
        val sim = TestHarness.SimulatedLedger()
        sim.ingest(input("您向瑞幸咖啡支付了19.90元，已优惠¥5.00")!!)
        assertEquals(1990L, sim.txs.single().amountCents)
        assertEquals("瑞幸咖啡", sim.txs.single().merchant)
        assertEquals(TxStatus.CONFIRMED, sim.txs.single().status)
    }
    @Test fun `N02 非支付聊天和验证码不落入原始记录`() {
        assertNull(input("支付成功 ¥99.00", "聊天群"))
        assertNull(input("验证码 123456，支付成功 ¥30.00"))
        assertNull(input("支付成功 ¥30.00", pkg = "com.example.shop"))
        assertNull(input("账单解压码 123456"))
        assertNull(input("朋友发来图片"))
    }
    @Test fun `N03 扣款预告失败和营销不计支出`() {
        for (s in listOf("将于明天扣款¥12.00", "支付失败 ¥18.00", "满100元立减20元", "退款申请已提交 ¥30.00", "待支付 ¥13.00")) assertNull(input(s), s)
    }
    @Test fun `N04 支持7天补查窗口及轻微时钟超前并拒绝超窗异常时间`() {
        assertTrue(PaymentNotification.recent(now - PaymentNotification.MAX_PAST_MS, now))
        assertFalse(PaymentNotification.recent(now - PaymentNotification.MAX_PAST_MS - 1L, now))
        assertTrue(PaymentNotification.recent(now + 60_000L, now))
        assertFalse(PaymentNotification.recent(now + 60_001L, now))
    }
    @Test fun `N05 连续100笔不同交易逐条重推仍只记100笔`() {
        val sim = TestHarness.SimulatedLedger()
        repeat(100) { i ->
            val msg = input("支付成功 ¥${i+1}.00 商户：瑞幸咖啡", key = "wx-$i", time = now + i * 500L)!!
            assertEquals(TestHarness.Action.NEW, sim.ingest(msg).action)
            assertEquals(TestHarness.Action.IGNORE, sim.ingest(msg).action)
        }
        assertEquals(100, sim.txs.size)
        assertEquals(505000L, sim.txs.sumOf { it.amountCents })
    }
    @Test fun `N06 收到转账和红包不是支出`() {
        for (msg in listOf("收到转账 38.00元", "收到红包 ¥8.88", "收款成功 ¥20.00")) {
            val sim = TestHarness.SimulatedLedger()
            sim.ingest(input(msg, "支付宝", PKG_ALIPAY)!!)
            assertEquals(TxType.INCOME, sim.txs.single().type)
        }
    }
    @Test fun `N07 真实扣款与退款不重复算支出`() {
        val sim = TestHarness.SimulatedLedger()
        sim.ingest(input("自动扣费成功 ¥38.00 商户：视频会员")!!)
        sim.ingest(input("退款成功 ¥38.00 原路退回", key = "refund", time = now + 4000)!!)
        assertEquals(2, sim.txs.size)
        assertTrue(sim.txs.last().isRefundOffset)
    }
    @Test fun `N09 免密续费和转账成功无需币种前缀`() {
        for (text in listOf("自动续费成功 25.00元", "转账成功 25元")) {
            val sim = TestHarness.SimulatedLedger()
            sim.ingest(input(text)!!)
            assertEquals(2500L, sim.txs.single().amountCents)
            assertEquals(TxType.EXPENSE, sim.txs.single().type)
        }
        assertNull(input("支付未完成 25.00元"))
    }
    @Test fun `N10 不把无商户提示随意关联到两个不同商户`() {
        val sim = TestHarness.SimulatedLedger()
        sim.ingest(input("支付成功 ¥12.00 商户：星巴克")!!)
        sim.ingest(input("支付成功 ¥12.00 商户：肯德基", key="b", time=now+9000)!!)
        val bank = input("您尾号5678的信用卡消费人民币12.00元", "招商银行", "cmb.pb", "c", now+15000)!!
        assertEquals(TestHarness.Action.UNPARSED, sim.ingest(bank).action)
        assertEquals(2, sim.txs.size)
        assertTrue(sim.txs.take(2).all { it.payMethod == null })
    }
    @Test fun `N08 银行和微信同笔合并并补分类`() {
        val sim = TestHarness.SimulatedLedger()
        sim.ingest(input("支付成功 ¥66.60")!!)
        val other = input("您尾号1234的信用卡消费人民币66.60元，商户：肯德基", "招商银行", "cmb.pb", "cmb", now + 8000)!!
        assertEquals(TestHarness.Action.MERGE, sim.ingest(other).action)
        assertEquals("肯德基", sim.txs.single().merchant)
        assertEquals(TxStatus.CONFIRMED, sim.txs.single().status)
    }
    @Test fun `N11 折叠摘要在无同组子通知或实时兜底时保留文本行避免漏记`() {
        val summary = RawNotificationPayload(
            key = "wx-summary",
            packageName = PKG_WECHAT,
            postTime = now,
            isGroupSummary = true,
            title = "微信支付",
            text = "2条支付消息",
            textLines = listOf("支付成功 ¥12.00 商户：瑞幸咖啡", "支付成功 ¥8.00 商户：蜜雪冰城")
        )
        val rescued = NotificationContentExtractor.extract(summary, hasSiblingNonSummary = false)
        assertFalse(rescued.groupSummarySkipped)
        assertEquals(2, rescued.items.size)
        val sim = TestHarness.SimulatedLedger()
        rescued.items.forEach { item ->
            val inp = input(item.body, item.title, PKG_WECHAT, item.key, now)!!
            sim.ingest(inp)
        }
        assertEquals(2, sim.txs.size)
        assertEquals(2000L, sim.txs.sumOf { it.amountCents })

        val skipped = NotificationContentExtractor.extract(summary, hasSiblingNonSummary = true)
        assertTrue(skipped.groupSummarySkipped)
        assertTrue(skipped.items.isEmpty())
    }
}
