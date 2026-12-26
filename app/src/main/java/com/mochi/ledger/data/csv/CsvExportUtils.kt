package com.mochi.ledger.data.csv

import com.mochi.ledger.domain.model.*
import com.mochi.ledger.parser.CsvBillParser
import com.mochi.ledger.parser.MoneyUtils
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter

object CsvExportUtils {
    private val ZONE = ZoneId.of("Asia/Shanghai")
    private val FMT = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss")

    fun buildStandardCsv(transactions: List<TxModel>, categories: List<CategoryModel>): String {
        val catMap = categories.associateBy { it.id }
        val orderById = transactions.associateBy { it.id }
        val sb = StringBuilder()
        sb.append('﻿') // UTF-8 BOM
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
                CsvBillParser.csvEscape(timeStr),
                CsvBillParser.csvEscape(typeLabel),
                CsvBillParser.csvEscape(catName),
                CsvBillParser.csvEscape(t.merchant),
                MoneyUtils.centsToPlainYuan(t.amountCents),
                CsvBillParser.csvEscape(included),
                CsvBillParser.csvEscape(t.payMethod.orEmpty()),
                CsvBillParser.csvEscape(t.channel.name),
                CsvBillParser.csvEscape(orderStr, protectFormula = orderStr.isNotEmpty()),
                CsvBillParser.csvEscape(refundParentOrder, protectFormula = refundParentOrder.isNotEmpty()),
                CsvBillParser.csvEscape(t.note)
            )
            sb.append(cols.joinToString(",")).append("\r\n")
        }
        return sb.toString()
    }
}
