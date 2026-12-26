package com.mochi.ledger.data.repo

import android.content.Context
import androidx.room.withTransaction
import com.mochi.ledger.data.backup.*
import com.mochi.ledger.data.csv.CsvExportUtils
import com.mochi.ledger.data.db.*
import com.mochi.ledger.data.db.Mappers.toDomain
import com.mochi.ledger.data.db.Mappers.toEntity
import com.mochi.ledger.data.prefs.UserPrefs
import com.mochi.ledger.data.seed.DefaultDataLoader
import com.mochi.ledger.domain.budget.BudgetEngine
import com.mochi.ledger.domain.budget.BudgetProgress
import com.mochi.ledger.domain.classify.ClassifyEngine
import com.mochi.ledger.domain.cycle.CycleCalculator
import com.mochi.ledger.domain.cycle.CycleWindow
import com.mochi.ledger.domain.dedup.DedupContext
import com.mochi.ledger.domain.dedup.DedupEngine
import com.mochi.ledger.domain.dedup.DedupResult
import com.mochi.ledger.domain.dedup.IngestInput
import com.mochi.ledger.domain.dedup.ManualOps
import com.mochi.ledger.domain.model.*
import com.mochi.ledger.domain.stats.StatsEngine
import com.mochi.ledger.parser.*
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.io.File
import java.util.concurrent.ConcurrentHashMap

data class IngestResult(
    val decision: String, // NEW / MERGE / IGNORE / UNPARSED
    val rawEventId: Long,
    val txId: Long?,
    val reason: String = "",
    val txModel: TxModel? = null
)

data class CsvPreview(
    val encodingName: String,
    val channelLabel: String,
    val fileRowCount: Int,
    val newCount: Int,
    val mergeCount: Int,
    val dupCount: Int,
    val filteredCount: Int,
    val tombstoneSkipCount: Int,
    val malformedCount: Int
)

data class AlertToSend(val title: String, val text: String, val isOver: Boolean)

class LedgerRepository(
    private val context: Context,
    private val db: AppDatabase,
    val userPrefs: UserPrefs,
    val parser: NotificationParser,
    private val onTxCreatedForNotify: ((TxModel) -> Unit)? = null,
    private val onBudgetAlertForNotify: ((AlertToSend) -> Unit)? = null
) {
    private val mutex = Mutex()
    private val txDao = db.transactionDao()
    private val rawDao = db.rawEventDao()
    private val catDao = db.categoryDao()
    private val ruleDao = db.ruleDao()
    private val budgetDao = db.budgetDao()
    private val tombDao = db.tombstoneDao()

    // 记账幂等批次锁内临时集合键（仅单次 CSV 导入期间使用）
    private val threadBatchMatched = ThreadLocal<MutableSet<Long>>()

    suspend fun ensureSeedData(): Unit = db.withTransaction {
        if (catDao.count() > 0) return@withTransaction
        val json = context.assets.open("system_categories.json").bufferedReader(Charsets.UTF_8).use { it.readText() }
        val seed = DefaultDataLoader.load(json)
        val wordsByName = DefaultDataLoader.wordGroups(json).toMap()
        val rulesToInsert = mutableListOf<CategoryRuleEntity>()
        for (cat in seed.categories) {
            val newId = catDao.insertOne(cat)
            val words = wordsByName[cat.name] ?: emptyList()
            rulesToInsert.addAll(DefaultDataLoader.buildRulesForCategory(newId, words))
        }
        if (rulesToInsert.isNotEmpty()) ruleDao.insertAllReplace(rulesToInsert)
    }

    fun observeTransactionsInWindow(startMs: Long, endMsExclusive: Long): Flow<List<TxModel>> =
        txDao.observeInRange(startMs, endMsExclusive).map { list -> list.map { it.toDomain() } }

    fun observeAllCategories(): Flow<List<CategoryModel>> =
        catDao.observeAll().map { list -> list.map { it.toDomain() } }

    fun observeAllRules(): Flow<List<CategoryRuleModel>> =
        ruleDao.observeAll().map { list -> list.map { it.toDomain() } }

    fun observeBudgets(): Flow<List<BudgetModel>> =
        budgetDao.observeAll().map { list -> list.map { it.toDomain() } }

    fun observeUnparsed(): Flow<List<RawEventModel>> =
        rawDao.observeUnparsed().map { list -> list.map { it.toDomain() } }

    fun observeUnparsedCount(): Flow<Int> = rawDao.observeUnparsedCount()

    fun observeRawForTx(txId: Long): Flow<List<RawEventModel>> =
        rawDao.observeByTxId(txId).map { list -> list.map { it.toDomain() } }

    fun observeRecentRaw(limit: Int = 300): Flow<List<RawEventModel>> =
        rawDao.observeRecent(limit).map { list -> list.map { it.toDomain() } }

    fun observeTombstones(): Flow<List<TombstoneModel>> =
        tombDao.observeAll().map { list -> list.map { it.toDomain() } }

    fun observeTxById(txId: Long): Flow<TxModel?> =
        txDao.observeById(txId).map { it?.toDomain() }

    suspend fun getBudgetsForCurrentWindow(): List<BudgetModel> = budgetDao.getAllSync().map { it.toDomain() }

    suspend fun currentWindow(refMs: Long = System.currentTimeMillis()): CycleWindow {
        val s = userPrefs.getSnapshot()
        return CycleCalculator.windowFor(s.paydayEnabled, s.paydayDay, refMs)
    }

    // ---------------- 核心串行写入入口 ----------------

    suspend fun ingest(input: IngestInput, batchSilent: Boolean = false): IngestResult {
        val outcome = mutex.withLock {
            db.withTransaction { ingestInTx(input, null) }
        }
        if (!batchSilent) {
            if (outcome.decision == "NEW" && outcome.txModel != null && outcome.txModel.type != TxType.EXCLUDED) {
                val settings = userPrefs.getSnapshot()
                if (settings.notifyTxEnabled) onTxCreatedForNotify?.invoke(outcome.txModel)
            }
            if (outcome.decision == "NEW" || outcome.decision == "MERGE") {
                checkBudgetAlerts()
            }
        }
        return outcome
    }

    /** 必须在 db.withTransaction 内调用（支持嵌套 withTransaction） */
    private suspend fun ingestInTx(input: IngestInput, batchMatchedIds: MutableSet<Long>?): IngestResult {
        val t = input.capturedAt
        val key = input.notifKey
        val posted = input.postTime
        val isNotification = key != null && posted != null && input.packageName.contains('.') &&
            (input.sourceType == SourceType.WECHAT_NOTIF || input.sourceType == SourceType.ALIPAY_NOTIF || input.sourceType == SourceType.BANK_SMS)
        if (isNotification) {
            // 系统允许复用通知 ID，不能把一天里相同文案的第二笔消费误删。
            val previous = rawDao.findNotification(input.packageName, key, input.rawHash, posted, posted - 3_000L, posted + 3_000L)
            if (previous != null) return IngestResult("IGNORE", previous.id, previous.linkedTxId, "NOTIFICATION_REPLAY")
        }
        // 关键：必须在插入本条 raw_event 之前查询同 key 历史哈希，否则会把自己算进「24h 内同 key 重复」，
        // 导致所有带 notifKey 的实时通知（微信/支付宝/银行通知）都被误判 DUPLICATE_NOTIF_KEY_24H 而丢弃。
        val sameKeyHashes = if (isNotification) emptySet() else input.notifKey?.let { rawDao.getHashesForKeySince(it, t - 86_400_000L).toSet() } ?: emptySet()
        val initialRaw = RawEventEntity(
            id = 0L, sourceType = input.sourceType.name, notifKey = input.notifKey,
            rawHash = input.rawHash, packageName = input.packageName,
            rawTitle = input.rawTitle, rawContent = input.rawContent,
            postTime = input.postTime, capturedAt = input.capturedAt,
            decision = "IGNORE", linkedTxId = null
        )
        val rawId = rawDao.insert(initialRaw)

        val dupCount = if (isNotification) 0 else rawDao.countSameHashInWindow(input.rawHash, t - 3_000L, t, rawId)
        val dupLinkedTx = rawDao.findLinkedTxForHash(input.rawHash)

        val orderNoProbe = (input.csvOrderNo ?: input.preParsed?.orderNo ?: if (isNotification) parser.extractOrderNo(input.rawContent) else null)?.trim()?.takeIf { it.isNotEmpty() }
        val tomb = orderNoProbe?.let { tombDao.findByOrderNo(it) }
        val existingSameOrder = orderNoProbe?.let { txDao.getByOrderNoSync(it)?.toDomain() }

        // 候选预查窗口：[t - 8天, t + 15分钟]，覆盖所有合并与 7 天退款关联窗口
        val candEntities = txDao.getCandidatesSync(t - 8L * 86_400_000L, t + 900_000L)
        val candIds = candEntities.map { it.id }
        val srcRows = if (candIds.isNotEmpty()) rawDao.getSourceTypesForTxIds(candIds) else emptyList()
        val srcGroup: Map<Long, Set<SourceType>> = srcRows.groupBy({ it.linkedTxId }, { SourceType.fromName(it.sourceType) })
            .mapValues { (_, v) -> v.filterNotNull().toSet() }
        val candidates = candEntities.map { e -> e.toDomain(srcGroup[e.id] ?: emptySet()) }

        val refundTotals = txDao.getRefundTotalsByParent().associate { it.parentId to it.total }
        val settings = userPrefs.getSnapshot()
        val cats = catDao.getAllSync().map { it.toDomain() }
        val rules = ruleDao.getEnabledSync().map { it.toDomain() }

        val ctx = DedupContext(
            candidates = candidates,
            existingByOrderNo = if (orderNoProbe != null && existingSameOrder != null) mapOf(orderNoProbe to existingSameOrder) else emptyMap(),
            duplicateContentHashesInWindow = dupCount,
            duplicateLinkedTxId = dupLinkedTx,
            sameKeyContentHashes24h = sameKeyHashes,
            tombstoneHit = tomb != null,
            tombstoneTargetTxId = tomb?.targetTxId,
            refundTotalsByParent = refundTotals,
            matchedTxIdsInBatch = batchMatchedIds ?: mutableSetOf(),
            categories = cats,
            rules = rules,
            internalKeywords = parser.internalKeywords,
            salaryEnabled = settings.paydayEnabled,
            salaryAutoDetect = settings.salaryAutoDetectEnabled,
            salaryKeywords = settings.salaryKeywords,
            salaryMinCents = settings.salaryMinAmountCents
        )

        return when (val r = DedupEngine.evaluate(input, ctx, parser)) {
            is DedupResult.Ignore -> {
                rawDao.updateDecision(rawId, "IGNORE", r.linkedTxId)
                IngestResult("IGNORE", rawId, r.linkedTxId, r.reason)
            }
            is DedupResult.Unparsed -> {
                rawDao.updateDecision(rawId, "UNPARSED", null)
                IngestResult("UNPARSED", rawId, null, r.reason)
            }
            is DedupResult.Create -> {
                val savedModel = r.tx.copy(id = 0L, createdAt = System.currentTimeMillis(), updatedAt = System.currentTimeMillis())
                val newId = txDao.insert(savedModel.toEntity())
                val full = savedModel.copy(id = newId)
                rawDao.updateDecision(rawId, "NEW", newId)
                IngestResult("NEW", rawId, newId, "NEW", full)
            }
            is DedupResult.Merge -> {
                val current = txDao.getByIdSync(r.targetId)
                val targetDomain = current?.toDomain() ?: r.updatedTx
                // 只合并目标仍存在的字段更新（重读以保留最新备注等）
                val finalModel = r.updatedTx.copy(
                    note = targetDomain.note.ifBlank { r.updatedTx.note },
                    mergedSourceTypes = targetDomain.mergedSourceTypes + r.updatedTx.mergedSourceTypes,
                    id = r.targetId
                )
                txDao.update(finalModel.toEntity())
                rawDao.updateDecision(rawId, "MERGE", r.targetId)
                IngestResult("MERGE", rawId, r.targetId, "MERGE:${r.filledFields.joinToString(",")}", finalModel)
            }
        }
    }

    // ---------------- CSV 导入与预览 ----------------

    suspend fun previewCsv(bytes: ByteArray): CsvPreview {
        val parsed = try {
            CsvBillParser.parse(bytes)
        } catch (e: CsvFormatException) {
            throw e
        }
        return mutex.withLock {
            try {
                db.withTransaction {
                    val stats = runCsvImportInTx(parsed)
                    throw PreviewRollback(stats) // 触发回滚，不留任何数据痕迹
                }
                error("unreachable")
            } catch (p: PreviewRollback) {
                p.stats.copy(encodingName = parsed.encodingName, channelLabel = if (parsed.channel == Channel.WECHAT) "微信账单" else "支付宝账单", fileRowCount = parsed.rows.size, malformedCount = parsed.skippedMalformedCount)
            }
        }
    }

    private class PreviewRollback(val stats: CsvPreview) : RuntimeException()

    suspend fun confirmImportCsv(bytes: ByteArray): CsvPreview {
        val parsed = CsvBillParser.parse(bytes)
        val stats = mutex.withLock {
            db.withTransaction { runCsvImportInTx(parsed) }
        }
        userPrefs.setLastCsvImportAt(System.currentTimeMillis())
        checkBudgetAlerts()
        return stats.copy(
            encodingName = parsed.encodingName,
            channelLabel = if (parsed.channel == Channel.WECHAT) "微信账单" else "支付宝账单",
            fileRowCount = parsed.rows.size,
            malformedCount = parsed.skippedMalformedCount
        )
    }

    private suspend fun runCsvImportInTx(parsed: CsvParseOutcome): CsvPreview {
        val batchMatched = mutableSetOf<Long>()
        var newCount = 0
        var mergeCount = 0
        var dupCount = 0
        var filtered = 0
        var tombSkip = 0
        val now = System.currentTimeMillis()

        for (row in parsed.rows) {
            if (row.isClosed) { filtered++; continue }
            val inputs = CsvInputMapper.toInputs(row, now)
            for (inp in inputs) {
                val r = ingestInTx(inp, batchMatched)
                when (r.decision) {
                    "NEW" -> if (r.txModel?.type == TxType.EXCLUDED || row.isInternal) filtered++ else newCount++
                    "MERGE" -> mergeCount++
                    "IGNORE" -> {
                        if (r.reason == "TOMBSTONE") tombSkip++ else dupCount++
                    }
                    "UNPARSED" -> newCount++
                }
            }
        }
        return CsvPreview(parsed.encodingName, "", 0, newCount, mergeCount, dupCount, filtered, tombSkip, 0)
    }

    // ---------------- 手动编辑与纠错 ----------------

    suspend fun updateCategoryAndLearn(txId: Long, categoryId: Long) {
        mutex.withLock {
            db.withTransaction {
                val cur = txDao.getByIdSync(txId) ?: return@withTransaction
                txDao.update(
                    cur.copy(
                        categoryId = categoryId, status = "CONFIRMED", confidence = "HIGH",
                        userEdited = true, updatedAt = System.currentTimeMillis()
                    )
                )
                val core = ClassifyEngine.merchantCore(cur.merchant)
                if (core.isNotBlank()) {
                    val exist = ruleDao.findUserByPattern(core)
                    if (exist != null) {
                        ruleDao.update(exist.copy(categoryId = categoryId, enabled = true, priority = 100, hitCount = exist.hitCount + 1))
                    } else {
                        ruleDao.insert(
                            CategoryRuleEntity(
                                id = 0L, matchType = "CONTAINS", pattern = core, categoryId = categoryId,
                                priority = 100, source = "USER", enabled = true, hitCount = 1
                            )
                        )
                    }
                }
            }
        }
        checkBudgetAlerts()
    }

    suspend fun updateTxFields(
        txId: Long, amountCents: Long?, merchant: String?, categoryId: Long?,
        occurredAt: Long?, payMethod: String?, note: String?, type: TxType?
    ) {
        mutex.withLock {
            db.withTransaction {
                val cur = txDao.getByIdSync(txId) ?: return@withTransaction
                txDao.update(
                    cur.copy(
                        amountCents = amountCents ?: cur.amountCents,
                        merchant = merchant ?: cur.merchant,
                        categoryId = categoryId ?: cur.categoryId,
                        occurredAt = occurredAt ?: cur.occurredAt,
                        payMethod = payMethod ?: cur.payMethod,
                        note = note ?: cur.note,
                        type = type?.name ?: cur.type,
                        isPendingRefund = if (type == TxType.INCOME && cur.isPendingRefund && type != null) cur.isPendingRefund else cur.isPendingRefund,
                        userEdited = true,
                        status = "CONFIRMED",
                        confidence = "HIGH",
                        updatedAt = System.currentTimeMillis()
                    )
                )
            }
        }
        checkBudgetAlerts()
    }

    suspend fun markExcluded(txId: Long) {
        mutex.withLock {
            val cur = txDao.getByIdSync(txId) ?: return
            txDao.update(ManualOps.markExcluded(cur.toDomain(), System.currentTimeMillis()).toEntity())
        }
        checkBudgetAlerts()
    }

    suspend fun restoreIncluded(txId: Long) {
        mutex.withLock {
            val cur = txDao.getByIdSync(txId) ?: return
            val defaultCat = catDao.getAllSync().firstOrNull { it.type == "EXPENSE" && it.name == "其他支出" }?.id ?: 1L
            txDao.update(ManualOps.restoreIncluded(cur.toDomain(), defaultCat, System.currentTimeMillis()).toEntity())
        }
        checkBudgetAlerts()
    }

    suspend fun deleteTransaction(txId: Long) {
        mutex.withLock {
            db.withTransaction {
                val cur = txDao.getByIdSync(txId) ?: return@withTransaction
                val now = System.currentTimeMillis()
                if (!cur.orderNo.isNullOrBlank()) {
                    tombDao.insert(ManualOps.tombstoneFor(cur.orderNo, "DELETED", null, now).toEntity())
                }
                // 把关联到这笔支出的退款转为待确认退款，避免悬空
                val linkedRefunds = txDao.getCandidatesSync(Long.MIN_VALUE / 2, Long.MAX_VALUE / 2).filter { it.refundOfTxId == txId }
                for (ref in linkedRefunds) {
                    txDao.update(ref.copy(refundOfTxId = null, isPendingRefund = true, status = "PENDING", updatedAt = now))
                }
                rawDao.detachFromTx(txId)
                txDao.deleteById(txId)
            }
        }
        checkBudgetAlerts()
    }

    suspend fun ignoreUnparsed(rawEventId: Long) {
        mutex.withLock {
            db.withTransaction {
                val cur = rawDao.getByIdSync(rawEventId) ?: return@withTransaction
                tombDao.insert(ManualOps.tombstoneFor(null, "USER_IGNORED", null, System.currentTimeMillis()).toEntity())
                rawDao.updateDecision(rawEventId, "IGNORE", null)
            }
        }
    }

    suspend fun manualResolveUnparsed(rawEventId: Long, amountCents: Long, merchant: String, type: TxType, categoryId: Long) {
        require(amountCents > 0L)
        mutex.withLock {
            db.withTransaction {
                val raw = rawDao.getByIdSync(rawEventId) ?: return@withTransaction
                val now = System.currentTimeMillis()
                val ch = when (raw.sourceType) {
                    "WECHAT_NOTIF", "CSV_WECHAT" -> Channel.WECHAT
                    "ALIPAY_NOTIF", "CSV_ALIPAY" -> Channel.ALIPAY
                    "BANK_SMS" -> Channel.BANK
                    else -> Channel.MANUAL
                }
                val tx = TxModel(
                    amountCents = amountCents, type = type, categoryId = categoryId, merchant = merchant,
                    channel = ch, occurredAt = raw.postTime ?: raw.capturedAt, orderNo = null,
                    userEdited = true, createdAt = now, updatedAt = now
                )
                val newId = txDao.insert(tx.toEntity())
                rawDao.updateDecision(rawEventId, "NEW", newId)
            }
        }
        checkBudgetAlerts()
    }

    suspend fun linkRefundToExpense(refundTxId: Long, parentExpenseId: Long) {
        mutex.withLock {
            db.withTransaction {
                val refund = txDao.getByIdSync(refundTxId) ?: return@withTransaction
                val parent = txDao.getByIdSync(parentExpenseId) ?: return@withTransaction
                txDao.update(
                    refund.copy(
                        type = "INCOME", refundOfTxId = parentExpenseId, isPendingRefund = false,
                        categoryId = parent.categoryId, status = "CONFIRMED", confidence = "HIGH",
                        userEdited = true, note = "退款冲抵", updatedAt = System.currentTimeMillis()
                    )
                )
            }
        }
        checkBudgetAlerts()
    }

    suspend fun mergeTransactions(keepId: Long, absorbId: Long) {
        require(keepId != absorbId)
        mutex.withLock {
            db.withTransaction {
                val keep = txDao.getByIdSync(keepId) ?: return@withTransaction
                val absorb = txDao.getByIdSync(absorbId) ?: return@withTransaction
                val r = ManualOps.mergeTwo(keep.toDomain(), absorb.toDomain(), System.currentTimeMillis())
                // 关联原始事件改挂到 keep
                rawDao.reassignLinkedTx(absorbId, keepId)
                // 指向 absorb 的退款重定向到 keep
                val linkedRefunds = txDao.getCandidatesSync(Long.MIN_VALUE / 2, Long.MAX_VALUE / 2).filter { it.refundOfTxId == absorbId }
                for (ref in linkedRefunds) {
                    txDao.update(ref.copy(refundOfTxId = keepId, updatedAt = System.currentTimeMillis()))
                }
                txDao.update(r.keepUpdated.copy(id = keepId).toEntity())
                if (r.tombstoneOrderNo != null) {
                    tombDao.insert(ManualOps.tombstoneFor(r.tombstoneOrderNo, "MERGED_AWAY", keepId, System.currentTimeMillis()).toEntity())
                }
                txDao.deleteById(absorbId)
            }
        }
        checkBudgetAlerts()
    }

    suspend fun splitMergedTransaction(txId: Long): Int {
        var createdCount = 0
        mutex.withLock {
            db.withTransaction {
                val cur = txDao.getByIdSync(txId) ?: return@withTransaction
                val raws = rawDao.getByTxIdSync(txId)
                if (raws.size < 2) return@withTransaction
                val now = System.currentTimeMillis()

                // 按来源类别分组（平台通知、银行短信、CSV/其它）
                fun groupKey(e: RawEventEntity): String = when {
                    e.sourceType == "BANK_SMS" -> "BANK"
                    e.sourceType.startsWith("CSV_") -> "CSV"
                    else -> "NOTIF"
                }
                val groups = raws.groupBy { groupKey(it) }
                if (groups.size < 2) return@withTransaction

                val curDomain = cur.toDomain()
                val mainGroup = groups["NOTIF"] ?: groups.values.first()
                txDao.update(cur.copy(manualLocked = true, userEdited = true, updatedAt = now))
                // 只把非主组的 raw_events 移出去建新单
                for ((key, groupRaws) in groups) {
                    if (groupRaws.map { it.id }.toSet() == mainGroup.map { it.id }.toSet()) continue
                    val orderNoForNew = if (key == "CSV") cur.orderNo else null
                    val newTx = TxModel(
                        amountCents = curDomain.amountCents, type = curDomain.type, categoryId = curDomain.categoryId,
                        merchant = curDomain.merchant, channel = curDomain.channel,
                        payMethod = if (key == "BANK") cur.payMethod else cur.payMethod,
                        occurredAt = groupRaws.minOfOrNull { it.postTime ?: it.capturedAt } ?: cur.occurredAt,
                        orderNo = orderNoForNew, userEdited = true, manualLocked = true,
                        createdAt = now, updatedAt = now,
                        mergedSourceTypes = groupRaws.mapNotNull { SourceType.fromName(it.sourceType) }.toSet()
                    )
                    val newId = txDao.insert(newTx.toEntity())
                    for (re in groupRaws) rawDao.updateDecision(re.id, "MERGE", newId)
                    createdCount++
                }
                // 若原单无单号但有 CSV 组分出去的单号，原单不再持有该单号（保持上面 newTx 只 CSV 拿 order_no）
                if (cur.orderNo != null) {
                    val csvGroup = groups["CSV"]
                    if (csvGroup != null && mainGroup.none { it.sourceType.startsWith("CSV_") }) {
                        txDao.update(cur.copy(orderNo = null, manualLocked = true, userEdited = true, updatedAt = now))
                    }
                }
            }
        }
        checkBudgetAlerts()
        return createdCount
    }

    suspend fun addManualTx(amountCents: Long, type: TxType, merchant: String, categoryId: Long?, occurredAt: Long, note: String = ""): Long {
        require(amountCents > 0L)
        val now = System.currentTimeMillis()
        val id = mutex.withLock {
            db.withTransaction {
                txDao.insert(
                    TxModel(
                        amountCents = amountCents, type = type, categoryId = categoryId,
                        merchant = merchant.ifBlank { "手动记账" }, channel = Channel.MANUAL,
                        occurredAt = occurredAt, note = note, createdAt = now, updatedAt = now
                    ).toEntity()
                )
            }
        }
        checkBudgetAlerts()
        return id
    }

    suspend fun removeTombstone(id: Long) { tombDao.deleteById(id) }

    // ---------------- 分类规则与预算管理 ----------------

    suspend fun saveRule(rule: CategoryRuleModel) {
        mutex.withLock {
            if (rule.id == 0L) ruleDao.insert(rule.toEntity().copy(id = 0L)) else ruleDao.update(rule.toEntity())
        }
    }

    suspend fun deleteRule(id: Long) { ruleDao.deleteById(id) }

    suspend fun resetSystemRules() {
        mutex.withLock {
            db.withTransaction {
                ruleDao.deleteSystemRules()
                val json = context.assets.open("system_categories.json").bufferedReader(Charsets.UTF_8).use { it.readText() }
                val cats = catDao.getAllSync()
                val byName = cats.associateBy { it.name }
                val wordsByName = DefaultDataLoader.wordGroups(json).toMap()
                val list = mutableListOf<CategoryRuleEntity>()
                for ((name, words) in wordsByName) {
                    val catId = byName[name]?.id ?: continue
                    list.addAll(DefaultDataLoader.buildRulesForCategory(catId, words))
                }
                if (list.isNotEmpty()) ruleDao.insertAllReplace(list)
            }
        }
    }

    suspend fun upsertBudget(scope: String, categoryId: Long?, amountCents: Long, alert80: Boolean? = null, alert100: Boolean? = null) {
        mutex.withLock {
            val existing = if (scope == "TOTAL") budgetDao.getTotalSync() else categoryId?.let { budgetDao.getByCategorySync(it) }
            if (existing != null) {
                budgetDao.upsert(
                    existing.copy(
                        amountCents = amountCents,
                        alert80Enabled = alert80 ?: existing.alert80Enabled,
                        alert100Enabled = alert100 ?: existing.alert100Enabled
                    )
                )
            } else {
                budgetDao.upsert(
                    BudgetEntity(
                        id = 0L, scope = scope, categoryId = if (scope == "TOTAL") null else categoryId,
                        amountCents = amountCents, alert80Enabled = alert80 ?: true, alert100Enabled = alert100 ?: true
                    )
                )
            }
        }
        checkBudgetAlerts()
    }

    suspend fun updateBudgetAlertFlags(budgetId: Long, alert80: Boolean, alert100: Boolean) {
        mutex.withLock {
            val all = budgetDao.getAllSync()
            val target = all.firstOrNull { it.id == budgetId } ?: return
            budgetDao.upsert(target.copy(alert80Enabled = alert80, alert100Enabled = alert100))
        }
        checkBudgetAlerts()
    }

    suspend fun deleteBudget(id: Long) { budgetDao.deleteById(id) }

    // ---------------- 预算提醒 ----------------

    suspend fun checkBudgetAlerts() {
        val toSend = mutex.withLock {
            val settings = userPrefs.getSnapshot()
            val window = CycleCalculator.windowFor(settings.paydayEnabled, settings.paydayDay, System.currentTimeMillis())
            val alerts = mutableListOf<AlertToSend>()
            db.withTransaction {
                val txs = txDao.getInRangeSync(window.startMs, window.endMsExclusive).map { it.toDomain() }
                val summary = StatsEngine.summary(txs, settings.paydayEnabled)
                val budgets = budgetDao.getAllSync()
                val cats = catDao.getAllSync().associateBy { it.id }

                for (b in budgets) {
                    val spent = if (b.scope == "TOTAL") summary.netExpenseCents
                    else b.categoryId?.let { StatsEngine.categoryNetExpense(txs, it) } ?: 0L
                    val upd = BudgetEngine.evaluateAlerts(b.toDomain(), spent, window.cycleKey)
                    if (upd.updatedBudget != b.toDomain()) {
                        budgetDao.upsert(upd.updatedBudget.toEntity())
                    }
                    val label = if (b.scope == "TOTAL") "总预算" else "${cats[b.categoryId]?.name ?: "分类"}预算"
                    when (upd.alertToSend) {
                        "80" -> alerts.add(AlertToSend("预算提醒 · $label 已用 80%", "本账期已用 ¥${MoneyUtils.centsToPlainYuan(spent)} / ¥${MoneyUtils.centsToPlainYuan(b.amountCents)}，悠着点喵～", false))
                        "100" -> {
                            val over = (spent - b.amountCents).coerceAtLeast(0L)
                            alerts.add(AlertToSend("预算超支 · $label", "已超出预算 ¥${MoneyUtils.centsToPlainYuan(over)}（已用 ¥${MoneyUtils.centsToPlainYuan(spent)}）", true))
                        }
                    }
                }
            }
            alerts
        }
        for (a in toSend) onBudgetAlertForNotify?.invoke(a)
    }

    // ---------------- 备份、恢复与导出 ----------------

    suspend fun buildEncryptedBackup(password: CharArray): ByteArray {
        val snapshot = mutex.withLock {
            db.withTransaction {
                LedgerSnapshot(
                    categories = catDao.getAllSync().map { it.toDomain() },
                    rules = ruleDao.getAllSync().map { it.toDomain() },
                    budgets = budgetDao.getAllSync().map { it.toDomain() },
                    transactions = txDao.getAllSync().map { it.toDomain() },
                    rawEvents = rawDao.getAllSync().map { it.toDomain() },
                    tombstones = tombDao.getAllSync().map { it.toDomain() },
                    settings = userPrefs.getBackupSettingsMap()
                )
            }
        }
        val json = BackupSnapshotCodec.encode(snapshot)
        return BackupCrypto.encrypt(json, password)
    }

    suspend fun previewDecryptBackup(bytes: ByteArray, password: CharArray): LedgerSnapshot {
        val text = BackupCrypto.decrypt(bytes, password)
        return BackupSnapshotCodec.decode(text)
    }

    suspend fun applyRestoreBackup(snapshot: LedgerSnapshot) {
        mutex.withLock {
            db.withTransaction {
                // 按外键安全顺序清表
                tombDao.clearAll()
                rawDao.clearAll()
                txDao.clearAll()
                budgetDao.clearAll()
                ruleDao.clearAll()
                catDao.clearAll()

                catDao.insertAll(snapshot.categories.map { it.toEntity() })
                ruleDao.insertAllReplace(snapshot.rules.map { it.toEntity() })
                budgetDao.insertAllReplace(snapshot.budgets.map { it.toEntity() })
                txDao.insertAllReplace(snapshot.transactions.map { it.toEntity() })
                rawDao.insertAllReplace(snapshot.rawEvents.map { it.toEntity() })
                tombDao.insertAllReplace(snapshot.tombstones.map { it.toEntity() })
            }
        }
        userPrefs.applyBackupSettingsMap(snapshot.settings)
        // 银行短信开关若从备份恢复为开启，需要通知上层同步组件启用状态（由 UI 层检查处理）
        checkBudgetAlerts()
    }

    suspend fun buildExportCsv(): String {
        val txs = txDao.getAllSync().map { it.toDomain() }
        val cats = catDao.getAllSync().map { it.toDomain() }
        return CsvExportUtils.buildStandardCsv(txs, cats)
    }

    suspend fun getRecentExpenses(limit: Int = 100): List<TxModel> =
        txDao.getRecentExpenses(limit).map { it.toDomain() }

    suspend fun getSummaryInWindow(w: CycleWindow, paydayEnabled: Boolean): com.mochi.ledger.domain.stats.LedgerSummary =
        StatsEngine.summary(txDao.getInRangeSync(w.startMs, w.endMsExclusive).map { it.toDomain() }, paydayEnabled)

    suspend fun getTxByIdOnce(txId: Long): TxModel? = txDao.getByIdSync(txId)?.toDomain()

    suspend fun getRawEventsForTxOnce(txId: Long): List<RawEventModel> = rawDao.getByTxIdSync(txId).map { it.toDomain() }

    suspend fun getGoldenCandidates(limit: Int = 200): List<RawEventModel> =
        rawDao.getAllSync().takeLast(limit).reversed().map { it.toDomain() }

}
