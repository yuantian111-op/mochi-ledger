package com.mochi.ledger

import com.mochi.ledger.capture.AccessibilityCapturePolicy
import com.mochi.ledger.domain.model.PKG_ALIPAY
import com.mochi.ledger.domain.model.PKG_WECHAT
import com.mochi.ledger.parser.PageAutoResult
import com.mochi.ledger.parser.ParsedKind
import com.mochi.ledger.parser.PaymentPageParser
import com.mochi.ledger.parser.ScreenBillParser
import com.mochi.ledger.parser.ScreenTextNode
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.time.LocalDate
import java.time.ZoneId

class PhantomBillGuardV097Test {
    private val zone = ZoneId.of("Asia/Shanghai")

    private fun ts(y: Int, m: Int, d: Int, h: Int, mi: Int, s: Int = 0): Long =
        LocalDate.of(y, m, d).atTime(h, mi, s).atZone(zone).toInstant().toEpochMilli()

    private fun node(t: String, top: Int, left: Int = 60, height: Int = 44, width: Int = 360) =
        ScreenTextNode(t, left, top, left + width, top + height)

    @Test
    fun `isForegroundStrictlyTarget严格防切屏串台`() {
        // 前台为第三方 App / 桌面 / Mochi 自身时，即使 activeAppWindowPkgs 含微信也严格拒绝
        val otherApps = listOf(
            "tv.danmaku.bili",
            "com.taobao.taobao",
            "com.xunmeng.pinduoduo",
            "com.sankuai.meituan",
            "com.bbk.launcher2",
            "com.mochi.ledger"
        )
        for (otherPkg in otherApps) {
            assertFalse(
                AccessibilityCapturePolicy.isForegroundStrictlyTarget(
                    targetPkg = PKG_WECHAT,
                    activeWindowPkg = otherPkg,
                    activeAppWindowPkgs = listOf(otherPkg, PKG_WECHAT)
                ),
                "前台为 $otherPkg 时不得截屏标注为微信"
            )
        }

        // 前台严格为微信时放行
        assertTrue(
            AccessibilityCapturePolicy.isForegroundStrictlyTarget(
                targetPkg = PKG_WECHAT,
                activeWindowPkg = PKG_WECHAT,
                activeAppWindowPkgs = listOf(PKG_WECHAT)
            )
        )
        assertTrue(
            AccessibilityCapturePolicy.isForegroundStrictlyTarget(
                targetPkg = PKG_ALIPAY,
                activeWindowPkg = PKG_ALIPAY,
                activeAppWindowPkgs = listOf(PKG_ALIPAY, "com.android.systemui")
            )
        )

        // activeWindowPkg 为空时：无目标应用窗 / 含第三方应用窗均严格拒绝
        assertFalse(
            AccessibilityCapturePolicy.isForegroundStrictlyTarget(
                targetPkg = PKG_WECHAT,
                activeWindowPkg = null,
                activeAppWindowPkgs = emptyList()
            )
        )
        assertFalse(
            AccessibilityCapturePolicy.isForegroundStrictlyTarget(
                targetPkg = PKG_WECHAT,
                activeWindowPkg = "",
                activeAppWindowPkgs = listOf("com.android.systemui", "com.sohu.inputmethod.sogou")
            )
        )
        assertFalse(
            AccessibilityCapturePolicy.isForegroundStrictlyTarget(
                targetPkg = PKG_WECHAT,
                activeWindowPkg = null,
                activeAppWindowPkgs = listOf(PKG_WECHAT, "tv.danmaku.bili")
            )
        )

        // activeWindowPkg 为空时：过滤系统窗与输入法后仅剩 targetPkg 才放行
        assertTrue(
            AccessibilityCapturePolicy.isForegroundStrictlyTarget(
                targetPkg = PKG_WECHAT,
                activeWindowPkg = null,
                activeAppWindowPkgs = listOf(PKG_WECHAT, "com.android.systemui", "com.google.android.inputmethod.latin")
            )
        )
    }

    @Test
    fun `shouldTriggerOcrFallback严格拦截非交易窗口并放行真实支付窗口`() {
        val now = 10_000L
        val blockedWindows = listOf(
            "com.tencent.mm.plugin.appbrand.ui.AppBrandUI",
            "com.tencent.mm.plugin.appbrand.ui.AppBrandUI0",
            "com.tencent.mm.ui.LauncherUI",
            "com.tencent.mm.plugin.finder.ui.FinderHomeUI",
            "com.tencent.mm.plugin.sns.ui.SnsTimeLineUI",
            "com.alipay.mobile.wealth.WealthActivity",
            "com.tencent.mm.ui.chatting.ChattingUI",
            "com.tencent.mm.plugin.mall.ui.MallIndexUI",
            "com.tencent.mm.plugin.websearch.ui.SearchUI"
        )
        for (cls in blockedWindows) {
            assertTrue(AccessibilityCapturePolicy.isExcludedNonPaymentWindow(cls), "应命中黑名单: $cls")
            assertFalse(
                AccessibilityCapturePolicy.shouldTriggerOcrFallback(
                    sdkInt = 35,
                    pkg = if (cls.contains("alipay")) PKG_ALIPAY else PKG_WECHAT,
                    windowClass = cls,
                    a11yNodeCount = 0,
                    lastOcrAtMs = 0L,
                    nowMs = now,
                    consecutiveMissCount = 0
                ),
                "非交易窗口即使 0 节点也不得触发 OCR: $cls"
            )
        }

        // windowClass 为空且有节点时拒绝盲截屏
        assertFalse(
            AccessibilityCapturePolicy.shouldTriggerOcrFallback(
                sdkInt = 35,
                pkg = PKG_WECHAT,
                windowClass = "",
                a11yNodeCount = 5,
                lastOcrAtMs = 0L,
                nowMs = now,
                consecutiveMissCount = 0
            )
        )

        // 合法支付/账单窗口依然放行
        val allowedWindows = listOf(
            "com.tencent.mm.plugin.webview.ui.tools.MMWebViewUI",
            "com.tencent.kinda.framework.widget.tools.UIPageFragmentActivity",
            "com.tencent.mm.plugin.wallet_core.ui.WalletOrderInfoNewUI",
            "com.tencent.mm.plugin.wallet.balance.ui.WalletBalanceFetchResultUI"
        )
        for (cls in allowedWindows) {
            assertTrue(
                AccessibilityCapturePolicy.shouldTriggerOcrFallback(
                    sdkInt = 35,
                    pkg = PKG_WECHAT,
                    windowClass = cls,
                    a11yNodeCount = 12,
                    lastOcrAtMs = 0L,
                    nowMs = now,
                    consecutiveMissCount = 0
                ),
                "合法支付/账单窗口应继续放行: $cls"
            )
            assertTrue(
                AccessibilityCapturePolicy.shouldTriggerOcrFallback(
                    sdkInt = 35,
                    pkg = PKG_WECHAT,
                    windowClass = cls,
                    a11yNodeCount = 0,
                    lastOcrAtMs = 0L,
                    nowMs = now,
                    consecutiveMissCount = 0
                ),
                "合法支付/账单窗口 0 节点应放行: $cls"
            )
        }
    }

    @Test
    fun `PaymentPageParser严格拦截外卖电商理财视频与Mochi自身界面`() {
        val now = ts(2026, 12, 29, 14, 0)

        // 1) 外卖菜单
        val menuNodes = listOf(
            node("招牌黄焖鸡米饭", 200), node("月售 1200", 248), node("¥24.90", 200, left = 740),
            node("秘制烤肉拌饭", 340), node("选规格", 388), node("¥19.80", 340, left = 740),
            node("起送 ¥20", 900), node("配送费 ¥3.00", 900, left = 360), node("去结算", 900, left = 740)
        )
        assertEquals(PageAutoResult.None, PaymentPageParser.parse(menuNodes, "WECHAT", now))
        assertFalse(PaymentPageParser.isNearMissCandidate(menuNodes))

        // 2) 电商待付款订单页（含「商品」和「订单号」但无真实账单详情强字段且含待付款）
        val pendingOrderNodes = listOf(
            node("等待买家付款", 180),
            node("商品", 280), node("蓝牙降噪耳机", 280, left = 400),
            node("订单号", 360), node("TB2026122914001234", 360, left = 400),
            node("¥299.00", 460, left = 720),
            node("去付款", 900, left = 680)
        )
        assertEquals(PageAutoResult.None, PaymentPageParser.parse(pendingOrderNodes, "ALIPAY", now))

        // 2B) 无反证词但仅含「商品」+「订单号」的订单预览页也不能命中 BILL_DETAIL_PAGE
        val weakOrderPreviewNodes = listOf(
            node("订单预览", 180),
            node("商品", 280), node("无线鼠标", 280, left = 400),
            node("订单号", 360), node("99887766554433", 360, left = 400),
            node("¥89.00", 460, left = 720)
        )
        assertEquals(PageAutoResult.None, PaymentPageParser.parse(weakOrderPreviewNodes, "WECHAT", now))

        // 3) 基金理财页
        val fundNodes = listOf(
            node("某稳健债券基金", 200),
            node("七日年化", 300), node("2.35%", 300, left = 680),
            node("单位净值", 380), node("1.2456", 380, left = 680),
            node("近一年涨跌幅", 460), node("+3.45%", 460, left = 680),
            node("100.00", 560, left = 200), node("500.00", 560, left = 640)
        )
        assertEquals(PageAutoResult.None, PaymentPageParser.parse(fundNodes, "ALIPAY", now))

        // 4) B站视频页
        val videoNodes = listOf(
            node("Kotlin协程实战教程", 200),
            node("播放 12万", 260), node("点赞 5200", 260, left = 360), node("投币 1800", 260, left = 680),
            node("发弹幕", 880),
            node("¥15.00", 600, left = 180), node("¥30.00", 600, left = 580)
        )
        assertEquals(PageAutoResult.None, PaymentPageParser.parse(videoNodes, "WECHAT", now))

        // 5) Mochi 自身首页
        val mochiHomeNodes = listOf(
            node("Mochi 记账", 100),
            node("本月净支出", 220),
            node("¥1,234.56", 280, left = 300),
            node("再省一点点就够啦", 380),
            node("瑞幸咖啡", 520), node("-28.50", 520, left = 740),
            node("滴滴出行", 640), node("-42.00", 640, left = 740),
            node("左滑账单可改分类", 920)
        )
        assertEquals(PageAutoResult.None, PaymentPageParser.parse(mochiHomeNodes, "WECHAT", now))

        // 6) 纯无时间戳无账单特征的价格表不构成 BillListItems
        val priceListNodes = listOf(
            node("拿铁", 200), node("¥28.00", 200, left = 740),
            node("美式", 300), node("¥22.00", 300, left = 740),
            node("卡布奇诺", 400), node("¥30.00", 400, left = 740)
        )
        assertEquals(PageAutoResult.None, PaymentPageParser.parse(priceListNodes, "WECHAT", now))
        assertTrue(ScreenBillParser.parseScreen(priceListNodes, "WECHAT", now, requireTimestamp = true).isEmpty())
    }

    @Test
    fun `真实微信支付成功页提现页与微信支付宝账单详情页仍正常识别`() {
        val now = ts(2026, 12, 29, 14, 30)

        // 1) 微信支付成功页
        val wxPayNodes = listOf(
            node("支付成功", 260, left = 360, width = 320),
            node("瑞幸咖啡(南山店)", 340, left = 280, width = 480),
            node("¥18.50", 420, left = 360, height = 84, width = 320),
            node("支付方式", 540, left = 60, width = 200),
            node("零钱", 540, left = 760, width = 180),
            node("完成", 900, left = 400, width = 240)
        )
        val wxPayRes = PaymentPageParser.parse(wxPayNodes, "WECHAT", now)
        assertTrue(wxPayRes is PageAutoResult.PaymentSuccess)
        val wxPay = wxPayRes as PageAutoResult.PaymentSuccess
        assertEquals("PAY_SUCCESS_PAGE", wxPay.pageType)
        assertEquals(1850L, wxPay.item.amountCents)
        assertEquals(ParsedKind.EXPENSE, wxPay.item.kind)

        // 2) 微信零钱提现页
        val wxWdNodes = listOf(
            node("零钱提现申请已提交", 220, left = 240, width = 560),
            node("提现金额", 360, left = 60, width = 220),
            node("¥200.00", 360, left = 720, width = 240),
            node("服务费", 430, left = 60, width = 200),
            node("¥0.20", 430, left = 740, width = 220),
            node("到账银行卡", 500, left = 60, width = 240),
            node("招商银行(3668)", 500, left = 620, width = 340),
            node("完成", 900, left = 420, width = 240)
        )
        val wxWdRes = PaymentPageParser.parse(wxWdNodes, "WECHAT", now)
        assertTrue(wxWdRes is PageAutoResult.PaymentSuccess)
        val wxWd = wxWdRes as PageAutoResult.PaymentSuccess
        assertEquals("WITHDRAWAL_PAGE", wxWd.pageType)
        assertEquals(20000L, wxWd.item.amountCents)
        assertEquals("零钱提现", wxWd.item.merchant)

        // 3) 微信账单详情页
        val wxDetailNodes = listOf(
            node("账单详情", 90, left = 420, width = 240),
            node("喜茶(万象城店)", 240, left = 280, width = 480),
            node("-32.00", 320, left = 360, height = 88, width = 360),
            node("当前状态", 470, left = 60, width = 200),
            node("支付成功", 470, left = 720, width = 220),
            node("支付时间", 540, left = 60, width = 200),
            node("2026年12月29日 14:10:05", 540, left = 500, width = 460),
            node("交易单号", 610, left = 60, width = 200),
            node("420000998877665544332211", 610, left = 420, width = 560)
        )
        val wxDetailRes = PaymentPageParser.parse(wxDetailNodes, "WECHAT", now)
        assertTrue(wxDetailRes is PageAutoResult.PaymentSuccess)
        val wxDetail = wxDetailRes as PageAutoResult.PaymentSuccess
        assertEquals("BILL_DETAIL_PAGE", wxDetail.pageType)
        assertEquals(3200L, wxDetail.item.amountCents)
        assertEquals("420000998877665544332211", wxDetail.item.realOrderNo)

        // 4) 支付宝账单详情页
        val aliDetailNodes = listOf(
            node("账单详情", 90, left = 420, width = 240),
            node("盒马鲜生", 240, left = 340, width = 360),
            node("-128.40", 320, left = 340, height = 88, width = 380),
            node("当前状态", 470, left = 60, width = 200),
            node("交易成功", 470, left = 720, width = 220),
            node("付款方式", 540, left = 60, width = 200),
            node("花呗", 540, left = 760, width = 180),
            node("支付时间", 610, left = 60, width = 200),
            node("2026-12-29 14:15:00", 610, left = 520, width = 440),
            node("订单号", 680, left = 60, width = 200),
            node("202612292200148877665544", 680, left = 420, width = 560)
        )
        val aliDetailRes = PaymentPageParser.parse(aliDetailNodes, "ALIPAY", now)
        assertTrue(aliDetailRes is PageAutoResult.PaymentSuccess)
        val aliDetail = aliDetailRes as PageAutoResult.PaymentSuccess
        assertEquals("BILL_DETAIL_PAGE", aliDetail.pageType)
        assertEquals(12840L, aliDetail.item.amountCents)
        assertEquals("202612292200148877665544", aliDetail.item.realOrderNo)
    }
}
