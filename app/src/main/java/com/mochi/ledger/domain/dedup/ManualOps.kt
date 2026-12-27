package com.mochi.ledger.domain.dedup

import com.mochi.ledger.domain.model.Channel
import com.mochi.ledger.domain.model.SourceType
import com.mochi.ledger.domain.model.TxModel
import com.mochi.ledger.domain.model.TxType

object ManualOps {

    fun markExcluded(tx: TxModel, nowMs: Long): TxModel {
        return tx.copy(type = TxType.EXCLUDED, userEdited = true, updatedAt = nowMs)
    }

    fun restoreIncluded(tx: TxModel, defaultCategoryId: Long, nowMs: Long): TxModel {
        val newType = if (tx.refundOfTxId != null || tx.isPendingRefund || tx.isSalary) TxType.INCOME else TxType.EXPENSE
        return tx.copy(
            type = newType,
            categoryId = tx.categoryId ?: defaultCategoryId,
            userEdited = true,
            updatedAt = nowMs
        )
    }

    data class MergeTwoResult(
        val keepUpdated: TxModel,
        val removedId: Long,
        val tombstoneOrderNo: String?, // 需要写入 tombstones 的 order_no（若两笔都有不同单号）
        val redirectOrderNoToKeep: Boolean
    )

    /**
     * 手动合并 keep 与 absorb（keepId 是用户指定保留的那笔）：
     * 返回保留记录更新内容、被删记录 id、需写入墓碑的 order_no
     */
    fun mergeTwo(keep: TxModel, absorb: TxModel, nowMs: Long): MergeTwoResult {
        val keepOrder = keep.orderNo
        val absorbOrder = absorb.orderNo
        val tombstoneNo: String?
        val orderNoForKeep: String?
        val redirectFlag: Boolean

        when {
            !keepOrder.isNullOrBlank() && absorbOrder.isNullOrBlank() -> {
                orderNoForKeep = keepOrder; tombstoneNo = null; redirectFlag = false
            }
            keepOrder.isNullOrBlank() && !absorbOrder.isNullOrBlank() -> {
                orderNoForKeep = absorbOrder; tombstoneNo = null; redirectFlag = false
            }
            !keepOrder.isNullOrBlank() && !absorbOrder.isNullOrBlank() && keepOrder != absorbOrder -> {
                orderNoForKeep = keepOrder
                tombstoneNo = absorbOrder
                redirectFlag = true
            }
            else -> {
                orderNoForKeep = keepOrder ?: absorbOrder
                tombstoneNo = null; redirectFlag = false
            }
        }

        val newChannel = when {
            keep.userEdited && keep.channel != Channel.MANUAL -> keep.channel
            keep.channel == Channel.MANUAL -> absorb.channel
            keep.channel == Channel.BANK && (absorb.channel == Channel.WECHAT || absorb.channel == Channel.ALIPAY) -> absorb.channel
            else -> keep.channel
        }

        val updatedMerchant = if (
            !keep.userEdited &&
            DedupEngine.isGenericMerchant(keep.merchant) &&
            !DedupEngine.isGenericMerchant(absorb.merchant)
        ) {
            absorb.merchant
        } else {
            keep.merchant
        }

        val updated = keep.copy(
            orderNo = orderNoForKeep,
            merchant = updatedMerchant,
            payMethod = if (keep.payMethod.isNullOrBlank()) absorb.payMethod else keep.payMethod,
            channel = newChannel,
            userEdited = true,
            manualLocked = true,
            updatedAt = nowMs,
            mergedSourceTypes = keep.mergedSourceTypes + absorb.mergedSourceTypes
        )
        return MergeTwoResult(updated, absorb.id, tombstoneNo, redirectFlag)
    }

    /** 删除/忽略/被合并写入墓碑的工厂方法 */
    fun tombstoneFor(orderNo: String?, reason: String, targetTxId: Long?, nowMs: Long) =
        com.mochi.ledger.domain.model.TombstoneModel(
            orderNo = orderNo,
            reason = reason,
            targetTxId = targetTxId,
            createdAt = nowMs
        )

    fun channelLabel(ch: Channel): String = when (ch) {
        Channel.WECHAT -> "微信"
        Channel.ALIPAY -> "支付宝"
        Channel.BANK -> "银行卡"
        Channel.MANUAL -> "手动"
    }

    fun sourceLabel(src: SourceType): String = when (src) {
        SourceType.WECHAT_NOTIF -> "微信通知"
        SourceType.ALIPAY_NOTIF -> "支付宝通知"
        SourceType.BANK_SMS -> "银行短信"
        SourceType.CSV_WECHAT -> "微信账单"
        SourceType.CSV_ALIPAY -> "支付宝账单"
        SourceType.SCREEN_WECHAT -> "微信账单同步"
        SourceType.SCREEN_ALIPAY -> "支付宝账单同步"
        SourceType.MANUAL -> "手动记账"
    }
}
