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

object StatsEngine {

    fun summary(list: List<TxModel>, paydayEnabled: Boolean): LedgerSummary {
        var gross = 0L
        var refund = 0L
        var other = 0L
        var salary = 0L
        for (t in list) {
            when (t.type) {
                TxType.EXPENSE -> gross += t.amountCents
                TxType.INCOME -> {
                    if (t.refundOfTxId != null) refund += t.amountCents
                    else if (!t.isPendingRefund) {
                        if (t.isSalary) salary += t.amountCents else other += t.amountCents
                    }
                }
                TxType.EXCLUDED -> Unit
            }
        }
        val net = gross - refund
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

    /** 分类净支出 = 该分类 EXPENSE − 该分类退款冲抵行 */
    fun categoryNetExpense(list: List<TxModel>, categoryId: Long): Long {
        var sum = 0L
        for (t in list) {
            if (t.categoryId != categoryId) continue
            when {
                t.type == TxType.EXPENSE -> sum += t.amountCents
                t.type == TxType.INCOME && t.refundOfTxId != null -> sum -= t.amountCents
            }
        }
        return sum
    }

    fun categoryShares(list: List<TxModel>, categories: List<CategoryModel>): List<CategoryShare> {
        val expenseCats = categories.filter { it.type == TxType.EXPENSE && it.enabled }
        val nets = expenseCats.map { cat -> cat to categoryNetExpense(list, cat.id) }
            .filter { it.second != 0L }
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
