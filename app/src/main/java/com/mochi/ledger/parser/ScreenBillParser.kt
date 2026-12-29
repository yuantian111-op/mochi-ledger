package com.mochi.ledger.parser

import java.security.MessageDigest
import java.time.Instant
import java.time.LocalDate
import java.time.LocalTime
import java.time.ZoneId
import java.time.temporal.ChronoUnit

data class ScreenTextNode(
    val text: String,
    val left: Int,
    val top: Int,
    val right: Int,
    val bottom: Int
) {
    val centerY: Int get() = (top + bottom) / 2
}

data class ScreenBillItem(
    val merchant: String,
    val amountCents: Long,
    val kind: ParsedKind, // EXPENSE / INCOME / REFUND
    val skip: Boolean,    // true 表示交易关闭等不应入账的记录
    val occurredAt: Long,
    val note: String,
    val rawSummary: String,
    val pseudoOrderNo: String, // 确定性伪单号，复用 order_no 唯一索引实现绝对幂等
    val payMethod: String? = null,
    val realOrderNo: String? = null
)

object ScreenBillParser {
    private val ZONE: ZoneId = ZoneId.of("Asia/Shanghai")

    // 金额节点：整串（去空格）是数字金额（可带 ¥/￥/RMB、正负号、逗号、元后缀）
    private val AMOUNT_NODE_RE = Regex("^[+\\-−]?\\s*(?:[¥￥]|RMB|CNY)?\\s*[0-9]{1,7}(?:,[0-9]{3})*\\.[0-9]{2}\\s*元?$", RegexOption.IGNORE_CASE)
    private val AMOUNT_VALUE_RE = Regex("([0-9]{1,7}(?:,[0-9]{3})*\\.[0-9]{2})")
    private val PAID_LABEL_WORDS = listOf(
        "实付金额", "实付", "实扣金额", "实扣", "实际支付", "实际扣款", "合计实付", "应付金额",
        "提现金额", "转账金额", "扣款金额", "支付金额", "收款金额", "交易金额"
    )
    private val INTERFERENCE_LABEL_WORDS = listOf(
        "原价", "商品总价", "订单金额", "优惠金额", "已优惠", "优惠", "立减", "满减", "抵扣",
        "已省", "节省", "红包抵扣", "券抵扣", "代金券", "余额", "可用余额", "剩余额度", "可用额度", "返现",
        "服务费", "手续费", "免费额度", "剩余免费额度", "零钱余额", "账户余额"
    )
    private val METADATA_PREFIXES = listOf(
        "支付方式", "付款方式", "交易时间", "支付时间", "创建时间", "单号", "交易单号", "商户单号",
        "订单号", "商品说明", "当前状态", "收款方", "付款方", "转账备注", "备注", "账单详情",
        "原价", "优惠", "立减", "满减", "抵扣", "实付", "实扣", "已优惠", "已省",
        "服务费", "手续费", "提现金额", "到账银行卡", "提现银行", "预计到账", "提现时间", "转账时间", "收款时间", "账单分类"
    )

    private val NOISE_EXACT = setOf(
        "账单", "账单记录", "交易记录", "全部", "全部类型", "筛选", "全部账单", "月份", "年账单",
        "支出", "收入", "不计收支", "本月支出", "本月收入", "合计支出", "合计收入", "共", "笔",
        "查看详情", "更多", "加载中...", "加载中…", "到底了", "没有更多了", "返回", "搜索", "完成",
        "币种", "人民币", "对账单", "申请转账电子凭证", "下载账单", "开具交易流水证明"
    )
    private val INVALID_ASSET_MERCHANTS = setOf(
        "余额", "可用余额", "可用余额(元)", "可用余额（元）",
        "余额(元)", "余额（元）", "总资产", "零钱", "我的零钱", "账户余额", "零钱余额"
    )
    private val NON_TX_LIST_NOISE_KEYWORDS = listOf(
        "加入购物车", "立即购买", "去结算", "提交订单", "选规格", "月售", "起送", "配送费",
        "待付款", "等待买家付款", "七日年化", "单位净值", "涨跌幅", "发弹幕",
        "本月净支出", "Mochi 记账", "自动记账故障诊断"
    )
    private fun cleanCandidateMerchant(raw: String): String =
        raw.trim().trim('|', '@', '·', '•', '：', ':', ' ', '\t')

    private fun isInvalidAssetMerchant(raw: String): Boolean {
        val cleaned = cleanCandidateMerchant(raw).replace(" ", "")
        if (cleaned.isEmpty()) return true
        if (cleaned in INVALID_ASSET_MERCHANTS) return true
        return cleaned.startsWith("可用余额") ||
            cleaned.startsWith("账户余额") ||
            cleaned.startsWith("零钱余额") ||
            cleaned == "总资产" ||
            NON_TX_LIST_NOISE_KEYWORDS.any { raw.contains(it) }
    }
    private val TYPE_TAGS = setOf(
        "商户消费", "扫二维码付款", "二维码收款", "微信红包", "红包", "转账", "群收款", "AA收款",
        "亲属卡交易", "信用卡还款", "零钱通转入", "零钱通转出", "零钱提现", "充值", "提现",
        "支付成功", "交易成功", "已到账", "已支付", "收付款", "转账-转账到银行卡", "生活缴费",
        "手机充值", "话费充值", "退款", "转账收款", "收款"
    )

    /**
     * 解析一屏可见文本节点为账单条目列表。
     * 核心算法：以「独立金额节点」为锚点，取相邻金额锚点的垂直中点作为各条目的分隔线，
     * 每个金额只认领自己垂直区间内文字，绝不会与相邻账单串行。
     */
    fun parseScreen(
        nodes: List<ScreenTextNode>,
        channel: String, // "WECHAT" / "ALIPAY"
        refTimeMs: Long,
        screenWidth: Int = 1080,
        requireTimestamp: Boolean = false
    ): List<ScreenBillItem> {
        val cleaned = nodes.mapNotNull { n ->
            val t = n.text.trim()
            if (t.isEmpty()) null else n.copy(text = t)
        }.filter { (it.top == 0 && it.bottom == 0) || it.top > 40 } // 略过极顶部系统状态栏，保留 XWeb 虚拟节点 (0,0,0,0)

        val rawAmountAnchors = cleaned.filter {
            val compact = it.text.replace(" ", "")
            AMOUNT_NODE_RE.matches(compact) && AMOUNT_VALUE_RE.find(compact)?.groupValues?.get(1)?.let { num ->
                // 排除年份误识金额 2026.00 等，并过滤 0.00 服务费/零额节点
                !(num.startsWith("20") && num.endsWith(".00") && num.length >= 7) &&
                    (MoneyUtils.parseAbsToCents(num) ?: 0L) > 0L
            } == true
        }.sortedBy { it.top }

        // 对齐 NotificationParser 锚定思想：剔除同行/内联标为原价/优惠/立减/抵扣/余额的干扰金额；若存在「实付/实扣」锚点则优先保留实付
        val labeledInlinePaid = cleaned.filter { n ->
            val t = n.text.trim()
            PAID_LABEL_WORDS.any { t.contains(it) } && (AnchoredAmountExtractor.extract(t) ?: 0L) > 0L
        }
        val filteredStandalone = filterInterferenceAmountNodes(rawAmountAnchors, cleaned)
        val amountAnchors = when {
            labeledInlinePaid.isNotEmpty() -> {
                // 单卡片内实付金额与原价/优惠并存：优先使用实付锚点
                val preferred = if (filteredStandalone.any { isRowLabeled(it, cleaned, PAID_LABEL_WORDS) }) {
                    filteredStandalone.filter { isRowLabeled(it, cleaned, PAID_LABEL_WORDS) }
                } else {
                    labeledInlinePaid
                }
                preferred.sortedBy { it.top }
            }
            filteredStandalone.isNotEmpty() -> filteredStandalone
            else -> emptyList()
        }

        if (amountAnchors.isEmpty()) return emptyList()

        val allAmountLikeNodes = (rawAmountAnchors + labeledInlinePaid).toSet()

        // 左列文本块聚类：同一卡片内多行文字（商户/类型/时间）行距小，卡片间行距大；纯日期分组头独立隔断
        data class LeftBlock(val minTop: Int, val maxBottom: Int)
        val leftTexts = cleaned.filter { n ->
            n.left < screenWidth * 0.55 && n !in allAmountLikeNodes &&
                !isPureGroupHeader(n.text.replace(" ", "")) &&
                !isAmountLabelLine(n.text)
        }.sortedBy { it.top }
        val blocks = mutableListOf<LeftBlock>()
        for (n in leftTexts) {
            val last = blocks.lastOrNull()
            if (last != null && (n.top - last.maxBottom) <= 32) {
                blocks[blocks.lastIndex] = last.copy(maxBottom = maxOf(last.maxBottom, n.bottom))
            } else {
                blocks.add(LeftBlock(n.top, n.bottom))
            }
        }

        val results = mutableListOf<ScreenBillItem>()
        val seenRowTops = mutableSetOf<Int>()

        for (i in amountAnchors.indices) {
            val anchor = amountAnchors[i]
            // 同一个金额节点不重复处理（某些自定义 View 会同时暴露文字和重复绘制层）
            if (!seenRowTops.add(anchor.top)) continue

            val prevTop = amountAnchors.getOrNull(i - 1)?.top
            val nextTop = amountAnchors.getOrNull(i + 1)?.top
            var winTop = prevTop?.let { (it + anchor.top) / 2 } ?: (anchor.top - 160).coerceAtLeast(0)
            var winBottom = nextTop?.let { (it + anchor.top) / 2 } ?: (anchor.bottom + 170)
            if (amountAnchors.size > 1 && blocks.isNotEmpty()) {
                // 选择与当前金额锚点重叠最多（其次中心距离最近）的左列卡片块
                val cmp = compareByDescending<LeftBlock> {
                    val lo = maxOf(it.minTop, anchor.top)
                    val hi = minOf(it.maxBottom, anchor.bottom)
                    (hi - lo).coerceAtLeast(0)
                }.thenBy { Math.abs(((it.minTop + it.maxBottom) / 2) - anchor.centerY) }
                val bestBlock = blocks.sortedWith(cmp).first()
                winTop = bestBlock.minTop - 10
                winBottom = bestBlock.maxBottom + 10
            } else if (amountAnchors.size == 1 && cleaned.any { isAmountLabelLine(it.text) }) {
                // 单卡片详情页含原价/优惠/实付：覆盖整个详情区域
                winTop = (cleaned.minOf { it.top } - 10).coerceAtLeast(0)
                winBottom = cleaned.maxOf { it.bottom } + 10
            }

            val inWin = cleaned.filter { n ->
                n.centerY in winTop until winBottom &&
                    n !== anchor &&
                    n.text != anchor.text &&
                    n !in allAmountLikeNodes
            }.sortedWith(compareBy({ it.top }, { it.left }))

            val texts = inWin.map { it.text }

            // 方向与状态识别
            val amtText = anchor.text
            val isClosed = texts.any { it.contains("交易关闭") || it.contains("已撤销") || it.contains("支付失败") || it.contains("已全额退款") || it.contains("等待付款") }
            val isRefund = texts.any { it.contains("退款") && !it.contains("退款申请中") }

            val kind: ParsedKind = when {
                isRefund -> ParsedKind.REFUND
                amtText.trim().startsWith("+") -> ParsedKind.INCOME
                amtText.trim().startsWith("-") || amtText.trim().startsWith("−") -> ParsedKind.EXPENSE
                texts.any { it.contains("收款") || it == "收入" || it.contains("收到转账") } -> ParsedKind.INCOME
                else -> ParsedKind.EXPENSE
            }

            // 时间解析：优先条目自身的完整时间，其次分组头日期 + 条目 HH:mm，再退通用相对日期
            val dateStr = extractDateText(texts)
            val headerDate = findNearestGroupDate(cleaned, anchor.top)
            if (requireTimestamp && !hasExplicitTimestamp(texts, dateStr, headerDate)) continue
            val occurredAt = resolveTime(texts, dateStr, headerDate, refTimeMs)

            val amountCents = AnchoredAmountExtractor.extract(amtText)
                ?: AMOUNT_VALUE_RE.find(amtText)?.let { MoneyUtils.parseAbsToCents(it.groupValues[1]) }
                ?: 0L
            if (amountCents <= 0L) continue

            // 商户名与说明：剔除噪声、类型标签、时间、分组日期、原价/优惠/实付标签
            val infoNodes = inWin.filter { n ->
                val t = n.text
                val compact = t.replace(" ", "")
                compact !in NOISE_EXACT &&
                    !isDateOrTimeOnly(compact) &&
                    !isPureGroupHeader(compact) &&
                    !compact.startsWith("本月") &&
                    !compact.startsWith("合计") &&
                    !isAmountLabelLine(t) &&
                    !isInvalidAssetMerchant(t) &&
                    compact != amtText.replace(" ", "")
            }

            val rawMerchantCandidate = extractMultiLineMerchant(infoNodes)
                ?: texts.firstOrNull {
                    it !in NOISE_EXACT &&
                        !isDateOrTimeOnly(it.replace(" ", "")) &&
                        !isAmountLabelLine(it) &&
                        !isInvalidAssetMerchant(it)
                }?.trim()

            // 若整条候选商户只剩「余额 / 可用余额(元) / 总资产 / 零钱」等资产词，直接跳过绝不产出虚假账单
            if (rawMerchantCandidate == null) {
                val hasOnlyAssetText = texts.any { isInvalidAssetMerchant(it) }
                if (hasOnlyAssetText) continue
            }
            val mainMerchant = cleanCandidateMerchant(rawMerchantCandidate ?: "微信/支付宝账单")
            if (isInvalidAssetMerchant(mainMerchant)) continue

            // 副说明（商品说明或类型标签）
            val extras = infoNodes.map { it.text }.filter { it != mainMerchant && !mainMerchant.contains(it) }.take(2).joinToString(" · ")
            val noteParts = listOfNotNull(extras.takeIf { it.isNotBlank() }, if (isClosed) "交易关闭" else null, if (isRefund) "退款" else null)
            val pseudoNo = buildPseudoOrderNo(channel, amountCents, occurredAt, mainMerchant)

            results.add(
                ScreenBillItem(
                    merchant = mainMerchant.take(60),
                    amountCents = amountCents,
                    kind = kind,
                    skip = isClosed,
                    occurredAt = occurredAt,
                    note = noteParts.joinToString("；").take(80),
                    rawSummary = (listOf(amtText) + texts).joinToString(" | ").take(160),
                    pseudoOrderNo = pseudoNo
                )
            )
        }
        return results
    }

    internal fun isAmountLabelLine(text: String): Boolean {
        val t = text.trim()
        return PAID_LABEL_WORDS.any { t.startsWith(it) || t == it } ||
            INTERFERENCE_LABEL_WORDS.any { t.startsWith(it) || t == it }
    }

    internal fun isRowLabeled(anchor: ScreenTextNode, allNodes: List<ScreenTextNode>, keywords: List<String>): Boolean {
        val inline = anchor.text.trim()
        if (keywords.any { inline.contains(it) }) return true
        // XWeb 虚拟节点（0,0,0,0）无几何坐标，改用阅读顺序的前一节点匹配标签
        if (anchor.left == 0 && anchor.right == 0 && anchor.top == 0 && anchor.bottom == 0) {
            val idx = allNodes.indexOfFirst { it === anchor }.takeIf { it >= 0 }
                ?: allNodes.indexOfFirst {
                    it.text == anchor.text && it.left == 0 && it.right == 0 && it.top == 0 && it.bottom == 0
                }
            if (idx > 0) {
                val prevText = allNodes[idx - 1].text.trim().trimEnd(':', '：', ' ')
                return keywords.any { kw -> prevText == kw || (prevText.endsWith(kw) && prevText.length <= kw.length + 3) }
            }
            return false
        }
        val anchorH = (anchor.bottom - anchor.top).coerceAtLeast(20)
        val tol = maxOf(20, anchorH / 2 + 12)
        val hasSameRowLeftLabel = allNodes.any { other ->
            other !== anchor &&
                kotlin.math.abs(other.centerY - anchor.centerY) <= tol &&
                other.right <= anchor.right + 10 &&
                keywords.any { other.text.contains(it) }
        }
        if (hasSameRowLeftLabel) return true
        // 兼容标签在上、金额紧贴正下方的布局（如「提现金额」在上一行，「¥100.00」在下一行）
        val anchorCenterX = (anchor.left + anchor.right) / 2
        val verticalGapLimit = maxOf(48, anchorH + 16)
        return allNodes.any { other ->
            if (other === anchor) return@any false
            val ot = other.text.trim().trimEnd(':', '：', ' ')
            val matchedKw = keywords.firstOrNull { kw -> ot == kw || ot.endsWith(kw) && ot.length <= kw.length + 3 }
                ?: return@any false
            val gapY = anchor.top - other.bottom
            if (gapY < -6 || gapY > verticalGapLimit) return@any false
            val otherCenterX = (other.left + other.right) / 2
            val horizOverlap = other.left <= anchor.right && other.right >= anchor.left
            val horizAligned = horizOverlap ||
                kotlin.math.abs(other.left - anchor.left) <= 100 ||
                kotlin.math.abs(otherCenterX - anchorCenterX) <= 140
            horizAligned && matchedKw.isNotEmpty()
        }
    }

    internal fun filterInterferenceAmountNodes(
        amountNodes: List<ScreenTextNode>,
        allNodes: List<ScreenTextNode>
    ): List<ScreenTextNode> {
        if (amountNodes.isEmpty()) return emptyList()
        val nonInterference = amountNodes.filter { n ->
            val isPaid = isRowLabeled(n, allNodes, PAID_LABEL_WORDS)
            val isInterf = isRowLabeled(n, allNodes, INTERFERENCE_LABEL_WORDS)
            isPaid || !isInterf
        }
        val paidOnly = nonInterference.filter { isRowLabeled(it, allNodes, PAID_LABEL_WORDS) }
        // 若同屏出现明确标为「实付/实扣」的金额，则仅保留实付锚点（防止原价/未标记小计干扰）
        return if (paidOnly.isNotEmpty() && nonInterference.size != amountNodes.size) paidOnly else nonInterference
    }

    /** 合并双行/多行折行商户名（行间距小、非元数据标签/类型标签/时间） */
    private fun extractMultiLineMerchant(infoNodes: List<ScreenTextNode>): String? {
        val candidates = infoNodes.filter { n ->
            val k = n.text.trim()
            k.isNotEmpty() &&
                k !in TYPE_TAGS &&
                METADATA_PREFIXES.none { k.startsWith(it) } &&
                !AMOUNT_NODE_RE.matches(k.replace(" ", ""))
        }
        if (candidates.isEmpty()) return null
        val first = candidates.first()
        val parts = mutableListOf(first.text.trim())
        var prev = first
        for (i in 1 until candidates.size) {
            val cur = candidates[i]
            val gap = cur.top - prev.bottom
            val lineH = (prev.bottom - prev.top).coerceAtLeast(18)
            val sameLeftCol = kotlin.math.abs(cur.left - first.left) <= 80
            // 仅合并紧邻的最多 3 行折行商户名，避免把商品说明或下一段信息误并入
            if (parts.size < 3 && gap in -4..(lineH * 1.2).toInt().coerceAtLeast(24) && sameLeftCol &&
                (parts.sumOf { it.length } + cur.text.trim().length) <= 48 &&
                !cur.text.contains("支付") && !cur.text.contains("退款")
            ) {
                parts.add(cur.text.trim())
                prev = cur
            } else {
                break
            }
        }
        return parts.joinToString("")
    }

    private fun isPureGroupHeader(compact: String): Boolean {
        return Regex("^\\d{4}年\\d{1,2}月\\d{1,2}日$").matches(compact) ||
            Regex("^\\d{1,2}月\\d{1,2}日$").matches(compact) ||
            Regex("^(今天|昨天|前天)$").matches(compact)
    }

    private fun extractDateText(texts: List<String>): String? = texts.firstOrNull {
        val c = it.replace(" ", "")
        // 纯 HH:mm 不含日期信息，不能作为日期源（否则会顶掉上方真正的日期分组头）
        isDateOrTimeOnly(c) && !Regex("^\\d{1,2}:\\d{2}(:\\d{2})?$").matches(c)
    }

    private fun isDateOrTimeOnly(compact: String): Boolean {
        return Regex("^(今天|昨天|前天)?\\d{1,2}:\\d{2}(:\\d{2})?$").matches(compact) ||
            Regex("^\\d{4}[年\\-/]\\d{1,2}[月\\-/]\\d{1,2}日?(\\d{1,2}:\\d{2}(:\\d{2})?)?$").matches(compact) ||
            Regex("^\\d{1,2}月\\d{1,2}日?(\\d{1,2}:\\d{2}(:\\d{2})?)?$").matches(compact) ||
            Regex("^\\d{1,2}[\\-/]\\d{1,2}(\\s*\\d{1,2}:\\d{2}(:\\d{2})?)?$").matches(compact) ||
            Regex("^(今天|昨天|前天)$").matches(compact)
    }

    /** 找该金额上方最近的一个日期分组标题（微信列表典型布局：日期标题 + 下面多条 HH:mm） */
    private fun findNearestGroupDate(allNodes: List<ScreenTextNode>, anchorTop: Int): String? {
        val candidates = allNodes.filter { it.top < anchorTop && it.text.length <= 28 && isDateOrTimeOnly(it.text.replace(" ", "")) }
            .sortedByDescending { it.top }
        for (n in candidates) {
            val c = n.text.replace(" ", "")
            // 仅接受含日期信息的分组头（含 年/月/-/// 或 今天/昨天）
            if (c.contains("年") || c.contains("月") || c.contains("-") || c.contains("/") || c.contains("今天") || c.contains("昨天")) {
                // 若自身就是带 HH:mm 的单条时间（如「12-26 14:20」），取它的日期部分即可
                return c
            }
        }
        return null
    }

    private fun hasExplicitTimestamp(texts: List<String>, ownDateText: String?, headerDate: String?): Boolean {
        if (!ownDateText.isNullOrBlank() || !headerDate.isNullOrBlank()) return true
        val joined = texts.joinToString(" ")
        return Regex("(?<![0-9:])(\\d{1,2}):(\\d{2})(?![0-9:])").containsMatchIn(joined) ||
            Regex("\\d{4}\\s*[年\\-/]\\s*\\d{1,2}\\s*[月\\-/]\\s*\\d{1,2}").containsMatchIn(joined) ||
            Regex("\\d{1,2}\\s*月\\s*\\d{1,2}\\s*日").containsMatchIn(joined)
    }

    private fun resolveTime(texts: List<String>, ownDateText: String?, headerDate: String?, refMs: Long): Long {
        val refDate = Instant.ofEpochMilli(refMs).atZone(ZONE).toLocalDate()
        val joined = texts.joinToString(" ")
        // 1) 完整日期时间 yyyy年M月d日 HH:mm[:ss] / yyyy-MM-dd HH:mm[:ss] / yyyy/M/d HH:mm[:ss]（容忍 OCR 在年月日两侧插空格）
        Regex("(\\d{4})\\s*[年\\-/]\\s*(\\d{1,2})\\s*[月\\-/]\\s*(\\d{1,2})\\s*日?\\s*(\\d{1,2})\\s*:\\s*(\\d{2})(?:\\s*:\\s*(\\d{2}))?").find(joined)?.let { m ->
            val y = m.groupValues[1].toIntOrNull()
            val mo = m.groupValues[2].toIntOrNull()
            val d = m.groupValues[3].toIntOrNull()
            val h = m.groupValues[4].toIntOrNull()
            val mi = m.groupValues[5].toIntOrNull()
            val sec = m.groupValues.getOrNull(6)?.takeIf { it.isNotEmpty() }?.toIntOrNull() ?: 0
            if (y != null && mo != null && d != null && h != null && mi != null) {
                runCatching {
                    LocalDate.of(y, mo, d).atTime(h, mi, sec.coerceIn(0, 59)).atZone(ZONE).toInstant().toEpochMilli()
                }.getOrNull()?.let { return it }
            }
        }
        // 2) 中文月日 + HH:mm[:ss]（如「12月26日 14:30」）
        Regex("(\\d{1,2})\\s*月\\s*(\\d{1,2})\\s*日\\s*(\\d{1,2})\\s*:\\s*(\\d{2})(?:\\s*:\\s*(\\d{2}))?").find(joined)?.let { m ->
            val mo = m.groupValues[1].toIntOrNull()
            val d = m.groupValues[2].toIntOrNull()
            val h = m.groupValues[3].toIntOrNull()
            val mi = m.groupValues[4].toIntOrNull()
            val sec = m.groupValues.getOrNull(5)?.takeIf { it.isNotEmpty() }?.toIntOrNull() ?: 0
            if (mo != null && d != null && h != null && mi != null) {
                runCatching {
                    var dt = LocalDate.of(refDate.year, mo, d)
                    if (ChronoUnit.DAYS.between(refDate, dt) > 2) dt = dt.minusYears(1)
                    dt.atTime(h, mi, sec.coerceIn(0, 59)).atZone(ZONE).toInstant().toEpochMilli()
                }.getOrNull()?.let { return it }
            }
        }
        // 3) 文本自带 HH:mm
        val hmMatch = Regex("(?<![0-9:])(\\d{1,2}):(\\d{2})(?![0-9:])").find(joined)
        val hour = hmMatch?.groupValues?.get(1)?.toIntOrNull()
        val min = hmMatch?.groupValues?.get(2)?.toIntOrNull()

        val rawDateSource = ownDateText ?: headerDate ?: ""
        val compact = rawDateSource.replace(" ", "")
        var baseDate: LocalDate? = null

        Regex("(\\d{4})[年\\-/](\\d{1,2})[月\\-/](\\d{1,2})日?").find(compact)?.let { m ->
            baseDate = runCatching {
                LocalDate.of(m.groupValues[1].toInt(), m.groupValues[2].toInt(), m.groupValues[3].toInt())
            }.getOrNull()
        } ?: Regex("(\\d{1,2})月(\\d{1,2})日").find(compact)?.let { m ->
            baseDate = runCatching {
                var d = LocalDate.of(refDate.year, m.groupValues[1].toInt(), m.groupValues[2].toInt())
                // 跨年修正：若推出来的日期比参考日还晚 2 天以上，说明属于上一年
                if (ChronoUnit.DAYS.between(refDate, d) > 2) d = d.minusYears(1)
                d
            }.getOrNull()
        } ?: Regex("^(\\d{1,2})[\\-/](\\d{1,2})").find(compact)?.let { m ->
            baseDate = runCatching {
                var d = LocalDate.of(refDate.year, m.groupValues[1].toInt(), m.groupValues[2].toInt())
                if (ChronoUnit.DAYS.between(refDate, d) > 2) d = d.minusYears(1)
                d
            }.getOrNull()
        } ?: run {
            when {
                compact.contains("前天") -> baseDate = refDate.minusDays(2)
                compact.contains("昨天") -> baseDate = refDate.minusDays(1)
                compact.contains("今天") -> baseDate = refDate
            }
        }

        val date = baseDate ?: refDate
        return if (hour != null && min != null && hour in 0..23 && min in 0..59) {
            var result = date.atTime(hour, min).atZone(ZONE).toInstant().toEpochMilli()
            // 若是纯 HH:mm 无日期（按今天算）但比当前时间晚 3 小时以上，说明是昨晚的账单
            if (baseDate == null && hour * 60 + min > (Instant.ofEpochMilli(refMs).atZone(ZONE).hour * 60 + Instant.ofEpochMilli(refMs).atZone(ZONE).minute) + 180) {
                result = date.minusDays(1).atTime(hour, min).atZone(ZONE).toInstant().toEpochMilli()
            }
            result
        } else {
            // 只有日期没有时间点：用当天 12:00 避免凌晨时段偏差过大（与实时通知合并窗口为分钟级时无碍）
            date.atTime(12, 0).atZone(ZONE).toInstant().toEpochMilli()
        }
    }

    fun buildPseudoOrderNo(channel: String, amountCents: Long, occurredAt: Long, merchant: String): String {
        val minuteBucket = occurredAt / 60_000L
        val core = "${channel}|${amountCents}|${minuteBucket}|${DedupKeyUtil.normalize(merchant)}"
        val hash = MessageDigest.getInstance("SHA-256").digest(core.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }.take(22)
        return "SCR_$hash"
    }
}

internal object DedupKeyUtil {
    fun normalize(m: String): String = com.mochi.ledger.domain.classify.ClassifyEngine.merchantCore(m)
        .replace(" ", "")
        .replace("有限公司", "")
}
