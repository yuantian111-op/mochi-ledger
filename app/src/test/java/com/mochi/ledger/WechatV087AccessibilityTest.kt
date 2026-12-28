package com.mochi.ledger

import com.mochi.ledger.capture.AccessibilityHeartbeatSnapshot
import com.mochi.ledger.capture.ActiveNotifSnapshot
import com.mochi.ledger.capture.DiagnosticEngine
import com.mochi.ledger.capture.DiagnosticEvent
import com.mochi.ledger.capture.DiagnosticReportSnapshot
import com.mochi.ledger.capture.DiagnosticSeverity
import com.mochi.ledger.domain.dedup.IngestInput
import com.mochi.ledger.domain.model.PKG_ALIPAY
import com.mochi.ledger.domain.model.PKG_WECHAT
import com.mochi.ledger.domain.model.SourceType
import com.mochi.ledger.domain.model.TxType
import com.mochi.ledger.parser.PageAutoResult
import com.mochi.ledger.parser.ParsedTx
import com.mochi.ledger.parser.PaymentPageParser
import com.mochi.ledger.parser.ScreenBillParser
import com.mochi.ledger.parser.ScreenTextNode
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.time.LocalDate
import java.time.ZoneId

class WechatV087AccessibilityTest {
    private val zone = ZoneId.of("Asia/Shanghai")

    private fun ts(y: Int, m: Int, d: Int, h: Int, mi: Int, s: Int = 0): Long =
        LocalDate.of(y, m, d).atTime(h, mi, s).atZone(zone).toInstant().toEpochMilli()

    private fun node(t: String, top: Int, left: Int = 60, height: Int = 44, width: Int = 400) =
        ScreenTextNode(t, left, top, left + width, top + height)

    private fun vnode(t: String) = ScreenTextNode(t, 0, 0, 0, 0)

    @AfterEach
    fun tearDown() {
        DiagnosticEngine.resetAccessibilityHeartbeat()
        DiagnosticEngine.clearAccessibilityLogs()
    }

    @Test
    fun `微信真实提现详情页解析为BILL_DETAIL_PAGE并经DedupEngine标为EXCLUDED`() {
        val now = ts(2026, 12, 28, 16, 30)
        val nodes = listOf(
            node("零钱提现-招商银行(3668)", 220, left = 240, height = 50, width = 600),
            node("0.01", 290, left = 360, height = 84, width = 320),
            node("当前状态", 420, left = 60, width = 200),
            node("已到账", 420, left = 720, width = 220),
            node("提现金额", 480, left = 60, width = 200),
            node("¥0.01", 480, left = 720, width = 220),
            node("服务费", 540, left = 60, width = 200),
            node("¥0.00", 540, left = 720, width = 220),
            node("申请时间", 600, left = 60, width = 200),
            node("2026年12月28日 16:29:10", 600, left = 500, width = 460),
            node("到账时间", 660, left = 60, width = 200),
            node("2026年12月28日 16:29:41", 660, left = 500, width = 460),
            node("提现银行", 720, left = 60, width = 200),
            node("招商银行(3668)", 720, left = 620, width = 340),
            node("提现单号", 780, left = 60, width = 200),
            node("100004990120261228001", 780, left = 460, width = 520)
        )

        val result = PaymentPageParser.parse(nodes, "WECHAT", now)
        assertTrue(result is PageAutoResult.PaymentSuccess, "应识别为提现账单详情页：$result")
        val success = result as PageAutoResult.PaymentSuccess
        assertEquals("BILL_DETAIL_PAGE", success.pageType)
        val item = success.item
        assertEquals(1L, item.amountCents)
        assertEquals("100004990120261228001", item.realOrderNo)
        assertEquals("招商银行(3668)", item.payMethod)
        assertEquals("零钱提现", item.merchant)
        assertEquals(ts(2026, 12, 28, 16, 29, 10), item.occurredAt)

        val sim = TestHarness.SimulatedLedger()
        sim.ingest(
            IngestInput(
                sourceType = SourceType.SCREEN_WECHAT,
                packageName = PKG_WECHAT,
                notifKey = null,
                rawTitle = "账单详情页自动记账",
                rawContent = item.rawSummary,
                capturedAt = now,
                postTime = item.occurredAt,
                preParsed = ParsedTx(item.kind, item.amountCents, item.merchant, item.payMethod, item.realOrderNo, item.occurredAt),
                csvOrderNo = item.realOrderNo
            )
        )
        assertEquals(1, sim.txs.size)
        assertEquals(TxType.EXCLUDED, sim.txs.single().type)
        assertEquals(1L, sim.txs.single().amountCents)
        assertEquals("100004990120261228001", sim.txs.single().orderNo)
    }

    @Test
    fun `XWeb全虚拟节点微信支付成功页与提现结果页均可准确解析`() {
        val now = ts(2026, 12, 28, 16, 35)
        val payNodes = listOf(
            vnode("支付成功"),
            vnode("瑞幸咖啡(南山店)"),
            vnode("¥0.01"),
            vnode("支付方式"),
            vnode("零钱"),
            vnode("完成")
        )
        val payResult = PaymentPageParser.parse(payNodes, "WECHAT", now)
        assertTrue(payResult is PageAutoResult.PaymentSuccess, "虚拟节点支付成功页应命中：$payResult")
        val paySuccess = payResult as PageAutoResult.PaymentSuccess
        assertEquals("PAY_SUCCESS_PAGE", paySuccess.pageType)
        assertEquals(1L, paySuccess.item.amountCents)
        assertEquals("瑞幸咖啡(南山店)", paySuccess.item.merchant)
        assertEquals("零钱", paySuccess.item.payMethod)

        val wdNodes = listOf(
            vnode("零钱提现申请已提交"),
            vnode("提现金额"),
            vnode("¥0.01"),
            vnode("服务费"),
            vnode("¥0.00"),
            vnode("到账银行卡"),
            vnode("招商银行(3668)"),
            vnode("预计2小时内到账"),
            vnode("完成")
        )
        val wdResult = PaymentPageParser.parse(wdNodes, "WECHAT", now)
        assertTrue(wdResult is PageAutoResult.PaymentSuccess, "虚拟节点提现结果页应命中：$wdResult")
        val wdSuccess = wdResult as PageAutoResult.PaymentSuccess
        assertEquals("WITHDRAWAL_PAGE", wdSuccess.pageType)
        assertEquals(1L, wdSuccess.item.amountCents)
        assertEquals("零钱提现", wdSuccess.item.merchant)
        assertEquals("招商银行(3668)", wdSuccess.item.payMethod)
    }

    @Test
    fun `0元服务费及虚拟节点非零服务费均不干扰主金额选择且ScreenBillParser过滤0元`() {
        val now = ts(2026, 12, 28, 17, 0)
        // 真实提现详情页里服务费 ¥0.00 在前、¥0.01 在后也不受干扰
        val zeroFeeFirstNodes = listOf(
            node("零钱提现", 220, left = 360, height = 50, width = 320),
            node("服务费", 320, left = 60, width = 200),
            node("¥0.00", 320, left = 720, width = 220),
            node("提现金额", 390, left = 60, width = 200),
            node("¥0.01", 390, left = 720, width = 220),
            node("当前状态", 460, left = 60, width = 200),
            node("已到账", 460, left = 720, width = 220),
            node("提现单号", 530, left = 60, width = 200),
            node("100004990120261228002", 530, left = 460, width = 520)
        )
        val r1 = PaymentPageParser.parse(zeroFeeFirstNodes, "WECHAT", now) as PageAutoResult.PaymentSuccess
        assertEquals("BILL_DETAIL_PAGE", r1.pageType)
        assertEquals(1L, r1.item.amountCents)

        // 虚拟节点非零服务费 ¥0.10 不干扰提现金额 ¥100.00
        val virtualWithFee = listOf(
            vnode("零钱提现申请已提交"),
            vnode("提现金额"),
            vnode("¥100.00"),
            vnode("服务费"),
            vnode("¥0.10"),
            vnode("到账银行卡"),
            vnode("招商银行(3668)"),
            vnode("完成")
        )
        val r2 = PaymentPageParser.parse(virtualWithFee, "WECHAT", now) as PageAutoResult.PaymentSuccess
        assertEquals("WITHDRAWAL_PAGE", r2.pageType)
        assertEquals(10000L, r2.item.amountCents)

        // ScreenBillParser 保留 (0,0,0,0) 虚拟节点并过滤 0.00 节点
        val screenItems = ScreenBillParser.parseScreen(
            nodes = listOf(
                vnode("服务费"),
                vnode("¥0.00"),
                vnode("瑞幸咖啡"),
                vnode("¥19.90")
            ),
            channel = "WECHAT",
            refTimeMs = now
        )
        assertEquals(1, screenItems.size)
        assertEquals(1990L, screenItems.single().amountCents)
    }

    @Test
    fun `DiagnosticEngine无障碍心跳统计检查项区分及分享报告排布优化`() {
        DiagnosticEngine.resetAccessibilityHeartbeat()

        // 初始：未连接
        val initialHb = DiagnosticEngine.getAccessibilityHeartbeat()
        assertFalse(initialHb.serviceConnected)
        assertEquals(0, initialHb.totalEventCount)

        // 系统已开但尚未收到 onServiceConnected -> WARN
        val warnCheck = DiagnosticEngine.buildAccessibilityCheck(
            componentEnabled = true,
            serviceEnabled = true,
            heartbeat = initialHb
        )
        assertEquals(DiagnosticSeverity.WARN, warnCheck.severity)
        assertEquals("系统已开但服务未连接", warnCheck.statusText)

        // 模拟连接与微信/支付宝事件心跳（含敏感卡号与超长文本）
        val connectAt = ts(2026, 12, 28, 16, 20)
        DiagnosticEngine.updateAccessibilityConnection(true, atMs = connectAt)
        DiagnosticEngine.recordAccessibilityHeartbeat(
            packageName = PKG_WECHAT,
            className = "com.tencent.mm.plugin.wallet_core.ui.WalletOrderInfoUI",
            windowCount = 2,
            nodeCount = 28,
            samplePreview = "零钱提现 卡号6222021234567890 提现金额 ¥0.01 服务费 ¥0.00 提现单号100004990120261228001 预计2小时内到账 招商银行(3668) 已到账 完成 补充超长预览文本用于测试截断长度一百字"
        )
        DiagnosticEngine.recordAccessibilityHeartbeat(
            packageName = PKG_ALIPAY,
            className = "com.alipay.mobile.quinox.LauncherActivity",
            windowCount = 1,
            nodeCount = 10,
            samplePreview = "支付宝"
        )

        val hb = DiagnosticEngine.getAccessibilityHeartbeat()
        assertTrue(hb.serviceConnected)
        assertEquals(connectAt, hb.lastConnectedAtMs)
        assertEquals(2, hb.totalEventCount)
        assertEquals(1, hb.wechatEventCount)
        assertEquals(1, hb.alipayEventCount)
        assertEquals(2, hb.lastWechatWindowCount)
        assertEquals(28, hb.lastWechatNodeCount)
        assertEquals("com.tencent.mm.plugin.wallet_core.ui.WalletOrderInfoUI", hb.lastWechatActivityOrClass)
        assertTrue(hb.lastWechatEventAtMs > 0L)
        assertFalse(hb.lastWechatSamplePreview.contains("6222021234567890"), "心跳预览应脱敏长卡号")
        assertTrue(hb.lastWechatSamplePreview.length <= 104, "心跳预览应截断到100字附近，实际=${hb.lastWechatSamplePreview.length}")

        // 系统已开且真实连接 -> PASS
        val passCheck = DiagnosticEngine.buildAccessibilityCheck(
            componentEnabled = true,
            serviceEnabled = true,
            heartbeat = hb
        )
        assertEquals(DiagnosticSeverity.PASS, passCheck.severity)
        assertEquals("已真实连接", passCheck.statusText)
        assertTrue(passCheck.detail.contains("2"))
        assertTrue(passCheck.detail.contains("1"))
        assertTrue(passCheck.detail.contains("28"))

        // 分享报告排布：[无障碍支付页辅助与近期捕获] 位于 [4] 之后、[5] 之前
        val snapshot = DiagnosticReportSnapshot(
            appVersion = "v0.8.7 (16)",
            deviceInfo = "vivo V2301A / Android 16 (SDK 36)",
            generatedAtMs = ts(2026, 12, 28, 16, 40),
            checks = listOf(passCheck),
            totalAnyNotifReceived = 3,
            lastAnyNotifAtMs = ts(2026, 12, 28, 16, 30),
            lastTargetNotifAtMs = ts(2026, 12, 28, 16, 30),
            activeSnapshot = ActiveNotifSnapshot(available = true, totalCount = 1, targetCount = 0),
            crashLogPreview = null,
            accessibilityEnabled = true,
            accessibilityComponentEnabled = true,
            accessibilityHeartbeat = hb
        )
        val report = DiagnosticEngine.buildShareableReportInternal(
            snapshot = snapshot,
            loopback = null,
            recentEvents = listOf(DiagnosticEvent(connectAt, "A11Y", "onServiceConnected")),
            recentDiagnostics = emptyList()
        )
        val idx4 = report.indexOf("[4] 当前通知栏快照")
        val idxA11y = report.indexOf("[无障碍支付页辅助与近期捕获]")
        val idx5 = report.indexOf("[5] 生命周期")
        assertTrue(idx4 >= 0 && idxA11y > idx4 && idx5 > idxA11y, "无障碍段落必须位于[4]之后、[5]之前: idx4=$idx4, idxA11y=$idxA11y, idx5=$idx5")
        assertTrue(report.contains("真实连接：已连接"))
        assertTrue(report.contains("累计 2 次"))
        assertTrue(report.contains("微信 1 次"))
        assertTrue(report.contains("支付宝 1 次"))
        assertTrue(report.contains("窗口数：2 · 节点数：28"))
        assertTrue(report.contains("WalletOrderInfoUI"))
        assertFalse(report.contains("6222021234567890"))

        // 确认默认值契约
        assertEquals(AccessibilityHeartbeatSnapshot(), AccessibilityHeartbeatSnapshot(serviceConnected = false))
    }
}
