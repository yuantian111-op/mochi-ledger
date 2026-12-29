package com.mochi.ledger.capture

import android.accessibilityservice.AccessibilityService
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.Rect
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.view.Display
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
import androidx.annotation.RequiresApi
import com.mochi.ledger.CrashLogger
import com.mochi.ledger.MochiApp
import com.mochi.ledger.data.ocr.MlKitOcrEngine
import com.mochi.ledger.domain.dedup.IngestInput
import com.mochi.ledger.domain.model.PKG_ALIPAY
import com.mochi.ledger.domain.model.PKG_WECHAT
import com.mochi.ledger.domain.model.SourceType
import com.mochi.ledger.parser.PageAutoResult
import com.mochi.ledger.parser.ParsedTx
import com.mochi.ledger.parser.PaymentPageParser
import com.mochi.ledger.parser.ScreenBillItem
import com.mochi.ledger.parser.ScreenTextNode
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlin.coroutines.resume

class BillAccessibilityService : AccessibilityService() {
    // 仅处理付款/提现/账单详情页与顺路账单列表静默补漏，既不点击也不翻页。
    private val autoErrorHandler = CoroutineExceptionHandler { _, e ->
        CrashLogger.logBackgroundException(applicationContext, "BillAccessibilityService", e)
    }
    private val autoScope = CoroutineScope(SupervisorJob() + Dispatchers.IO + autoErrorHandler)
    private val autoHandler = Handler(Looper.getMainLooper())

    private val recentLock = Any()
    private val recentHandledKeys = LinkedHashMap<String, Long>(RECENT_KEY_CAPACITY + 4, 0.75f, true)
    private val lastNearMissAtMs = AtomicLong(0L)
    private val checkScheduled = AtomicBoolean(false)
    private val lastAutoCheckAtMs = AtomicLong(0L)
    private val lastSourceCrawlAtMs = AtomicLong(0L)
    private val lastOcrFallbackAtMs = AtomicLong(0L)
    private val consecutiveOcrMissCount = AtomicInteger(0)
    private val capturedOnCurrentWindow = AtomicBoolean(false)
    private val windowScrolledSinceOcr = AtomicBoolean(false)
    private val ocrMutex = Mutex()
    @Volatile private var lastOcrFrameSignature: Long? = null
    @Volatile private var lastOcrFrameWindowClass: String = ""
    @Volatile private var lastEventPkg: String? = null
    @Volatile private var lastEventAtMs: Long = 0L
    @Volatile private var lastEventClassName: String = ""
    @Volatile private var lastWindowStateClassName: String = ""
    @Volatile private var lastWindowChangedAtMs: Long = 0L
    @Volatile private var lastEventTextPreview: String = ""
    @Volatile private var lastEventTextAtMs: Long = 0L
    @Volatile private var lastSourceNodes: Pair<String, List<ScreenTextNode>>? = null
    @Volatile private var lastSourceNodesAtMs: Long = 0L

    private val autoCheckRunnable = Runnable { runAutoCheck(isTrailing = false) }
    private val trailingCheckRunnable = Runnable { runAutoCheck(isTrailing = true) }

    override fun onServiceConnected() {
        super.onServiceConnected()
        liveConnected.value = true
        val now = System.currentTimeMillis()
        DiagnosticEngine.updateAccessibilityConnection(true, now, applicationContext)
        DiagnosticEngine.log(applicationContext, "A11Y", "onServiceConnected", DiagnosticSeverity.PASS)
    }

    override fun onUnbind(intent: Intent?): Boolean {
        liveConnected.value = false
        DiagnosticEngine.updateAccessibilityConnection(false, System.currentTimeMillis(), applicationContext)
        DiagnosticEngine.log(applicationContext, "A11Y", "onUnbind", DiagnosticSeverity.WARN)
        return super.onUnbind(intent)
    }

    override fun onDestroy() {
        liveConnected.value = false
        DiagnosticEngine.updateAccessibilityConnection(false, System.currentTimeMillis(), applicationContext)
        DiagnosticEngine.log(applicationContext, "A11Y", "onDestroy", DiagnosticSeverity.WARN)
        checkScheduled.set(false)
        autoHandler.removeCallbacksAndMessages(null)
        autoScope.cancel()
        super.onDestroy()
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        val safeEvent = event ?: return
        val pkg = safeEvent.packageName?.toString() ?: return
        if (!shouldHandlePackage(pkg)) return
        val now = System.currentTimeMillis()
        val cls = safeEvent.className?.toString().orEmpty()
        lastEventPkg = pkg
        lastEventAtMs = now
        if (cls.isNotBlank()) {
            lastEventClassName = cls
        }
        if (
            safeEvent.eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED &&
            isRealWindowClass(cls)
        ) {
            lastWindowStateClassName = cls
            lastWindowChangedAtMs = now
            DiagnosticEngine.recordAccessibilityWindowState(pkg, cls)
            consecutiveOcrMissCount.set(0)
            capturedOnCurrentWindow.set(false)
            windowScrolledSinceOcr.set(false)
            lastOcrFrameSignature = null
            lastOcrFrameWindowClass = cls
        } else if (safeEvent.eventType == AccessibilityEvent.TYPE_VIEW_CLICKED) {
            lastWindowChangedAtMs = now
            consecutiveOcrMissCount.set(0)
            capturedOnCurrentWindow.set(false)
            windowScrolledSinceOcr.set(false)
            lastOcrFrameSignature = null
        } else if (safeEvent.eventType == AccessibilityEvent.TYPE_VIEW_SCROLLED) {
            consecutiveOcrMissCount.set(0)
            capturedOnCurrentWindow.set(false)
            windowScrolledSinceOcr.set(true)
        }
        // 当场 0 延迟提取 event.text / contentDescription（过滤密码框）并留痕内存
        val eventText = extractEventTextPreview(safeEvent)
        if (eventText.isNotEmpty()) {
            lastEventTextPreview = eventText
            lastEventTextAtMs = now
            DiagnosticEngine.recordAccessibilityEventText(pkg, eventText)
        }
        // 纯内存原子更新，确保哪怕首拍尚未执行也能立即看到事件到达次数 > 0
        DiagnosticEngine.recordAccessibilityEventArrival(pkg, cls.ifBlank { null })
        // 距上次 source 爬根 >= 350ms 时尝试从 event.source 向上爬根缓存救命节点
        val prevCrawl = lastSourceCrawlAtMs.get()
        if (now - prevCrawl >= SOURCE_CRAWL_INTERVAL_MS && lastSourceCrawlAtMs.compareAndSet(prevCrawl, now)) {
            captureNodesFromEventSource(pkg, safeEvent, now)
        }
        // 非取消式 Throttle 节流：绝不取消已在排队的采检，彻底消除微信高频事件下的防抖饿死
        val delayMs = computeThrottleDelayMs(
            lastRunAtMs = lastAutoCheckAtMs.get(),
            nowMs = now,
            isAlreadyScheduled = checkScheduled.get(),
            minIntervalMs = THROTTLE_MIN_INTERVAL_MS,
            leadingDelayMs = FIRST_PASS_DELAY_MS
        )
        if (delayMs != null && checkScheduled.compareAndSet(false, true)) {
            autoHandler.postDelayed(autoCheckRunnable, delayMs)
        }
    }

    private fun extractEventTextPreview(event: AccessibilityEvent): String {
        if (event.isPassword) return ""
        val parts = mutableListOf<String>()
        val textList = runCatching { event.text }.getOrNull()
        if (!textList.isNullOrEmpty()) {
            for (cs in textList) {
                val s = cs?.toString()?.trim().orEmpty()
                if (s.isNotEmpty()) parts.add(s)
            }
        }
        val cd = runCatching { event.contentDescription?.toString()?.trim().orEmpty() }.getOrDefault("")
        if (cd.isNotEmpty() && parts.none { it == cd }) {
            parts.add(cd)
        }
        return parts.joinToString(" ").take(120)
    }

    private fun captureNodesFromEventSource(pkg: String, event: AccessibilityEvent, nowMs: Long) {
        val src = runCatching { event.source }.getOrNull() ?: return
        var current: AccessibilityNodeInfo = src
        try {
            var depth = 0
            while (depth < MAX_SOURCE_PARENT_CLIMB) {
                val parent = runCatching { current.parent }.getOrNull() ?: break
                recycleCompat(current)
                current = parent
                depth++
            }
            val targetPkg = current.packageName?.toString().orEmpty().ifBlank { pkg }
            if (!shouldHandlePackage(targetPkg)) return
            val maxScreenY = resources.displayMetrics.heightPixels.coerceAtLeast(1920) + 120
            val nodes = mutableListOf<ScreenTextNode>()
            collectTextNodes(current, nodes, maxNodes = MAX_NODES_PER_WINDOW, maxScreenY = maxScreenY)
            if (nodes.isNotEmpty()) {
                lastSourceNodes = targetPkg to nodes
                lastSourceNodesAtMs = nowMs
            }
        } catch (_: Exception) {
        } finally {
            recycleCompat(current)
        }
    }

    private fun runAutoCheck(isTrailing: Boolean = false) {
        if (!isTrailing) {
            checkScheduled.set(false)
        }
        val now = System.currentTimeMillis()
        lastAutoCheckAtMs.set(now)

        val windowSnapshots = collectNodesFromActiveWindows(now)
        val windowCount = windowSnapshots.size
        val largest = windowSnapshots.maxByOrNull { it.second.size }
        val maxNodeCount = largest?.second?.size ?: 0
        val heartbeatPkg = largest?.first ?: lastEventPkg
        val heartbeatPreview = largest?.second
            ?.mapNotNull { it.text.trim().takeIf(String::isNotEmpty) }
            ?.take(PREVIEW_NODE_LIMIT)
            ?.joinToString(" ")
            .orEmpty()
        var matched = false

        try {
            if (windowSnapshots.isNotEmpty()) {
                val width = resources.displayMetrics.widthPixels.coerceAtLeast(720)

                for ((pkg, nodes) in windowSnapshots) {
                    if (nodes.isEmpty()) continue
                    val ch = if (pkg == PKG_WECHAT) "WECHAT" else "ALIPAY"
                    val res = PaymentPageParser.parse(nodes, ch, now, width)
                    when (res) {
                        is PageAutoResult.PaymentSuccess -> {
                            matched = true
                            consecutiveOcrMissCount.set(0)
                            capturedOnCurrentWindow.set(true)
                            autoHandler.removeCallbacks(trailingCheckRunnable)
                            val item = res.item
                            val effectiveOrderNo = item.realOrderNo ?: item.pseudoOrderNo
                            val key = "$pkg|${res.pageType}|${item.merchant}|${item.amountCents}|$effectiveOrderNo"
                            if (!markIfFresh(key, now)) return
                            autoScope.launch {
                                ingestPaymentSuccess(pkg, res.pageType, nodes.size, item)
                            }
                            return
                        }
                        is PageAutoResult.BillListItems -> {
                            matched = true
                            autoHandler.removeCallbacks(trailingCheckRunnable)
                            DiagnosticEngine.log(
                                applicationContext,
                                "A11Y",
                                "SKIP_AUTO_BILL_LIST pkg=$pkg count=${res.items.size}",
                                DiagnosticSeverity.WARN
                            )
                            return
                        }
                        PageAutoResult.None -> Unit
                    }
                }

                // 全部窗口均未命中：对节点最多的目标窗口做疑似页面 NEAR_MISS 节流日志
                val targetLargest = largest
                if (targetLargest != null) {
                    val (pkg, nodes) = targetLargest
                    if (PaymentPageParser.isNearMissCandidate(nodes)) {
                        val prev = lastNearMissAtMs.get()
                        if (now - prev >= NEAR_MISS_THROTTLE_MS && lastNearMissAtMs.compareAndSet(prev, now)) {
                            val preview = nodes.joinToString(" ") { it.text.trim() }.take(60)
                            DiagnosticEngine.recordAccessibilityEvent(
                                packageName = pkg,
                                nodeCount = nodes.size,
                                pageType = "NEAR_MISS",
                                outcome = "UNMATCHED",
                                summaryPreview = preview,
                                context = applicationContext
                            )
                        }
                    }
                }
            }

            // 常规无障碍节点路径全部未命中时，按门禁启动内存截图 + 离线 OCR 穿透兜底
            val fallbackPkg = largest?.first ?: lastEventPkg
            val prevOcrAt = lastOcrFallbackAtMs.get()
            if (
                fallbackPkg != null &&
                shouldTriggerOcrFallback(
                    sdkInt = Build.VERSION.SDK_INT,
                    pkg = fallbackPkg,
                    windowClass = lastWindowStateClassName,
                    a11yNodeCount = maxNodeCount,
                    lastOcrAtMs = prevOcrAt,
                    nowMs = now,
                    consecutiveMissCount = consecutiveOcrMissCount.get(),
                    capturedOnCurrentWindow = capturedOnCurrentWindow.get()
                ) &&
                lastOcrFallbackAtMs.compareAndSet(prevOcrAt, now)
            ) {
                val winClass = lastWindowStateClassName
                autoScope.launch {
                    tryOcrScreenshotFallback(fallbackPkg, winClass)
                }
            }
        } finally {
            if (!matched && !isTrailing) {
                autoHandler.removeCallbacks(trailingCheckRunnable)
                autoHandler.postDelayed(trailingCheckRunnable, TRAILING_CHECK_DELAY_MS)
            }
            if (!heartbeatPkg.isNullOrBlank()) {
                val recentEventText = if (
                    lastEventTextPreview.isNotBlank() &&
                    now - lastEventTextAtMs <= EVENT_TEXT_TTL_MS
                ) {
                    lastEventTextPreview
                } else {
                    ""
                }
                DiagnosticEngine.recordAccessibilityHeartbeat(
                    packageName = heartbeatPkg,
                    className = lastEventClassName.ifBlank { null },
                    windowCount = windowCount,
                    nodeCount = maxNodeCount,
                    samplePreview = heartbeatPreview,
                    eventTextPreview = recentEventText
                )
            }
        }
    }

    /**
     * 三路采集融合：
     * 1) 遍历 windows 筛选微信/支付宝窗口（按 layer 降序）；
     * 2) 补充检查 rootInActiveWindow，防止小浮层遮挡主内容窗口导致漏读；
     * 3) 若最近 2 秒内 event.source 爬根缓存了目标包名节点，也并入候选列表兜底。
     * 所有独立获取的 AccessibilityNodeInfo 均在 finally 中 recycleCompat。
     */
    private fun collectNodesFromActiveWindows(
        nowMs: Long = System.currentTimeMillis()
    ): List<Pair<String, List<ScreenTextNode>>> {
        val collected = mutableListOf<Pair<String, List<ScreenTextNode>>>()
        val maxScreenY = resources.displayMetrics.heightPixels.coerceAtLeast(1920) + 120
        val windowList = try {
            windows
        } catch (_: Exception) {
            null
        }
        if (!windowList.isNullOrEmpty()) {
            val sortedWindows = windowList.sortedByDescending { win ->
                try { win.layer } catch (_: Exception) { 0 }
            }
            for (win in sortedWindows) {
                val root = try {
                    win.root
                } catch (_: Exception) {
                    null
                } ?: continue
                try {
                    val pkg = root.packageName?.toString().orEmpty()
                    if (!shouldHandlePackage(pkg)) continue
                    val nodes = mutableListOf<ScreenTextNode>()
                    collectTextNodes(root, nodes, maxNodes = MAX_NODES_PER_WINDOW, maxScreenY = maxScreenY)
                    if (nodes.isNotEmpty()) {
                        collected.add(pkg to nodes)
                    }
                } catch (_: Exception) {
                } finally {
                    recycleCompat(root)
                }
            }
        }

        // 总是额外检查一次 rootInActiveWindow，防止小浮层占优导致漏读微信/支付宝主内容窗口
        val activeRoot = try {
            rootInActiveWindow
        } catch (_: Exception) {
            null
        }
        if (activeRoot != null) {
            try {
                val pkg = activeRoot.packageName?.toString().orEmpty()
                if (shouldHandlePackage(pkg)) {
                    val nodes = mutableListOf<ScreenTextNode>()
                    collectTextNodes(activeRoot, nodes, maxNodes = MAX_NODES_PER_WINDOW, maxScreenY = maxScreenY)
                    if (nodes.isNotEmpty() && !isDuplicateWindow(collected, pkg, nodes)) {
                        collected.add(pkg to nodes)
                    }
                }
            } catch (_: Exception) {
            } finally {
                recycleCompat(activeRoot)
            }
        }

        // 第三路救命通道：并入最近 2 秒内 event.source 爬根采集到的目标包名节点
        val cachedSource = lastSourceNodes
        if (
            cachedSource != null &&
            nowMs - lastSourceNodesAtMs <= SOURCE_CACHE_TTL_MS &&
            shouldHandlePackage(cachedSource.first) &&
            cachedSource.second.isNotEmpty() &&
            !isDuplicateWindow(collected, cachedSource.first, cachedSource.second)
        ) {
            collected.add(cachedSource)
        }
        return collected
    }

    private fun isDuplicateWindow(
        collected: List<Pair<String, List<ScreenTextNode>>>,
        pkg: String,
        nodes: List<ScreenTextNode>
    ): Boolean = collected.any { (existingPkg, existingNodes) ->
        existingPkg == pkg &&
            existingNodes.size == nodes.size &&
            existingNodes.firstOrNull() == nodes.firstOrNull() &&
            existingNodes.lastOrNull() == nodes.lastOrNull()
    }

    private fun markIfFresh(key: String, nowMs: Long): Boolean {
        synchronized(recentLock) {
            val iterator = recentHandledKeys.entries.iterator()
            while (iterator.hasNext()) {
                val entry = iterator.next()
                if (nowMs - entry.value >= DEDUP_COOLDOWN_MS) {
                    iterator.remove()
                }
            }
            val prevAt = recentHandledKeys[key]
            if (prevAt != null && nowMs - prevAt < DEDUP_COOLDOWN_MS) {
                return false
            }
            recentHandledKeys[key] = nowMs
            while (recentHandledKeys.size > RECENT_KEY_CAPACITY) {
                val eldestKey = recentHandledKeys.entries.firstOrNull()?.key ?: break
                recentHandledKeys.remove(eldestKey)
            }
            return true
        }
    }

    private sealed class ScreenshotCaptureResult {
        data class Success(val result: ScreenshotResult) : ScreenshotCaptureResult()
        data class Failure(val errorCode: Int) : ScreenshotCaptureResult()
    }

    private fun isSafeToScreenshot(targetPkg: String): Boolean {
        if (!liveConnected.value) return false
        val now = System.currentTimeMillis()
        if (lastEventPkg != targetPkg || now - lastEventAtMs > SCREENSHOT_EVENT_FRESH_MS) return false

        var activePkg: String? = null
        val activeRoot = try {
            rootInActiveWindow
        } catch (_: Exception) {
            null
        }
        if (activeRoot != null) {
            try {
                activePkg = activeRoot.packageName?.toString()
            } catch (_: Exception) {
            } finally {
                recycleCompat(activeRoot)
            }
        }

        val activeAppPkgs = mutableListOf<String>()
        val windowList = try {
            windows
        } catch (_: Exception) {
            null
        }
        if (!windowList.isNullOrEmpty()) {
            for (win in windowList) {
                val isActiveApp = try {
                    win.type == AccessibilityWindowInfo.TYPE_APPLICATION && (win.isActive || win.isFocused)
                } catch (_: Exception) {
                    false
                }
                if (!isActiveApp) continue
                val root = try {
                    win.root
                } catch (_: Exception) {
                    null
                } ?: continue
                try {
                    val pkg = root.packageName?.toString().orEmpty()
                    if (pkg.isNotBlank()) {
                        activeAppPkgs.add(pkg)
                    }
                } catch (_: Exception) {
                } finally {
                    recycleCompat(root)
                }
            }
        }

        if (activePkg == applicationContext.packageName) return false
        return AccessibilityCapturePolicy.isForegroundStrictlyTarget(
            targetPkg = targetPkg,
            activeWindowPkg = activePkg,
            activeAppWindowPkgs = activeAppPkgs
        )
    }

    @RequiresApi(Build.VERSION_CODES.R)
    private suspend fun takeScreenshotCompat(): ScreenshotCaptureResult? =
        withTimeoutOrNull(OCR_SCREENSHOT_TIMEOUT_MS) {
            suspendCancellableCoroutine { cont ->
                try {
                    takeScreenshot(
                        Display.DEFAULT_DISPLAY,
                        mainExecutor,
                        object : TakeScreenshotCallback {
                            override fun onSuccess(screenshot: ScreenshotResult) {
                                if (cont.isActive) {
                                    cont.resume(ScreenshotCaptureResult.Success(screenshot))
                                } else {
                                    try {
                                        screenshot.hardwareBuffer.close()
                                    } catch (_: Exception) { }
                                }
                            }

                            override fun onFailure(errorCode: Int) {
                                if (cont.isActive) {
                                    cont.resume(ScreenshotCaptureResult.Failure(errorCode))
                                }
                            }
                        }
                    )
                } catch (_: Throwable) {
                    if (cont.isActive) {
                        cont.resume(ScreenshotCaptureResult.Failure(-1))
                    }
                }
            }
        }

    /**
     * 无障碍节点为空或位于已知支付/账单页未命中时，使用 Android 11+ 官方内存截图 + 本地离线 ML Kit OCR 穿透兜底。
     * 全程纯内存处理，不落盘、不存入相册；所有 HardwareBuffer 与 Bitmap 在 finally 中严格释放。
     */
    private suspend fun tryOcrScreenshotFallback(pkg: String, windowClass: String) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return
        if (!ocrMutex.tryLock()) return
        try {
            if (!isSafeToScreenshot(pkg)) return
            val elapsedSinceWindowChange = System.currentTimeMillis() - lastWindowChangedAtMs
            if (lastWindowChangedAtMs > 0L && elapsedSinceWindowChange in 0 until WINDOW_TRANSITION_SETTLE_MS) {
                delay(WINDOW_TRANSITION_SETTLE_MS - elapsedSinceWindowChange)
                if (!isSafeToScreenshot(pkg)) return
            }
            val captureAt = System.currentTimeMillis()
            lastOcrFallbackAtMs.set(captureAt)

            val captureResult = takeScreenshotCompat()
            if (captureResult == null) {
                consecutiveOcrMissCount.incrementAndGet()
                DiagnosticEngine.recordAccessibilityOcrFallback(
                    packageName = pkg,
                    status = "ERR_TIMEOUT",
                    nodeCount = 0,
                    samplePreview = "",
                    succeeded = false
                )
                return
            }
            if (captureResult is ScreenshotCaptureResult.Failure) {
                val errStatus = formatScreenshotErrorStatus(captureResult.errorCode)
                consecutiveOcrMissCount.incrementAndGet()
                DiagnosticEngine.recordAccessibilityOcrFallback(
                    packageName = pkg,
                    status = errStatus,
                    nodeCount = 0,
                    samplePreview = "",
                    succeeded = false
                )
                return
            }

            val success = captureResult as ScreenshotCaptureResult.Success
            if (!isSafeToScreenshot(pkg)) {
                try {
                    success.result.hardwareBuffer.close()
                } catch (_: Exception) { }
                DiagnosticEngine.recordAccessibilityOcrFallback(
                    packageName = pkg,
                    status = "SKIP_FOREGROUND_CHANGED",
                    nodeCount = 0,
                    samplePreview = "",
                    succeeded = false
                )
                return
            }
            val hwBuffer = success.result.hardwareBuffer
            val colorSpace = success.result.colorSpace
            var hwBmp: Bitmap? = null
            var softBmp: Bitmap? = null
            try {
                hwBmp = Bitmap.wrapHardwareBuffer(hwBuffer, colorSpace)
                if (hwBmp == null) {
                    consecutiveOcrMissCount.incrementAndGet()
                    DiagnosticEngine.recordAccessibilityOcrFallback(
                        packageName = pkg,
                        status = "ERR_WRAP_NULL",
                        nodeCount = 0,
                        samplePreview = "",
                        succeeded = false
                    )
                    return
                }
                softBmp = MlKitOcrEngine.copyAndScaleBitmap(hwBmp, OCR_MAX_DIM)
            } catch (e: Throwable) {
                consecutiveOcrMissCount.incrementAndGet()
                DiagnosticEngine.recordAccessibilityOcrFallback(
                    packageName = pkg,
                    status = "ERR_COPY(${e.javaClass.simpleName})",
                    nodeCount = 0,
                    samplePreview = "",
                    succeeded = false
                )
                return
            } finally {
                try {
                    hwBmp?.let { if (!it.isRecycled) it.recycle() }
                } catch (_: Exception) { }
                try {
                    hwBuffer.close()
                } catch (_: Exception) { }
            }

            if (softBmp == null) {
                consecutiveOcrMissCount.incrementAndGet()
                DiagnosticEngine.recordAccessibilityOcrFallback(
                    packageName = pkg,
                    status = "ERR_COPY_NULL",
                    nodeCount = 0,
                    samplePreview = "",
                    succeeded = false
                )
                return
            }

            val curSig = MlKitOcrEngine.computeFrameSignature(softBmp)
            val scrolled = windowScrolledSinceOcr.getAndSet(false)
            val prevSig = lastOcrFrameSignature
            if (
                !scrolled &&
                lastOcrFrameWindowClass == windowClass &&
                AccessibilityCapturePolicy.isSimilarFrame(prevSig, curSig)
            ) {
                try {
                    if (!softBmp.isRecycled) softBmp.recycle()
                } catch (_: Exception) { }
                DiagnosticEngine.recordAccessibilityOcrFallback(
                    packageName = pkg,
                    status = "SKIP_SAME_FRAME",
                    nodeCount = 0,
                    samplePreview = "",
                    succeeded = false
                )
                return
            }
            capturedOnCurrentWindow.set(false)
            consecutiveOcrMissCount.set(0)
            lastOcrFrameSignature = curSig
            lastOcrFrameWindowClass = windowClass

            val ocrWidth = softBmp.width.coerceAtLeast(720)
            val ocrNodes = try {
                MlKitOcrEngine.recognize(softBmp)
            } finally {
                try {
                    if (!softBmp.isRecycled) softBmp.recycle()
                } catch (_: Exception) { }
            }

            val preview = ocrNodes
                .mapNotNull { it.text.trim().takeIf(String::isNotEmpty) }
                .take(PREVIEW_NODE_LIMIT)
                .joinToString(" ")
            val now = System.currentTimeMillis()
            val channel = if (pkg == PKG_WECHAT) "WECHAT" else "ALIPAY"
            val joinedOcr = ocrNodes.joinToString("\n") { it.text.trim() }
            if (!PaymentPageParser.isChannelConsistentWithOcrText(channel, joinedOcr)) {
                consecutiveOcrMissCount.incrementAndGet()
                DiagnosticEngine.recordAccessibilityOcrFallback(
                    packageName = pkg,
                    status = "SKIP_CHANNEL_MISMATCH",
                    nodeCount = ocrNodes.size,
                    samplePreview = preview,
                    succeeded = false
                )
                return
            }
            when (val res = PaymentPageParser.parse(ocrNodes, channel, now, ocrWidth)) {
                is PageAutoResult.PaymentSuccess -> {
                    consecutiveOcrMissCount.set(0)
                    capturedOnCurrentWindow.set(true)
                    val item = res.item
                    val effectiveOrderNo = item.realOrderNo ?: item.pseudoOrderNo
                    val key = "$pkg|${res.pageType}|${item.merchant}|${item.amountCents}|$effectiveOrderNo"
                    if (markIfFresh(key, now)) {
                        ingestPaymentSuccess(pkg, "${res.pageType}_OCR", ocrNodes.size, item)
                    }
                    DiagnosticEngine.recordAccessibilityOcrFallback(
                        packageName = pkg,
                        status = "HIT:${res.pageType}",
                        nodeCount = ocrNodes.size,
                        samplePreview = preview,
                        succeeded = true
                    )
                }
                is PageAutoResult.BillListItems -> {
                    consecutiveOcrMissCount.incrementAndGet()
                    DiagnosticEngine.log(
                        applicationContext,
                        "A11Y_OCR",
                        "SKIP_AUTO_BILL_LIST pkg=$pkg count=${res.items.size}",
                        DiagnosticSeverity.WARN
                    )
                    DiagnosticEngine.recordAccessibilityOcrFallback(
                        packageName = pkg,
                        status = "SKIP_BILL_LIST",
                        nodeCount = ocrNodes.size,
                        samplePreview = preview,
                        succeeded = false
                    )
                }
                PageAutoResult.None -> {
                    consecutiveOcrMissCount.incrementAndGet()
                    DiagnosticEngine.recordAccessibilityOcrFallback(
                        packageName = pkg,
                        status = "NO_MATCH",
                        nodeCount = ocrNodes.size,
                        samplePreview = preview,
                        succeeded = false
                    )
                    if (PaymentPageParser.isNearMissCandidate(ocrNodes)) {
                        val prev = lastNearMissAtMs.get()
                        if (now - prev >= NEAR_MISS_THROTTLE_MS && lastNearMissAtMs.compareAndSet(prev, now)) {
                            DiagnosticEngine.recordAccessibilityEvent(
                                packageName = pkg,
                                nodeCount = ocrNodes.size,
                                pageType = "NEAR_MISS_OCR",
                                outcome = "UNMATCHED",
                                summaryPreview = preview.take(60),
                                context = applicationContext
                            )
                        }
                    }
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            consecutiveOcrMissCount.incrementAndGet()
            CrashLogger.logBackgroundException(applicationContext, "BillAccessibilityService.ocrFallback($windowClass)", e)
            DiagnosticEngine.recordAccessibilityOcrFallback(
                packageName = pkg,
                status = "ERR_EXCEPTION(${e.javaClass.simpleName})",
                nodeCount = 0,
                samplePreview = "",
                succeeded = false
            )
        } finally {
            ocrMutex.unlock()
        }
    }

    private suspend fun ingestPaymentSuccess(pkg: String, pageType: String, nodeCount: Int, item: ScreenBillItem) {
        try {
            val repo = (application as MochiApp).container.repo
            repo.ensureSeedData()
            val src = if (pkg == PKG_WECHAT) SourceType.SCREEN_WECHAT else SourceType.SCREEN_ALIPAY
            val effectiveOrderNo = item.realOrderNo ?: item.pseudoOrderNo
            val pre = ParsedTx(item.kind, item.amountCents, item.merchant, item.payMethod, effectiveOrderNo, item.occurredAt)
            val result = repo.ingest(
                IngestInput(
                    sourceType = src,
                    packageName = pkg,
                    notifKey = null,
                    rawTitle = when (pageType.removeSuffix("_OCR")) {
                        "WITHDRAWAL_PAGE" -> item.merchant
                        "BILL_DETAIL_PAGE" -> "账单详情页自动记账"
                        "COLLECT_PAGE" -> "收款到账页自动记账"
                        else -> "支付成功页自动记账"
                    },
                    rawContent = item.rawSummary,
                    capturedAt = System.currentTimeMillis(),
                    postTime = item.occurredAt,
                    preParsed = pre,
                    csvOrderNo = effectiveOrderNo
                ),
                batchSilent = false
            )
            val outcome = if (result.reason.isNotBlank()) {
                "${result.decision}(${result.reason})"
            } else {
                result.decision
            }
            DiagnosticEngine.recordAccessibilityEvent(
                packageName = pkg,
                nodeCount = nodeCount,
                pageType = pageType,
                outcome = outcome,
                summaryPreview = "${item.merchant} ${item.amountCents / 100.0} ${item.rawSummary}",
                context = applicationContext
            )
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            CrashLogger.logBackgroundException(applicationContext, "BillAccessibilityService.ingest", e)
            DiagnosticEngine.recordAccessibilityEvent(
                packageName = pkg,
                nodeCount = nodeCount,
                pageType = pageType,
                outcome = "ERROR(${e.javaClass.simpleName})",
                summaryPreview = item.rawSummary,
                context = applicationContext
            )
        }
    }

    override fun onInterrupt() { }

    @Suppress("DEPRECATION")
    private fun recycleCompat(node: AccessibilityNodeInfo) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            try {
                node.recycle()
            } catch (_: Exception) { }
        }
    }

    private fun collectTextNodes(
        node: AccessibilityNodeInfo?,
        out: MutableList<ScreenTextNode>,
        maxNodes: Int,
        maxScreenY: Int
    ) {
        if (node == null || node.isPassword || out.size >= maxNodes) return
        try {
            val rect = Rect()
            try { node.getBoundsInScreen(rect) } catch (_: Exception) { return }
            // 仅跳过明确位于屏幕外的真实坐标节点；保留 rect.isEmpty (0,0,0,0) 的 XWeb 虚拟节点，且不再硬过滤 isVisibleToUser
            if (!rect.isEmpty && (rect.bottom < -50 || rect.top > maxScreenY)) return
            if (!node.isEditable) {
                val t = node.text?.toString()
                if (!t.isNullOrBlank()) {
                    out.add(ScreenTextNode(t, rect.left, rect.top, rect.right, rect.bottom))
                }
                val cd = node.contentDescription?.toString()
                if (!cd.isNullOrBlank() && (t == null || cd != t)) {
                    out.add(ScreenTextNode(cd, rect.left, rect.top, rect.right, rect.bottom))
                }
            } else {
                val cls = node.className?.toString().orEmpty()
                if (node.childCount == 0 && cls.contains("EditText", ignoreCase = true)) {
                    return
                }
            }
            for (i in 0 until node.childCount) {
                if (out.size >= maxNodes) break
                val child = try { node.getChild(i) } catch (_: Exception) { null }
                if (child != null) {
                    try { collectTextNodes(child, out, maxNodes, maxScreenY) } finally { recycleCompat(child) }
                }
            }
        } catch (_: Exception) { }
    }

    companion object {
        private const val MAX_NODES_PER_WINDOW = 420
        private const val MAX_SOURCE_PARENT_CLIMB = 24
        private const val RECENT_KEY_CAPACITY = 40
        private const val DEDUP_COOLDOWN_MS = 30_000L
        private const val NEAR_MISS_THROTTLE_MS = 5_000L
        private const val FIRST_PASS_DELAY_MS = 150L
        private const val THROTTLE_MIN_INTERVAL_MS = 450L
        private const val TRAILING_CHECK_DELAY_MS = 900L
        private const val SOURCE_CRAWL_INTERVAL_MS = 350L
        private const val SOURCE_CACHE_TTL_MS = 2_000L
        private const val EVENT_TEXT_TTL_MS = 2_000L
        private const val PREVIEW_NODE_LIMIT = 12
        private const val OCR_MAX_DIM = 1600
        private const val OCR_MIN_INTERVAL_MS = AccessibilityCapturePolicy.OCR_MIN_INTERVAL_MS
        private const val OCR_MAX_CONSECUTIVE_MISSES = AccessibilityCapturePolicy.OCR_MAX_CONSECUTIVE_MISSES
        private const val OCR_SAME_WINDOW_REPROBE_MS = AccessibilityCapturePolicy.OCR_SAME_WINDOW_REPROBE_MS
        private const val OCR_SCREENSHOT_TIMEOUT_MS = 4_000L
        private const val SCREENSHOT_EVENT_FRESH_MS = 1_500L
        private const val WINDOW_TRANSITION_SETTLE_MS = 550L

        val liveConnected = MutableStateFlow(false)

        internal fun isRealWindowClass(className: String): Boolean =
            AccessibilityCapturePolicy.isRealWindowClass(className)

        internal fun isExcludedNonPaymentWindow(windowClass: String): Boolean =
            AccessibilityCapturePolicy.isExcludedNonPaymentWindow(windowClass)

        internal fun isKnownPaymentOrBillWindow(windowClass: String): Boolean =
            AccessibilityCapturePolicy.isKnownPaymentOrBillWindow(windowClass)

        internal fun shouldTriggerOcrFallback(
            sdkInt: Int,
            pkg: String?,
            windowClass: String,
            a11yNodeCount: Int,
            lastOcrAtMs: Long,
            nowMs: Long,
            consecutiveMissCount: Int,
            minIntervalMs: Long = OCR_MIN_INTERVAL_MS,
            maxConsecutiveMisses: Int = OCR_MAX_CONSECUTIVE_MISSES,
            capturedOnCurrentWindow: Boolean = false,
            sameWindowReprobeMs: Long = OCR_SAME_WINDOW_REPROBE_MS
        ): Boolean = AccessibilityCapturePolicy.shouldTriggerOcrFallback(
            sdkInt = sdkInt,
            pkg = pkg,
            windowClass = windowClass,
            a11yNodeCount = a11yNodeCount,
            lastOcrAtMs = lastOcrAtMs,
            nowMs = nowMs,
            consecutiveMissCount = consecutiveMissCount,
            minIntervalMs = minIntervalMs,
            maxConsecutiveMisses = maxConsecutiveMisses,
            capturedOnCurrentWindow = capturedOnCurrentWindow,
            sameWindowReprobeMs = sameWindowReprobeMs
        )

        internal fun formatScreenshotErrorStatus(errorCode: Int): String =
            AccessibilityCapturePolicy.formatScreenshotErrorStatus(errorCode)

        internal fun computeThrottleDelayMs(
            lastRunAtMs: Long,
            nowMs: Long,
            isAlreadyScheduled: Boolean,
            minIntervalMs: Long = 450L,
            leadingDelayMs: Long = 150L
        ): Long? = AccessibilityCapturePolicy.computeThrottleDelayMs(
            lastRunAtMs = lastRunAtMs,
            nowMs = nowMs,
            isAlreadyScheduled = isAlreadyScheduled,
            minIntervalMs = minIntervalMs,
            leadingDelayMs = leadingDelayMs
        )

        fun shouldHandlePackage(pkg: String?): Boolean =
            AccessibilityCapturePolicy.shouldHandlePackage(pkg)

        fun isServiceEnabled(context: Context): Boolean {
            val enabled = Settings.Secure.getString(context.contentResolver, "enabled_accessibility_services") ?: return false
            val comp = ComponentName(context, BillAccessibilityService::class.java).flattenToString()
            val shortComp = ComponentName(context, BillAccessibilityService::class.java).flattenToShortString()
            return enabled.split(':').any {
                val trimmed = it.trim()
                trimmed.equals(comp, ignoreCase = true) || trimmed.equals(shortComp, ignoreCase = true)
            }
        }

        /**
         * 检查无障碍辅助组件是否已启用。
         * Manifest 默认 android:enabled="false"，因此 COMPONENT_ENABLED_STATE_DEFAULT 视为 false。
         */
        fun isComponentEnabled(context: Context): Boolean {
            val component = ComponentName(context, BillAccessibilityService::class.java)
            return runCatching {
                context.packageManager.getComponentEnabledSetting(component) ==
                    PackageManager.COMPONENT_ENABLED_STATE_ENABLED
            }.getOrDefault(false)
        }

        /**
         * 动态启用/停用无障碍辅助组件，并记录诊断日志。
         */
        fun setComponentEnabled(context: Context, enabled: Boolean): Boolean {
            val app = context.applicationContext ?: context
            val component = ComponentName(app, BillAccessibilityService::class.java)
            val newState = if (enabled) {
                PackageManager.COMPONENT_ENABLED_STATE_ENABLED
            } else {
                PackageManager.COMPONENT_ENABLED_STATE_DISABLED
            }
            return runCatching {
                app.packageManager.setComponentEnabledSetting(
                    component,
                    newState,
                    PackageManager.DONT_KILL_APP
                )
                DiagnosticEngine.log(
                    app,
                    "A11Y",
                    "setComponentEnabled enabled=$enabled",
                    DiagnosticSeverity.PASS
                )
                true
            }.onFailure { e ->
                DiagnosticEngine.log(
                    app,
                    "A11Y",
                    "setComponentEnabled failed enabled=$enabled err=${e.javaClass.simpleName}: ${e.message.orEmpty()}",
                    DiagnosticSeverity.FAIL
                )
            }.getOrDefault(false)
        }
    }
}
