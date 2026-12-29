package com.mochi.ledger.data.db

import androidx.room.*
import kotlinx.coroutines.flow.Flow

data class ParentRefundSum(
    @ColumnInfo(name = "parentId") val parentId: Long,
    @ColumnInfo(name = "total") val total: Long
)

data class SourceCountRow(
    @ColumnInfo(name = "linkedTxId") val linkedTxId: Long,
    @ColumnInfo(name = "sourceType") val sourceType: String
)

data class TxPackageRow(
    @ColumnInfo(name = "linkedTxId") val linkedTxId: Long,
    @ColumnInfo(name = "packageName") val packageName: String
)

data class TxRawMetaRow(
    @ColumnInfo(name = "linkedTxId") val linkedTxId: Long,
    @ColumnInfo(name = "sourceType") val sourceType: String,
    @ColumnInfo(name = "packageName") val packageName: String,
    @ColumnInfo(name = "rawTitle") val rawTitle: String,
    @ColumnInfo(name = "rawContent") val rawContent: String
)

@Dao
interface TransactionDao {
    @Query("SELECT * FROM transactions WHERE occurred_at >= :startMs AND occurred_at < :endMs ORDER BY occurred_at DESC")
    fun observeInRange(startMs: Long, endMs: Long): Flow<List<TransactionEntity>>

    @Query("SELECT * FROM transactions WHERE occurred_at >= :startMs AND occurred_at < :endMs ORDER BY occurred_at DESC")
    suspend fun getInRangeSync(startMs: Long, endMs: Long): List<TransactionEntity>

    @Query("SELECT * FROM transactions ORDER BY occurred_at DESC")
    suspend fun getAllSync(): List<TransactionEntity>

    @Query("SELECT * FROM transactions WHERE id = :id LIMIT 1")
    suspend fun getByIdSync(id: Long): TransactionEntity?

    @Query("SELECT * FROM transactions WHERE id = :id LIMIT 1")
    fun observeById(id: Long): Flow<TransactionEntity?>

    @Query("SELECT * FROM transactions WHERE order_no = :orderNo LIMIT 1")
    suspend fun getByOrderNoSync(orderNo: String): TransactionEntity?

    @Query("SELECT * FROM transactions WHERE occurred_at >= :fromMs AND occurred_at <= :toMs")
    suspend fun getCandidatesSync(fromMs: Long, toMs: Long): List<TransactionEntity>

    @Query("SELECT refund_of_tx_id AS parentId, SUM(amount_cents) AS total FROM transactions WHERE refund_of_tx_id IS NOT NULL GROUP BY refund_of_tx_id")
    suspend fun getRefundTotalsByParent(): List<ParentRefundSum>

    @Query("SELECT * FROM transactions WHERE refund_of_tx_id = :parentId")
    suspend fun getRefundsByParentSync(parentId: Long): List<TransactionEntity>

    @Insert(onConflict = OnConflictStrategy.ABORT)
    suspend fun insert(tx: TransactionEntity): Long

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertAllReplace(list: List<TransactionEntity>)

    @Update
    suspend fun update(tx: TransactionEntity)

    @Query("DELETE FROM transactions WHERE id = :id")
    suspend fun deleteById(id: Long)

    @Query("DELETE FROM transactions")
    suspend fun clearAll()

    @Query("SELECT * FROM transactions WHERE type = 'EXPENSE' AND (refund_of_tx_id IS NULL) ORDER BY occurred_at DESC LIMIT :limit")
    suspend fun getRecentExpenses(limit: Int): List<TransactionEntity>
}

@Dao
interface RawEventDao {
    @Insert(onConflict = OnConflictStrategy.ABORT)
    suspend fun insert(e: RawEventEntity): Long

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertAllReplace(list: List<RawEventEntity>)

    @Query("SELECT * FROM raw_events ORDER BY captured_at DESC LIMIT :limit")
    fun observeRecent(limit: Int): Flow<List<RawEventEntity>>

    @Query("SELECT * FROM raw_events WHERE decision = 'UNPARSED' ORDER BY captured_at DESC")
    fun observeUnparsed(): Flow<List<RawEventEntity>>

    @Query("SELECT COUNT(*) FROM raw_events WHERE decision = 'UNPARSED'")
    fun observeUnparsedCount(): Flow<Int>

    @Query("SELECT * FROM raw_events WHERE linked_tx_id = :txId ORDER BY captured_at DESC")
    fun observeByTxId(txId: Long): Flow<List<RawEventEntity>>

    @Query("SELECT * FROM raw_events WHERE linked_tx_id = :txId ORDER BY captured_at ASC")
    suspend fun getByTxIdSync(txId: Long): List<RawEventEntity>

    @Query("SELECT * FROM raw_events WHERE id = :id LIMIT 1")
    suspend fun getByIdSync(id: Long): RawEventEntity?

    @Query("SELECT COUNT(*) FROM raw_events WHERE raw_hash = :hash AND captured_at >= :fromMs AND captured_at <= :toMs AND id != :excludeId")
    suspend fun countSameHashInWindow(hash: String, fromMs: Long, toMs: Long, excludeId: Long): Int

    @Query("SELECT linked_tx_id FROM raw_events WHERE raw_hash = :hash AND linked_tx_id IS NOT NULL ORDER BY id DESC LIMIT 1")
    suspend fun findLinkedTxForHash(hash: String): Long?

    // 重连与实时回调共享同一个事务检查；使用发送时间而不是本次补扫时间。
    @Query("SELECT * FROM raw_events WHERE package_name = :pkg AND raw_hash = :hash AND ((notif_key = :key AND post_time = :posted) OR post_time BETWEEN :lo AND :hi) ORDER BY id DESC LIMIT 1")
    suspend fun findNotification(pkg: String, key: String, hash: String, posted: Long, lo: Long, hi: Long): RawEventEntity?

    @Query("SELECT raw_hash FROM raw_events WHERE notif_key = :key AND captured_at >= :sinceMs")
    suspend fun getHashesForKeySince(key: String, sinceMs: Long): List<String>

    @Query("SELECT linked_tx_id AS linkedTxId, source_type AS sourceType FROM raw_events WHERE linked_tx_id IN (:txIds)")
    suspend fun getSourceTypesForTxIds(txIds: List<Long>): List<SourceCountRow>

    @Query("SELECT linked_tx_id AS linkedTxId, package_name AS packageName FROM raw_events WHERE linked_tx_id IN (:txIds)")
    suspend fun getPackageNamesForTxIds(txIds: List<Long>): List<TxPackageRow>

    @Query("SELECT linked_tx_id AS linkedTxId, source_type AS sourceType, package_name AS packageName, raw_title AS rawTitle, raw_content AS rawContent FROM raw_events WHERE linked_tx_id IN (:txIds)")
    suspend fun getRawMetaForTxIds(txIds: List<Long>): List<TxRawMetaRow>

    @Query("UPDATE raw_events SET decision = :decision, linked_tx_id = :linkedTxId WHERE id = :id")
    suspend fun updateDecision(id: Long, decision: String, linkedTxId: Long?)

    @Query("UPDATE raw_events SET linked_tx_id = :newTxId WHERE linked_tx_id = :oldTxId")
    suspend fun reassignLinkedTx(oldTxId: Long, newTxId: Long)

    @Query("UPDATE raw_events SET linked_tx_id = NULL, decision = 'IGNORE' WHERE linked_tx_id = :txId")
    suspend fun detachFromTx(txId: Long)

    @Query("SELECT * FROM raw_events ORDER BY id ASC")
    suspend fun getAllSync(): List<RawEventEntity>

    @Query("SELECT * FROM raw_events ORDER BY id DESC LIMIT :limit")
    suspend fun getLatestSync(limit: Int): List<RawEventEntity>

    @Query("SELECT COUNT(*) FROM raw_events WHERE decision = 'IGNORE' AND linked_tx_id IS NULL AND captured_at < :cutoffMs")
    suspend fun countPrunableIgnoredBefore(cutoffMs: Long): Int

    @Query("DELETE FROM raw_events WHERE decision = 'IGNORE' AND linked_tx_id IS NULL AND captured_at < :cutoffMs")
    suspend fun deletePrunableIgnoredBefore(cutoffMs: Long): Int

    @Query("SELECT COUNT(*) FROM raw_events")
    suspend fun countAll(): Int

    @Query("DELETE FROM raw_events")
    suspend fun clearAll()
}

@Dao
interface CategoryDao {
    @Query("SELECT * FROM categories ORDER BY sort_order ASC, id ASC")
    fun observeAll(): Flow<List<CategoryEntity>>

    @Query("SELECT * FROM categories ORDER BY sort_order ASC, id ASC")
    suspend fun getAllSync(): List<CategoryEntity>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertAll(list: List<CategoryEntity>)

    @Insert(onConflict = OnConflictStrategy.ABORT)
    suspend fun insertOne(cat: CategoryEntity): Long

    @Query("SELECT COUNT(*) FROM categories")
    suspend fun count(): Int

    @Query("DELETE FROM categories")
    suspend fun clearAll()

    @Query("SELECT * FROM categories WHERE type = 'INCOME' AND name = '工资薪资' LIMIT 1")
    suspend fun findSalaryCategory(): CategoryEntity?
}

@Dao
interface RuleDao {
    @Query("SELECT * FROM category_rules ORDER BY priority DESC, source DESC, hit_count DESC, id ASC")
    fun observeAll(): Flow<List<CategoryRuleEntity>>

    @Query("SELECT * FROM category_rules WHERE enabled = 1")
    suspend fun getEnabledSync(): List<CategoryRuleEntity>

    @Query("SELECT * FROM category_rules ORDER BY id ASC")
    suspend fun getAllSync(): List<CategoryRuleEntity>

    @Query("SELECT * FROM category_rules WHERE source = 'USER' AND pattern = :pattern LIMIT 1")
    suspend fun findUserByPattern(pattern: String): CategoryRuleEntity?

    @Insert(onConflict = OnConflictStrategy.ABORT)
    suspend fun insert(rule: CategoryRuleEntity): Long

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertAllReplace(list: List<CategoryRuleEntity>)

    @Update
    suspend fun update(rule: CategoryRuleEntity)

    @Query("DELETE FROM category_rules WHERE id = :id")
    suspend fun deleteById(id: Long)

    @Query("DELETE FROM category_rules WHERE source = 'SYSTEM'")
    suspend fun deleteSystemRules()

    @Query("DELETE FROM category_rules")
    suspend fun clearAll()

    @Query("UPDATE category_rules SET hit_count = hit_count + 1 WHERE id = :id")
    suspend fun incrementHit(id: Long)
}

@Dao
interface BudgetDao {
    @Query("SELECT * FROM budgets")
    fun observeAll(): Flow<List<BudgetEntity>>

    @Query("SELECT * FROM budgets")
    suspend fun getAllSync(): List<BudgetEntity>

    @Query("SELECT * FROM budgets WHERE scope = 'TOTAL' LIMIT 1")
    suspend fun getTotalSync(): BudgetEntity?

    @Query("SELECT * FROM budgets WHERE scope = 'CATEGORY' AND category_id = :categoryId LIMIT 1")
    suspend fun getByCategorySync(categoryId: Long): BudgetEntity?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(b: BudgetEntity): Long

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertAllReplace(list: List<BudgetEntity>)

    @Query("DELETE FROM budgets WHERE id = :id")
    suspend fun deleteById(id: Long)

    @Query("DELETE FROM budgets")
    suspend fun clearAll()
}

@Dao
interface TombstoneDao {
    @Query("SELECT * FROM tombstones WHERE order_no = :orderNo LIMIT 1")
    suspend fun findByOrderNo(orderNo: String): TombstoneEntity?

    @Query("SELECT * FROM tombstones WHERE content_hash = :contentHash LIMIT 1")
    suspend fun findByContentHash(contentHash: String): TombstoneEntity?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insert(t: TombstoneEntity): Long

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertAllReplace(list: List<TombstoneEntity>)

    @Query("SELECT * FROM tombstones ORDER BY created_at DESC")
    fun observeAll(): Flow<List<TombstoneEntity>>

    @Query("SELECT * FROM tombstones")
    suspend fun getAllSync(): List<TombstoneEntity>

    @Query("DELETE FROM tombstones WHERE id = :id")
    suspend fun deleteById(id: Long)

    @Query("DELETE FROM tombstones")
    suspend fun clearAll()
}
