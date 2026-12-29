package com.mochi.ledger.capture

import android.os.Build
import com.mochi.ledger.data.ocr.MlKitOcrEngine
import com.mochi.ledger.domain.model.PKG_ALIPAY
import com.mochi.ledger.domain.model.PKG_WECHAT

/**
 * 无障碍自动捕获与离线 OCR 兜底策略层（纯函数，无 Android Context 依赖，便于 JVM 单测）。
 *
 * 注意：
 * - 微信 8.0.81 支付/钱包页真实 Activity 包含 `UIPageFragmentActivity`，已加入白名单；
 * - 支付宝 `XRiverActivity` 无障碍节点开放，不放入强行 OCR 列表（仅当 `a11yNodeCount <= 3` 时才触发 OCR），避免无谓耗电。
 */
object AccessibilityCapturePolicy {
    const val OCR_MIN_INTERVAL_MS = 1_600L
    const val OCR_MAX_CONSECUTIVE_MISSES = 2
    const val OCR_SAME_WINDOW_REPROBE_MS = 2_200L
    const val DEFAULT_MAX_HAMMING = 4

    val EXCLUDED_WINDOW_KEYWORDS = listOf(
        "SnsTimeLineUI",
        "FinderHomeUI",
        "FinderShareFeed",
        "Voip",
        "Camera",
        "Album",
        "Gallery",
        "ImagePreview",
        "SettingsUI",
        "ContactInfoUI",
        "SelectConversationUI",
        "AppBrand",
        "MiniProgram",
        "TinyApp",
        "LauncherUI",
        "Chatting",
        "Sns",
        "Finder",
        "AlipayLogin",
        "MainTab",
        "HomeActivity",
        "Search",
        "Feed",
        "Video",
        "Live",
        "Mall",
        "Shop",
        "Wealth",
        "Fund",
        "Stock"
    )

    val PAYMENT_WINDOW_KEYWORDS = listOf(
        "MMWebViewUI",
        "UIPageFragmentActivity",
        "Wallet",
        "Pay",
        "Remittance",
        "Balance",
        "Fetch",
        "Collect",
        "OrderInfo",
        "Bill",
        "LuckMoney",
        "LuckyMoney",
        "Offline",
        "Tenpay",
        "Cashier",
        "AlipayPay",
        "TradeDetail"
    )

    fun shouldHandlePackage(pkg: String?): Boolean =
        pkg == PKG_WECHAT || pkg == PKG_ALIPAY

    fun isRealWindowClass(className: String): Boolean {
        val cls = className.trim()
        if (!cls.contains('.')) return false
        return !cls.startsWith("android.widget.") &&
            !cls.startsWith("android.view.") &&
            !cls.startsWith("androidx.")
    }

    fun isExcludedNonPaymentWindow(windowClass: String): Boolean {
        if (windowClass.isBlank()) return false
        return EXCLUDED_WINDOW_KEYWORDS.any { windowClass.contains(it, ignoreCase = true) }
    }

    fun isKnownPaymentOrBillWindow(windowClass: String): Boolean {
        if (windowClass.isBlank()) return false
        val simpleClass = windowClass.substringAfterLast('.').trim()
        return PAYMENT_WINDOW_KEYWORDS.any { kw ->
            if (kw.equals("Pay", ignoreCase = true)) {
                // 仅匹配类名，防止包名 `com.alipay.*` 被 "pay" 误匹配导致所有支付宝页面强行 OCR
                simpleClass.contains(kw, ignoreCase = true)
            } else {
                simpleClass.contains(kw, ignoreCase = true) || windowClass.contains(kw, ignoreCase = true)
            }
        }
    }

    private fun isSystemOrImePackage(pkg: String): Boolean {
        val p = pkg.trim().lowercase()
        if (p.isEmpty()) return true
        if (p == "android" || p == "com.android.systemui" || p.startsWith("com.android.systemui.")) return true
        return p.contains("inputmethod") ||
            p.endsWith(".ime") ||
            p.contains(".ime.") ||
            p.contains("keyboard") ||
            p == "com.baidu.input" ||
            p.startsWith("com.baidu.input_") ||
            p == "com.tencent.wetype" ||
            p == "com.sohu.inputmethod.sogou" ||
            p == "com.google.android.inputmethod.latin"
    }

    /**
     * 严格校验当前前台窗口是否归属于 targetPkg，防止用户切屏后尾拍截下其他 App 并错标来源：
     * 1) 若 activeWindowPkg 非空，必须严格等于 targetPkg；
     * 2) 若 activeWindowPkg 为空（极少数保护窗场景），过滤系统 UI 与输入法窗口后，
     *    activeAppWindowPkgs 必须非空、包含 targetPkg 且全部等于 targetPkg。
     */
    fun isForegroundStrictlyTarget(
        targetPkg: String,
        activeWindowPkg: String?,
        activeAppWindowPkgs: List<String>
    ): Boolean {
        if (targetPkg.isBlank()) return false
        val active = activeWindowPkg?.trim()
        if (!active.isNullOrEmpty()) {
            return active == targetPkg
        }
        val appPkgs = activeAppWindowPkgs
            .map { it.trim() }
            .filter { it.isNotEmpty() && !isSystemOrImePackage(it) }
        if (appPkgs.isEmpty()) return false
        return appPkgs.contains(targetPkg) && appPkgs.all { it == targetPkg }
    }

    fun shouldTriggerOcrFallback(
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
    ): Boolean {
        if (sdkInt < Build.VERSION_CODES.R) return false
        if (!shouldHandlePackage(pkg)) return false
        if (windowClass.isBlank()) return false
        if (isExcludedNonPaymentWindow(windowClass)) return false
        val isKnownPayOrBill = isKnownPaymentOrBillWindow(windowClass)
        if (a11yNodeCount > 3 && !isKnownPayOrBill) return false
        if (lastOcrAtMs > 0L && nowMs - lastOcrAtMs < minIntervalMs) return false
        if (consecutiveMissCount >= maxConsecutiveMisses || capturedOnCurrentWindow) {
            val canReprobeSameWindow = isKnownPayOrBill &&
                lastOcrAtMs > 0L &&
                nowMs - lastOcrAtMs >= sameWindowReprobeMs
            if (!canReprobeSameWindow) return false
        }
        return true
    }

    /** 帧环境特征相似度判定：汉明距离 <= maxHamming 视为同一静止画面 */
    fun isSimilarFrame(prevSig: Long?, curSig: Long, maxHamming: Int = DEFAULT_MAX_HAMMING): Boolean {
        if (prevSig == null) return false
        return MlKitOcrEngine.hammingDistance(prevSig, curSig) <= maxHamming
    }

    fun formatScreenshotErrorStatus(errorCode: Int): String = when (errorCode) {
        1 -> "ERR_INTERNAL(1)"
        2 -> "ERR_NO_ACCESS(2)"
        3 -> "ERR_INTERVAL_SHORT(3)"
        4 -> "ERR_INVALID_DISPLAY(4)"
        5 -> "ERR_SECURE_WINDOW(5)"
        else -> "ERR_$errorCode"
    }

    /**
     * 非取消式节流计算：
     * - 若已有采检在排队，返回 null（绝不取消已在排队的任务，防止高频事件饿死）；
     * - 若首次运行或距上次运行已达到 minIntervalMs，返回 leadingDelayMs；
     * - 否则返回剩余间隔，下限为 leadingDelayMs。
     */
    fun computeThrottleDelayMs(
        lastRunAtMs: Long,
        nowMs: Long,
        isAlreadyScheduled: Boolean,
        minIntervalMs: Long = 450L,
        leadingDelayMs: Long = 150L
    ): Long? {
        if (isAlreadyScheduled) return null
        if (lastRunAtMs <= 0L || nowMs - lastRunAtMs >= minIntervalMs) {
            return leadingDelayMs
        }
        return (minIntervalMs - (nowMs - lastRunAtMs)).coerceAtLeast(leadingDelayMs)
    }
}
