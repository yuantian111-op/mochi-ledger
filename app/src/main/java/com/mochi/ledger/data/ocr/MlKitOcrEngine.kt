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
    private val recognizer by lazy {
        TextRecognition.getClient(ChineseTextRecognizerOptions.Builder().build())
    }

    /** 解码截图并裁剪采样到最长边约 3200px（标准 1080×2400 截图不降采样，避免小字/符号识别率下降） */
    fun decodeScaled(bytes: ByteArray, maxDim: Int = 3200): Bitmap? {
        return try {
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
            if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null
            var sample = 1
            while (maxOf(bounds.outWidth, bounds.outHeight) / sample > maxDim * 1.3) sample *= 2
            val opts = BitmapFactory.Options().apply {
                inSampleSize = sample
                inPreferredConfig = Bitmap.Config.ARGB_8888
            }
            BitmapFactory.decodeByteArray(bytes, 0, bytes.size, opts)
        } catch (_: Throwable) {
            null
        }
    }

    /**
     * 识别为带坐标文本节点：以「整行文本」为识别单元（比逐词裁剪识别更准，避免 ¥ 符号被裁丢成数字），
     * 行内有空格分隔的多段（如「支付方式 零钱」）按字符数比例拆成多节点，供既有页面解析器复用。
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
                    if (cont.isActive) cont.resume(nodes)
                }
                .addOnFailureListener { if (cont.isActive) cont.resume(emptyList()) }
                .addOnCanceledListener { if (cont.isActive) cont.resume(emptyList()) }
        } catch (_: Throwable) {
            if (cont.isActive) cont.resume(emptyList())
        }
    }
}
