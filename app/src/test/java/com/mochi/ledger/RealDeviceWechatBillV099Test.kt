package com.mochi.ledger

import com.mochi.ledger.data.ocr.MlKitOcrEngine
import com.mochi.ledger.parser.PageAutoResult
import com.mochi.ledger.parser.ParsedKind
import com.mochi.ledger.parser.PaymentPageParser
import com.mochi.ledger.parser.ScreenTextNode
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.time.LocalDate
import java.time.ZoneId

class RealDeviceWechatBillV099Test {
    private val zone = ZoneId.of("Asia/Shanghai")

    private fun ts(y: Int, m: Int, d: Int, h: Int, mi: Int, s: Int = 0): Long =
        LocalDate.of(y, m, d).atTime(h, mi, s).atZone(zone).toInstant().toEpochMilli()

    private fun node(t: String, top: Int, left: Int = 60, height: Int = 44, width: Int = 360) =
        ScreenTextNode(t, left, top, left + width, top + height)

    @Test
    fun `真机还原1_微信账单列表页绝不误判为提现或详情页并杜绝零钱充值15元`() {
        val now = ts(2026, 12, 29, 14, 30)
        val billListNodes = listOf(
            node("账单", 110, left = 480, width = 120),
            node("筛选交易▼", 210, left = 60, width = 220),
            node("查找交易", 210, left = 780, width = 200),
            node("2026年12月▼", 310, left = 60, width = 260),
            node("收支统计>", 310, left = 800, width = 200),
            node("支出¥1144.88", 370, left = 60, width = 280),
            node("收入¥1200.00", 370, left = 360, width = 280),
            node("示例大学", 490, left = 160, width = 360),
            node("-15.00", 490, left = 800, width = 200),
            node("12月29日 12:30", 542, left = 160, width = 300),
            node("美团", 650, left = 160, width = 200),
            node("-11.65", 650, left = 800, width = 200),
            node("12月29日 12:06", 702, left = 160, width = 300),
            node("零钱充值-来自招商银行(3668)", 810, left = 160, width = 540),
            node("0.01", 810, left = 820, width = 180),
            node("12月29日 11:40", 862, left = 160, width = 300)
        )

        val joined = billListNodes.joinToString("\n") { it.text }
        assertTrue(PaymentPageParser.isBillListChromePresent(joined))

        val res = PaymentPageParser.parse(billListNodes, "WECHAT", now, 1080)
        assertFalse(
            res is PageAutoResult.PaymentSuccess,
            "账单列表页绝不能返回单笔 PaymentSuccess(WITHDRAWAL_PAGE/BILL_DETAIL_PAGE)，实际=$res"
        )
        assertTrue(
            res is PageAutoResult.BillListItems || res is PageAutoResult.None,
            "只允许返回 BillListItems 或 None，实际=$res"
        )
        if (res is PageAutoResult.BillListItems) {
            assertFalse(
                res.items.any { it.merchant.contains("零钱充值") && it.amountCents == 1500L },
                "绝不能产生 零钱充值 ¥15.00，实际=${res.items}"
            )
        }
    }

    @Test
    fun `真机还原2_页面切换滑动动画过渡帧绝不产生零钱充值12元`() {
        val now = ts(2026, 12, 29, 14, 30)
        val transitionNodes = listOf(
            // 左半屏残留账单列表
            node("筛选交易▼", 210, left = 20, width = 220),
            node("2026年12月v", 310, left = 20, width = 240),
            node("零钱充值-来", 520, left = 20, width = 220),
            node("支出¥1144.88", 370, left = 20, width = 260),
            // 右半屏滑入详情页
            node("当前状态", 470, left = 540, width = 180),
            node("支付成功", 470, left = 760, width = 200),
            node("支付时间", 540, left = 540, width = 180),
            node("2026年12月29日", 540, left = 760, width = 280)
        )

        val res = PaymentPageParser.parse(transitionNodes, "WECHAT", now, 1080)
        assertEquals(PageAutoResult.None, res, "过渡帧绝不能误记账（特别是零钱充值 ¥12.00）")

        // 即使去掉顶栏「筛选交易▼」只剩残缺详情页且无两位小数金额节点，也不能从年份/月份抠出 12.00
        val truncatedDetailWithoutAmount = listOf(
            node("账单详情", 90, left = 420, width = 240),
            node("零钱充值-来自招商银行(3668)", 260, left = 220, width = 620),
            node("当前状态", 470, left = 60, width = 200),
            node("支付成功", 470, left = 720, width = 220),
            node("支付时间", 540, left = 60, width = 200),
            node("2026年12月29日 12:06:07", 540, left = 480, width = 480)
        )
        assertEquals(
            PageAutoResult.None,
            PaymentPageParser.parse(truncatedDetailWithoutAmount, "WECHAT", now, 1080),
            "缺少独立两位小数金额节点时不得从日期/月份抠整数金额"
        )
    }

    @Test
    fun `真机还原3_美团账单详情页含顶部网速精确解析全部字段`() {
        val now = ts(2026, 12, 29, 14, 30)
        val detailNodes = listOf(
            node("264 KB/s", 32, left = 720, height = 34, width = 160),
            node("账单详情", 110, left = 440, height = 46, width = 200),
            node("美团", 250, left = 480, height = 50, width = 120),
            node("-11.65", 330, left = 360, height = 96, width = 360),
            node("当前状态", 480, left = 60, width = 200),
            node("支付成功", 480, left = 740, width = 220),
            node("支付时间", 550, left = 60, width = 200),
            node("2026年12月29日 12:06:07", 550, left = 480, width = 480),
            node("商品", 620, left = 60, width = 160),
            node("示例餐品（示例校区店）", 620, left = 340, width = 620),
            node("收单机构", 690, left = 60, width = 200),
            node("北京钱袋宝支付技术有限公司", 690, left = 420, width = 540),
            node("支付方式", 760, left = 60, width = 200),
            node("招商银行储蓄卡(3668)", 760, left = 540, width = 420),
            node("交易单号", 830, left = 60, width = 200),
            node("4500000648202601010000000001", 830, left = 380, width = 620),
            node("账单服务", 960, left = 60, width = 200),
            node("对订单有疑惑", 1030, left = 60, width = 260),
            node("在此商户的交易", 1100, left = 60, width = 300),
            node("申请电子凭证", 1170, left = 60, width = 260)
        )

        val res = PaymentPageParser.parse(detailNodes, "WECHAT", now, 1080)
        assertTrue(res is PageAutoResult.PaymentSuccess, "美团详情页应精确识别，实际=$res")
        val ok = res as PageAutoResult.PaymentSuccess
        assertEquals("BILL_DETAIL_PAGE", ok.pageType)
        assertEquals("美团", ok.item.merchant)
        assertEquals(1165L, ok.item.amountCents)
        assertEquals(ParsedKind.EXPENSE, ok.item.kind)
        assertEquals("招商银行储蓄卡(3668)", ok.item.payMethod)
        assertEquals("4500000648202601010000000001", ok.item.realOrderNo)
        assertEquals(ts(2026, 12, 29, 12, 6, 7), ok.item.occurredAt)
    }

    @Test
    fun `用例4_状态栏网速与服务通知噪声绝不当成金额或商户名`() {
        val now = ts(2026, 12, 29, 14, 30)

        // 1) 状态栏网速拆分节点 `3.70` + `KB/s` 不能被当成金额
        val speedOnlyNodes = listOf(
            node("3.70", 30, left = 720, height = 32, width = 80),
            node("KB/s", 30, left = 806, height = 32, width = 90),
            node("支付成功", 300, left = 360, width = 280),
            node("瑞幸咖啡", 380, left = 360, width = 280),
            node("完成", 900, left = 400, width = 240)
        )
        assertEquals(
            PageAutoResult.None,
            PaymentPageParser.parse(speedOnlyNodes, "WECHAT", now, 1080),
            "仅有状态栏网速 3.70 KB/s 时不得生成支付记录"
        )

        // 2) `交易详情〉` 与 `您已成功付款11.65元` 绝不被选为商户名
        val serviceCardNodes = listOf(
            node("支付成功", 220, left = 380, width = 260),
            node("您已成功付款11.65元", 300, left = 260, width = 520),
            node("交易详情〉", 380, left = 380, width = 260),
            node("¥11.65", 460, left = 380, height = 84, width = 280),
            node("支付方式", 600, left = 60, width = 200),
            node("招商银行储蓄卡(3668)", 600, left = 520, width = 420),
            node("完成", 900, left = 400, width = 240)
        )
        val res = PaymentPageParser.parse(serviceCardNodes, "WECHAT", now, 1080)
        assertTrue(res is PageAutoResult.PaymentSuccess, "支付结果页仍可识别金额: $res")
        val merchant = (res as PageAutoResult.PaymentSuccess).item.merchant
        assertNotEquals("交易详情〉", merchant)
        assertFalse(merchant.contains("交易详情"), "商户名不应包含交易详情: $merchant")
        assertFalse(merchant.contains("已成功付款"), "商户名不应包含已成功付款: $merchant")
        assertEquals("微信支付", merchant)

        // 3) 无确认结果词的单行 `零钱充值-来自招商银行(3668)` 不得触发提现/充值结果页
        val bareRechargeRow = listOf(
            node("零钱充值-来自招商银行(3668)", 420, left = 160, width = 560),
            node("0.01", 420, left = 820, width = 180),
            node("零钱", 500, left = 160, width = 160)
        )
        assertEquals(PageAutoResult.None, PaymentPageParser.parse(bareRechargeRow, "WECHAT", now, 1080))

        // 4) 错字纠偏验证
        assertEquals("零钱充值-来自招商银行 校园", MlKitOcrEngine.normalizeOcrFinanceText("零钱线充值-来自招商銀行 校圆"))

        // 5) 汇总收支正则识别账单列表特征
        assertTrue(PaymentPageParser.isBillListChromePresent("支出¥1144.88\n收入¥1200.00"))
        assertFalse(PaymentPageParser.isBillListChromePresent("当前状态 支付成功\n支付金额 ¥11.65"))
    }
}
