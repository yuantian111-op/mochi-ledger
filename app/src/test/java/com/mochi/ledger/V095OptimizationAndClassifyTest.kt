package com.mochi.ledger

import com.mochi.ledger.capture.AccessibilityCapturePolicy
import com.mochi.ledger.capture.BillAccessibilityService
import com.mochi.ledger.data.ocr.MlKitOcrEngine
import com.mochi.ledger.data.seed.DefaultDataLoader
import com.mochi.ledger.domain.classify.ClassifyEngine
import com.mochi.ledger.domain.dedup.IngestInput
import com.mochi.ledger.domain.model.CategoryModel
import com.mochi.ledger.domain.model.CategoryRuleModel
import com.mochi.ledger.domain.model.PKG_ALIPAY
import com.mochi.ledger.domain.model.PKG_WECHAT
import com.mochi.ledger.domain.model.SourceType
import com.mochi.ledger.domain.model.TxType
import com.mochi.ledger.parser.PageAutoResult
import com.mochi.ledger.parser.ParsedTx
import com.mochi.ledger.parser.PaymentPageParser
import com.mochi.ledger.parser.ScreenBillParser
import com.mochi.ledger.parser.ScreenTextNode
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.io.File
import java.time.LocalDate
import java.time.ZoneId

class V095OptimizationAndClassifyTest {
    private val zone = ZoneId.of("Asia/Shanghai")

    private fun ts(y: Int, m: Int, d: Int, h: Int, mi: Int, s: Int = 0): Long =
        LocalDate.of(y, m, d).atTime(h, mi, s).atZone(zone).toInstant().toEpochMilli()

    private fun node(t: String, top: Int, left: Int = 60, height: Int = 44, width: Int = 360) =
        ScreenTextNode(t, left, top, left + width, top + height)

    @Test
    fun `OCR高频错字纠偏正确还原余额零钱提现实付`() {
        assertEquals("可用余额(元)", MlKitOcrEngine.normalizeOcrFinanceText("可用余颜(元)"))
        assertEquals("余额充值", MlKitOcrEngine.normalizeOcrFinanceText("余颜充值"))
        assertEquals("账户余额", MlKitOcrEngine.normalizeOcrFinanceText("账户余频"))
        assertEquals("零钱余额", MlKitOcrEngine.normalizeOcrFinanceText("零线余類"))
        assertEquals("余额", MlKitOcrEngine.normalizeOcrFinanceText("余颕"))
        assertEquals("提现 实付 ¥12.00", MlKitOcrEngine.normalizeOcrFinanceText("提現 実付 ¥12.00"))
        assertEquals("普通文本不变", MlKitOcrEngine.normalizeOcrFinanceText("普通文本不变"))
    }

    @Test
    fun `支付宝余额总览页与金额输入键盘页绝不误记`() {
        val now = ts(2026, 12, 28, 17, 30)

        // 1) 支付宝余额总览页（OCR 纠偏后文本）
        val overviewNodes = listOf(
            node("余额", 100, left = 460, width = 160),
            node(MlKitOcrEngine.normalizeOcrFinanceText("可用余颜(元)@"), 240, left = 300, width = 480),
            node("0.01", 320, left = 380, height = 96, width = 320),
            node("充值", 520, left = 180, width = 220),
            node("提现", 520, left = 640, width = 220),
            node("转入", 620, left = 180, width = 220),
            node("20.00", 720, left = 680, width = 220),
            node("|余额", 720, left = 60, width = 220)
        )
        val joinedOverview = overviewNodes.joinToString("\n") { it.text }
        assertTrue(PaymentPageParser.isNonTransactionAssetOrInputPage(overviewNodes, joinedOverview))
        assertEquals(PageAutoResult.None, PaymentPageParser.parse(overviewNodes, "ALIPAY", now, 1080))

        // 2) 微信我的零钱总览页
        val wechatWalletNodes = listOf(
            node("我的零钱", 320, left = 360, width = 360),
            node("¥128.50", 420, left = 320, height = 96, width = 440),
            node("充值", 680, left = 360, width = 360),
            node("提现", 820, left = 360, width = 360)
        )
        assertEquals(PageAutoResult.None, PaymentPageParser.parse(wechatWalletNodes, "WECHAT", now, 1080))

        // 3) 金额输入键盘页
        val keypadNodes = listOf(
            node("余额充值", 120, left = 360, width = 360),
            node("充值方式", 260, left = 60, width = 240),
            node("招商银行(3668)", 260, left = 600, width = 360),
            node("充值金额", 420, left = 60, width = 240),
            node("¥20.00", 520, left = 60, height = 90, width = 320),
            node("1", 1200, left = 60, width = 260),
            node("2", 1200, left = 410, width = 260),
            node("3", 1200, left = 760, width = 260),
            node("4", 1360, left = 60, width = 260),
            node("5", 1360, left = 410, width = 260),
            node("6", 1360, left = 760, width = 260),
            node("7", 1520, left = 60, width = 260),
            node("8", 1520, left = 410, width = 260),
            node("9", 1520, left = 760, width = 260)
        )
        val joinedKeypad = keypadNodes.joinToString("\n") { it.text }
        assertTrue(PaymentPageParser.isNonTransactionAssetOrInputPage(keypadNodes, joinedKeypad))
        assertEquals(PageAutoResult.None, PaymentPageParser.parse(keypadNodes, "ALIPAY", now, 1080))
    }

    @Test
    fun `ScreenBillParser严禁把可用余额或竖线余额当作商户名`() {
        val now = ts(2026, 12, 28, 17, 30)
        val fakeNodes = listOf(
            node("可用余额(元)@", 200, left = 60, width = 300),
            node("-0.01", 200, left = 760, width = 220),
            node("|余额", 360, left = 60, width = 240),
            node("-20.00", 360, left = 760, width = 220)
        )
        val parsed = ScreenBillParser.parseScreen(fakeNodes, "ALIPAY", now, 1080)
        assertTrue(parsed.isEmpty(), "资产/余额标签不得产出虚假账单条目: $parsed")
    }

    @Test
    fun `余额充值成功与零钱充值成功归为EXCLUDED内部互转且话费充值不被误吞`() {
        val now = ts(2026, 12, 28, 17, 45)
        val topUpNodes = listOf(
            node("充值成功", 220, left = 360, height = 56, width = 360),
            node(MlKitOcrEngine.normalizeOcrFinanceText("余颜充值"), 300, left = 360, width = 360),
            node("充值金额", 420, left = 60, width = 220),
            node("¥20.00", 420, left = 720, width = 240),
            node("银行卡", 500, left = 60, width = 200),
            node("招商银行储蓄卡(3668)", 500, left = 560, width = 420),
            node("完成", 900, left = 420, width = 240)
        )
        val res = PaymentPageParser.parse(topUpNodes, "ALIPAY", now, 1080)
        assertTrue(res is PageAutoResult.PaymentSuccess, "余额充值成功应识别为 WITHDRAWAL_PAGE: $res")
        val success = res as PageAutoResult.PaymentSuccess
        assertEquals("WITHDRAWAL_PAGE", success.pageType)
        assertEquals("余额充值", success.item.merchant)
        assertEquals(2000L, success.item.amountCents)
        assertTrue(success.item.rawSummary.contains("余额充值"))

        val sim = TestHarness.SimulatedLedger()
        val ingest = sim.ingest(
            IngestInput(
                sourceType = SourceType.SCREEN_ALIPAY,
                packageName = PKG_ALIPAY,
                rawTitle = success.item.merchant,
                rawContent = success.item.rawSummary,
                capturedAt = now,
                postTime = success.item.occurredAt,
                preParsed = ParsedTx(
                    success.item.kind,
                    success.item.amountCents,
                    success.item.merchant,
                    success.item.payMethod,
                    success.item.pseudoOrderNo,
                    success.item.occurredAt
                ),
                csvOrderNo = success.item.pseudoOrderNo
            )
        )
        assertEquals(TestHarness.Action.NEW, ingest.action)
        assertEquals(TxType.EXCLUDED, sim.txs.single().type)

        // 手机话费充值不得被误识别成内部余额充值
        val phoneTopUpNodes = listOf(
            node("充值成功", 220, left = 360, height = 56, width = 360),
            node("手机话费充值", 300, left = 360, width = 360),
            node("充值金额", 420, left = 60, width = 220),
            node("¥50.00", 420, left = 720, width = 240),
            node("零钱", 500, left = 60, width = 200),
            node("完成", 900, left = 420, width = 240)
        )
        val phoneRes = PaymentPageParser.parse(phoneTopUpNodes, "WECHAT", now, 1080)
        assertFalse(phoneRes is PageAutoResult.PaymentSuccess && phoneRes.pageType == "WITHDRAWAL_PAGE")
    }

    @Test
    fun `泛称商户财付通快捷17点30不误猜交通且扩充词库精准命中`() {
        val (cats, rules) = TestHarness.loadCategoriesAndRules()
        val genericRes = ClassifyEngine.classify("财付通快捷", TxType.EXPENSE, ts(2026, 12, 28, 17, 30), cats, rules)
        assertEquals("其他支出", cats.first { it.id == genericRes.categoryId }.name)
        assertEquals("PENDING", genericRes.status)
        assertEquals("LOW", genericRes.confidence)

        val wechatGeneric = ClassifyEngine.classify("微信支付", TxType.EXPENSE, ts(2026, 12, 28, 12, 15), cats, rules)
        assertEquals("其他支出", cats.first { it.id == wechatGeneric.categoryId }.name)

        // 扩充词库规模与安全校验
        val json = File("src/main/assets/system_categories.json").readText(Charsets.UTF_8)
        val wordGroups = DefaultDataLoader.wordGroups(json)
        val totalWords = wordGroups.sumOf { it.second.size }
        assertTrue(totalWords >= 250, "扩充后分类词库总词数应 >= 250，实际=$totalWords")
        assertFalse(wordGroups.flatMap { it.second }.any { it in setOf("快", "电", "车", "充值") })

        // 新词精准命中
        val samples = mapOf(
            "霸王茶姬(万象城店)" to "饮品",
            "米村拌饭" to "餐饮",
            "胖东来超市" to "日用",
            "小桔充电站" to "交通",
            "迪卡侬旗舰店" to "购物",
            "国网电力缴费" to "居住缴费",
            "网易天成猫粮" to "宠物",
            "乐刻运动健身" to "娱乐",
            "叮当快药" to "医疗"
        )
        for ((merchant, expectedCat) in samples) {
            val r = ClassifyEngine.classify(merchant, TxType.EXPENSE, ts(2026, 12, 28, 15, 0), cats, rules)
            assertEquals(expectedCat, cats.first { it.id == r.categoryId }.name, "商户 $merchant 分类不符")
            assertEquals("HIGH", r.confidence)
        }
    }

    @Test
    fun `suggestTopCategories返回同类型启用去重的前3推荐`() {
        val cats = listOf(
            CategoryModel(1L, "餐饮", TxType.EXPENSE, "food", "#3BA99C", 1),
            CategoryModel(2L, "饮品", TxType.EXPENSE, "drink", "#6CB4EE", 2),
            CategoryModel(3L, "交通", TxType.EXPENSE, "transport", "#F2B84B", 3),
            CategoryModel(4L, "购物", TxType.EXPENSE, "shopping", "#EE7B8B", 4),
            CategoryModel(5L, "其他支出", TxType.EXPENSE, "other", "#9AA1AC", 99),
            CategoryModel(6L, "禁用支出", TxType.EXPENSE, "other", "#9AA1AC", 5, enabled = false),
            CategoryModel(10L, "工资薪资", TxType.INCOME, "salary", "#E89B25", 10)
        )
        val rules = listOf(
            CategoryRuleModel(1L, "CONTAINS", "星巴克", 2L, 100, "USER"),
            CategoryRuleModel(2L, "CONTAINS", "星巴克", 10L, 200, "USER")
        )
        val top = ClassifyEngine.suggestTopCategories(
            merchant = "星巴克(南山店)",
            type = TxType.EXPENSE,
            occurredAt = ts(2026, 12, 28, 12, 10),
            categories = cats,
            rules = rules,
            recentCategoryIds = listOf(4L, 4L, 4L, 3L, 10L, 6L),
            limit = 3
        )
        assertEquals(3, top.size)
        assertEquals(listOf(2L, 4L, 3L), top.map { it.id }, "规则命中(2) > 近期高频(4,3)")
        assertTrue(top.all { it.type == TxType.EXPENSE && it.enabled })

        // 无规则无近期记录时按时段加权并优先非「其他支出」补齐
        val lunchTop = ClassifyEngine.suggestTopCategories(
            merchant = "未知商户",
            type = TxType.EXPENSE,
            occurredAt = ts(2026, 12, 28, 12, 10),
            categories = cats,
            rules = emptyList(),
            recentCategoryIds = emptyList(),
            limit = 3
        )
        assertEquals(3, lunchTop.size)
        assertEquals("餐饮", lunchTop.first().name)
        assertFalse(lunchTop.any { it.name == "其他支出" })
    }

    @Test
    fun `帧环境特征汉明距离与UIPageFragmentActivity白名单策略正确`() {
        val sigA = 0b1010_1010_1100_0011L
        val sigB = 0b1010_1010_1100_0110L // 差异 2 bit
        val sigC = 0b1010_1010_1111_1100L // 差异 6 bit
        assertEquals(0, MlKitOcrEngine.hammingDistance(sigA, sigA))
        assertEquals(2, MlKitOcrEngine.hammingDistance(sigA, sigB))
        assertEquals(6, MlKitOcrEngine.hammingDistance(sigA, sigC))
        assertFalse(AccessibilityCapturePolicy.isSimilarFrame(null, sigA))
        assertTrue(AccessibilityCapturePolicy.isSimilarFrame(sigA, sigB, maxHamming = 4))
        assertFalse(AccessibilityCapturePolicy.isSimilarFrame(sigA, sigC, maxHamming = 4))

        // 微信 8.0.81 UIPageFragmentActivity 在白名单内
        val wxActivity = "com.tencent.kinda.framework.widget.tools.UIPageFragmentActivity"
        assertTrue(AccessibilityCapturePolicy.isKnownPaymentOrBillWindow(wxActivity))
        assertTrue(
            BillAccessibilityService.shouldTriggerOcrFallback(
                sdkInt = 36,
                pkg = PKG_WECHAT,
                windowClass = wxActivity,
                a11yNodeCount = 12,
                lastOcrAtMs = 0L,
                nowMs = 10_000L,
                consecutiveMissCount = 0
            )
        )

        // 支付宝 XRiverActivity 不在强制 OCR 白名单（有 27 个无障碍节点时不触发 OCR，<=3 个时才兜底）
        val aliActivity = "com.alipay.mobile.nebulax.xriver.activity.XRiverActivity"
        assertFalse(AccessibilityCapturePolicy.isKnownPaymentOrBillWindow(aliActivity))
        assertFalse(
            BillAccessibilityService.shouldTriggerOcrFallback(
                sdkInt = 36,
                pkg = PKG_ALIPAY,
                windowClass = aliActivity,
                a11yNodeCount = 27,
                lastOcrAtMs = 0L,
                nowMs = 10_000L,
                consecutiveMissCount = 0
            )
        )
        assertTrue(
            BillAccessibilityService.shouldTriggerOcrFallback(
                sdkInt = 36,
                pkg = PKG_ALIPAY,
                windowClass = aliActivity,
                a11yNodeCount = 2,
                lastOcrAtMs = 0L,
                nowMs = 10_000L,
                consecutiveMissCount = 0
            )
        )
    }
}
