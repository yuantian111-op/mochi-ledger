package com.mochi.ledger.domain.budget

import com.mochi.ledger.domain.model.BudgetModel
import com.mochi.ledger.domain.model.TxModel
import com.mochi.ledger.domain.stats.StatsEngine

data class BudgetProgress(
    val enabled: Boolean,
    val budgetCents: Long,
    val spentCents: Long,
    val ratio: Double,
    val barRatio: Float,
    val level: String // NORMAL / WARN / OVER
)

data class BudgetAlertUpdate(
    val updatedBudget: BudgetModel,
    val alertToSend: String? // null / "80" / "100"
)

object BudgetEngine {
    fun progress(budgetCents: Long?, netExpenseCents: Long): BudgetProgress {
        val safeSpent = netExpenseCents.coerceAtLeast(0L)
        if (budgetCents == null || budgetCents <= 0L) {
            return BudgetProgress(false, budgetCents ?: 0L, safeSpent, 0.0, 0f, "NORMAL")
        }
        val ratio = safeSpent.toDouble() / budgetCents.toDouble()
        val level = when {
            ratio >= 1.0 -> "OVER"
            ratio >= 0.8 -> "WARN"
            else -> "NORMAL"
        }
        return BudgetProgress(true, budgetCents, safeSpent, ratio, ratio.coerceIn(0.0, 1.0).toFloat(), level)
    }

    fun progressForTransactions(b: BudgetModel, txs: List<TxModel>, paydayEnabled: Boolean = false): BudgetProgress {
        val spent = if (b.scope == "TOTAL") {
            StatsEngine.summary(txs, paydayEnabled).netExpenseCents
        } else {
            b.categoryId?.let { StatsEngine.categoryNetExpense(txs, it) } ?: 0L
        }
        return progress(b.amountCents, spent)
    }

    /** 纯函数阈值提醒状态机：告警去重 key 与 currentCycleKey 绑定，新周期自动允许重新触发 */
    fun evaluateAlerts(b: BudgetModel, netExpenseCents: Long, currentCycleKey: String): BudgetAlertUpdate {
        val p = progress(b.amountCents, netExpenseCents)
        if (!p.enabled) return BudgetAlertUpdate(b, null)

        var k80 = b.lastAlert80Key
        var k100 = b.lastAlert100Key
        var send: String? = null

        when {
            p.ratio >= 1.0 -> {
                if (b.alert100Enabled && k100 != currentCycleKey) {
                    send = "100"
                    k100 = currentCycleKey
                    k80 = currentCycleKey
                }
            }
            p.ratio >= 0.8 -> {
                if (k100 == currentCycleKey) k100 = null // 同周期内从超支回落，允许以后再次超支提醒
                if (b.alert80Enabled && k80 != currentCycleKey) {
                    send = "80"
                    k80 = currentCycleKey
                }
            }
            else -> {
                k80 = null
                k100 = null
            }
        }
        return BudgetAlertUpdate(b.copy(lastAlert80Key = k80, lastAlert100Key = k100), send)
    }

    fun evaluateAlertsForTransactions(
        b: BudgetModel,
        txs: List<TxModel>,
        currentCycleKey: String,
        paydayEnabled: Boolean = false
    ): BudgetAlertUpdate {
        val spent = if (b.scope == "TOTAL") {
            StatsEngine.summary(txs, paydayEnabled).netExpenseCents
        } else {
            b.categoryId?.let { StatsEngine.categoryNetExpense(txs, it) } ?: 0L
        }
        return evaluateAlerts(b, spent, currentCycleKey)
    }
}
