package com.mochi.ledger

import com.mochi.ledger.ui.screens.DiagnosticUiFormatter
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

class AccessibilityDiagnosticUiTest {

    @Test
    fun `accessibilityPageTypeLabel covers all known page types and blank fallback`() {
        assertEquals("支付成功页", DiagnosticUiFormatter.accessibilityPageTypeLabel("PAY_SUCCESS_PAGE"))
        assertEquals("支付成功页(OCR)", DiagnosticUiFormatter.accessibilityPageTypeLabel("PAY_SUCCESS_PAGE_OCR"))
        assertEquals("收款到账页", DiagnosticUiFormatter.accessibilityPageTypeLabel("COLLECT_PAGE"))
        assertEquals("收款到账页(OCR)", DiagnosticUiFormatter.accessibilityPageTypeLabel("COLLECT_PAGE_OCR"))
        assertEquals("提现/互转页", DiagnosticUiFormatter.accessibilityPageTypeLabel("WITHDRAWAL_PAGE"))
        assertEquals("提现/互转页(OCR)", DiagnosticUiFormatter.accessibilityPageTypeLabel("WITHDRAWAL_PAGE_OCR"))
        assertEquals("账单详情页", DiagnosticUiFormatter.accessibilityPageTypeLabel("BILL_DETAIL_PAGE"))
        assertEquals("账单详情页(OCR)", DiagnosticUiFormatter.accessibilityPageTypeLabel("BILL_DETAIL_PAGE_OCR"))
        assertEquals("账单列表顺路抓", DiagnosticUiFormatter.accessibilityPageTypeLabel("BILL_LIST"))
        assertEquals("疑似支付页未命中", DiagnosticUiFormatter.accessibilityPageTypeLabel("NEAR_MISS"))
        assertEquals("疑似支付页未命中(OCR)", DiagnosticUiFormatter.accessibilityPageTypeLabel("NEAR_MISS_OCR"))
        assertEquals("采集异常", DiagnosticUiFormatter.accessibilityPageTypeLabel("ERROR"))

        assertEquals("CUSTOM_UNKNOWN_PAGE", DiagnosticUiFormatter.accessibilityPageTypeLabel("CUSTOM_UNKNOWN_PAGE"))
        assertEquals("未知页面", DiagnosticUiFormatter.accessibilityPageTypeLabel(""))
        assertEquals("未知页面", DiagnosticUiFormatter.accessibilityPageTypeLabel("   "))
    }

    @Test
    fun `summarizeAccessibilityStatus handles disabled, component-only, and running states`() {
        assertEquals(
            "未启用（开启后可捕获微信前台付款、提现与账单详情）",
            DiagnosticUiFormatter.summarizeAccessibilityStatus(
                componentEnabled = false,
                serviceEnabled = false,
                logCount = 0
            )
        )
        assertEquals(
            "未启用（开启后可捕获微信前台付款、提现与账单详情）",
            DiagnosticUiFormatter.summarizeAccessibilityStatus(
                componentEnabled = false,
                serviceEnabled = true,
                logCount = 5
            )
        )
        assertEquals(
            "辅助组件已启，待系统无障碍开启",
            DiagnosticUiFormatter.summarizeAccessibilityStatus(
                componentEnabled = true,
                serviceEnabled = false,
                logCount = 0
            )
        )
        assertEquals(
            "辅助组件已启，待系统无障碍开启",
            DiagnosticUiFormatter.summarizeAccessibilityStatus(
                componentEnabled = true,
                serviceEnabled = false,
                logCount = 3
            )
        )
        assertEquals(
            "支付页辅助运行中 · 近期记录 0 条",
            DiagnosticUiFormatter.summarizeAccessibilityStatus(
                componentEnabled = true,
                serviceEnabled = true,
                logCount = 0
            )
        )
        assertEquals(
            "支付页辅助运行中 · 近期记录 12 条",
            DiagnosticUiFormatter.summarizeAccessibilityStatus(
                componentEnabled = true,
                serviceEnabled = true,
                logCount = 12
            )
        )
    }
}
