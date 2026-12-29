package com.mochi.ledger

import com.mochi.ledger.domain.dedup.DedupContext
import com.mochi.ledger.domain.dedup.DedupEngine
import com.mochi.ledger.domain.dedup.DedupResult
import com.mochi.ledger.domain.dedup.IngestInput
import com.mochi.ledger.domain.model.*
import com.mochi.ledger.parser.CsvInputMapper
import com.mochi.ledger.parser.CsvRow
import com.mochi.ledger.parser.InternalKeywords
import com.mochi.ledger.parser.NotificationParser
import org.json.JSONObject
import java.io.File

object TestHarness {
    private const val ASSETS = "src/main/assets"

    fun loadParser(): NotificationParser {
        val rules = File("$ASSETS/parser_rules.json").readText(Charsets.UTF_8)
        val ik = InternalKeywords.fromJson(File("$ASSETS/internal_keywords.json").readText(Charsets.UTF_8))
        return NotificationParser(rules, ik)
    }

    fun loadCategoriesAndRules(): Pair<List<CategoryModel>, List<CategoryRuleModel>> {
        val text = File("$ASSETS/system_categories.json").readText(Charsets.UTF_8)
        val root = JSONObject(text)
        val cats = mutableListOf<CategoryModel>()
        val rules = mutableListOf<CategoryRuleModel>()
        var nextCatId = 1L
        var nextRuleId = 1L

        fun parseGroup(arrName: String, type: TxType) {
            val arr = root.getJSONArray(arrName)
            for (i in 0 until arr.length()) {
                val o = arr.getJSONObject(i)
                val cid = nextCatId++
                cats.add(
                    CategoryModel(
                        id = cid, name = o.getString("name"), type = type,
                        icon = o.getString("icon"), color = o.getString("color"), sortOrder = cid.toInt()
                    )
                )
                val words = o.getJSONArray("words")
                for (w in 0 until words.length()) {
                    rules.add(
                        CategoryRuleModel(
                            id = nextRuleId++, matchType = "CONTAINS", pattern = words.getString(w),
                            categoryId = cid, priority = 10, source = "SYSTEM", enabled = true
                        )
                    )
                }
            }
        }
        parseGroup("expense_categories", TxType.EXPENSE)
        parseGroup("income_categories", TxType.INCOME)
        return cats to rules
    }

    enum class Action { NEW, MERGE, IGNORE, UNPARSED }

    data class IngestOutcome(val action: Action, val txId: Long?, val reason: String, val csvIndex: Int = 0)

    /** 内存串行账本模拟器：与真实 LedgerRepository 一样，先查上下文再调纯引擎，最后把结果应用回内存状态 */
    class SimulatedLedger(
        val parser: NotificationParser = loadParser(),
        val categories: List<CategoryModel> = loadCategoriesAndRules().first,
        val baseRules: List<CategoryRuleModel> = loadCategoriesAndRules().second
    ) {
        val txs = mutableListOf<TxModel>()
        val rawEvents = mutableListOf<RawEventModel>()
        val tombstones = mutableListOf<TombstoneModel>()
        val rules = baseRules.toMutableList()

        var salaryEnabled = false
        var salaryKeywords: Set<String> = setOf("工资", "薪资", "代发", "薪酬")
        var salaryMinCents: Long = 0L

        private var nextTxId = 1L
        private var nextRawId = 1L
        private var nextRuleId = (rules.maxOfOrNull { it.id } ?: 0L) + 1L

        private val batchMatchedIds = mutableSetOf<Long>()

        fun beginCsvBatch() {
            batchMatchedIds.clear()
        }

        fun ingest(input: IngestInput, batchMode: Boolean = false): IngestOutcome {
            val rawHash = input.rawHash
            val t = input.capturedAt

            val dupCount = if (!input.sourceType.isCsv && input.sourceType != SourceType.MANUAL) {
                rawEvents.count { it.rawHash == rawHash && it.capturedAt in (t - 3_000L)..t }
            } else 0

            val sameKeyHashes = input.notifKey?.let { key ->
                rawEvents.filter { it.notifKey == key && it.capturedAt >= t - 86_400_000L }.map { it.rawHash }.toSet()
            } ?: emptySet()

            val orderNo = input.csvOrderNo ?: input.preParsed?.orderNo
            val tomb = orderNo?.let { no -> tombstones.firstOrNull { it.orderNo == no } }
            val tombHit = tomb != null

            val refundTotals = txs.filter { it.refundOfTxId != null }
                .groupBy { it.refundOfTxId!! }
                .mapValues { (_, list) -> list.sumOf { it.amountCents } }

            val linkedRaw = rawEvents.mapNotNull { e -> e.linkedTxId?.let { it to e } }.groupBy({ it.first }, { it.second })
            val pkgByTxId = linkedRaw.mapValues { (_, list) ->
                list.map { it.packageName }.filter { it.isNotBlank() }.toSet()
            }
            val hintByTxId = buildMap<Long, Channel?> {
                for (tx in txs) {
                    val bankText = linkedRaw[tx.id]
                        ?.filter { it.sourceType == SourceType.BANK_SMS }
                        ?.joinToString(" ") { "${it.rawTitle} ${it.rawContent}" }
                        .orEmpty()
                    val hint = DedupEngine.detectBankPlatformHint(bankText)
                        ?: if (tx.channel == Channel.BANK) DedupEngine.detectBankPlatformHint(tx.merchant) else null
                    if (hint != null) put(tx.id, hint)
                }
            }

            val ctx = DedupContext(
                candidates = txs.toList(),
                existingByOrderNo = txs.filter { it.orderNo != null }.associateBy { it.orderNo!! },
                duplicateContentHashesInWindow = dupCount,
                duplicateLinkedTxId = rawEvents.lastOrNull { it.rawHash == rawHash && it.linkedTxId != null }?.linkedTxId,
                sameKeyContentHashes24h = sameKeyHashes,
                tombstoneHit = tombHit,
                tombstoneTargetTxId = tomb?.targetTxId,
                refundTotalsByParent = refundTotals,
                matchedTxIdsInBatch = if (batchMode) batchMatchedIds else mutableSetOf(),
                categories = categories,
                rules = rules.toList(),
                internalKeywords = parser.internalKeywords,
                salaryEnabled = salaryEnabled,
                salaryAutoDetect = true,
                salaryKeywords = salaryKeywords,
                salaryMinCents = salaryMinCents,
                candidatePackagesByTxId = pkgByTxId,
                candidatePlatformHintsByTxId = hintByTxId
            )

            val result = DedupEngine.evaluate(input, ctx, parser)
            return when (result) {
                is DedupResult.Ignore -> {
                    rawEvents.add(
                        RawEventModel(
                            id = nextRawId++, sourceType = input.sourceType, notifKey = input.notifKey,
                            rawHash = rawHash, packageName = input.packageName, rawTitle = input.rawTitle,
                            rawContent = input.rawContent, postTime = input.postTime, capturedAt = t,
                            decision = "IGNORE", linkedTxId = result.linkedTxId
                        )
                    )
                    IngestOutcome(Action.IGNORE, result.linkedTxId, result.reason)
                }
                is DedupResult.Unparsed -> {
                    rawEvents.add(
                        RawEventModel(
                            id = nextRawId++, sourceType = input.sourceType, notifKey = input.notifKey,
                            rawHash = rawHash, packageName = input.packageName, rawTitle = input.rawTitle,
                            rawContent = input.rawContent, postTime = input.postTime, capturedAt = t,
                            decision = "UNPARSED", linkedTxId = null
                        )
                    )
                    IngestOutcome(Action.UNPARSED, null, result.reason)
                }
                is DedupResult.Create -> {
                    val id = nextTxId++
                    val saved = result.tx.copy(id = id)
                    txs.add(saved)
                    rawEvents.add(
                        RawEventModel(
                            id = nextRawId++, sourceType = input.sourceType, notifKey = input.notifKey,
                            rawHash = rawHash, packageName = input.packageName, rawTitle = input.rawTitle,
                            rawContent = input.rawContent, postTime = input.postTime, capturedAt = t,
                            decision = "NEW", linkedTxId = id
                        )
                    )
                    IngestOutcome(Action.NEW, id, "NEW")
                }
                is DedupResult.Merge -> {
                    val idx = txs.indexOfFirst { it.id == result.targetId }
                    check(idx >= 0) { "Merge target not found: ${result.targetId}" }
                    txs[idx] = result.updatedTx.copy(id = result.targetId)
                    rawEvents.add(
                        RawEventModel(
                            id = nextRawId++, sourceType = input.sourceType, notifKey = input.notifKey,
                            rawHash = rawHash, packageName = input.packageName, rawTitle = input.rawTitle,
                            rawContent = input.rawContent, postTime = input.postTime, capturedAt = t,
                            decision = "MERGE", linkedTxId = result.targetId
                        )
                    )
                    IngestOutcome(Action.MERGE, result.targetId, "MERGE:${result.filledFields.joinToString(",")}")
                }
            }
        }

        fun importCsvRows(rows: List<CsvRow>): Map<String, Int> {
            beginCsvBatch()
            var newCount = 0
            var mergeCount = 0
            var dupCount = 0
            var tombSkip = 0
            var closedOrFiltered = 0
            var idx = 0
            for (row in rows) {
                val effectiveRows = if (row.isClosed) emptyList() else listOf(row)
                if (row.isClosed) closedOrFiltered++
                for (r in effectiveRows) {
                    val inputs = CsvInputMapper.toInputs(r, System.currentTimeMillis() + idx)
                    for (inp in inputs) {
                        val out = ingest(inp, batchMode = true)
                        when (out.action) {
                            Action.NEW -> if (r.isInternal) closedOrFiltered++ else newCount++
                            Action.MERGE -> mergeCount++
                            Action.IGNORE -> {
                                if (out.reason == "TOMBSTONE") tombSkip++ else dupCount++
                            }
                            Action.UNPARSED -> newCount++
                        }
                    }
                }
                idx++
            }
            return mapOf(
                "new" to newCount, "merge" to mergeCount, "dup" to dupCount,
                "tombstone" to tombSkip, "filtered" to closedOrFiltered
            )
        }

        fun learnUserRule(merchant: String, categoryId: Long): Long {
            val core = com.mochi.ledger.domain.classify.ClassifyEngine.merchantCore(merchant)
            val existingIdx = rules.indexOfFirst { it.source == "USER" && it.pattern.equals(core, ignoreCase = true) }
            return if (existingIdx >= 0) {
                val old = rules[existingIdx]
                rules[existingIdx] = old.copy(categoryId = categoryId, enabled = true, hitCount = old.hitCount + 1)
                old.id
            } else {
                val id = nextRuleId++
                rules.add(
                    CategoryRuleModel(
                        id = id, matchType = "CONTAINS", pattern = core, categoryId = categoryId,
                        priority = 100, source = "USER", enabled = true
                    )
                )
                id
            }
        }
    }

    fun input(
        pkg: String = "com.tencent.mm",
        title: String = "微信支付",
        content: String,
        at: Long,
        notifKey: String? = null,
        src: SourceType = if (pkg == "com.tencent.mm") SourceType.WECHAT_NOTIF
            else if (pkg == "com.eg.android.AlipayGphone") SourceType.ALIPAY_NOTIF
            else SourceType.BANK_SMS
    ) = IngestInput(
        sourceType = src,
        packageName = pkg,
        notifKey = notifKey,
        rawTitle = title,
        rawContent = content,
        capturedAt = at,
        postTime = at
    )
}
