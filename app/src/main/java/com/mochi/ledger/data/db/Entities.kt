package com.mochi.ledger.data.db

import androidx.room.ColumnInfo
import androidx.room.Entity
import androidx.room.Index
import androidx.room.PrimaryKey

@Entity(tableName = "categories")
data class CategoryEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0L,
    @ColumnInfo(name = "name") val name: String,
    @ColumnInfo(name = "type") val type: String,
    @ColumnInfo(name = "icon") val icon: String,
    @ColumnInfo(name = "color") val color: String,
    @ColumnInfo(name = "sort_order") val sortOrder: Int,
    @ColumnInfo(name = "is_system") val isSystem: Boolean = true,
    @ColumnInfo(name = "enabled") val enabled: Boolean = true
)

@Entity(
    tableName = "transactions",
    indices = [
        Index(name = "index_transactions_occurred_at", value = ["occurred_at"]),
        Index(name = "index_transactions_order_no", value = ["order_no"], unique = true),
        Index(name = "index_transactions_category_id", value = ["category_id"]),
        Index(name = "index_transactions_status", value = ["status"]),
        Index(name = "index_transactions_refund_of_tx_id", value = ["refund_of_tx_id"])
    ]
)
data class TransactionEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0L,
    @ColumnInfo(name = "amount_cents") val amountCents: Long,
    @ColumnInfo(name = "type") val type: String,
    @ColumnInfo(name = "is_salary") val isSalary: Boolean = false,
    @ColumnInfo(name = "category_id") val categoryId: Long? = null,
    @ColumnInfo(name = "merchant") val merchant: String,
    @ColumnInfo(name = "channel") val channel: String,
    @ColumnInfo(name = "merged_sources") val mergedSources: String = "",
    @ColumnInfo(name = "pay_method") val payMethod: String? = null,
    @ColumnInfo(name = "occurred_at") val occurredAt: Long,
    @ColumnInfo(name = "order_no") val orderNo: String? = null,
    @ColumnInfo(name = "confidence") val confidence: String = "HIGH",
    @ColumnInfo(name = "status") val status: String = "CONFIRMED",
    @ColumnInfo(name = "user_edited") val userEdited: Boolean = false,
    @ColumnInfo(name = "manual_locked") val manualLocked: Boolean = false,
    @ColumnInfo(name = "refund_of_tx_id") val refundOfTxId: Long? = null,
    @ColumnInfo(name = "is_pending_refund") val isPendingRefund: Boolean = false,
    @ColumnInfo(name = "note") val note: String = "",
    @ColumnInfo(name = "created_at") val createdAt: Long,
    @ColumnInfo(name = "updated_at") val updatedAt: Long
)

@Entity(
    tableName = "raw_events",
    indices = [
        Index(name = "index_raw_events_raw_hash_captured_at", value = ["raw_hash", "captured_at"]),
        Index(name = "index_raw_events_notif_key_captured_at", value = ["notif_key", "captured_at"]),
        Index(name = "index_raw_events_raw_hash", value = ["raw_hash"]),
        Index(name = "index_raw_events_notif_key", value = ["notif_key"]),
        Index(name = "index_raw_events_linked_tx_id", value = ["linked_tx_id"]),
        Index(name = "index_raw_events_decision", value = ["decision"])
    ]
)
data class RawEventEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0L,
    @ColumnInfo(name = "source_type") val sourceType: String,
    @ColumnInfo(name = "notif_key") val notifKey: String? = null,
    @ColumnInfo(name = "raw_hash") val rawHash: String,
    @ColumnInfo(name = "package_name") val packageName: String,
    @ColumnInfo(name = "raw_title") val rawTitle: String,
    @ColumnInfo(name = "raw_content") val rawContent: String,
    @ColumnInfo(name = "post_time") val postTime: Long? = null,
    @ColumnInfo(name = "captured_at") val capturedAt: Long,
    @ColumnInfo(name = "decision") val decision: String,
    @ColumnInfo(name = "linked_tx_id") val linkedTxId: Long? = null
)

@Entity(tableName = "category_rules")
data class CategoryRuleEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0L,
    @ColumnInfo(name = "match_type") val matchType: String,
    @ColumnInfo(name = "pattern") val pattern: String,
    @ColumnInfo(name = "category_id") val categoryId: Long,
    @ColumnInfo(name = "priority") val priority: Int,
    @ColumnInfo(name = "source") val source: String,
    @ColumnInfo(name = "enabled") val enabled: Boolean = true,
    @ColumnInfo(name = "hit_count") val hitCount: Int = 0
)

@Entity(
    tableName = "budgets",
    indices = [Index(name = "index_budgets_category_id", value = ["category_id"], unique = true)]
)
data class BudgetEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0L,
    @ColumnInfo(name = "scope") val scope: String,
    @ColumnInfo(name = "category_id") val categoryId: Long? = null,
    @ColumnInfo(name = "amount_cents") val amountCents: Long,
    @ColumnInfo(name = "alert_80_enabled") val alert80Enabled: Boolean = true,
    @ColumnInfo(name = "alert_100_enabled") val alert100Enabled: Boolean = true,
    @ColumnInfo(name = "last_alert_80_key") val lastAlert80Key: String? = null,
    @ColumnInfo(name = "last_alert_100_key") val lastAlert100Key: String? = null
)

@Entity(
    tableName = "tombstones",
    indices = [
        Index(name = "index_tombstones_order_no", value = ["order_no"], unique = true),
        Index(name = "index_tombstones_content_hash", value = ["content_hash"])
    ]
)
data class TombstoneEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0L,
    @ColumnInfo(name = "order_no") val orderNo: String? = null,
    @ColumnInfo(name = "content_hash") val contentHash: String? = null,
    @ColumnInfo(name = "reason") val reason: String,
    @ColumnInfo(name = "target_tx_id") val targetTxId: Long? = null,
    @ColumnInfo(name = "created_at") val createdAt: Long
)
