package com.mochi.ledger

import com.mochi.ledger.capture.AccessibilityHeartbeatSnapshot
import com.mochi.ledger.capture.ActiveNotifSnapshot
import com.mochi.ledger.capture.BillAccessibilityService
import com.mochi.ledger.capture.DiagnosticEngine
import com.mochi.ledger.capture.DiagnosticEvent
import com.mochi.ledger.capture.DiagnosticReportSnapshot
import com.mochi.ledger.domain.model.PKG_ALIPAY
import com.mochi.ledger.domain.model.PKG_WECHAT
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class WechatV088ThrottleAndHeartbeatTest {

    @AfterEach
    fun tearDown() {
        DiagnosticEngine.resetAccessibilityHeartbeat()
        DiagnosticEngine.clearAccessibilityLogs()
    }

    @Test
    fun `computeThrottleDelayMs在100ms高频事件流下绝不饿死并按节流间隔放行`() {
        // 首次触发立即走 leadingDelayMs
        assertEquals(
            150L,
            BillAccessibilityService.computeThrottleDelayMs(
                lastRunAtMs = 0L,
                nowMs = 1_000L,
                isAlreadyScheduled = false
            )
        )

        // 模拟 0ms..3000ms 每 100ms 持续涌入微信事件
        var scheduledAtMs: Long? = null
        var lastRunAtMs = 0L
        val executedAt = mutableListOf<Long>()

        for (t in 0L..3_000L step 100L) {
            // 若到达计划执行时刻，先执行采检
            if (scheduledAtMs != null && t >= scheduledAtMs) {
                executedAt.add(scheduledAtMs)
                lastRunAtMs = scheduledAtMs
                scheduledAtMs = null
            }
            val delay = BillAccessibilityService.computeThrottleDelayMs(
                lastRunAtMs = lastRunAtMs,
                nowMs = t,
                isAlreadyScheduled = scheduledAtMs != null,
                minIntervalMs = 450L,
                leadingDelayMs = 150L
            )
            if (scheduledAtMs != null) {
                assertNull(delay, "t=${t}ms 已有排队任务时必须返回 null，禁止取消或重排")
            } else {
                assertNotNull(delay, "t=${t}ms 无排队任务时必须安排下一次采检")
                scheduledAtMs = t + delay!!
            }
        }
        // 验证高频 3 秒内持续执行了至少 5 次采检（彻底消除饿死）
        assertTrue(executedAt.size >= 5, "3 秒高频事件下应至少执行 5 次采检，实际=${executedAt.size} times=$executedAt")
        assertEquals(150L, executedAt.first(), "首拍应在 150ms 迅速执行")
        // 相邻两次执行间隔应 >= 450ms（符合最小节流间隔）
        for (i in 1 until executedAt.size) {
            assertTrue(
                executedAt[i] - executedAt[i - 1] >= 450L,
                "相邻采检间隔应 >= 450ms：${executedAt[i - 1]} -> ${executedAt[i]}"
            )
        }

        // 超过 minIntervalMs 后直接返回 leadingDelayMs
        assertEquals(
            150L,
            BillAccessibilityService.computeThrottleDelayMs(
                lastRunAtMs = 1_000L,
                nowMs = 1_450L,
                isAlreadyScheduled = false
            )
        )
        // 未满间隔时返回剩余时间且不低于 leadingDelayMs
        assertEquals(
            350L,
            BillAccessibilityService.computeThrottleDelayMs(
                lastRunAtMs = 1_000L,
                nowMs = 1_100L,
                isAlreadyScheduled = false
            )
        )
        assertEquals(
            150L,
            BillAccessibilityService.computeThrottleDelayMs(
                lastRunAtMs = 1_000L,
                nowMs = 1_400L,
                isAlreadyScheduled = false
            )
        )
    }

    @Test
    fun `DiagnosticEngine在非零微信采样后收到零节点仍保留峰值与事件直出文本`() {
        DiagnosticEngine.resetAccessibilityHeartbeat()
        DiagnosticEngine.updateAccessibilityConnection(true, atMs = 1_700_000_000_000L)

        // 先通过 event.text 直出通道记录包含敏感卡号的文本
        DiagnosticEngine.recordAccessibilityEventText(
            packageName = PKG_WECHAT,
            textPreview = "支付成功 瑞幸咖啡 ¥19.90 招商银行6222021234567890"
        )
        // 支付宝文本不应覆盖微信直出文本
        DiagnosticEngine.recordAccessibilityEventText(
            packageName = PKG_ALIPAY,
            textPreview = "支付宝账单"
        )

        // 第 1 次采检：微信非零节点 36
        DiagnosticEngine.recordAccessibilityHeartbeat(
            packageName = PKG_WECHAT,
            className = "com.tencent.mm.plugin.wallet_core.ui.WalletOrderInfoUI",
            windowCount = 2,
            nodeCount = 36,
            samplePreview = "支付成功 瑞幸咖啡 ¥19.90 卡号6222021234567890 零钱",
            eventTextPreview = ""
        )

        val midHb = DiagnosticEngine.getAccessibilityHeartbeat()
        assertEquals(1, midHb.autoCheckRunCount)
        assertEquals(36, midHb.peakWechatNodeCount)
        assertTrue(midHb.lastNonZeroWechatAtMs > 0L)
        assertTrue(midHb.lastNonZeroWechatPreview.contains("瑞幸咖啡"))
        assertFalse(midHb.lastNonZeroWechatPreview.contains("6222021234567890"))
        assertTrue(midHb.lastWechatEventTextPreview.contains("支付成功"))
        assertFalse(midHb.lastWechatEventTextPreview.contains("6222021234567890"))

        val preservedNonZeroAtMs = midHb.lastNonZeroWechatAtMs
        val preservedNonZeroPreview = midHb.lastNonZeroWechatPreview
        val preservedEventText = midHb.lastWechatEventTextPreview

        // 第 2 次采检：切到空白/系统过渡帧，nodeCount = 0 且空预览/空事件文本
        DiagnosticEngine.recordAccessibilityHeartbeat(
            packageName = PKG_WECHAT,
            className = "android.widget.FrameLayout",
            windowCount = 0,
            nodeCount = 0,
            samplePreview = "",
            eventTextPreview = ""
        )

        // 第 3 次采检：支付宝事件也应递增 autoCheckRunCount，不破坏微信峰值
        DiagnosticEngine.recordAccessibilityHeartbeat(
            packageName = PKG_ALIPAY,
            className = "com.alipay.mobile.quinox.LauncherActivity",
            windowCount = 1,
            nodeCount = 5,
            samplePreview = "支付宝"
        )

        val finalHb = DiagnosticEngine.getAccessibilityHeartbeat()
        assertEquals(3, finalHb.autoCheckRunCount)
        assertEquals(0, finalHb.lastWechatNodeCount)
        assertEquals(36, finalHb.peakWechatNodeCount, "nodeCount=0 不得清空 peakWechatNodeCount")
        assertEquals(preservedNonZeroAtMs, finalHb.lastNonZeroWechatAtMs, "nodeCount=0 不得清空 lastNonZeroWechatAtMs")
        assertEquals(preservedNonZeroPreview, finalHb.lastNonZeroWechatPreview, "nodeCount=0 不得清空 lastNonZeroWechatPreview")
        assertEquals(preservedEventText, finalHb.lastWechatEventTextPreview, "空事件文本不得清空 lastWechatEventTextPreview")

        // 验证更低的非零采样 (12 < 36) 不会拉低峰值
        DiagnosticEngine.recordAccessibilityHeartbeat(
            packageName = PKG_WECHAT,
            className = "com.tencent.mm.ui.LauncherUI",
            windowCount = 1,
            nodeCount = 12,
            samplePreview = "微信首页"
        )
        assertEquals(36, DiagnosticEngine.getAccessibilityHeartbeat().peakWechatNodeCount)
        assertEquals(4, DiagnosticEngine.getAccessibilityHeartbeat().autoCheckRunCount)

        // 验证分享报告包含所有新增字段
        val snapshot = DiagnosticReportSnapshot(
            appVersion = "v0.8.8 (17)",
            deviceInfo = "vivo V2301A / Android 16 (SDK 36)",
            generatedAtMs = 1_700_000_010_000L,
            checks = emptyList(),
            totalAnyNotifReceived = 0,
            lastAnyNotifAtMs = 0L,
            lastTargetNotifAtMs = 0L,
            activeSnapshot = ActiveNotifSnapshot(available = true, totalCount = 0, targetCount = 0),
            crashLogPreview = null,
            accessibilityEnabled = true,
            accessibilityComponentEnabled = true,
            accessibilityHeartbeat = finalHb
        )
        val report = DiagnosticEngine.buildShareableReportInternal(
            snapshot = snapshot,
            loopback = null,
            recentEvents = listOf(DiagnosticEvent(1_700_000_000_000L, "A11Y", "onServiceConnected")),
            recentDiagnostics = emptyList()
        )
        assertTrue(report.contains("- 采检执行：3 次 · 微信峰值节点：36 个"), "报告应包含采检执行与微信峰值节点：\n$report")
        assertTrue(report.contains("- 最近非零微信采样（"), "报告应包含最近非零微信采样：\n$report")
        assertTrue(report.contains("瑞幸咖啡"), "报告应包含非零微信采样内容：\n$report")
        assertTrue(report.contains("- 最近微信事件直出文本："), "报告应包含最近微信事件直出文本：\n$report")
        assertFalse(report.contains("6222021234567890"), "报告必须脱敏长卡号")

        // 验证默认构造契约
        val defaultHb = AccessibilityHeartbeatSnapshot()
        assertEquals(0, defaultHb.autoCheckRunCount)
        assertEquals(0, defaultHb.peakWechatNodeCount)
        assertEquals(0L, defaultHb.lastNonZeroWechatAtMs)
        assertEquals("", defaultHb.lastNonZeroWechatPreview)
        assertEquals("", defaultHb.lastWechatEventTextPreview)
    }
}
