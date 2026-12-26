package com.mochi.ledger

import com.mochi.ledger.data.backup.BackupCrypto
import com.mochi.ledger.data.backup.BackupSnapshotCodec
import com.mochi.ledger.data.backup.LedgerSnapshot
import com.mochi.ledger.domain.model.*
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import javax.crypto.AEADBadTagException

class BackupCryptoTest {

    private fun sampleSnapshot(): LedgerSnapshot {
        val cat = CategoryModel(1L, "餐饮", TxType.EXPENSE, "food", "#3BA99C", 1)
        val tx1 = TxModel(1L, 10000, TxType.EXPENSE, categoryId = 1L, merchant = "盒马鲜生", channel = Channel.WECHAT, occurredAt = 1_700_000_000_000, orderNo = "ORDER001", note = "含\"引号\",逗号\n换行")
        val tx2 = TxModel(2L, 3000, TxType.INCOME, categoryId = 1L, merchant = "盒马鲜生", channel = Channel.WECHAT, occurredAt = 1_700_000_100_000, refundOfTxId = 1L, note = "退款冲抵")
        val raw = RawEventModel(1L, SourceType.WECHAT_NOTIF, "key-1", "abcdhash", "com.tencent.mm", "微信支付", "支付成功 100.00元", 1_700_000_000_000, 1_700_000_000_100, "NEW", 1L)
        val rule = CategoryRuleModel(1L, "CONTAINS", "盒马", 1L, 100, "USER")
        val b = BudgetModel(1L, "TOTAL", null, 500000, true, true, "2026-12", null)
        val tomb = TombstoneModel(1L, "DEL_NO", null, "DELETED", null, 1_700_000_200_000)
        return LedgerSnapshot(
            listOf(cat), listOf(rule), listOf(b), listOf(tx1, tx2), listOf(raw), listOf(tomb),
            mapOf("payday_enabled" to true, "payday_day" to 15L, "salary_min_amount_cents" to 300000L)
        )
    }

    @Test
    fun `B-01 加密往返6张表与settings完全一致且每次密文随机`() {
        val snap = sampleSnapshot()
        val json = BackupSnapshotCodec.encode(snap)
        val pw = "Mocha#2026".toCharArray()
        val enc1 = BackupCrypto.encrypt(json, pw)
        val enc2 = BackupCrypto.encrypt(json, pw)
        assertFalse(enc1.contentEquals(enc2), "每次 salt/iv 随机，相同内容两次密文必须不同")

        val decText = BackupCrypto.decrypt(enc1, pw)
        val decoded = BackupSnapshotCodec.decode(decText)
        assertEquals(snap.categories, decoded.categories)
        assertEquals(snap.rules, decoded.rules)
        assertEquals(snap.budgets, decoded.budgets)
        assertEquals(snap.transactions, decoded.transactions)
        assertEquals(snap.rawEvents, decoded.rawEvents)
        assertEquals(snap.tombstones, decoded.tombstones)
        assertEquals(snap.settings, decoded.settings)
    }

    @Test
    fun `B-02 错误口令或篡改密文抛出认证异常`() {
        val enc = BackupCrypto.encrypt(BackupSnapshotCodec.encode(sampleSnapshot()), "correct-pass".toCharArray())
        assertThrows<AEADBadTagException> {
            BackupCrypto.decrypt(enc, "wrong-pass".toCharArray())
        }
        val tampered = enc.copyOf()
        tampered[tampered.size - 1] = (tampered.last().toInt() xor 0x01).toByte()
        assertThrows<AEADBadTagException> {
            BackupCrypto.decrypt(tampered, "correct-pass".toCharArray())
        }
    }

    @Test
    fun `B-03 错误文件头与缺表JSON在写库前被拒绝`() {
        assertThrows<IllegalArgumentException> { BackupCrypto.decrypt(ByteArray(10), "pw".toCharArray()) }
        val badHeader = BackupCrypto.encrypt("{}", "pw".toCharArray()).apply { this[0] = 'X'.code.toByte() }
        assertThrows<IllegalArgumentException> { BackupCrypto.decrypt(badHeader, "pw".toCharArray()) }

        assertThrows<IllegalArgumentException> { BackupSnapshotCodec.decode("{\"format_version\":1}") }
        assertThrows<IllegalArgumentException> { BackupSnapshotCodec.decode("{\"format_version\":99}") }
    }
}
