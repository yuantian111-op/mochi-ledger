package com.mochi.ledger

import android.content.ComponentName
import android.content.Context
import android.content.pm.PackageManager
import com.mochi.ledger.capture.BillAccessibilityService
import com.mochi.ledger.capture.ListenerHealthMonitor
import com.mochi.ledger.capture.ListenerKeepAliveService
import com.mochi.ledger.capture.RecoveryTrigger
import com.mochi.ledger.capture.RetryState
import com.mochi.ledger.capture.TxNotificationListenerService
import com.mochi.ledger.domain.model.PKG_ALIPAY
import com.mochi.ledger.domain.model.PKG_WECHAT
import com.mochi.ledger.parser.AnchoredAmountExtractor
import com.mochi.ledger.parser.ParseResult
import com.mochi.ledger.parser.ParsedKind
import com.mochi.ledger.parser.PaymentNotification
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class WechatAlipayCaptureAndStabilityTest {
    private val parser = TestHarness.loadParser()
    private val now = 1_798_000_000_000L
    private val extras = setOf("cmb.pb")

    @Test
    fun `微信与支付宝10种以上真实消费文案均放行且金额方向准确`() {
        data class Case(
            val pkg: String,
            val title: String,
            val body: String,
            val expectedKind: ParsedKind,
            val expectedCents: Long,
            val expectedMerchant: String? = null
        )

        val cases = listOf(
            // 1. 花呗付款带积分尾缀
            Case(PKG_ALIPAY, "花呗", "花呗付款 38.00，获38积分", ParsedKind.EXPENSE, 3800L),
            // 2. 无元符号消费金额
            Case(PKG_WECHAT, "微信支付", "消费 28.50 商户：霸王茶姬", ParsedKind.EXPENSE, 2850L, "霸王茶姬"),
            // 3. 含「收款方：星巴克」不得误判为收入（微信）
            Case(PKG_WECHAT, "微信支付", "已付款 35.00\n收款方：星巴克\n付款方式：零钱", ParsedKind.EXPENSE, 3500L, "星巴克"),
            // 4. 含「收款方：星巴克」不得误判为收入（支付宝）
            Case(PKG_ALIPAY, "支付宝", "付款成功 42.00\n收款方：星巴克\n付款方式：花呗", ParsedKind.EXPENSE, 4200L, "星巴克"),
            // 5. 付款给商户
            Case(PKG_ALIPAY, "支付宝", "付款给瑞幸咖啡 19.90", ParsedKind.EXPENSE, 1990L, "瑞幸咖啡"),
            // 6. 支付给商户
            Case(PKG_WECHAT, "微信支付", "支付给美团外卖 56.8", ParsedKind.EXPENSE, 5680L, "美团外卖"),
            // 7. 通过花呗向商户付款
            Case(PKG_ALIPAY, "支付宝", "你通过花呗向星巴克付款36.00元", ParsedKind.EXPENSE, 3600L),
            // 8. 使用零钱支付（无元符号）
            Case(PKG_WECHAT, "微信支付", "使用零钱支付18.50", ParsedKind.EXPENSE, 1850L),
            // 9. 免密扣款带立减优惠尾缀
            Case(PKG_ALIPAY, "支付宝", "免密支付 12.80，已立减2元优惠", ParsedKind.EXPENSE, 1280L),
            // 10. 自动扣费无货币符号
            Case(PKG_WECHAT, "扣费通知", "扣费 25.00 商户：腾讯视频", ParsedKind.EXPENSE, 2500L, "腾讯视频"),
            // 11. 负号消费格式
            Case(PKG_ALIPAY, "支付宝", "消费通知\n星巴克 -45.50", ParsedKind.EXPENSE, 4550L),
            // 12. 商户名作为微信标题的真实支付通知
            Case(PKG_WECHAT, "星巴克", "支付成功 ¥33.00\n收款方：星巴克\n付款方式：零钱", ParsedKind.EXPENSE, 3300L, "星巴克"),
            // 13. 花呗消费无货币符号
            Case(PKG_ALIPAY, "支付宝", "花呗消费 128\n商户：京东商城", ParsedKind.EXPENSE, 12800L, "京东商城"),
            // 14. 刷卡消费成功付款
            Case(PKG_ALIPAY, "消费提醒", "成功付款 66.00，刷卡消费，获66积分", ParsedKind.EXPENSE, 6600L),
            // 15. 含收款方但仅「成功支付」的微信消费
            Case(PKG_WECHAT, "微信支付", "成功支付 88.00\n收款方：山姆会员店", ParsedKind.EXPENSE, 8800L, "山姆会员店"),
            // 16. 支付宝收款成功仍判为收入
            Case(PKG_ALIPAY, "支付宝", "收款成功 20.00元 付款方：张三", ParsedKind.INCOME, 2000L, "张三")
        )

        for ((idx, c) in cases.withIndex()) {
            val res = PaymentNotification.inspectAndBuild(
                pkg = c.pkg,
                title = c.title,
                body = c.body,
                key = "case-$idx",
                posted = now,
                now = now,
                extras = extras,
                parser = parser
            )
            assertNotNull(res.input, "Case #$idx 应放行但被拦截(${res.reason}): ${res.detail} | ${c.title} / ${c.body}")
            val parsed = parser.parse(c.pkg, PaymentNotification.normalizeTitle(c.title), c.body, now, now)
            assertTrue(parsed is ParseResult.Ok, "Case #$idx 解析失败: ${c.title} / ${c.body}")
            val tx = (parsed as ParseResult.Ok).tx
            assertEquals(c.expectedKind, tx.kind, "Case #$idx 方向不符: ${c.body}")
            assertEquals(c.expectedCents, tx.amountCents, "Case #$idx 金额不符: ${c.body}")
            if (c.expectedMerchant != null) {
                assertEquals(c.expectedMerchant, tx.merchant, "Case #$idx 商户不符: ${c.body}")
            }
        }
    }

    @Test
    fun `反例防回归_群聊验证码预告账单已出和无意义数字不误记`() {
        // 群聊/联系人冒号消息/验证码/扣款预告/花呗账单已出
        assertNull(PaymentNotification.build(PKG_WECHAT, "聊天群", "支付成功 ¥99.00", "r1", now, now, extras, parser))
        assertNull(PaymentNotification.build(PKG_WECHAT, "工作群", "付款成功 50.00", "r2", now, now, extras, parser))
        assertNull(PaymentNotification.build(PKG_WECHAT, "张三", "张三: 支付成功 ¥99.00", "r3", now, now, extras, parser))
        assertNull(PaymentNotification.build(PKG_WECHAT, "张三", "[2条]李四: 付款成功 30.00", "r4", now, now, extras, parser))
        assertNull(PaymentNotification.build(PKG_WECHAT, "微信支付", "将于明天扣款¥12.00", "r5", now, now, extras, parser))
        assertNull(PaymentNotification.build(PKG_ALIPAY, "支付宝", "即将扣款 19.00", "r6", now, now, extras, parser))
        assertNull(PaymentNotification.build(PKG_ALIPAY, "花呗", "花呗账单已出，本期应还500.00元", "r7", now, now, extras, parser))
        assertNull(PaymentNotification.build(PKG_WECHAT, "微信支付", "支付密码验证码 123456 付款成功 20.00", "r8", now, now, extras, parser))
        assertNull(PaymentNotification.build(PKG_ALIPAY, "支付宝", "收款方：星巴克 活动满100减20", "r9", now, now, extras, parser))

        // AnchoredAmountExtractor 避免把日期、时间、百分比、次/笔、超长手机号误判为金额
        assertFalse(AnchoredAmountExtractor.hasMoneySignal("支付2026年12月27日"))
        assertFalse(AnchoredAmountExtractor.hasMoneySignal("支付2026-12-27"))
        assertFalse(AnchoredAmountExtractor.hasMoneySignal("支付14:20"))
        assertFalse(AnchoredAmountExtractor.hasMoneySignal("消费3笔"))
        assertFalse(AnchoredAmountExtractor.hasMoneySignal("付款2次"))
        assertFalse(AnchoredAmountExtractor.hasMoneySignal("消费10%"))
        assertFalse(AnchoredAmountExtractor.hasMoneySignal("付款13800138000"))
        assertFalse(AnchoredAmountExtractor.hasMoneySignal("蚂蚁森林：好友偷走了你的能量"))

        // 真实无货币符号消费金额与负号消费识别为有效金额信号
        assertTrue(AnchoredAmountExtractor.hasMoneySignal("消费 28.50"))
        assertTrue(AnchoredAmountExtractor.hasMoneySignal("付款了19.9"))
        assertTrue(AnchoredAmountExtractor.hasMoneySignal("已付款 35"))
        assertTrue(AnchoredAmountExtractor.hasMoneySignal("星巴克 -45.50"))
        assertEquals(4550L, AnchoredAmountExtractor.extract("消费通知\n星巴克 -45.50"))
    }

    @Test
    fun `FLAG_GROUP_SUMMARY 不被普通微信聊天和蚂蚁森林非支付通知误跳过`() {
        val candidates = listOf(
            // 同包名普通微信聊天（有 group 但无金额信号）
            TxNotificationListenerService.Companion.GroupSiblingCandidate(
                packageName = PKG_WECHAT,
                group = "wx_group_1",
                isGroupSummary = false,
                title = "张三",
                body = "晚上一起吃饭吗？"
            ),
            // 同包名蚂蚁森林（有 group 但无金额信号）
            TxNotificationListenerService.Companion.GroupSiblingCandidate(
                packageName = PKG_ALIPAY,
                group = "ali_group_1",
                isGroupSummary = false,
                title = "蚂蚁森林",
                body = "你有新的能量球可以收取"
            ),
            // 有金额信号但 group == null，不得匹配折叠摘要
            TxNotificationListenerService.Companion.GroupSiblingCandidate(
                packageName = PKG_WECHAT,
                group = null,
                isGroupSummary = false,
                title = "微信支付",
                body = "支付成功 ¥12.00"
            ),
            // summary 本身不得把自己计入兄弟集合
            TxNotificationListenerService.Companion.GroupSiblingCandidate(
                packageName = PKG_WECHAT,
                group = "wx_group_1",
                isGroupSummary = true,
                title = "微信支付",
                body = "支付成功 ¥28.50"
            ),
            // 真正携带相同显式 group 且含金额信号的支付子通知 -> 应计入
            TxNotificationListenerService.Companion.GroupSiblingCandidate(
                packageName = PKG_ALIPAY,
                group = "ali_pay_group",
                isGroupSummary = false,
                title = "支付宝",
                body = "付款成功 35.00"
            )
        )

        val keys = TxNotificationListenerService.findPaymentSiblingGroupKeys(candidates)
        assertFalse("$PKG_WECHAT|wx_group_1" in keys)
        assertFalse("$PKG_ALIPAY|ali_group_1" in keys)
        assertFalse(PKG_WECHAT in keys)
        assertTrue("$PKG_ALIPAY|ali_pay_group" in keys)
        assertEquals(1, keys.size)
    }

    @Test
    fun `shouldPreemptRetries 3参重载在TIMEOUT与REJECTED允许抢占并保护FIRST与SECOND握手`() {
        val autoTriggers = listOf(
            RecoveryTrigger.APP_RESUME,
            RecoveryTrigger.SYSTEM_EVENT,
            RecoveryTrigger.WATCHDOG
        )
        for (trigger in autoTriggers) {
            // 活跃握手期保护不被打断
            assertFalse(ListenerHealthMonitor.shouldPreemptRetries(trigger, retriesActive = true, retryState = RetryState.FIRST))
            assertFalse(ListenerHealthMonitor.shouldPreemptRetries(trigger, retriesActive = true, retryState = RetryState.SECOND))
            // 长睡眠 TIMEOUT / REJECTED 允许立即抢占重启快速连接
            assertTrue(ListenerHealthMonitor.shouldPreemptRetries(trigger, retriesActive = true, retryState = RetryState.TIMEOUT))
            assertTrue(ListenerHealthMonitor.shouldPreemptRetries(trigger, retriesActive = true, retryState = RetryState.REJECTED))
            // 非活跃时总是允许
            assertTrue(ListenerHealthMonitor.shouldPreemptRetries(trigger, retriesActive = false, retryState = RetryState.FIRST))
            assertTrue(ListenerHealthMonitor.shouldPreemptRetries(trigger, retriesActive = false, retryState = RetryState.IDLE))
        }

        // 用户主动触发永远允许抢占
        for (state in RetryState.entries) {
            assertTrue(ListenerHealthMonitor.shouldPreemptRetries(RecoveryTrigger.USER_MANUAL, retriesActive = true, retryState = state))
            assertTrue(ListenerHealthMonitor.shouldPreemptRetries(RecoveryTrigger.USER_FORCE_RESET, retriesActive = true, retryState = state))
        }

        // 2 参旧版保持兼容
        assertFalse(ListenerHealthMonitor.shouldPreemptRetries(RecoveryTrigger.WATCHDOG, retriesActive = true))
        assertTrue(ListenerHealthMonitor.shouldPreemptRetries(RecoveryTrigger.WATCHDOG, retriesActive = false))
    }

    @Test
    fun `ListenerKeepAliveService shouldRunUserPresentProbe 遵守30秒节流边界`() {
        assertEquals(30_000L, ListenerKeepAliveService.USER_PRESENT_THROTTLE_MS)
        assertTrue(ListenerKeepAliveService.shouldRunUserPresentProbe(lastAtMs = 0L, nowMs = 1_000L))
        assertTrue(ListenerKeepAliveService.shouldRunUserPresentProbe(lastAtMs = -1L, nowMs = 1_000L))

        val base = 1_700_000_000_000L
        assertFalse(ListenerKeepAliveService.shouldRunUserPresentProbe(base, base))
        assertFalse(ListenerKeepAliveService.shouldRunUserPresentProbe(base, base + 15_000L))
        assertFalse(ListenerKeepAliveService.shouldRunUserPresentProbe(base, base + 29_999L))
        // 时钟回拨保守拒绝
        assertFalse(ListenerKeepAliveService.shouldRunUserPresentProbe(base, base - 5_000L))
        // 到达及超过 30s 允许
        assertTrue(ListenerKeepAliveService.shouldRunUserPresentProbe(base, base + 30_000L))
        assertTrue(ListenerKeepAliveService.shouldRunUserPresentProbe(base, base + 60_000L))
    }

    @Test
    fun `BillAccessibilityService isComponentEnabled 对DEFAULT返回false仅ENABLED返回true`() {
        val pm = mockk<PackageManager>(relaxed = true)
        val ctx = mockk<Context>(relaxed = true)
        every { ctx.packageManager } returns pm
        every { ctx.applicationContext } returns ctx
        every { ctx.packageName } returns "com.mochi.ledger"

        every { pm.getComponentEnabledSetting(any()) } returns PackageManager.COMPONENT_ENABLED_STATE_DEFAULT
        assertFalse(BillAccessibilityService.isComponentEnabled(ctx))

        every { pm.getComponentEnabledSetting(any()) } returns PackageManager.COMPONENT_ENABLED_STATE_DISABLED
        assertFalse(BillAccessibilityService.isComponentEnabled(ctx))

        every { pm.getComponentEnabledSetting(any()) } returns PackageManager.COMPONENT_ENABLED_STATE_DISABLED_USER
        assertFalse(BillAccessibilityService.isComponentEnabled(ctx))

        every { pm.getComponentEnabledSetting(any()) } returns PackageManager.COMPONENT_ENABLED_STATE_ENABLED
        assertTrue(BillAccessibilityService.isComponentEnabled(ctx))

        // setComponentEnabled 成功与异常保护
        assertTrue(BillAccessibilityService.setComponentEnabled(ctx, true))
        verify(exactly = 1) {
            pm.setComponentEnabledSetting(
                any<ComponentName>(),
                PackageManager.COMPONENT_ENABLED_STATE_ENABLED,
                PackageManager.DONT_KILL_APP
            )
        }
        assertTrue(BillAccessibilityService.setComponentEnabled(ctx, false))
        verify(exactly = 1) {
            pm.setComponentEnabledSetting(
                any<ComponentName>(),
                PackageManager.COMPONENT_ENABLED_STATE_DISABLED,
                PackageManager.DONT_KILL_APP
            )
        }

        every {
            pm.setComponentEnabledSetting(any<ComponentName>(), any(), any())
        } throws SecurityException("denied")
        assertFalse(BillAccessibilityService.setComponentEnabled(ctx, true))
    }
}
