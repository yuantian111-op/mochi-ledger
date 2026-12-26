package com.mochi.ledger

import com.mochi.ledger.domain.dedup.DedupEngine
import com.mochi.ledger.domain.dedup.IngestInput
import com.mochi.ledger.domain.dedup.ManualOps
import com.mochi.ledger.domain.model.*
import com.mochi.ledger.parser.CsvBillParser
import com.mochi.ledger.parser.CsvRow
import com.mochi.ledger.parser.MoneyUtils
import com.mochi.ledger.parser.ParsedKind
import com.mochi.ledger.parser.ParsedTx
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import java.nio.charset.Charset
import java.time.LocalDateTime
import java.time.ZoneId

class DedupEngineTest {
    private val zone = ZoneId.of("Asia/Shanghai")
    private fun ms(dayOffset: Long = 0, hour: Int = 12, min: Int = 0, sec: Int = 0): Long {
        return LocalDateTime.of(2026, 12, 20, hour, min, sec).plusDays(dayOffset).atZone(zone).toInstant().toEpochMilli()
    }

    private fun notif(content: String, at: Long, key: String, title: String = "微信支付", pkg: String = "com.tencent.mm", src: SourceType? = null): IngestInput {
        val source = src ?: when (pkg) {
            "com.tencent.mm" -> SourceType.WECHAT_NOTIF
            "com.eg.android.AlipayGphone" -> SourceType.ALIPAY_NOTIF
            else -> SourceType.BANK_SMS
        }
        return IngestInput(sourceType = source, packageName = pkg, notifKey = key, rawTitle = title, rawContent = content, capturedAt = at, postTime = at)
    }

    @Test
    fun `D-01 同一通知5秒内重推3次只记1笔`() {
        val sim = TestHarness.SimulatedLedger()
        val base = ms(0, 12, 0, 0)
        sim.ingest(notif("支付成功 ¥19.90 商户：瑞幸咖啡", base, "k1"))
        sim.ingest(notif("支付成功 ¥19.90 商户：瑞幸咖啡", base + 1000, "k1"))
        sim.ingest(notif("支付成功 ¥19.90 商户：瑞幸咖啡", base + 2000, "k1"))
        assertEquals(1, sim.txs.size)
        assertEquals(3, sim.rawEvents.size)
        assertEquals(2, sim.rawEvents.count { it.decision == "IGNORE" })
        assertEquals(2, sim.rawEvents.count { it.decision == "IGNORE" && it.linkedTxId != null })
    }

    @Test
    fun `D-02 微信与银行短信45秒双向顺序都合并为1笔`() {
        for (bankFirst in listOf(false, true)) {
            val sim = TestHarness.SimulatedLedger()
            val t = ms(0, 12)
            val wx = notif("支付成功 ¥35.00 商户全称：美团外卖 支付方式：招行信用卡(8888)", t, "wx1")
            val bk = notif("【招商银行】您尾号8888账户消费支出人民币35.00元", t + 45_000, "sms1", title = "", pkg = "95555")
            if (bankFirst) { sim.ingest(bk); sim.ingest(wx) } else { sim.ingest(wx); sim.ingest(bk) }
            assertEquals(1, sim.txs.size, "bankFirst=$bankFirst 应合并为1笔")
            val tx = sim.txs[0]
            assertEquals("美团外卖", tx.merchant)
            assertEquals(Channel.WECHAT, tx.channel)
            assertNotNull(tx.payMethod)
            assertTrue(sim.rawEvents.all { it.linkedTxId == tx.id })
        }
    }

    @Test
    fun `D-03 CSV连续导入两次幂等不增记录且回填单号`() {
        val sim = TestHarness.SimulatedLedger()
        val t1 = ms(0, 12, 0, 10)
        sim.ingest(notif("支付成功 ¥35.00 商户：瑞幸咖啡", t1, "k1"))

        val rows = listOf(
            CsvRow(Channel.WECHAT, "WX_ORDER_001", t1, ParsedKind.EXPENSE, false, 3500L, "瑞幸咖啡(高新店)"),
            CsvRow(Channel.WECHAT, "WX_ORDER_002", t1 + 3600_000L, ParsedKind.EXPENSE, false, 1880L, "便利蜂")
        )
        val r1 = sim.importCsvRows(rows)
        assertEquals(1, r1["new"])
        assertEquals(1, r1["merge"])
        assertEquals(2, sim.txs.size)
        assertTrue(sim.txs.all { it.orderNo != null })

        val r2 = sim.importCsvRows(rows)
        assertEquals(0, r2["new"])
        assertEquals(0, r2["merge"])
        assertEquals(2, r2["dup"])
        assertEquals(2, sim.txs.size)
    }

    @Test
    fun `D-04 消费100第3天退款30净支出70且不虚增收入`() {
        val sim = TestHarness.SimulatedLedger()
        val t1 = ms(0, 10)
        val t2 = ms(3, 15)
        sim.ingest(notif("支付成功 ¥100.00 商户：盒马鲜生", t1, "k1"))
        sim.ingest(notif("退款成功 退款金额 ¥30.00 原路退回", t2, "k2"))
        assertEquals(2, sim.txs.size)
        val summary = com.mochi.ledger.domain.stats.StatsEngine.summary(sim.txs, false)
        assertEquals(10000L, summary.expenseGrossCents)
        assertEquals(3000L, summary.refundOffsetCents)
        assertEquals(7000L, summary.netExpenseCents)
        assertEquals(0L, summary.incomeOtherCents)
        val refundTx = sim.txs.first { it.isRefundOffset }
        assertEquals(sim.txs.first { it.type == TxType.EXPENSE }.id, refundTx.refundOfTxId)
        assertEquals(sim.txs.first { it.type == TxType.EXPENSE }.categoryId, refundTx.categoryId)
    }

    @Test
    fun `D-05 信用卡还款零钱通提现均标EXCLUDED`() {
        val sim = TestHarness.SimulatedLedger()
        sim.ingest(notif("信用卡还款成功 ¥2,500.00", ms(0, 9), "k1"))
        sim.ingest(notif("零钱通转入成功 ¥1,000.00", ms(0, 10), "k2"))
        sim.ingest(notif("零钱提现到银行卡 500.00元", ms(0, 11), "k3"))
        assertEquals(3, sim.txs.size)
        assertTrue(sim.txs.all { it.type == TxType.EXCLUDED })
        val s = com.mochi.ledger.domain.stats.StatsEngine.summary(sim.txs, false)
        assertEquals(0L, s.netExpenseCents)
        assertEquals(0L, s.incomeOtherCents)
    }

    @Test
    fun `D-06 跨5秒整除桶边界间隔200毫秒仍判重复`() {
        val sim = TestHarness.SimulatedLedger()
        sim.ingest(notif("支付成功 ¥19.90 瑞幸咖啡", 104_900L, "kA"))
        sim.ingest(notif("支付成功 ¥19.90 瑞幸咖啡", 105_100L, "kB")) // 跨过 105000 桶边界但只隔 200ms
        assertEquals(1, sim.txs.size)
    }

    @Test
    fun `D-07 银行短信先入库后微信CSV跨渠道合并升级channel`() {
        val sim = TestHarness.SimulatedLedger()
        val tBank = ms(0, 12, 10)
        sim.ingest(notif("您尾号8888卡消费88.00元", tBank, "sms1", title = "", pkg = "95555"))
        assertEquals(1, sim.txs.size)
        assertEquals(Channel.BANK, sim.txs[0].channel)

        val csvRow = CsvRow(Channel.WECHAT, "CSV_ORDER_88", tBank - 240_000L, ParsedKind.EXPENSE, false, 8800L, "奈雪的茶", "零钱")
        sim.importCsvRows(listOf(csvRow))
        assertEquals(1, sim.txs.size)
        val tx = sim.txs[0]
        assertEquals(Channel.WECHAT, tx.channel)
        assertEquals("CSV_ORDER_88", tx.orderNo)
        assertEquals("奈雪的茶", tx.merchant)
        assertTrue(tx.payMethod!!.contains("8888"))
    }

    @Test
    fun `D-08 同店15秒内连买两笔同金额保留2笔且CSV严格1比1核销`() {
        val sim = TestHarness.SimulatedLedger()
        val t1 = ms(0, 18, 0, 0)
        sim.ingest(notif("支付成功 ¥10.00 商户：蜜雪冰城", t1, "kA"))
        sim.ingest(notif("支付成功 ¥10.00 商户：蜜雪冰城", t1 + 15_000L, "kB"))
        assertEquals(2, sim.txs.size, "间隔15秒同金额两笔真实消费不能被误杀或误并")

        val rows = listOf(
            CsvRow(Channel.WECHAT, "ORDER_A", t1, ParsedKind.EXPENSE, false, 1000L, "蜜雪冰城"),
            CsvRow(Channel.WECHAT, "ORDER_B", t1 + 15_000L, ParsedKind.EXPENSE, false, 1000L, "蜜雪冰城")
        )
        sim.importCsvRows(rows)
        assertEquals(2, sim.txs.size, "两行CSV必须1对1核销，总数仍为2")
        assertEquals(setOf("ORDER_A", "ORDER_B"), sim.txs.map { it.orderNo }.toSet())
    }

    @Test
    fun `D-09 手动删除与合并后导入CSV不复活`() {
        val sim = TestHarness.SimulatedLedger()
        // 1) 删除墓碑
        sim.tombstones.add(ManualOps.tombstoneFor("DEL_1", "DELETED", null, ms(0)))
        val r1 = sim.importCsvRows(listOf(CsvRow(Channel.WECHAT, "DEL_1", ms(0), ParsedKind.EXPENSE, false, 1000L, "某店")))
        assertEquals(1, r1["tombstone"])
        assertEquals(0, sim.txs.size)

        // 2) 合并防回潮墓碑
        sim.tombstones.add(ManualOps.tombstoneFor("ABS_2", "MERGED_AWAY", 99L, ms(0)))
        val r2 = sim.importCsvRows(listOf(CsvRow(Channel.WECHAT, "ABS_2", ms(0), ParsedKind.EXPENSE, false, 2000L, "某店")))
        assertEquals(1, r2["tombstone"])
        assertEquals(0, sim.txs.size)
    }

    @Test
    fun `D-10 支付宝行内退款用REFUND后缀单号幂等`() {
        val tCreate = ms(0, 10)
        val tMod = ms(0, 15)
        val row = CsvRow(
            Channel.ALIPAY, "ALIPAY1", tCreate, ParsedKind.EXPENSE, false, 10000L, "天猫超市",
            refundCentsInRow = 3000L, refundTimeMs = tMod
        )
        val sim = TestHarness.SimulatedLedger()
        sim.importCsvRows(listOf(row))
        sim.importCsvRows(listOf(row))
        assertEquals(2, sim.txs.size, "1条原消费+1条退款冲抵，重复导入不得翻倍")
        val s = com.mochi.ledger.domain.stats.StatsEngine.summary(sim.txs, false)
        assertEquals(7000L, s.netExpenseCents)
        assertEquals(1, sim.txs.count { it.orderNo == "ALIPAY1:REFUND" })
    }

    @Test
    fun `D-11 CSV引号逗号与反引号单号及人民币符号解析`() {
        val header = "交易时间,交易类型,交易对方,商品,收/支,金额(元),支付方式,当前状态,交易单号,商户单号,备注\n"
        val line = "2026-12-20 12:00:00,商户消费,\"肯德基, 北京路店\",香辣鸡腿堡,支出,¥35.00,零钱,支付成功,`42000012345678901234567890,`M123,测试备注\n------结束\n"
        val text = "微信支付账单明细\n" + header + line
        val bytes = text.toByteArray(Charset.forName("GB18030"))
        val outcome = CsvBillParser.parse(bytes)
        assertEquals(Channel.WECHAT, outcome.channel)
        assertEquals(1, outcome.rows.size)
        val row = outcome.rows[0]
        assertEquals("肯德基, 北京路店", row.merchant)
        assertEquals(3500L, row.amountCents)
        assertEquals("42000012345678901234567890", row.orderNo)
        assertEquals("测试备注", row.note)
    }

    @Test
    fun `D-12 话费充值算真实消费而零钱充值算EXCLUDED`() {
        val sim = TestHarness.SimulatedLedger()
        sim.ingest(notif("手机话费充值成功 ¥50.00", ms(0, 12), "k1"))
        sim.ingest(notif("零钱充值成功 1000.00元 零钱充值", ms(0, 12, 5), "k2"))
        assertEquals(2, sim.txs.size)
        val expense = sim.txs.first { it.type == TxType.EXPENSE }
        assertEquals(5000L, expense.amountCents)
        assertEquals("居住缴费", sim.categories.first { it.id == expense.categoryId }.name)
        assertEquals(1, sim.txs.count { it.type == TxType.EXCLUDED && it.amountCents == 100000L })
    }

    @Test
    fun `D-13 manual_locked记录不被模糊自动合并`() {
        val sim = TestHarness.SimulatedLedger()
        val t = ms(0, 12)
        sim.ingest(notif("支付成功 ¥35.00 商户：瑞幸咖啡", t, "k1"))
        val id = sim.txs[0].id
        sim.txs[0] = sim.txs[0].copy(manualLocked = true)
        // 银行短信同额15秒后到来，本应合并，但因 manualLocked 不合并
        sim.ingest(notif("银行消费支出35.00元", t + 15_000, "k2", title = "", pkg = "95555"))
        assertEquals(2, sim.txs.size)
        assertEquals(id, sim.txs[0].id)
    }

    @Test
    fun `D-14 无金额模板摘要进入UNPARSED待办且补记后消除`() {
        val sim = TestHarness.SimulatedLedger()
        val r = sim.ingest(notif("支付凭证详情请点击查看", ms(0), "k1"))
        assertEquals(TestHarness.Action.UNPARSED, r.action)
        assertEquals(0, sim.txs.size)
        val raw = sim.rawEvents[0]
        assertEquals("UNPARSED", raw.decision)

        // 手动补记（模拟仓储：创建 manual 交易并把 raw_event 标为 NEW 关联）
        val manualTxId = 500L
        sim.txs.add(TxModel(id = manualTxId, amountCents = 1990L, type = TxType.EXPENSE, categoryId = 1L, merchant = "手动补记", channel = Channel.MANUAL, occurredAt = raw.capturedAt))
        val rIdx = sim.rawEvents.indexOfFirst { it.id == raw.id }
        sim.rawEvents[rIdx] = raw.copy(decision = "NEW", linkedTxId = manualTxId)
        assertTrue(sim.rawEvents.none { it.decision == "UNPARSED" })
    }
}
