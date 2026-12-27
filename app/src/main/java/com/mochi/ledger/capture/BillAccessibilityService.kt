package com.mochi.ledger.capture

import android.accessibilityservice.AccessibilityService
import android.content.ComponentName
import android.content.Context
import android.graphics.Rect
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import com.mochi.ledger.CrashLogger
import com.mochi.ledger.MochiApp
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
import kotlinx.coroutines.launch

class BillAccessibilityService : AccessibilityService() {
    // 仅处理付款结果页，既不点击也不翻页，也不在后台空转扫账单列表。
    private val autoErrorHandler = CoroutineExceptionHandler { _, e ->
        CrashLogger.logBackgroundException(applicationContext, "BillAccessibilityService", e)
    }
    private val autoScope = CoroutineScope(SupervisorJob() + Dispatchers.IO + autoErrorHandler)
    private val autoHandler = Handler(Looper.getMainLooper())
    @Volatile private var lastAutoHandledKey: String = ""
    @Volatile private var lastAutoHandledAt: Long = 0L
    private val autoCheckRunnable = Runnable { runAutoCheck() }

    override fun onDestroy() {
        autoHandler.removeCallbacksAndMessages(null)
        autoScope.cancel()
        super.onDestroy()
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        val pkg = event?.packageName?.toString()
        if (!shouldHandlePackage(pkg)) return
        // 350ms 防抖：等页面内容稳定后只读一次，避免事件风暴与耗电
        autoHandler.removeCallbacks(autoCheckRunnable)
        autoHandler.postDelayed(autoCheckRunnable, 350L)
    }

    private fun runAutoCheck() {
        val root = try {
            rootInActiveWindow
        } catch (_: Exception) {
            null
        } ?: return
        try {
            val pkg = root.packageName?.toString().orEmpty()
            if (!shouldHandlePackage(pkg)) return
            val nodes = mutableListOf<ScreenTextNode>()
            collectTextNodes(root, nodes, maxNodes = 260)
            if (nodes.isEmpty()) return
            val ch = if (pkg == PKG_WECHAT) "WECHAT" else "ALIPAY"
            val now = System.currentTimeMillis()
            val width = resources.displayMetrics.widthPixels.coerceAtLeast(720)
            val res = PaymentPageParser.parse(nodes, ch, now, width)
            if (res is PageAutoResult.PaymentSuccess) {
                val item = res.item
                val key = "$pkg|${res.pageType}|${item.merchant}|${item.amountCents}"
                if (key == lastAutoHandledKey && now - lastAutoHandledAt < 10_000L) return
                lastAutoHandledKey = key
                lastAutoHandledAt = now
                autoScope.launch { ingestPaymentSuccess(pkg, item) }
            }
        } catch (_: Exception) {
        } finally {
            recycleCompat(root)
        }
    }

    private suspend fun ingestPaymentSuccess(pkg: String, item: ScreenBillItem) {
        try {
            val repo = (application as MochiApp).container.repo
            repo.ensureSeedData()
            val src = if (pkg == PKG_WECHAT) SourceType.SCREEN_WECHAT else SourceType.SCREEN_ALIPAY
            val pre = ParsedTx(item.kind, item.amountCents, item.merchant, item.payMethod, item.pseudoOrderNo, item.occurredAt)
            repo.ingest(
                IngestInput(
                    sourceType = src,
                    packageName = pkg,
                    notifKey = null,
                    rawTitle = "支付成功页自动记账",
                    rawContent = item.rawSummary,
                    capturedAt = System.currentTimeMillis(),
                    postTime = item.occurredAt,
                    preParsed = pre,
                    csvOrderNo = item.pseudoOrderNo
                ),
                batchSilent = false
            )
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            CrashLogger.logBackgroundException(applicationContext, "BillAccessibilityService.ingest", e)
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

    private fun collectTextNodes(node: AccessibilityNodeInfo?, out: MutableList<ScreenTextNode>, maxNodes: Int) {
        if (node == null || node.isPassword || node.isEditable || out.size >= maxNodes) return
        try {
            val rect = Rect()
            try { node.getBoundsInScreen(rect) } catch (_: Exception) { return }
            val t = node.text?.toString()
            if (!t.isNullOrBlank() && node.isVisibleToUser) {
                out.add(ScreenTextNode(t, rect.left, rect.top, rect.right, rect.bottom))
            }
            val cd = node.contentDescription?.toString()
            if (!cd.isNullOrBlank() && node.isVisibleToUser && (t == null || cd != t)) {
                out.add(ScreenTextNode(cd, rect.left, rect.top, rect.right, rect.bottom))
            }
            for (i in 0 until node.childCount) {
                if (out.size >= maxNodes) break
                val child = try { node.getChild(i) } catch (_: Exception) { null }
                if (child != null) {
                    try { collectTextNodes(child, out, maxNodes) } finally { recycleCompat(child) }
                }
            }
        } catch (_: Exception) { }
    }

    companion object {
        fun shouldHandlePackage(pkg: String?): Boolean =
            pkg == PKG_WECHAT || pkg == PKG_ALIPAY

        fun isServiceEnabled(context: Context): Boolean {
            val enabled = Settings.Secure.getString(context.contentResolver, "enabled_accessibility_services") ?: return false
            val comp = ComponentName(context, BillAccessibilityService::class.java).flattenToString()
            val shortComp = ComponentName(context, BillAccessibilityService::class.java).flattenToShortString()
            return enabled.split(':').any {
                val trimmed = it.trim()
                trimmed.equals(comp, ignoreCase = true) || trimmed.equals(shortComp, ignoreCase = true)
            }
        }
    }
}
