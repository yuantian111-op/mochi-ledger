package com.mochi.ledger.parser

import com.mochi.ledger.domain.model.Channel
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.nio.charset.Charset
import java.nio.charset.CodingErrorAction
import java.time.LocalDateTime
import java.time.ZoneId
import java.time.format.DateTimeFormatter

data class CsvRow(
    val channel: Channel, // WECHAT or ALIPAY
    val orderNo: String?,
    val occurredAt: Long,
    val kind: ParsedKind?,  // EXPENSE / INCOME / REFUND；null 表示 INTERNAL（中性交易）
    val isInternal: Boolean,
    val amountCents: Long,
    val merchant: String,
    val payMethod: String? = null,
    val note: String = "",
    val refundCentsInRow: Long = 0L,
    val refundTimeMs: Long? = null,
    val isClosed: Boolean = false
)

data class CsvParseOutcome(
    val channel: Channel,
    val encodingName: String,
    val rows: List<CsvRow>,
    val skippedMalformedCount: Int
)

class CsvFormatException(message: String) : Exception(message)

object CsvBillParser {
    private val ZONE = ZoneId.of("Asia/Shanghai")
    private val FMT_FULL = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss")
    private val FMT_NO_SEC = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm")

    /** 编码自动识别：UTF-8 BOM / UTF-16 BOM -> 严格 UTF-8 -> 回退 GB18030 */
    fun decodeCsvBytes(bytes: ByteArray): Pair<String, String> {
        if (bytes.size >= 3 && bytes[0] == 0xEF.toByte() && bytes[1] == 0xBB.toByte() && bytes[2] == 0xBF.toByte()) {
            return "UTF-8(BOM)" to String(bytes, 3, bytes.size - 3, Charsets.UTF_8)
        }
        if (bytes.size >= 2 && bytes[0] == 0xFF.toByte() && bytes[1] == 0xFE.toByte()) {
            return "UTF-16LE" to String(bytes, 2, bytes.size - 2, Charsets.UTF_16LE)
        }
        if (bytes.size >= 2 && bytes[0] == 0xFE.toByte() && bytes[1] == 0xFF.toByte()) {
            return "UTF-16BE" to String(bytes, 2, bytes.size - 2, Charsets.UTF_16BE)
        }
        try {
            val decoder = Charsets.UTF_8.newDecoder()
                .onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT)
            val cb = decoder.decode(ByteBuffer.wrap(bytes))
            var s = cb.toString()
            if (s.startsWith("\uFEFF")) s = s.substring(1)
            return "UTF-8" to s
        } catch (_: CharacterCodingException) {
            val gb = Charset.forName("GB18030")
            val s = String(bytes, gb).trimStart('\uFEFF')
            return "GB18030(GBK)" to s
        }
    }

    /**
     * 标准 CSV 解析状态机（支持双引号包裹、"" 转义、引号内逗号与换行；不吞中间空列）
     */
    fun parseCsvMatrix(input: String): List<List<String>> {
        val rows = mutableListOf<List<String>>()
        val currentRow = mutableListOf<String>()
        val field = StringBuilder()
        var inQuotes = false
        var i = 0
        val n = input.length

        fun endField() {
            currentRow.add(field.toString())
            field.setLength(0)
        }
        fun endRow() {
            endField()
            // 跳过完全为空的行
            if (currentRow.any { it.isNotBlank() }) rows.add(currentRow.toList())
            currentRow.clear()
        }

        while (i < n) {
            val c = input[i]
            if (inQuotes) {
                if (c == '"') {
                    if (i + 1 < n && input[i + 1] == '"') {
                        field.append('"')
                        i += 2
                        continue
                    } else {
                        inQuotes = false
                    }
                } else {
                    field.append(c)
                }
            } else {
                when (c) {
                    '"' -> {
                        if (field.isNotEmpty() && field.toString().trim().isEmpty()) {
                            field.setLength(0)
                        }
                        inQuotes = true
                    }
                    ',' -> endField()
                    '\n' -> endRow()
                    '\r' -> {
                        if (i + 1 < n && input[i + 1] == '\n') i++
                        endRow()
                    }
                    else -> field.append(c)
                }
            }
            i++
        }
        if (field.isNotEmpty() || currentRow.isNotEmpty()) endRow()
        return rows
    }

    private val FMT_SLASH_FULL = DateTimeFormatter.ofPattern("yyyy/M/d H:mm:ss")
    private val FMT_SLASH_NO_SEC = DateTimeFormatter.ofPattern("yyyy/M/d H:mm")
    private val FMT_FLEX_FULL = DateTimeFormatter.ofPattern("yyyy-M-d H:mm:ss")
    private val FMT_FLEX_NO_SEC = DateTimeFormatter.ofPattern("yyyy-M-d H:mm")

    private val CLOSED_STATE_KEYWORDS = listOf(
        "交易关闭", "已撤销", "支付失败", "已全额退款", "全额退款", "等待付款", "待付款", "已关闭", "订单关闭"
    )

    private val PURE_INTERNAL_KEYWORDS = listOf(
        "零钱通转入", "转入零钱通", "零钱通转出", "转出零钱通", "转出到零钱", "零钱通收益",
        "余额宝转入", "转入余额宝", "余额宝-自动转入", "余额宝-单次转入", "余额宝转出", "转出余额宝", "转出至余额",
        "余额宝收益", "收益发放",
        "信用卡还款", "花呗还款", "白条还款", "信用卡自动还款",
        "零钱提现", "余额提现", "提现到银行卡", "零钱充值", "余额充值", "充值零钱",
        "转账到银行卡", "零钱转账给自己", "本人银行卡转入零钱"
    )

    fun cleanCell(s: String?): String {
        if (s == null) return ""
        var t = s
            .replace("\uFEFF", "")
            .replace("\u00A0", " ")
            .replace("\u3000", " ")
            .trim()
        while (t.startsWith("`") || t.startsWith("'") || t.startsWith("\t")) {
            t = t.removePrefix("`").removePrefix("'").trimStart('\t').trim()
        }
        t = t.removeSurrounding("\"").trim()
        while (t.startsWith("`") || t.startsWith("'")) {
            t = t.drop(1).trim()
        }
        return t
    }

    private fun isClosedState(state: String): Boolean = CLOSED_STATE_KEYWORDS.any { state.contains(it) }

    /**
     * 与通知解析口径对齐：仅纯转入/转出/收益/提现/还信用卡/充值零钱判为内部中性交易；
     * 使用零钱通/余额宝付款的真实商户消费仍为 EXPENSE。
     */
    private fun isPureInternalRow(tType: String, party: String, goods: String, dir: String): Boolean {
        if (dir.contains("中性交易") || dir.contains("不计收支") || dir == "/") return true
        val combined = "$tType $goods"
        if (PURE_INTERNAL_KEYWORDS.any { combined.contains(it) }) return true
        if (tType.contains("提现") && (dir != "支出" || party.contains("零钱") || party.contains("余额"))) return true
        if ((tType.contains("零钱通") || tType.contains("余额宝") || party == "余额宝" || party == "零钱通") &&
            (combined.contains("转入") || combined.contains("转出") || combined.contains("收益"))
        ) {
            return true
        }
        return false
    }

    private fun parseCsvAmount(raw: String?): Pair<Long?, Boolean> {
        val cleaned = cleanCell(raw)
        if (cleaned.isEmpty() || cleaned == "-") return null to false
        val isNeg = cleaned.startsWith("-") || cleaned.startsWith("\u2212") ||
            Regex("^\\s*(?:[¥￥]|RMB|CNY|人民币)?\\s*[-\\u2212]", RegexOption.IGNORE_CASE).containsMatchIn(cleaned)
        val cents = MoneyUtils.parseAbsToCents(cleaned)
        return cents to isNeg
    }

    private fun normHeader(s: String): String = cleanCell(s).replace("（", "(").replace("）", ")")

    private fun findCol(headers: List<String>, exactNames: List<String>, fallbackPrefix: String? = null, excludeContains: String? = null): Int {
        val norm = headers.map { normHeader(it) }
        for (ex in exactNames) {
            val idx = norm.indexOf(ex)
            if (idx >= 0) return idx
        }
        if (fallbackPrefix != null) {
            return norm.indexOfFirst { it.startsWith(fallbackPrefix) && (excludeContains == null || !it.contains(excludeContains)) }
        }
        return -1
    }

    private fun parseTime(raw: String): Long? {
        val t = cleanCell(raw).replace(Regex("\\s+"), " ")
        if (t.isEmpty() || t == "-") return null
        for (fmt in listOf(FMT_FULL, FMT_NO_SEC, FMT_FLEX_FULL, FMT_FLEX_NO_SEC, FMT_SLASH_FULL, FMT_SLASH_NO_SEC)) {
            try {
                return LocalDateTime.parse(t, fmt).atZone(ZONE).toInstant().toEpochMilli()
            } catch (_: Exception) { }
        }
        return null
    }

    fun parse(bytes: ByteArray): CsvParseOutcome {
        val (encodingName, text) = decodeCsvBytes(bytes)
        val matrix = parseCsvMatrix(text)
        var headerIdx = -1
        var channel: Channel? = null

        val limit = minOf(60, matrix.size)
        for (i in 0 until limit) {
            val row = matrix[i]
            val normed = row.map { normHeader(it) }
            val hasTxTime = normed.contains("交易时间")
            val hasTxNo = normed.contains("交易单号")
            if (hasTxTime && hasTxNo) {
                headerIdx = i; channel = Channel.WECHAT; break
            }
            val hasAliNo = normed.contains("交易号") || normed.contains("支付宝交易号")
            val hasDir = normed.contains("收/支") || normed.contains("交易状态")
            if (hasAliNo && hasDir) {
                headerIdx = i; channel = Channel.ALIPAY; break
            }
        }
        if (headerIdx < 0 || channel == null) {
            throw CsvFormatException("未找到微信/支付宝官方账单 CSV 表头（支持 .csv 而非 xlsx/PDF）")
        }

        val headers = matrix[headerIdx]
        val rows = mutableListOf<CsvRow>()
        var malformed = 0

        if (channel == Channel.WECHAT) {
            val cTime = findCol(headers, listOf("交易时间"))
            val cType = findCol(headers, listOf("交易类型"))
            val cParty = findCol(headers, listOf("交易对方"))
            val cGoods = findCol(headers, listOf("商品"))
            val cDir = findCol(headers, listOf("收/支"))
            val cAmt = findCol(headers, listOf("金额(元)"), "金额")
            val cPay = findCol(headers, listOf("支付方式"))
            val cState = findCol(headers, listOf("当前状态"))
            val cOrder = findCol(headers, listOf("交易单号"))
            val cRemark = findCol(headers, listOf("备注"))

            for (r in matrix.drop(headerIdx + 1)) {
                if (r.isEmpty()) continue
                val first = cleanCell(r.getOrNull(0))
                if (first.startsWith("------")) break
                val timeMs = if (cTime >= 0) parseTime(r.getOrNull(cTime).orEmpty()) else null
                val (amt, isNegAmt) = if (cAmt >= 0) parseCsvAmount(r.getOrNull(cAmt)) else (null to false)
                if (timeMs == null || amt == null) { malformed++; continue }

                val tType = cleanCell(r.getOrNull(cType))
                val party = cleanCell(r.getOrNull(cParty))
                val goods = cleanCell(r.getOrNull(cGoods))
                val dir = cleanCell(r.getOrNull(cDir))
                val state = cleanCell(r.getOrNull(cState))
                val pay = cleanCell(r.getOrNull(cPay)).ifBlank { null }
                val remark = cleanCell(r.getOrNull(cRemark))
                val orderNo = cleanCell(r.getOrNull(cOrder)).let { if (it.isEmpty() || it == "-") null else it }

                val closed = isClosedState(state)
                val isRefund = !(dir == "支出" && closed) && (
                    tType.contains("退款") ||
                        state.contains("退款成功") ||
                        (dir == "收入" && (goods.contains("退款") || remark.contains("退款") || state.contains("退款")))
                    )
                val isInternal = !isRefund && isPureInternalRow(tType, party, goods, dir)

                val (kind, internalFlag) = when {
                    isRefund -> ParsedKind.REFUND to false
                    isInternal -> null to true
                    dir == "支出" || isNegAmt -> ParsedKind.EXPENSE to false
                    dir == "收入" -> ParsedKind.INCOME to false
                    else -> ParsedKind.EXPENSE to false
                }

                rows.add(
                    CsvRow(
                        channel = Channel.WECHAT,
                        orderNo = orderNo,
                        occurredAt = timeMs,
                        kind = kind,
                        isInternal = internalFlag || closed,
                        amountCents = amt,
                        merchant = party.ifBlank { goods.ifBlank { "微信交易" } },
                        payMethod = pay,
                        note = remark,
                        isClosed = closed
                    )
                )
            }
        } else {
            val cOrder = findCol(headers, listOf("交易号", "支付宝交易号"), null)
            val cCreateTime = findCol(headers, listOf("交易创建时间"))
            val cPayTime = findCol(headers, listOf("付款时间"))
            val cModTime = findCol(headers, listOf("最近修改时间"))
            val cType = findCol(headers, listOf("类型", "交易类型"))
            val cParty = findCol(headers, listOf("交易对方"))
            val cGoods = findCol(headers, listOf("商品名称", "商品说明"))
            val cAmt = findCol(headers, listOf("金额(元)"), "金额")
            val cDir = findCol(headers, listOf("收/支"))
            val cState = findCol(headers, listOf("交易状态"))
            val cRefund = findCol(headers, listOf("成功退款(元)"), "成功退款")

            for (r in matrix.drop(headerIdx + 1)) {
                if (r.isEmpty()) continue
                val first = cleanCell(r.getOrNull(0))
                if (first.startsWith("------") || (first.startsWith("共") && first.contains("笔"))) break

                val payTimeMs = if (cPayTime >= 0) parseTime(r.getOrNull(cPayTime).orEmpty()) else null
                val createTimeMs = if (cCreateTime >= 0) parseTime(r.getOrNull(cCreateTime).orEmpty()) else null
                val timeMs = payTimeMs ?: createTimeMs
                val modMs = if (cModTime >= 0) parseTime(r.getOrNull(cModTime).orEmpty()) else null
                val (amt, isNegAmt) = if (cAmt >= 0) parseCsvAmount(r.getOrNull(cAmt)) else (null to false)
                if (timeMs == null || amt == null) { malformed++; continue }

                val orderNo = cleanCell(r.getOrNull(cOrder)).let { if (it.isEmpty() || it == "-") null else it }
                val tType = cleanCell(r.getOrNull(cType))
                val party = cleanCell(r.getOrNull(cParty))
                val goods = cleanCell(r.getOrNull(cGoods))
                val dir = cleanCell(r.getOrNull(cDir))
                val state = cleanCell(r.getOrNull(cState))
                val payMethod = findCol(headers, listOf("收/付款方式", "付款方式", "支付方式")).takeIf { it >= 0 }
                    ?.let { cleanCell(r.getOrNull(it)).ifBlank { null } }
                val closed = isClosedState(state)
                val refundInRow = if (cRefund >= 0) (parseCsvAmount(r.getOrNull(cRefund)).first ?: 0L) else 0L

                val isRefundRow = refundInRow == 0L && !(dir == "支出" && closed) && (
                    tType.contains("退款") ||
                        state.contains("退款成功") ||
                        (dir == "收入" && (state.contains("退款") || goods.contains("退款")))
                    )
                val isInternal = !isRefundRow && (
                    dir.isEmpty() || dir == "-" || isPureInternalRow(tType, party, goods, dir) ||
                        (state.contains("退款") && dir != "支出" && dir != "收入")
                    )

                val (kind, internalFlag) = when {
                    isRefundRow -> ParsedKind.REFUND to false
                    isInternal -> null to true
                    dir == "支出" || isNegAmt -> ParsedKind.EXPENSE to false
                    dir == "收入" -> ParsedKind.INCOME to false
                    else -> null to true
                }

                val refundTime = if (refundInRow > 0L && modMs != null && modMs >= timeMs) modMs else timeMs
                rows.add(
                    CsvRow(
                        channel = Channel.ALIPAY,
                        orderNo = orderNo,
                        occurredAt = timeMs,
                        kind = kind,
                        isInternal = internalFlag || closed,
                        amountCents = amt,
                        merchant = party.ifBlank { goods.ifBlank { "支付宝交易" } },
                        payMethod = payMethod,
                        note = if (goods.isNotBlank() && goods != party) goods else "",
                        refundCentsInRow = refundInRow,
                        refundTimeMs = refundTime,
                        isClosed = closed
                    )
                )
            }
        }

        return CsvParseOutcome(channel, encodingName, rows, malformed)
    }

    /** 标准 CSV 字段导出转义（含公式保护：防止 Excel 将长单号转科学计数） */
    fun csvEscape(field: String, protectFormula: Boolean = false): String {
        if (protectFormula && field.isNotEmpty()) {
            val formula = "=\"$field\""
            return "\"${formula.replace("\"", "\"\"")}\""
        }
        return if (field.any { it == ',' || it == '"' || it == '\n' || it == '\r' }) {
            "\"${field.replace("\"", "\"\"")}\""
        } else field
    }
}
