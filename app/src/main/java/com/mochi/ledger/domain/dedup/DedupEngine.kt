package com.mochi.ledger.domain.dedup

import com.mochi.ledger.domain.classify.ClassifyEngine
import com.mochi.ledger.domain.model.CategoryModel
import com.mochi.ledger.domain.model.CategoryRuleModel
import com.mochi.ledger.domain.model.Channel
import com.mochi.ledger.domain.model.SourceType
import com.mochi.ledger.domain.model.TxConfidence
import com.mochi.ledger.domain.model.TxModel
import com.mochi.ledger.domain.model.TxStatus
import com.mochi.ledger.domain.model.TxType
import com.mochi.ledger.parser.InternalKeywords
import com.mochi.ledger.parser.NotificationParser
import com.mochi.ledger.parser.ParseResult
import com.mochi.ledger.parser.ParsedKind
import com.mochi.ledger.parser.ParsedTx
import java.security.MessageDigest
import kotlin.math.abs

data class IngestInput(
    val sourceType: SourceType,
    val packageName: String,
    val notifKey: String? = null,
    val rawTitle: String,
    val rawContent: String,
    val capturedAt: Long,
    val postTime: Long? = null,
    val preParsed: ParsedTx? = null,             // CSV 已结构化解析（不走正则）
    val csvIsInternal: Boolean = false,          // CSV 中性交易
    val csvOrderNo: String? = null,              // CSV 官方单号（不走通知正则提取）
    val explicitRefundParentOrderNo: String? = null, // 合成退款行指定原单单号（如支付宝 :REFUND）
    val rawHash: String = computeRawHash(packageName, rawTitle, rawContent),
    val forcePending: Boolean = false            // 截图 OCR 等低可信来源：新建的交易一律置为「待确认」，且不覆盖已有记录状态
) {
    companion object {
        fun computeRawHash(packageName: String, title: String, content: String): String {
            val norm = "${packageName}|${title.trim().replace(Regex("\\s+"), " ")}|${content.trim().replace(Regex("\\s+"), " ")}"
            val bytes = MessageDigest.getInstance("SHA-256").digest(norm.toByteArray(Charsets.UTF_8))
            return bytes.joinToString("") { "%02x".format(it) }
        }
    }
}

data class DedupContext(
    val candidates: List<TxModel>,                 // 窗口内候选交易（含 mergedSourceTypes 已关联来源）
    val existingByOrderNo: Map<String, TxModel>,    // 相关 order_no 已存在的记录（含本批刚落库的）
    val duplicateContentHashesInWindow: Int,       // [t-3000, t] 已落库相同 raw_hash 的其它行数
    val duplicateLinkedTxId: Long? = null,         // 重复内容已关联的 transactions.id（用于溯源）
    val sameKeyContentHashes24h: Set<String>,       // 同 notif_key 最近 24h 的 raw_hash 集合
    val tombstoneHit: Boolean = false,
    val tombstoneTargetTxId: Long? = null,
    val refundTotalsByParent: Map<Long, Long> = emptyMap(),
    val matchedTxIdsInBatch: MutableSet<Long> = mutableSetOf(), // CSV 单次导入严格 1:1 核销
    val categories: List<CategoryModel>,
    val rules: List<CategoryRuleModel>,
    val internalKeywords: InternalKeywords,
    val salaryEnabled: Boolean = false,
    val salaryAutoDetect: Boolean = true,
    val salaryKeywords: Set<String> = setOf("工资", "薪资", "代发", "薪酬"),
    val salaryMinCents: Long = 0L,
    val candidatePackagesByTxId: Map<Long, Set<String>> = emptyMap(),
    val candidatePlatformHintsByTxId: Map<Long, Channel?> = emptyMap()
)

sealed class DedupResult {
    data class Ignore(val reason: String, val linkedTxId: Long? = null) : DedupResult()
    data class Unparsed(val reason: String) : DedupResult()
    data class Create(val tx: TxModel) : DedupResult()
    data class Merge(val targetId: Long, val updatedTx: TxModel, val filledFields: List<String>) : DedupResult()
}

object DedupEngine {
    private const val L1_WINDOW_MS = 3_000L
    private const val RT_MERGE_WINDOW_MS = 300_000L
    private const val BANK_DUAL_SOURCE_WINDOW_MS = 120_000L
    private const val CSV_MERGE_WINDOW_MS = 600_000L
    private const val REFUND_LOOKBACK_MS = 30L * 24 * 3600 * 1000L

    private val GENERIC_MERCHANTS = setOf(
        "微信支付", "支付宝", "财付通", "商户", "消费", "扣款", "银联", "快捷支付", "银行", "微信交易", "支付宝交易", "银行卡交易",
        "掌上生活", "工银e生活", "买单吧", "动卡空间", "云闪付", "网联", "网联清算", "银联商务",
        "财付通快捷", "支付宝快捷", "第三方", "快捷", "特约商户", "移动支付", "网上支付", "手机银行", "网银"
    )
    private val BANK_SHORT_CODE_RE = Regex("^\\d{4,12}$")
    private val CARD_TAIL_RE = Regex("尾号\\s*(\\d{3,6})|[（(](\\d{4})[）)]")

    fun evaluate(input: IngestInput, ctx: DedupContext, parser: NotificationParser): DedupResult {
        // 1. 墓碑优先（防删除/合并/忽略后回潮）
        if (ctx.tombstoneHit) {
            return DedupResult.Ignore("TOMBSTONE", ctx.tombstoneTargetTxId)
        }

        // 2. L1 同 Key 重放防抖（仅实时通知与短信；CSV 明细按单号幂等，不拦同店同额真实两笔）
        val isRealtimeOrScreen = !input.sourceType.isCsv && input.sourceType != SourceType.MANUAL
        if (isRealtimeOrScreen) {
            if (input.notifKey != null && ctx.sameKeyContentHashes24h.contains(input.rawHash)) {
                return DedupResult.Ignore("DUPLICATE_NOTIF_KEY_24H", ctx.duplicateLinkedTxId)
            }
        }

        // 3. 解析
        val parsed: ParsedTx
        val csvKindOverride: ParsedKind?
        if (input.preParsed != null) {
            parsed = input.preParsed
            csvKindOverride = input.preParsed.kind
        } else {
            when (val r = parser.parse(input.packageName, input.rawTitle, input.rawContent, input.postTime, input.capturedAt)) {
                is ParseResult.Fail -> return DedupResult.Unparsed(r.reason)
                is ParseResult.Ok -> {
                    parsed = r.tx
                    csvKindOverride = r.tx.kind
                }
            }
        }

        val orderNo = cleanOrderNo(input.csvOrderNo ?: parsed.orderNo)

        // 4. order_no 精确幂等：命中即跳过（关联到已有记录 id），绝不重复新建或覆盖金额
        if (orderNo != null) {
            val existing = ctx.existingByOrderNo[orderNo]
            if (existing != null) {
                return DedupResult.Ignore("DUPLICATE_ORDER_NO", existing.id)
            }
        }

        // 4.5 L1 瞬时 3s 窗口防抖：若携带有明确且不同的 orderNo，或同渠道内无 3s 内的近时记录（如连刷两笔地铁/售货机但投递时间贴近），不误吞
        if (isRealtimeOrScreen && ctx.duplicateContentHashesInWindow > 0) {
            val hasDistinctOrderNo = orderNo != null && !ctx.existingByOrderNo.containsKey(orderNo)
            val defaultCh = input.sourceType.mainChannel()
            val hasRecentSameSourceTx = ctx.candidates.isEmpty() || ctx.candidates.any { c ->
                c.type != TxType.EXCLUDED &&
                    (c.channel == defaultCh || c.mergedSourceTypes.contains(input.sourceType)) &&
                    c.amountCents == parsed.amountCents &&
                    abs(c.occurredAt - parsed.occurredAt) <= L1_WINDOW_MS &&
                    (orderNo == null || c.orderNo == null || c.orderNo == orderNo)
            }
            if (!hasDistinctOrderNo && hasRecentSameSourceTx) {
                return DedupResult.Ignore("DUPLICATE_3S_WINDOW", ctx.duplicateLinkedTxId)
            }
        }

        // 5. L4 交易性质定性
        val searchText = "${input.rawTitle} ${input.rawContent} ${parsed.merchant.orEmpty()}"
        val isInternal = input.csvIsInternal || (input.preParsed == null && ctx.internalKeywords.isInternal(searchText)) ||
            (input.preParsed != null && ctx.internalKeywords.isInternal("${input.rawTitle} ${parsed.merchant.orEmpty()} ${input.noteSuffix()}"))

        val defaultChannel = input.sourceType.mainChannel()
        val merchant = normalizeDisplayMerchant(parsed.merchant, defaultChannel)
        val occurredAt = parsed.occurredAt

        val baseTx: TxModel
        when {
            isInternal -> {
                baseTx = TxModel(
                    amountCents = parsed.amountCents,
                    type = TxType.EXCLUDED,
                    categoryId = null,
                    merchant = merchant,
                    channel = defaultChannel,
                    payMethod = parsed.payMethod,
                    occurredAt = occurredAt,
                    orderNo = orderNo,
                    confidence = TxConfidence.HIGH,
                    status = TxStatus.CONFIRMED
                )
            }
            csvKindOverride == ParsedKind.REFUND || parsed.kind == ParsedKind.REFUND -> {
                baseTx = buildRefundTx(input, ctx, parsed, merchant, orderNo, defaultChannel)
            }
            csvKindOverride == ParsedKind.INCOME || parsed.kind == ParsedKind.INCOME -> {
                val isSalary = isSalaryIncome(input, searchText, parsed.amountCents, ctx)
                val catResult = if (isSalary) {
                    val salaryCat = ctx.categories.firstOrNull { it.type == TxType.INCOME && it.name == "工资薪资" }
                        ?: ctx.categories.firstOrNull { it.type == TxType.INCOME }
                    com.mochi.ledger.domain.classify.ClassifyResult(
                        salaryCat?.id ?: ctx.categories.first().id, "HIGH", "CONFIRMED", null
                    )
                } else {
                    ClassifyEngine.classify(merchant, TxType.INCOME, occurredAt, ctx.categories, ctx.rules, rawContext = input.rawContent)
                }
                baseTx = TxModel(
                    amountCents = parsed.amountCents,
                    type = TxType.INCOME,
                    isSalary = isSalary,
                    categoryId = catResult.categoryId,
                    merchant = merchant,
                    channel = defaultChannel,
                    payMethod = parsed.payMethod,
                    occurredAt = occurredAt,
                    orderNo = orderNo,
                    confidence = TxConfidence.valueOf(catResult.confidence),
                    status = TxStatus.valueOf(catResult.status)
                )
            }
            else -> {
                val catResult = ClassifyEngine.classify(merchant, TxType.EXPENSE, occurredAt, ctx.categories, ctx.rules, rawContext = input.rawContent)
                baseTx = TxModel(
                    amountCents = parsed.amountCents,
                    type = TxType.EXPENSE,
                    isSalary = false,
                    categoryId = catResult.categoryId,
                    merchant = merchant,
                    channel = defaultChannel,
                    payMethod = parsed.payMethod,
                    occurredAt = occurredAt,
                    orderNo = orderNo,
                    confidence = TxConfidence.valueOf(catResult.confidence),
                    status = TxStatus.valueOf(catResult.status)
                )
            }
        }

        // 统一为新建交易写入初始来源集合（入库与候选匹配都依赖该字段）
        val forced = if (input.forcePending) baseTx.copy(status = TxStatus.PENDING, confidence = TxConfidence.LOW) else baseTx
        val seededTx = forced.copy(mergedSourceTypes = setOf(input.sourceType))

        // 待确认退款不参与模糊自动合并（防止把不同退款或普通收入并到一起）
        if (seededTx.isPendingRefund) {
            return DedupResult.Create(seededTx)
        }

        // 6. L2 / L3 统一跨源候选匹配合并
        val candidates = matchingCandidates(seededTx, input.sourceType, input, ctx)
        if (!input.sourceType.isCsv && candidates.size > 1 && isGenericMerchant(seededTx.merchant) &&
            candidates.map { merchantCore(it.merchant) }.distinct().size > 1) {
            val exactPlatformMatches = if (input.sourceType == SourceType.BANK_SMS) {
                val hint = detectBankPlatformHint("${input.rawTitle} ${input.rawContent} ${seededTx.merchant}")
                if (hint != null) candidates.filter { it.channel == hint } else emptyList()
            } else {
                emptyList()
            }
            if (exactPlatformMatches.size != 1) {
                return DedupResult.Unparsed("AMBIGUOUS_SAME_AMOUNT")
            }
        }
        val matched = candidates.firstOrNull()
        return if (matched != null) {
            ctx.matchedTxIdsInBatch.add(matched.id)
            val (merged, filled) = buildMergedTx(matched, seededTx, input.sourceType)
            val updated = if ("merchant" in filled && !matched.userEdited && !input.forcePending &&
                matched.status == TxStatus.PENDING && matched.type == TxType.EXPENSE && !matched.isRefundOffset) {
                val cls = ClassifyEngine.classify(merged.merchant, merged.type, merged.occurredAt, ctx.categories, ctx.rules)
                if (cls.confidence == "HIGH") merged.copy(categoryId = cls.categoryId,
                    status = TxStatus.CONFIRMED, confidence = TxConfidence.HIGH) else merged
            } else merged
            DedupResult.Merge(matched.id, updated, filled)
        } else {
            DedupResult.Create(seededTx)
        }
    }

    private fun IngestInput.noteSuffix(): String = rawContent.take(300)

    private fun deriveParentOrderCandidates(explicitParentOrderNo: String?, refundOrderNo: String?): List<String> {
        val out = linkedSetOf<String>()
        cleanOrderNo(explicitParentOrderNo)?.let { out.add(it) }
        val rNo = cleanOrderNo(refundOrderNo) ?: return out.toList()
        for (suffix in listOf(":REFUND", "_REFUND", "-REFUND")) {
            if (rNo.endsWith(suffix, ignoreCase = true) && rNo.length > suffix.length) {
                out.add(rNo.dropLast(suffix.length))
            }
        }
        for (prefix in listOf("REFUND_", "REFUND-", "REFUND:", "RF_")) {
            if (rNo.startsWith(prefix, ignoreCase = true) && rNo.length > prefix.length) {
                out.add(rNo.drop(prefix.length))
            }
        }
        return out.toList()
    }

    private fun buildRefundTx(
        input: IngestInput,
        ctx: DedupContext,
        parsed: ParsedTx,
        merchant: String,
        orderNo: String?,
        defaultChannel: Channel
    ): TxModel {
        val amount = parsed.amountCents
        // 第一优先：明确指定原单单号或退款单号关联前缀/后缀推导出的原单单号（不受 30 天时间窗限制）
        val parentOrderCandidates = deriveParentOrderCandidates(input.explicitRefundParentOrderNo, orderNo)
        val explicitParent = parentOrderCandidates.firstNotNullOfOrNull { parentNo ->
            (ctx.existingByOrderNo[parentNo]?.takeIf { it.type == TxType.EXPENSE })
                ?: ctx.candidates.firstOrNull { it.orderNo == parentNo && it.type == TxType.EXPENSE }
        }
        val parent = if (explicitParent != null) {
            val refunded = ctx.refundTotalsByParent[explicitParent.id] ?: 0L
            if (explicitParent.amountCents - refunded >= amount) explicitParent else null
        } else if (input.explicitRefundParentOrderNo != null) {
            null
        } else {
            val refundMerchantIsGeneric = isGenericMerchant(merchant)
            ctx.candidates.filter { c ->
                val remaining = c.amountCents - (ctx.refundTotalsByParent[c.id] ?: 0L)
                c.type == TxType.EXPENSE &&
                    remaining >= amount &&
                    c.occurredAt in (parsed.occurredAt - REFUND_LOOKBACK_MS)..(parsed.occurredAt + 86_400_000L) &&
                    if (refundMerchantIsGeneric) {
                        // 退款通知未带商户名时，仅限同渠道原支出，避免把微信退款误关联到支付宝支出
                        c.channel == defaultChannel
                    } else {
                        !isGenericMerchant(c.merchant) && merchantCompatible(c.merchant, merchant)
                    }
            }.sortedWith(
                compareByDescending<TxModel> { it.channel == defaultChannel }
                    .thenByDescending {
                        !refundMerchantIsGeneric && !isGenericMerchant(it.merchant) &&
                            merchantCore(it.merchant) == merchantCore(merchant)
                    }
                    .thenByDescending {
                        val remaining = it.amountCents - (ctx.refundTotalsByParent[it.id] ?: 0L)
                        remaining == amount
                    }
                    .thenByDescending { it.amountCents == amount }
                    .thenBy { abs(it.occurredAt - parsed.occurredAt) }
            ).firstOrNull()
        }

        if (parent != null) {
            return TxModel(
                amountCents = amount,
                type = TxType.INCOME,
                refundOfTxId = parent.id,
                isPendingRefund = false,
                categoryId = parent.categoryId,
                merchant = parent.merchant,
                channel = defaultChannel,
                payMethod = parsed.payMethod,
                occurredAt = parsed.occurredAt,
                orderNo = orderNo,
                confidence = TxConfidence.HIGH,
                status = TxStatus.CONFIRMED,
                note = "退款冲抵"
            )
        } else {
            val otherIncome = ctx.categories.firstOrNull { it.type == TxType.INCOME && it.name == "其他收入" }
                ?: ctx.categories.firstOrNull { it.type == TxType.INCOME }
            return TxModel(
                amountCents = amount,
                type = TxType.INCOME,
                refundOfTxId = null,
                isPendingRefund = true,
                categoryId = otherIncome?.id,
                merchant = merchant,
                channel = defaultChannel,
                payMethod = parsed.payMethod,
                occurredAt = parsed.occurredAt,
                orderNo = orderNo,
                confidence = TxConfidence.LOW,
                status = TxStatus.PENDING,
                note = "待确认退款"
            )
        }
    }

    private fun isSalaryIncome(input: IngestInput, text: String, amountCents: Long, ctx: DedupContext): Boolean {
        if (!ctx.salaryEnabled || !ctx.salaryAutoDetect) return false
        if (amountCents < ctx.salaryMinCents) return false
        return ctx.salaryKeywords.any { it.isNotBlank() && text.contains(it, ignoreCase = true) }
    }

    fun isPseudoOrderNo(orderNo: String?): Boolean = orderNo?.startsWith("SCR_") == true

    fun detectBankPlatformHint(text: String?): Channel? {
        if (text.isNullOrBlank()) return null
        val hasWechat = text.contains("财付通") || text.contains("微信支付") ||
            text.contains("微信零钱") || text.contains("微信")
        val hasAlipay = text.contains("支付宝") || text.contains("蚂蚁") ||
            text.contains("花呗") || text.contains("网商")
        return when {
            hasWechat && hasAlipay -> null
            hasWechat -> Channel.WECHAT
            hasAlipay -> Channel.ALIPAY
            else -> null
        }
    }

    private fun extractCardTail(payMethod: String?): String? {
        if (payMethod.isNullOrBlank()) return null
        val m = CARD_TAIL_RE.find(payMethod) ?: return null
        return m.groupValues.drop(1).firstOrNull { it.isNotBlank() }
    }

    private fun bankCardTailsConflict(a: String?, b: String?): Boolean {
        val ta = extractCardTail(a) ?: return false
        val tb = extractCardTail(b) ?: return false
        return ta != tb
    }

    private fun isBankPlatformExcludedPair(
        c: TxModel,
        newTx: TxModel,
        isBankPlatformPair: Boolean,
        newIsBank: Boolean
    ): Boolean {
        if (!isBankPlatformPair) return false
        val bankType = if (newIsBank) newTx.type else c.type
        val platformType = if (newIsBank) c.type else newTx.type
        return platformType == TxType.EXCLUDED && (bankType == TxType.INCOME || bankType == TxType.EXPENSE)
    }

    private fun isBankDualSourceCandidate(
        c: TxModel,
        newTx: TxModel,
        src: SourceType,
        input: IngestInput,
        ctx: DedupContext,
        newBankHint: Channel?,
        timeDiffMs: Long
    ): Boolean {
        if (src != SourceType.BANK_SMS) return false
        if (c.channel != Channel.BANK) return false
        if (c.mergedSourceTypes != setOf(SourceType.BANK_SMS)) return false
        if (timeDiffMs > BANK_DUAL_SOURCE_WINDOW_MS) return false
        if (c.type != newTx.type) return false
        if (c.isRefundOffset != newTx.isRefundOffset || c.isPendingRefund || newTx.isPendingRefund) return false
        val candPkgs = ctx.candidatePackagesByTxId[c.id].orEmpty()
        if (candPkgs.isEmpty() || input.packageName.isBlank() || input.packageName in candPkgs) return false
        if (bankCardTailsConflict(c.payMethod, newTx.payMethod)) return false
        val candHint = ctx.candidatePlatformHintsByTxId[c.id] ?: detectBankPlatformHint(c.merchant)
        if (candHint != null && newBankHint != null && candHint != newBankHint) return false
        return (c.type == TxType.EXCLUDED && newTx.type == TxType.EXCLUDED) ||
            merchantCompatible(c.merchant, newTx.merchant)
    }

    private fun candidatePlatformChannel(c: TxModel): Channel? = when {
        c.channel == Channel.WECHAT || c.channel == Channel.ALIPAY -> c.channel
        c.mergedSourceTypes.any { it.mainChannel() == Channel.WECHAT } -> Channel.WECHAT
        c.mergedSourceTypes.any { it.mainChannel() == Channel.ALIPAY } -> Channel.ALIPAY
        else -> null
    }

    private fun matchingCandidates(
        newTx: TxModel,
        src: SourceType,
        input: IngestInput,
        ctx: DedupContext
    ): List<TxModel> {
        val window = if (src.isCsv) CSV_MERGE_WINDOW_MS else RT_MERGE_WINDOW_MS
        val newIsBank = src == SourceType.BANK_SMS
        val newPlatformCh = newTx.channel.takeIf { it == Channel.WECHAT || it == Channel.ALIPAY }
        val newBankHint = if (newIsBank) {
            detectBankPlatformHint("${input.rawTitle} ${input.rawContent} ${newTx.merchant}")
        } else {
            null
        }
        val newRealOrder = newTx.orderNo?.takeIf { !isPseudoOrderNo(it) }

        val list = ctx.candidates.filter { c ->
            if (c.id <= 0L || ctx.matchedTxIdsInBatch.contains(c.id) || c.manualLocked ||
                c.channel == Channel.MANUAL || src == SourceType.MANUAL
            ) return@filter false
            if (c.amountCents != newTx.amountCents) return@filter false
            if (newTx.isRefundOffset && c.refundOfTxId != newTx.refundOfTxId) return@filter false

            val cRealOrder = c.orderNo?.takeIf { !isPseudoOrderNo(it) }
            if (cRealOrder != null && newRealOrder != null && cRealOrder != newRealOrder) return@filter false
            if ((src.isCsv || src.isScreen) && cRealOrder != null) return@filter false

            val candPlatformCh = candidatePlatformChannel(c)
            val candIsBank = c.channel == Channel.BANK && candPlatformCh == null
            val isBankPlatformPair = (newIsBank && candPlatformCh != null) || (candIsBank && newPlatformCh != null)

            val timeDiff = abs(c.occurredAt - newTx.occurredAt)
            val dualBankMatch = isBankDualSourceCandidate(c, newTx, src, input, ctx, newBankHint, timeDiff)
            if (!dualBankMatch) {
                val allowedWindow = if (c.mergedSourceTypes.any { it.isCsv }) CSV_MERGE_WINDOW_MS else window
                if (timeDiff > allowedWindow) return@filter false
                if (!isSourceComplementary(c, src, newTx.orderNo)) return@filter false

                val typeCompatible = (c.type == newTx.type) ||
                    (!c.isRefundOffset && !newTx.isRefundOffset && !c.isPendingRefund && !newTx.isPendingRefund &&
                        isBankPlatformExcludedPair(c, newTx, isBankPlatformPair, newIsBank))
                if (!typeCompatible) return@filter false

                if (isBankPlatformPair) {
                    val bankHint = if (newIsBank) {
                        newBankHint
                    } else {
                        ctx.candidatePlatformHintsByTxId[c.id] ?: detectBankPlatformHint(c.merchant)
                    }
                    val platformCh = if (newIsBank) candPlatformCh else newPlatformCh
                    if (bankHint != null && platformCh != null && bankHint != platformCh) return@filter false
                } else {
                    val merchantOk = (c.type == TxType.EXCLUDED && newTx.type == TxType.EXCLUDED) ||
                        merchantCompatible(c.merchant, newTx.merchant) ||
                        (src.isCsv && c.userEdited && cRealOrder == null &&
                            c.channel == src.mainChannel() &&
                            timeDiff <= RT_MERGE_WINDOW_MS)
                    if (!merchantOk) return@filter false
                }
            }
            true
        }
        return list.sortedWith(
            compareByDescending<TxModel> { c ->
                // 1) CSV 优先认领同平台实时记录
                src.isCsv && c.channel == src.mainChannel()
            }.thenByDescending { c ->
                // 2) 商户兼容优先
                merchantCompatible(c.merchant, newTx.merchant)
            }.thenByDescending { c ->
                // 3) 银行平台提示精确匹配优先
                val candPlatformCh = candidatePlatformChannel(c)
                val bankHint = if (newIsBank) {
                    newBankHint
                } else if (c.channel == Channel.BANK && candPlatformCh == null) {
                    ctx.candidatePlatformHintsByTxId[c.id] ?: detectBankPlatformHint(c.merchant)
                } else {
                    null
                }
                val platformCh = if (newIsBank) candPlatformCh else newPlatformCh
                bankHint != null && platformCh != null && bankHint == platformCh
            }.thenBy { abs(it.occurredAt - newTx.occurredAt) }
        )
    }

    fun isSourceComplementary(c: TxModel, src: SourceType, newOrderNo: String? = null): Boolean {
        if (src == SourceType.MANUAL || c.channel == Channel.MANUAL) return false
        val already = c.mergedSourceTypes
        return when (src) {
            SourceType.BANK_SMS -> {
                val hasPlatformChannel = c.channel == Channel.WECHAT || c.channel == Channel.ALIPAY ||
                    already.any { it == SourceType.WECHAT_NOTIF || it == SourceType.ALIPAY_NOTIF }
                hasPlatformChannel && !already.contains(SourceType.BANK_SMS)
            }
            SourceType.WECHAT_NOTIF, SourceType.ALIPAY_NOTIF -> {
                val platformCh = src.mainChannel()
                val otherPlatform = if (platformCh == Channel.WECHAT) Channel.ALIPAY else Channel.WECHAT
                // 严禁微信与支付宝实时通知跨渠道互并
                if (c.channel == otherPlatform || already.any { it.mainChannel() == otherPlatform }) return false
                // 页面或银行先到，随后到来的同平台通知也只能认领一次。
                val sameScreen = c.channel == platformCh && already.any { it.isScreen }
                !already.contains(src) && (sameScreen || (c.channel == Channel.BANK && already.contains(SourceType.BANK_SMS)))
            }
            SourceType.CSV_WECHAT, SourceType.CSV_ALIPAY -> {
                val platformCh = src.mainChannel()
                val otherPlatform = if (platformCh == Channel.WECHAT) Channel.ALIPAY else Channel.WECHAT
                if (already.contains(src)) return false
                // 严禁跨平台认领另一平台的交易（即使含有银行短信桥接）
                if (c.channel == otherPlatform || already.any { it.mainChannel() == otherPlatform }) return false
                val cHasPlatform = c.channel == platformCh || already.any { it.mainChannel() == platformCh }
                val cIsBankOnly = (c.mergedSourceTypes.isNotEmpty() && c.mergedSourceTypes.all { it == SourceType.BANK_SMS }) ||
                    (c.channel == Channel.BANK && c.mergedSourceTypes.isEmpty())
                cHasPlatform || cIsBankOnly
            }
            SourceType.SCREEN_WECHAT, SourceType.SCREEN_ALIPAY -> {
                // 允许补到「同平台实时通知已记且无真实单号」的记录上，也允许与「纯银行短信」记录双向合并（含提现等内部互转），
                // 以及详情页带真实单号合并到仅挂 SCR_ 伪单号或无单号的同平台记录上
                val expectedNotif = if (src == SourceType.SCREEN_WECHAT) SourceType.WECHAT_NOTIF else SourceType.ALIPAY_NOTIF
                val cRealOrder = c.orderNo?.takeIf { !isPseudoOrderNo(it) }
                val newRealOrder = newOrderNo?.takeIf { !isPseudoOrderNo(it) }
                val samePlatformNotif = c.channel == src.mainChannel() &&
                    already.contains(expectedNotif) &&
                    !already.any { it.isScreen } &&
                    cRealOrder == null
                val bankSmsOnly = c.channel == Channel.BANK &&
                    already.contains(SourceType.BANK_SMS) &&
                    !already.any { it.isScreen }
                val realOrderUpgrade = c.channel == src.mainChannel() &&
                    newRealOrder != null &&
                    cRealOrder == null
                samePlatformNotif || bankSmsOnly || realOrderUpgrade
            }
            SourceType.MANUAL -> false
        }
    }

    private fun isStrictlyGenericMerchant(m: String?): Boolean {
        if (m.isNullOrBlank()) return true
        val c = merchantCore(m)
        if (c.isEmpty() || BANK_SHORT_CODE_RE.matches(c)) return true
        return GENERIC_MERCHANTS.any { c.equals(it, ignoreCase = true) } ||
            c.contains("快捷") || c.contains("特约")
    }

    private fun buildMergedTx(target: TxModel, incoming: TxModel, src: SourceType): Pair<TxModel, List<String>> {
        val filled = mutableListOf<String>()
        var channel = target.channel
        var merchant = target.merchant
        var payMethod = target.payMethod
        var orderNo = target.orderNo
        var type = target.type
        var categoryId = target.categoryId
        var status = target.status
        var confidence = target.confidence
        var isSalary = target.isSalary

        // 用户已手改时严格保护 channel / categoryId / type / merchant / note / amountCents，仅补齐缺失的 payMethod / orderNo / mergedSourceTypes
        if (!target.userEdited) {
            // 跨类型内部互转合并：银行普通收支遇到平台 EXCLUDED 记录时升级为 EXCLUDED，并保留银行卡 payMethod
            if (target.type != TxType.EXCLUDED && incoming.type == TxType.EXCLUDED) {
                type = TxType.EXCLUDED
                categoryId = null
                status = TxStatus.CONFIRMED
                confidence = TxConfidence.HIGH
                isSalary = false
                filled.add("type")
                if (!isStrictlyGenericMerchant(incoming.merchant) && merchant != incoming.merchant) {
                    merchant = incoming.merchant
                    filled.add("merchant")
                }
            }

            // 主渠道升级：BANK 记录遇到平台 CSV / 平台通知合并时升级为平台主渠道，保留 payMethod
            if ((target.channel == Channel.BANK || target.channel == Channel.MANUAL) &&
                (incoming.channel == Channel.WECHAT || incoming.channel == Channel.ALIPAY)
            ) {
                channel = incoming.channel
                filled.add("channel")
            }

            // 商户名补全：原名为泛称或空时更新；银行记录遇到非泛称平台商户时也优先升级为平台真实商户名（如网商银行/北京三快在线）
            val targetGeneric = isGenericMerchant(target.merchant)
            val incomingBetter = !isGenericMerchant(incoming.merchant)
            val platformOverridesBank = target.channel == Channel.BANK &&
                (incoming.channel == Channel.WECHAT || incoming.channel == Channel.ALIPAY) &&
                !isStrictlyGenericMerchant(incoming.merchant)
            if ((((targetGeneric || target.merchant.isBlank()) && incomingBetter) || platformOverridesBank) &&
                merchant != incoming.merchant
            ) {
                merchant = incoming.merchant
                filled.add("merchant")
            }
        }

        if (payMethod.isNullOrBlank() && !incoming.payMethod.isNullOrBlank()) {
            payMethod = incoming.payMethod
            filled.add("pay_method")
        }

        val targetHasRealOrder = !orderNo.isNullOrBlank() && !isPseudoOrderNo(orderNo)
        val incomingHasRealOrder = !incoming.orderNo.isNullOrBlank() && !isPseudoOrderNo(incoming.orderNo)
        if ((orderNo.isNullOrBlank() && !incoming.orderNo.isNullOrBlank()) ||
            (!targetHasRealOrder && incomingHasRealOrder)
        ) {
            orderNo = incoming.orderNo
            filled.add("order_no")
        }

        val mergedSources = target.mergedSourceTypes + src
        return target.copy(
            type = type,
            categoryId = categoryId,
            status = status,
            confidence = confidence,
            isSalary = isSalary,
            channel = channel,
            merchant = merchant,
            payMethod = payMethod,
            orderNo = orderNo,
            updatedAt = maxOf(target.updatedAt, incoming.updatedAt),
            mergedSourceTypes = mergedSources
        ) to filled
    }

    fun isGenericMerchant(m: String?): Boolean {
        if (m.isNullOrBlank()) return true
        val c = merchantCore(m)
        if (c.isEmpty() || BANK_SHORT_CODE_RE.matches(c)) return true
        return GENERIC_MERCHANTS.any { c.equals(it, ignoreCase = true) || c.contains(it) }
    }

    fun merchantCore(m: String): String {
        return ClassifyEngine.merchantCore(m)
            .replace(" ", "")
            .replace("有限公司", "")
            .trim()
    }

    fun merchantCompatible(a: String, b: String): Boolean {
        if (isGenericMerchant(a) || isGenericMerchant(b)) return true
        val ka = merchantCore(a)
        val kb = merchantCore(b)
        if (ka.isEmpty() || kb.isEmpty()) return true
        if (minOf(ka.length, kb.length) < 2) return ka == kb
        return ka == kb || ka.contains(kb) || kb.contains(ka)
    }

    private fun normalizeDisplayMerchant(raw: String?, channel: Channel): String {
        val t = raw?.trim().orEmpty()
        if (t.isNotEmpty()) return t
        return when (channel) {
            Channel.WECHAT -> "微信支付"
            Channel.ALIPAY -> "支付宝交易"
            Channel.BANK -> "银行卡交易"
            Channel.MANUAL -> "手动记账"
        }
    }

    private fun cleanOrderNo(s: String?): String? {
        if (s.isNullOrBlank()) return null
        val t = s.trim().removePrefix("`").removePrefix("'").trim()
        return if (t.isEmpty() || t == "-") null else t
    }

    fun parseInternalAndClassifyForManual(text: String, internalKeywords: InternalKeywords): Boolean {
        return internalKeywords.isInternal(text)
    }

    fun kindOfType(t: TxType): ParsedKind? = when (t) {
        TxType.EXPENSE -> ParsedKind.EXPENSE
        TxType.INCOME -> ParsedKind.INCOME
        TxType.EXCLUDED -> null
    }
}
