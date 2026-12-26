package com.mochi.ledger.domain.budget

import com.mochi.ledger.domain.model.BudgetModel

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
        if (budgetCents == null || budgetCents <= 0L) {
            return BudgetProgress(false, budgetCents ?: 0L, netExpenseCents, 0.0, 0f, "NORMAL")
        }
        val ratio = netExpenseCents.toDouble() / budgetCents.toDouble()
        val level = when {
            ratio >= 1.0 -> "OVER"
            ratio >= 0.8 -> "WARN"
            else -> "NORMAL"
        }
        return BudgetProgress(true, budgetCents, netExpenseCents, ratio, ratio.coerceIn(0.0, 1.0).toFloat(), level)
    }

    /** 纯函数阈值提醒状态机（7.3 节） */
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
                if (k100 == currentCycleKey) k100 = null // 已从超支回落，允许以后再次超支提醒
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
}
