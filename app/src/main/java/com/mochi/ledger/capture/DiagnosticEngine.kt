package com.mochi.ledger.capture

import android.app.Notification
import android.content.Context
import android.os.Build
import android.service.notification.StatusBarNotification
import androidx.core.app.NotificationManagerCompat
import com.mochi.ledger.BuildConfig
import com.mochi.ledger.CrashLogger
import com.mochi.ledger.MochiApp
import com.mochi.ledger.domain.model.PKG_ALIPAY
import com.mochi.ledger.domain.model.PKG_WECHAT
import com.mochi.ledger.parser.AnchoredAmountExtractor
import com.mochi.ledger.parser.MoneyUtils
import com.mochi.ledger.parser.ParseResult
import com.mochi.ledger.parser.ParsedKind
import com.mochi.ledger.parser.PaymentNotification
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.UUID
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

enum class DiagnosticSeverity { PASS, WARN, FAIL }

data class DiagnosticCheckItem(
    val id: String,
    val title: String,
    val statusText: String,
    val severity: DiagnosticSeverity,
    val detail: String,
    val actionHint: String? = null
)

data class DiagnosticEvent(
    val timestampMs: Long,
    val tag: String,
    val message: String,
    val level: DiagnosticSeverity = DiagnosticSeverity.PASS
)

data class ActiveNotifProbeItem(
    val packageName: String,
    val isGroupSummary: Boolean,
    val flagsHex: String,
    val titlePreview: String,
    val bodyPreview: String,
    val extrasKeys: String,
    val inspectionSummary: String
)

data class ActiveNotifSnapshot(
    val available: Boolean,
    val totalCount: Int,
    val targetCount: Int,
    val errorMessage: String? = null,
    val items: List<ActiveNotifProbeItem> = emptyList()
)

data class LoopbackTestResult(
    val success: Boolean,
    val latencyMs: Long,
    val stage: String,
    val message: String
)

data class StabilityMetricsSnapshot(
    val dbSizeBytes: Long = 0L,
    val rawEventCount: Int = 0,
    val prunableIgnoreRawCount: Int = 0,
    val bgExceptionCount: Int = 0,
    val lastPruneRemovedCount: Int = 0,
    val lastPruneAtMs: Long = 0L,
    val keepAliveBlockedCount: Int = 0
)

data class DiagnosticReportSnapshot(
    val appVersion: String,
    val deviceInfo: String,
    val generatedAtMs: Long,
    val checks: List<DiagnosticCheckItem>,
    val totalAnyNotifReceived: Int,
    val lastAnyNotifAtMs: Long,
    val lastTargetNotifAtMs: Long,
    val activeSnapshot: ActiveNotifSnapshot,
    val crashLogPreview: String?,
    val stability: StabilityMetricsSnapshot? = null
)

object DiagnosticEngine {
    internal const val MAX_EVENTS = 120
    internal const val EVENTS_FILE_NAME = "mochi_diag_events.log"
    internal const val OTHER_PKG_LOG_THROTTLE_MS = 60_000L
    private const val CRASH_PREVIEW_MAX_LEN = 1_500
    private const val SHARE_EVENT_LIMIT = 30
    private const val SHARE_DIAG_LIMIT = 20

    private val ioExecutor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "mochi-diag-io").apply { isDaemon = true }
    }

    private val eventLock = Any()
    private val eventsState = MutableStateFlow<List<DiagnosticEvent>>(emptyList())
    val events: StateFlow<List<DiagnosticEvent>> = eventsState.asStateFlow()

    private val initialized = AtomicBoolean(false)
    @Volatile private var appContext: Context? = null

    private val totalAnyNotifReceived = AtomicInteger(0)
    private val lastAnyNotifAtMs = AtomicLong(0L)
    private val lastTargetNotifAtMs = AtomicLong(0L)
    private val lastOtherPkgLogAtMs = AtomicLong(0L)
    private val hasLoggedOtherPkg = AtomicBoolean(false)

    private val loopbackLock = Any()
    @Volatile private var pendingLoopbackToken: String? = null
    @Volatile private var pendingLoopbackStartMs: Long = 0L
    @Volatile private var pendingLoopbackDeferred: CompletableDeferred<Long>? = null

    private val lastPruneRemovedCount = AtomicInteger(0)
    private val lastPruneAtMs = AtomicLong(0L)
    private val lastRawEventCount = AtomicInteger(0)
    private val lastPrunableIgnoreRawCount = AtomicInteger(0)

    fun recordPruneResult(removedCount: Int, atMs: Long = System.currentTimeMillis()) {
        lastPruneRemovedCount.set(removedCount.coerceAtLeast(0))
        lastPruneAtMs.set(atMs.coerceAtLeast(0L))
    }

    internal fun getLastPruneResult(): Pair<Int, Long> =
        lastPruneRemovedCount.get() to lastPruneAtMs.get()

    internal fun computeDatabaseTotalBytes(context: Context, dbName: String = "mochi_ledger.db"): Long =
        runCatching {
            val base = context.getDatabasePath(dbName)
            val candidates = listOf(
                base,
                File("${base.path}-wal"),
                File("${base.path}-shm")
            )
            candidates.sumOf { f -> if (f.exists() && f.isFile) f.length().coerceAtLeast(0L) else 0L }
        }.getOrDefault(0L)

    suspend fun collectStabilityMetrics(context: Context): StabilityMetricsSnapshot =
        withContext(Dispatchers.IO) {
            val app = context.applicationContext ?: context
            val dbSize = runCatching { computeDatabaseTotalBytes(app) }.getOrDefault(0L)
            val storageStats = runCatching {
                val mochiApp = app as? MochiApp
                mochiApp?.container?.repo?.getStorageStats()
            }.getOrNull()
            val rawCount = storageStats?.first ?: lastRawEventCount.get()
            val prunableCount = storageStats?.second ?: lastPrunableIgnoreRawCount.get()
            if (storageStats != null) {
                lastRawEventCount.set(storageStats.first.coerceAtLeast(0))
                lastPrunableIgnoreRawCount.set(storageStats.second.coerceAtLeast(0))
            }
            val bgExCount = runCatching { CrashLogger.getBackgroundExceptionCount(app) }.getOrDefault(0)
            val blockedCount = runCatching { ListenerKeepAliveService.getBlockedCount(app) }.getOrDefault(0)
            StabilityMetricsSnapshot(
                dbSizeBytes = dbSize,
                rawEventCount = rawCount.coerceAtLeast(0),
                prunableIgnoreRawCount = prunableCount.coerceAtLeast(0),
                bgExceptionCount = bgExCount.coerceAtLeast(0),
                lastPruneRemovedCount = lastPruneRemovedCount.get(),
                lastPruneAtMs = lastPruneAtMs.get(),
                keepAliveBlockedCount = blockedCount.coerceAtLeast(0)
            )
        }

    private fun collectStabilityMetricsQuick(context: Context): StabilityMetricsSnapshot {
        val app = context.applicationContext ?: context
        val dbSize = runCatching { computeDatabaseTotalBytes(app) }.getOrDefault(0L)
        val bgExCount = runCatching { CrashLogger.getBackgroundExceptionCount(app) }.getOrDefault(0)
        val blockedCount = runCatching { ListenerKeepAliveService.getBlockedCount(app) }.getOrDefault(0)
        return StabilityMetricsSnapshot(
            dbSizeBytes = dbSize,
            rawEventCount = lastRawEventCount.get(),
            prunableIgnoreRawCount = lastPrunableIgnoreRawCount.get(),
            bgExceptionCount = bgExCount.coerceAtLeast(0),
            lastPruneRemovedCount = lastPruneRemovedCount.get(),
            lastPruneAtMs = lastPruneAtMs.get(),
            keepAliveBlockedCount = blockedCount.coerceAtLeast(0)
        )
    }

    internal fun formatBytes(bytes: Long): String {
        val safe = bytes.coerceAtLeast(0L)
        return when {
            safe >= 1024L * 1024L -> String.format(Locale.US, "%.2f MB", safe / (1024.0 * 1024.0))
            safe >= 1024L -> String.format(Locale.US, "%.1f KB", safe / 1024.0)
            else -> "$safe B"
        }
    }

    private fun eventsFile(context: Context): File? = runCatching {
        val dir = context.applicationContext?.filesDir ?: return null
        File(dir, EVENTS_FILE_NAME)
    }.getOrNull()

    internal fun serializeEventLine(event: DiagnosticEvent): String {
        val safeTag = event.tag.replace("\r", " ").replace("\n", " ").replace("|", "/").trim()
        val safeMsg = event.message.replace("\r", " ").replace("\n", " ").replace("|", "/").trim()
        return "${event.timestampMs}|${event.level.name}|$safeTag|$safeMsg"
    }

    internal fun parseEventLine(line: String): DiagnosticEvent? {
        if (line.isBlank()) return null
        val parts = line.split('|', limit = 4)
        if (parts.size < 4) return null
        val ts = parts[0].toLongOrNull() ?: return null
        val level = runCatching { DiagnosticSeverity.valueOf(parts[1]) }.getOrDefault(DiagnosticSeverity.PASS)
        return DiagnosticEvent(
            timestampMs = ts,
            level = level,
            tag = parts[2],
            message = parts[3]
        )
    }

    internal fun appendEventWithCap(
        existing: List<DiagnosticEvent>,
        event: DiagnosticEvent,
        maxSize: Int = MAX_EVENTS
    ): List<DiagnosticEvent> {
        val combined = existing + event
        return if (combined.size > maxSize) combined.takeLast(maxSize) else combined
    }

    internal fun loadEventsFromFile(file: File, maxSize: Int = MAX_EVENTS): List<DiagnosticEvent> {
        if (!file.exists()) return emptyList()
        return runCatching {
            file.readLines(Charsets.UTF_8)
                .mapNotNull { parseEventLine(it) }
                .takeLast(maxSize)
        }.getOrDefault(emptyList())
    }

    internal fun persistEventsToFile(file: File, list: List<DiagnosticEvent>, maxSize: Int = MAX_EVENTS) {
        runCatching {
            file.parentFile?.mkdirs()
            val trimmed = if (list.size > maxSize) list.takeLast(maxSize) else list
            val content = if (trimmed.isEmpty()) {
                ""
            } else {
                trimmed.joinToString("\n") { serializeEventLine(it) } + "\n"
            }
            val tmp = File(file.parentFile, "${file.name}.tmp")
            tmp.writeText(content, Charsets.UTF_8)
            if (!tmp.renameTo(file)) {
                file.writeText(content, Charsets.UTF_8)
                runCatching { tmp.delete() }
            }
        }
    }

    internal fun matchesSelfTestToken(text: String, expectedToken: String): Boolean {
        if (expectedToken.isBlank() || text.isBlank()) return false
        return text.contains("${NotificationHelper.SELF_TEST_MARKER}$expectedToken")
    }

    fun init(context: Context) {
        val app = context.applicationContext
        appContext = app
        if (initialized.compareAndSet(false, true)) {
            val file = eventsFile(app)
            val loaded = if (file != null) loadEventsFromFile(file, MAX_EVENTS) else emptyList()
            synchronized(eventLock) {
                val merged = (loaded + eventsState.value).takeLast(MAX_EVENTS)
                eventsState.value = merged
            }
        }
    }

    fun log(
        context: Context?,
        tag: String,
        message: String,
        level: DiagnosticSeverity = DiagnosticSeverity.PASS
    ) {
        val ctx = context?.applicationContext ?: appContext
        if (ctx != null && appContext == null) {
            appContext = ctx
        }
        val event = DiagnosticEvent(
            timestampMs = System.currentTimeMillis(),
            tag = tag,
            message = message,
            level = level
        )
        val snapshot: List<DiagnosticEvent>
        synchronized(eventLock) {
            snapshot = appendEventWithCap(eventsState.value, event, MAX_EVENTS)
            eventsState.value = snapshot
        }
        if (ctx != null) {
            val file = eventsFile(ctx)
            if (file != null) {
                ioExecutor.execute {
                    persistEventsToFile(file, snapshot, MAX_EVENTS)
                }
            }
        }
    }

    fun clearEvents(context: Context) {
        val app = context.applicationContext
        synchronized(eventLock) {
            eventsState.value = emptyList()
        }
        val file = eventsFile(app)
        if (file != null) {
            ioExecutor.execute {
                runCatching {
                    if (file.exists()) file.delete()
                }
            }
        }
    }

    fun recordAnyNotificationArrival(pkg: String, isTarget: Boolean, context: Context? = null) {
        val now = System.currentTimeMillis()
        val count = totalAnyNotifReceived.incrementAndGet()
        lastAnyNotifAtMs.set(now)
        if (isTarget) {
            lastTargetNotifAtMs.set(now)
        } else {
            val isFirst = hasLoggedOtherPkg.compareAndSet(false, true)
            val prev = lastOtherPkgLogAtMs.get()
            val shouldLog = isFirst || (now - prev) >= OTHER_PKG_LOG_THROTTLE_MS
            if (shouldLog && (isFirst || lastOtherPkgLogAtMs.compareAndSet(prev, now))) {
                if (isFirst) lastOtherPkgLogAtMs.set(now)
                log(
                    context = context ?: appContext,
                    tag = "NOTIF_OTHER_PKG",
                    message = "收到非白名单通知（不存正文）：$pkg · 累计 $count 条",
                    level = DiagnosticSeverity.PASS
                )
            }
        }
    }

    internal fun isSelfTestNotification(context: Context, sbn: StatusBarNotification): Boolean {
        if (sbn.packageName != context.packageName) return false
        if (sbn.id == NotificationHelper.SELF_TEST_ID) return true
        val combined = readCombinedNotificationText(sbn)
        return combined.contains(NotificationHelper.SELF_TEST_MARKER)
    }

    private fun readCombinedNotificationText(sbn: StatusBarNotification): String {
        val n = sbn.notification ?: return ""
        val extras = n.extras
        return buildString {
            extras?.getCharSequence(Notification.EXTRA_TITLE)?.let { append(it).append('\n') }
            extras?.getCharSequence(Notification.EXTRA_TEXT)?.let { append(it).append('\n') }
            extras?.getCharSequence(Notification.EXTRA_BIG_TEXT)?.let { append(it).append('\n') }
            n.tickerText?.let { append(it) }
        }
    }

    fun tryHandleSelfTestNotification(context: Context, sbn: StatusBarNotification): Boolean {
        if (!isSelfTestNotification(context, sbn)) return false
        val app = context.applicationContext
        val combined = readCombinedNotificationText(sbn)
        NotificationHelper.cancelSelfTestNotification(app)
        if (sbn.id != NotificationHelper.SELF_TEST_ID) {
            runCatching { NotificationManagerCompat.from(app).cancel(sbn.tag, sbn.id) }
        }
        var matchedLatencyMs: Long? = null
        synchronized(loopbackLock) {
            val expected = pendingLoopbackToken
            val deferred = pendingLoopbackDeferred
            if (expected != null && deferred != null && matchesSelfTestToken(combined, expected)) {
                val latency = (System.currentTimeMillis() - pendingLoopbackStartMs).coerceAtLeast(0L)
                pendingLoopbackToken = null
                pendingLoopbackDeferred = null
                pendingLoopbackStartMs = 0L
                matchedLatencyMs = latency
                deferred.complete(latency)
            }
        }
        if (matchedLatencyMs != null) {
            log(app, "LOOPBACK", "收到自检回环通知（${matchedLatencyMs}ms）", DiagnosticSeverity.PASS)
        }
        return true
    }

    fun collectSnapshot(context: Context): DiagnosticReportSnapshot {
        val app = context.applicationContext
        val now = System.currentTimeMillis()
        val health = TxNotificationListenerService.refreshHealth(app)
        val postNotifEnabled = runCatching {
            NotificationManagerCompat.from(app).areNotificationsEnabled()
        }.getOrDefault(false)
        val keepAlivePref = ListenerKeepAliveService.isEnabledPref(app)
        val keepAliveRunning = ListenerKeepAliveService.isRunning.value
        val totalAny = totalAnyNotifReceived.get()
        val lastAny = lastAnyNotifAtMs.get()
        val lastTarget = lastTargetNotifAtMs.get()
        val crashRaw = runCatching { CrashLogger.readCrashLog(app) }.getOrNull()
        val crashPreview = crashRaw?.take(CRASH_PREVIEW_MAX_LEN)
        val activeSnapshot = TxNotificationListenerService.probeActiveNotifications(app)

        val checks = listOf(
            buildPermCheck(health),
            buildComponentCheck(health),
            buildBoundCheck(health),
            buildPostNotifCheck(postNotifEnabled),
            buildBatteryOptCheck(health),
            buildKeepAliveCheck(keepAlivePref, keepAliveRunning, health.permissionGranted),
            buildTrafficCheck(health, totalAny, lastAny, lastTarget),
            buildCrashCheck(crashRaw)
        )

        val appVersion = "v${BuildConfig.VERSION_NAME} (${BuildConfig.VERSION_CODE})"
        val deviceInfo = "${Build.MANUFACTURER} ${Build.MODEL} / Android ${Build.VERSION.RELEASE} (SDK ${Build.VERSION.SDK_INT}) / ${Build.DISPLAY}"

        return DiagnosticReportSnapshot(
            appVersion = appVersion,
            deviceInfo = deviceInfo,
            generatedAtMs = now,
            checks = checks,
            totalAnyNotifReceived = totalAny,
            lastAnyNotifAtMs = lastAny,
            lastTargetNotifAtMs = lastTarget,
            activeSnapshot = activeSnapshot,
            crashLogPreview = crashPreview
        )
    }

    private fun buildPermCheck(health: ListenerHealthState): DiagnosticCheckItem =
        if (health.permissionGranted) {
            DiagnosticCheckItem(
                id = "perm_listener",
                title = "通知使用权",
                statusText = "已授权",
                severity = DiagnosticSeverity.PASS,
                detail = "系统已允许 Mochi 读取通知内容（仅本地解析，不联网）。"
            )
        } else {
            val hint = if (health.restrictedSettingsSuspected) {
                "Android 13+ 侧载安装请先在「应用信息 → 右上角 → 允许受限设置」解锁，再开启通知使用权。"
            } else {
                "请前往系统「通知使用权」开启 Mochi 记账。"
            }
            DiagnosticCheckItem(
                id = "perm_listener",
                title = "通知使用权",
                statusText = "未授权",
                severity = DiagnosticSeverity.FAIL,
                detail = "未获得通知使用权，自动记账无法工作。",
                actionHint = hint
            )
        }

    private fun buildComponentCheck(health: ListenerHealthState): DiagnosticCheckItem =
        if (health.componentEnabled) {
            DiagnosticCheckItem(
                id = "component_enabled",
                title = "记录采样组件",
                statusText = "已启用",
                severity = DiagnosticSeverity.PASS,
                detail = "TxNotificationListenerService 组件处于可绑定状态。"
            )
        } else {
            DiagnosticCheckItem(
                id = "component_enabled",
                title = "记录采样组件",
                statusText = "已禁用",
                severity = DiagnosticSeverity.FAIL,
                detail = "采样服务组件被系统或异常禁用，系统不会派发通知。",
                actionHint = "请点击「重置并重连」或重装应用恢复组件。"
            )
        }

    private fun buildBoundCheck(health: ListenerHealthState): DiagnosticCheckItem = when {
        health.isLive -> DiagnosticCheckItem(
            id = "system_bound",
            title = "系统服务绑定态",
            statusText = "已完全连接",
            severity = DiagnosticSeverity.PASS,
            detail = "已收到 onListenerConnected 回调，正在实时监听通知。"
        )
        health.isSystemBound -> DiagnosticCheckItem(
            id = "system_bound",
            title = "系统服务绑定态",
            statusText = "已绑定待连接",
            severity = DiagnosticSeverity.WARN,
            detail = "已完成 onBind，正在等待系统回调 onListenerConnected（部分 ROM 会延迟或卡住）。",
            actionHint = "请尝试执行「通道环回自检」验证实际派发，或关闭再开启通知使用权。"
        )
        health.permissionGranted -> DiagnosticCheckItem(
            id = "system_bound",
            title = "系统服务绑定态",
            statusText = "未绑定",
            severity = DiagnosticSeverity.FAIL,
            detail = "已授权但系统尚未绑定采样服务（${health.lastError ?: health.status.binding}）。",
            actionHint = "请点击「立即重连」，或检查系统自启动与后台冻结策略。"
        )
        else -> DiagnosticCheckItem(
            id = "system_bound",
            title = "系统服务绑定态",
            statusText = "未启动",
            severity = DiagnosticSeverity.FAIL,
            detail = "请先开启通知使用权。"
        )
    }

    private fun buildPostNotifCheck(enabled: Boolean): DiagnosticCheckItem =
        if (enabled) {
            DiagnosticCheckItem(
                id = "post_notif",
                title = "应用通知发送权限",
                statusText = "已开启",
                severity = DiagnosticSeverity.PASS,
                detail = "可正常发送记账轻提醒、守护通知及通道环回自检通知。"
            )
        } else {
            DiagnosticCheckItem(
                id = "post_notif",
                title = "应用通知发送权限",
                statusText = "未开启",
                severity = DiagnosticSeverity.WARN,
                detail = "无法发送自检通知和入账提醒（不影响监听其他 App，但会导致无法执行环回自检）。",
                actionHint = "请在系统设置中开启 Mochi 记账的通知权限。"
            )
        }

    private fun buildBatteryOptCheck(health: ListenerHealthState): DiagnosticCheckItem =
        if (health.ignoringBatteryOptimizations) {
            DiagnosticCheckItem(
                id = "battery_opt",
                title = "忽略电池优化",
                statusText = "已加白名单",
                severity = DiagnosticSeverity.PASS,
                detail = "已忽略电池优化，后台存活更稳定。"
            )
        } else {
            DiagnosticCheckItem(
                id = "battery_opt",
                title = "忽略电池优化",
                statusText = "受限中",
                severity = DiagnosticSeverity.WARN,
                detail = "未加入电池优化白名单，息屏或后台运行后可能被系统冻结断连。",
                actionHint = "建议设为「无限制 / 忽略电池优化」。"
            )
        }

    private fun buildKeepAliveCheck(
        prefEnabled: Boolean,
        isRunning: Boolean,
        permissionGranted: Boolean
    ): DiagnosticCheckItem = when {
        !prefEnabled -> DiagnosticCheckItem(
            id = "keep_alive",
            title = "常驻保活前台服务",
            statusText = "已关闭",
            severity = DiagnosticSeverity.WARN,
            detail = "用户已关闭后台守护服务，在国产 ROM 上更容易被清理断连。",
            actionHint = "如遇断连，建议开启「后台常驻守护」。"
        )
        isRunning -> DiagnosticCheckItem(
            id = "keep_alive",
            title = "常驻保活前台服务",
            statusText = "运行中",
            severity = DiagnosticSeverity.PASS,
            detail = "静默前台守护服务正在运行，降低系统回收风险。"
        )
        permissionGranted -> DiagnosticCheckItem(
            id = "keep_alive",
            title = "常驻保活前台服务",
            statusText = "已开启未运行",
            severity = DiagnosticSeverity.WARN,
            detail = "开关已开启但服务尚未启动（可能受电池优化或后台启动限制影响）。",
            actionHint = "返回首页或点击「立即重连」并加入电池优化白名单。"
        )
        else -> DiagnosticCheckItem(
            id = "keep_alive",
            title = "常驻保活前台服务",
            statusText = "待授权启动",
            severity = DiagnosticSeverity.WARN,
            detail = "开启通知使用权后将自动启动守护。"
        )
    }

    private fun buildTrafficCheck(
        health: ListenerHealthState,
        totalAny: Int,
        lastAnyAtMs: Long,
        lastTargetAtMs: Long
    ): DiagnosticCheckItem = when {
        totalAny > 0 -> {
            val anyTime = formatShortTime(lastAnyAtMs)
            val targetTime = if (lastTargetAtMs > 0L) formatShortTime(lastTargetAtMs) else "暂无"
            DiagnosticCheckItem(
                id = "notif_traffic",
                title = "实时通知接收心跳",
                statusText = "已收到 $totalAny 条",
                severity = DiagnosticSeverity.PASS,
                detail = "最近任意通知：$anyTime · 最近白名单支付/短信通知：$targetTime。"
            )
        }
        health.isLive || health.isSystemBound -> DiagnosticCheckItem(
            id = "notif_traffic",
            title = "实时通知接收心跳",
            statusText = "暂无到达",
            severity = DiagnosticSeverity.WARN,
            detail = "当前进程启动后收到 0 条通知回调，尚不能证明系统实际在派发通知。",
            actionHint = "请点击「通道环回自检」立刻验证系统派发通道是否畅通。"
        )
        else -> DiagnosticCheckItem(
            id = "notif_traffic",
            title = "实时通知接收心跳",
            statusText = "未连接",
            severity = DiagnosticSeverity.FAIL,
            detail = "服务未连接，累计接收 0 条通知。"
        )
    }

    private fun buildCrashCheck(crashRaw: String?): DiagnosticCheckItem =
        if (crashRaw.isNullOrBlank()) {
            DiagnosticCheckItem(
                id = "crash_log",
                title = "最近异常/崩溃日志",
                statusText = "无异常",
                severity = DiagnosticSeverity.PASS,
                detail = "未检测到崩溃或后台异常记录。"
            )
        } else {
            val firstLine = crashRaw.lineSequence().firstOrNull { it.isNotBlank() }?.take(80).orEmpty()
            DiagnosticCheckItem(
                id = "crash_log",
                title = "最近异常/崩溃日志",
                statusText = "有记录",
                severity = DiagnosticSeverity.WARN,
                detail = "发现异常日志：$firstLine",
                actionHint = "请复制完整诊断报告查看崩溃摘要并反馈排查。"
            )
        }

    suspend fun runLoopbackSelfTest(context: Context, timeoutMs: Long = 3_500L): LoopbackTestResult {
        val app = context.applicationContext
        val health = TxNotificationListenerService.refreshHealth(app)
        if (!health.permissionGranted) {
            log(app, "LOOPBACK", "自检前置失败：未开启通知使用权", DiagnosticSeverity.FAIL)
            return LoopbackTestResult(
                success = false,
                latencyMs = 0L,
                stage = "PRECHECK",
                message = "未开启通知使用权，请先在系统设置中授权 Mochi 记账。"
            )
        }
        if (!health.componentEnabled) {
            log(app, "LOOPBACK", "自检前置失败：采样组件已禁用", DiagnosticSeverity.FAIL)
            return LoopbackTestResult(
                success = false,
                latencyMs = 0L,
                stage = "PRECHECK",
                message = "记录采样组件处于禁用状态，请点击「重置并重连」恢复后再试。"
            )
        }
        val canPost = runCatching {
            NotificationManagerCompat.from(app).areNotificationsEnabled()
        }.getOrDefault(false)
        if (!canPost) {
            log(app, "LOOPBACK", "自检前置失败：应用通知权限未开启", DiagnosticSeverity.FAIL)
            return LoopbackTestResult(
                success = false,
                latencyMs = 0L,
                stage = "PRECHECK",
                message = "应用自身通知发送权限未开启，请先允许 Mochi 发送通知再执行自检。"
            )
        }

        val token = UUID.randomUUID().toString().replace("-", "").take(12)
        val deferred = CompletableDeferred<Long>()
        val startMs = System.currentTimeMillis()
        synchronized(loopbackLock) {
            pendingLoopbackDeferred?.cancel()
            pendingLoopbackToken = token
            pendingLoopbackStartMs = startMs
            pendingLoopbackDeferred = deferred
        }

        log(app, "LOOPBACK", "发出通道环回自检通知 (token=$token)", DiagnosticSeverity.PASS)
        val posted = NotificationHelper.postSelfTestNotification(app, token)
        if (!posted) {
            synchronized(loopbackLock) {
                if (pendingLoopbackToken == token) {
                    pendingLoopbackToken = null
                    pendingLoopbackDeferred = null
                    pendingLoopbackStartMs = 0L
                }
            }
            log(app, "LOOPBACK", "自检失败：通知发送被拒绝", DiagnosticSeverity.FAIL)
            return LoopbackTestResult(
                success = false,
                latencyMs = 0L,
                stage = "PRECHECK",
                message = "系统拒绝发送自检通知，请确认通知权限及「自动入账轻提醒」渠道未被关闭。"
            )
        }

        val latency = withTimeoutOrNull(timeoutMs.coerceAtLeast(500L)) {
            deferred.await()
        }
        if (latency != null) {
            NotificationHelper.cancelSelfTestNotification(app)
            return LoopbackTestResult(
                success = true,
                latencyMs = latency,
                stage = "RECEIVED",
                message = "通道正常！系统在 ${latency}ms 内将通知实时派发到了 Mochi 记录采样服务。"
            )
        }

        NotificationHelper.cancelSelfTestNotification(app)
        val elapsed = (System.currentTimeMillis() - startMs).coerceAtLeast(timeoutMs)
        synchronized(loopbackLock) {
            if (pendingLoopbackToken == token) {
                pendingLoopbackToken = null
                pendingLoopbackDeferred = null
                pendingLoopbackStartMs = 0L
            }
        }
        val currentHealth = TxNotificationListenerService.refreshHealth(app)
        val timeoutMsg = when {
            currentHealth.isLive || currentHealth.isSystemBound ->
                "等待 ${elapsed}ms 超时：服务已绑定但未收到系统派发，疑似系统通知过滤、静默通道被屏蔽或后台冻结。"
            else ->
                "等待 ${elapsed}ms 超时：记录采样未连接，请重新开关通知使用权或开启自启动。"
        }
        log(app, "LOOPBACK", timeoutMsg, DiagnosticSeverity.FAIL)
        return LoopbackTestResult(
            success = false,
            latencyMs = elapsed,
            stage = "TIMEOUT",
            message = timeoutMsg
        )
    }

    fun runSampleParseTest(
        context: Context,
        packageName: String,
        title: String,
        body: String
    ): String {
        val pkg = packageName.trim()
        val app = context.applicationContext as? MochiApp
            ?: return "无法获取应用容器，请稍后重试。"
        val parser = app.container.parser
        val extras = app.container.notificationExtraSources
        val isPlatform = pkg == PKG_WECHAT || pkg == PKG_ALIPAY
        val isExtra = pkg in extras
        val now = System.currentTimeMillis()
        val normalizedTitle = PaymentNotification.normalizeTitle(title)
        val combinedText = "$normalizedTitle\n$body"
        val hasMoneySignal = AnchoredAmountExtractor.hasMoneySignal(combinedText)
        val extractedCents = AnchoredAmountExtractor.extract(combinedText)
        val inspection = PaymentNotification.inspectAndBuild(
            pkg = pkg,
            title = title,
            body = body,
            key = "sandbox-test",
            posted = now,
            now = now,
            extras = extras.keys,
            parser = parser
        )
        val parsed = parser.parse(pkg, normalizedTitle, body, now, now)

        return buildString {
            appendLine("【沙箱只读试测结果（未写入账本）】")
            appendLine(
                when {
                    pkg == PKG_WECHAT -> "包名来源：微信（核心白名单）"
                    pkg == PKG_ALIPAY -> "包名来源：支付宝（核心白名单）"
                    isExtra -> "包名来源：${extras[pkg]}（附加白名单：$pkg）"
                    else -> "包名来源：不在白名单（$pkg）"
                }
            )
            appendLine("标准化标题：${normalizedTitle.ifBlank { "（空）" }}")
            appendLine(
                "金额检测：${if (hasMoneySignal) "有金额信号" else "无金额信号"}" +
                    if (extractedCents != null) " · 提取值 ${MoneyUtils.formatYuan(extractedCents)}" else " · 未提取到具体金额"
            )
            if (inspection.input != null) {
                appendLine("准入过滤：通过（${inspection.detail}）")
            } else {
                appendLine("准入过滤：拦截 [${inspection.reason?.name ?: "UNKNOWN"}] ${inspection.detail}")
            }
            when (parsed) {
                is ParseResult.Ok -> {
                    val dir = when (parsed.tx.kind) {
                        ParsedKind.EXPENSE -> "支出"
                        ParsedKind.INCOME -> "收入"
                        ParsedKind.REFUND -> "退款"
                    }
                    appendLine("规则解析：命中 rule=${parsed.ruleId}")
                    appendLine("  方向：$dir · 金额：${MoneyUtils.formatYuan(parsed.tx.amountCents)}")
                    appendLine("  商户：${parsed.tx.merchant ?: "（未提取）"} · 方式：${parsed.tx.payMethod ?: "（未提取）"}")
                    if (!parsed.tx.orderNo.isNullOrBlank()) {
                        appendLine("  单号：${parsed.tx.orderNo}")
                    }
                }
                is ParseResult.Fail -> {
                    appendLine("规则解析：失败（${parsed.reason}）")
                }
            }
            if (!isPlatform && !isExtra) {
                append("提示：该包名不在白名单中，真实通知到达时会被忽略。")
            }
        }.trimEnd()
    }

    fun buildShareableReport(
        context: Context,
        snapshot: DiagnosticReportSnapshot,
        loopback: LoopbackTestResult?,
        diagnostics: List<CaptureDiagnosticRecord>
    ): String {
        val recentEvents = events.value.takeLast(SHARE_EVENT_LIMIT)
        val stability = snapshot.stability ?: runCatching { collectStabilityMetricsQuick(context) }.getOrNull()
        return buildShareableReportInternal(snapshot, loopback, recentEvents, diagnostics.takeLast(SHARE_DIAG_LIMIT), stability)
    }

    internal fun buildShareableReportInternal(
        snapshot: DiagnosticReportSnapshot,
        loopback: LoopbackTestResult?,
        recentEvents: List<DiagnosticEvent>,
        recentDiagnostics: List<CaptureDiagnosticRecord>,
        stability: StabilityMetricsSnapshot? = snapshot.stability
    ): String {
        val timeFmt = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.CHINA)
        return buildString {
            appendLine("=== Mochi 记账 · 自动记账故障诊断报告 ===")
            appendLine("应用版本：${snapshot.appVersion}")
            appendLine("设备信息：${snapshot.deviceInfo}")
            appendLine("生成时间：${timeFmt.format(Date(snapshot.generatedAtMs))}")
            appendLine()
            appendLine("[1] 核心体检项（${snapshot.checks.size} 项）")
            snapshot.checks.forEach { item ->
                val icon = when (item.severity) {
                    DiagnosticSeverity.PASS -> "PASS"
                    DiagnosticSeverity.WARN -> "WARN"
                    DiagnosticSeverity.FAIL -> "FAIL"
                }
                appendLine("- [$icon] ${item.title}：${item.statusText} | ${maskSensitive(item.detail, 120)}")
                if (!item.actionHint.isNullOrBlank()) {
                    appendLine("  建议：${item.actionHint}")
                }
            }
            appendLine()
            appendLine("[2] 通道环回自检")
            if (loopback == null) {
                appendLine("- 未执行")
            } else {
                appendLine("- 结果：${if (loopback.success) "成功" else "失败"} (${loopback.stage}, ${loopback.latencyMs}ms)")
                appendLine("- 说明：${maskSensitive(loopback.message, 160)}")
            }
            appendLine()
            appendLine("[3] 通知到达心跳")
            appendLine("- 累计任意通知：${snapshot.totalAnyNotifReceived} 条")
            appendLine("- 最近任意通知：${formatFullTime(snapshot.lastAnyNotifAtMs)}")
            appendLine("- 最近白名单通知：${formatFullTime(snapshot.lastTargetNotifAtMs)}")
            appendLine()
            appendLine("[4] 当前通知栏快照")
            val active = snapshot.activeSnapshot
            if (!active.available) {
                appendLine("- 不可用：${active.errorMessage ?: "服务未连接"}")
            } else {
                appendLine("- 总通知数：${active.totalCount}，白名单相关：${active.targetCount}")
                active.items.forEachIndexed { idx, item ->
                    appendLine(
                        "  #${idx + 1} pkg=${item.packageName} summary=${item.isGroupSummary} flags=${item.flagsHex} " +
                            "title=\"${maskSensitive(item.titlePreview, 40)}\" body=\"${maskSensitive(item.bodyPreview, 60)}\""
                    )
                    appendLine("     extras=[${item.extrasKeys}] => ${maskSensitive(item.inspectionSummary, 100)}")
                }
            }
            appendLine()
            appendLine("[5] 生命周期与开机自启动事件（最近 ${recentEvents.size} 条）")
            if (recentEvents.isEmpty()) {
                appendLine("- 暂无记录")
            } else {
                recentEvents.forEach { ev ->
                    appendLine("- ${timeFmt.format(Date(ev.timestampMs))} [${ev.level.name}] ${ev.tag}: ${maskSensitive(ev.message, 140)}")
                }
            }
            appendLine()
            appendLine("[6] 通知处理诊断（最近 ${recentDiagnostics.size} 条）")
            if (recentDiagnostics.isEmpty()) {
                appendLine("- 暂无记录")
            } else {
                recentDiagnostics.forEach { rec ->
                    appendLine(
                        "- ${timeFmt.format(Date(rec.timestampMs))} [${rec.reason.name}] ${rec.packageName} " +
                            "title=\"${maskSensitive(rec.titlePreview, 32)}\" body=\"${maskSensitive(rec.bodyPreview, 48)}\" | ${maskSensitive(rec.detail, 80)}"
                    )
                }
            }
            if (!snapshot.crashLogPreview.isNullOrBlank()) {
                appendLine()
                appendLine("[7] 崩溃/异常日志摘要")
                appendLine(maskSensitive(snapshot.crashLogPreview, CRASH_PREVIEW_MAX_LEN))
            }
            val metrics = stability ?: StabilityMetricsSnapshot()
            appendLine()
            appendLine("[稳定性与存储健康]")
            appendLine("- 数据库体积（含 WAL/SHM）：${formatBytes(metrics.dbSizeBytes)}（${metrics.dbSizeBytes} bytes）")
            appendLine("- raw_events 总数：${metrics.rawEventCount} 条（可清理超过 90 天未关联 IGNORE：${metrics.prunableIgnoreRawCount} 条）")
            appendLine("- 后台捕获异常计数：${metrics.bgExceptionCount} 次")
            appendLine("- 保活前台服务受限次数：${metrics.keepAliveBlockedCount} 次")
            if (metrics.lastPruneAtMs > 0L) {
                appendLine("- 最近自动清理：删除 ${metrics.lastPruneRemovedCount} 条（${formatFullTime(metrics.lastPruneAtMs)}）")
            }
        }.trimEnd()
    }

    private fun maskSensitive(text: String, maxLen: Int): String =
        ListenerHealthMonitor.maskPreview(text, maxLen)

    private fun formatShortTime(ts: Long): String {
        if (ts <= 0L) return "暂无"
        return SimpleDateFormat("HH:mm:ss", Locale.CHINA).format(Date(ts))
    }

    private fun formatFullTime(ts: Long): String {
        if (ts <= 0L) return "暂无"
        return SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.CHINA).format(Date(ts))
    }
}
