package com.mochi.ledger

import android.content.Context
import android.content.pm.PackageManager
import com.mochi.ledger.capture.ListenerHealthMonitor
import com.mochi.ledger.capture.ListenerHealthState
import com.mochi.ledger.capture.ListenerKeepAliveService
import com.mochi.ledger.capture.ListenerWatchdog
import com.mochi.ledger.capture.NotificationHelper
import com.mochi.ledger.capture.RecoveryTrigger
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import io.mockk.verifyOrder
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

@OptIn(ExperimentalCoroutinesApi::class)
class ListenerKeepAliveAndWatchdogTest {

    @Test
    fun `shouldAutoToggleComponent respects cooldown boundaries`() {
        val cooldown = ListenerHealthMonitor.AUTO_TOGGLE_COOLDOWN_MS
        assertEquals(10L * 60_000L, cooldown)

        // 首次从未执行过自动 toggle -> 允许
        assertTrue(ListenerHealthMonitor.shouldAutoToggleComponent(lastAutoToggleAtMs = 0L, nowMs = 1_000L))
        assertTrue(ListenerHealthMonitor.shouldAutoToggleComponent(lastAutoToggleAtMs = -1L, nowMs = 1_000L))

        val lastAt = 1_700_000_000_000L
        // 冷却期内拒绝
        assertFalse(ListenerHealthMonitor.shouldAutoToggleComponent(lastAt, lastAt))
        assertFalse(ListenerHealthMonitor.shouldAutoToggleComponent(lastAt, lastAt + 1_000L))
        assertFalse(ListenerHealthMonitor.shouldAutoToggleComponent(lastAt, lastAt + cooldown - 1L))
        // 时钟回拨时保守拒绝，避免频繁 toggle
        assertFalse(ListenerHealthMonitor.shouldAutoToggleComponent(lastAt, lastAt - 5_000L))

        // 到达及超过冷却期允许
        assertTrue(ListenerHealthMonitor.shouldAutoToggleComponent(lastAt, lastAt + cooldown))
        assertTrue(ListenerHealthMonitor.shouldAutoToggleComponent(lastAt, lastAt + cooldown + 60_000L))

        // 自定义冷却窗口
        assertFalse(ListenerHealthMonitor.shouldAutoToggleComponent(10_000L, 14_999L, cooldownMs = 5_000L))
        assertTrue(ListenerHealthMonitor.shouldAutoToggleComponent(10_000L, 15_000L, cooldownMs = 5_000L))
    }

    @Test
    fun `shouldPreemptRetries only allows USER_MANUAL and USER_FORCE_RESET to preempt active retries`() {
        assertEquals(5, RecoveryTrigger.entries.size)

        // 非主动触发源均不得打断正在等待回调的重连任务
        assertFalse(ListenerHealthMonitor.shouldPreemptRetries(RecoveryTrigger.SYSTEM_EVENT, retriesActive = true))
        assertTrue(ListenerHealthMonitor.shouldPreemptRetries(RecoveryTrigger.SYSTEM_EVENT, retriesActive = false))
        assertFalse(ListenerHealthMonitor.shouldPreemptRetries(RecoveryTrigger.WATCHDOG, retriesActive = true))
        assertTrue(ListenerHealthMonitor.shouldPreemptRetries(RecoveryTrigger.WATCHDOG, retriesActive = false))
        assertFalse(ListenerHealthMonitor.shouldPreemptRetries(RecoveryTrigger.APP_RESUME, retriesActive = true))
        assertTrue(ListenerHealthMonitor.shouldPreemptRetries(RecoveryTrigger.APP_RESUME, retriesActive = false))

        // 仅用户主动重试/强制重置允许抢占
        assertTrue(ListenerHealthMonitor.shouldPreemptRetries(RecoveryTrigger.USER_MANUAL, retriesActive = true))
        assertTrue(ListenerHealthMonitor.shouldPreemptRetries(RecoveryTrigger.USER_MANUAL, retriesActive = false))
        assertTrue(ListenerHealthMonitor.shouldPreemptRetries(RecoveryTrigger.USER_FORCE_RESET, retriesActive = true))
        assertTrue(ListenerHealthMonitor.shouldPreemptRetries(RecoveryTrigger.USER_FORCE_RESET, retriesActive = false))
    }

    @Test
    fun `shouldThrottleBurst respects 60s cooldown and clock rollback`() {
        val cooldown = ListenerWatchdog.BURST_COOLDOWN_MS
        assertEquals(60_000L, cooldown)

        // 首次从未执行过突发恢复 -> 不节流
        assertFalse(ListenerWatchdog.shouldThrottleBurst(lastBurstAtMs = 0L, nowMs = 1_000L))
        assertFalse(ListenerWatchdog.shouldThrottleBurst(lastBurstAtMs = -1L, nowMs = 1_000L))

        val lastAt = 1_700_000_000_000L
        // 冷却期内节流
        assertTrue(ListenerWatchdog.shouldThrottleBurst(lastAt, lastAt))
        assertTrue(ListenerWatchdog.shouldThrottleBurst(lastAt, lastAt + 1_000L))
        assertTrue(ListenerWatchdog.shouldThrottleBurst(lastAt, lastAt + cooldown - 1L))
        // 时钟回拨保守节流
        assertTrue(ListenerWatchdog.shouldThrottleBurst(lastAt, lastAt - 10_000L))

        // 到达及超过冷却期放行
        assertFalse(ListenerWatchdog.shouldThrottleBurst(lastAt, lastAt + cooldown))
        assertFalse(ListenerWatchdog.shouldThrottleBurst(lastAt, lastAt + cooldown + 5_000L))

        // 自定义冷却期
        assertTrue(ListenerWatchdog.shouldThrottleBurst(10_000L, 14_999L, cooldownMs = 5_000L))
        assertFalse(ListenerWatchdog.shouldThrottleBurst(10_000L, 15_000L, cooldownMs = 5_000L))
    }

    @Test
    fun `restoreAndRefreshComponentSafely enforces toggleGapMs and always restores ENABLED`() = runTest {
        val pm = mockk<PackageManager>(relaxed = true)
        val ctx = mockk<Context>(relaxed = true)
        every { ctx.packageManager } returns pm
        every { ctx.packageName } returns "com.mochi.ledger"
        every { pm.getComponentEnabledSetting(any()) } returns PackageManager.COMPONENT_ENABLED_STATE_ENABLED

        var disabledAt = -1L
        var enabledAt = -1L
        every {
            pm.setComponentEnabledSetting(any(), PackageManager.COMPONENT_ENABLED_STATE_DISABLED, any())
        } answers {
            disabledAt = currentTime
        }
        every {
            pm.setComponentEnabledSetting(any(), PackageManager.COMPONENT_ENABLED_STATE_ENABLED, any())
        } answers {
            enabledAt = currentTime
        }

        val (ok, err) = ListenerHealthMonitor.restoreAndRefreshComponentSafely(
            ctx,
            forceToggle = true,
            toggleGapMs = 700L
        )
        assertTrue(ok)
        assertNull(err)
        assertEquals(700L, enabledAt - disabledAt)
        verifyOrder {
            pm.setComponentEnabledSetting(any(), PackageManager.COMPONENT_ENABLED_STATE_DISABLED, PackageManager.DONT_KILL_APP)
            pm.setComponentEnabledSetting(any(), PackageManager.COMPONENT_ENABLED_STATE_ENABLED, PackageManager.DONT_KILL_APP)
        }

        // forceToggle = false 且已 ENABLED 时不做任何修改
        val pmNoop = mockk<PackageManager>(relaxed = true)
        val ctxNoop = mockk<Context>(relaxed = true)
        every { ctxNoop.packageManager } returns pmNoop
        every { ctxNoop.packageName } returns "com.mochi.ledger"
        every { pmNoop.getComponentEnabledSetting(any()) } returns PackageManager.COMPONENT_ENABLED_STATE_ENABLED
        val (okNoop, errNoop) = ListenerHealthMonitor.restoreAndRefreshComponentSafely(ctxNoop, forceToggle = false)
        assertTrue(okNoop)
        assertNull(errNoop)
        verify(exactly = 0) { pmNoop.setComponentEnabledSetting(any(), any(), any()) }

        // forceToggle = false 且组件真处于 DISABLED 时仅单向恢复 ENABLED
        val pmDisabled = mockk<PackageManager>(relaxed = true)
        val ctxDisabled = mockk<Context>(relaxed = true)
        every { ctxDisabled.packageManager } returns pmDisabled
        every { ctxDisabled.packageName } returns "com.mochi.ledger"
        every { pmDisabled.getComponentEnabledSetting(any()) } returns PackageManager.COMPONENT_ENABLED_STATE_DISABLED
        val (okRestore, errRestore) = ListenerHealthMonitor.restoreAndRefreshComponentSafely(ctxDisabled, forceToggle = false)
        assertTrue(okRestore)
        assertNull(errRestore)
        verify(exactly = 0) { pmDisabled.setComponentEnabledSetting(any(), PackageManager.COMPONENT_ENABLED_STATE_DISABLED, any()) }
        verify(exactly = 1) { pmDisabled.setComponentEnabledSetting(any(), PackageManager.COMPONENT_ENABLED_STATE_ENABLED, PackageManager.DONT_KILL_APP) }

        // 若 DISABLED 抛异常，finally 中仍恢复 ENABLED
        val pmFail = mockk<PackageManager>(relaxed = true)
        val ctxFail = mockk<Context>(relaxed = true)
        every { ctxFail.packageManager } returns pmFail
        every { ctxFail.packageName } returns "com.mochi.ledger"
        every { pmFail.getComponentEnabledSetting(any()) } returns PackageManager.COMPONENT_ENABLED_STATE_ENABLED
        every {
            pmFail.setComponentEnabledSetting(any(), PackageManager.COMPONENT_ENABLED_STATE_DISABLED, any())
        } throws SecurityException("mock denied")
        val (okFail, errFail) = ListenerHealthMonitor.restoreAndRefreshComponentSafely(ctxFail, forceToggle = true)
        assertFalse(okFail)
        assertNotNull(errFail)
        verify(exactly = 1) { pmFail.setComponentEnabledSetting(any(), PackageManager.COMPONENT_ENABLED_STATE_ENABLED, PackageManager.DONT_KILL_APP) }

        // 若在 toggleGapMs 等待期间被取消，finally 中仍恢复 ENABLED 且不吞掉取消异常
        val pmCancel = mockk<PackageManager>(relaxed = true)
        val ctxCancel = mockk<Context>(relaxed = true)
        every { ctxCancel.packageManager } returns pmCancel
        every { ctxCancel.packageName } returns "com.mochi.ledger"
        every { pmCancel.getComponentEnabledSetting(any()) } returns PackageManager.COMPONENT_ENABLED_STATE_ENABLED
        var sawCancellation = false
        val job = launch {
            try {
                ListenerHealthMonitor.restoreAndRefreshComponentSafely(ctxCancel, forceToggle = true, toggleGapMs = 700L)
            } catch (_: CancellationException) {
                sawCancellation = true
            }
        }
        runCurrent()
        advanceTimeBy(300L)
        job.cancel()
        runCurrent()
        assertTrue(sawCancellation)
        verify(exactly = 1) { pmCancel.setComponentEnabledSetting(any(), PackageManager.COMPONENT_ENABLED_STATE_DISABLED, PackageManager.DONT_KILL_APP) }
        verify(exactly = 1) { pmCancel.setComponentEnabledSetting(any(), PackageManager.COMPONENT_ENABLED_STATE_ENABLED, PackageManager.DONT_KILL_APP) }
    }

    @Test
    fun `ListenerKeepAliveService shouldAllowStart enforces idempotency and background safety`() {
        // 关闭或无权限 -> 拒绝
        assertFalse(ListenerKeepAliveService.shouldAllowStart(enabled = false, permissionGranted = true, isAlreadyRunning = false, fromForeground = true, ignoringBatteryOptimizations = true))
        assertFalse(ListenerKeepAliveService.shouldAllowStart(enabled = true, permissionGranted = false, isAlreadyRunning = false, fromForeground = true, ignoringBatteryOptimizations = true))

        // 已在运行 -> 拒绝（幂等，不再重复 startForegroundService）
        assertFalse(ListenerKeepAliveService.shouldAllowStart(enabled = true, permissionGranted = true, isAlreadyRunning = true, fromForeground = true, ignoringBatteryOptimizations = true))
        assertFalse(ListenerKeepAliveService.shouldAllowStart(enabled = true, permissionGranted = true, isAlreadyRunning = true, fromForeground = false, ignoringBatteryOptimizations = true))

        // 后台且未加入电池优化白名单 -> 拒绝（防止 Android 12+ ForegroundServiceStartNotAllowedException）
        assertFalse(ListenerKeepAliveService.shouldAllowStart(enabled = true, permissionGranted = true, isAlreadyRunning = false, fromForeground = false, ignoringBatteryOptimizations = false))

        // 前台启动或已忽略电池优化 -> 允许
        assertTrue(ListenerKeepAliveService.shouldAllowStart(enabled = true, permissionGranted = true, isAlreadyRunning = false, fromForeground = true, ignoringBatteryOptimizations = false))
        assertTrue(ListenerKeepAliveService.shouldAllowStart(enabled = true, permissionGranted = true, isAlreadyRunning = false, fromForeground = false, ignoringBatteryOptimizations = true))
        assertTrue(ListenerKeepAliveService.shouldAllowStart(enabled = true, permissionGranted = true, isAlreadyRunning = false, fromForeground = true, ignoringBatteryOptimizations = true))
    }

    @Test
    fun `ListenerHealthState defaults new fields safely`() {
        val state = ListenerHealthState()
        assertFalse(state.isSystemBound)
        assertFalse(state.isErrorCritical)
        val boundState = ListenerHealthState(permissionGranted = true, isSystemBound = true, isErrorCritical = false)
        assertTrue(boundState.isSystemBound)
        assertFalse(boundState.isErrorCritical)
        assertFalse(boundState.isLive)
    }

    @Test
    fun `ListenerWatchdog pure scheduling rules match contract`() {
        // 未授权不排程周期也不排程突发
        assertFalse(ListenerWatchdog.shouldSchedulePeriodic(permissionGranted = false, periodicAlreadyPending = false))
        assertFalse(ListenerWatchdog.shouldSchedulePeriodic(permissionGranted = false, periodicAlreadyPending = true))
        assertFalse(ListenerWatchdog.shouldScheduleBurst(permissionGranted = false))

        // 已授权且尚未注册时注册周期任务；已注册时不重复重置计时器
        assertTrue(ListenerWatchdog.shouldSchedulePeriodic(permissionGranted = true, periodicAlreadyPending = false))
        assertFalse(ListenerWatchdog.shouldSchedulePeriodic(permissionGranted = true, periodicAlreadyPending = true))
        assertTrue(ListenerWatchdog.shouldScheduleBurst(permissionGranted = true))

        // onStopJob: 周期任务不重排，单次恢复任务允许重排
        assertFalse(ListenerWatchdog.shouldRescheduleOnStop(ListenerWatchdog.JOB_ID_PERIODIC))
        assertTrue(ListenerWatchdog.shouldRescheduleOnStop(ListenerWatchdog.JOB_ID_RECOVERY_FAST))
        assertTrue(ListenerWatchdog.shouldRescheduleOnStop(ListenerWatchdog.JOB_ID_RECOVERY_FALLBACK))

        // 只有在授权有效且已连接时才在 Job 完成阶段取消突发重连
        assertTrue(ListenerWatchdog.shouldCancelBurstOnJobFinish(permissionGranted = true, connected = true))
        assertFalse(ListenerWatchdog.shouldCancelBurstOnJobFinish(permissionGranted = true, connected = false))
        assertFalse(ListenerWatchdog.shouldCancelBurstOnJobFinish(permissionGranted = false, connected = true))

        // 温和突发重连节奏与 Alarm 触发时间计算（10s / 60s, Alarm 15s）
        assertEquals(10_000L, ListenerWatchdog.FAST_MIN_LATENCY_MS)
        assertEquals(60_000L, ListenerWatchdog.FALLBACK_MIN_LATENCY_MS)
        assertEquals(15_000L, ListenerWatchdog.ALARM_DELAY_MS)
        assertEquals(25_000L, ListenerWatchdog.computeAlarmTriggerElapsedMs(10_000L))
        assertEquals(10_000L, ListenerWatchdog.computeAlarmTriggerElapsedMs(10_000L, delayMs = -500L))

        // 常量与 ID 唯一性
        val ids = setOf(
            ListenerWatchdog.JOB_ID_PERIODIC,
            ListenerWatchdog.JOB_ID_RECOVERY_FAST,
            ListenerWatchdog.JOB_ID_RECOVERY_FALLBACK
        )
        assertEquals(3, ids.size)
        assertEquals("com.mochi.ledger.ACTION_WATCHDOG_RECOVER", ListenerWatchdog.ACTION_WATCHDOG_RECOVER)
        assertEquals("listener_keep_alive", NotificationHelper.CHANNEL_KEEP_ALIVE)
        assertEquals(920009, NotificationHelper.KEEP_ALIVE_NOTIF_ID)
    }
}
