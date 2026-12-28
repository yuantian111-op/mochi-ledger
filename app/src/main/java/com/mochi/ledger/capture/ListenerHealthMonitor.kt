package com.mochi.ledger.capture

import android.app.NotificationManager
import android.content.ComponentName
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.os.PowerManager
import android.provider.Settings
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay

/**
 * 通知监听健康状态聚合与组件恢复工具。
 * 区分系统授权、组件启用态、电池优化白名单与受限设置疑似状态，供监听服务与诊断页共用。
 */
object ListenerHealthMonitor {
    const val DEFAULT_DIAGNOSTICS_LIMIT = 20
    const val DEBUG_DIAGNOSTICS_LIMIT = 50
    const val WARNING_THROTTLE_MS = 6L * 3_600_000L
    const val GUARD_PREFS_NAME = "mochi_listener_guard"
    const val KEY_KEEP_ALIVE_ENABLED = "keep_alive_enabled"
    const val KEY_LAST_AUTO_TOGGLE_AT = "last_auto_toggle_at"
    const val AUTO_TOGGLE_COOLDOWN_MS = 10L * 60_000L
    const val DEFAULT_TOGGLE_GAP_MS = 700L

    /**
     * 仅允许用户主动触发（USER_MANUAL / USER_FORCE_RESET）抢占正在进行中的重试流程；
     * 前台恢复、系统事件、看门狗均不得打断正在等待系统回调的重连任务。
     */
    fun shouldPreemptRetries(trigger: RecoveryTrigger, retriesActive: Boolean): Boolean = when (trigger) {
        RecoveryTrigger.USER_MANUAL,
        RecoveryTrigger.USER_FORCE_RESET -> true
        RecoveryTrigger.APP_RESUME,
        RecoveryTrigger.SYSTEM_EVENT,
        RecoveryTrigger.WATCHDOG -> !retriesActive
    }

    /**
     * 3 参重载：处于 TIMEOUT / REJECTED 长休眠期时，允许 APP_RESUME / SYSTEM_EVENT / WATCHDOG
     * 立即抢占重启快速连接；仅在前 10 秒的 FIRST / SECOND 握手期保护不被打断。
     */
    fun shouldPreemptRetries(
        trigger: RecoveryTrigger,
        retriesActive: Boolean,
        retryState: RetryState
    ): Boolean = when (trigger) {
        RecoveryTrigger.USER_MANUAL,
        RecoveryTrigger.USER_FORCE_RESET -> true
        RecoveryTrigger.APP_RESUME,
        RecoveryTrigger.SYSTEM_EVENT,
        RecoveryTrigger.WATCHDOG ->
            !retriesActive || retryState == RetryState.TIMEOUT || retryState == RetryState.REJECTED
    }

    /**
     * 仅用于组件翻转冷却保护（自动 recover 路径不再调用 DISABLED -> ENABLED 翻转）。
     */
    fun shouldAutoToggleComponent(
        lastAutoToggleAtMs: Long,
        nowMs: Long,
        cooldownMs: Long = AUTO_TOGGLE_COOLDOWN_MS
    ): Boolean {
        if (lastAutoToggleAtMs <= 0L) return true
        return (nowMs - lastAutoToggleAtMs) >= cooldownMs
    }

    fun readLastAutoToggleAt(context: Context): Long = runCatching {
        context.applicationContext
            .getSharedPreferences(GUARD_PREFS_NAME, Context.MODE_PRIVATE)
            .getLong(KEY_LAST_AUTO_TOGGLE_AT, 0L)
    }.getOrDefault(0L)

    fun writeLastAutoToggleAt(context: Context, nowMs: Long) {
        runCatching {
            context.applicationContext
                .getSharedPreferences(GUARD_PREFS_NAME, Context.MODE_PRIVATE)
                .edit()
                .putLong(KEY_LAST_AUTO_TOGGLE_AT, nowMs)
                .commit()
        }
    }

    fun shouldPostDisconnectWarning(
        lastConnectedAt: Long,
        lastWarningAt: Long,
        nowMs: Long,
        stillDisconnected: Boolean
    ): Boolean {
        if (!stillDisconnected || lastConnectedAt <= 0L) return false
        return lastWarningAt <= 0L || (nowMs - lastWarningAt) >= WARNING_THROTTLE_MS
    }

    fun isListenerPermissionGranted(context: Context): Boolean {
        val expected = ComponentName(context, TxNotificationListenerService::class.java)
        if (Build.VERSION.SDK_INT >= 27) {
            val granted = runCatching {
                context.getSystemService(NotificationManager::class.java)
                    ?.isNotificationListenerAccessGranted(expected)
            }.getOrNull()
            if (granted == true) return true
        }
        return runCatching {
            val raw = Settings.Secure.getString(context.contentResolver, "enabled_notification_listeners").orEmpty()
            matchesEnabledListenerList(raw, expected.flattenToString(), expected.flattenToShortString())
        }.getOrDefault(false)
    }

    fun matchesEnabledListenerList(rawSetting: String, flatName: String, shortFlatName: String): Boolean {
        if (rawSetting.isBlank()) return false
        val flat = flatName.trim()
        val shortFlat = shortFlatName.trim()
        return rawSetting.split(':').any { entry ->
            val trimmed = entry.trim()
            trimmed.isNotEmpty() && (trimmed.equals(flat, ignoreCase = true) || trimmed.equals(shortFlat, ignoreCase = true))
        }
    }

    fun isComponentEnabled(context: Context): Boolean {
        val component = ComponentName(context, TxNotificationListenerService::class.java)
        return runCatching {
            when (context.packageManager.getComponentEnabledSetting(component)) {
                PackageManager.COMPONENT_ENABLED_STATE_DEFAULT,
                PackageManager.COMPONENT_ENABLED_STATE_ENABLED -> true
                PackageManager.COMPONENT_ENABLED_STATE_DISABLED,
                PackageManager.COMPONENT_ENABLED_STATE_DISABLED_USER,
                PackageManager.COMPONENT_ENABLED_STATE_DISABLED_UNTIL_USED -> false
                else -> true
            }
        }.getOrDefault(true)
    }

    fun isIgnoringBatteryOptimizations(context: Context): Boolean = runCatching {
        val pm = context.getSystemService(PowerManager::class.java) ?: return true
        pm.isIgnoringBatteryOptimizations(context.packageName)
    }.getOrDefault(true)

    fun restoreAndRefreshComponent(context: Context, forceToggle: Boolean = false): Pair<Boolean, String?> {
        val component = ComponentName(context, TxNotificationListenerService::class.java)
        return try {
            val pm = context.packageManager
            val currentSetting = pm.getComponentEnabledSetting(component)
            val isEnabled = currentSetting == PackageManager.COMPONENT_ENABLED_STATE_DEFAULT ||
                currentSetting == PackageManager.COMPONENT_ENABLED_STATE_ENABLED
            if (forceToggle) {
                var firstErr: Throwable? = null
                var restoreErr: Throwable? = null
                try {
                    // 强制重置时无论当前是否已 ENABLED，均执行 DISABLED -> ENABLED 触发系统重新扫描组件。
                    pm.setComponentEnabledSetting(
                        component,
                        PackageManager.COMPONENT_ENABLED_STATE_DISABLED,
                        PackageManager.DONT_KILL_APP
                    )
                } catch (e: Throwable) {
                    firstErr = e
                } finally {
                    runCatching {
                        pm.setComponentEnabledSetting(
                            component,
                            PackageManager.COMPONENT_ENABLED_STATE_ENABLED,
                            PackageManager.DONT_KILL_APP
                        )
                    }.onFailure { restoreErr = it }
                }
                (firstErr ?: restoreErr)?.let { throw it }
            } else if (!isEnabled) {
                pm.setComponentEnabledSetting(
                    component,
                    PackageManager.COMPONENT_ENABLED_STATE_ENABLED,
                    PackageManager.DONT_KILL_APP
                )
            }
            true to null
        } catch (e: Exception) {
            false to "组件恢复失败：${e.message ?: e.javaClass.simpleName}"
        }
    }

    /**
     * 安全版组件恢复/翻转（协程）：
     * - 当 forceToggle == true 时，先设 DISABLED，等待 toggleGapMs 毫秒后再设 ENABLED，
     *   避免 0ms 间隔翻转砍断小米 HyperOS / Android 13+ 正在建立的 NMS 绑定；
     * - 任何异常或协程取消都会在 finally 中同步尝试恢复 ENABLED，防止组件滞留禁用态。
     */
    suspend fun restoreAndRefreshComponentSafely(
        context: Context,
        forceToggle: Boolean = false,
        toggleGapMs: Long = DEFAULT_TOGGLE_GAP_MS
    ): Pair<Boolean, String?> {
        val component = ComponentName(context, TxNotificationListenerService::class.java)
        return try {
            val pm = context.packageManager
            val currentSetting = pm.getComponentEnabledSetting(component)
            val isEnabled = currentSetting == PackageManager.COMPONENT_ENABLED_STATE_DEFAULT ||
                currentSetting == PackageManager.COMPONENT_ENABLED_STATE_ENABLED
            if (forceToggle) {
                var firstErr: Throwable? = null
                var restoreErr: Throwable? = null
                try {
                    pm.setComponentEnabledSetting(
                        component,
                        PackageManager.COMPONENT_ENABLED_STATE_DISABLED,
                        PackageManager.DONT_KILL_APP
                    )
                    if (toggleGapMs > 0L) {
                        delay(toggleGapMs)
                    }
                } catch (e: Throwable) {
                    firstErr = e
                } finally {
                    runCatching {
                        pm.setComponentEnabledSetting(
                            component,
                            PackageManager.COMPONENT_ENABLED_STATE_ENABLED,
                            PackageManager.DONT_KILL_APP
                        )
                    }.onFailure { restoreErr = it }
                }
                val err = firstErr ?: restoreErr
                if (err is CancellationException) throw err
                if (err != null) throw err
            } else if (!isEnabled) {
                pm.setComponentEnabledSetting(
                    component,
                    PackageManager.COMPONENT_ENABLED_STATE_ENABLED,
                    PackageManager.DONT_KILL_APP
                )
            }
            true to null
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            false to "组件恢复失败：${e.message ?: e.javaClass.simpleName}"
        }
    }

    fun snapshot(
        context: Context,
        connected: Boolean,
        retryState: RetryState,
        lastConnectedAt: Long,
        lastScanStatus: String,
        lastError: String?,
        isSystemBound: Boolean = false,
        isErrorCritical: Boolean = false
    ): ListenerHealthState {
        val granted = isListenerPermissionGranted(context)
        val enabled = isComponentEnabled(context)
        val ignoringBattery = isIgnoringBatteryOptimizations(context)
        val restrictedSuspected = Build.VERSION.SDK_INT >= 33 && !granted
        return ListenerHealthState(
            permissionGranted = granted,
            componentEnabled = enabled,
            connected = connected,
            retryState = retryState,
            ignoringBatteryOptimizations = ignoringBattery,
            restrictedSettingsSuspected = restrictedSuspected,
            lastConnectedAt = lastConnectedAt,
            lastScanStatus = lastScanStatus,
            lastError = lastError,
            isSystemBound = isSystemBound,
            isErrorCritical = isErrorCritical
        )
    }

    fun maskPreview(text: String, maxLen: Int = 60): String {
        val singleLine = text.replace(Regex("\\s+"), " ").trim()
        if (singleLine.isEmpty()) return ""
        val amountProtected = mutableListOf<String>()
        val protectedText = Regex("\\d{1,3}(?:,\\d{3})+\\.\\d{1,2}|\\d+\\.\\d{1,2}").replace(singleLine) { mr ->
            val idx = amountProtected.size
            amountProtected.add(mr.value)
            "AMT_$idx"
        }
        var masked = Regex("\\d{6,}").replace(protectedText) { mr -> "*".repeat(mr.value.length.coerceAtMost(8)) }
        amountProtected.forEachIndexed { idx, value -> masked = masked.replace("AMT_$idx", value) }
        return if (masked.length > maxLen) masked.take(maxLen) + "…" else masked
    }

    fun appendDiagnostic(
        existing: List<CaptureDiagnosticRecord>,
        record: CaptureDiagnosticRecord,
        debugMode: Boolean
    ): List<CaptureDiagnosticRecord> {
        val limit = if (debugMode) DEBUG_DIAGNOSTICS_LIMIT else DEFAULT_DIAGNOSTICS_LIMIT
        val sanitized = if (debugMode) {
            record.copy(
                titlePreview = maskPreview(record.titlePreview, 40),
                bodyPreview = maskPreview(record.bodyPreview, 60)
            )
        } else {
            record.copy(
                titlePreview = maskPreview(record.titlePreview, 24),
                bodyPreview = maskPreview(record.bodyPreview, 36)
            )
        }
        val combined = existing + sanitized
        return if (combined.size > limit) combined.takeLast(limit) else combined
    }
}
