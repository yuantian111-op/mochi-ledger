package com.mochi.ledger

import com.mochi.ledger.capture.AccessibilityCapturePolicy
import com.mochi.ledger.domain.classify.ClassifyEngine
import com.mochi.ledger.domain.model.PKG_WECHAT
import com.mochi.ledger.domain.model.TxType
import com.mochi.ledger.parser.AnchoredAmountExtractor
import com.mochi.ledger.parser.PageAutoResult
import com.mochi.ledger.parser.ParseResult
import com.mochi.ledger.parser.PaymentNotification
import com.mochi.ledger.parser.PaymentPageParser
import com.mochi.ledger.parser.ScreenTextNode
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.time.LocalDate
import java.time.ZoneId

class AccuracyAndPurityV098Test {
    private val parser = TestHarness.loadParser()
    private val zone = ZoneId.of("Asia/Shanghai")
    private val extras = setOf("cmb.pb")

    private fun ts(y: Int, m: Int, d: Int, h: Int, mi: Int, s: Int = 0): Long =
        LocalDate.of(y, m, d).atTime(h, mi, s).atZone(zone).toInstant().toEpochMilli()

    private fun node(t: String, top: Int, left: Int = 60, height: Int = 44, width: Int = 360) =
        ScreenTextNode(t, left, top, left + width, top + height)

    @Test
    fun `微信群聊与好友私聊假支付全部拦截_真实凭证与单聊转账放行`() {
        val now = ts(2026, 12, 29, 18, 0)

        // 1) 群聊（不含「群」字）群友发送红包/收款/消费文案
        val groupCases = listOf(
            "闲聊群" to "群友甲: [微信红包] 5.00元",
            "闲聊群" to "群友甲: 已收款 3.70元",
            "闲聊群" to "[3条] 群友甲: 消费 9.10元",
            "[3条]闲聊群(5)" to "群友甲: [微信红包] 5.00元",
            "微信支付" to "群友甲: 支付成功 ¥12.00",
            "收款通知" to "[2条] 李四: 已收款 20.00元"
        )
        for ((title, body) in groupCases) {
            val res = PaymentNotification.inspectAndBuild(PKG_WECHAT, title, body, "g-$title-$body", now, now, extras, parser)
            assertNull(res.input, "群聊消息应被拦截: title=$title body=$body detail=${res.detail}")
        }

        // 2) 普通好友私聊口语提到支付成功（无结构化账单字段）
        val dmFake = PaymentNotification.inspectAndBuild(
            PKG_WECHAT, "张三", "我刚刚支付成功 6.00元", "dm-1", now, now, extras, parser
        )
        assertNull(dmFake.input, "好友私聊口语支付消息应被拦截: ${dmFake.detail}")

        // 3) 真实微信支付凭证放行
        val realVoucher = PaymentNotification.inspectAndBuild(
            PKG_WECHAT,
            "微信支付",
            "微信支付凭证\n付款金额：¥28.50\n收款方：瑞幸咖啡\n支付方式：零钱",
            "wx-real-1",
            now,
            now,
            extras,
            parser
        )
        assertNotNull(realVoucher.input, "真实微信支付凭证应放行: ${realVoucher.detail}")

        // 4) 真实商户标题通知（含结构化账单字段）放行
        val realMerchant = PaymentNotification.inspectAndBuild(
            PKG_WECHAT,
            "霸王茶姬",
            "支付成功 ¥19.90\n收款方：霸王茶姬\n支付方式：零钱",
            "wx-real-2",
            now,
            now,
            extras,
            parser
        )
        assertNotNull(realMerchant.input, "真实商户结构化通知应放行: ${realMerchant.detail}")

        // 5) 真实单聊红包与转账放行
        val realRedPacket = PaymentNotification.inspectAndBuild(
            PKG_WECHAT, "张三", "[微信红包] 恭喜发财 ¥8.88", "wx-rp-1", now, now, extras, parser
        )
        assertNotNull(realRedPacket.input, "真实单聊红包应放行: ${realRedPacket.detail}")

        val realTransfer = PaymentNotification.inspectAndBuild(
            PKG_WECHAT, "李四", "向你转账 ¥50.00", "wx-tr-1", now, now, extras, parser
        )
        assertNotNull(realTransfer.input, "真实单聊转账应放行: ${realTransfer.detail}")
    }

    @Test
    fun `通知日期屏蔽非交易日期与48小时围栏并保留单号数字边界`() {
        val refMs = ts(2026, 12, 29, 18, 0, 0)

        // 1) 券有效期日期（且超出48小时）应回退为系统投递时间 refMs
        val couponRes = parser.parse(
            PKG_WECHAT,
            "微信支付",
            "支付成功 ¥18.00 商户：蜜雪冰城，券有效期至12-22 23:59",
            refMs,
            refMs
        ) as ParseResult.Ok
        assertEquals(refMs, couponRes.tx.occurredAt)

        // 2) 活动截止日期在48小时内也必须跳过，回退 refMs
        val actRes = parser.parse(
            PKG_WECHAT,
            "微信支付",
            "支付成功 ¥25.00 商户：肯德基，活动截止12-29 23:59",
            refMs,
            refMs
        ) as ParseResult.Ok
        assertEquals(refMs, actRes.tx.occurredAt)

        // 3) 未带标签的超过48小时历史日期回退 refMs
        val oldRes = parser.parse(
            PKG_WECHAT,
            "微信支付",
            "支付成功 ¥30.00 商户：星巴克 2026-12-20 10:00:00",
            refMs,
            refMs
        ) as ParseResult.Ok
        assertEquals(refMs, oldRes.tx.occurredAt)

        // 4) 单号内紧贴数字不得被 (?<!\d) 截出假月日
        val orderNoDigitRes = parser.parse(
            PKG_WECHAT,
            "微信支付",
            "支付成功 ¥12.00 商户：便利蜂 单号42000012-28 14:30",
            refMs,
            refMs
        ) as ParseResult.Ok
        assertEquals(refMs, orderNoDigitRes.tx.occurredAt)

        // 5) 48小时内的真实交易时间正常解析
        val validTs = ts(2026, 12, 29, 17, 45)
        val okRes = parser.parse(
            PKG_WECHAT,
            "微信支付",
            "支付成功 ¥16.50 商户：喜茶 12-29 17:45",
            refMs,
            refMs
        ) as ParseResult.Ok
        assertEquals(validTs, okRes.tx.occurredAt)
    }

    @Test
    fun `页面日期优先交易时间标签跳过预计到账并执行实时与详情页围栏`() {
        val refMs = ts(2026, 12, 29, 18, 12, 0)
        val expectedApply = ts(2026, 12, 29, 18, 10, 0)

        // 预计到账在先、申请时间在后：精确取申请时间
        val joined = listOf(
            "零钱提现申请已提交",
            "预计到账 2026-12-30 23:59",
            "申请时间 2026-12-29 18:10:00"
        ).joinToString("\n")
        assertEquals(expectedApply, PaymentPageParser.extractOccurredTimeOrFallback(joined, refMs, isLiveResultPage = true))

        // 实时结果页时间偏差超过 24 小时回退 refMs
        val staleLive = "支付时间 2026-12-25 10:00:00"
        assertEquals(refMs, PaymentPageParser.extractOccurredTimeOrFallback(staleLive, refMs, isLiveResultPage = true))

        // 账单详情页历史年份 2025 合法保留，但未来超 24 小时或过老异常年份回退 refMs
        val histTs = ts(2025, 11, 11, 9, 30, 0)
        assertEquals(histTs, PaymentPageParser.extractOccurredTimeOrFallback("支付时间\n2025-11-11 09:30:00", refMs, isLiveResultPage = false))
        assertEquals(refMs, PaymentPageParser.extractOccurredTimeOrFallback("支付时间 2026-12-31 23:59:00", refMs, isLiveResultPage = false))
        assertEquals(refMs, PaymentPageParser.extractOccurredTimeOrFallback("支付时间 2015-05-01 12:00:00", refMs, isLiveResultPage = false))

        // 完整页面解析：干扰金额（预计可省 / 最高立减 / 优惠券 / 金币 / 积分）不被选作主金额
        val payNodes = listOf(
            node("支付成功", 200, left = 360, width = 320),
            node("瑞幸咖啡", 280, left = 360, width = 320),
            node("预计可省", 360, left = 60, width = 200),
            node("¥5.00", 360, left = 700, height = 40, width = 200),
            node("最高立减", 420, left = 60, width = 200),
            node("¥10.00", 420, left = 700, height = 40, width = 200),
            node("优惠券", 480, left = 60, width = 200),
            node("¥3.00", 480, left = 700, height = 40, width = 200),
            node("¥24.50", 580, left = 360, height = 88, width = 320),
            node("支付方式", 700, left = 60, width = 200),
            node("零钱", 700, left = 700, width = 200),
            node("完成", 900, left = 400, width = 240)
        )
        val parsed = PaymentPageParser.parse(payNodes, "WECHAT", refMs)
        assertTrue(parsed is PageAutoResult.PaymentSuccess)
        val item = (parsed as PageAutoResult.PaymentSuccess).item
        assertEquals(2450L, item.amountCents)

        // AnchoredAmountExtractor 也跳过新增干扰标签
        assertEquals(2800L, AnchoredAmountExtractor.extract("预计可省¥5.00，最高立减¥10.00，优惠券¥3.00，积分100，实付28.00元"))
        assertEquals(1990L, AnchoredAmountExtractor.extract("金币10.00，满减5.00，立减2.00，付款19.90元"))
    }

    @Test
    fun `isChannelConsistentWithOcrText拦截跨渠道错配`() {
        assertFalse(PaymentPageParser.isChannelConsistentWithOcrText("WECHAT", "支付宝 账单详情 花呗付款 -29.90"))
        assertFalse(PaymentPageParser.isChannelConsistentWithOcrText("WECHAT", "余额宝 转出 100.00"))
        assertFalse(PaymentPageParser.isChannelConsistentWithOcrText("ALIPAY", "微信支付 零钱支付 -18.50"))
        assertFalse(PaymentPageParser.isChannelConsistentWithOcrText("ALIPAY", "零钱通 转入 500.00"))

        assertTrue(PaymentPageParser.isChannelConsistentWithOcrText("WECHAT", "微信支付 账单详情 零钱 -18.50"))
        assertTrue(PaymentPageParser.isChannelConsistentWithOcrText("ALIPAY", "支付宝 账单详情 花呗 -29.90"))
        // 双渠道词同时出现时放行（例如账单提及对方平台）
        assertTrue(PaymentPageParser.isChannelConsistentWithOcrText("WECHAT", "微信支付 商户：支付宝(中国)"))
        assertTrue(PaymentPageParser.isChannelConsistentWithOcrText("ALIPAY", "支付宝 商户：微信收款"))
    }

    @Test
    fun `shouldTriggerOcrFallback一律拒绝空windowClass`() {
        val now = 20_000L
        assertFalse(
            AccessibilityCapturePolicy.shouldTriggerOcrFallback(
                sdkInt = 36,
                pkg = PKG_WECHAT,
                windowClass = "",
                a11yNodeCount = 0,
                lastOcrAtMs = 0L,
                nowMs = now,
                consecutiveMissCount = 0
            )
        )
        assertFalse(
            AccessibilityCapturePolicy.shouldTriggerOcrFallback(
                sdkInt = 36,
                pkg = PKG_WECHAT,
                windowClass = "   ",
                a11yNodeCount = 1,
                lastOcrAtMs = 0L,
                nowMs = now,
                consecutiveMissCount = 0
            )
        )
        assertFalse(
            AccessibilityCapturePolicy.shouldTriggerOcrFallback(
                sdkInt = 36,
                pkg = PKG_WECHAT,
                windowClass = "",
                a11yNodeCount = 10,
                lastOcrAtMs = 0L,
                nowMs = now,
                consecutiveMissCount = 0
            )
        )
    }

    @Test
    fun `17点30与08点30陌生商户不再乱标交通且含冒号商户不做午间猜餐饮`() {
        val (cats, rules) = TestHarness.loadCategoriesAndRules()
        val otherId = cats.first { it.name == "其他支出" }.id

        val r1 = ClassifyEngine.classify("示例大学", TxType.EXPENSE, ts(2026, 12, 29, 17, 30), cats, rules)
        assertEquals(otherId, r1.categoryId)
        assertEquals("PENDING", r1.status)
        assertEquals("LOW", r1.confidence)

        val r2 = ClassifyEngine.classify("无名商铺", TxType.EXPENSE, ts(2026, 12, 29, 17, 30), cats, rules)
        assertEquals(otherId, r2.categoryId)
        assertEquals("PENDING", r2.status)

        val r3 = ClassifyEngine.classify("早间神秘小店", TxType.EXPENSE, ts(2026, 12, 29, 8, 30), cats, rules)
        assertEquals(otherId, r3.categoryId)
        assertEquals("PENDING", r3.status)

        val rColon = ClassifyEngine.classify("群友甲:你俩配吃吗", TxType.EXPENSE, ts(2026, 12, 29, 12, 15), cats, rules)
        assertEquals(otherId, rColon.categoryId)
        assertEquals("PENDING", rColon.status)
    }
}
