package com.mochi.ledger

import com.mochi.ledger.capture.ActiveNotifSnapshot
import com.mochi.ledger.capture.CaptureDropReason
import com.mochi.ledger.capture.DiagnosticEngine
import com.mochi.ledger.capture.DiagnosticReportSnapshot
import com.mochi.ledger.domain.dedup.IngestInput
import com.mochi.ledger.domain.model.Channel
import com.mochi.ledger.domain.model.PKG_ALIPAY
import com.mochi.ledger.domain.model.PKG_WECHAT
import com.mochi.ledger.domain.model.SourceType
import com.mochi.ledger.domain.model.TxType
import com.mochi.ledger.domain.stats.StatsEngine
import com.mochi.ledger.parser.AnchoredAmountExtractor
import com.mochi.ledger.parser.InternalKeywords
import com.mochi.ledger.parser.NotificationPrefilter
import com.mochi.ledger.parser.NotificationSourceCatalog
import com.mochi.ledger.parser.ParseResult
import com.mochi.ledger.parser.ParsedKind
import com.mochi.ledger.parser.ParsedTx
import com.mochi.ledger.parser.PaymentNotification
import org.json.JSONObject
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.io.File
import java.time.LocalDateTime
import java.time.ZoneId

class BankAndWithdrawalCaptureTest {
    private val parser = TestHarness.loadParser()
    private val zone = ZoneId.of("Asia/Shanghai")
    private val now = LocalDateTime.of(2026, 12, 28, 15, 0, 0).atZone(zone).toInstant().toEpochMilli()
    private val catalogJson = File("src/main/assets/notification_packages.json").readText(Charsets.UTF_8)
    private val extras = NotificationSourceCatalog.fromJson(catalogJson).map { it.pkg }.toSet()

    @Test
    fun `白名单v2保留全部既有27个包名并补齐30个银行信用卡与国产ROM包名`() {
        val root = JSONObject(catalogJson)
        assertEquals(2, root.getInt("version"))
        val apps = NotificationSourceCatalog.fromJson(catalogJson)
        val pkgs = apps.map { it.pkg }.toSet()
        assertEquals(57, pkgs.size, "白名单应包含 27 原有 + 30 新增 = 57 个唯一包名")

        val expectedAdded = listOf(
            "cn.com.spdb.mobilebank.per", "com.cib.cibmb", "com.icbc.elife", "com.ccb.longjiLife",
            "com.bankcomm.maidanba", "com.citiccard.mobilebank", "com.cmbc.cc.mbank", "com.cebbank.creditcard",
            "com.cs_credit_bank", "com.boc.bocsoft.phone.mobile",
            "com.hxb.mobile.client", "com.rytong.bankbj", "cn.com.shbank.mper", "com.nbcb.mobilebank",
            "com.jsb.china", "com.njcb.mbank", "com.hzbank.mobilebank", "com.webank.wemoney",
            "com.mybank.android.phone", "com.czbank.mbank", "com.cbhb.mobilebank",
            "com.vivo.message", "com.coloros.mms", "com.oplus.mms", "com.miui.mms",
            "com.vivo.wallet", "com.mipay.wallet", "com.huawei.wallet", "com.finshell.wallet", "com.heytap.wallet"
        )
        expectedAdded.forEach { pkg ->
            assertTrue(pkg in pkgs, "缺少新增包名: $pkg")
        }
    }

    @Test
    fun `internal_keywords补充提现关键词且严禁包含裸词充值`() {
        val json = File("src/main/assets/internal_keywords.json").readText(Charsets.UTF_8)
        val kw = InternalKeywords.fromJson(json)
        assertFalse("充值" in kw.expenseKeywords, "严禁将裸词「充值」加入 internal_expense_keywords")
        assertFalse("充值" in kw.incomeKeywords, "严禁将裸词「充值」加入 internal_income_keywords")

        listOf("提现成功", "已提现", "银行卡提现", "微信提现", "支付宝提现", "提现至银行卡").forEach {
            assertTrue(it in kw.expenseKeywords, "缺少 internal_expense_keywords: $it")
        }
        listOf("财付通提现", "微信零钱提现", "支付宝余额提现", "银行卡提现到账", "提现入账", "提现存入").forEach {
            assertTrue(it in kw.incomeKeywords, "缺少 internal_income_keywords: $it")
        }
    }

    @Test
    fun `主流银行支出消费快捷支付支取刷卡裸金额与干扰尾缀均准确解析`() {
        data class BankCase(
            val pkg: String,
            val title: String,
            val body: String,
            val expectedCents: Long,
            val expectedMerchant: String? = null,
            val expectedPayMethod: String? = null
        )

        val cases = listOf(
            // 1. 裸金额支出 + 交易后余额干扰
            BankCase(
                "com.chinamworld.main", "中国建设银行",
                "您尾号4321储蓄卡12月28日14:20支出18.50，交易后余额1250.30",
                1850L, "中国建设银行", "尾号4321"
            ),
            // 2. 快捷支付裸金额 + 积分优惠尾缀
            BankCase(
                "com.icbc", "中国工商银行",
                "您尾号8888的储蓄卡快捷支付25.00，获25积分，卡内余额900.00",
                2500L, "中国工商银行", "尾号8888"
            ),
            // 3. 微信支付扣款 + 账面余额干扰
            BankCase(
                "com.android.bankabc", "中国农业银行",
                "您尾号1122账户完成微信支付扣款35.80元，账面余额2000.00元",
                3580L, "中国农业银行", "尾号1122"
            ),
            // 4. 支取 + 可取余额干扰
            BankCase(
                "com.chinamworld.bocmbci", "中国银行",
                "您尾号5566的借记卡支取100.00元，可取余额3400.00元",
                10000L, "中国银行", "尾号5566"
            ),
            // 5. 刷卡 + 还款日字样不被旧裸词「还款」误杀
            BankCase(
                "com.cib.cibmb", "兴业银行",
                "您尾号7788的信用卡刷卡66.00元，还款日为每月20日，商户：肯德基",
                6600L, "肯德基", "尾号7788"
            ),
            // 6. 括号内渠道/商户提取
            BankCase(
                "com.vivo.message", "95533",
                "您尾号4321储蓄卡12月28日14:30支出42.50元（财付通-瑞幸咖啡），活期余额500.00元",
                4250L, "财付通-瑞幸咖啡", "尾号4321"
            ),
            // 7. 贷记卡消费不被 bare「贷记」误排除
            BankCase(
                "cn.com.spdb.mobilebank.per", "浦发银行",
                "您尾号9090的贷记卡在星巴克消费38.00元，剩余本金1200.00元",
                3800L, "星巴克", "尾号9090"
            ),
            // 8. 异地消费不再被过宽的「异地」误杀
            BankCase(
                "cmb.pb", "招商银行",
                "您尾号1234信用卡在异地消费19.90元，商户：全家便利店，可用余额3000.00元",
                1990L, "全家便利店", "尾号1234"
            ),
            // 9. 网银支付与代扣
            BankCase(
                "com.webank.wemoney", "微众银行",
                "您尾号6677账户代扣15.00元，对方户名：腾讯云",
                1500L, "腾讯云", "尾号6677"
            ),
            // 10. 扣划与缴费
            BankCase(
                "com.oplus.mms", "95566",
                "您尾号3344储蓄卡缴费88.00元，商户：国家电网",
                8800L, "国家电网", "尾号3344"
            )
        )

        for ((idx, c) in cases.withIndex()) {
            val insp = PaymentNotification.inspectAndBuild(
                c.pkg, c.title, c.body, "bank-exp-$idx", now, now, extras, parser
            )
            assertNotNull(insp.input, "银行支出用例 #$idx 应放行但被拦截(${insp.reason}): ${insp.detail} | ${c.body}")
            assertEquals(SourceType.BANK_SMS, insp.input!!.sourceType)
            val tx = insp.input!!.preParsed!!
            assertEquals(ParsedKind.EXPENSE, tx.kind, "用例 #$idx 方向应为 EXPENSE: ${c.body}")
            assertEquals(c.expectedCents, tx.amountCents, "用例 #$idx 金额不符: ${c.body}")
            if (c.expectedMerchant != null) {
                assertEquals(c.expectedMerchant, tx.merchant, "用例 #$idx 商户不符: ${c.body}")
            }
            if (c.expectedPayMethod != null) {
                assertEquals(c.expectedPayMethod, tx.payMethod, "用例 #$idx 支付方式不符: ${c.body}")
            }
        }
    }

    @Test
    fun `银行入账工资转入存入及财付通微信支付转入均准确判为INCOME`() {
        data class IncomeCase(
            val pkg: String,
            val title: String,
            val body: String,
            val expectedCents: Long,
            val expectedMerchant: String? = null
        )

        val cases = listOf(
            // 1. 财付通(微信支付)转入绝不被误判支出
            IncomeCase(
                "com.icbc", "中国工商银行",
                "您尾号1234储蓄卡于12月28日14:30财付通(微信支付)转入100.00元，活期余额2100.00元",
                10000L, "中国工商银行"
            ),
            // 2. 借记卡转入不被 bare「借记」误排除
            IncomeCase(
                "com.chinamworld.main", "中国建设银行",
                "您尾号5678借记卡收到跨行转入500.00元，付款方：张三，交易后余额3000.00元",
                50000L, "张三"
            ),
            // 3. 代发工资
            IncomeCase(
                "cmb.pb", "招商银行",
                "您尾号8888账户工资入账12000.00元，摘要：12月工资，当前余额25000.00元",
                1200000L, "12月工资"
            ),
            // 4. 无货币符号存入
            IncomeCase(
                "com.android.bankabc", "中国农业银行",
                "您尾号4455储蓄卡存入200.00，来源：他行汇入",
                20000L, "他行汇入"
            ),
            // 5. 贷记入账
            IncomeCase(
                "com.coloros.mms", "95555",
                "您尾号1234账户贷记350.00元，对方户名：某科技公司，账面余额1350.00元",
                35000L, "某科技公司"
            )
        )

        for ((idx, c) in cases.withIndex()) {
            val insp = PaymentNotification.inspectAndBuild(
                c.pkg, c.title, c.body, "bank-inc-$idx", now, now, extras, parser
            )
            assertNotNull(insp.input, "银行入账用例 #$idx 应放行但被拦截(${insp.reason}): ${insp.detail} | ${c.body}")
            val tx = insp.input!!.preParsed!!
            assertEquals(ParsedKind.INCOME, tx.kind, "用例 #$idx 方向应为 INCOME: ${c.body}")
            assertEquals(c.expectedCents, tx.amountCents, "用例 #$idx 金额不符: ${c.body}")
            if (c.expectedMerchant != null) {
                assertEquals(c.expectedMerchant, tx.merchant, "用例 #$idx 商户不符: ${c.body}")
            }
        }
    }

    @Test
    fun `余额干扰词全面屏蔽不误提取`() {
        assertEquals(1850L, AnchoredAmountExtractor.extract("支出18.50，交易后余额1250.30"))
        assertEquals(2500L, AnchoredAmountExtractor.extract("快捷支付25.00，卡内余额900.00"))
        assertEquals(3580L, AnchoredAmountExtractor.extract("扣款35.80元，账面余额2000.00元"))
        assertEquals(10000L, AnchoredAmountExtractor.extract("支取100.00元，可取余额3400.00元"))
        assertEquals(3800L, AnchoredAmountExtractor.extract("消费38.00元，剩余本金1200.00元"))
    }

    @Test
    fun `微信提现申请拦截且微信提现到账与银行提现存入双向合并为1笔EXCLUDED`() {
        // 1. 发起提现与处理中严格拦截，防止重复两笔
        val apply = PaymentNotification.inspectAndBuild(
            PKG_WECHAT, "微信支付", "零钱提现申请已提交，预计2小时内到账 ¥500.00", "w-apply", now, now, extras, parser
        )
        assertNull(apply.input)
        assertEquals(CaptureDropReason.REJECT_NOISE, apply.reason)

        val processing = PaymentNotification.inspectAndBuild(
            PKG_WECHAT, "微信支付", "提现处理中，金额：¥500.00", "w-proc", now, now, extras, parser
        )
        assertNull(processing.input)
        assertEquals(CaptureDropReason.REJECT_NOISE, processing.reason)

        // 2. 双向顺序均合并成 1 笔 EXCLUDED 内部转账
        for (bankFirst in listOf(false, true)) {
            val sim = TestHarness.SimulatedLedger()
            val wxInput = PaymentNotification.build(
                PKG_WECHAT, "微信支付",
                "提现到账\n提现金额：¥500.00\n收款银行：招商银行(1234)\n交易单号：WD202612280001",
                "wx-wd", now, now, extras, parser
            )
            assertNotNull(wxInput, "微信提现到账应放行")

            val bankInput = PaymentNotification.build(
                "cmb.pb", "招商银行",
                "您尾号1234储蓄卡于12月28日15:00财付通(微信支付)提现存入500.00元，活期余额3500.00元",
                "bk-wd", now + 35_000L, now + 35_000L, extras, parser
            )
            assertNotNull(bankInput, "银行提现存入应放行")

            if (bankFirst) {
                sim.ingest(bankInput!!)
                sim.ingest(wxInput!!)
            } else {
                sim.ingest(wxInput!!)
                sim.ingest(bankInput!!)
            }

            assertEquals(1, sim.txs.size, "bankFirst=$bankFirst 应合并为 1 笔内部转账")
            val merged = sim.txs.single()
            assertEquals(TxType.EXCLUDED, merged.type)
            assertEquals(50000L, merged.amountCents)
            assertEquals(Channel.WECHAT, merged.channel)
            assertEquals("WD202612280001", merged.orderNo)
            assertTrue(merged.mergedSourceTypes.containsAll(setOf(SourceType.WECHAT_NOTIF, SourceType.BANK_SMS)))

            val stats = StatsEngine.summary(sim.txs, false)
            assertEquals(0L, stats.netExpenseCents)
            assertEquals(0L, stats.incomeOtherCents)
        }
    }

    @Test
    fun `internal_fallback提取支付方式单号与语义商户且DedupEngine包含rawTitle判定内部流转`() {
        val parsed = parser.parse(
            PKG_WECHAT, "微信支付",
            "零钱提现已到账\n提现金额：¥300.00\n到账银行卡：工商银行尾号9988\n交易单号：TXN202612289988",
            now, now
        ) as ParseResult.Ok
        assertEquals("internal_fallback", parsed.ruleId)
        assertEquals(30000L, parsed.tx.amountCents)
        assertEquals("零钱提现", parsed.tx.merchant)
        assertEquals("工商银行尾号9988", parsed.tx.payMethod)
        assertEquals("TXN202612289988", parsed.tx.orderNo)

        val repayParsed = parser.parse(
            PKG_ALIPAY, "支付宝", "花呗还款成功 800.00元 付款方式：建设银行(4321)", now, now
        ) as ParseResult.Ok
        assertEquals("internal_fallback", repayParsed.ruleId)
        assertEquals("花呗还款", repayParsed.tx.merchant)
        assertEquals("建设银行(4321)", repayParsed.tx.payMethod)

        // 验证 DedupEngine 在 preParsed != null 时也会检查 input.rawTitle 中的内部流转词
        val sim = TestHarness.SimulatedLedger()
        val preParsedInput = IngestInput(
            sourceType = SourceType.BANK_SMS,
            packageName = "com.unknown.bankapp",
            notifKey = "title-internal",
            rawTitle = "微信零钱提现",
            rawContent = "到账200.00元",
            capturedAt = now,
            postTime = now,
            preParsed = ParsedTx(ParsedKind.INCOME, 20000L, "某银行", "尾号1234", null, now)
        )
        sim.ingest(preParsedInput)
        assertEquals(1, sim.txs.size)
        assertEquals(TxType.EXCLUDED, sim.txs.single().type)
    }

    @Test
    fun `非白名单银行动账兜底识别与群聊验证码广告账单严格拦截`() {
        val unknownBank = "com.unknown.localbank"
        val res = PaymentNotification.inspectAndBuild(
            unknownBank, "某地方银行",
            "动账提醒：您尾号6688的储蓄卡消费28.50元，可用余额1500.00元",
            "ub-1", now, now, extras, parser
        )
        assertNotNull(res.input)
        assertEquals(SourceType.BANK_SMS, res.input!!.sourceType)
        assertTrue(res.detail.contains("unlisted_bank_fallback"), "detail 应附注 unlisted_bank_fallback，实际 ${res.detail}")
        assertEquals(2850L, res.input!!.preParsed!!.amountCents)
        assertEquals(ParsedKind.EXPENSE, res.input!!.preParsed!!.kind)

        // 显式关闭兜底时返回 TITLE_MISMATCH
        val disabled = PaymentNotification.inspectAndBuild(
            unknownBank, "某地方银行",
            "动账提醒：您尾号6688的储蓄卡消费28.50元，可用余额1500.00元",
            "ub-off", now, now, extras, parser,
            allowUnlistedBankFallback = false
        )
        assertNull(disabled.input)
        assertEquals(CaptureDropReason.TITLE_MISMATCH, disabled.reason)

        // 即使不在 extras 里，带尾号锚点的短信 App 也走兜底
        assertTrue(
            NotificationPrefilter.looksLikeUnlistedBankOrSmsNotification(
                "95588", "您尾号1234银行卡快捷支付19.90元，当前余额500.00元"
            )
        )

        // 群聊计数标题 / 群聊字样 / 验证码 / 异地登录 / 账单已出 / 广告 / 无锚点普通通知 全部严格拒绝
        assertFalse(NotificationPrefilter.looksLikeUnlistedBankOrSmsNotification("[3条]招商银行", "您尾号1234信用卡消费19.90元"))
        assertFalse(NotificationPrefilter.looksLikeUnlistedBankOrSmsNotification("银行交流群", "您尾号1234信用卡消费19.90元"))
        assertFalse(NotificationPrefilter.looksLikeUnlistedBankOrSmsNotification("某银行", "验证码123456，您尾号1234卡正在消费19.90元"))
        assertFalse(NotificationPrefilter.looksLikeUnlistedBankOrSmsNotification("某银行", "您尾号1234信用卡异地登录提醒，消费19.90元"))
        assertFalse(NotificationPrefilter.looksLikeUnlistedBankOrSmsNotification("某银行", "您的本期账单已出，应还3000.00元"))
        assertFalse(NotificationPrefilter.looksLikeUnlistedBankOrSmsNotification("某银行", "银行信用卡消费满100元立减20元活动，点击领取"))
        assertFalse(NotificationPrefilter.looksLikeUnlistedBankOrSmsNotification("微信支付", "支付成功 ¥30.00"))
    }

    @Test
    fun `DiagnosticEngine非白名单包名统计排序上限与分享报告输出正确`() {
        DiagnosticEngine.clearUnlistedPackageStats()
        DiagnosticEngine.recordUnlistedPackage("com.bank.alpha", now + 1_000L)
        DiagnosticEngine.recordUnlistedPackage("com.bank.beta", now + 2_000L)
        DiagnosticEngine.recordUnlistedPackage("com.bank.alpha", now + 3_000L)

        val recent = DiagnosticEngine.getRecentUnlistedPackages(10)
        assertEquals(2, recent.size)
        assertEquals("com.bank.alpha", recent[0].packageName)
        assertEquals(2, recent[0].count)
        assertEquals(now + 3_000L, recent[0].lastSeenAtMs)
        assertEquals("com.bank.beta", recent[1].packageName)
        assertEquals(1, recent[1].count)

        val snapshot = DiagnosticReportSnapshot(
            appVersion = "v0.8.5 (14)",
            deviceInfo = "Pixel 8 / Android 15 (SDK 35)",
            generatedAtMs = now + 5_000L,
            checks = emptyList(),
            totalAnyNotifReceived = 3,
            lastAnyNotifAtMs = now + 3_000L,
            lastTargetNotifAtMs = 0L,
            activeSnapshot = ActiveNotifSnapshot(available = false, totalCount = 0, targetCount = 0),
            crashLogPreview = null,
            recentUnlistedPackages = recent
        )
        val report = DiagnosticEngine.buildShareableReportInternal(snapshot, null, emptyList(), emptyList())
        assertTrue(report.contains("com.bank.alpha (2次,"))
        assertTrue(report.contains("com.bank.beta (1次,"))

        // 验证 50 个包名上限
        repeat(60) { i ->
            DiagnosticEngine.recordUnlistedPackage("com.pkg.test$i", now + 10_000L + i * 100L)
        }
        val capped = DiagnosticEngine.getRecentUnlistedPackages(100)
        assertEquals(50, capped.size)
        assertEquals("com.pkg.test59", capped.first().packageName)
        DiagnosticEngine.clearUnlistedPackageStats()
    }
}
