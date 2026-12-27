package com.mochi.ledger

import com.mochi.ledger.capture.CaptureDropReason
import com.mochi.ledger.capture.DiagnosticCheckItem
import com.mochi.ledger.capture.DiagnosticSeverity
import com.mochi.ledger.domain.model.PKG_ALIPAY
import com.mochi.ledger.domain.model.PKG_WECHAT
import com.mochi.ledger.ui.screens.DiagnosticUiFormatter
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.time.LocalDateTime
import java.time.ZoneId

class DiagnosticUiLogicTest {

    @Test
    fun `健康统计正确汇总 PASS WARN FAIL 数量并生成对应结论摘要`() {
        val empty = DiagnosticUiFormatter.summarizeChecks(emptyList())
        assertEquals(0, empty.passCount)
        assertEquals(0, empty.warnCount)
        assertEquals(0, empty.failCount)
        assertTrue(empty.headline.contains("刷新"))

        val allPass = DiagnosticUiFormatter.summarizeChecks(
            listOf(
                DiagnosticCheckItem("a", "权限", "已开启", DiagnosticSeverity.PASS, "ok"),
                DiagnosticCheckItem("b", "电池", "无限制", DiagnosticSeverity.PASS, "ok")
            )
        )
        assertEquals(2, allPass.passCount)
        assertEquals(0, allPass.warnCount)
        assertEquals(0, allPass.failCount)
        assertTrue(allPass.headline.contains("全部 2 项体检均正常"))

        val withWarn = DiagnosticUiFormatter.summarizeChecks(
            listOf(
                DiagnosticCheckItem("a", "权限", "已开启", DiagnosticSeverity.PASS, "ok"),
                DiagnosticCheckItem("b", "电池", "受限", DiagnosticSeverity.WARN, "warn")
            )
        )
        assertEquals(1, withWarn.passCount)
        assertEquals(1, withWarn.warnCount)
        assertEquals(0, withWarn.failCount)
        assertTrue(withWarn.headline.contains("1 项风险提示"))

        val withFail = DiagnosticUiFormatter.summarizeChecks(
            listOf(
                DiagnosticCheckItem("a", "权限", "未开启", DiagnosticSeverity.FAIL, "fail"),
                DiagnosticCheckItem("b", "电池", "受限", DiagnosticSeverity.WARN, "warn"),
                DiagnosticCheckItem("c", "版本", "正常", DiagnosticSeverity.PASS, "ok")
            )
        )
        assertEquals(1, withFail.passCount)
        assertEquals(1, withFail.warnCount)
        assertEquals(1, withFail.failCount)
        assertTrue(withFail.headline.contains("1 项阻塞问题"))
        assertTrue(withFail.headline.contains("1 项警告"))
    }

    @Test
    fun `时间戳格式化兼容零值负值与上海时区精确输出`() {
        assertEquals("暂无记录", DiagnosticUiFormatter.formatTimestamp(0L))
        assertEquals("未收到", DiagnosticUiFormatter.formatTimestamp(-100L, emptyText = "未收到"))
        assertEquals("--:--:--", DiagnosticUiFormatter.formatTimeOnly(0L))

        val ts = LocalDateTime.of(2026, 4, 15, 9, 5, 3)
            .atZone(ZoneId.of("Asia/Shanghai"))
            .toInstant()
            .toEpochMilli()

        assertEquals("04-15 09:05:03", DiagnosticUiFormatter.formatTimestamp(ts))
        assertEquals("09:05:03", DiagnosticUiFormatter.formatTimeOnly(ts))
    }

    @Test
    fun `CaptureDropReason 全枚举均映射为非空中文标签且覆盖 EMPTY_CONTENT`() {
        val labels = CaptureDropReason.entries.associateWith { DiagnosticUiFormatter.dropReasonLabel(it) }
        assertEquals(CaptureDropReason.entries.size, labels.size)
        labels.forEach { (reason, label) ->
            assertTrue(label.isNotBlank(), "reason $reason 应有非空标签")
        }
        assertEquals("无正文", labels[CaptureDropReason.EMPTY_CONTENT])
        assertEquals("已新增", labels[CaptureDropReason.PARSED_NEW])
        assertEquals("处理异常", labels[CaptureDropReason.EXCEPTION])
    }

    @Test
    fun `包名展示格式化区分微信支付宝与其他应用`() {
        assertEquals("微信 ($PKG_WECHAT)", DiagnosticUiFormatter.formatPackageDisplay(PKG_WECHAT))
        assertEquals("支付宝 ($PKG_ALIPAY)", DiagnosticUiFormatter.formatPackageDisplay(PKG_ALIPAY))
        assertEquals("com.cmbchina.pb", DiagnosticUiFormatter.formatPackageDisplay("com.cmbchina.pb"))
    }
}
