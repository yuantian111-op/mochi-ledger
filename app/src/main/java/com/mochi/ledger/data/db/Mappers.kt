package com.mochi.ledger.data.db

import com.mochi.ledger.domain.model.*

object Mappers {
    fun CategoryEntity.toDomain() = CategoryModel(id, name, TxType.valueOf(type), icon, color, sortOrder, isSystem, enabled)
    fun CategoryModel.toEntity() = CategoryEntity(id, name, type.name, icon, color, sortOrder, isSystem, enabled)

    fun TransactionEntity.toDomain(extraSources: Set<SourceType> = emptySet()): TxModel {
        val baseSources = mergedSources.split(",").mapNotNull { SourceType.fromName(it.trim()) }.toMutableSet()
        baseSources.addAll(extraSources)
        return TxModel(
            id = id, amountCents = amountCents, type = TxType.valueOf(type), isSalary = isSalary,
            categoryId = categoryId, merchant = merchant, channel = Channel.valueOf(channel),
            payMethod = payMethod, occurredAt = occurredAt, orderNo = orderNo,
            confidence = TxConfidence.valueOf(confidence), status = TxStatus.valueOf(status),
            userEdited = userEdited, manualLocked = manualLocked,
            refundOfTxId = refundOfTxId, isPendingRefund = isPendingRefund,
            note = note, createdAt = createdAt, updatedAt = updatedAt,
            mergedSourceTypes = baseSources
        )
    }

    fun TxModel.toEntity(): TransactionEntity {
        val srcNames = mergedSourceTypes.joinToString(",") { it.name }
        return TransactionEntity(
            id = id, amountCents = amountCents, type = type.name, isSalary = isSalary,
            categoryId = categoryId, merchant = merchant, channel = channel.name,
            mergedSources = srcNames,
            payMethod = payMethod, occurredAt = occurredAt, orderNo = orderNo,
            confidence = confidence.name, status = status.name,
            userEdited = userEdited, manualLocked = manualLocked,
            refundOfTxId = refundOfTxId, isPendingRefund = isPendingRefund,
            note = note, createdAt = createdAt, updatedAt = updatedAt
        )
    }

    fun RawEventEntity.toDomain() = RawEventModel(
        id = id, sourceType = SourceType.fromName(sourceType) ?: SourceType.MANUAL,
        notifKey = notifKey, rawHash = rawHash, packageName = packageName,
        rawTitle = rawTitle, rawContent = rawContent, postTime = postTime,
        capturedAt = capturedAt, decision = decision, linkedTxId = linkedTxId
    )

    fun RawEventModel.toEntity() = RawEventEntity(
        id = id, sourceType = sourceType.name, notifKey = notifKey, rawHash = rawHash,
        packageName = packageName, rawTitle = rawTitle, rawContent = rawContent,
        postTime = postTime, capturedAt = capturedAt, decision = decision, linkedTxId = linkedTxId
    )

    fun CategoryRuleEntity.toDomain() = CategoryRuleModel(id, matchType, pattern, categoryId, priority, source, enabled, hitCount)
    fun CategoryRuleModel.toEntity() = CategoryRuleEntity(id, matchType, pattern, categoryId, priority, source, enabled, hitCount)

    fun BudgetEntity.toDomain() = BudgetModel(id, scope, categoryId, amountCents, alert80Enabled, alert100Enabled, lastAlert80Key, lastAlert100Key)
    fun BudgetModel.toEntity() = BudgetEntity(id, scope, categoryId, amountCents, alert80Enabled, alert100Enabled, lastAlert80Key, lastAlert100Key)

    fun TombstoneEntity.toDomain() = TombstoneModel(id, orderNo, contentHash, reason, targetTxId, createdAt)
    fun TombstoneModel.toEntity() = TombstoneEntity(id, orderNo, contentHash, reason, targetTxId, createdAt)
}
