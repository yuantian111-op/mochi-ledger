package com.mochi.ledger

import com.mochi.ledger.domain.dedup.IngestInput
import com.mochi.ledger.domain.model.SourceType
import com.mochi.ledger.domain.model.TxType
import com.mochi.ledger.parser.*
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import java.time.LocalDate
import java.time.ZoneId

class PaymentPageAutoTest {
    private val zone = ZoneId.of("Asia/Shanghai")
    private fun ts(y: Int, m: Int, d: Int, h: Int, mi: Int): Long =
        LocalDate.of(y, m, d).atTime(h, mi).atZone(zone).toInstant().toEpochMilli()

    private fun node(t: String, top: Int, left: Int = 60) = ScreenTextNode(t, left, top, left + 420, top + 44)

    @Test
    fun `微信支付成功页无需任何操作自动识别为支出`() {
        val nodes = listOf(
            node("微信", 80),           // 状态栏
            node("账单模拟器", 180),     // Activity 顶栏标题干扰项，不能被当作商户
            node("支付成功", 300),
            node("瑞幸咖啡(高新店)", 380),
            node("-19.90", 460, left = 760),
            node("支付方式", 540),
            node("零钱", 540, left = 300),
            node("完成", 640)
        )
        val r = PaymentPageParser.parse(nodes, "WECHAT", ts(2026, 12, 26, 15, 30))
        assertTrue(r is PageAutoResult.PaymentSuccess, "应识别为支付成功页：$r")
        val tx = (r as PageAutoResult.PaymentSuccess).item
        assertEquals(1990L, tx.amountCents)
        assertEquals(ParsedKind.EXPENSE, tx.kind)
        assertTrue(tx.merchant.contains("瑞幸咖啡"), "商户：${tx.merchant}")
        assertTrue(tx.pseudoOrderNo.startsWith("SCR_"))
        assertTrue(tx.note.contains("零钱"))
    }

    @Test
    fun `支付宝付款成功页识别支出与商户`() {
        val nodes = listOf(
            node("付款成功", 280),
            node("美团外卖", 360),
            node("¥45.00", 440, left = 760),
            node("付款方式", 520),
            node("花呗", 520, left = 300),
            node("查看账单详情", 620)
        )
        val r = PaymentPageParser.parse(nodes, "ALIPAY", ts(2026, 12, 26, 12, 15))
        assertTrue(r is PageAutoResult.PaymentSuccess)
        val tx = (r as PageAutoResult.PaymentSuccess).item
        assertEquals(4500L, tx.amountCents)
        assertEquals(ParsedKind.EXPENSE, tx.kind)
        assertTrue(tx.merchant.contains("美团"))
    }

    @Test
    fun `微信收款到账页自动识别为收入`() {
        val nodes = listOf(
            node("收款到账", 300),
            node("二维码收款", 360),
            node("¥88.00", 440, left = 760),
            node("已存入零钱", 520),
            node("完成", 620)
        )
        val r = PaymentPageParser.parse(nodes, "WECHAT", ts(2026, 12, 26, 16, 0))
        assertTrue(r is PageAutoResult.PaymentSuccess)
        val tx = (r as PageAutoResult.PaymentSuccess).item
        assertEquals(8800L, tx.amountCents)
        assertEquals(ParsedKind.INCOME, tx.kind)
    }

    @Test
    fun `聊天页文字里出现支付成功和金额绝不误记账`() {
        val nodes = listOf(
            node("张三", 100),
            node("我刚刚支付成功 ¥19.90 哈哈哈", 300),
            node("支付方式零钱 完成", 360),
            node("发送消息", 2300, left = 300),
            node("按住 说话", 2200, left = 800)
        )
        val r = PaymentPageParser.parse(nodes, "WECHAT", ts(2026, 12, 26, 15, 30))
        assertEquals(PageAutoResult.None, r)
    }

    @Test
    fun `账单列表页走向顺路抓而不是支付成功页`() {
        val nodes = listOf(
            node("2026年12月26日", 150),
            node("瑞幸咖啡(高新店)", 230), node("商户消费", 276), node("12:15", 322), node("19.90", 230, left = 800),
            node("美团外卖", 380), node("商户消费", 426), node("13:20", 472), node("45.00", 380, left = 800)
        )
        val r = PaymentPageParser.parse(nodes, "WECHAT", ts(2026, 12, 26, 15, 30))
        assertTrue(r is PageAutoResult.BillListItems, "列表页应走顺路抓：$r")
        assertEquals(2, (r as PageAutoResult.BillListItems).items.size)
    }

    @Test
    fun `支付成功页与实时通知同笔自动合并只记1条`() {
        val sim = TestHarness.SimulatedLedger()
        val t = ts(2026, 12, 26, 15, 30)
        // 实时通知先到
        sim.ingest(IngestInput(
            sourceType = SourceType.WECHAT_NOTIF, packageName = "com.tencent.mm",
            notifKey = "k1", rawTitle = "微信支付", rawContent = "支付成功 ¥19.90 商户全称：瑞幸咖啡(高新店)",
            capturedAt = t, postTime = t
        ))
        assertEquals(1, sim.txs.size)

        // 无障碍支付成功页同时触发
        val nodes = listOf(node("支付成功", 300), node("瑞幸咖啡(高新店)", 380), node("-19.90", 460, left = 760), node("零钱", 540), node("完成", 620))
        val tx = (PaymentPageParser.parse(nodes, "WECHAT", t + 2000) as PageAutoResult.PaymentSuccess).item
        val pre = ParsedTx(tx.kind, tx.amountCents, tx.merchant, null, tx.pseudoOrderNo, tx.occurredAt)
        val out = sim.ingest(IngestInput(
            sourceType = SourceType.SCREEN_WECHAT, packageName = "com.tencent.mm",
            rawTitle = "支付成功页自动记账", rawContent = tx.rawSummary, capturedAt = t + 2000, postTime = tx.occurredAt,
            preParsed = pre, csvOrderNo = tx.pseudoOrderNo
        ))
        assertEquals(TestHarness.Action.MERGE, out.action, "应与实时通知合并而不是新增")
        assertEquals(1, sim.txs.size)
        assertTrue(sim.txs[0].orderNo!!.startsWith("SCR_"))

        // 页面因 contentChanged 再次触发同一页面：伪单号幂等 IGNORE
        val out2 = sim.ingest(IngestInput(
            sourceType = SourceType.SCREEN_WECHAT, packageName = "com.tencent.mm",
            rawTitle = "支付成功页自动记账", rawContent = tx.rawSummary, capturedAt = t + 4000, postTime = tx.occurredAt,
            preParsed = pre, csvOrderNo = tx.pseudoOrderNo
        ))
        assertEquals(TestHarness.Action.IGNORE, out2.action)
        assertEquals(1, sim.txs.size)
    }
}
