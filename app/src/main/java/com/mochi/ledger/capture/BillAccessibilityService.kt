package com.mochi.ledger.capture

import android.accessibilityservice.AccessibilityService
import android.content.ComponentName
import android.content.Context
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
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
import kotlinx.coroutines.*

class BillAccessibilityService : AccessibilityService() {
    // 仅处理付款结果，既不点击也不翻页。
    private val autoScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val autoHandler = Handler(Looper.getMainLooper())
    @Volatile private var lastAutoHandledKey: String = ""
    @Volatile private var lastAutoHandledAt: Long = 0L
    private val autoCheckRunnable = Runnable { runAutoCheck() }

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
    }

    override fun onDestroy() {
        autoHandler.removeCallbacksAndMessages(null)
        autoScope.cancel()
        instance = null
        super.onDestroy()
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        // 350ms 防抖：等页面内容稳定后只读一次，避免事件风暴与耗电
        autoHandler.removeCallbacks(autoCheckRunnable)
        autoHandler.postDelayed(autoCheckRunnable, 350L)
    }

    private fun runAutoCheck() {
        try {
            val root = rootInActiveWindow ?: return
            val pkg = root.packageName?.toString().orEmpty()
            if (pkg != PKG_WECHAT && pkg != PKG_ALIPAY) return
            val nodes = mutableListOf<ScreenTextNode>()
            collectTextNodes(root, nodes, maxNodes = 260)
            if (nodes.isEmpty()) return
            val ch = if (pkg == PKG_WECHAT) "WECHAT" else "ALIPAY"
            val now = System.currentTimeMillis()
            val width = resources.displayMetrics.widthPixels
            when (val res = PaymentPageParser.parse(nodes, ch, now, width.coerceAtLeast(720))) {
                is PageAutoResult.None -> return
                is PageAutoResult.PaymentSuccess -> {
                    val item = res.item
                    val key = "$pkg|${res.pageType}|${item.merchant}|${item.amountCents}"
                    if (key == lastAutoHandledKey && now - lastAutoHandledAt < 10_000L) return
                    lastAutoHandledKey = key
                    lastAutoHandledAt = now
                    autoScope.launch { ingestAutoItems(pkg, ch, listOf(item), notifyUser = true) }
                }
                is PageAutoResult.BillListItems -> return
            }
        } catch (_: Exception) { }
    }

    private suspend fun ingestAutoItems(pkg: String, ch: String, items: List<ScreenBillItem>, notifyUser: Boolean) {
        try {
            val repo = (application as MochiApp).container.repo
            repo.ensureSeedData()
            val src = if (pkg == PKG_WECHAT) SourceType.SCREEN_WECHAT else SourceType.SCREEN_ALIPAY
            var anyChanged = false
            for (item in items) {
                val pre = ParsedTx(item.kind, item.amountCents, item.merchant, item.payMethod, item.pseudoOrderNo, item.occurredAt)
                val r = repo.ingest(
                    IngestInput(
                        sourceType = src,
                        packageName = pkg,
                        notifKey = null,
                        rawTitle = if (notifyUser) "支付成功页自动记账" else "账单页顺路自动抓取",
                        rawContent = item.rawSummary,
                        capturedAt = System.currentTimeMillis(),
                        postTime = item.occurredAt,
                        preParsed = pre,
                        csvOrderNo = item.pseudoOrderNo
                    ),
                    batchSilent = !notifyUser
                )
                if (r.decision == "NEW" || r.decision == "MERGE") anyChanged = true
            }
            if (!notifyUser && anyChanged) repo.checkBudgetAlerts()
        } catch (_: Exception) { }
    }

    override fun onInterrupt() { }

    private fun collectTextNodes(node: AccessibilityNodeInfo?, out: MutableList<ScreenTextNode>, maxNodes: Int) {
        if (node == null || node.isPassword || node.isEditable || out.size >= maxNodes) return
        try {
            val rect = android.graphics.Rect()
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
                    try { collectTextNodes(child, out, maxNodes) } finally { try { child.recycle() } catch (_: Exception) { } }
                }
            }
        } catch (_: Exception) { }
    }

    companion object {
        var instance: BillAccessibilityService? = null
            private set

        fun isServiceEnabled(context: Context): Boolean {
            val enabled = Settings.Secure.getString(context.contentResolver, "enabled_accessibility_services") ?: return false
            val comp = ComponentName(context, BillAccessibilityService::class.java).flattenToString()
            val shortComp = ComponentName(context, BillAccessibilityService::class.java).flattenToShortString()
            return enabled.split(':').any { it.equals(comp, ignoreCase = true) || it.equals(shortComp, ignoreCase = true) }
        }
    }
}
