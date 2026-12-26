package com.mochi.ledger.domain.model

const val PKG_WECHAT: String = "com.tencent.mm"
const val PKG_ALIPAY: String = "com.eg.android.AlipayGphone"

enum class TxType { EXPENSE, INCOME, EXCLUDED }

enum class Channel { WECHAT, ALIPAY, BANK, MANUAL }

enum class TxConfidence { HIGH, LOW }

enum class TxStatus { CONFIRMED, PENDING }

enum class SourceType {
    WECHAT_NOTIF, ALIPAY_NOTIF, BANK_SMS, CSV_WECHAT, CSV_ALIPAY, SCREEN_WECHAT, SCREEN_ALIPAY, MANUAL;

    val isCsv: Boolean get() = this == CSV_WECHAT || this == CSV_ALIPAY
    val isScreen: Boolean get() = this == SCREEN_WECHAT || this == SCREEN_ALIPAY
    val isRealtimeNotif: Boolean get() = this == WECHAT_NOTIF || this == ALIPAY_NOTIF
    val isRealtime: Boolean get() = this != MANUAL && !isCsv && !isScreen

    fun mainChannel(): Channel = when (this) {
        WECHAT_NOTIF, CSV_WECHAT, SCREEN_WECHAT -> Channel.WECHAT
        ALIPAY_NOTIF, CSV_ALIPAY, SCREEN_ALIPAY -> Channel.ALIPAY
        BANK_SMS -> Channel.BANK
        MANUAL -> Channel.MANUAL
    }

    companion object {
        fun fromName(name: String): SourceType? = values().firstOrNull { it.name == name }
    }
}

data class TxModel(
    val id: Long = 0L,
    val amountCents: Long,
    val type: TxType,
    val isSalary: Boolean = false,
    val categoryId: Long? = null,
    val merchant: String,
    val channel: Channel,
    val payMethod: String? = null,
    val occurredAt: Long,
    val orderNo: String? = null,
    val confidence: TxConfidence = TxConfidence.HIGH,
    val status: TxStatus = TxStatus.CONFIRMED,
    val userEdited: Boolean = false,
    val manualLocked: Boolean = false,
    val refundOfTxId: Long? = null,
    val isPendingRefund: Boolean = false,
    val note: String = "",
    val createdAt: Long = occurredAt,
    val updatedAt: Long = occurredAt,
    /** 已由仓储关联的 source_type 名称集合（用于互补判断与展示，不在 transactions 单表单列） */
    val mergedSourceTypes: Set<SourceType> = emptySet()
) {
    val isRefundOffset: Boolean get() = type == TxType.INCOME && refundOfTxId != null
}

data class CategoryModel(
    val id: Long,
    val name: String,
    val type: TxType, // EXPENSE or INCOME
    val icon: String,
    val color: String,
    val sortOrder: Int,
    val isSystem: Boolean = true,
    val enabled: Boolean = true
)

data class CategoryRuleModel(
    val id: Long = 0L,
    val matchType: String, // EXACT / CONTAINS / REGEX
    val pattern: String,
    val categoryId: Long,
    val priority: Int,
    val source: String, // USER / SYSTEM
    val enabled: Boolean = true,
    val hitCount: Int = 0
)

data class BudgetModel(
    val id: Long = 0L,
    val scope: String, // TOTAL / CATEGORY
    val categoryId: Long? = null,
    val amountCents: Long,
    val alert80Enabled: Boolean = true,
    val alert100Enabled: Boolean = true,
    val lastAlert80Key: String? = null,
    val lastAlert100Key: String? = null
)

data class RawEventModel(
    val id: Long = 0L,
    val sourceType: SourceType,
    val notifKey: String? = null,
    val rawHash: String,
    val packageName: String,
    val rawTitle: String,
    val rawContent: String,
    val postTime: Long? = null,
    val capturedAt: Long,
    val decision: String, // NEW / MERGE / IGNORE / UNPARSED
    val linkedTxId: Long? = null
)

data class TombstoneModel(
    val id: Long = 0L,
    val orderNo: String? = null,
    val contentHash: String? = null,
    val reason: String, // DELETED / MERGED_AWAY / USER_IGNORED
    val targetTxId: Long? = null,
    val createdAt: Long
)
