package com.mochi.ledger.data.csv

import com.mochi.ledger.domain.model.*
import com.mochi.ledger.parser.MoneyUtils
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter

object CsvExportUtils {
    private val ZONE = ZoneId.of("Asia/Shanghai")
    private val FMT = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss")
    private val FORMULA_TRIGGERS = charArrayOf('=', '+', '-', '@', '\t', '\r')

    /**
     * 完整 RFC 4180 字段转义 + CSV 公式注入防护：
     * - 当 `protectOrderNo == true` 且非空时，采用 Excel 文本公式包装（防止长单号被转成科学计数法）；
     * - 普通文本单元格若以 `=`, `+`, `-`, `@`, `\t`, `\r` 开头，前置单引号 `'` 防公式执行；
     * - 包含 `,`、`"`、`\n`、`\r` 时用双引号包裹并双写内部双引号。
     */
    fun escapeCsvField(field: String, protectOrderNo: Boolean = false): String {
        if (protectOrderNo && field.isNotEmpty()) {
            val innerSafe = if (field[0] in FORMULA_TRIGGERS) "'$field" else field
            val formula = "=\"$innerSafe\""
            return "\"${formula.replace("\"", "\"\"")}\""
        }
        val safe = if (field.isNotEmpty() && field[0] in FORMULA_TRIGGERS) "'$field" else field
        return if (safe.any { it == ',' || it == '"' || it == '\n' || it == '\r' }) {
            "\"${safe.replace("\"", "\"\"")}\""
        } else {
            safe
        }
    }

    fun buildStandardCsv(transactions: List<TxModel>, categories: List<CategoryModel>): String {
        val catMap = categories.associateBy { it.id }
        val orderById = transactions.associateBy { it.id }
        val sb = StringBuilder()
        sb.append('\uFEFF') // UTF-8 BOM
        sb.append("交易时间,类型,分类,交易对方,金额(元),是否计入收支,支付方式,渠道,官方交易单号,退款关联单号,备注\r\n")

        for (t in transactions.sortedBy { it.occurredAt }) {
            val timeStr = Instant.ofEpochMilli(t.occurredAt).atZone(ZONE).format(FMT)
            val typeLabel = when (t.type) {
                TxType.EXPENSE -> "支出"
                TxType.INCOME -> "收入"
                TxType.EXCLUDED -> "不计收支"
            }
            val catName = t.categoryId?.let { catMap[it]?.name } ?: ""
            val included = if (t.type == TxType.EXCLUDED) "否" else "是"
            val orderStr = t.orderNo.orEmpty()
            val refundParentOrder = t.refundOfTxId?.let { orderById[it]?.orderNo }.orEmpty()

            val cols = listOf(
                escapeCsvField(timeStr),
                escapeCsvField(typeLabel),
                escapeCsvField(catName),
                escapeCsvField(t.merchant),
                MoneyUtils.centsToPlainYuan(t.amountCents), // 纯数字金额列，直接求和
                escapeCsvField(included),
                escapeCsvField(t.payMethod.orEmpty()),
                escapeCsvField(t.channel.name),
                escapeCsvField(orderStr, protectOrderNo = orderStr.isNotEmpty()),
                escapeCsvField(refundParentOrder, protectOrderNo = refundParentOrder.isNotEmpty()),
                escapeCsvField(t.note)
            )
            sb.append(cols.joinToString(",")).append("\r\n")
        }
        return sb.toString()
    }
}
