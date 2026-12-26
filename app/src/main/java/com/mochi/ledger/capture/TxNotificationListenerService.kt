package com.mochi.ledger.capture

import android.app.Notification
import android.content.ComponentName
import android.content.Context
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification
import com.mochi.ledger.MochiApp
import com.mochi.ledger.domain.model.*
import com.mochi.ledger.parser.PaymentNotification
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

class TxNotificationListenerService : NotificationListenerService() {
    override fun onListenerConnected() {
        super.onListenerConnected()
        current = this
        scanStatus.value = ""
        retryState.value = RetryState.IDLE
        live.value = true
        androidx.core.app.NotificationManagerCompat.from(this).cancel(920008)
        retries?.cancel()
        val prefs = (application as MochiApp).container.userPrefs
        scope.launch {
            prefs.setNotifDisconnected(false)
            prefs.setLastListenerConnectedAt(System.currentTimeMillis())
        }
        // 系统的连接回调有时早于设置项落盘；不能因第一次读到旧值而放弃补扫。
        scope.launch {
            for (pause in listOf(0L, 250L, 750L, 2_000L)) {
                delay(pause)
                if (current !== this@TxNotificationListenerService) return@launch
                if (refreshAccess(applicationContext)) {
                    scan()
                    return@launch
                }
            }
        }
    }

    private fun disconnected() {
        if (current !== this) return
        current = null
        live.value = false
        scanStatus.value = ""
        val prefs = (application as MochiApp).container.userPrefs
        scope.launch { prefs.setNotifDisconnected(true) }
        recover(applicationContext)
    }

    override fun onListenerDisconnected() {
        disconnected()
        super.onListenerDisconnected()
    }

    override fun onDestroy() {
        disconnected()
        super.onDestroy()
    }

    override fun onNotificationPosted(sbn: StatusBarNotification) {
        if (current === this) submit(listOf(sbn), false)
    }

    private fun scan() {
        scope.launch {
            if (current !== this@TxNotificationListenerService || !isListenerPermissionGranted(applicationContext)) return@launch
            scanStatus.value = "正在检查通知栏…"
            val snapshot = runCatching { activeNotifications }.getOrNull()
            if (snapshot == null) {
                scanStatus.value = "通知栏检查失败，请稍后重试"
                return@launch
            }
            submit(snapshot.sortedBy { it.postTime }, true)
        }
    }

    private fun submit(events: List<StatusBarNotification>, replay: Boolean) {
        val app = application as MochiApp
        scope.launch {
            serial.withLock {
                var added = 0
                var merged = 0
                var failed = false
                val c = app.container
                for (event in events) {
                    val pkg = event.packageName
                    if (pkg != PKG_WECHAT && pkg != PKG_ALIPAY && pkg !in c.notificationExtraSources) continue
                    if (!isListenerPermissionGranted(app)) break
                    try {
                        val n = event.notification
                        if (n.flags and Notification.FLAG_GROUP_SUMMARY != 0) continue
                        val extras = n.extras ?: continue
                        val title = extras.getCharSequence(Notification.EXTRA_TITLE)?.toString().orEmpty().trim()
                        val parts = linkedSetOf<String>()
                        fun add(cs: CharSequence?) {
                            val s = cs?.toString().orEmpty().trim()
                            if (s.isNotEmpty() && s != title) parts.add(s)
                        }
                        add(extras.getCharSequence(Notification.EXTRA_TEXT))
                        add(extras.getCharSequence(Notification.EXTRA_BIG_TEXT))
                        extras.getCharSequenceArray(Notification.EXTRA_TEXT_LINES)?.forEach { add(it) }
                        add(extras.getCharSequence(Notification.EXTRA_SUB_TEXT))
                        val input = PaymentNotification.build(pkg, title, parts.joinToString("\n"), event.key,
                            event.postTime, System.currentTimeMillis(), c.notificationExtraSources.keys, c.parser) ?: continue
                        c.repo.ensureSeedData()
                        val result = c.repo.ingest(input, batchSilent = replay)
                        when (result.decision) {
                            "NEW" -> added++
                            "MERGE" -> merged++
                        }
                    } catch (e: CancellationException) { throw e }
                    catch (_: Exception) { failed = true }
                }
                if (replay && current !== this@TxNotificationListenerService) return@withLock
                if (replay && added + merged > 0) runCatching { c.repo.checkBudgetAlerts() }
                if (failed) scanStatus.value = "部分通知未处理，请重新检查通知栏"
                else if (replay) {
                    val at = java.time.LocalTime.now(java.time.ZoneId.of("Asia/Shanghai")).format(java.time.format.DateTimeFormatter.ofPattern("HH:mm"))
                    scanStatus.value = "$at 已检查通知栏 · 新增 $added 笔，合并 $merged 笔"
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
        private val access = MutableStateFlow(false)
        val permission = access.asStateFlow()
        private val live = MutableStateFlow(false)
        val connected = live.asStateFlow()
        private val scanStatus = MutableStateFlow("")
        val lastScan = scanStatus.asStateFlow()
        @Volatile private var current: TxNotificationListenerService? = null
        private var retries: Job? = null

        private val retryState = MutableStateFlow(RetryState.IDLE)
        val retry = retryState.asStateFlow()

        // 手动重试必须抢占之前的长退避；状态只由当前任务和系统回调改变。
        @Synchronized fun recover(context: Context, scanIfLive: Boolean = false, manual: Boolean = false) {
            val app = context.applicationContext
            if (!refreshAccess(app)) return
            current?.let { if (scanIfLive) it.scan(); return }
            if (!manual && retries?.isActive == true) return
            retries?.cancel()
            retryState.value = RetryState.FIRST
            val component = ComponentName(app, TxNotificationListenerService::class.java)
            retries = scope.launch(Dispatchers.Main) {
                fun ready() = current == null && refreshAccess(app)
                fun request(): Boolean = runCatching { requestRebind(component) }.isSuccess
                if (!ready()) return@launch
                if (!request()) retryState.value = RetryState.REJECTED
                delay(3_000L)
                if (!ready()) return@launch
                retryState.value = if (request()) RetryState.SECOND else RetryState.REJECTED
                delay(5_000L)
                if (!ready()) return@launch
                if (retryState.value != RetryState.REJECTED) retryState.value = RetryState.TIMEOUT
                // 前台已给出明确处理方案，后台仍按原有节奏尝试恢复。
                for (pause in listOf(12_000L, 60_000L)) {
                    delay(pause)
                    if (!ready()) return@launch
                    request()
                }
                delay(5_000L)
                if (ready() && (app as MochiApp).container.userPrefs.getSnapshot().notifyTxEnabled && ready()) {
                    NotificationHelper.postListenerWarning(app)
                }
            }
        }

        @Synchronized fun refreshAccess(context: Context): Boolean {
            val granted = isListenerPermissionGranted(context)
            access.value = granted
            if (!granted) {
                retries?.cancel()
                retryState.value = RetryState.IDLE
                scanStatus.value = ""
            }
            return granted
        }

        // 仅观察本应用所在用户的通知授权设置，不轮询，也不读取通知内容。
        fun observeAccess(context: Context) {
            val app = context.applicationContext
            val observer = object : android.database.ContentObserver(android.os.Handler(android.os.Looper.getMainLooper())) {
                override fun onChange(selfChange: Boolean) {
                    val previous = access.value
                    if (refreshAccess(app) && !previous) recover(app, scanIfLive = true)
                }
            }
            runCatching {
                app.contentResolver.registerContentObserver(
                    android.provider.Settings.Secure.getUriFor("enabled_notification_listeners"), false, observer)
            }
            refreshAccess(app)
        }

        fun isListenerPermissionGranted(context: Context): Boolean {
            if (android.os.Build.VERSION.SDK_INT >= 27) {
                val granted = runCatching {
                    context.getSystemService(android.app.NotificationManager::class.java)
                        .isNotificationListenerAccessGranted(ComponentName(context, TxNotificationListenerService::class.java))
                }.getOrNull()
                if (granted != null) return granted
            }
            val expected = ComponentName(context, TxNotificationListenerService::class.java)
            return runCatching {
                android.provider.Settings.Secure.getString(context.contentResolver, "enabled_notification_listeners")
                    .orEmpty().split(':').any { ComponentName.unflattenFromString(it) == expected }
            }.getOrDefault(false)
        }
    }
}
