package com.mochi.ledger

import com.mochi.ledger.capture.ActiveNotifSnapshot
import com.mochi.ledger.capture.DiagnosticCheckItem
import com.mochi.ledger.capture.DiagnosticEngine
import com.mochi.ledger.capture.DiagnosticReportSnapshot
import com.mochi.ledger.capture.DiagnosticSeverity
import com.mochi.ledger.domain.dedup.IngestInput
import com.mochi.ledger.domain.model.Channel
import com.mochi.ledger.domain.model.PKG_WECHAT
import com.mochi.ledger.domain.model.SourceType
import com.mochi.ledger.domain.model.TxType
import com.mochi.ledger.domain.stats.StatsEngine
import com.mochi.ledger.parser.PageAutoResult
import com.mochi.ledger.parser.ParsedKind
import com.mochi.ledger.parser.ParsedTx
import com.mochi.ledger.parser.PaymentNotification
import com.mochi.ledger.parser.PaymentPageParser
import com.mochi.ledger.parser.ScreenTextNode
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.time.LocalDate
import java.time.ZoneId

class WechatAccessibilityEnhancementTest {
    private val zone = ZoneId.of("Asia/Shanghai")
    private val parser = TestHarness.loadParser()

    private fun ts(y: Int, m: Int, d: Int, h: Int, mi: Int, s: Int = 0): Long =
        LocalDate.of(y, m, d).atTime(h, mi, s).atZone(zone).toInstant().toEpochMilli()

    private fun node(t: String, top: Int, left: Int = 60, height: Int = 44, width: Int = 400) =
        ScreenTextNode(t, left, top, left + width, top + height)

    @Test
    fun `微信零钱提现结果页精确提取100元排除服务费并与银行短信双向合并为1笔EXCLUDED`() {
        val now = ts(2026, 12, 28, 15, 20)
        // 含「提现金额 ¥100.00」+「服务费 ¥0.10」+「招商银行(1234)」
        val nodes = listOf(
            node("零钱提现申请已提交", 220, height = 54, width = 560),
            node("提现金额", 320, left = 60, width = 200),
            node("¥100.00", 320, left = 720, width = 260),
            node("服务费", 390, left = 60, width = 180),
            node("¥0.10", 390, left = 760, width = 220),
            node("到账银行卡", 460, left = 60, width = 240),
            node("招商银行(1234)", 460, left = 640, width = 340),
            node("预计2小时内到账", 530, left = 60, width = 420),
            node("完成", 900, left = 420, width = 240)
        )

        val result = PaymentPageParser.parse(nodes, "WECHAT", now)
        assertTrue(result is PageAutoResult.PaymentSuccess, "应识别为提现结果页：$result")
        val success = result as PageAutoResult.PaymentSuccess
        assertEquals("WITHDRAWAL_PAGE", success.pageType)
        val item = success.item
        assertEquals(10000L, item.amountCents, "绝不能把服务费 0.10 元当成提现金额")
        assertEquals("零钱提现", item.merchant)
        assertEquals("招商银行(1234)", item.payMethod)
        assertTrue(item.rawSummary.contains("零钱提现"))

        // 双向验证：微信提现无障碍页先到 vs 银行提现到账短信先到
        for (bankFirst in listOf(false, true)) {
            val sim = TestHarness.SimulatedLedger()
            val effectiveOrderNo = item.realOrderNo ?: item.pseudoOrderNo
            val a11yInput = IngestInput(
                sourceType = SourceType.SCREEN_WECHAT,
                packageName = PKG_WECHAT,
                notifKey = null,
                rawTitle = item.merchant,
                rawContent = item.rawSummary,
                capturedAt = now,
                postTime = item.occurredAt,
                preParsed = ParsedTx(item.kind, item.amountCents, item.merchant, item.payMethod, effectiveOrderNo, item.occurredAt),
                csvOrderNo = effectiveOrderNo
            )
            val bankInput = PaymentNotification.build(
                pkg = "cmb.pb",
                title = "招商银行",
                body = "您尾号1234储蓄卡于12月28日15:20财付通(微信支付)提现存入100.00元，活期余额2500.00元",
                key = "bk-wd-100",
                posted = now + 25_000L,
                now = now + 25_000L,
                extras = setOf("cmb.pb"),
                parser = parser
            )
            assertNotNull(bankInput, "银行提现存入短信应放行")

            if (bankFirst) {
                sim.ingest(bankInput!!)
                sim.ingest(a11yInput)
            } else {
                sim.ingest(a11yInput)
                sim.ingest(bankInput!!)
            }

            assertEquals(1, sim.txs.size, "bankFirst=$bankFirst 应合并为 1 笔 EXCLUDED 记录")
            val merged = sim.txs.single()
            assertEquals(TxType.EXCLUDED, merged.type)
            assertEquals(10000L, merged.amountCents)
            assertEquals(Channel.WECHAT, merged.channel)
            assertTrue(merged.mergedSourceTypes.containsAll(setOf(SourceType.SCREEN_WECHAT, SourceType.BANK_SMS)))
            val stats = StatsEngine.summary(sim.txs, false)
            assertEquals(0L, stats.netExpenseCents)
            assertEquals(0L, stats.incomeOtherCents)
        }
    }

    @Test
    fun `标签在正上方金额紧贴正下方且零钱通与信用卡还款均能正确识别`() {
        val now = ts(2026, 12, 28, 16, 0)
        val verticalLayout = listOf(
            node("零钱提现申请已提交", 200, left = 180, height = 52, width = 600),
            node("提现金额", 310, left = 400, height = 36, width = 200),
            node("¥250.00", 358, left = 360, height = 84, width = 320),
            node("服务费", 480, left = 60, height = 36, width = 160),
            node("¥0.25", 480, left = 780, height = 36, width = 180),
            node("到账银行卡", 540, left = 60, height = 36, width = 220),
            node("中国工商银行(8888)", 540, left = 600, height = 36, width = 380)
        )
        val r1 = PaymentPageParser.parse(verticalLayout, "WECHAT", now) as PageAutoResult.PaymentSuccess
        assertEquals("WITHDRAWAL_PAGE", r1.pageType)
        assertEquals(25000L, r1.item.amountCents)
        assertEquals("中国工商银行(8888)", r1.item.payMethod)

        val lqtNodes = listOf(
            node("零钱通转入成功", 260, height = 52),
            node("¥500.00", 360, left = 380, height = 80, width = 300),
            node("零钱", 480, left = 60),
            node("完成", 800, left = 400)
        )
        val r2 = PaymentPageParser.parse(lqtNodes, "WECHAT", now) as PageAutoResult.PaymentSuccess
        assertEquals("WITHDRAWAL_PAGE", r2.pageType)
        assertEquals("零钱通转入", r2.item.merchant)
        assertEquals(50000L, r2.item.amountCents)

        val repayNodes = listOf(
            node("信用卡还款成功", 260, height = 52),
            node("¥1,200.00", 360, left = 340, height = 80, width = 360),
            node("付款方式", 480, left = 60, width = 200),
            node("招商银行(1234)", 480, left = 620, width = 320),
            node("完成", 800, left = 400)
        )
        val r3 = PaymentPageParser.parse(repayNodes, "WECHAT", now) as PageAutoResult.PaymentSuccess
        assertEquals("WITHDRAWAL_PAGE", r3.pageType)
        assertEquals("信用卡还款", r3.item.merchant)
        assertEquals(120000L, r3.item.amountCents)
    }

    @Test
    fun `货币符号拆分节点合并且多金额支付成功页精确取大字实付金额`() {
        val now = ts(2026, 12, 28, 12, 30)
        val rawNodes = listOf(
            ScreenTextNode("支付成功", 360, 220, 680, 276),
            ScreenTextNode("星巴克(科技园店)", 280, 320, 760, 368),
            // 拆分的符号与数字节点：¥ 与 38.50 分开渲染，主金额字号高度 90px
            ScreenTextNode("¥", 340, 410, 385, 500),
            ScreenTextNode("38.50", 395, 410, 640, 500),
            ScreenTextNode("支付方式", 80, 560, 260, 600),
            ScreenTextNode("零钱", 820, 560, 960, 600),
            // 底部广告/券小字干扰金额，未标明「优惠/满减」关键词
            ScreenTextNode("领取", 120, 820, 220, 854),
            ScreenTextNode("10.00", 240, 820, 360, 854),
            ScreenTextNode("完成", 420, 960, 660, 1020)
        )
        val merged = PaymentPageParser.mergeAdjacentCurrencyNodes(rawNodes)
        assertTrue(merged.any { it.text == "¥38.50" }, "拆分节点应合并为 ¥38.50，实际：$merged")

        val res = PaymentPageParser.parse(rawNodes, "WECHAT", now)
        assertTrue(res is PageAutoResult.PaymentSuccess, "多金额同屏应选中大字实付金额：$res")
        val success = res as PageAutoResult.PaymentSuccess
        assertEquals("PAY_SUCCESS_PAGE", success.pageType)
        assertEquals(3850L, success.item.amountCents)
        assertTrue(success.item.merchant.contains("星巴克"))

        // 连续三段拆分：- / ¥ / 19.90
        val tripleSplit = listOf(
            ScreenTextNode("-", 290, 400, 320, 480),
            ScreenTextNode("¥", 328, 400, 368, 480),
            ScreenTextNode("19.90", 376, 400, 560, 480)
        )
        val tripleMerged = PaymentPageParser.mergeAdjacentCurrencyNodes(tripleSplit)
        assertEquals(1, tripleMerged.size)
        assertEquals("-¥19.90", tripleMerged.single().text)
    }

    @Test
    fun `微信消费与提现账单详情页提取真实单号并按真实单号幂等去重`() {
        val now = ts(2026, 12, 28, 18, 0)
        // 消费详情页：标签与长单号分行布局（下一行提取）
        val expenseDetailNodes = listOf(
            node("瑞幸咖啡(南山店)", 240, left = 260, height = 50, width = 520),
            node("-22.50", 310, left = 320, height = 88, width = 380),
            node("当前状态", 450, left = 60, width = 220),
            node("支付成功", 450, left = 620, width = 260),
            node("商品", 510, left = 60, width = 180),
            node("生椰拿铁", 510, left = 620, width = 260),
            node("商户全称", 570, left = 60, width = 220),
            node("瑞幸咖啡(深圳)有限公司", 570, left = 520, width = 460),
            node("支付时间", 630, left = 60, width = 220),
            node("2026年12月28日 15:20:30", 630, left = 520, width = 460),
            node("支付方式", 690, left = 60, width = 220),
            node("零钱", 690, left = 620, width = 260),
            node("交易单号", 750, left = 60, width = 220),
            node("4200002345678901234567890123", 806, left = 60, width = 760)
        )
        val r1 = PaymentPageParser.parse(expenseDetailNodes, "WECHAT", now)
        assertTrue(r1 is PageAutoResult.PaymentSuccess, "应识别为账单详情页：$r1")
        val s1 = r1 as PageAutoResult.PaymentSuccess
        assertEquals("BILL_DETAIL_PAGE", s1.pageType)
        assertEquals(2250L, s1.item.amountCents)
        assertEquals(ParsedKind.EXPENSE, s1.item.kind)
        assertEquals("瑞幸咖啡(深圳)有限公司", s1.item.merchant)
        assertEquals("零钱", s1.item.payMethod)
        assertEquals("4200002345678901234567890123", s1.item.realOrderNo)
        assertEquals(ts(2026, 12, 28, 15, 20, 30), s1.item.occurredAt)

        // 幂等去重：两次透传真实单号只入库 1 笔
        val sim = TestHarness.SimulatedLedger()
        val effOrderNo = s1.item.realOrderNo ?: s1.item.pseudoOrderNo
        val input = IngestInput(
            sourceType = SourceType.SCREEN_WECHAT,
            packageName = PKG_WECHAT,
            notifKey = null,
            rawTitle = "账单详情页自动记账",
            rawContent = s1.item.rawSummary,
            capturedAt = now,
            postTime = s1.item.occurredAt,
            preParsed = ParsedTx(s1.item.kind, s1.item.amountCents, s1.item.merchant, s1.item.payMethod, effOrderNo, s1.item.occurredAt),
            csvOrderNo = effOrderNo
        )
        val out1 = sim.ingest(input)
        val out2 = sim.ingest(input.copy(capturedAt = now + 5_000L))
        assertEquals(TestHarness.Action.NEW, out1.action)
        assertEquals(TestHarness.Action.IGNORE, out2.action)
        assertEquals("DUPLICATE_ORDER_NO", out2.reason)
        assertEquals(1, sim.txs.size)
        assertEquals("4200002345678901234567890123", sim.txs.single().orderNo)

        // 提现详情页：包含「当前状态 / 提现时间 / 提现银行 / 交易单号」
        val wdDetailNodes = listOf(
            node("零钱提现", 240, left = 360, height = 50, width = 320),
            node("¥300.00", 310, left = 320, height = 88, width = 380),
            node("当前状态", 450, left = 60, width = 220),
            node("提现已到账", 450, left = 620, width = 280),
            node("提现时间", 510, left = 60, width = 220),
            node("2026-12-28 14:00:00", 510, left = 520, width = 460),
            node("提现银行", 570, left = 60, width = 220),
            node("招商银行(1234)", 570, left = 560, width = 400),
            node("服务费", 630, left = 60, width = 220),
            node("¥0.30", 630, left = 720, width = 220),
            node("交易单号", 690, left = 60, width = 220),
            node("WD20261228140000999", 690, left = 460, width = 520)
        )
        val r2 = PaymentPageParser.parse(wdDetailNodes, "WECHAT", now)
        assertTrue(r2 is PageAutoResult.PaymentSuccess)
        val s2 = r2 as PageAutoResult.PaymentSuccess
        assertEquals("BILL_DETAIL_PAGE", s2.pageType)
        assertEquals(30000L, s2.item.amountCents)
        assertEquals("零钱提现", s2.item.merchant)
        assertEquals("招商银行(1234)", s2.item.payMethod)
        assertEquals("WD20261228140000999", s2.item.realOrderNo)

        sim.ingest(
            IngestInput(
                sourceType = SourceType.SCREEN_WECHAT,
                packageName = PKG_WECHAT,
                notifKey = null,
                rawTitle = "账单详情页自动记账",
                rawContent = s2.item.rawSummary,
                capturedAt = now,
                postTime = s2.item.occurredAt,
                preParsed = ParsedTx(s2.item.kind, s2.item.amountCents, s2.item.merchant, s2.item.payMethod, s2.item.realOrderNo, s2.item.occurredAt),
                csvOrderNo = s2.item.realOrderNo
            )
        )
        assertEquals(TxType.EXCLUDED, sim.txs.last().type)
    }

    @Test
    fun `聊天页出现零钱提现申请已提交和金额绝不误触发且不记为NEAR_MISS`() {
        val now = ts(2026, 12, 28, 15, 30)
        val chatNodes = listOf(
            node("李四", 100, left = 420),
            node("零钱提现申请已提交 ¥100.00 到账银行卡 招商银行(1234)", 300, width = 800),
            node("已完成", 370),
            node("按住 说话", 2200, left = 400),
            node("发送消息", 2300, left = 720)
        )
        assertEquals(PageAutoResult.None, PaymentPageParser.parse(chatNodes, "WECHAT", now))
        assertFalse(PaymentPageParser.isNearMissCandidate(chatNodes))
    }

    @Test
    fun `银行短信先到且微信无障碍支付成功页后到合并为1条`() {
        val t = ts(2026, 12, 28, 19, 10)
        val sim = TestHarness.SimulatedLedger()
        val bankInput = PaymentNotification.build(
            pkg = "cmb.pb",
            title = "招商银行",
            body = "您尾号8888信用卡消费人民币45.00元",
            key = "sms-45",
            posted = t,
            now = t,
            extras = setOf("cmb.pb"),
            parser = parser
        )
        assertNotNull(bankInput)
        sim.ingest(bankInput!!)
        assertEquals(1, sim.txs.size)
        assertEquals(Channel.BANK, sim.txs.single().channel)

        val wxNodes = listOf(
            node("支付成功", 260, height = 50),
            node("喜茶(万象城店)", 340, height = 46),
            node("¥45.00", 420, left = 360, height = 84, width = 300),
            node("支付方式", 540, left = 60, width = 200),
            node("招商银行(8888)", 540, left = 600, width = 340),
            node("完成", 840, left = 400)
        )
        val parsed = (PaymentPageParser.parse(wxNodes, "WECHAT", t + 20_000L) as PageAutoResult.PaymentSuccess).item
        val out = sim.ingest(
            IngestInput(
                sourceType = SourceType.SCREEN_WECHAT,
                packageName = PKG_WECHAT,
                notifKey = null,
                rawTitle = "支付成功页自动记账",
                rawContent = parsed.rawSummary,
                capturedAt = t + 20_000L,
                postTime = parsed.occurredAt,
                preParsed = ParsedTx(parsed.kind, parsed.amountCents, parsed.merchant, parsed.payMethod, parsed.pseudoOrderNo, parsed.occurredAt),
                csvOrderNo = parsed.pseudoOrderNo
            )
        )
        assertEquals(TestHarness.Action.MERGE, out.action, "银行短信先到、微信无障碍页后到应合并为 1 条")
        assertEquals(1, sim.txs.size)
        val tx = sim.txs.single()
        assertEquals(Channel.WECHAT, tx.channel)
        assertEquals("喜茶(万象城店)", tx.merchant)
        assertTrue(tx.mergedSourceTypes.containsAll(setOf(SourceType.BANK_SMS, SourceType.SCREEN_WECHAT)))
    }

    @Test
    fun `DiagnosticEngine无障碍日志30条上限脱敏裁剪与分享报告输出正确`() {
        DiagnosticEngine.clearAccessibilityLogs()
        repeat(35) { i ->
            DiagnosticEngine.recordAccessibilityEvent(
                packageName = PKG_WECHAT,
                nodeCount = 100 + i,
                pageType = if (i == 34) "WITHDRAWAL_PAGE" else "PAY_SUCCESS_PAGE",
                outcome = "NEW",
                summaryPreview = "第${i}条 卡号6222021234567890 提现100.00元"
            )
        }
        val logs = DiagnosticEngine.accessibilityLogs.value
        assertEquals(30, logs.size, "最多保留最近 30 条无障碍日志")
        assertEquals("WITHDRAWAL_PAGE", logs.last().pageType)
        assertEquals(134, logs.last().nodeCount)
        assertFalse(logs.last().summaryPreview.contains("6222021234567890"), "summaryPreview 应脱敏长卡号")
        assertTrue(logs.last().summaryPreview.contains("100.00"))

        val snapshot = DiagnosticReportSnapshot(
            appVersion = "v0.8.6 (15)",
            deviceInfo = "Xiaomi 14 / Android 15 (SDK 35)",
            generatedAtMs = ts(2026, 12, 28, 20, 0),
            checks = listOf(
                DiagnosticCheckItem("accessibility_helper", "无障碍支付页辅助", "运行中", DiagnosticSeverity.PASS, "运行正常")
            ),
            totalAnyNotifReceived = 2,
            lastAnyNotifAtMs = 0L,
            lastTargetNotifAtMs = 0L,
            activeSnapshot = ActiveNotifSnapshot(available = false, totalCount = 0, targetCount = 0),
            crashLogPreview = null,
            accessibilityEnabled = true,
            accessibilityComponentEnabled = true,
            recentAccessibilityLogs = logs
        )
        val report = DiagnosticEngine.buildShareableReportInternal(snapshot, null, emptyList(), emptyList())
        assertTrue(report.contains("v0.8.6 (15)"))
        assertTrue(report.contains("无障碍支付页辅助"))
        assertTrue(report.contains("组件状态：已启用"))
        assertTrue(report.contains("系统开关：已开启"))
        assertTrue(report.contains("WITHDRAWAL_PAGE/NEW"))
        assertFalse(report.contains("6222021234567890"))

        DiagnosticEngine.clearAccessibilityLogs()
        assertTrue(DiagnosticEngine.accessibilityLogs.value.isEmpty())
    }
}
