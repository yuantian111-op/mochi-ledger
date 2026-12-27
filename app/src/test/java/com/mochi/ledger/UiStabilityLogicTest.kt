package com.mochi.ledger

import com.mochi.ledger.capture.DiagnosticSeverity
import com.mochi.ledger.capture.StabilityMetricsSnapshot
import com.mochi.ledger.domain.model.CategoryModel
import com.mochi.ledger.domain.model.TxType
import com.mochi.ledger.ui.quick.filterQuickCategories
import com.mochi.ledger.ui.screens.DiagnosticUiFormatter
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class UiStabilityLogicTest {

    @Test
    fun `formatStorageSize 友好格式化零值 字节 KB MB 与 GB`() {
        assertEquals("0 B", DiagnosticUiFormatter.formatStorageSize(-10L))
        assertEquals("0 B", DiagnosticUiFormatter.formatStorageSize(0L))
        assertEquals("512 B", DiagnosticUiFormatter.formatStorageSize(512L))
        assertEquals("1 KB", DiagnosticUiFormatter.formatStorageSize(1024L))
        assertEquals("128 KB", DiagnosticUiFormatter.formatStorageSize(128L * 1024L))
        assertEquals("2.4 MB", DiagnosticUiFormatter.formatStorageSize((2.4 * 1024 * 1024).toLong()))
        assertEquals("1.00 GB", DiagnosticUiFormatter.formatStorageSize(1024L * 1024L * 1024L))
    }

    @Test
    fun `filterQuickCategories 根据交易类型匹配收入或支出并过滤禁用项且按 sortOrder 排序`() {
        val categories = listOf(
            CategoryModel(1L, "餐饮", TxType.EXPENSE, "food", "#3BA99C", sortOrder = 2, enabled = true),
            CategoryModel(2L, "购物", TxType.EXPENSE, "shop", "#3BA99C", sortOrder = 1, enabled = true),
            CategoryModel(3L, "停用支出", TxType.EXPENSE, "other", "#3BA99C", sortOrder = 0, enabled = false),
            CategoryModel(10L, "工资", TxType.INCOME, "salary", "#3BA99C", sortOrder = 2, enabled = true),
            CategoryModel(11L, "奖金", TxType.INCOME, "bonus", "#3BA99C", sortOrder = 1, enabled = true),
            CategoryModel(12L, "停用收入", TxType.INCOME, "other", "#3BA99C", sortOrder = 0, enabled = false)
        )

        val incomeFiltered = filterQuickCategories(categories, TxType.INCOME)
        assertEquals(listOf(11L, 10L), incomeFiltered.map { it.id })
        assertTrue(incomeFiltered.all { it.type == TxType.INCOME && it.enabled })

        val expenseFiltered = filterQuickCategories(categories, TxType.EXPENSE)
        assertEquals(listOf(2L, 1L), expenseFiltered.map { it.id })
        assertTrue(expenseFiltered.all { it.type == TxType.EXPENSE && it.enabled })

        val nullTypeFallback = filterQuickCategories(categories, null)
        assertEquals(listOf(2L, 1L), nullTypeFallback.map { it.id })
    }

    @Test
    fun `summarizeStability 按异常次数 保活受限与可清理日志判定健康级别与摘要`() {
        val healthy = DiagnosticUiFormatter.summarizeStability(
            StabilityMetricsSnapshot(
                dbSizeBytes = 128L * 1024L,
                rawEventCount = 42,
                prunableIgnoreRawCount = 0,
                bgExceptionCount = 0,
                keepAliveBlockedCount = 0
            )
        )
        assertEquals(DiagnosticSeverity.PASS, healthy.severity)
        assertEquals("健康", healthy.badgeText)

        val prunableOnly = DiagnosticUiFormatter.summarizeStability(
            StabilityMetricsSnapshot(prunableIgnoreRawCount = 15)
        )
        assertEquals(DiagnosticSeverity.WARN, prunableOnly.severity)
        assertEquals("可清理", prunableOnly.badgeText)
        assertTrue(prunableOnly.headline.contains("15"))

        val blockedOnly = DiagnosticUiFormatter.summarizeStability(
            StabilityMetricsSnapshot(keepAliveBlockedCount = 3)
        )
        assertEquals(DiagnosticSeverity.WARN, blockedOnly.severity)
        assertEquals("待优化", blockedOnly.badgeText)
        assertTrue(blockedOnly.headline.contains("3"))

        val blockedAndPrunable = DiagnosticUiFormatter.summarizeStability(
            StabilityMetricsSnapshot(keepAliveBlockedCount = 2, prunableIgnoreRawCount = 9)
        )
        assertEquals(DiagnosticSeverity.WARN, blockedAndPrunable.severity)
        assertTrue(blockedAndPrunable.headline.contains("2"))
        assertTrue(blockedAndPrunable.headline.contains("9"))

        val withBgExceptions = DiagnosticUiFormatter.summarizeStability(
            StabilityMetricsSnapshot(
                bgExceptionCount = 4,
                keepAliveBlockedCount = 2,
                prunableIgnoreRawCount = 9
            )
        )
        assertEquals(DiagnosticSeverity.FAIL, withBgExceptions.severity)
        assertEquals("有异常", withBgExceptions.badgeText)
        assertTrue(withBgExceptions.headline.contains("4"))
    }
}
