package com.mochi.ledger.capture

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.database.ContentObserver
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.provider.Settings
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification
import androidx.core.app.NotificationManagerCompat
import com.mochi.ledger.CrashLogger
import com.mochi.ledger.MochiApp
import com.mochi.ledger.domain.model.PKG_ALIPAY
import com.mochi.ledger.domain.model.PKG_WECHAT
import com.mochi.ledger.parser.AnchoredAmountExtractor
import com.mochi.ledger.parser.NotificationPrefilter
import com.mochi.ledger.parser.PaymentNotification
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.time.LocalTime
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.concurrent.atomic.AtomicBoolean

class TxNotificationListenerService : NotificationListenerService() {
    override fun onBind(intent: Intent?): IBinder? {
        val binder = super.onBind(intent)
        val app = applicationContext
        boundInstance = this
        DiagnosticEngine.log(app, "NLS", "onBind")
        disconnectDebounceJob?.cancel()
        disconnectDebounceJob = null
        coldStartCheckJob?.cancel()
        coldStartCheckJob = null
        syncHealth(app)
        bindProbeJob?.cancel()
        bindProbeJob = scope.launch {
            delay(BIND_PROBE_DELAY_MS)
            if (current == null && boundInstance === this@TxNotificationListenerService) {
                val alive = runCatching { this@TxNotificationListenerService.activeNotifications }.getOrNull() != null
                if (alive && current == null && boundInstance === this@TxNotificationListenerService) {
                    markConnected(this@TxNotificationListenerService, triggerScan = true)
                }
            }
        }
        return binder
    }

    override fun onRebind(intent: Intent?) {
        super.onRebind(intent)
        val app = applicationContext
        boundInstance = this
        DiagnosticEngine.log(app, "NLS", "onRebind")
        disconnectDebounceJob?.cancel()
        disconnectDebounceJob = null
        coldStartCheckJob?.cancel()
        coldStartCheckJob = null
        syncHealth(app)
        bindProbeJob?.cancel()
        bindProbeJob = scope.launch {
            delay(BIND_PROBE_DELAY_MS)
            if (current == null && boundInstance === this@TxNotificationListenerService) {
                val alive = runCatching { this@TxNotificationListenerService.activeNotifications }.getOrNull() != null
                if (alive && current == null && boundInstance === this@TxNotificationListenerService) {
                    markConnected(this@TxNotificationListenerService, triggerScan = true)
                }
            }
        }
    }

    override fun onUnbind(intent: Intent?): Boolean {
        val app = applicationContext
        DiagnosticEngine.log(app, "NLS", "onUnbind", DiagnosticSeverity.WARN)
        if (boundInstance === this) {
            boundInstance = null
            bindProbeJob?.cancel()
            bindProbeJob = null
            syncHealth(app)
        }
        if (current === this) {
            disconnected()
        }
        return super.onUnbind(intent)
    }

    override fun onListenerConnected() {
        super.onListenerConnected()
        DiagnosticEngine.log(applicationContext, "NLS", "onListenerConnected")
        markConnected(this, triggerScan = true)
    }

    private fun disconnected() {
        if (current !== this) return
        val app = applicationContext
        current = null
        live.value = false
        scanStatus.value = ""
        syncHealth(app)
        persistConnectionState(app, disconnected = true, connectedAtMs = null)
        // 断连防抖：先等待 1800ms 看系统是否自行重绑，避免瞬间拉起看门狗和 requestRebind 引起震荡。
        disconnectDebounceJob?.cancel()
        disconnectDebounceJob = scope.launch {
            delay(DISCONNECT_DEBOUNCE_MS)
            if (current != null) return@launch
            if (!ListenerHealthMonitor.isListenerPermissionGranted(app)) return@launch
            ListenerWatchdog.scheduleBurstRecovery(app, "listener_disconnected")
            ListenerWatchdog.syncSchedule(app)
            recover(app, RecoveryTrigger.SYSTEM_EVENT)
        }
    }

    override fun onListenerDisconnected() {
        DiagnosticEngine.log(applicationContext, "NLS", "onListenerDisconnected", DiagnosticSeverity.WARN)
        disconnected()
        super.onListenerDisconnected()
    }

    override fun onTaskRemoved(rootIntent: Intent?) {
        if (ListenerHealthMonitor.isListenerPermissionGranted(applicationContext)) {
            ListenerWatchdog.scheduleBurstRecovery(applicationContext, "task_removed")
            ListenerWatchdog.syncSchedule(applicationContext)
        }
        super.onTaskRemoved(rootIntent)
    }

    override fun onDestroy() {
        DiagnosticEngine.log(applicationContext, "NLS", "onDestroy", DiagnosticSeverity.WARN)
        if (boundInstance === this) {
            boundInstance = null
            bindProbeJob?.cancel()
            bindProbeJob = null
            syncHealth(applicationContext)
        }
        disconnected()
        super.onDestroy()
    }

    override fun onNotificationPosted(sbn: StatusBarNotification) {
        if (current == null) {
            // 部分 ROM 在 onListenerConnected 回调前先派发首条通知，补绑当前实例避免丢单。
            markConnected(this, triggerScan = false)
        } else if (current !== this) {
            return
        }
        if (DiagnosticEngine.tryHandleSelfTestNotification(this, sbn)) return
        val pkg = sbn.packageName.orEmpty()
        val mochiApp = application as? MochiApp
        val isTarget = pkg == PKG_WECHAT || pkg == PKG_ALIPAY ||
            (mochiApp?.container?.notificationExtraSources?.containsKey(pkg) == true)
        DiagnosticEngine.recordAnyNotificationArrival(pkg, isTarget, this)
        submit(listOf(sbn), replay = false, siblingContext = emptyList())
    }

    internal fun scan() {
        scope.launch {
            if (current !== this@TxNotificationListenerService) return@launch
            val state = refreshHealth(applicationContext)
            if (!state.permissionGranted || !state.componentEnabled) return@launch
            DiagnosticEngine.log(applicationContext, "NLS", "scan start")
            scanStatus.value = "正在检查通知栏…"
            syncHealth(applicationContext)
            val snapshot = try {
                activeNotifications
            } catch (e: Exception) {
                CrashLogger.logBackgroundException(applicationContext, "TxNotificationListenerService.scan", e)
                DiagnosticEngine.log(applicationContext, "NLS", "ZOMBIE_DETECTED reason=scan err=${e.javaClass.simpleName}", DiagnosticSeverity.FAIL)
                lastErrorMsg = "读取通知栏失败：${e.javaClass.simpleName}"
                lastErrorCritical = true
                scanStatus.value = "通知栏连接失效，正在自动恢复…"
                if (current === this@TxNotificationListenerService) current = null
                if (boundInstance === this@TxNotificationListenerService) boundInstance = null
                live.value = false
                syncHealth(applicationContext)
                recover(applicationContext, RecoveryTrigger.WATCHDOG, scanIfLive = true)
                return@launch
            }
            if (snapshot == null) {
                DiagnosticEngine.log(applicationContext, "NLS", "ZOMBIE_DETECTED reason=scan err=null_snapshot", DiagnosticSeverity.FAIL)
                lastErrorMsg = "系统返回空的通知栏快照"
                lastErrorCritical = true
                scanStatus.value = "通知栏连接失效，正在自动恢复…"
                if (current === this@TxNotificationListenerService) current = null
                if (boundInstance === this@TxNotificationListenerService) boundInstance = null
                live.value = false
                syncHealth(applicationContext)
                recover(applicationContext, RecoveryTrigger.WATCHDOG, scanIfLive = true)
                return@launch
            }
            DiagnosticEngine.log(applicationContext, "NLS", "scan fetched ${snapshot.size} active notifications")
            lastErrorMsg = null
            lastErrorCritical = false
            val sorted = snapshot.sortedBy { it.postTime }
            submit(sorted, replay = true, siblingContext = sorted)
        }
    }

    private fun submit(events: List<StatusBarNotification>, replay: Boolean, siblingContext: List<StatusBarNotification>) {
        val app = application as MochiApp
        scope.launch {
            serial.withLock {
                var added = 0
                var merged = 0
                var failed = false
                val c = app.container
                val debugMode = runCatching { c.userPrefs.getSnapshot().debugCaptureEnabled }.getOrDefault(false)
                val nonSummaryGroups = collectPaymentSiblingGroupTokens(siblingContext)
                val liveNonSummaryGroups: Set<String> by lazy {
                    if (replay) {
                        nonSummaryGroups
                    } else {
                        collectPaymentSiblingGroupTokens(
                            runCatching { activeNotifications }.getOrNull().orEmpty().toList()
                        )
                    }
                }

                for (event in events) {
                    if (DiagnosticEngine.isSelfTestNotification(app, event)) continue
                    val pkg = event.packageName
                    val isUnlisted = pkg != PKG_WECHAT && pkg != PKG_ALIPAY && pkg !in c.notificationExtraSources
                    if (!isUnlisted && !refreshHealth(app).permissionGranted) break
                    try {
                        val payload = NotificationContentExtractor.fromStatusBarNotification(event)
                        val group = event.notification.group
                        val isGroupSummary = (event.notification.flags and android.app.Notification.FLAG_GROUP_SUMMARY) != 0
                        val hasSibling = when {
                            !isGroupSummary || group == null -> false
                            replay -> "$pkg|$group" in nonSummaryGroups
                            else -> "$pkg|$group" in liveNonSummaryGroups
                        }
                        val extracted = NotificationContentExtractor.extract(payload, hasSiblingNonSummary = hasSibling)
                        if (isUnlisted) {
                            val previewTitle = extracted.items.firstOrNull()?.title ?: payload.title.orEmpty()
                            val previewBody = if (extracted.items.isNotEmpty()) {
                                extracted.items.joinToString("\n") { it.body }
                            } else {
                                payload.bigText?.ifBlank { null } ?: payload.text.orEmpty()
                            }
                            val fallbackHit = extracted.items.any {
                                NotificationPrefilter.looksLikeUnlistedBankOrSmsNotification(
                                    PaymentNotification.normalizeTitle(it.title),
                                    it.body
                                )
                            } || NotificationPrefilter.looksLikeUnlistedBankOrSmsNotification(
                                PaymentNotification.normalizeTitle(previewTitle),
                                previewBody
                            )
                            if (!fallbackHit) continue
                            if (!refreshHealth(app).permissionGranted) break
                            DiagnosticEngine.log(app, "BANK_FALLBACK", "命中非白名单银行/短信兜底：$pkg")
                        }
                        if (extracted.groupSummarySkipped) {
                            recordDiagnostic(
                                pkg, payload.title.orEmpty(), payload.text.orEmpty(),
                                CaptureDropReason.GROUP_SUMMARY_SKIPPED, "分组摘要通知已跳过", debugMode
                            )
                            continue
                        }
                        if (extracted.items.isEmpty()) {
                            recordDiagnostic(
                                pkg,
                                payload.title.orEmpty(),
                                payload.text.orEmpty(),
                                CaptureDropReason.EMPTY_CONTENT,
                                "通知无正文内容（请检查系统/微信是否开启了隐藏敏感通知内容）",
                                debugMode
                            )
                            continue
                        }

                        if (!seedEnsured) {
                            c.repo.ensureSeedData()
                            seedEnsured = true
                        }

                        val nowMs = System.currentTimeMillis()
                        for (item in extracted.items) {
                            val inspection = PaymentNotification.inspectAndBuild(
                                pkg = pkg,
                                title = item.title,
                                body = item.body,
                                key = item.key,
                                posted = payload.postTime,
                                now = nowMs,
                                extras = c.notificationExtraSources.keys,
                                parser = c.parser
                            )
                            val input = inspection.input
                            if (input == null) {
                                recordDiagnostic(
                                    pkg, item.title, item.body,
                                    inspection.reason ?: CaptureDropReason.NO_RULE_MATCH,
                                    inspection.detail,
                                    debugMode
                                )
                                continue
                            }
                            val result = c.repo.ingest(input, batchSilent = replay)
                            when (result.decision) {
                                "NEW" -> {
                                    added++
                                    recordDiagnostic(pkg, item.title, item.body, CaptureDropReason.PARSED_NEW, "已入账 #${result.txId}", debugMode)
                                }
                                "MERGE" -> {
                                    merged++
                                    recordDiagnostic(pkg, item.title, item.body, CaptureDropReason.PARSED_MERGE, "已合并 #${result.txId}", debugMode)
                                }
                                "IGNORE" -> {
                                    recordDiagnostic(pkg, item.title, item.body, CaptureDropReason.DUPLICATE_REPLAY, result.reason, debugMode)
                                }
                                else -> {
                                    recordDiagnostic(pkg, item.title, item.body, CaptureDropReason.NO_RULE_MATCH, result.reason, debugMode)
                                }
                            }
                        }
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        seedEnsured = false
                        CrashLogger.logBackgroundException(app, "TxNotificationListenerService.submit", e)
                        recordDiagnostic(
                            pkg,
                            event.notification.extras?.getCharSequence(android.app.Notification.EXTRA_TITLE)?.toString().orEmpty(),
                            e.message ?: e.javaClass.simpleName,
                            CaptureDropReason.EXCEPTION,
                            e.javaClass.simpleName,
                            debugMode
                        )
                        if (replay) failed = true
                    }
                }
                if (replay && current !== this@TxNotificationListenerService) return@withLock
                if (replay && added + merged > 0) runCatching { c.repo.checkBudgetAlerts() }
                if (replay) {
                    if (failed) {
                        scanStatus.value = "部分通知未处理，请重新检查通知栏"
                    } else {
                        val at = LocalTime.now(ZoneId.of("Asia/Shanghai")).format(DateTimeFormatter.ofPattern("HH:mm"))
                        scanStatus.value = "$at 已检查通知栏 · 新增 $added 笔，合并 $merged 笔"
                    }
                    syncHealth(app)
                }
            }
        }
    }

    companion object {
        // 生命周期独立于单次服务连接，防止 onDestroy 取消重连或已入队的写入。
        private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO + CoroutineExceptionHandler { _, _ ->
            scanStatus.value = "处理暂时中断，请重新检查通知栏"
        })
        private val serial = Mutex()
        private val prefsMutex = Mutex()
        private val observerRegistered = AtomicBoolean(false)

        private val access = MutableStateFlow(false)
        val permission = access.asStateFlow()
        private val live = MutableStateFlow(false)
        val connected = live.asStateFlow()
        private val scanStatus = MutableStateFlow("")
        val lastScan = scanStatus.asStateFlow()
        private val retryState = MutableStateFlow(RetryState.IDLE)
        val retry = retryState.asStateFlow()

        private val healthState = MutableStateFlow(ListenerHealthState())
        val health = healthState.asStateFlow()

        private val diagnosticsState = MutableStateFlow<List<CaptureDiagnosticRecord>>(emptyList())
        val diagnostics = diagnosticsState.asStateFlow()

        private const val BIND_PROBE_DELAY_MS = 1_500L
        private const val DISCONNECT_DEBOUNCE_MS = 1_800L
        private const val COLD_START_CHECK_DELAY_MS = 1_500L
        private const val FORCE_RESET_TOGGLE_GAP_MS = 700L
        private const val FORCE_RESET_POST_DELAY_MS = 600L
        private const val FIRST_RETRY_DELAY_MS = 4_000L
        private const val SECOND_RETRY_DELAY_MS = 6_000L

        @Volatile private var current: TxNotificationListenerService? = null
        @Volatile private var boundInstance: TxNotificationListenerService? = null
        @Volatile private var lastConnectedAtMs: Long = 0L
        @Volatile private var lastWarningAtMs: Long = 0L
        @Volatile private var lastErrorMsg: String? = null
        @Volatile private var lastErrorCritical: Boolean = false
        @Volatile private var seedEnsured: Boolean = false
        private var retries: Job? = null
        private var bindProbeJob: Job? = null
        private var disconnectDebounceJob: Job? = null
        private var coldStartCheckJob: Job? = null

        @Synchronized private fun markConnected(
            service: TxNotificationListenerService,
            triggerScan: Boolean
        ) {
            val app = service.applicationContext
            val now = System.currentTimeMillis()
            val alreadyThis = current === service && live.value
            boundInstance = service
            current = service
            lastConnectedAtMs = now
            lastErrorMsg = null
            lastErrorCritical = false
            scanStatus.value = ""
            retryState.value = RetryState.IDLE
            live.value = true
            disconnectDebounceJob?.cancel()
            disconnectDebounceJob = null
            coldStartCheckJob?.cancel()
            coldStartCheckJob = null
            bindProbeJob?.cancel()
            bindProbeJob = null
            retries?.cancel()
            runCatching { NotificationManagerCompat.from(service).cancel(NotificationHelper.LISTENER_WARNING_ID) }
            syncHealth(app)
            persistConnectionState(app, disconnected = false, connectedAtMs = now)
            ListenerWatchdog.cancelBurstRecovery(app)
            ListenerWatchdog.syncSchedule(app)
            ListenerKeepAliveService.sync(app, fromForeground = false)
            if (triggerScan && !alreadyThis) {
                // 系统的连接回调有时早于设置项落盘；不能因第一次读到旧值而放弃补扫。
                scope.launch {
                    for (pause in listOf(0L, 250L, 750L, 2_000L)) {
                        delay(pause)
                        if (current !== service) return@launch
                        if (refreshHealth(app).permissionGranted) {
                            service.scan()
                            return@launch
                        }
                    }
                }
            }
        }

        /**
         * 冷启动延迟检查：给系统预留自行拉起 onBind -> onListenerConnected 的窗口，
         * 避免 MochiApp.onCreate() 在 0ms 抢跑调用 requestRebind。
         */
        fun scheduleColdStartCheck(context: Context, delayMs: Long = COLD_START_CHECK_DELAY_MS) {
            val app = context.applicationContext
            coldStartCheckJob?.cancel()
            coldStartCheckJob = scope.launch {
                delay(delayMs.coerceAtLeast(0L))
                if (current != null || boundInstance != null) return@launch
                if (!ListenerHealthMonitor.isListenerPermissionGranted(app)) return@launch
                recover(app, RecoveryTrigger.SYSTEM_EVENT)
            }
        }

        private fun persistConnectionState(context: Context, disconnected: Boolean, connectedAtMs: Long?) {
            val app = context.applicationContext as? MochiApp ?: return
            scope.launch {
                prefsMutex.withLock {
                    runCatching {
                        val prefs = app.container.userPrefs
                        prefs.setNotifDisconnected(disconnected)
                        if (connectedAtMs != null) {
                            prefs.setLastListenerConnectedAt(connectedAtMs)
                        }
                    }
                }
            }
        }

        private fun recordDiagnostic(
            pkg: String,
            title: String,
            body: String,
            reason: CaptureDropReason,
            detail: String,
            debugMode: Boolean
        ) {
            val rec = CaptureDiagnosticRecord(
                timestampMs = System.currentTimeMillis(),
                packageName = pkg,
                titlePreview = title,
                bodyPreview = body,
                reason = reason,
                detail = detail
            )
            synchronized(diagnosticsState) {
                diagnosticsState.value = ListenerHealthMonitor.appendDiagnostic(diagnosticsState.value, rec, debugMode)
            }
        }

        fun clearDiagnostics() {
            synchronized(diagnosticsState) {
                diagnosticsState.value = emptyList()
            }
        }

        private fun syncHealth(context: Context): ListenerHealthState {
            val snap = ListenerHealthMonitor.snapshot(
                context = context,
                connected = current != null && live.value,
                retryState = retryState.value,
                lastConnectedAt = lastConnectedAtMs,
                lastScanStatus = scanStatus.value,
                lastError = lastErrorMsg,
                isSystemBound = boundInstance != null,
                isErrorCritical = lastErrorCritical
            )
            access.value = snap.permissionGranted
            healthState.value = snap
            return snap
        }

        @Synchronized fun refreshHealth(context: Context): ListenerHealthState {
            val app = context.applicationContext
            val snap = syncHealth(app)
            if (!snap.permissionGranted) {
                retries?.cancel()
                retryState.value = RetryState.IDLE
                scanStatus.value = ""
                return syncHealth(app)
            }
            if (current != null && retryState.value != RetryState.IDLE) {
                retryState.value = RetryState.IDLE
                return syncHealth(app)
            }
            return snap
        }

        fun restoreAndRefreshComponent(context: Context, forceToggle: Boolean = false): Boolean {
            val app = context.applicationContext
            val (ok, err) = ListenerHealthMonitor.restoreAndRefreshComponent(app, forceToggle = forceToggle)
            lastErrorMsg = err
            lastErrorCritical = !ok
            syncHealth(app)
            return ok
        }

        // 保留旧签名向下兼容
        @Synchronized fun recover(context: Context, scanIfLive: Boolean = false, manual: Boolean = false) {
            recover(
                context = context,
                trigger = if (manual) RecoveryTrigger.USER_MANUAL else RecoveryTrigger.SYSTEM_EVENT,
                scanIfLive = scanIfLive
            )
        }

        @Synchronized fun recover(context: Context, trigger: RecoveryTrigger, scanIfLive: Boolean = false) {
            val app = context.applicationContext
            val isForceReset = trigger == RecoveryTrigger.USER_FORCE_RESET
            var snap = refreshHealth(app)
            DiagnosticEngine.log(
                app,
                "RECOVER",
                "trigger=${trigger.name} perm=${snap.permissionGranted} enabled=${snap.componentEnabled} bound=${boundInstance != null} live=${current != null}"
            )
            // 自动流程严禁 DISABLED -> ENABLED 翻转，仅在组件真处于禁用态时单向恢复 ENABLED。
            if (!isForceReset && !snap.componentEnabled) {
                restoreAndRefreshComponent(app, forceToggle = false)
                snap = refreshHealth(app)
            }
            if (!snap.permissionGranted) {
                if (trigger == RecoveryTrigger.APP_RESUME ||
                    trigger == RecoveryTrigger.USER_MANUAL ||
                    isForceReset
                ) {
                    ListenerWatchdog.cancelAll(app)
                    ListenerKeepAliveService.sync(app, enabled = ListenerKeepAliveService.isEnabledPref(app))
                }
                return
            }
            if (!isForceReset && !snap.componentEnabled) return

            if (!isForceReset) {
                current?.let { liveService ->
                    retryState.value = RetryState.IDLE
                    lastErrorMsg = null
                    lastErrorCritical = false
                    syncHealth(app)
                    if (scanIfLive) liveService.scan()
                    return
                }
            }

            if (!ListenerHealthMonitor.shouldPreemptRetries(trigger, retries?.isActive == true, retryState.value)) return

            retries?.cancel()
            coldStartCheckJob?.cancel()
            coldStartCheckJob = null
            disconnectDebounceJob?.cancel()
            disconnectDebounceJob = null
            lastErrorMsg = null
            lastErrorCritical = false
            retryState.value = RetryState.FIRST
            if (isForceReset) {
                current = null
                live.value = false
            }
            syncHealth(app)
            val component = ComponentName(app, TxNotificationListenerService::class.java)
            retries = scope.launch(Dispatchers.Main) {
                suspend fun ready(): Boolean {
                    if (current != null) {
                        retryState.value = RetryState.IDLE
                        lastErrorMsg = null
                        lastErrorCritical = false
                        syncHealth(app)
                        return false
                    }
                    val bound = boundInstance
                    if (bound != null) {
                        val alive = withContext(Dispatchers.IO) {
                            runCatching { bound.activeNotifications }.getOrNull() != null
                        }
                        if (alive) {
                            markConnected(bound, triggerScan = true)
                            return false
                        }
                    }
                    val cur = refreshHealth(app)
                    return cur.permissionGranted && cur.componentEnabled
                }

                fun request(): Boolean {
                    return try {
                        DiagnosticEngine.log(app, "REBIND", "calling requestRebind()")
                        requestRebind(component)
                        DiagnosticEngine.log(app, "REBIND", "requestRebind() succeeded")
                        true
                    } catch (e: Exception) {
                        DiagnosticEngine.log(app, "REBIND", "requestRebind() failed: ${e.message ?: e.javaClass.simpleName}", DiagnosticSeverity.FAIL)
                        lastErrorMsg = "系统拒绝重连请求：${e.message ?: e.javaClass.simpleName}"
                        lastErrorCritical = true
                        false
                    }
                }

                if (isForceReset) {
                    val (toggledOk, toggledErr) = withContext(Dispatchers.IO) {
                        ListenerHealthMonitor.restoreAndRefreshComponentSafely(
                            app,
                            forceToggle = true,
                            toggleGapMs = FORCE_RESET_TOGGLE_GAP_MS
                        )
                    }
                    if (!toggledOk) {
                        lastErrorMsg = toggledErr
                        lastErrorCritical = true
                        retryState.value = RetryState.REJECTED
                        syncHealth(app)
                        return@launch
                    }
                    lastErrorMsg = "已重置监听组件，等待系统重新绑定"
                    lastErrorCritical = false
                    syncHealth(app)
                    delay(FORCE_RESET_POST_DELAY_MS)
                }

                if (!ready()) return@launch
                if (!request()) {
                    retryState.value = RetryState.REJECTED
                    syncHealth(app)
                }
                delay(FIRST_RETRY_DELAY_MS)
                if (!ready()) return@launch
                if (request()) {
                    retryState.value = RetryState.SECOND
                    lastErrorMsg = "已向系统重新请求绑定，等待回调"
                    lastErrorCritical = false
                } else {
                    retryState.value = RetryState.REJECTED
                }
                syncHealth(app)
                delay(SECOND_RETRY_DELAY_MS)
                if (!ready()) return@launch
                if (retryState.value != RetryState.REJECTED) {
                    retryState.value = RetryState.TIMEOUT
                    lastErrorMsg = "系统未回调绑定，可能是受限设置或后台省电拦截"
                    lastErrorCritical = true
                }
                syncHealth(app)
                // 前台已给出明确处理方案，后台继续按温和退避节奏尝试恢复。
                for (pause in listOf(15_000L, 60_000L)) {
                    delay(pause)
                    if (!ready()) return@launch
                    request()
                }
                delay(5_000L)
                if (!ready()) return@launch
                val mochiApp = app as? MochiApp ?: return@launch
                val persistedConnectedAt = runCatching {
                    mochiApp.container.userPrefs.getSnapshot().lastListenerConnectedAt
                }.getOrDefault(0L)
                val everConnectedAt = maxOf(lastConnectedAtMs, persistedConnectedAt)
                if (everConnectedAt > 0L) lastConnectedAtMs = everConnectedAt
                val now = System.currentTimeMillis()
                if (ListenerHealthMonitor.shouldPostDisconnectWarning(
                        lastConnectedAt = everConnectedAt,
                        lastWarningAt = lastWarningAtMs,
                        nowMs = now,
                        stillDisconnected = ready()
                    )
                ) {
                    lastWarningAtMs = now
                    NotificationHelper.postListenerWarning(app)
                }
            }
        }

        @Synchronized fun refreshAccess(context: Context): Boolean {
            return refreshHealth(context).permissionGranted
        }

        // 仅观察本应用所在用户的通知授权设置，不轮询，也不读取通知内容。
        fun observeAccess(context: Context) {
            val app = context.applicationContext
            if (observerRegistered.compareAndSet(false, true)) {
                val observer = object : ContentObserver(Handler(Looper.getMainLooper())) {
                    override fun onChange(selfChange: Boolean) {
                        val snap = refreshHealth(app)
                        if (snap.permissionGranted) {
                            ListenerWatchdog.syncSchedule(app)
                            if (current == null) {
                                // 权限状态变更时取消旧休眠任务，立即发起新一轮 requestRebind
                                if (retries?.isActive == true) {
                                    retries?.cancel()
                                    retries = null
                                }
                                recover(app, RecoveryTrigger.SYSTEM_EVENT, scanIfLive = true)
                            }
                        } else {
                            ListenerWatchdog.cancelAll(app)
                            ListenerKeepAliveService.sync(app, enabled = ListenerKeepAliveService.isEnabledPref(app))
                        }
                    }
                }
                val ok = runCatching {
                    app.contentResolver.registerContentObserver(
                        Settings.Secure.getUriFor("enabled_notification_listeners"),
                        false,
                        observer
                    )
                }.isSuccess
                if (!ok) observerRegistered.set(false)
            }
            val mochiApp = app as? MochiApp
            if (mochiApp != null && lastConnectedAtMs <= 0L) {
                scope.launch {
                    val saved = runCatching { mochiApp.container.userPrefs.getSnapshot().lastListenerConnectedAt }.getOrDefault(0L)
                    if (saved > 0L && lastConnectedAtMs <= 0L) {
                        lastConnectedAtMs = saved
                        syncHealth(app)
                    }
                }
            }
            refreshHealth(app)
        }

        fun isListenerPermissionGranted(context: Context): Boolean {
            return ListenerHealthMonitor.isListenerPermissionGranted(context)
        }

        internal data class GroupSiblingCandidate(
            val packageName: String,
            val group: String?,
            val isGroupSummary: Boolean,
            val title: String,
            val body: String
        )

        /**
         * 仅当非 summary 通知携带显式 group 且内容含金额/交易信号时，才视为同组支付兄弟通知，
         * 防止微信普通聊天、支付宝蚂蚁森林等无关通知导致折叠的消费摘要被 GROUP_SUMMARY_SKIPPED 误丢弃。
         */
        internal fun findPaymentSiblingGroupKeys(candidates: List<GroupSiblingCandidate>): Set<String> {
            val result = HashSet<String>()
            for (c in candidates) {
                if (c.isGroupSummary) continue
                val group = c.group ?: continue
                if (AnchoredAmountExtractor.hasMoneySignal("${c.title}\n${c.body}")) {
                    result.add("${c.packageName}|$group")
                }
            }
            return result
        }

        internal fun collectPaymentSiblingGroupTokens(notifications: Iterable<StatusBarNotification>): Set<String> {
            val candidates = ArrayList<GroupSiblingCandidate>()
            for (sbn in notifications) {
                val n = sbn.notification ?: continue
                val isSummary = (n.flags and android.app.Notification.FLAG_GROUP_SUMMARY) != 0
                if (isSummary) continue
                val group = n.group ?: continue
                val payload = NotificationContentExtractor.fromStatusBarNotification(sbn)
                val extracted = NotificationContentExtractor.extract(payload, hasSiblingNonSummary = false)
                val combinedBody = buildString {
                    append(payload.text.orEmpty())
                    if (!payload.bigText.isNullOrBlank()) {
                        append('\n')
                        append(payload.bigText)
                    }
                    for (item in extracted.items) {
                        append('\n')
                        append(item.title)
                        append('\n')
                        append(item.body)
                    }
                }
                candidates.add(
                    GroupSiblingCandidate(
                        packageName = sbn.packageName.orEmpty(),
                        group = group,
                        isGroupSummary = false,
                        title = payload.title.orEmpty(),
                        body = combinedBody
                    )
                )
            }
            return findPaymentSiblingGroupKeys(candidates)
        }

        /**
         * 真实 Binder 探活：验证 activeNotifications 可访问且非 null。
         * 若检测到僵尸连接或未绑定，立即清理陈旧状态并触发 WATCHDOG 恢复。
         */
        fun checkLivenessAndRecover(context: Context, reason: String = "probe"): Boolean {
            val app = context.applicationContext
            val snap = refreshHealth(app)
            if (!snap.permissionGranted || !snap.componentEnabled) {
                return false
            }
            val svc = current ?: boundInstance
            if (svc != null) {
                fun probeOnce(): Pair<Array<StatusBarNotification>?, Exception?> {
                    return try {
                        svc.activeNotifications to null
                    } catch (e: Exception) {
                        null to e
                    }
                }

                var (probeSnapshot, probeErr) = probeOnce()
                if (probeSnapshot == null) {
                    val retried = probeOnce()
                    probeSnapshot = retried.first
                    probeErr = retried.second
                }

                if (probeSnapshot == null) {
                    val errDetail = if (probeErr != null) {
                        "${probeErr.javaClass.simpleName}: ${probeErr.message.orEmpty()}"
                    } else {
                        "null_activeNotifications"
                    }
                    val userErrMsg = if (probeErr != null) {
                        "检测到僵尸连接（${probeErr.javaClass.simpleName}），正在恢复"
                    } else {
                        "检测到僵尸连接（空快照），正在恢复"
                    }
                    DiagnosticEngine.log(
                        app,
                        "NLS",
                        "ZOMBIE_DETECTED reason=$reason err=$errDetail",
                        DiagnosticSeverity.FAIL
                    )
                    val needRecover = synchronized(this) {
                        if (current === svc || current == null) {
                            current = null
                            if (boundInstance === svc) boundInstance = null
                            live.value = false
                            lastErrorMsg = userErrMsg
                            lastErrorCritical = true
                            syncHealth(app)
                            true
                        } else {
                            false
                        }
                    }
                    if (needRecover) {
                        recover(app, RecoveryTrigger.WATCHDOG, scanIfLive = true)
                        return false
                    }
                    return true
                }
                if (current == null) {
                    markConnected(svc, triggerScan = false)
                }
                return true
            }
            DiagnosticEngine.log(
                app,
                "NLS",
                "PROBE_DISCONNECTED reason=$reason triggering watchdog recovery",
                DiagnosticSeverity.WARN
            )
            recover(app, RecoveryTrigger.WATCHDOG, scanIfLive = true)
            return false
        }

        fun probeActiveNotifications(context: Context): ActiveNotifSnapshot {
            val app = context.applicationContext
            val svc = current ?: boundInstance
                ?: return ActiveNotifSnapshot(
                    available = false,
                    totalCount = 0,
                    targetCount = 0,
                    errorMessage = "记录采样服务未连接，无法读取当前通知栏"
                )
            val snapshot = try {
                svc.activeNotifications
            } catch (e: Exception) {
                return ActiveNotifSnapshot(
                    available = false,
                    totalCount = 0,
                    targetCount = 0,
                    errorMessage = "读取当前通知栏失败：${e.message ?: e.javaClass.simpleName}"
                )
            } ?: return ActiveNotifSnapshot(
                available = false,
                totalCount = 0,
                targetCount = 0,
                errorMessage = "系统返回空的通知栏快照"
            )

            val mochiApp = app as? MochiApp
            val extraSources = mochiApp?.container?.notificationExtraSources.orEmpty()
            val parser = mochiApp?.container?.parser
            val nowMs = System.currentTimeMillis()
            val nonSummaryGroups = collectPaymentSiblingGroupTokens(snapshot.toList())

            val probedItems = mutableListOf<ActiveNotifProbeItem>()
            for (sbn in snapshot) {
                if (DiagnosticEngine.isSelfTestNotification(app, sbn)) continue
                val pkg = sbn.packageName.orEmpty()
                val isKnownSource = pkg == PKG_WECHAT || pkg == PKG_ALIPAY || pkg in extraSources
                val payload = NotificationContentExtractor.fromStatusBarNotification(sbn)
                val group = sbn.notification.group
                val hasSibling = payload.isGroupSummary && group != null && "$pkg|$group" in nonSummaryGroups
                val extracted = NotificationContentExtractor.extract(payload, hasSiblingNonSummary = hasSibling)
                val isFallbackMatch = !isKnownSource && extracted.items.any {
                    NotificationPrefilter.looksLikeUnlistedBankOrSmsNotification(
                        PaymentNotification.normalizeTitle(it.title),
                        it.body
                    )
                }
                if (!isKnownSource && !isFallbackMatch) continue
                val titleRaw = extracted.items.firstOrNull()?.title ?: payload.title.orEmpty()
                val bodyRaw = extracted.items.firstOrNull()?.body ?: payload.text.orEmpty()
                val fallbackTag = if (!isKnownSource) "[非白名单兜底] " else ""
                val summary = when {
                    extracted.groupSummarySkipped -> "分组摘要已跳过（存在同组子通知或纯计数摘要）"
                    extracted.items.isEmpty() -> "无正文内容（可能被系统/应用隐藏敏感内容）"
                    parser == null -> "${fallbackTag}解析器未就绪（仅展示提取预览）"
                    else -> {
                        val parts = extracted.items.mapIndexed { idx, item ->
                            val res = PaymentNotification.inspectAndBuild(
                                pkg = pkg,
                                title = item.title,
                                body = item.body,
                                key = item.key,
                                posted = payload.postTime,
                                now = nowMs,
                                extras = extraSources.keys,
                                parser = parser
                            )
                            val prefix = if (extracted.items.size > 1) "[${idx + 1}]" else ""
                            if (res.input != null) {
                                "${prefix}命中：${res.detail}"
                            } else {
                                "${prefix}拦截[${res.reason?.name ?: "DROP"}]：${res.detail}"
                            }
                        }
                        fallbackTag + parts.joinToString("；")
                    }
                }
                probedItems.add(
                    ActiveNotifProbeItem(
                        packageName = pkg,
                        isGroupSummary = payload.isGroupSummary,
                        flagsHex = "0x" + Integer.toHexString(payload.flags),
                        titlePreview = ListenerHealthMonitor.maskPreview(titleRaw, 40),
                        bodyPreview = ListenerHealthMonitor.maskPreview(bodyRaw, 60),
                        extrasKeys = payload.extrasKeys.joinToString(","),
                        inspectionSummary = summary
                    )
                )
            }
            return ActiveNotifSnapshot(
                available = true,
                totalCount = snapshot.size,
                targetCount = probedItems.size,
                items = probedItems
            )
        }
    }
}
