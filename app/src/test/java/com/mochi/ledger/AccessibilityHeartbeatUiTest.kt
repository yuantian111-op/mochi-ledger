package com.mochi.ledger

import com.mochi.ledger.capture.AccessibilityHeartbeatSnapshot
import com.mochi.ledger.ui.screens.DiagnosticUiFormatter
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

class AccessibilityHeartbeatUiTest {

    @Test
    fun `formatAccessibilityHeartbeatSummary handles disconnected state`() {
        val disconnectedDefault = AccessibilityHeartbeatSnapshot()
        assertEquals(
            "无障碍服务未建立实时连接（若系统开关已开，请关闭重开一次 Mochi 无障碍）",
            DiagnosticUiFormatter.formatAccessibilityHeartbeatSummary(disconnectedDefault)
        )

        val disconnectedWithStaleCounts = AccessibilityHeartbeatSnapshot(
            serviceConnected = false,
            totalEventCount = 5,
            wechatEventCount = 3,
            alipayEventCount = 2
        )
        assertEquals(
            "无障碍服务未建立实时连接（若系统开关已开，请关闭重开一次 Mochi 无障碍）",
            DiagnosticUiFormatter.formatAccessibilityHeartbeatSummary(disconnectedWithStaleCounts)
        )
    }

    @Test
    fun `formatAccessibilityHeartbeatSummary handles connected with zero events`() {
        val connectedZeroEvents = AccessibilityHeartbeatSnapshot(
            serviceConnected = true,
            lastConnectedAtMs = 1_735_372_800_000L,
            totalEventCount = 0
        )
        assertEquals(
            "服务已真实连接，暂未收到微信/支付宝界面事件",
            DiagnosticUiFormatter.formatAccessibilityHeartbeatSummary(connectedZeroEvents)
        )
    }

    @Test
    fun `formatAccessibilityHeartbeatSummary formats connected event and wechat node counts`() {
        val activeHeartbeat = AccessibilityHeartbeatSnapshot(
            serviceConnected = true,
            lastConnectedAtMs = 1_735_372_800_000L,
            totalEventCount = 18,
            wechatEventCount = 12,
            alipayEventCount = 6,
            lastWechatEventAtMs = 1_735_372_860_000L,
            lastWechatWindowCount = 2,
            lastWechatNodeCount = 47,
            lastWechatActivityOrClass = "com.tencent.mm.plugin.luckymoney.ui.LuckyMoneyDetailUI",
            lastWechatSamplePreview = "支付成功 ¥18.50 瑞幸咖啡",
            autoCheckRunCount = 7,
            peakWechatNodeCount = 128,
            lastNonZeroWechatAtMs = 1_735_372_855_000L,
            lastNonZeroWechatPreview = "支付成功 ¥18.50 瑞幸咖啡",
            lastWechatEventTextPreview = "微信支付 付款成功 ¥18.50"
        )
        assertEquals(
            "已真实连接 · 收到事件 18 次（微信 12 / 支付宝 6）· 采检 7 次 · 微信最近 2 窗/47 节点（峰值 128）",
            DiagnosticUiFormatter.formatAccessibilityHeartbeatSummary(activeHeartbeat)
        )
    }

    @Test
    fun `formatAccessibilityHeartbeatSummary handles zero autoCheckRunCount and peakWechatNodeCount`() {
        val minimalActiveHeartbeat = AccessibilityHeartbeatSnapshot(
            serviceConnected = true,
            lastConnectedAtMs = 1_735_372_800_000L,
            totalEventCount = 3,
            wechatEventCount = 2,
            alipayEventCount = 1,
            lastWechatWindowCount = 0,
            lastWechatNodeCount = 0,
            autoCheckRunCount = 0,
            peakWechatNodeCount = 0
        )
        assertEquals(
            "已真实连接 · 收到事件 3 次（微信 2 / 支付宝 1）· 采检 0 次 · 微信最近 0 窗/0 节点（峰值 0）",
            DiagnosticUiFormatter.formatAccessibilityHeartbeatSummary(minimalActiveHeartbeat)
        )
    }

    @Test
    fun `formatOcrFallbackSummary handles untriggered and triggered states`() {
        val untriggered = AccessibilityHeartbeatSnapshot()
        assertEquals(
            "离线 OCR 穿透：尚未触发（仅在微信/支付宝无障碍节点为空时自动启用）",
            DiagnosticUiFormatter.formatOcrFallbackSummary(untriggered)
        )

        val negativeAttempts = AccessibilityHeartbeatSnapshot(ocrFallbackAttempts = -1)
        assertEquals(
            "离线 OCR 穿透：尚未触发（仅在微信/支付宝无障碍节点为空时自动启用）",
            DiagnosticUiFormatter.formatOcrFallbackSummary(negativeAttempts)
        )

        val triggeredWithStatus = AccessibilityHeartbeatSnapshot(
            lastWindowStateClass = "com.tencent.mm.plugin.webview.ui.tools.MMWebViewUI",
            ocrFallbackAttempts = 4,
            ocrFallbackSuccessCount = 3,
            lastOcrFallbackStatus = "命中支付成功页",
            lastOcrNodeCount = 19,
            lastOcrSamplePreview = "支付成功 ¥28.50 瑞幸咖啡"
        )
        assertEquals(
            "离线 OCR 穿透：尝试 4 次 · 命中 3 次 · 最近：命中支付成功页（19 节点）",
            DiagnosticUiFormatter.formatOcrFallbackSummary(triggeredWithStatus)
        )

        val triggeredBlankStatus = AccessibilityHeartbeatSnapshot(
            ocrFallbackAttempts = 1,
            ocrFallbackSuccessCount = 0,
            lastOcrFallbackStatus = "   ",
            lastOcrNodeCount = 0
        )
        assertEquals(
            "离线 OCR 穿透：尝试 1 次 · 命中 0 次 · 最近：未知（0 节点）",
            DiagnosticUiFormatter.formatOcrFallbackSummary(triggeredBlankStatus)
        )
    }
}
