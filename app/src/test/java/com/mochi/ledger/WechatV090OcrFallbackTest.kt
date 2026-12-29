package com.mochi.ledger

import com.mochi.ledger.capture.AccessibilityHeartbeatSnapshot
import com.mochi.ledger.capture.ActiveNotifSnapshot
import com.mochi.ledger.capture.BillAccessibilityService
import com.mochi.ledger.capture.DiagnosticEngine
import com.mochi.ledger.capture.DiagnosticEvent
import com.mochi.ledger.capture.DiagnosticReportSnapshot
import com.mochi.ledger.domain.dedup.IngestInput
import com.mochi.ledger.domain.model.PKG_ALIPAY
import com.mochi.ledger.domain.model.PKG_WECHAT
import com.mochi.ledger.domain.model.SourceType
import com.mochi.ledger.domain.model.TxType
import com.mochi.ledger.parser.PageAutoResult
import com.mochi.ledger.parser.ParsedKind
import com.mochi.ledger.parser.ParsedTx
import com.mochi.ledger.parser.PaymentPageParser
import com.mochi.ledger.parser.ScreenTextNode
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.time.LocalDate
import java.time.ZoneId

class WechatV090OcrFallbackTest {
    private val zone = ZoneId.of("Asia/Shanghai")

    private fun ts(y: Int, m: Int, d: Int, h: Int, mi: Int, s: Int = 0): Long =
        LocalDate.of(y, m, d).atTime(h, mi, s).atZone(zone).toInstant().toEpochMilli()

    private fun node(t: String, top: Int, left: Int = 60, height: Int = 44, width: Int = 360) =
        ScreenTextNode(t, left, top, left + width, top + height)

    @AfterEach
    fun tearDown() {
        DiagnosticEngine.resetAccessibilityHeartbeat()
        DiagnosticEngine.clearAccessibilityLogs()
    }

    @Test
    fun `shouldTriggerOcrFallback全分支决策门禁校验`() {
        val now = 10_000L

        // 1) MMWebViewUI 0 节点放行
        assertTrue(
            BillAccessibilityService.shouldTriggerOcrFallback(
                sdkInt = 36,
                pkg = PKG_WECHAT,
                windowClass = "com.tencent.mm.plugin.webview.ui.tools.MMWebViewUI",
                a11yNodeCount = 0,
                lastOcrAtMs = 0L,
                nowMs = now,
                consecutiveMissCount = 0
            )
        )

        // 2) LauncherUI 25 节点拦截（普通聊天页绝不截屏）
        assertFalse(
            BillAccessibilityService.shouldTriggerOcrFallback(
                sdkInt = 36,
                pkg = PKG_WECHAT,
                windowClass = "com.tencent.mm.ui.LauncherUI",
                a11yNodeCount = 25,
                lastOcrAtMs = 0L,
                nowMs = now,
                consecutiveMissCount = 0
            )
        )

        // v0.9.7：LauncherUI 已纳入严格排除名单，即便节点数 <= 3 也不允许兜底截屏（防主界面/聊天列表误截屏）
        assertFalse(
            BillAccessibilityService.shouldTriggerOcrFallback(
                sdkInt = 36,
                pkg = PKG_WECHAT,
                windowClass = "com.tencent.mm.ui.LauncherUI",
                a11yNodeCount = 1,
                lastOcrAtMs = 0L,
                nowMs = now,
                consecutiveMissCount = 0
            )
        )

        // 3) 排除非支付窗口（朋友圈、视频号、通话、相机、相册、设置、联系人等）
        val excludedWindows = listOf(
            "com.tencent.mm.plugin.sns.ui.SnsTimeLineUI",
            "com.tencent.mm.plugin.finder.ui.FinderHomeUI",
            "com.tencent.mm.plugin.finder.ui.FinderShareFeedUI",
            "com.tencent.mm.plugin.voip.ui.VideoActivity",
            "com.tencent.mm.plugin.recordvideo.activity.MMRecordCameraUI",
            "com.tencent.mm.plugin.gallery.ui.AlbumPreviewUI",
            "com.tencent.mm.plugin.gallery.ui.GalleryEntryUI",
            "com.tencent.mm.plugin.gallery.ui.ImagePreviewUI",
            "com.tencent.mm.plugin.setting.ui.setting.SettingsUI",
            "com.tencent.mm.plugin.profile.ui.ContactInfoUI",
            "com.tencent.mm.ui.transmit.SelectConversationUI"
        )
        for (cls in excludedWindows) {
            assertTrue(BillAccessibilityService.isExcludedNonPaymentWindow(cls), "应排除窗口: $cls")
            assertFalse(
                BillAccessibilityService.shouldTriggerOcrFallback(
                    sdkInt = 36,
                    pkg = PKG_WECHAT,
                    windowClass = cls,
                    a11yNodeCount = 0,
                    lastOcrAtMs = 0L,
                    nowMs = now,
                    consecutiveMissCount = 0
                ),
                "排除窗口不得触发 OCR: $cls"
            )
        }

        // 4) 已知支付/账单/提现窗口即使节点数 > 3 未命中也放行
        val paymentWindows = listOf(
            "com.tencent.mm.plugin.webview.ui.tools.MMWebViewUI",
            "com.tencent.mm.plugin.wallet_core.ui.WalletOrderInfoUI",
            "com.tencent.mm.plugin.remittance.ui.RemittanceResultUI",
            "com.tencent.mm.plugin.wallet.balance.ui.WalletBalanceFetchResultUI",
            "com.tencent.mm.plugin.collect.ui.CollectBillUI",
            "com.tencent.mm.plugin.luckymoney.ui.LuckyMoneyDetailUI",
            "com.tencent.mm.plugin.offline.ui.WalletOfflineCoinPurseUI",
            "com.tencent.tenpay.PayCashierUI",
            "com.alipay.mobile.trade.TradeDetailActivity"
        )
        for (cls in paymentWindows) {
            assertTrue(BillAccessibilityService.isKnownPaymentOrBillWindow(cls), "应识别为支付/账单窗口: $cls")
            assertTrue(
                BillAccessibilityService.shouldTriggerOcrFallback(
                    sdkInt = 34,
                    pkg = if (cls.contains("alipay")) PKG_ALIPAY else PKG_WECHAT,
                    windowClass = cls,
                    a11yNodeCount = 18,
                    lastOcrAtMs = 0L,
                    nowMs = now,
                    consecutiveMissCount = 0
                ),
                "已知支付/账单窗口应放行 OCR: $cls"
            )
        }

        // 5) 未知非支付窗口且节点 > 3 拦截
        assertFalse(
            BillAccessibilityService.shouldTriggerOcrFallback(
                sdkInt = 36,
                pkg = PKG_WECHAT,
                windowClass = "com.tencent.mm.ui.SomeOtherActivity",
                a11yNodeCount = 12,
                lastOcrAtMs = 0L,
                nowMs = now,
                consecutiveMissCount = 0
            )
        )

        // 6) 冷却间隔拦截与释放
        assertFalse(
            BillAccessibilityService.shouldTriggerOcrFallback(
                sdkInt = 36,
                pkg = PKG_WECHAT,
                windowClass = "com.tencent.mm.plugin.webview.ui.tools.MMWebViewUI",
                a11yNodeCount = 0,
                lastOcrAtMs = now - 1_599L,
                nowMs = now,
                consecutiveMissCount = 0,
                minIntervalMs = 1_600L
            )
        )
        assertTrue(
            BillAccessibilityService.shouldTriggerOcrFallback(
                sdkInt = 36,
                pkg = PKG_WECHAT,
                windowClass = "com.tencent.mm.plugin.webview.ui.tools.MMWebViewUI",
                a11yNodeCount = 0,
                lastOcrAtMs = now - 1_600L,
                nowMs = now,
                consecutiveMissCount = 0,
                minIntervalMs = 1_600L
            )
        )

        // 7) 连续失败 >= 2 次拦截
        assertFalse(
            BillAccessibilityService.shouldTriggerOcrFallback(
                sdkInt = 36,
                pkg = PKG_WECHAT,
                windowClass = "com.tencent.mm.plugin.webview.ui.tools.MMWebViewUI",
                a11yNodeCount = 0,
                lastOcrAtMs = 0L,
                nowMs = now,
                consecutiveMissCount = 2
            )
        )
        assertTrue(
            BillAccessibilityService.shouldTriggerOcrFallback(
                sdkInt = 36,
                pkg = PKG_WECHAT,
                windowClass = "com.tencent.mm.plugin.webview.ui.tools.MMWebViewUI",
                a11yNodeCount = 0,
                lastOcrAtMs = 0L,
                nowMs = now,
                consecutiveMissCount = 1
            )
        )

        // 8) SDK < 30 拦截 & 非目标包名拦截
        assertFalse(
            BillAccessibilityService.shouldTriggerOcrFallback(
                sdkInt = 29,
                pkg = PKG_WECHAT,
                windowClass = "com.tencent.mm.plugin.webview.ui.tools.MMWebViewUI",
                a11yNodeCount = 0,
                lastOcrAtMs = 0L,
                nowMs = now,
                consecutiveMissCount = 0
            )
        )
        assertFalse(
            BillAccessibilityService.shouldTriggerOcrFallback(
                sdkInt = 36,
                pkg = "com.android.settings",
                windowClass = "com.tencent.mm.plugin.webview.ui.tools.MMWebViewUI",
                a11yNodeCount = 0,
                lastOcrAtMs = 0L,
                nowMs = now,
                consecutiveMissCount = 0
            )
        )

        // 9) 真实窗口类名判断与截图错误码映射
        assertTrue(BillAccessibilityService.isRealWindowClass("com.tencent.mm.plugin.webview.ui.tools.MMWebViewUI"))
        assertFalse(BillAccessibilityService.isRealWindowClass("android.widget.FrameLayout"))
        assertFalse(BillAccessibilityService.isRealWindowClass("android.view.ViewGroup"))
        assertFalse(BillAccessibilityService.isRealWindowClass("androidx.recyclerview.widget.RecyclerView"))
        assertFalse(BillAccessibilityService.isRealWindowClass("FrameLayout"))
        assertEquals("ERR_INTERNAL(1)", BillAccessibilityService.formatScreenshotErrorStatus(1))
        assertEquals("ERR_NO_ACCESS(2)", BillAccessibilityService.formatScreenshotErrorStatus(2))
        assertEquals("ERR_INTERVAL_SHORT(3)", BillAccessibilityService.formatScreenshotErrorStatus(3))
        assertEquals("ERR_INVALID_DISPLAY(4)", BillAccessibilityService.formatScreenshotErrorStatus(4))
        assertEquals("ERR_SECURE_WINDOW(5)", BillAccessibilityService.formatScreenshotErrorStatus(5))
        assertEquals("ERR_99", BillAccessibilityService.formatScreenshotErrorStatus(99))
    }

    @Test
    fun `DiagnosticEngine记录窗口Activity与OCR兜底状态并输出到分享报告`() {
        val defaultHb = AccessibilityHeartbeatSnapshot()
        assertEquals("", defaultHb.lastWindowStateClass)
        assertEquals(0, defaultHb.ocrFallbackAttempts)
        assertEquals(0, defaultHb.ocrFallbackSuccessCount)
        assertEquals("", defaultHb.lastOcrFallbackStatus)
        assertEquals(0, defaultHb.lastOcrNodeCount)
        assertEquals("", defaultHb.lastOcrSamplePreview)

        DiagnosticEngine.recordAccessibilityWindowState(
            packageName = PKG_WECHAT,
            windowClass = "com.tencent.mm.plugin.webview.ui.tools.MMWebViewUI"
        )
        DiagnosticEngine.recordAccessibilityOcrFallback(
            packageName = PKG_WECHAT,
            status = "NO_MATCH",
            nodeCount = 5,
            samplePreview = "加载中 请稍候",
            succeeded = false
        )
        DiagnosticEngine.recordAccessibilityOcrFallback(
            packageName = PKG_WECHAT,
            status = "HIT:BILL_DETAIL_PAGE",
            nodeCount = 16,
            samplePreview = "账单详情 瑞幸咖啡 -28.50 卡号6222021234567890 当前状态 支付成功",
            succeeded = true
        )

        val hb = DiagnosticEngine.getAccessibilityHeartbeat()
        assertEquals("com.tencent.mm.plugin.webview.ui.tools.MMWebViewUI", hb.lastWindowStateClass)
        assertEquals(2, hb.ocrFallbackAttempts)
        assertEquals(1, hb.ocrFallbackSuccessCount)
        assertEquals("HIT:BILL_DETAIL_PAGE", hb.lastOcrFallbackStatus)
        assertEquals(16, hb.lastOcrNodeCount)
        assertTrue(hb.lastOcrSamplePreview.contains("瑞幸咖啡"))
        assertFalse(hb.lastOcrSamplePreview.contains("6222021234567890"), "OCR 采样预览必须脱敏长卡号")

        val snapshot = DiagnosticReportSnapshot(
            appVersion = "v0.9.0 (18)",
            deviceInfo = "vivo V2301A / Android 16 (SDK 36)",
            generatedAtMs = ts(2026, 12, 28, 17, 30),
            checks = emptyList(),
            totalAnyNotifReceived = 0,
            lastAnyNotifAtMs = 0L,
            lastTargetNotifAtMs = 0L,
            activeSnapshot = ActiveNotifSnapshot(available = true, totalCount = 0, targetCount = 0),
            crashLogPreview = null,
            accessibilityEnabled = true,
            accessibilityComponentEnabled = true,
            accessibilityHeartbeat = hb
        )
        val report = DiagnosticEngine.buildShareableReportInternal(
            snapshot = snapshot,
            loopback = null,
            recentEvents = listOf(DiagnosticEvent(ts(2026, 12, 28, 17, 29), "A11Y", "onServiceConnected")),
            recentDiagnostics = emptyList()
        )
        assertTrue(report.contains("- 最近窗口 Activity：com.tencent.mm.plugin.webview.ui.tools.MMWebViewUI"), report)
        assertTrue(report.contains("- 离线 OCR 穿透兜底：尝试 2 次 · 命中 1 次 · 最近状态：HIT:BILL_DETAIL_PAGE（16 节点）"), report)
        assertTrue(report.contains("- 最近 OCR 采样预览："), report)
        assertTrue(report.contains("瑞幸咖啡"), report)
        assertFalse(report.contains("6222021234567890"), report)

        DiagnosticEngine.resetAccessibilityHeartbeat()
        val resetHb = DiagnosticEngine.getAccessibilityHeartbeat()
        assertEquals("", resetHb.lastWindowStateClass)
        assertEquals(0, resetHb.ocrFallbackAttempts)
        assertEquals(0, resetHb.ocrFallbackSuccessCount)
        assertEquals("", resetHb.lastOcrFallbackStatus)
        assertEquals(0, resetHb.lastOcrNodeCount)
        assertEquals("", resetHb.lastOcrSamplePreview)
    }

    @Test
    fun `模拟MLKitOCR识别微信MMWebViewUI账单详情页与零钱提现结果页可准确解析并去重入账`() {
        val now = ts(2026, 12, 28, 18, 0)

        // 1) 微信 MMWebViewUI 账单详情页 OCR 节点
        val detailOcrNodes = listOf(
            node("账单详情", 90, left = 420, height = 46, width = 240),
            node("瑞幸咖啡(科技园店)", 240, left = 280, height = 52, width = 520),
            node("-28.50", 320, left = 360, height = 92, width = 360),
            node("当前状态", 470, left = 60, width = 200),
            node("支付成功", 470, left = 720, width = 220),
            node("商品", 540, left = 60, width = 200),
            node("生椰拿铁大杯", 540, left = 640, width = 300),
            node("支付时间", 610, left = 60, width = 200),
            node("2026年12月28日 17:55:12", 610, left = 490, width = 470),
            node("支付方式", 680, left = 60, width = 200),
            node("零钱", 680, left = 760, width = 180),
            node("交易单号", 750, left = 60, width = 200),
            node("4200002499202612281122334455", 750, left = 390, width = 620)
        )
        val detailRes = PaymentPageParser.parse(detailOcrNodes, "WECHAT", now, 1080)
        assertTrue(detailRes is PageAutoResult.PaymentSuccess, "OCR 账单详情页应识别成功: $detailRes")
        val detailSuccess = detailRes as PageAutoResult.PaymentSuccess
        assertEquals("BILL_DETAIL_PAGE", detailSuccess.pageType)
        assertEquals(2850L, detailSuccess.item.amountCents)
        assertEquals(ParsedKind.EXPENSE, detailSuccess.item.kind)
        assertEquals("4200002499202612281122334455", detailSuccess.item.realOrderNo)
        assertEquals("零钱", detailSuccess.item.payMethod)
        assertEquals(ts(2026, 12, 28, 17, 55, 12), detailSuccess.item.occurredAt)

        val sim = TestHarness.SimulatedLedger()
        val detailInput = IngestInput(
            sourceType = SourceType.SCREEN_WECHAT,
            packageName = PKG_WECHAT,
            notifKey = null,
            rawTitle = "账单详情页自动记账",
            rawContent = detailSuccess.item.rawSummary,
            capturedAt = now,
            postTime = detailSuccess.item.occurredAt,
            preParsed = ParsedTx(
                detailSuccess.item.kind,
                detailSuccess.item.amountCents,
                detailSuccess.item.merchant,
                detailSuccess.item.payMethod,
                detailSuccess.item.realOrderNo,
                detailSuccess.item.occurredAt
            ),
            csvOrderNo = detailSuccess.item.realOrderNo
        )
        val firstIngest = sim.ingest(detailInput)
        val dupIngest = sim.ingest(detailInput)
        assertEquals(TestHarness.Action.NEW, firstIngest.action)
        assertTrue(
            dupIngest.action == TestHarness.Action.IGNORE || dupIngest.action == TestHarness.Action.MERGE,
            "重复单号二次入账应被去重/合并，实际=${dupIngest.action}(${dupIngest.reason})"
        )
        assertEquals(1, sim.txs.size)
        assertEquals(TxType.EXPENSE, sim.txs.single().type)
        assertEquals(2850L, sim.txs.single().amountCents)

        // 2) 微信零钱提现结果页 OCR 节点（含货币符号与数字拆分场景）
        val withdrawOcrNodes = listOf(
            node("零钱提现申请已提交", 220, left = 240, height = 56, width = 600),
            node("提现金额", 360, left = 60, width = 220),
            node("¥", 360, left = 720, width = 34),
            node("100.00", 360, left = 760, width = 180),
            node("服务费", 430, left = 60, width = 200),
            node("¥0.10", 430, left = 740, width = 200),
            node("到账银行卡", 500, left = 60, width = 240),
            node("招商银行(3668)", 500, left = 620, width = 340),
            node("预计2小时内到账", 570, left = 60, width = 380),
            node("完成", 900, left = 420, height = 64, width = 240)
        )
        val withdrawRes = PaymentPageParser.parse(withdrawOcrNodes, "WECHAT", now, 1080)
        assertTrue(withdrawRes is PageAutoResult.PaymentSuccess, "OCR 零钱提现结果页应识别成功: $withdrawRes")
        val withdrawSuccess = withdrawRes as PageAutoResult.PaymentSuccess
        assertEquals("WITHDRAWAL_PAGE", withdrawSuccess.pageType)
        assertEquals(10000L, withdrawSuccess.item.amountCents)
        assertEquals("零钱提现", withdrawSuccess.item.merchant)
        assertEquals("招商银行(3668)", withdrawSuccess.item.payMethod)

        val wdInput = IngestInput(
            sourceType = SourceType.SCREEN_WECHAT,
            packageName = PKG_WECHAT,
            notifKey = null,
            rawTitle = withdrawSuccess.item.merchant,
            rawContent = withdrawSuccess.item.rawSummary,
            capturedAt = now,
            postTime = withdrawSuccess.item.occurredAt,
            preParsed = ParsedTx(
                withdrawSuccess.item.kind,
                withdrawSuccess.item.amountCents,
                withdrawSuccess.item.merchant,
                withdrawSuccess.item.payMethod,
                withdrawSuccess.item.realOrderNo ?: withdrawSuccess.item.pseudoOrderNo,
                withdrawSuccess.item.occurredAt
            ),
            csvOrderNo = withdrawSuccess.item.realOrderNo ?: withdrawSuccess.item.pseudoOrderNo
        )
        val wdIngest = sim.ingest(wdInput)
        val wdDup = sim.ingest(wdInput)
        assertEquals(TestHarness.Action.NEW, wdIngest.action)
        assertTrue(
            wdDup.action == TestHarness.Action.IGNORE || wdDup.action == TestHarness.Action.MERGE,
            "重复提现单二次入账应被去重/合并，实际=${wdDup.action}(${wdDup.reason})"
        )
        assertEquals(2, sim.txs.size)
        assertEquals(TxType.EXCLUDED, sim.txs.last().type)
        assertEquals(10000L, sim.txs.last().amountCents)
    }
}
