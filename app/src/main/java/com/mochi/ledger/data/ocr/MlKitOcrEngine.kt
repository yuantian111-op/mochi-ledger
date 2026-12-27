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
                    for (block in result.textBlocks) {
                        for (line in block.lines) {
                            val box = line.boundingBox ?: continue
                            val raw = line.text.trim()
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
