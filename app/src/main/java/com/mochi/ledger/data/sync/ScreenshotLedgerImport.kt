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
import java.security.MessageDigest

/** 只处理用户选取或分享的图片，不枚举相册。
 * 在本机内存里用离线 ML Kit 中文 OCR 识别支付成功页 / 账单详情页 → 解析 → 入账（新建一律进「待确认」）。
 * 全程纯本地：截图不复制、不上传，识别完即释放 Bitmap。
 */
object ScreenshotLedgerImport {
    private const val MAX_RECENT_IMAGE_HASHES = 128

    data class Outcome(
        val recognized: Boolean,
        val newCount: Int = 0,
        val mergeCount: Int = 0,
        val message: String = ""
    )

    private val mutex = Mutex()
    private val recentImageHashes = object : LinkedHashMap<String, Long>(64, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Long>?): Boolean {
            return size > MAX_RECENT_IMAGE_HASHES
        }
    }

    /** 基于图片字节生成稳定 SHA-256 摘要，用于同一张截图重复分享去重 */
    fun computeImageSha256(bytes: ByteArray): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(bytes)
        return digest.joinToString("") { "%02x".format(it) }
    }

    /** 检查并可选登记最近已处理的截图摘要（纯逻辑可单测） */
    @Synchronized
    fun isDuplicateImageHash(sha256: String): Boolean = recentImageHashes.containsKey(sha256)

    @Synchronized
    fun markImageHashProcessed(sha256: String, nowMs: Long = System.currentTimeMillis()) {
        recentImageHashes[sha256] = nowMs
    }

    @Synchronized
    internal fun resetRecentHashes() {
        recentImageHashes.clear()
    }

    /** 对外入口：处理一张图片字节（分享到 Mochi 的图片 / 相册选图） */
    suspend fun processImageBytes(context: Context, bytes: ByteArray, sourceLabel: String = "图片"): Outcome {
        if (bytes.isEmpty()) {
            return Outcome(false, message = "图片内容为空，请重新选择或分享截图")
        }
        val app = context.applicationContext as? MochiApp ?: return Outcome(false, message = "应用尚未就绪，请稍后重试")
        return mutex.withLock { processImageLocked(app, bytes, sourceLabel) }
    }

    private suspend fun processImageLocked(app: MochiApp, bytes: ByteArray, sourceLabel: String): Outcome {
        val imageSha256 = computeImageSha256(bytes)
        if (isDuplicateImageHash(imageSha256)) {
            return Outcome(
                recognized = true,
                newCount = 0,
                mergeCount = 0,
                message = "该截图已导入过（内容重复，已自动跳过，未重复入账）"
            )
        }
        val bmp = MlKitOcrEngine.decodeScaled(bytes)
            ?: return Outcome(false, message = "无法解码该图片，请确认文件未损坏且为 JPG/PNG 截图")
        val screenWidth = bmp.width
        val nodes = try {
            MlKitOcrEngine.recognize(bmp)
        } finally {
            try {
                if (!bmp.isRecycled) bmp.recycle()
            } catch (_: Exception) { }
        }
        if (nodes.isEmpty()) {
            return Outcome(false, message = "未在图片中识别到有效文字，请确认截图清晰且包含支付金额")
        }
        val parsed = ScreenshotBillParser.parse(nodes, System.currentTimeMillis(), screenWidth)
            ?: return Outcome(false, message = "未识别到微信/支付宝支付或账单页面，请截取支付成功页或账单详情页后重试")
        val container = app.container
        val repo = container.repo
        val src = if (parsed.channel == "WECHAT") SourceType.SCREEN_WECHAT else SourceType.SCREEN_ALIPAY
        var newCount = 0
        var mergeCount = 0
        var dupCount = 0
        val actionDetails = mutableListOf<String>()
        val dupDetails = mutableListOf<String>()
        val nowMs = System.currentTimeMillis()
        for ((idx, item) in parsed.items.withIndex()) {
            if (item.skip) continue
            val pre = ScreenshotBillParser.toParsedTx(item)
            val stableRawHash = IngestInput.computeRawHash(
                "com.mochi.ledger.screenshot",
                imageSha256,
                "${item.pseudoOrderNo}|$idx"
            )
            val r = repo.ingest(
                IngestInput(
                    sourceType = src,
                    packageName = "com.mochi.ledger.screenshot",
                    notifKey = null,
                    rawTitle = "截图记账($sourceLabel)",
                    rawContent = item.rawSummary,
                    capturedAt = nowMs,
                    postTime = item.occurredAt,
                    preParsed = pre,
                    csvOrderNo = item.pseudoOrderNo,
                    rawHash = stableRawHash,
                    forcePending = true
                ),
                batchSilent = true
            )
            val label = "${item.merchant} ${MoneyUtils.formatYuan(item.amountCents)}"
            when (r.decision) {
                "NEW" -> {
                    newCount++
                    actionDetails.add(label)
                }
                "MERGE" -> {
                    mergeCount++
                    actionDetails.add("$label（已与已有记录合并）")
                }
                "IGNORE" -> {
                    dupCount++
                    dupDetails.add(label)
                }
                else -> { }
            }
        }
        if (newCount + mergeCount + dupCount > 0) {
            markImageHashProcessed(imageSha256, nowMs)
        }
        if (newCount + mergeCount > 0) {
            try { repo.checkBudgetAlerts() } catch (_: Exception) { }
        }
        val chLabel = if (parsed.channel == "WECHAT") "微信" else "支付宝"
        val msg = when {
            newCount > 0 -> "${chLabel} · 新增 $newCount 笔待确认：${actionDetails.joinToString("、")}"
            mergeCount > 0 -> "${chLabel} · 补全 $mergeCount 笔已有记录：${actionDetails.joinToString("、")}"
            dupCount > 0 -> "${chLabel} · ${dupDetails.joinToString("、")}（与已有记录重复，已自动跳过）"
            else -> "${chLabel} · 未识别到可入账的支付信息（可能为交易关闭或非成交记录）"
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
