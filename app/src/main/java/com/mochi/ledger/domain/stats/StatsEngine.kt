package com.mochi.ledger.domain.stats

import com.mochi.ledger.domain.model.CategoryModel
import com.mochi.ledger.domain.model.TxModel
import com.mochi.ledger.domain.model.TxType

data class LedgerSummary(
    val expenseGrossCents: Long,
    val refundOffsetCents: Long,
    val netExpenseCents: Long,
    val incomeOtherCents: Long,
    val incomeSalaryCents: Long,
    /** 普通收入展示口径：paydayEnabled=false 时合并薪资（incomeOther + salary），true 时单列普通收入 */
    val displayIncomeCents: Long,
    val totalIncomeForBalanceCents: Long
)

data class CategoryShare(
    val category: CategoryModel,
    val netCents: Long,
    val shareRatio: Float
)

/**
 * 统计口径约定：
 * 1. `TxType.EXCLUDED` 严格排除出所有支出、收入、分类占比与结余统计；
 * 2. 已关联原支出的退款（`tx.isRefundOffset`：`type == INCOME && refundOfTxId != null`）绝不计入收入，
 *    仅从总支出与原支出对应分类中扣减，且扣减结果下限钳位为 0L；
 * 3. `isPendingRefund == true`（尚未关联原单的待确认退款）暂不计入收入也不抵扣支出；
 * 4. 常规 `PENDING`（低置信度待确认分类的收支）与 `CONFIRMED` 一并纳入收支汇总，确保实时漏记可见。
 */
object StatsEngine {

    fun summary(list: List<TxModel>, paydayEnabled: Boolean): LedgerSummary {
        var gross = 0L
        var refund = 0L
        var other = 0L
        var salary = 0L
        for (t in list) {
            val amt = t.amountCents.coerceAtLeast(0L)
            when (t.type) {
                TxType.EXPENSE -> gross += amt
                TxType.INCOME -> {
                    if (t.isRefundOffset) {
                        refund += amt
                    } else if (!t.isPendingRefund) {
                        if (t.isSalary) salary += amt else other += amt
                    }
                }
                TxType.EXCLUDED -> Unit
            }
        }
        val net = (gross - refund).coerceAtLeast(0L)
        return LedgerSummary(
            expenseGrossCents = gross,
            refundOffsetCents = refund,
            netExpenseCents = net,
            incomeOtherCents = other,
            incomeSalaryCents = salary,
            displayIncomeCents = if (paydayEnabled) other else other + salary,
            totalIncomeForBalanceCents = other + salary
        )
    }

    /**
     * 分类净支出 = 该分类 EXPENSE − 归属于该分类（优先取原支出分类，找不到则取退款自身分类）的退款冲抵金额，下限钳位 0L。
     */
    fun categoryNetExpense(list: List<TxModel>, categoryId: Long): Long {
        val parentCatByTxId = HashMap<Long, Long?>(list.size)
        for (t in list) {
            if (t.type == TxType.EXPENSE) {
                parentCatByTxId[t.id] = t.categoryId
            }
        }
        var sum = 0L
        for (t in list) {
            val amt = t.amountCents.coerceAtLeast(0L)
            when {
                t.type == TxType.EXPENSE && t.categoryId == categoryId -> sum += amt
                t.isRefundOffset -> {
                    val effectiveCatId = parentCatByTxId[t.refundOfTxId] ?: t.categoryId
                    if (effectiveCatId == categoryId) sum -= amt
                }
            }
        }
        return sum.coerceAtLeast(0L)
    }

    fun categoryShares(list: List<TxModel>, categories: List<CategoryModel>): List<CategoryShare> {
        val expenseCats = categories.filter { it.type == TxType.EXPENSE && it.enabled }
        val nets = expenseCats.map { cat -> cat to categoryNetExpense(list, cat.id) }
            .filter { it.second > 0L }
            .sortedByDescending { it.second }
        val netSum = nets.sumOf { it.second }
        val denom = if (netSum > 0L) netSum.toFloat() else 1f
        return nets.map { (cat, net) ->
            CategoryShare(cat, net, if (netSum > 0L) (net.toFloat() / denom) else 0f)
        }
    }

    fun filterWindow(list: List<TxModel>, startMs: Long, endMsExclusive: Long): List<TxModel> {
        return list.filter { it.occurredAt >= startMs && it.occurredAt < endMsExclusive }
    }
}
