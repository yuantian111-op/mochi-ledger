package com.mochi.ledger

import com.mochi.ledger.capture.CaptureDiagnosticRecord
import com.mochi.ledger.capture.CaptureDropReason
import com.mochi.ledger.capture.ExtractedMessage
import com.mochi.ledger.capture.ListenerHealthMonitor
import com.mochi.ledger.capture.ListenerHealthState
import com.mochi.ledger.capture.ListenerStatus
import com.mochi.ledger.capture.NotificationContentExtractor
import com.mochi.ledger.capture.RawNotificationPayload
import com.mochi.ledger.capture.RecoveryTrigger
import com.mochi.ledger.capture.RetryState
import com.mochi.ledger.domain.model.PKG_ALIPAY
import com.mochi.ledger.domain.model.PKG_WECHAT
import com.mochi.ledger.parser.AnchoredAmountExtractor
import com.mochi.ledger.parser.NotificationPrefilter
import com.mochi.ledger.parser.ParseResult
import com.mochi.ledger.parser.ParsedKind
import com.mochi.ledger.parser.PaymentNotification
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.time.LocalDateTime
import java.time.ZoneId

class Phase1CaptureAndParserTest {
    private val parser = TestHarness.loadParser()
    private val now = 1_798_000_000_000L
    private val extras = setOf("cmb.pb", "com.unionpay", "com.sankuai.meituan")

    @Test
    fun `合并标题微信支付与服务通知正常放行并解析`() {
        val merged1 = PaymentNotification.build(
            PKG_WECHAT, "[2条]微信支付", "支付成功 ¥28.5 商户：霸王茶姬", "k1", now, now, extras, parser
        )
        assertNotNull(merged1)
        val r1 = parser.parse(PKG_WECHAT, merged1!!.rawTitle, merged1.rawContent, now, now) as ParseResult.Ok
        assertEquals(ParsedKind.EXPENSE, r1.tx.kind)
        assertEquals(2850L, r1.tx.amountCents)
        assertEquals("霸王茶姬", r1.tx.merchant)

        val merged2 = PaymentNotification.build(
            PKG_WECHAT, "[3条] 服务通知(3)", "微信支付凭证 付款成功 ¥50", "k2", now, now, extras, parser
        )
        assertNotNull(merged2)
        val r2 = parser.parse(PKG_WECHAT, merged2!!.rawTitle, merged2.rawContent, now, now) as ParseResult.Ok
        assertEquals(5000L, r2.tx.amountCents)
    }

    @Test
    fun `联系人昵称作为标题的微信红包与转账通知放行并判为收入`() {
        val redPacket = PaymentNotification.build(
            PKG_WECHAT, "张三", "[微信红包] 恭喜发财 ¥8.88", "rp1", now, now, extras, parser
        )
        assertNotNull(redPacket)
        val rpParsed = parser.parse(PKG_WECHAT, redPacket!!.rawTitle, redPacket.rawContent, now, now) as ParseResult.Ok
        assertEquals(ParsedKind.INCOME, rpParsed.tx.kind)
        assertEquals(888L, rpParsed.tx.amountCents)
        assertEquals("张三", rpParsed.tx.merchant)

        val transfer = PaymentNotification.build(
            PKG_WECHAT, "李四", "向你转账 ¥100", "tr1", now, now, extras, parser
        )
        assertNotNull(transfer)
        val trParsed = parser.parse(PKG_WECHAT, transfer!!.rawTitle, transfer.rawContent, now, now) as ParseResult.Ok
        assertEquals(ParsedKind.INCOME, trParsed.tx.kind)
        assertEquals(10000L, trParsed.tx.amountCents)
    }

    @Test
    fun `零钱通与余额宝作为支付方式的真实消费正常记为EXPENSE`() {
        val wx = PaymentNotification.inspectAndBuild(
            PKG_WECHAT, "微信支付", "支付成功 ¥15.00，支付方式：零钱通", "wx-lqt", now, now, extras, parser
        )
        assertNotNull(wx.input)
        val wxRes = parser.parse(PKG_WECHAT, "微信支付", "支付成功 ¥15.00，支付方式：零钱通", now, now) as ParseResult.Ok
        assertEquals(ParsedKind.EXPENSE, wxRes.tx.kind)
        assertEquals(1500L, wxRes.tx.amountCents)
        assertEquals("零钱通", wxRes.tx.payMethod)
        assertFalse(parser.internalKeywords.isInternal("支付成功 ¥15.00，支付方式：零钱通"))

        val ali = PaymentNotification.inspectAndBuild(
            PKG_ALIPAY, "支付宝", "支出 25.00 元，付款方式：余额宝", "ali-yeb", now, now, extras, parser
        )
        assertNotNull(ali.input)
        val aliRes = parser.parse(PKG_ALIPAY, "支付宝", "支出 25.00 元，付款方式：余额宝", now, now) as ParseResult.Ok
        assertEquals(ParsedKind.EXPENSE, aliRes.tx.kind)
        assertEquals(2500L, aliRes.tx.amountCents)
        assertEquals("余额宝", aliRes.tx.payMethod)
        assertFalse(parser.internalKeywords.isInternal("支出 25.00 元，付款方式：余额宝"))
    }

    @Test
    fun `携带立减金优惠券或退款提示尾缀的真实付款不被误杀`() {
        val case1 = "支付成功 ¥19.90 商户：瑞幸咖啡，获赠立减金优惠券，点击领取"
        assertNotNull(PaymentNotification.build(PKG_WECHAT, "微信支付", case1, "c1", now, now, extras, parser))
        val p1 = parser.parse(PKG_WECHAT, "微信支付", case1, now, now) as ParseResult.Ok
        assertEquals(ParsedKind.EXPENSE, p1.tx.kind)
        assertEquals(1990L, p1.tx.amountCents)

        val case2 = "支付成功 ¥30.00 商户：肯德基，如需退款请在订单页操作"
        assertNotNull(PaymentNotification.build(PKG_WECHAT, "微信支付", case2, "c2", now, now, extras, parser))
        val p2 = parser.parse(PKG_WECHAT, "微信支付", case2, now, now) as ParseResult.Ok
        assertEquals(ParsedKind.EXPENSE, p2.tx.kind)
        assertEquals(3000L, p2.tx.amountCents)
    }

    @Test
    fun `锚定金额提取避开余额原价与优惠干扰金额`() {
        assertEquals(10000L, AnchoredAmountExtractor.extract("您尾号8888储蓄卡消费100.00元，余额¥5234.12"))
        assertEquals(2800L, AnchoredAmountExtractor.extract("支付宝付款：优惠¥5.00，实付28.00元"))
        assertEquals(7900L, AnchoredAmountExtractor.extract("微信支付：商品原价¥99.00，实付金额：79.00元"))
        assertEquals(1250L, AnchoredAmountExtractor.extract("实扣¥12.5，立减3.5元"))
        assertEquals(8850L, AnchoredAmountExtractor.extract("消费CNY 88.5元，已享立减5元优惠"))
        assertEquals(5000L, AnchoredAmountExtractor.extract("付款成功 ¥50"))
    }

    @Test
    fun `银行卡短信退款判为REFUND且在某店消费提取商户`() {
        val refund = parser.parse("95555", "招商银行", "您尾号1234信用卡退款100.00元", now, now) as ParseResult.Ok
        assertEquals(ParsedKind.REFUND, refund.tx.kind)
        assertEquals(10000L, refund.tx.amountCents)
        assertEquals("尾号1234", refund.tx.payMethod)

        val spend = parser.parse(
            "cmb.pb", "招商银行", "您尾号1234的信用卡于2026年12月27日在瑞幸咖啡消费15.00元，可用余额¥3000.00", now, now
        ) as ParseResult.Ok
        assertEquals(ParsedKind.EXPENSE, spend.tx.kind)
        assertEquals(1500L, spend.tx.amountCents)
        assertEquals("瑞幸咖啡", spend.tx.merchant)
        assertEquals("尾号1234", spend.tx.payMethod)

        val expectedTs = LocalDateTime.of(2026, 12, 27, 14, 20).atZone(ZoneId.of("Asia/Shanghai")).toInstant().toEpochMilli()
        val slash = parser.parse(
            PKG_WECHAT, "微信支付", "支付成功 ¥12.00\n收款方\n星巴克\n交易时间：2026/12/27 14:20\n商户单号：M20261227ABCD01", now, now
        ) as ParseResult.Ok
        assertEquals("星巴克", slash.tx.merchant)
        assertEquals("M20261227ABCD01", slash.tx.orderNo)
        assertEquals(expectedTs, slash.tx.occurredAt)
    }

    @Test
    fun `附加来源预筛放行带优惠尾缀真实消费并支持CNY与USD`() {
        assertTrue(NotificationPrefilter.looksLikeTransactionNotification("招商银行", "您尾号1234信用卡消费CNY 88.5元，已享立减5元优惠"))
        assertTrue(NotificationPrefilter.looksLikeTransactionNotification("招商银行", "您尾号1234信用卡消费USD 12.50，获积分10"))
        assertTrue(NotificationPrefilter.looksLikeTransactionNotification("云闪付", "信用卡自动还款成功 ¥1000.00"))
        assertFalse(NotificationPrefilter.looksLikeTransactionNotification("招商银行", "掌上生活消费满100元立减20元优惠活动，快来领取"))
        assertFalse(NotificationPrefilter.looksLikeTransactionNotification("招商银行", "验证码 123456，您正在进行支付"))
    }

    @Test
    fun `收款兜底规则不再误判为支出`() {
        val r = parser.parse(PKG_ALIPAY, "支付宝", "你有一笔收钱 20.00元", now, now) as ParseResult.Ok
        assertEquals(ParsedKind.INCOME, r.tx.kind)
        assertEquals(2000L, r.tx.amountCents)
    }

    @Test
    fun `NotificationContentExtractor拆解多条MessagingStyle并优先BIG_TEXT`() {
        val merged = RawNotificationPayload(
            key = "wx-group",
            packageName = PKG_WECHAT,
            postTime = now,
            isGroupSummary = false,
            title = "[2条]微信支付",
            text = "你收到2条消息",
            messages = listOf(
                ExtractedMessage("支付成功 ¥12.00 商户：蜜雪冰城", "微信支付"),
                ExtractedMessage("支付成功 ¥35.00 商户：瑞幸咖啡", "微信支付")
            )
        )
        val out = NotificationContentExtractor.extract(merged)
        assertEquals(2, out.items.size)
        assertEquals("wx-group#msg0", out.items[0].key)
        assertEquals("wx-group#msg1", out.items[1].key)
        assertTrue(out.items[0].body.contains("12.00"))
        assertTrue(out.items[1].body.contains("35.00"))

        val big = RawNotificationPayload(
            key = "ali-1",
            packageName = PKG_ALIPAY,
            postTime = now,
            isGroupSummary = false,
            title = "支付宝",
            text = "支付成功 ¥19.90...",
            bigText = "支付成功 ¥19.90\n商户：瑞幸咖啡\n付款方式：余额宝"
        )
        val bigOut = NotificationContentExtractor.extract(big)
        assertEquals(1, bigOut.items.size)
        assertEquals("支付成功 ¥19.90\n商户：瑞幸咖啡\n付款方式：余额宝", bigOut.items[0].body)

        val summaryNoSibling = RawNotificationPayload(
            key = "sum-1",
            packageName = PKG_WECHAT,
            postTime = now,
            isGroupSummary = true,
            title = "微信支付",
            textLines = listOf("支付成功 ¥10.00", "支付成功 ¥20.00")
        )
        val rescued = NotificationContentExtractor.extract(summaryNoSibling, hasSiblingNonSummary = false)
        assertFalse(rescued.groupSummarySkipped)
        assertEquals(2, rescued.items.size)
        assertEquals("sum-1#line0", rescued.items[0].key)

        val summaryWithSibling = NotificationContentExtractor.extract(summaryNoSibling, hasSiblingNonSummary = true)
        assertTrue(summaryWithSibling.groupSummarySkipped)
        assertTrue(summaryWithSibling.items.isEmpty())

        // HyperOS / MIUI 折叠摘要：textLines 为空但 text/bigText 含真实支付内容且无独立子通知时挽救提取
        val summaryBigTextPay = RawNotificationPayload(
            key = "sum-hyperos-pay",
            packageName = PKG_ALIPAY,
            postTime = now,
            isGroupSummary = true,
            title = "支付宝",
            text = "付款成功 ¥38.50...",
            bigText = "付款成功 ¥38.50\n收款方：霸王茶姬\n付款方式：余额宝"
        )
        val rescuedSingle = NotificationContentExtractor.extract(summaryBigTextPay, hasSiblingNonSummary = false)
        assertFalse(rescuedSingle.groupSummarySkipped)
        assertEquals(1, rescuedSingle.items.size)
        assertEquals("sum-hyperos-pay", rescuedSingle.items[0].key)
        assertTrue(rescuedSingle.items[0].body.contains("38.50"))
        assertTrue(rescuedSingle.items[0].body.contains("霸王茶姬"))

        // 折叠摘要但仅含纯计数占位文案时仍跳过
        for (countText in listOf("3条新消息", "2条未读消息", "收到3条新消息", "你收到2条消息", "[3条]")) {
            val pureCountSummary = RawNotificationPayload(
                key = "sum-count",
                packageName = PKG_WECHAT,
                postTime = now,
                isGroupSummary = true,
                title = "微信支付",
                text = countText
            )
            val countOut = NotificationContentExtractor.extract(pureCountSummary, hasSiblingNonSummary = false)
            assertTrue(countOut.groupSummarySkipped, "应跳过纯计数摘要: $countText")
            assertTrue(countOut.items.isEmpty())
        }

        // 折叠摘要若存在独立子通知，即便 bigText 含支付内容也跳过避免重复
        val siblingSkip = NotificationContentExtractor.extract(summaryBigTextPay, hasSiblingNonSummary = true)
        assertTrue(siblingSkip.groupSummarySkipped)
        assertTrue(siblingSkip.items.isEmpty())
    }

    @Test
    fun `ListenerHealthState与RecoveryTrigger与诊断环形缓冲契约正确`() {
        val disabled = ListenerHealthState(permissionGranted = true, componentEnabled = false, connected = true, retryState = RetryState.IDLE)
        assertEquals(ListenerStatus.OFF, disabled.status)
        assertFalse(disabled.isLive)

        val live = ListenerHealthState(permissionGranted = true, componentEnabled = true, connected = true, retryState = RetryState.IDLE)
        assertEquals(ListenerStatus.LIVE, live.status)
        assertTrue(live.isLive)

        assertFalse(ListenerHealthMonitor.shouldPreemptRetries(RecoveryTrigger.SYSTEM_EVENT, retriesActive = true))
        assertTrue(ListenerHealthMonitor.shouldPreemptRetries(RecoveryTrigger.SYSTEM_EVENT, retriesActive = false))
        assertFalse(ListenerHealthMonitor.shouldPreemptRetries(RecoveryTrigger.APP_RESUME, retriesActive = true))
        assertTrue(ListenerHealthMonitor.shouldPreemptRetries(RecoveryTrigger.APP_RESUME, retriesActive = false))
        assertTrue(ListenerHealthMonitor.shouldPreemptRetries(RecoveryTrigger.USER_MANUAL, retriesActive = true))
        assertTrue(ListenerHealthMonitor.shouldPreemptRetries(RecoveryTrigger.USER_FORCE_RESET, retriesActive = true))

        assertTrue(ListenerHealthMonitor.shouldPostDisconnectWarning(lastConnectedAt = 1000L, lastWarningAt = 0L, nowMs = 5000L, stillDisconnected = true))
        assertFalse(ListenerHealthMonitor.shouldPostDisconnectWarning(lastConnectedAt = 0L, lastWarningAt = 0L, nowMs = 5000L, stillDisconnected = true))
        assertFalse(ListenerHealthMonitor.shouldPostDisconnectWarning(lastConnectedAt = 1000L, lastWarningAt = 5000L, nowMs = 10_000L, stillDisconnected = true))
        assertTrue(ListenerHealthMonitor.shouldPostDisconnectWarning(lastConnectedAt = 1000L, lastWarningAt = 5000L, nowMs = 5000L + ListenerHealthMonitor.WARNING_THROTTLE_MS, stillDisconnected = true))

        assertTrue(
            ListenerHealthMonitor.matchesEnabledListenerList(
                " com.other/.Svc : com.mochi.ledger/com.mochi.ledger.capture.TxNotificationListenerService ",
                "com.mochi.ledger/com.mochi.ledger.capture.TxNotificationListenerService",
                "com.mochi.ledger/.capture.TxNotificationListenerService"
            )
        )

        var normalBuf = emptyList<CaptureDiagnosticRecord>()
        repeat(25) { i ->
            normalBuf = ListenerHealthMonitor.appendDiagnostic(
                normalBuf,
                CaptureDiagnosticRecord(now + i, PKG_WECHAT, "微信支付", "卡号6222021234567890消费19.90元", CaptureDropReason.NO_RULE_MATCH, "test"),
                debugMode = false
            )
        }
        assertEquals(ListenerHealthMonitor.DEFAULT_DIAGNOSTICS_LIMIT, normalBuf.size)
        assertTrue(normalBuf.last().bodyPreview.contains("19.90"))
        assertFalse(normalBuf.last().bodyPreview.contains("6222021234567890"))

        var debugBuf = emptyList<CaptureDiagnosticRecord>()
        repeat(60) { i ->
            debugBuf = ListenerHealthMonitor.appendDiagnostic(
                debugBuf,
                CaptureDiagnosticRecord(now + i, PKG_WECHAT, "微信支付", "支付成功 ¥$i.00", CaptureDropReason.PARSED_NEW, "ok"),
                debugMode = true
            )
        }
        assertEquals(ListenerHealthMonitor.DEBUG_DIAGNOSTICS_LIMIT, debugBuf.size)
    }
}
