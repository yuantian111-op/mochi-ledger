package com.mochi.ledger.capture

import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import androidx.core.app.NotificationManagerCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import com.mochi.ledger.CrashLogger
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

/**
 * 静默前台守护服务：降低进程被系统回收的概率，并在划卡清理（onTaskRemoved）
 * 或服务被销毁时立即排程系统级 Watchdog 阶梯重连。
 */
class ListenerKeepAliveService : Service() {
    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var observeJob: Job? = null
    private var lastPostedConnected: Boolean? = null
    private var userPresentReceiver: BroadcastReceiver? = null

    override fun onCreate() {
        super.onCreate()
        val connected = TxNotificationListenerService.connected.value
        val promoted = promoteToForeground(connected)
        if (!promoted || !shouldStayActive(applicationContext)) {
            stopSelf()
            return
        }
        running.value = true
        ensureObserving()
        ensureUserPresentReceiver()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val connected = TxNotificationListenerService.connected.value
        val promoted = promoteToForeground(connected)
        if (!promoted || !shouldStayActive(applicationContext)) {
            stopSelf()
            return START_NOT_STICKY
        }
        running.value = true
        ensureObserving()
        ensureUserPresentReceiver()
        return START_STICKY
    }

    override fun onTaskRemoved(rootIntent: Intent?) {
        if (ListenerHealthMonitor.isListenerPermissionGranted(applicationContext)) {
            ListenerWatchdog.scheduleBurstRecovery(applicationContext, "task_removed")
            ListenerWatchdog.syncSchedule(applicationContext)
        }
        super.onTaskRemoved(rootIntent)
    }

    override fun onDestroy() {
        userPresentReceiver?.let { receiver ->
            runCatching { unregisterReceiver(receiver) }
        }
        userPresentReceiver = null
        observeJob?.cancel()
        observeJob = null
        serviceScope.cancel()
        running.value = false
        if (shouldStayActive(applicationContext) && !TxNotificationListenerService.connected.value) {
            ListenerWatchdog.scheduleBurstRecovery(applicationContext, "keepalive_destroyed")
        }
        super.onDestroy()
    }

    private fun ensureUserPresentReceiver() {
        if (userPresentReceiver != null) return
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context?, intent: Intent?) {
                if (intent?.action != Intent.ACTION_USER_PRESENT) return
                val now = System.currentTimeMillis()
                if (!shouldRunUserPresentProbe(lastUserPresentProbeAtMs, now)) return
                lastUserPresentProbeAtMs = now
                serviceScope.launch(Dispatchers.IO) {
                    TxNotificationListenerService.checkLivenessAndRecover(applicationContext, "user_present")
                }
            }
        }
        val ok = runCatching {
            ContextCompat.registerReceiver(
                this,
                receiver,
                IntentFilter(Intent.ACTION_USER_PRESENT),
                ContextCompat.RECEIVER_NOT_EXPORTED
            )
        }.isSuccess
        if (ok) {
            userPresentReceiver = receiver
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private fun promoteToForeground(connected: Boolean): Boolean {
        val notification = NotificationHelper.buildKeepAliveNotification(applicationContext, connected)
        val fgsType = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
        } else {
            0
        }
        val result = runCatching {
            ServiceCompat.startForeground(
                this,
                NotificationHelper.KEEP_ALIVE_NOTIF_ID,
                notification,
                fgsType
            )
        }
        result.onFailure { e ->
            recordFgsFailure(applicationContext)
            CrashLogger.logBackgroundException(applicationContext, "ListenerKeepAliveService.startForeground", e)
        }
        if (result.isSuccess) {
            clearFailBackoff(applicationContext)
            lastPostedConnected = connected
        }
        return result.isSuccess
    }

    private fun ensureObserving() {
        if (observeJob?.isActive == true) return
        observeJob = serviceScope.launch {
            TxNotificationListenerService.connected
                .collect { connected ->
                    if (lastPostedConnected == connected) return@collect
                    lastPostedConnected = connected
                    runCatching {
                        val notification = NotificationHelper.buildKeepAliveNotification(applicationContext, connected)
                        NotificationManagerCompat.from(applicationContext)
                            .notify(NotificationHelper.KEEP_ALIVE_NOTIF_ID, notification)
                    }
                }
        }
    }

    companion object {
        const val USER_PRESENT_THROTTLE_MS = 30_000L
        const val FGS_FAIL_COOLDOWN_MS = 5L * 60_000L
        private const val KEY_LAST_FGS_FAIL_AT = "last_fgs_fail_at"
        private const val KEY_FGS_BLOCKED_COUNT = "fgs_blocked_count"
        private val blockedLock = Any()
        @Volatile private var lastUserPresentProbeAtMs: Long = 0L

        fun shouldRunUserPresentProbe(
            lastAtMs: Long,
            nowMs: Long,
            throttleMs: Long = USER_PRESENT_THROTTLE_MS
        ): Boolean {
            if (lastAtMs <= 0L) return true
            val elapsed = nowMs - lastAtMs
            if (elapsed < 0L) return false
            return elapsed >= throttleMs
        }

        private val running = MutableStateFlow(false)
        val isRunning: StateFlow<Boolean> = running.asStateFlow()

        private fun prefs(context: Context) = context.applicationContext.getSharedPreferences(
            ListenerHealthMonitor.GUARD_PREFS_NAME,
            Context.MODE_PRIVATE
        )

        fun isEnabledPref(context: Context): Boolean = runCatching {
            prefs(context).getBoolean(ListenerHealthMonitor.KEY_KEEP_ALIVE_ENABLED, true)
        }.getOrDefault(true)

        fun setEnabledPref(context: Context, enabled: Boolean) {
            runCatching {
                prefs(context).edit()
                    .putBoolean(ListenerHealthMonitor.KEY_KEEP_ALIVE_ENABLED, enabled)
                    .apply()
            }
        }

        fun getBlockedCount(context: Context): Int = synchronized(blockedLock) {
            runCatching {
                prefs(context).getInt(KEY_FGS_BLOCKED_COUNT, 0)
            }.getOrDefault(0)
        }

        private fun readLastFailAt(context: Context): Long = runCatching {
            prefs(context).getLong(KEY_LAST_FGS_FAIL_AT, 0L)
        }.getOrDefault(0L)

        private fun clearFailBackoff(context: Context) {
            runCatching {
                prefs(context).edit()
                    .remove(KEY_LAST_FGS_FAIL_AT)
                    .apply()
            }
        }

        private fun recordFgsFailure(context: Context, nowMs: Long = System.currentTimeMillis()) {
            synchronized(blockedLock) {
                runCatching {
                    val sp = prefs(context)
                    val nextCount = sp.getInt(KEY_FGS_BLOCKED_COUNT, 0) + 1
                    sp.edit()
                        .putLong(KEY_LAST_FGS_FAIL_AT, nowMs)
                        .putInt(KEY_FGS_BLOCKED_COUNT, nextCount)
                        .apply()
                }
            }
        }

        fun shouldBackoffAfterFailure(
            lastFailAtMs: Long,
            nowMs: Long,
            fromForeground: Boolean,
            cooldownMs: Long = FGS_FAIL_COOLDOWN_MS
        ): Boolean {
            if (fromForeground || lastFailAtMs <= 0L) return false
            return (nowMs - lastFailAtMs) < cooldownMs
        }

        private fun shouldStayActive(context: Context): Boolean =
            isEnabledPref(context) && ListenerHealthMonitor.isListenerPermissionGranted(context)

        /**
         * 判断是否应调用 startForegroundService：
         * - 未启用或无监听权限：否；
         * - 服务已在运行：否（幂等保护，避免重复启动）；
         * - 后台触发（!fromForeground）且未加入电池优化白名单：否（防 Android 12+ 后台启动异常惩罚）。
         */
        fun shouldAllowStart(
            enabled: Boolean,
            permissionGranted: Boolean,
            isAlreadyRunning: Boolean,
            fromForeground: Boolean,
            ignoringBatteryOptimizations: Boolean
        ): Boolean {
            if (!enabled || !permissionGranted) return false
            if (isAlreadyRunning) return false
            return fromForeground || ignoringBatteryOptimizations
        }

        fun sync(
            context: Context,
            enabled: Boolean = isEnabledPref(context),
            fromForeground: Boolean = false
        ) {
            val app = context.applicationContext
            setEnabledPref(app, enabled)
            val intent = Intent(app, ListenerKeepAliveService::class.java)
            val permissionGranted = ListenerHealthMonitor.isListenerPermissionGranted(app)
            if (!enabled || !permissionGranted) {
                DiagnosticEngine.log(app, "KEEPALIVE", "sync stop enabled=$enabled perm=$permissionGranted")
                runCatching {
                    app.stopService(intent)
                }
                return
            }
            if (running.value) return
            if (fromForeground) {
                clearFailBackoff(app)
            } else if (shouldBackoffAfterFailure(readLastFailAt(app), System.currentTimeMillis(), fromForeground = false)) {
                DiagnosticEngine.log(app, "KEEPALIVE", "sync skipped: backoff after recent FGS failure", DiagnosticSeverity.WARN)
                return
            }
            val ignoringBattery = ListenerHealthMonitor.isIgnoringBatteryOptimizations(app)
            if (!shouldAllowStart(
                    enabled = true,
                    permissionGranted = true,
                    isAlreadyRunning = false,
                    fromForeground = fromForeground,
                    ignoringBatteryOptimizations = ignoringBattery
                )
            ) {
                DiagnosticEngine.log(app, "KEEPALIVE", "sync skipped: battery restricted & background", DiagnosticSeverity.WARN)
                return
            }
            DiagnosticEngine.log(app, "KEEPALIVE", "sync startForegroundService fromFg=$fromForeground")
            runCatching {
                ContextCompat.startForegroundService(app, intent)
            }.onFailure { e ->
                recordFgsFailure(app)
                DiagnosticEngine.log(app, "KEEPALIVE", "sync start failed: ${e.javaClass.simpleName}", DiagnosticSeverity.FAIL)
                CrashLogger.logBackgroundException(app, "ListenerKeepAliveService.sync", e)
            }
        }
    }
}
