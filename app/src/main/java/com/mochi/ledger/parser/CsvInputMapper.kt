package com.mochi.ledger.parser

import com.mochi.ledger.domain.dedup.IngestInput
import com.mochi.ledger.domain.model.Channel
import com.mochi.ledger.domain.model.SourceType

object CsvInputMapper {

    /**
     * 将一行解析后的 CSV 记录转换为 1~2 条防重管线输入（含支付宝行内退款 :REFUND 合成记录）。
     * 每条 CSV 行都跳过 L1 滑窗（由管线对 CSV 自动跳过），严格靠单号幂等与 1:1 核销防重。
     */
    fun toInputs(row: CsvRow, capturedAtMs: Long): List<IngestInput> {
        val list = mutableListOf<IngestInput>()
        val srcType = if (row.channel == Channel.WECHAT) SourceType.CSV_WECHAT else SourceType.CSV_ALIPAY

        val kind = row.kind
        val pre = when {
            row.isInternal || kind == null -> ParsedTx(ParsedKind.EXPENSE, row.amountCents, row.merchant, row.payMethod, row.orderNo, row.occurredAt)
            else -> ParsedTx(kind, row.amountCents, row.merchant, row.payMethod, row.orderNo, row.occurredAt)
        }

        list.add(
            IngestInput(
                sourceType = srcType,
                packageName = if (row.channel == Channel.WECHAT) "CSV_WECHAT" else "CSV_ALIPAY",
                rawTitle = row.merchant,
                rawContent = "${row.merchant} ${row.note} ${row.amountCents}",
                capturedAt = capturedAtMs,
                preParsed = pre,
                csvIsInternal = row.isInternal || row.isClosed,
                csvOrderNo = row.orderNo
            )
        )

        if (row.channel == Channel.ALIPAY && row.refundCentsInRow > 0L && !row.isClosed && !row.isInternal) {
            val refundOrder = if (!row.orderNo.isNullOrBlank()) "${row.orderNo}:REFUND" else "ALI_REFUND_${row.occurredAt}_${row.refundCentsInRow}"
            val refundPre = ParsedTx(
                kind = ParsedKind.REFUND,
                amountCents = row.refundCentsInRow,
                merchant = row.merchant,
                payMethod = row.payMethod,
                orderNo = refundOrder,
                occurredAt = row.refundTimeMs ?: row.occurredAt
            )
            list.add(
                IngestInput(
                    sourceType = srcType,
                    packageName = "CSV_ALIPAY",
                    rawTitle = "${row.merchant} 退款",
                    rawContent = "退款 ${row.refundCentsInRow}",
                    capturedAt = capturedAtMs,
                    preParsed = refundPre,
                    csvIsInternal = false,
                    csvOrderNo = refundOrder,
                    explicitRefundParentOrderNo = row.orderNo
                )
            )
        }
        return list
    }
}
