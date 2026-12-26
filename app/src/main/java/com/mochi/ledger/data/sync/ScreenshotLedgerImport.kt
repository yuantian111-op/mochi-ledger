package com.mochi.ledger.data.sync

import android.content.Context
import com.mochi.ledger.MochiApp
import com.mochi.ledger.capture.NotificationHelper
import com.mochi.ledger.data.ocr.MlKitOcrEngine
import com.mochi.ledger.domain.dedup.IngestInput
import com.mochi.ledger.domain.model.SourceType
import com.mochi.ledger.parser.MoneyUtils
import com.mochi.ledger.parser.ScreenshotBillParser
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/** 只处理用户选取或分享的图片，不枚举相册。
 * 在本机内存里用离线 ML Kit 中文 OCR 识别支付成功页 / 账单详情页 → 解析 → 入账（新建一律进「待确认」）。
 * 全程纯本地：截图不复制、不上传，识别完即释放 Bitmap。
 */
object ScreenshotLedgerImport {
    data class Outcome(
        val recognized: Boolean,
        val newCount: Int = 0,
        val mergeCount: Int = 0,
        val message: String = ""
    )

    private val mutex = Mutex()
    /** 对外入口：处理一张图片字节（分享到 Mochi 的图片 / 相册选图） */
    suspend fun processImageBytes(context: Context, bytes: ByteArray, sourceLabel: String = "图片"): Outcome {
        val app = context.applicationContext as? MochiApp ?: return Outcome(false)
        return mutex.withLock { processImageLocked(app, bytes, sourceLabel) }
    }

    private suspend fun processImageLocked(app: MochiApp, bytes: ByteArray, sourceLabel: String): Outcome {
        val bmp = MlKitOcrEngine.decodeScaled(bytes) ?: return Outcome(false)
        val screenWidth = bmp.width
        val nodes = try {
            MlKitOcrEngine.recognize(bmp)
        } finally {
            try { bmp.recycle() } catch (_: Exception) { }
        }
        if (nodes.isEmpty()) return Outcome(false)
        val parsed = ScreenshotBillParser.parse(nodes, System.currentTimeMillis(), screenWidth) ?: return Outcome(false)
        val container = app.container
        val repo = container.repo
        val src = if (parsed.channel == "WECHAT") SourceType.SCREEN_WECHAT else SourceType.SCREEN_ALIPAY
        var newCount = 0
        var mergeCount = 0
        val details = mutableListOf<String>()
        for (item in parsed.items) {
            if (item.skip) continue
            val pre = ScreenshotBillParser.toParsedTx(item)
            val r = repo.ingest(
                IngestInput(
                    sourceType = src,
                    packageName = "com.mochi.ledger.screenshot",
                    notifKey = null,
                    rawTitle = "截图记账($sourceLabel)",
                    rawContent = item.rawSummary,
                    capturedAt = System.currentTimeMillis(),
                    postTime = item.occurredAt,
                    preParsed = pre,
                    csvOrderNo = item.pseudoOrderNo,
                    forcePending = true
                ),
                batchSilent = true
            )
            val label = "${item.merchant} ${MoneyUtils.formatYuan(item.amountCents)}"
            when (r.decision) {
                "NEW" -> { newCount++; details.add(label) }
                "MERGE" -> { mergeCount++; details.add("$label（已与已有记录合并）") }
                else -> { }
            }
        }
        if (newCount + mergeCount > 0) {
            try { repo.checkBudgetAlerts() } catch (_: Exception) { }
        }
        val chLabel = if (parsed.channel == "WECHAT") "微信" else "支付宝"
        val msg = when {
            newCount > 0 -> "${chLabel} · 新增 $newCount 笔待确认：${details.joinToString("、")}"
            mergeCount > 0 -> "${chLabel} · 补全 $mergeCount 笔已有记录：${details.joinToString("、")}"
            details.isNotEmpty() -> "${chLabel} · ${details.joinToString("、")}（与已有记录重复，已跳过）"
            else -> "${chLabel} · 未识别到可入账的支付信息"
        }
        if (newCount > 0) {
            try {
                NotificationHelper.postSyncResultNotification(
                    app,
                    "截图记账 · 新增 $newCount 笔待确认",
                    "$msg\n识别自本机截图离线 OCR，已放入「待确认」，请打开 App 核对金额/商户/分类后再确认。"
                )
            } catch (_: Exception) { }
        }
        return Outcome(true, newCount, mergeCount, msg)
    }
}
