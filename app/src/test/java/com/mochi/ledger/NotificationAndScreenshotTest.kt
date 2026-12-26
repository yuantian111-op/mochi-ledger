package com.mochi.ledger

import com.mochi.ledger.domain.dedup.IngestInput
import com.mochi.ledger.domain.model.SourceType
import com.mochi.ledger.domain.model.TxStatus
import com.mochi.ledger.parser.NotificationPrefilter
import com.mochi.ledger.parser.NotificationSourceCatalog
import com.mochi.ledger.parser.ParseResult
import com.mochi.ledger.parser.ParsedKind
import com.mochi.ledger.parser.ParsedTx
import com.mochi.ledger.parser.ScreenshotBillParser
import com.mochi.ledger.parser.ScreenTextNode
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import java.io.File

class NotificationAndScreenshotTest {

    private fun node(text: String, centerY: Int, centerX: Int = 540): ScreenTextNode =
        ScreenTextNode(text, centerX - 80, centerY - 18, centerX + 80, centerY + 18)

    @Test
    fun `S-01 通知来源白名单可解析且包含银行与云闪付`() {
        val json = File("src/main/assets/notification_packages.json").readText(Charsets.UTF_8)
        val list = NotificationSourceCatalog.fromJson(json)
        assertTrue(list.size >= 15, "白名单应覆盖常见银行/支付 App，实际 ${list.size}")
        val pkgs = list.map { it.pkg }.toSet()
        assertTrue(pkgs.containsAll(listOf("com.unionpay", "cn.gov.pbc.dcep", "cmb.pb", "com.icbc", "com.sankuai.meituan")))
    }

    @Test
    fun `S-02 动账预筛放行银行消费通知并拒绝营销与验证码`() {
        assertTrue(NotificationPrefilter.looksLikeTransactionNotification("招商银行", "您尾号1234的信用卡于12月26日14:30消费人民币19.90元，商户：瑞幸咖啡"))
        assertTrue(NotificationPrefilter.looksLikeTransactionNotification("云闪付", "您尾号8888的银行卡支出35.00元"))
        assertTrue(NotificationPrefilter.looksLikeTransactionNotification("京东", "您的订单已支付成功，金额¥59.90"))
        // 噪声：营销立减、验证码、登录提醒、账单已出、还款提醒
        assertFalse(NotificationPrefilter.looksLikeTransactionNotification("招商银行", "掌上生活消费满100元立减20元优惠活动，快来领取"))
        assertFalse(NotificationPrefilter.looksLikeTransactionNotification("工商银行", "验证码 123456，您正在进行支付操作"))
        assertFalse(NotificationPrefilter.looksLikeTransactionNotification("招商银行", "您尾号1234的账户于12月26日登录手机银行"))
        assertFalse(NotificationPrefilter.looksLikeTransactionNotification("招商银行", "您的本期账单已出，应还金额 3,200.00元，还款成功后可提额"))
        assertFalse(NotificationPrefilter.looksLikeTransactionNotification("美团", "今日推荐：外卖满减，下单支付更优惠"))
    }

    @Test
    fun `S-03 银行 App 消费通知走 BANK 规则解析出金额与商户`() {
        val parser = TestHarness.loadParser()
        val now = 1_798_000_000_000L
        val r = parser.parse(
            "cmb.pb", "招商银行",
            "您尾号1234的信用卡于12月26日14:30消费人民币19.90元，商户：瑞幸咖啡(高新店)", now, now
        )
        assertTrue(r is ParseResult.Ok, "应解析成功：$r")
        val tx = (r as ParseResult.Ok).tx
        assertEquals(ParsedKind.EXPENSE, tx.kind)
        assertEquals(1990L, tx.amountCents)
        assertEquals("瑞幸咖啡(高新店)", tx.merchant)
        assertEquals("尾号1234", tx.payMethod)
    }

    @Test
    fun `S-04 截屏 OCR 文本 解析微信支付成功页`() {
        val nodes = listOf(
            node("支付成功", 420),
            node("瑞幸咖啡(高新店)", 620),
            node("¥19.90", 760),
            node("支付方式", 880),
            node("零钱", 920)
        )
        val res = ScreenshotBillParser.parse(nodes, 1_798_000_000_000L, 1080)
        assertNotNull(res)
        assertEquals("WECHAT", res!!.channel)
        assertEquals(1, res.items.size)
        val item = res.items[0]
        assertEquals(1990L, item.amountCents)
        assertEquals("瑞幸咖啡(高新店)", item.merchant)
        assertEquals(ParsedKind.EXPENSE, item.kind)
        assertTrue(item.pseudoOrderNo.startsWith("SCR_"))
    }

    @Test
    fun `S-05 截屏 OCR 丢失货币符号的裸金额与支付宝识别`() {
        val nodes = listOf(
            node("支付宝", 200),
            node("支付成功", 420),
            node("19.90", 760),
            node("花呗", 900)
        )
        val res = ScreenshotBillParser.parse(nodes, 1_798_000_000_000L, 1080)
        assertNotNull(res)
        assertEquals("ALIPAY", res!!.channel)
        assertEquals(1990L, res.items[0].amountCents)
        assertEquals("支付宝", res.items[0].merchant)
    }

    @Test
    fun `S-06 聊天页截图含支付成功字样不会误识别`() {
        val nodes = listOf(
            node("瑞幸咖啡", 420),
            node("支付成功 ¥19.90", 620),
            node("按住 说话", 1100),
            node("发送消息", 500)
        )
        assertNull(ScreenshotBillParser.parse(nodes, 1_798_000_000_000L, 1080))
    }

    @Test
    fun `S-08 支付后截屏把零钱与具体商户补回同一笔通知`() {
        val sim = TestHarness.SimulatedLedger()
        val t = 1_798_000_000_000L
        val initial = sim.ingest(IngestInput(
            sourceType = SourceType.WECHAT_NOTIF, packageName = "com.tencent.mm", notifKey = "wx-test",
            rawTitle = "微信支付", rawContent = "支付成功 ¥19.90", capturedAt = t, postTime = t
        ))
        assertEquals(TestHarness.Action.NEW, initial.action)
        val item = ScreenshotBillParser.parse(listOf(
            node("支付成功", 420), node("瑞幸咖啡(高新店)", 620), node("¥19.90", 760),
            node("支付方式零钱", 880), node("完成", 990)
        ), t + 2_000L, 1080)!!.items.single()
        val merged = sim.ingest(IngestInput(
            sourceType = SourceType.SCREEN_WECHAT, packageName = "com.mochi.ledger.screenshot", notifKey = null,
            rawTitle = "截图记账(支付后Shizuku截屏)", rawContent = item.rawSummary,
            capturedAt = item.occurredAt, postTime = item.occurredAt, forcePending = true,
            preParsed = ScreenshotBillParser.toParsedTx(item), csvOrderNo = item.pseudoOrderNo
        ))
        assertEquals(TestHarness.Action.MERGE, merged.action)
        assertEquals(initial.txId, merged.txId)
        val tx = sim.txs.single()
        assertEquals(1990L, tx.amountCents)
        assertEquals("瑞幸咖啡(高新店)", tx.merchant)
        assertEquals("零钱", tx.payMethod)
    }

    @Test
    fun `S-07 截图来源新建交易强制进待确认`() {
        val sim = TestHarness.SimulatedLedger()
        val t = 1_798_000_000_000L
        val pre = ParsedTx(ParsedKind.EXPENSE, 1990L, "截图商户", null, "SCR_TEST_0001", t)
        sim.ingest(
            IngestInput(
                sourceType = SourceType.SCREEN_WECHAT,
                packageName = "com.mochi.ledger.screenshot",
                notifKey = null,
                rawTitle = "截图记账(测试)",
                rawContent = "支付成功 ¥19.90 截图商户 零钱",
                capturedAt = t,
                postTime = t,
                preParsed = pre,
                csvOrderNo = "SCR_TEST_0001",
                forcePending = true
            )
        )
        assertEquals(1, sim.txs.size)
        assertEquals(TxStatus.PENDING, sim.txs[0].status)
        assertEquals("截图商户", sim.txs[0].merchant)
        assertEquals(1990L, sim.txs[0].amountCents)
    }
}
