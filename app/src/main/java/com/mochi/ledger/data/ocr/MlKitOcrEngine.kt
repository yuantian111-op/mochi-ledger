package com.mochi.ledger.data.ocr

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.chinese.ChineseTextRecognizerOptions
import com.mochi.ledger.parser.ScreenTextNode
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlin.coroutines.resume

/**
 * 纯本地离线 OCR：ML Kit 中文文字识别（捆绑模型，不联网、无需 Google Play 服务）。
 * 仅在本机内存中处理截图 Bitmap，识别完由调用方立即 recycle，不写盘、不上传。
 */
object MlKitOcrEngine {
    const val DEFAULT_MAX_DIM = 2048

    private val OCR_FINANCE_REPLACEMENTS = listOf(
        "零钱线充值" to "零钱充值",
        "余颜" to "余额",
        "余频" to "余额",
        "余類" to "余额",
        "余颕" to "余额",
        "余領" to "余额",
        "零线" to "零钱",
        "提現" to "提现",
        "実付" to "实付",
        "招商銀行" to "招商银行",
        "银銀行" to "银行",
        "校圆" to "校园",
        "枝圆" to "校园",
        "姜团" to "美团"
    )

    /** 修正金融界面高频 OCR 错字（如细体「余额」被误识为「余颜」等） */
    fun normalizeOcrFinanceText(raw: String): String {
        if (raw.isEmpty()) return raw
        var out = raw
        for ((bad, good) in OCR_FINANCE_REPLACEMENTS) {
            if (out.contains(bad)) {
                out = out.replace(bad, good)
            }
        }
        return out
    }

    /** 8×8 差分灰度指纹（dHash，缩至 9×8 逐行比较相邻像素亮度，耗时 <1ms，零内存残留） */
    fun computeFrameSignature(bitmap: Bitmap): Long {
        if (bitmap.isRecycled || bitmap.width <= 0 || bitmap.height <= 0) return 0L
        var scaled: Bitmap? = null
        return try {
            scaled = Bitmap.createScaledBitmap(bitmap, 9, 8, true)
            val pixels = IntArray(9 * 8)
            scaled.getPixels(pixels, 0, 9, 0, 0, 9, 8)
            var hash = 0L
            for (y in 0 until 8) {
                val rowOffset = y * 9
                for (x in 0 until 8) {
                    val c1 = pixels[rowOffset + x]
                    val c2 = pixels[rowOffset + x + 1]
                    val l1 = (((c1 shr 16) and 0xFF) * 77 + ((c1 shr 8) and 0xFF) * 150 + (c1 and 0xFF) * 29) shr 8
                    val l2 = (((c2 shr 16) and 0xFF) * 77 + ((c2 shr 8) and 0xFF) * 150 + (c2 and 0xFF) * 29) shr 8
                    if (l1 > l2) {
                        hash = hash or (1L shl (y * 8 + x))
                    }
                }
            }
            hash
        } catch (_: Throwable) {
            0L
        } finally {
            if (scaled != null && scaled !== bitmap) {
                try {
                    if (!scaled.isRecycled) scaled.recycle()
                } catch (_: Exception) { }
            }
        }
    }

    /** 64-bit 指纹汉明距离 */
    fun hammingDistance(a: Long, b: Long): Int = java.lang.Long.bitCount(a xor b)

    private val recognizer by lazy {
        TextRecognition.getClient(ChineseTextRecognizerOptions.Builder().build())
    }

    /** 计算 2 的幂次采样率，确保解码后长边 <= maxDim */
    fun computeInSampleSize(outWidth: Int, outHeight: Int, maxDim: Int = DEFAULT_MAX_DIM): Int {
        if (outWidth <= 0 || outHeight <= 0 || maxDim <= 0) return 1
        var sample = 1
        while (maxOf(outWidth, outHeight) / sample > maxDim) {
            sample *= 2
        }
        return sample
    }

    /** 解码截图并将长边严格控制在 <= 2048px，防止高分辨率长截图 OOM，临时 Bitmap 在 finally 中安全 recycle */
    fun decodeScaled(bytes: ByteArray, maxDim: Int = DEFAULT_MAX_DIM): Bitmap? {
        if (bytes.isEmpty()) return null
        var decoded: Bitmap? = null
        return try {
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
            if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null
            val sample = computeInSampleSize(bounds.outWidth, bounds.outHeight, maxDim)
            val opts = BitmapFactory.Options().apply {
                inSampleSize = sample
                inPreferredConfig = Bitmap.Config.ARGB_8888
            }
            decoded = BitmapFactory.decodeByteArray(bytes, 0, bytes.size, opts) ?: return null
            val curMax = maxOf(decoded.width, decoded.height)
            if (curMax > maxDim && maxDim > 0) {
                val scale = maxDim.toFloat() / curMax.toFloat()
                val targetW = (decoded.width * scale).toInt().coerceAtLeast(1)
                val targetH = (decoded.height * scale).toInt().coerceAtLeast(1)
                val scaled = Bitmap.createScaledBitmap(decoded, targetW, targetH, true)
                if (scaled !== decoded) {
                    val temp = decoded
                    decoded = scaled
                    try {
                        if (!temp.isRecycled) temp.recycle()
                    } catch (_: Exception) { }
                }
                scaled
            } else {
                decoded
            }
        } catch (_: Throwable) {
            decoded?.let {
                try {
                    if (!it.isRecycled) it.recycle()
                } catch (_: Exception) { }
            }
            null
        }
    }

    /**
     * 将 AccessibilityService.takeScreenshot 返回的 HARDWARE Bitmap 安全拷贝为软件 ARGB_8888 Bitmap 并按长边等比缩放。
     * 若原图本身已为非 HARDWARE Bitmap 同样兼容；返回的新 Bitmap 由调用方负责在 finally 中 recycle。
     */
    fun copyAndScaleBitmap(source: Bitmap, maxDim: Int = 1600): Bitmap? {
        var soft: Bitmap? = null
        var returned: Bitmap? = null
        return try {
            if (source.isRecycled || source.width <= 0 || source.height <= 0) return null
            soft = source.copy(Bitmap.Config.ARGB_8888, false) ?: return null
            val curMax = maxOf(soft.width, soft.height)
            returned = if (maxDim > 0 && curMax > maxDim) {
                val scale = maxDim.toFloat() / curMax.toFloat()
                val targetW = (soft.width * scale).toInt().coerceAtLeast(1)
                val targetH = (soft.height * scale).toInt().coerceAtLeast(1)
                Bitmap.createScaledBitmap(soft, targetW, targetH, true)
            } else {
                soft
            }
            returned
        } catch (_: Throwable) {
            returned?.let {
                if (it !== soft) {
                    try {
                        if (!it.isRecycled) it.recycle()
                    } catch (_: Exception) { }
                }
            }
            soft?.let {
                try {
                    if (!it.isRecycled) it.recycle()
                } catch (_: Exception) { }
            }
            null
        } finally {
            if (soft != null && returned != null && returned !== soft) {
                try {
                    if (!soft.isRecycled) soft.recycle()
                } catch (_: Exception) { }
            }
        }
    }

    /**
     * 按视觉行序重排文本节点：基于 boundingBox top/centerY 分行，行内按 left 升序排列，
     * 避免账单详情页左右两栏（如「付款方式   零钱」「支付时间   2026-...」）被默认块序拆散。
     */
    fun reorderNodesByVisualLines(nodes: List<ScreenTextNode>): List<ScreenTextNode> {
        val cleaned = nodes.filter { it.text.isNotBlank() }
        if (cleaned.size <= 1) return cleaned
        val sorted = cleaned.sortedWith(compareBy({ it.top }, { it.left }))
        val rows = mutableListOf<MutableList<ScreenTextNode>>()
        for (node in sorted) {
            val nodeH = (node.bottom - node.top).coerceAtLeast(12)
            val targetRow = rows.firstOrNull { row ->
                val avgCenterY = row.map { it.centerY }.average()
                val avgH = row.map { (it.bottom - it.top).coerceAtLeast(12) }.average()
                val tolerance = maxOf(10.0, minOf(avgH, nodeH.toDouble()) * 0.55)
                kotlin.math.abs(node.centerY - avgCenterY) <= tolerance
            }
            if (targetRow != null) {
                targetRow.add(node)
            } else {
                rows.add(mutableListOf(node))
            }
        }
        return rows
            .sortedBy { row -> row.map { it.top }.average() }
            .flatMap { row -> row.sortedBy { it.left } }
    }

    /**
     * 识别为带坐标文本节点：以「整行文本」为识别单元（比逐词裁剪识别更准，避免 ¥ 符号被裁丢成数字），
     * 行内有空格分隔的多段（如「支付方式 零钱」）按字符数比例拆成多节点，并按视觉行序重排。
     */
    suspend fun recognize(bitmap: Bitmap): List<ScreenTextNode> = suspendCancellableCoroutine { cont ->
        try {
            val image = InputImage.fromBitmap(bitmap, 0)
            recognizer.process(image)
                .addOnSuccessListener { result ->
                    val nodes = mutableListOf<ScreenTextNode>()
                    val filterStatusBar = bitmap.height >= 1000 && bitmap.height > bitmap.width
                    val statusBarBottomPx = (bitmap.height * 0.055f).toInt()
                    for (block in result.textBlocks) {
                        for (line in block.lines) {
                            val box = line.boundingBox ?: continue
                            if (filterStatusBar && box.bottom <= statusBarBottomPx) continue
                            val raw = normalizeOcrFinanceText(line.text.trim())
                            if (raw.isEmpty()) continue
                            val parts = raw.split(Regex("\\s+")).filter { it.isNotEmpty() }
                            if (parts.size <= 1) {
                                nodes.add(ScreenTextNode(raw, box.left, box.top, box.right, box.bottom))
                            } else {
                                val totalChars = parts.sumOf { it.length }.coerceAtLeast(1)
                                val totalW = (box.right - box.left).toFloat()
                                var x = box.left.toFloat()
                                for (p in parts) {
                                    val w = totalW * p.length / totalChars
                                    val l = x.toInt()
                                    val r = (x + w).toInt()
                                    nodes.add(ScreenTextNode(p, l, box.top, r, box.bottom))
                                    x += w
                                }
                            }
                        }
                    }
                    if (cont.isActive) cont.resume(reorderNodesByVisualLines(nodes))
                }
                .addOnFailureListener { if (cont.isActive) cont.resume(emptyList()) }
                .addOnCanceledListener { if (cont.isActive) cont.resume(emptyList()) }
        } catch (_: Throwable) {
            if (cont.isActive) cont.resume(emptyList())
        }
    }
}
