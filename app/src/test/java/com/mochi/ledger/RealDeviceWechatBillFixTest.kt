package com.mochi.ledger

import com.mochi.ledger.capture.AccessibilityCapturePolicy
import com.mochi.ledger.capture.BillAccessibilityService
import com.mochi.ledger.data.ocr.MlKitOcrEngine
import com.mochi.ledger.domain.model.PKG_WECHAT
import com.mochi.ledger.parser.PageAutoResult
import com.mochi.ledger.parser.ParsedKind
import com.mochi.ledger.parser.PaymentPageParser
import com.mochi.ledger.parser.ScreenTextNode
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.time.LocalDate
import java.time.ZoneId

class RealDeviceWechatBillFixTest {
    private val zone = ZoneId.of("Asia/Shanghai")

    private fun ts(y: Int, m: Int, d: Int, h: Int, mi: Int, s: Int = 0): Long =
        LocalDate.of(y, m, d).atTime(h, mi, s).atZone(zone).toInstant().toEpochMilli()

    private fun node(t: String, top: Int, left: Int = 60, height: Int = 44, width: Int = 360) =
        ScreenTextNode(t, left, top, left + width, top + height)

    @Test
    fun `真机美团详单OCR完整还原_商户名绝不为小程序或姜团美团`() {
        val now = ts(2026, 12, 29, 14, 30)
        // 精确还原 check_mt_open.png 的 OCR 节点与布局坐标
        val nodes = listOf(
            node("X", 110, left = 42, height = 44, width = 44),
            node("姜团", 230, left = 468, height = 64, width = 144),
            node("美团", 318, left = 480, height = 52, width = 120),
            node("-11.65", 408, left = 360, height = 96, width = 360),
            node("当前状态", 560, left = 60, width = 200),
            node("支付成功", 560, left = 740, width = 220),
            node("支付时间", 630, left = 60, width = 200),
            node("2026年12月29日 12:06:07", 630, left = 480, width = 480),
            node("商品", 700, left = 60, width = 160),
            node("示例餐品（三楼店）-美团App-26122911200700001303155832316022", 700, left = 300, width = 700),
            node("收单机构", 790, left = 60, width = 200),
            node("北京钱袋宝支付技术有限公司", 790, left = 420, width = 540),
            node("支付方式", 860, left = 60, width = 200),
            node("招商银行储蓄卡(3668)", 860, left = 540, width = 420),
            node("交易单号", 930, left = 60, width = 200),
            node("4500000648202601010000000001", 930, left = 380, width = 620),
            node("商家小程序", 1040, left = 60, width = 240),
            node("美团 >", 1040, left = 820, width = 180),
            node("账单服务", 1150, left = 60, width = 200),
            node("对订单有疑惑", 1220, left = 60, width = 260),
            node("发起群收款", 1220, left = 560, width = 240),
            node("在此商户的交易", 1290, left = 60, width = 300),
            node("申请电子凭证", 1290, left = 560, width = 260),
            node("联系商家", 1360, left = 60, width = 200)
        )

        val res = PaymentPageParser.parse(nodes, "WECHAT", now, 1080)
        assertTrue(res is PageAutoResult.PaymentSuccess, "美团详单应命中 BILL_DETAIL_PAGE，实际=$res")
        val ok = res as PageAutoResult.PaymentSuccess
        assertEquals("BILL_DETAIL_PAGE", ok.pageType)
        assertEquals("美团", ok.item.merchant)
        assertNotEquals("小程序", ok.item.merchant)
        assertNotEquals("姜团美团", ok.item.merchant)
        assertEquals(1165L, ok.item.amountCents)
        assertEquals(ParsedKind.EXPENSE, ok.item.kind)
        assertEquals(ts(2026, 12, 29, 12, 6, 7), ok.item.occurredAt)
        assertEquals("招商银行储蓄卡(3668)", ok.item.payMethod)
        assertEquals("4500000648202601010000000001", ok.item.realOrderNo)
    }

    @Test
    fun `复合标签词与重复短商户行保护`() {
        val now = ts(2026, 12, 29, 14, 30)
        // 无「商家」标签且出现「美团」+「美团」上下紧邻，不能拼成「美团美团」
        val duplicateLogoNodes = listOf(
            node("账单详情", 100, left = 440, width = 200),
            node("美团", 250, left = 480, height = 50, width = 120),
            node("美团", 312, left = 480, height = 50, width = 120),
            node("-11.65", 400, left = 360, height = 96, width = 360),
            node("当前状态", 560, left = 60, width = 200),
            node("支付成功", 560, left = 740, width = 220),
            node("支付时间", 630, left = 60, width = 200),
            node("2026年12月29日 12:06:07", 630, left = 480, width = 480),
            node("交易单号", 700, left = 60, width = 200),
            node("4500000648202601010000000001", 700, left = 380, width = 620),
            node("商家小程序", 820, left = 60, width = 240),
            node("联系商家", 890, left = 60, width = 200)
        )
        val res = PaymentPageParser.parse(duplicateLogoNodes, "WECHAT", now, 1080)
        assertTrue(res is PageAutoResult.PaymentSuccess)
        assertEquals("美团", (res as PageAutoResult.PaymentSuccess).item.merchant)

        // 含「收款方留言 谢谢」不应把「留言 谢谢」误当商户名
        val labelPrefixNoiseNodes = listOf(
            node("账单详情", 100, left = 440, width = 200),
            node("星巴克", 300, left = 450, height = 50, width = 180),
            node("-35.00", 390, left = 360, height = 96, width = 360),
            node("当前状态", 550, left = 60, width = 200),
            node("支付成功", 550, left = 740, width = 220),
            node("支付时间", 620, left = 60, width = 200),
            node("2026年12月29日 13:10:00", 620, left = 480, width = 480),
            node("收款方留言 谢谢惠顾", 690, left = 60, width = 360),
            node("交易单号", 760, left = 60, width = 200),
            node("4500000648202601010000000002", 760, left = 380, width = 620)
        )
        val res2 = PaymentPageParser.parse(labelPrefixNoiseNodes, "WECHAT", now, 1080)
        assertTrue(res2 is PageAutoResult.PaymentSuccess)
        assertEquals("星巴克", (res2 as PageAutoResult.PaymentSuccess).item.merchant)
    }

    @Test
    fun `真机美团详单三行折行时间与姜团纠偏`() {
        val refTime = ts(2026, 12, 29, 22, 52, 6)
        val rawNodes = listOf(
            node("X", 110, left = 42, height = 44, width = 44),
            node("姜团", 290, left = 480, height = 64, width = 120),
            node("-11.65", 408, left = 360, height = 96, width = 360),
            node("当前状态", 560, left = 60, width = 200),
            node("支付成功", 560, left = 740, width = 220),
            node("支付时间", 630, left = 60, width = 200),
            node("2026年12月29日", 630, left = 480, width = 320),
            node("12:06:07", 682, left = 480, width = 200),
            node("商品", 750, left = 60, width = 160),
            node("示例餐品（三楼店）-美团App-26122911200700001303155832316022", 750, left = 300, width = 700),
            node("支付方式", 860, left = 60, width = 200),
            node("招商银行储蓄卡(3668)", 860, left = 540, width = 420),
            node("交易单号", 930, left = 60, width = 200),
            node("4500000648202601010000000001", 930, left = 380, width = 620)
        )
        val normalized = rawNodes.map { it.copy(text = MlKitOcrEngine.normalizeOcrFinanceText(it.text)) }

        val res = PaymentPageParser.parse(normalized, "WECHAT", refTime, 1080)
        assertTrue(res is PageAutoResult.PaymentSuccess, "美团三行折行详单应命中 BILL_DETAIL_PAGE，实际=$res")
        val ok = res as PageAutoResult.PaymentSuccess
        assertEquals("BILL_DETAIL_PAGE", ok.pageType)
        assertEquals("美团", ok.item.merchant)
        assertEquals(1165L, ok.item.amountCents)
        assertEquals(ts(2026, 12, 29, 12, 6, 7), ok.item.occurredAt)
        assertNotEquals(refTime, ok.item.occurredAt)
    }

    @Test
    fun `真机微信昨日零钱充值详单_含充值完成与充值时间跨行`() {
        val refTime = ts(2026, 12, 29, 22, 52, 6)
        val rawNodes = listOf(
            node("零钱充值-来自招商银行储蓄卡(3668)", 260, left = 180, width = 720),
            node("0.01", 360, left = 400, height = 96, width = 280),
            node("当前状态", 520, left = 60, width = 200),
            node("充值完成", 520, left = 720, width = 220),
            node("充值时间", 590, left = 60, width = 200),
            node("2026年12月28日", 590, left = 480, width = 320),
            node("16:30:04", 642, left = 480, width = 200),
            node("支付方式", 710, left = 60, width = 200),
            node("招商银行储蓄卡(3668)", 710, left = 540, width = 420),
            node("交易单号", 780, left = 60, width = 200),
            node("110261228100000000000000000001", 780, left = 380, width = 620)
        )
        val normalized = rawNodes.map { it.copy(text = MlKitOcrEngine.normalizeOcrFinanceText(it.text)) }

        val res = PaymentPageParser.parse(normalized, "WECHAT", refTime, 1080)
        assertTrue(res is PageAutoResult.PaymentSuccess, "零钱充值详单应命中 PaymentSuccess，实际=$res")
        val ok = res as PageAutoResult.PaymentSuccess
        assertEquals(1L, ok.item.amountCents)
        assertEquals(ts(2026, 12, 28, 16, 30, 4), ok.item.occurredAt)
        assertNotEquals(refTime, ok.item.occurredAt)
        assertEquals("110261228100000000000000000001", ok.item.realOrderNo)
        assertTrue(ok.item.merchant.contains("零钱充值"), "商户名应含零钱充值，实际=${ok.item.merchant}")
    }

    @Test
    fun `同MMWebViewUI窗口连续切页冷却重探测策略`() {
        val webView = "com.tencent.mm.plugin.webview.ui.tools.MMWebViewUI"
        val unknownWindow = "com.tencent.mm.ui.SomeUnknownActivity"
        val now = 20_000L
        val reprobe = AccessibilityCapturePolicy.OCR_SAME_WINDOW_REPROBE_MS
        assertEquals(2_200L, reprobe)

        // 1) MMWebViewUI + consecutiveMissCount == 2：< 2200ms 拦截，>= 2200ms 放行
        assertFalse(
            AccessibilityCapturePolicy.shouldTriggerOcrFallback(
                sdkInt = 36,
                pkg = PKG_WECHAT,
                windowClass = webView,
                a11yNodeCount = 0,
                lastOcrAtMs = now - (reprobe - 1L),
                nowMs = now,
                consecutiveMissCount = 2
            )
        )
        assertTrue(
            AccessibilityCapturePolicy.shouldTriggerOcrFallback(
                sdkInt = 36,
                pkg = PKG_WECHAT,
                windowClass = webView,
                a11yNodeCount = 0,
                lastOcrAtMs = now - reprobe,
                nowMs = now,
                consecutiveMissCount = 2
            )
        )

        // 2) MMWebViewUI + capturedOnCurrentWindow == true：< 2200ms 拦截，>= 2200ms 放行
        assertFalse(
            BillAccessibilityService.shouldTriggerOcrFallback(
                sdkInt = 36,
                pkg = PKG_WECHAT,
                windowClass = webView,
                a11yNodeCount = 0,
                lastOcrAtMs = now - (reprobe - 1L),
                nowMs = now,
                consecutiveMissCount = 0,
                capturedOnCurrentWindow = true
            )
        )
        assertTrue(
            BillAccessibilityService.shouldTriggerOcrFallback(
                sdkInt = 36,
                pkg = PKG_WECHAT,
                windowClass = webView,
                a11yNodeCount = 0,
                lastOcrAtMs = now - reprobe,
                nowMs = now,
                consecutiveMissCount = 0,
                capturedOnCurrentWindow = true
            )
        )

        // 3) 非已知支付窗（即便 0 节点且已超 2200ms）仍被拦截
        assertFalse(
            AccessibilityCapturePolicy.shouldTriggerOcrFallback(
                sdkInt = 36,
                pkg = PKG_WECHAT,
                windowClass = unknownWindow,
                a11yNodeCount = 0,
                lastOcrAtMs = now - 10_000L,
                nowMs = now,
                consecutiveMissCount = 2
            )
        )
        assertFalse(
            AccessibilityCapturePolicy.shouldTriggerOcrFallback(
                sdkInt = 36,
                pkg = PKG_WECHAT,
                windowClass = unknownWindow,
                a11yNodeCount = 0,
                lastOcrAtMs = now - 10_000L,
                nowMs = now,
                consecutiveMissCount = 0,
                capturedOnCurrentWindow = true
            )
        )
    }
}
