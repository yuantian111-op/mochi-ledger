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
import com.mochi.ledger.parser.NotificationPrefilter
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
import java.util.UUID
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

/**
 * 诊断引擎协调器：
 * - 模型已拆出至 [DiagnosticModels.kt]；
 * - 体检项构建与分享报告格式化已拆出至 [DiagnosticReportBuilder.kt]；
 * - 全部公开与 internal 方法签名与历史版本 100% 兼容。
 */
object DiagnosticEngine {
    internal const val MAX_EVENTS = 120
    internal const val EVENTS_FILE_NAME = "mochi_diag_events.log"
    internal const val OTHER_PKG_LOG_THROTTLE_MS = 60_000L
    private const val SHARE_EVENT_LIMIT = 30
    private const val SHARE_DIAG_LIMIT = 20
    private const val MAX_UNLISTED_PACKAGES = 50
    private const val MAX_ACCESSIBILITY_LOGS = 30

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
    private val unlistedPkgLock = Any()
    private val unlistedPackageStats = mutableMapOf<String, UnlistedPackageStat>()

    private val accessibilityLogsLock = Any()
    private val accessibilityLogsState = MutableStateFlow<List<AccessibilityCaptureRecord>>(emptyList())
    val accessibilityLogs: StateFlow<List<AccessibilityCaptureRecord>> = accessibilityLogsState.asStateFlow()

    private val a11yServiceConnected = AtomicBoolean(false)
    private val a11yLastConnectedAtMs = AtomicLong(0L)
    private val a11yTotalEventCount = AtomicInteger(0)
    private val a11yWechatEventCount = AtomicInteger(0)
    private val a11yAlipayEventCount = AtomicInteger(0)
    private val a11yLastWechatEventAtMs = AtomicLong(0L)
    private val a11yLastWechatWindowCount = AtomicInteger(0)
    private val a11yLastWechatNodeCount = AtomicInteger(0)
    @Volatile private var a11yLastWechatActivityOrClass: String = ""
    @Volatile private var a11yLastWechatSamplePreview: String = ""
    private val a11yAutoCheckRunCount = AtomicInteger(0)
    private val a11yPeakWechatNodeCount = AtomicInteger(0)
    private val a11yLastNonZeroWechatAtMs = AtomicLong(0L)
    @Volatile private var a11yLastNonZeroWechatPreview: String = ""
    @Volatile private var a11yLastWechatEventTextPreview: String = ""
    @Volatile private var a11yLastWindowStateClass: String = ""
    private val a11yOcrFallbackAttempts = AtomicInteger(0)
    private val a11yOcrFallbackSuccessCount = AtomicInteger(0)
    @Volatile private var a11yLastOcrFallbackStatus: String = ""
    private val a11yLastOcrNodeCount = AtomicInteger(0)
    @Volatile private var a11yLastOcrSamplePreview: String = ""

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
            val candidates = listOf(base, File("${base.path}-wal"), File("${base.path}-shm"))
            candidates.sumOf { f -> if (f.exists() && f.isFile) f.length().coerceAtLeast(0L) else 0L }
        }.getOrDefault(0L)

    suspend fun collectStabilityMetrics(context: Context): StabilityMetricsSnapshot =
        withContext(Dispatchers.IO) {
            val app = context.applicationContext ?: context
            val dbSize = runCatching { computeDatabaseTotalBytes(app) }.getOrDefault(0L)
            val storageStats = runCatching {
                (app as? MochiApp)?.container?.repo?.getStorageStats()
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

    internal fun formatBytes(bytes: Long): String = DiagnosticReportBuilder.formatBytes(bytes)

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
        return DiagnosticEvent(timestampMs = ts, level = level, tag = parts[2], message = parts[3])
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
            file.readLines(Charsets.UTF_8).mapNotNull { parseEventLine(it) }.takeLast(maxSize)
        }.getOrDefault(emptyList())
    }

    internal fun persistEventsToFile(file: File, list: List<DiagnosticEvent>, maxSize: Int = MAX_EVENTS) {
        runCatching {
            file.parentFile?.mkdirs()
            val trimmed = if (list.size > maxSize) list.takeLast(maxSize) else list
            val content = if (trimmed.isEmpty()) "" else trimmed.joinToString("\n") { serializeEventLine(it) } + "\n"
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
                eventsState.value = (loaded + eventsState.value).takeLast(MAX_EVENTS)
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
        if (ctx != null && appContext == null) appContext = ctx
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
                ioExecutor.execute { persistEventsToFile(file, snapshot, MAX_EVENTS) }
            }
        }
    }

    fun clearEvents(context: Context) {
        val app = context.applicationContext
        synchronized(eventLock) { eventsState.value = emptyList() }
        val file = eventsFile(app)
        if (file != null) {
            ioExecutor.execute { runCatching { if (file.exists()) file.delete() } }
        }
    }

    internal fun recordUnlistedPackage(pkg: String, nowMs: Long = System.currentTimeMillis()) {
        val cleanPkg = pkg.trim()
        if (cleanPkg.isEmpty()) return
        synchronized(unlistedPkgLock) {
            val prev = unlistedPackageStats[cleanPkg]
            unlistedPackageStats[cleanPkg] = UnlistedPackageStat(
                packageName = cleanPkg,
                count = (prev?.count ?: 0) + 1,
                lastSeenAtMs = nowMs
            )
            if (unlistedPackageStats.size > MAX_UNLISTED_PACKAGES) {
                val oldestKey = unlistedPackageStats.entries.minByOrNull { it.value.lastSeenAtMs }?.key
                if (oldestKey != null) unlistedPackageStats.remove(oldestKey)
            }
        }
    }

    internal fun getRecentUnlistedPackages(limit: Int = 15): List<UnlistedPackageStat> {
        if (limit <= 0) return emptyList()
        return synchronized(unlistedPkgLock) {
            unlistedPackageStats.values.sortedByDescending { it.lastSeenAtMs }.take(limit)
        }
    }

    internal fun clearUnlistedPackageStats() {
        synchronized(unlistedPkgLock) { unlistedPackageStats.clear() }
    }

    fun recordAccessibilityEvent(
        packageName: String,
        nodeCount: Int,
        pageType: String,
        outcome: String,
        summaryPreview: String,
        context: Context? = null
    ) {
        if (context != null && appContext == null) appContext = context.applicationContext ?: context
        val cleanPreview = ListenerHealthMonitor.maskPreview(
            summaryPreview.replace("\r", " ").replace("\n", " ").trim(),
            80
        )
        val record = AccessibilityCaptureRecord(
            timestampMs = System.currentTimeMillis(),
            packageName = packageName.trim(),
            nodeCount = nodeCount.coerceAtLeast(0),
            pageType = pageType.trim(),
            outcome = outcome.trim(),
            summaryPreview = cleanPreview
        )
        synchronized(accessibilityLogsLock) {
            val combined = accessibilityLogsState.value + record
            accessibilityLogsState.value = if (combined.size > MAX_ACCESSIBILITY_LOGS) {
                combined.takeLast(MAX_ACCESSIBILITY_LOGS)
            } else {
                combined
            }
        }
    }

    fun updateAccessibilityConnection(
        connected: Boolean,
        atMs: Long = System.currentTimeMillis(),
        context: Context? = null
    ) {
        if (context != null && appContext == null) appContext = context.applicationContext ?: context
        a11yServiceConnected.set(connected)
        if (connected) a11yLastConnectedAtMs.set(atMs.coerceAtLeast(0L))
    }

    internal fun recordAccessibilityEventArrival(packageName: String, className: String?) {
        val cleanPkg = packageName.trim()
        val now = System.currentTimeMillis()
        a11yTotalEventCount.incrementAndGet()
        when (cleanPkg) {
            PKG_WECHAT -> {
                a11yWechatEventCount.incrementAndGet()
                a11yLastWechatEventAtMs.set(now)
                val cleanClass = className?.trim().orEmpty()
                if (cleanClass.isNotEmpty()) a11yLastWechatActivityOrClass = cleanClass.take(120)
            }
            PKG_ALIPAY -> a11yAlipayEventCount.incrementAndGet()
        }
    }

    fun recordAccessibilityEventText(packageName: String, textPreview: String) {
        if (packageName.trim() != PKG_WECHAT) return
        val cleaned = ListenerHealthMonitor.maskPreview(
            textPreview.replace("\r", " ").replace("\n", " ").trim(),
            100
        )
        if (cleaned.isNotEmpty()) a11yLastWechatEventTextPreview = cleaned
    }

    fun recordAccessibilityHeartbeat(
        packageName: String,
        className: String?,
        windowCount: Int,
        nodeCount: Int,
        samplePreview: String,
        eventTextPreview: String = ""
    ) {
        val cleanPkg = packageName.trim()
        val now = System.currentTimeMillis()
        a11yAutoCheckRunCount.incrementAndGet()
        a11yTotalEventCount.incrementAndGet()
        when (cleanPkg) {
            PKG_WECHAT -> {
                a11yWechatEventCount.incrementAndGet()
                a11yLastWechatEventAtMs.set(now)
                a11yLastWechatWindowCount.set(windowCount.coerceAtLeast(0))
                val safeNodeCount = nodeCount.coerceAtLeast(0)
                a11yLastWechatNodeCount.set(safeNodeCount)
                val cleanClass = className?.trim().orEmpty()
                if (cleanClass.isNotEmpty()) a11yLastWechatActivityOrClass = cleanClass.take(120)
                val maskedSample = ListenerHealthMonitor.maskPreview(
                    samplePreview.replace("\r", " ").replace("\n", " ").trim(),
                    100
                )
                a11yLastWechatSamplePreview = maskedSample
                if (safeNodeCount > 0) {
                    a11yPeakWechatNodeCount.updateAndGet { prev -> maxOf(prev, safeNodeCount) }
                    a11yLastNonZeroWechatAtMs.set(now)
                    a11yLastNonZeroWechatPreview = maskedSample
                }
                if (eventTextPreview.isNotBlank()) {
                    val maskedEventText = ListenerHealthMonitor.maskPreview(
                        eventTextPreview.replace("\r", " ").replace("\n", " ").trim(),
                        100
                    )
                    if (maskedEventText.isNotEmpty()) a11yLastWechatEventTextPreview = maskedEventText
                }
            }
            PKG_ALIPAY -> a11yAlipayEventCount.incrementAndGet()
        }
    }

    fun recordAccessibilityWindowState(packageName: String, windowClass: String?) {
        val cleanPkg = packageName.trim()
        val cleanClass = windowClass?.trim().orEmpty()
        if (cleanPkg.isEmpty() || cleanClass.isEmpty()) return
        a11yLastWindowStateClass = cleanClass.take(160)
    }

    fun recordAccessibilityOcrFallback(
        packageName: String,
        status: String,
        nodeCount: Int,
        samplePreview: String,
        succeeded: Boolean
    ) {
        if (packageName.trim().isEmpty()) return
        a11yOcrFallbackAttempts.incrementAndGet()
        if (succeeded) a11yOcrFallbackSuccessCount.incrementAndGet()
        a11yLastOcrFallbackStatus = status.trim().take(80)
        a11yLastOcrNodeCount.set(nodeCount.coerceAtLeast(0))
        a11yLastOcrSamplePreview = ListenerHealthMonitor.maskPreview(
            samplePreview.replace("\r", " ").replace("\n", " ").trim(),
            100
        )
    }

    fun getAccessibilityHeartbeat(): AccessibilityHeartbeatSnapshot =
        AccessibilityHeartbeatSnapshot(
            serviceConnected = a11yServiceConnected.get(),
            lastConnectedAtMs = a11yLastConnectedAtMs.get(),
            totalEventCount = a11yTotalEventCount.get(),
            wechatEventCount = a11yWechatEventCount.get(),
            alipayEventCount = a11yAlipayEventCount.get(),
            lastWechatEventAtMs = a11yLastWechatEventAtMs.get(),
            lastWechatWindowCount = a11yLastWechatWindowCount.get(),
            lastWechatNodeCount = a11yLastWechatNodeCount.get(),
            lastWechatActivityOrClass = a11yLastWechatActivityOrClass,
            lastWechatSamplePreview = a11yLastWechatSamplePreview,
            autoCheckRunCount = a11yAutoCheckRunCount.get(),
            peakWechatNodeCount = a11yPeakWechatNodeCount.get(),
            lastNonZeroWechatAtMs = a11yLastNonZeroWechatAtMs.get(),
            lastNonZeroWechatPreview = a11yLastNonZeroWechatPreview,
            lastWechatEventTextPreview = a11yLastWechatEventTextPreview,
            lastWindowStateClass = a11yLastWindowStateClass,
            ocrFallbackAttempts = a11yOcrFallbackAttempts.get(),
            ocrFallbackSuccessCount = a11yOcrFallbackSuccessCount.get(),
            lastOcrFallbackStatus = a11yLastOcrFallbackStatus,
            lastOcrNodeCount = a11yLastOcrNodeCount.get(),
            lastOcrSamplePreview = a11yLastOcrSamplePreview
        )

    internal fun resetAccessibilityHeartbeat() {
        a11yServiceConnected.set(false)
        a11yLastConnectedAtMs.set(0L)
        a11yTotalEventCount.set(0)
        a11yWechatEventCount.set(0)
        a11yAlipayEventCount.set(0)
        a11yLastWechatEventAtMs.set(0L)
        a11yLastWechatWindowCount.set(0)
        a11yLastWechatNodeCount.set(0)
        a11yLastWechatActivityOrClass = ""
        a11yLastWechatSamplePreview = ""
        a11yAutoCheckRunCount.set(0)
        a11yPeakWechatNodeCount.set(0)
        a11yLastNonZeroWechatAtMs.set(0L)
        a11yLastNonZeroWechatPreview = ""
        a11yLastWechatEventTextPreview = ""
        a11yLastWindowStateClass = ""
        a11yOcrFallbackAttempts.set(0)
        a11yOcrFallbackSuccessCount.set(0)
        a11yLastOcrFallbackStatus = ""
        a11yLastOcrNodeCount.set(0)
        a11yLastOcrSamplePreview = ""
    }

    fun clearAccessibilityLogs() {
        synchronized(accessibilityLogsLock) { accessibilityLogsState.value = emptyList() }
    }

    fun recordAnyNotificationArrival(pkg: String, isTarget: Boolean, context: Context? = null) {
        val now = System.currentTimeMillis()
        val count = totalAnyNotifReceived.incrementAndGet()
        lastAnyNotifAtMs.set(now)
        if (isTarget) {
            lastTargetNotifAtMs.set(now)
        } else {
            recordUnlistedPackage(pkg, now)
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
        return readCombinedNotificationText(sbn).contains(NotificationHelper.SELF_TEST_MARKER)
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
        val crashPreview = crashRaw?.take(DiagnosticReportBuilder.CRASH_PREVIEW_MAX_LEN)
        val activeSnapshot = TxNotificationListenerService.probeActiveNotifications(app)
        val a11yComponentEnabled = BillAccessibilityService.isComponentEnabled(app)
        val a11yServiceEnabled = BillAccessibilityService.isServiceEnabled(app)
        val a11yHeartbeat = getAccessibilityHeartbeat()
        val recentA11yLogs = accessibilityLogsState.value

        val checks = DiagnosticReportBuilder.buildChecks(
            health = health,
            postNotifEnabled = postNotifEnabled,
            keepAlivePref = keepAlivePref,
            keepAliveRunning = keepAliveRunning,
            a11yComponentEnabled = a11yComponentEnabled,
            a11yServiceEnabled = a11yServiceEnabled,
            a11yHeartbeat = a11yHeartbeat,
            totalAny = totalAny,
            lastAny = lastAny,
            lastTarget = lastTarget,
            crashRaw = crashRaw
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
            crashLogPreview = crashPreview,
            recentUnlistedPackages = getRecentUnlistedPackages(15),
            accessibilityEnabled = a11yServiceEnabled,
            accessibilityComponentEnabled = a11yComponentEnabled,
            recentAccessibilityLogs = recentA11yLogs,
            accessibilityHeartbeat = a11yHeartbeat
        )
    }

    internal fun buildAccessibilityCheck(
        componentEnabled: Boolean,
        serviceEnabled: Boolean,
        heartbeat: AccessibilityHeartbeatSnapshot = getAccessibilityHeartbeat()
    ): DiagnosticCheckItem =
        DiagnosticReportBuilder.buildAccessibilityCheck(componentEnabled, serviceEnabled, heartbeat)

    suspend fun runLoopbackSelfTest(context: Context, timeoutMs: Long = 3_500L): LoopbackTestResult {
        val app = context.applicationContext
        val health = TxNotificationListenerService.refreshHealth(app)
        if (!health.permissionGranted) {
            log(app, "LOOPBACK", "自检前置失败：未开启通知使用权", DiagnosticSeverity.FAIL)
            return LoopbackTestResult(false, 0L, "PRECHECK", "未开启通知使用权，请先在系统设置中授权 Mochi 记账。")
        }
        if (!health.componentEnabled) {
            log(app, "LOOPBACK", "自检前置失败：采样组件已禁用", DiagnosticSeverity.FAIL)
            return LoopbackTestResult(false, 0L, "PRECHECK", "记录采样组件处于禁用状态，请点击「重置并重连」恢复后再试。")
        }
        val canPost = runCatching { NotificationManagerCompat.from(app).areNotificationsEnabled() }.getOrDefault(false)
        if (!canPost) {
            log(app, "LOOPBACK", "自检前置失败：应用通知权限未开启", DiagnosticSeverity.FAIL)
            return LoopbackTestResult(false, 0L, "PRECHECK", "应用自身通知发送权限未开启，请先允许 Mochi 发送通知再执行自检。")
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
            return LoopbackTestResult(false, 0L, "PRECHECK", "系统拒绝发送自检通知，请确认通知权限及「自动入账轻提醒」渠道未被关闭。")
        }

        val latency = withTimeoutOrNull(timeoutMs.coerceAtLeast(500L)) { deferred.await() }
        if (latency != null) {
            NotificationHelper.cancelSelfTestNotification(app)
            return LoopbackTestResult(true, latency, "RECEIVED", "通道正常！系统在 ${latency}ms 内将通知实时派发到了 Mochi 记录采样服务。")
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
        return LoopbackTestResult(false, elapsed, "TIMEOUT", timeoutMsg)
    }

    fun runSampleParseTest(
        context: Context,
        packageName: String,
        title: String,
        body: String
    ): String {
        val pkg = packageName.trim()
        val app = context.applicationContext as? MochiApp ?: return "无法获取应用容器，请稍后重试。"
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
            pkg = pkg, title = title, body = body, key = "sandbox-test",
            posted = now, now = now, extras = extras.keys, parser = parser
        )
        val parsed = parser.parse(pkg, normalizedTitle, body, now, now)
        val unlistedFallbackHit = !isPlatform && !isExtra &&
            NotificationPrefilter.looksLikeUnlistedBankOrSmsNotification(normalizedTitle, body)
        val isInternalHit = parser.internalKeywords.isInternal(combinedText)

        return buildString {
            appendLine("【沙箱只读试测结果（未写入账本）】")
            appendLine(
                when {
                    pkg == PKG_WECHAT -> "包名来源：微信（核心白名单）"
                    pkg == PKG_ALIPAY -> "包名来源：支付宝（核心白名单）"
                    isExtra -> "包名来源：${extras[pkg]}（附加白名单：$pkg）"
                    unlistedFallbackHit -> "包名来源：不在白名单（$pkg），已命中银行/短信动账兜底"
                    else -> "包名来源：不在白名单（$pkg）"
                }
            )
            appendLine("标准化标题：${normalizedTitle.ifBlank { "（空）" }}")
            appendLine(
                "金额检测：${if (hasMoneySignal) "有金额信号" else "无金额信号"}" +
                    if (extractedCents != null) " · 提取值 ${MoneyUtils.formatYuan(extractedCents)}" else " · 未提取到具体金额"
            )
            if (isInternalHit) {
                appendLine("性质：内部转账/提现（入账后默认标为「不计收支」，可在账单中左滑恢复计入）")
            }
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
                    if (!parsed.tx.orderNo.isNullOrBlank()) appendLine("  单号：${parsed.tx.orderNo}")
                }
                is ParseResult.Fail -> appendLine("规则解析：失败（${parsed.reason}）")
            }
            if (!isPlatform && !isExtra) {
                if (unlistedFallbackHit) {
                    append("提示：该包名不在白名单中，但符合强银行/短信动账特征，真实通知到达时会通过兜底通道自动尝试入账。")
                } else {
                    append("提示：该包名不在白名单中，且未命中银行/短信动账兜底，真实通知到达时会被忽略。")
                }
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
        return DiagnosticReportBuilder.buildShareableReportInternal(
            snapshot, loopback, recentEvents, diagnostics.takeLast(SHARE_DIAG_LIMIT), stability
        )
    }

    internal fun buildShareableReportInternal(
        snapshot: DiagnosticReportSnapshot,
        loopback: LoopbackTestResult?,
        recentEvents: List<DiagnosticEvent>,
        recentDiagnostics: List<CaptureDiagnosticRecord>,
        stability: StabilityMetricsSnapshot? = snapshot.stability
    ): String = DiagnosticReportBuilder.buildShareableReportInternal(
        snapshot, loopback, recentEvents, recentDiagnostics, stability
    )
}
