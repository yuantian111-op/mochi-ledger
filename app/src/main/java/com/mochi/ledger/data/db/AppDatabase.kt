package com.mochi.ledger.data.db

import androidx.room.Database
import androidx.room.RoomDatabase
import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase

@Database(
    entities = [
        CategoryEntity::class,
        TransactionEntity::class,
        RawEventEntity::class,
        CategoryRuleEntity::class,
        BudgetEntity::class,
        TombstoneEntity::class
    ],
    version = 2,
    exportSchema = false
)
abstract class AppDatabase : RoomDatabase() {
    abstract fun transactionDao(): TransactionDao
    abstract fun rawEventDao(): RawEventDao
    abstract fun categoryDao(): CategoryDao
    abstract fun ruleDao(): RuleDao
    abstract fun budgetDao(): BudgetDao
    abstract fun tombstoneDao(): TombstoneDao

    companion object {
        val MIGRATION_1_2_SQL: List<String> = listOf(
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

        val MIGRATION_1_2: Migration = object : Migration(1, 2) {
            override fun migrate(db: SupportSQLiteDatabase) {
                for (sql in MIGRATION_1_2_SQL) {
                    db.execSQL(sql)
                }
            }
        }
    }
}
