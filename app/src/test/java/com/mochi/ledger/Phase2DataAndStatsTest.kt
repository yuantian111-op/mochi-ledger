package com.mochi.ledger

import androidx.sqlite.db.SupportSQLiteDatabase
import io.mockk.mockk
import io.mockk.verify
import com.mochi.ledger.data.backup.BackupCrypto
import com.mochi.ledger.data.backup.BackupSnapshotCodec
import com.mochi.ledger.data.backup.LedgerSnapshot
import com.mochi.ledger.data.csv.CsvExportUtils
import com.mochi.ledger.data.db.AppDatabase
import com.mochi.ledger.domain.budget.BudgetEngine
import com.mochi.ledger.domain.classify.ClassifyEngine
import com.mochi.ledger.domain.cycle.CycleCalculator
import com.mochi.ledger.domain.model.*
import com.mochi.ledger.domain.stats.StatsEngine
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import java.time.LocalDate
import java.time.ZoneId
import javax.crypto.AEADBadTagException

class Phase2DataAndStatsTest {
    private val zone = ZoneId.of("Asia/Shanghai")

    private fun ms(y: Int, m: Int, d: Int, h: Int = 0, min: Int = 0): Long =
        LocalDate.of(y, m, d).atTime(h, min).atZone(zone).toInstant().toEpochMilli()

    @Test
    fun `分类引擎严格隔离收支类型并安全跳过禁用规则与坏正则`() {
        val cats = listOf(
            CategoryModel(1L, "餐饮", TxType.EXPENSE, "food", "#3BA99C", 1, enabled = true),
            CategoryModel(2L, "其他支出", TxType.EXPENSE, "other", "#9AA1AC", 2, enabled = true),
            CategoryModel(10L, "工资薪资", TxType.INCOME, "salary", "#E89B25", 10, enabled = true),
            CategoryModel(11L, "奖金", TxType.INCOME, "salary", "#E89B25", 11, enabled = false),
            CategoryModel(12L, "其他收入", TxType.INCOME, "other", "#9AA1AC", 12, enabled = true)
        )
        val rules = listOf(
            // 坏正则：未闭合括号，不应崩溃
            CategoryRuleModel(1L, "REGEX", "[unclosed(group", 1L, 200, "USER", enabled = true),
            // 支出规则命中“星巴克”，不得污染同商户的收入交易
            CategoryRuleModel(2L, "CONTAINS", "星巴克", 1L, 150, "USER", enabled = true),
            // 指向已禁用收入分类“奖金”的规则，必须跳过
            CategoryRuleModel(3L, "CONTAINS", "年终", 11L, 150, "USER", enabled = true),
            // 正常收入规则
            CategoryRuleModel(4L, "CONTAINS", "代发", 10L, 100, "SYSTEM", enabled = true)
        )

        // 1. 坏正则不崩，安全跳过并回落到“其他支出”
        val rBadRegex = ClassifyEngine.classify("任意商户", TxType.EXPENSE, ms(2026, 3, 1, 20, 0), cats, rules)
        assertEquals(2L, rBadRegex.categoryId)
        assertEquals("PENDING", rBadRegex.status)

        // 2. 收入交易不得命中支出分类“餐饮”(1L)，应回落到启用的收入“其他收入”(12L)
        val rIncomeIsolate = ClassifyEngine.classify("星巴克", TxType.INCOME, ms(2026, 3, 1, 12, 0), cats, rules)
        assertEquals(12L, rIncomeIsolate.categoryId)
        assertEquals("PENDING", rIncomeIsolate.status)

        // 3. 规则指向禁用分类时跳过，回落到“其他收入”(12L)
        val rDisabledCat = ClassifyEngine.classify("年终奖", TxType.INCOME, ms(2026, 3, 1, 10, 0), cats, rules)
        assertEquals(12L, rDisabledCat.categoryId)

        // 4. EXCLUDED 不强套支出分类，直接返回 null
        val rExcluded = ClassifyEngine.classify("信用卡还款", TxType.EXCLUDED, ms(2026, 3, 1, 10, 0), cats, rules)
        assertNull(rExcluded.categoryId)
        assertEquals("CONFIRMED", rExcluded.status)

        // 5. 若连对应类型的兜底“其他收入”也不存在/被禁用，安全返回 null 而非跨类型返回支出分类
        val onlyExpenseCats = cats.filter { it.type == TxType.EXPENSE }
        val rNoIncomeFallback = ClassifyEngine.classify("未知转账", TxType.INCOME, ms(2026, 3, 1, 10, 0), onlyExpenseCats, rules)
        assertNull(rNoIncomeFallback.categoryId)
    }

    @Test
    fun `退款抵扣统一口径验证无双重计算与无负支出且一致联动预算`() {
        val cats = listOf(
            CategoryModel(1L, "购物", TxType.EXPENSE, "shopping", "#EE7B8B", 1),
            CategoryModel(2L, "餐饮", TxType.EXPENSE, "food", "#3BA99C", 2),
            CategoryModel(3L, "红包转账", TxType.INCOME, "social", "#EE7B8B", 3)
        )
        val txs = listOf(
            TxModel(1L, 10_000L, TxType.EXPENSE, categoryId = 1L, merchant = "商城A", channel = Channel.WECHAT, occurredAt = 1000L),
            // 退款金额大于当期同分类支出（跨期场景），分类与总净支出都应钳位为 0L，不计入收入
            TxModel(2L, 15_000L, TxType.INCOME, categoryId = 1L, merchant = "商城A", channel = Channel.WECHAT, occurredAt = 2000L, refundOfTxId = 1L),
            // 餐饮消费 40 元，与另一笔跨分类指向的原单测试退款归属原单分类
            TxModel(3L, 4_000L, TxType.EXPENSE, categoryId = 2L, merchant = "餐厅B", channel = Channel.ALIPAY, occurredAt = 3000L),
            // 即使退款行自身 categoryId=null，因 refundOfTxId=3L 应从餐饮(2L)扣除
            TxModel(4L, 1_000L, TxType.INCOME, categoryId = null, merchant = "餐厅B", channel = Channel.ALIPAY, occurredAt = 4000L, refundOfTxId = 3L),
            // 真实普通收入 50 元
            TxModel(5L, 5_000L, TxType.INCOME, categoryId = 3L, merchant = "朋友", channel = Channel.WECHAT, occurredAt = 5000L),
            // 内部转账 EXCLUDED 严禁进入任何统计
            TxModel(6L, 200_000L, TxType.EXCLUDED, categoryId = null, merchant = "零钱通", channel = Channel.WECHAT, occurredAt = 6000L),
            // 待确认退款不计入收入也不冲抵
            TxModel(7L, 3_000L, TxType.INCOME, categoryId = null, merchant = "未知退款", channel = Channel.WECHAT, occurredAt = 7000L, isPendingRefund = true)
        )

        val summary = StatsEngine.summary(txs, paydayEnabled = false)
        assertEquals(14_000L, summary.expenseGrossCents)
        assertEquals(16_000L, summary.refundOffsetCents)
        assertEquals(0L, summary.netExpenseCents) // 14000 - 16000 钳位为 0L
        assertEquals(5_000L, summary.incomeOtherCents)
        assertEquals(5_000L, summary.totalIncomeForBalanceCents)

        // 购物分类净支出钳位为 0L（10000 - 15000 -> 0L）
        assertEquals(0L, StatsEngine.categoryNetExpense(txs, 1L))
        // 餐饮分类按原单归属扣除 1000 -> 3000L
        assertEquals(3_000L, StatsEngine.categoryNetExpense(txs, 2L))

        // 占比视图中仅含净支出 > 0 的分类，总占比严格等于 1.0
        val shares = StatsEngine.categoryShares(txs, cats)
        assertEquals(1, shares.size)
        assertEquals(2L, shares[0].category.id)
        assertEquals(1.0f, shares[0].shareRatio, 0.0001f)

        // 预算引擎使用同一组交易，口径与 StatsEngine 完全一致
        val foodBudget = BudgetModel(1L, "CATEGORY", 2L, 10_000L)
        val foodProg = BudgetEngine.progressForTransactions(foodBudget, txs)
        assertEquals(3_000L, foodProg.spentCents)
        val totalBudget = BudgetModel(2L, "TOTAL", null, 10_000L)
        val totalProg = BudgetEngine.progressForTransactions(totalBudget, txs)
        assertEquals(0L, totalProg.spentCents)
    }

    @Test
    fun `发薪日31号跨平年2026与闰年2024二月连续12周期无缝衔接`() {
        for (year in listOf(2024, 2026)) {
            var cur = CycleCalculator.windowFor(true, 31, ms(year, 1, 31, 12))
            for (step in 0 until 12) {
                val next = CycleCalculator.shiftWindow(cur, 1, true, 31)
                val prev = CycleCalculator.shiftWindow(cur, -1, true, 31)
                assertEquals(cur.endMsExclusive, next.startMs, "year=$year step=$step 后继起点必须紧贴当前终点")
                assertEquals(cur.startMs, prev.endMsExclusive, "year=$year step=$step 前驱终点必须紧贴当前起点")
                cur = next
            }
        }
        // 闰年 2024-02 截断为 29 日
        val febLeap = CycleCalculator.cycleContaining(ms(2024, 2, 29, 8), 31)
        assertEquals("02/29 – 03/30", febLeap.paydayRangeLabel())
        // 平年 2026-02 截断为 28 日
        val febNormal = CycleCalculator.cycleContaining(ms(2026, 2, 28, 8), 31)
        assertEquals("02/28 – 03/30", febNormal.paydayRangeLabel())
    }

    @Test
    fun `BudgetEngine除零保护与跨周期告警重置`() {
        val zeroBudget = BudgetModel(1L, "TOTAL", null, 0L)
        val pZero = BudgetEngine.progress(0L, 50_000L)
        assertFalse(pZero.enabled)
        assertEquals(0.0, pZero.ratio)
        assertEquals(0f, pZero.barRatio)
        assertNull(BudgetEngine.evaluateAlerts(zeroBudget, 50_000L, "2026-11").alertToSend)

        val negBudget = BudgetModel(2L, "TOTAL", null, -100L)
        assertFalse(BudgetEngine.progress(negBudget.amountCents, 50_000L).enabled)

        // 2026-11 周期触发 80% 与 100%
        var b = BudgetModel(3L, "TOTAL", null, 100_000L)
        var res = BudgetEngine.evaluateAlerts(b, 82_000L, "2026-11")
        assertEquals("80", res.alertToSend); b = res.updatedBudget
        res = BudgetEngine.evaluateAlerts(b, 105_000L, "2026-11")
        assertEquals("100", res.alertToSend); b = res.updatedBudget
        // 同周期再消费不重复触发
        assertNull(BudgetEngine.evaluateAlerts(b, 120_000L, "2026-11").alertToSend)

        // 跨到新周期 2026-12，必须允许重新触发 80% 与 100%
        res = BudgetEngine.evaluateAlerts(b, 85_000L, "2026-12")
        assertEquals("80", res.alertToSend); b = res.updatedBudget
        res = BudgetEngine.evaluateAlerts(b, 101_000L, "2026-12")
        assertEquals("100", res.alertToSend)
    }

    @Test
    fun `BackupCrypto与Codec完整保留关键字段并拒绝错误密码与损坏数据`() {
        val cats = listOf(CategoryModel(1L, "餐饮", TxType.EXPENSE, "food", "#3BA99C", 1))
        val tx1 = TxModel(
            id = 10L, amountCents = 8800L, type = TxType.EXPENSE, isSalary = false, categoryId = 1L,
            merchant = "盒马", channel = Channel.WECHAT, payMethod = "零钱", occurredAt = 1_700_000_000_000L,
            orderNo = "ORD-10", confidence = TxConfidence.HIGH, status = TxStatus.CONFIRMED,
            userEdited = true, manualLocked = true, refundOfTxId = null, isPendingRefund = false,
            note = "重要备注", createdAt = 1_700_000_000_000L, updatedAt = 1_700_000_001_000L,
            mergedSourceTypes = setOf(SourceType.WECHAT_NOTIF, SourceType.BANK_SMS)
        )
        val tx2 = TxModel(
            id = 11L, amountCents = 1800L, type = TxType.INCOME, isSalary = false, categoryId = 1L,
            merchant = "盒马", channel = Channel.WECHAT, occurredAt = 1_700_000_050_000L,
            orderNo = "ORD-10:REFUND", refundOfTxId = 10L, isPendingRefund = false,
            userEdited = true, manualLocked = false, note = "部分退款",
            mergedSourceTypes = setOf(SourceType.CSV_WECHAT)
        )
        val snap = LedgerSnapshot(
            categories = cats,
            rules = listOf(CategoryRuleModel(1L, "CONTAINS", "盒马", 1L, 100, "USER")),
            budgets = listOf(BudgetModel(1L, "TOTAL", null, 500_000L)),
            transactions = listOf(tx1, tx2),
            rawEvents = emptyList(),
            tombstones = emptyList(),
            settings = mapOf("payday_enabled" to true, "payday_day" to 10L)
        )

        val pw = "Strong#Pass2026".toCharArray()
        val encrypted = BackupCrypto.encrypt(BackupSnapshotCodec.encode(snap), pw)
        val decrypted = BackupSnapshotCodec.decode(BackupCrypto.decrypt(encrypted, "Strong#Pass2026".toCharArray()))
        assertEquals(snap, decrypted)
        assertEquals(setOf(SourceType.WECHAT_NOTIF, SourceType.BANK_SMS), decrypted.transactions[0].mergedSourceTypes)

        assertThrows<AEADBadTagException> {
            BackupCrypto.decrypt(encrypted, "WrongPass".toCharArray())
        }
        assertThrows<IllegalArgumentException> {
            BackupSnapshotCodec.decode("""{"format_version":1,"categories":[{"id":1,"name":"","type":"EXPENSE"}],"category_rules":[],"budgets":[],"transactions":[],"raw_events":[],"tombstones":[]}""")
        }
        assertThrows<IllegalArgumentException> {
            BackupSnapshotCodec.decode("""{"format_version":1,"categories":[],"category_rules":[],"budgets":[],"transactions":[{"id":1,"amount_cents":-5,"type":"EXPENSE","channel":"WECHAT","occurred_at":1,"created_at":1,"updated_at":1}],"raw_events":[],"tombstones":[]}""")
        }
    }

    @Test
    fun `CsvExportUtils包含UTF8_BOM与RFC4180转义和公式注入防护`() {
        val cats = listOf(CategoryModel(1L, "餐饮", TxType.EXPENSE, "food", "#3BA99C", 1))
        val txs = listOf(
            TxModel(
                id = 1L, amountCents = 1234L, type = TxType.EXPENSE, categoryId = 1L,
                merchant = "=CMD|'/C calc'!A0,\"测试\"\n换行",
                channel = Channel.WECHAT, payMethod = "+零钱",
                occurredAt = ms(2026, 5, 1, 12, 30),
                orderNo = "420000123456789012",
                note = "@SUM(A1:A2)"
            ),
            TxModel(
                id = 2L, amountCents = 500L, type = TxType.INCOME, categoryId = 1L,
                merchant = "-恶意商户", channel = Channel.ALIPAY,
                occurredAt = ms(2026, 5, 1, 13, 0),
                refundOfTxId = 1L, note = "\t制表符"
            )
        )
        val csv = CsvExportUtils.buildStandardCsv(txs, cats)
        assertTrue(csv.startsWith("\uFEFF"), "必须以 UTF-8 BOM 开头")
        assertTrue(csv.contains("\"'=CMD|'/C calc'!A0,\"\"测试\"\"\n换行\""), "逗号引号换行及=开头公式必须安全转义")
        assertTrue(csv.contains("'+零钱"), "+开头字段必须前置单引号防护")
        assertTrue(csv.contains("'-恶意商户"), "-开头字段必须前置单引号防护")
        assertTrue(csv.contains("'@SUM(A1:A2)"), "@开头字段必须前置单引号防护")
        assertTrue(csv.contains("'\t制表符"), "Tab开头字段必须前置单引号防护")
        assertTrue(csv.contains(",12.34,"), "金额列保持纯数字以便表格直接求和")
        assertTrue(csv.contains("\"=\"\"420000123456789012\"\"\""), "长单号保留防科学计数保护")
    }

    @Test
    fun `MIGRATION_1_2版本与幂等索引SQL定义完整且可正确执行`() {
        assertEquals(1, AppDatabase.MIGRATION_1_2.startVersion)
        assertEquals(2, AppDatabase.MIGRATION_1_2.endVersion)

        val expectedSqls = setOf(
            "CREATE INDEX IF NOT EXISTS `index_transactions_occurred_at` ON `transactions` (`occurred_at`)",
            "CREATE UNIQUE INDEX IF NOT EXISTS `index_transactions_order_no` ON `transactions` (`order_no`)",
            "CREATE INDEX IF NOT EXISTS `index_transactions_category_id` ON `transactions` (`category_id`)",
            "CREATE INDEX IF NOT EXISTS `index_transactions_status` ON `transactions` (`status`)",
            "CREATE INDEX IF NOT EXISTS `index_transactions_refund_of_tx_id` ON `transactions` (`refund_of_tx_id`)",
            "CREATE INDEX IF NOT EXISTS `index_raw_events_raw_hash_captured_at` ON `raw_events` (`raw_hash`, `captured_at`)",
            "CREATE INDEX IF NOT EXISTS `index_raw_events_notif_key_captured_at` ON `raw_events` (`notif_key`, `captured_at`)",
            "CREATE INDEX IF NOT EXISTS `index_raw_events_raw_hash` ON `raw_events` (`raw_hash`)",
            "CREATE INDEX IF NOT EXISTS `index_raw_events_notif_key` ON `raw_events` (`notif_key`)",
            "CREATE INDEX IF NOT EXISTS `index_raw_events_linked_tx_id` ON `raw_events` (`linked_tx_id`)",
            "CREATE INDEX IF NOT EXISTS `index_raw_events_decision` ON `raw_events` (`decision`)",
            "CREATE UNIQUE INDEX IF NOT EXISTS `index_budgets_category_id` ON `budgets` (`category_id`)",
            "CREATE UNIQUE INDEX IF NOT EXISTS `index_tombstones_order_no` ON `tombstones` (`order_no`)",
            "CREATE INDEX IF NOT EXISTS `index_tombstones_content_hash` ON `tombstones` (`content_hash`)"
        )
        assertEquals(expectedSqls, AppDatabase.MIGRATION_1_2_SQL.toSet())

        val mockDb = mockk<SupportSQLiteDatabase>(relaxed = true)
        AppDatabase.MIGRATION_1_2.migrate(mockDb)
        for (sql in expectedSqls) {
            verify(exactly = 1) { mockDb.execSQL(sql) }
        }
    }
}
