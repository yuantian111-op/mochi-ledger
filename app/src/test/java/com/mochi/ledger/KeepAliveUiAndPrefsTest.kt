package com.mochi.ledger

import com.mochi.ledger.capture.ListenerStatus
import com.mochi.ledger.data.prefs.UserSettings
import com.mochi.ledger.ui.screens.KeepAlivePanelLogic
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class KeepAliveUiAndPrefsTest {

    @Test
    fun `UserSettings默认开启前台保活守护通知`() {
        val defaults = UserSettings()
        assertTrue(defaults.keepAliveForegroundEnabled)
    }

    @Test
    fun `守护状态文案推导覆盖权限未开与运行态与省电受限组合`() {
        val noPerm = KeepAlivePanelLogic.resolveKeepAliveStatus(
            permissionGranted = false,
            componentEnabled = true,
            serviceRunning = false,
            keepAlivePrefEnabled = true,
            ignoringBatteryOptimizations = true
        )
        assertFalse(noPerm.isHealthy)
        assertTrue(noPerm.label.contains("未就绪"))

        val disabledComp = KeepAlivePanelLogic.resolveKeepAliveStatus(
            permissionGranted = true,
            componentEnabled = false,
            serviceRunning = true,
            keepAlivePrefEnabled = true,
            ignoringBatteryOptimizations = true
        )
        assertFalse(disabledComp.isHealthy)

        val runningHealthy = KeepAlivePanelLogic.resolveKeepAliveStatus(
            permissionGranted = true,
            componentEnabled = true,
            serviceRunning = true,
            keepAlivePrefEnabled = true,
            ignoringBatteryOptimizations = true
        )
        assertTrue(runningHealthy.isHealthy)
        assertEquals("守护运行中", runningHealthy.label)

        val runningRestricted = KeepAlivePanelLogic.resolveKeepAliveStatus(
            permissionGranted = true,
            componentEnabled = true,
            serviceRunning = true,
            keepAlivePrefEnabled = true,
            ignoringBatteryOptimizations = false
        )
        assertFalse(runningRestricted.isHealthy)
        assertTrue(runningRestricted.label.contains("受省电限制"))

        val watchdogOnlyHealthy = KeepAlivePanelLogic.resolveKeepAliveStatus(
            permissionGranted = true,
            componentEnabled = true,
            serviceRunning = false,
            keepAlivePrefEnabled = false,
            ignoringBatteryOptimizations = true
        )
        assertTrue(watchdogOnlyHealthy.isHealthy)
        assertEquals("已开启周期看门狗", watchdogOnlyHealthy.label)

        val restrictedWatchdog = KeepAlivePanelLogic.resolveKeepAliveStatus(
            permissionGranted = true,
            componentEnabled = true,
            serviceRunning = false,
            keepAlivePrefEnabled = true,
            ignoringBatteryOptimizations = false
        )
        assertFalse(restrictedWatchdog.isHealthy)
        assertTrue(restrictedWatchdog.label.contains("受省电限制"))

        val pendingWake = KeepAlivePanelLogic.resolveKeepAliveStatus(
            permissionGranted = true,
            componentEnabled = true,
            serviceRunning = false,
            keepAlivePrefEnabled = true,
            ignoringBatteryOptimizations = true
        )
        assertFalse(pendingWake.isHealthy)
        assertTrue(pendingWake.label.contains("待唤醒"))
    }

    @Test
    fun `ROM自启动候选表覆盖主流国产厂商且包名类名非空合法`() {
        val targets = KeepAlivePanelLogic.romAutoStartTargets()
        assertTrue(targets.isNotEmpty())

        val vendors = targets.map { it.vendor }.toSet()
        assertTrue("MIUI" in vendors)
        assertTrue("HarmonyOS" in vendors)
        assertTrue("ColorOS" in vendors)
        assertTrue("OriginOS" in vendors)

        val packages = targets.map { it.packageName }.toSet()
        assertTrue("com.miui.securitycenter" in packages)
        assertTrue("com.huawei.systemmanager" in packages)
        assertTrue("com.coloros.safecenter" in packages)
        assertTrue("com.oplus.safecenter" in packages)
        assertTrue("com.iqoo.secure" in packages)

        for (target in targets) {
            assertTrue(target.vendor.isNotBlank(), "vendor 不能为空")
            assertTrue(target.packageName.isNotBlank() && '.' in target.packageName, "非法包名: ${target.packageName}")
            assertTrue(target.className.isNotBlank() && '.' in target.className, "非法类名: ${target.className}")
        }
    }

    @Test
    fun `isCriticalListenerError区分重连进度提示与真正异常`() {
        assertFalse(KeepAlivePanelLogic.isCriticalListenerError(ListenerStatus.FIRST, null))
        assertFalse(KeepAlivePanelLogic.isCriticalListenerError(ListenerStatus.SECOND, "   "))

        assertFalse(KeepAlivePanelLogic.isCriticalListenerError(ListenerStatus.FIRST, "已自动刷新监听组件并请求重连"))
        assertFalse(KeepAlivePanelLogic.isCriticalListenerError(ListenerStatus.SECOND, "已向系统重新请求绑定，等待回调"))

        assertTrue(KeepAlivePanelLogic.isCriticalListenerError(ListenerStatus.FIRST, "组件恢复失败：SecurityException"))
        assertTrue(KeepAlivePanelLogic.isCriticalListenerError(ListenerStatus.SECOND, "系统拒绝重连请求：SecurityException"))
        assertTrue(KeepAlivePanelLogic.isCriticalListenerError(ListenerStatus.SECOND, "后台受限导致无法绑定"))
        assertTrue(KeepAlivePanelLogic.isCriticalListenerError(ListenerStatus.SECOND, "等待系统绑定超时"))

        assertTrue(KeepAlivePanelLogic.isCriticalListenerError(ListenerStatus.TIMEOUT, "系统未回调绑定，可能是受限设置或后台省电拦截"))
        assertTrue(KeepAlivePanelLogic.isCriticalListenerError(ListenerStatus.TIMEOUT, "已向系统重新请求绑定，等待回调"))
        assertTrue(KeepAlivePanelLogic.isCriticalListenerError(ListenerStatus.REJECTED, "系统拒绝重连请求"))
    }
}
