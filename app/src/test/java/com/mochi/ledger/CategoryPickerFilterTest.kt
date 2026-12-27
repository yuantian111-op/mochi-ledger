package com.mochi.ledger

import com.mochi.ledger.domain.model.CategoryModel
import com.mochi.ledger.domain.model.TxType
import com.mochi.ledger.ui.components.filterSelectableCategories
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class CategoryPickerFilterTest {
    @Test
    fun `收入与支出分类均保留启用项且不做12条截断`() {
        val incomeCats = (1..6).map { idx ->
            CategoryModel(idx.toLong(), "收入$idx", TxType.INCOME, "salary", "#3BA99C", idx, enabled = idx != 2)
        }
        val filteredIncome = filterSelectableCategories(incomeCats)
        assertEquals(5, filteredIncome.size)
        assertTrue(filteredIncome.all { it.type == TxType.INCOME && it.enabled })

        val expenseCats = (1..15).map { idx ->
            CategoryModel(100L + idx, "支出$idx", TxType.EXPENSE, "food", "#3BA99C", idx, enabled = true)
        }
        val filteredExpense = filterSelectableCategories(expenseCats)
        assertEquals(15, filteredExpense.size)
    }
}
