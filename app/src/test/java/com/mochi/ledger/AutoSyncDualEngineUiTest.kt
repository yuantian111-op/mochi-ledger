package com.mochi.ledger

import com.mochi.ledger.domain.model.PKG_ALIPAY
import com.mochi.ledger.domain.model.PKG_WECHAT
import com.mochi.ledger.ui.screens.DualEngineAction
import com.mochi.ledger.ui.screens.DualEnginePanelLogic
import com.mochi.ledger.ui.screens.SANDBOX_PRESETS
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class AutoSyncDualEngineUiTest {

    @Test
    fun `DualEnginePanelLogic覆盖未启用组件与待系统开启与双引擎运行中全部状态`() {
        val disabled = DualEnginePanelLogic.resolve(
            auxComponentEnabled = false,
            auxServiceEnabled = false
        )
        assertEquals("未启用（默认关闭）", disabled.statusBadge)
        assertFalse(disabled.isRunning)
        assertFalse(disabled.isPendingSystem)
        assertEquals("启用辅助组件并前往无障碍设置", disabled.primaryButtonLabel)
        assertEquals(DualEngineAction.ENABLE_AND_OPEN_ACCESSIBILITY, disabled.primaryAction)
        assertNull(disabled.secondaryButtonLabel)

        val disabledEvenIfFlagTrue = DualEnginePanelLogic.resolve(
            auxComponentEnabled = false,
            auxServiceEnabled = true
        )
        assertEquals("未启用（默认关闭）", disabledEvenIfFlagTrue.statusBadge)
        assertEquals(DualEngineAction.ENABLE_AND_OPEN_ACCESSIBILITY, disabledEvenIfFlagTrue.primaryAction)
        assertNull(disabledEvenIfFlagTrue.secondaryButtonLabel)

        val pending = DualEnginePanelLogic.resolve(
            auxComponentEnabled = true,
            auxServiceEnabled = false
        )
        assertEquals("待系统开启", pending.statusBadge)
        assertFalse(pending.isRunning)
        assertTrue(pending.isPendingSystem)
        assertEquals("前往系统无障碍设置开启", pending.primaryButtonLabel)
        assertEquals(DualEngineAction.OPEN_ACCESSIBILITY_SETTINGS, pending.primaryAction)
        assertEquals("停用辅助组件", pending.secondaryButtonLabel)

        val running = DualEnginePanelLogic.resolve(
            auxComponentEnabled = true,
            auxServiceEnabled = true
        )
        assertEquals("双引擎运行中", running.statusBadge)
        assertTrue(running.isRunning)
        assertFalse(running.isPendingSystem)
        assertEquals("管理无障碍设置", running.primaryButtonLabel)
        assertEquals(DualEngineAction.MANAGE_ACCESSIBILITY_SETTINGS, running.primaryAction)
        assertEquals("停用辅助组件", running.secondaryButtonLabel)
    }

    @Test
    fun `SANDBOX_PRESETS非空且覆盖微信与支付宝典型消费和收款场景`() {
        assertTrue(SANDBOX_PRESETS.isNotEmpty())

        val labels = SANDBOX_PRESETS.map { it.label }.toSet()
        assertTrue("微信消费（无元）" in labels)
        assertTrue("支付宝花呗+积分" in labels)
        assertTrue("含收款方支出" in labels)
        assertTrue("微信收款" in labels)

        val pkgs = SANDBOX_PRESETS.map { it.packageName }.toSet()
        assertTrue(PKG_WECHAT in pkgs)
        assertTrue(PKG_ALIPAY in pkgs)

        for (preset in SANDBOX_PRESETS) {
            assertTrue(preset.label.isNotBlank(), "预设名称不能为空")
            assertTrue(preset.packageName.isNotBlank(), "预设包名不能为空")
            assertTrue(preset.title.isNotBlank(), "预设标题不能为空: ${preset.label}")
            assertTrue(preset.body.isNotBlank(), "预设正文不能为空: ${preset.label}")
        }
    }
}
