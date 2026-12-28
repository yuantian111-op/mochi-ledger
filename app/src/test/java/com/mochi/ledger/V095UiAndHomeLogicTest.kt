package com.mochi.ledger

import com.mochi.ledger.ui.screens.formatCategoryLearnToast
import com.mochi.ledger.ui.screens.formatCycleQuickStatsLine
import com.mochi.ledger.ui.screens.resolveHomeStatusCapsule
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

class V095UiAndHomeLogicTest {

    @Test
    fun `resolveHomeStatusCapsule covers all 5 engine and permission states`() {
        // 1. listenerLive && accessibilityLive -> 双引擎记账中 ›
        assertEquals(
            "双引擎记账中 ›" to true,
            resolveHomeStatusCapsule(
                listenerLive = true,
                componentEnabled = true,
                permissionGranted = true,
                accessibilityLive = true
            )
        )

        // 2. listenerLive only -> 自动记账中 ›
        assertEquals(
            "自动记账中 ›" to true,
            resolveHomeStatusCapsule(
                listenerLive = true,
                componentEnabled = true,
                permissionGranted = true,
                accessibilityLive = false
            )
        )

        // 3. !componentEnabled -> 组件已停用 › (even if accessibilityLive is true)
        assertEquals(
            "组件已停用 ›" to false,
            resolveHomeStatusCapsule(
                listenerLive = false,
                componentEnabled = false,
                permissionGranted = false,
                accessibilityLive = true
            )
        )

        // 4. permissionGranted (but listener not live, component enabled) -> 记录采样未连接 ›
        assertEquals(
            "记录采样未连接 ›" to false,
            resolveHomeStatusCapsule(
                listenerLive = false,
                componentEnabled = true,
                permissionGranted = true,
                accessibilityLive = false
            )
        )

        // 5. fallback (not live, component enabled, permission not granted) -> 开启自动记账 ›
        assertEquals(
            "开启自动记账 ›" to false,
            resolveHomeStatusCapsule(
                listenerLive = false,
                componentEnabled = true,
                permissionGranted = false,
                accessibilityLive = false
            )
        )
    }

    @Test
    fun `formatCycleQuickStatsLine formats income balance and optional excluded count`() {
        assertEquals(
            "本月收入 ¥100.00 · 结余 ¥80.00",
            formatCycleQuickStatsLine(
                incomeCents = 10_000L,
                netExpenseCents = 2_000L,
                excludedCount = 0
            )
        )

        assertEquals(
            "本月收入 ¥100.00 · 结余 ¥80.00 · 互转 2 笔",
            formatCycleQuickStatsLine(
                incomeCents = 10_000L,
                netExpenseCents = 2_000L,
                excludedCount = 2
            )
        )

        assertEquals(
            "本月收入 ¥50.00 · 结余 -¥30.00 · 互转 1 笔",
            formatCycleQuickStatsLine(
                incomeCents = 5_000L,
                netExpenseCents = 8_000L,
                excludedCount = 1
            )
        )
    }

    @Test
    fun `formatCategoryLearnToast handles learned with batch sync, learned only, and plain change`() {
        assertEquals(
            "已记住「瑞幸咖啡」→ 餐饮，并同步确认 3 笔同商户账单",
            formatCategoryLearnToast(
                catName = "餐饮",
                learnedMerchant = "瑞幸咖啡",
                batchUpdatedCount = 3
            )
        )

        assertEquals(
            "已记住「瑞幸咖啡」→ 餐饮，下次自动归类",
            formatCategoryLearnToast(
                catName = "餐饮",
                learnedMerchant = "瑞幸咖啡",
                batchUpdatedCount = 0
            )
        )

        assertEquals(
            "已修改为「日用」",
            formatCategoryLearnToast(
                catName = "日用",
                learnedMerchant = null,
                batchUpdatedCount = 0
            )
        )
    }
}
