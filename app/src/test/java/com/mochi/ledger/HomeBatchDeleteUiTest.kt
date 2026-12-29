package com.mochi.ledger

import com.mochi.ledger.domain.model.Channel
import com.mochi.ledger.domain.model.TxModel
import com.mochi.ledger.domain.model.TxStatus
import com.mochi.ledger.domain.model.TxType
import com.mochi.ledger.ui.screens.collectPendingTxIds
import com.mochi.ledger.ui.screens.toggleTxSelection
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class HomeBatchDeleteUiTest {

    private fun tx(
        id: Long,
        status: TxStatus = TxStatus.CONFIRMED,
        type: TxType = TxType.EXPENSE
    ) = TxModel(
        id = id,
        amountCents = 1200L,
        type = type,
        merchant = "商户$id",
        channel = Channel.WECHAT,
        occurredAt = 1_700_000_000_000L + id,
        status = status
    )

    @Test
    fun `toggleTxSelection adds when absent and removes when present idempotently`() {
        val initial = setOf(1L, 2L)

        val added = toggleTxSelection(initial, 3L)
        assertEquals(setOf(1L, 2L, 3L), added)

        val removed = toggleTxSelection(added, 3L)
        assertEquals(setOf(1L, 2L), removed)

        val removedExisting = toggleTxSelection(removed, 1L)
        assertEquals(setOf(2L), removedExisting)

        val reAdded = toggleTxSelection(removedExisting, 1L)
        assertEquals(setOf(1L, 2L), reAdded)
    }

    @Test
    fun `collectPendingTxIds collects only PENDING transaction ids and returns empty for empty list`() {
        assertTrue(collectPendingTxIds(emptyList()).isEmpty())

        val txs = listOf(
            tx(id = 10L, status = TxStatus.PENDING),
            tx(id = 11L, status = TxStatus.CONFIRMED),
            tx(id = 12L, status = TxStatus.PENDING, type = TxType.INCOME),
            tx(id = 13L, status = TxStatus.CONFIRMED, type = TxType.EXCLUDED),
            tx(id = 14L, status = TxStatus.PENDING)
        )

        assertEquals(setOf(10L, 12L, 14L), collectPendingTxIds(txs))

        val confirmedOnly = listOf(
            tx(id = 20L, status = TxStatus.CONFIRMED),
            tx(id = 21L, status = TxStatus.CONFIRMED)
        )
        assertTrue(collectPendingTxIds(confirmedOnly).isEmpty())
    }
}
