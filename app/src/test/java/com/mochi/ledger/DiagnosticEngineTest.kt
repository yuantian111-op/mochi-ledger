package com.mochi.ledger

import com.mochi.ledger.capture.ActiveNotifProbeItem
import com.mochi.ledger.capture.ActiveNotifSnapshot
import com.mochi.ledger.capture.CaptureDiagnosticRecord
import com.mochi.ledger.capture.CaptureDropReason
import com.mochi.ledger.capture.DiagnosticCheckItem
import com.mochi.ledger.capture.DiagnosticEngine
import com.mochi.ledger.capture.DiagnosticEvent
import com.mochi.ledger.capture.DiagnosticReportSnapshot
import com.mochi.ledger.capture.DiagnosticSeverity
import com.mochi.ledger.capture.LoopbackTestResult
import com.mochi.ledger.capture.NotificationContentExtractor
import com.mochi.ledger.capture.RawNotificationPayload
import com.mochi.ledger.domain.model.PKG_WECHAT
import com.mochi.ledger.domain.model.SourceType
import com.mochi.ledger.parser.NotificationSourceCatalog
import com.mochi.ledger.parser.PaymentNotification
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File

class DiagnosticEngineTest {
    private val parser = TestHarness.loadParser()
    private val now = 1_798_000_000_000L

    @TempDir
    lateinit var tempDir: File

    @Test
    fun `事件落盘加载与120条上限截断且安全转义分隔符`() {
        val logFile = File(tempDir, DiagnosticEngine.EVENTS_FILE_NAME)
        var events = emptyList<DiagnosticEvent>()
        repeat(150) { i ->
            val ev = DiagnosticEvent(
                timestampMs = now + i * 1000L,
                tag = if (i == 149) "TAG|A\nB" else "NLS",
                message = if (i == 149) "line1|val\nline2" else "event-$i",
                level = if (i % 3 == 0) DiagnosticSeverity.WARN else DiagnosticSeverity.PASS
            )
            events = DiagnosticEngine.appendEventWithCap(events, ev)
        }
        assertEquals(DiagnosticEngine.MAX_EVENTS, events.size)
        assertEquals("event-30", events.first().message)

        DiagnosticEngine.persistEventsToFile(logFile, events)
        assertTrue(logFile.exists())

        val reloaded = DiagnosticEngine.loadEventsFromFile(logFile)
        assertEquals(DiagnosticEngine.MAX_EVENTS, reloaded.size)
        assertEquals("event-30", reloaded.first().message)
        assertEquals("TAG/A B", reloaded.last().tag)
        assertEquals("line1/val line2", reloaded.last().message)
        assertEquals(DiagnosticSeverity.PASS, reloaded.last().level)
    }

    @Test
    fun `脱敏分享报告包含完整诊断结构且隐藏长卡号与验证码`() {
        val snapshot = DiagnosticReportSnapshot(
            appVersion = "v0.8.2 (11)",
            deviceInfo = "Xiaomi 14 / Android 15 (SDK 35) / OS2.0",
            generatedAtMs = now,
            checks = listOf(
                DiagnosticCheckItem("perm_listener", "通知使用权", "已授权", DiagnosticSeverity.PASS, "已允许读取"),
                DiagnosticCheckItem("system_bound", "系统服务绑定态", "已绑定待连接", DiagnosticSeverity.WARN, "卡在 onBind", "执行环回自检")
            ),
            totalAnyNotifReceived = 5,
            lastAnyNotifAtMs = now - 1000L,
            lastTargetNotifAtMs = now - 5000L,
            activeSnapshot = ActiveNotifSnapshot(
                available = true,
                totalCount = 3,
                targetCount = 1,
                items = listOf(
                    ActiveNotifProbeItem(
                        packageName = PKG_WECHAT,
                        isGroupSummary = false,
                        flagsHex = "0x10",
                        titlePreview = "微信支付",
                        bodyPreview = "卡号6222021234567890付款19.90元",
                        extrasKeys = "android.text,android.title",
                        inspectionSummary = "命中：rule=wechat_pay_success"
                    )
                )
            ),
            crashLogPreview = "RuntimeException: 验证码 987654 异常"
        )
        val loopback = LoopbackTestResult(true, 42L, "RECEIVED", "通道正常！系统在 42ms 内将通知实时派发到了 Mochi 记录采样服务。")
        val lifeEvents = listOf(
            DiagnosticEvent(now - 3000L, "APP", "MochiApp.onCreate v0.8.2(11)"),
            DiagnosticEvent(now - 2000L, "NLS", "onBind")
        )
        val diags = listOf(
            CaptureDiagnosticRecord(
                timestampMs = now - 1000L,
                packageName = PKG_WECHAT,
                titlePreview = "微信支付",
                bodyPreview = "银行卡6222021234567890消费28.50元",
                reason = CaptureDropReason.EMPTY_CONTENT,
                detail = "通知无正文内容"
            )
        )

        val report = DiagnosticEngine.buildShareableReportInternal(snapshot, loopback, lifeEvents, diags)
        assertTrue(report.contains("v0.8.2 (11)"))
        assertTrue(report.contains("Xiaomi 14"))
        assertTrue(report.contains("[PASS] 通知使用权"))
        assertTrue(report.contains("[WARN] 系统服务绑定态"))
        assertTrue(report.contains("42ms"))
        assertTrue(report.contains("19.90"))
        assertTrue(report.contains("28.50"))
        assertTrue(report.contains("EMPTY_CONTENT"))
        assertTrue(report.contains("MochiApp.onCreate"))
        assertFalse(report.contains("6222021234567890"))
        assertFalse(report.contains("987654"))
    }

    @Test
    fun `NotificationContentExtractor支持titleBig与tickerText兜底及去重`() {
        val fallbackTicker = RawNotificationPayload(
            key = "k-ticker",
            packageName = PKG_WECHAT,
            postTime = now,
            isGroupSummary = false,
            title = null,
            titleBig = "微信支付",
            text = null,
            bigText = null,
            tickerText = "支付成功 ¥16.80 商户：瑞幸咖啡"
        )
        val out1 = NotificationContentExtractor.extract(fallbackTicker)
        assertEquals(1, out1.items.size)
        assertEquals("微信支付", out1.items[0].title)
        assertEquals("支付成功 ¥16.80 商户：瑞幸咖啡", out1.items[0].body)

        // 当正文已有有效信息时，不重复拼接 tickerText
        val hasBody = RawNotificationPayload(
            key = "k-normal",
            packageName = PKG_WECHAT,
            postTime = now,
            isGroupSummary = false,
            title = "微信支付",
            text = "支付成功 ¥16.80",
            tickerText = "微信支付：支付成功 ¥16.80"
        )
        val out2 = NotificationContentExtractor.extract(hasBody)
        assertEquals(1, out2.items.size)
        assertEquals("支付成功 ¥16.80", out2.items[0].body)

        // 折叠摘要仅含纯计数文案但 tickerText 含真实动账时可挽救提取
        val summaryTicker = RawNotificationPayload(
            key = "k-sum-ticker",
            packageName = PKG_WECHAT,
            postTime = now,
            isGroupSummary = true,
            title = "微信支付",
            text = "2条新消息",
            tickerText = "支付成功 ¥25.00"
        )
        val out3 = NotificationContentExtractor.extract(summaryTicker, hasSiblingNonSummary = false)
        assertFalse(out3.groupSummarySkipped)
        assertEquals(1, out3.items.size)
        assertEquals("支付成功 ¥25.00", out3.items[0].body)
    }

    @Test
    fun `短信App白名单已包含常见系统短信包名且可识别银行动账短信`() {
        val json = File("src/main/assets/notification_packages.json").readText(Charsets.UTF_8)
        val catalog = NotificationSourceCatalog.fromJson(json).associate { it.pkg to it.label }
        val requiredSms = mapOf(
            "com.android.mms" to "系统短信",
            "com.google.android.apps.messaging" to "信息",
            "com.huawei.mms" to "华为信息",
            "com.hihonor.mms" to "荣耀信息",
            "com.samsung.android.messaging" to "三星信息"
        )
        requiredSms.forEach { (pkg, label) ->
            assertEquals(label, catalog[pkg], "缺少短信包名: $pkg")
        }

        val smsInput = PaymentNotification.build(
            pkg = "com.android.mms",
            title = "95555",
            body = "您尾号1234的储蓄卡在瑞幸咖啡消费19.90元，余额500.00元",
            key = "sms-1",
            posted = now,
            now = now,
            extras = catalog.keys,
            parser = parser
        )
        assertNotNull(smsInput)
        assertEquals(SourceType.BANK_SMS, smsInput!!.sourceType)
    }

    @Test
    fun `环回自检token匹配精确校验`() {
        assertTrue(DiagnosticEngine.matchesSelfTestToken("Mochi 通道自检\nMOCHI_SELF_TEST:abc123def456", "abc123def456"))
        assertFalse(DiagnosticEngine.matchesSelfTestToken("Mochi 通道自检\nMOCHI_SELF_TEST:wrongtoken", "abc123def456"))
        assertFalse(DiagnosticEngine.matchesSelfTestToken("普通通知 abc123def456", "abc123def456"))
        assertFalse(DiagnosticEngine.matchesSelfTestToken("MOCHI_SELF_TEST:abc123", ""))
    }

    @Test
    fun `微信标题前缀与收钱动作放行且噪音继续拦截`() {
        val wxNewMsg = PaymentNotification.build(
            pkg = PKG_WECHAT,
            title = "微信新消息",
            body = "支付成功 ¥12.00 商户：蜜雪冰城",
            key = "wx-new-msg",
            posted = now,
            now = now,
            extras = emptySet(),
            parser = parser
        )
        assertNotNull(wxNewMsg)

        val wxChatNoise = PaymentNotification.build(
            pkg = PKG_WECHAT,
            title = "微信新消息",
            body = "你好，晚上一起吃饭吗",
            key = "wx-chat",
            posted = now,
            now = now,
            extras = emptySet(),
            parser = parser
        )
        assertNull(wxChatNoise)

        val receivedMoney = PaymentNotification.build(
            pkg = PKG_WECHAT,
            title = "张三",
            body = "已收钱 ¥50.00",
            key = "wx-got-money",
            posted = now,
            now = now,
            extras = emptySet(),
            parser = parser
        )
        assertNotNull(receivedMoney)
    }
}
