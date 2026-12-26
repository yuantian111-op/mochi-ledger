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
    val payMethod: String? = null
)

object ScreenBillParser {
    private val ZONE: ZoneId = ZoneId.of("Asia/Shanghai")

    // 金额节点：整串（去空格）是数字金额（可带 ¥/￥、正负号、逗号、元后缀）
    private val AMOUNT_NODE_RE = Regex("^[+\\-−]?[¥￥]?\\s*[0-9]{1,6}(?:,[0-9]{3})*\\.[0-9]{2}\\s*元?$")
    private val AMOUNT_VALUE_RE = Regex("([0-9]{1,6}(?:,[0-9]{3})*\\.[0-9]{2})")

    private val NOISE_EXACT = setOf(
        "账单", "账单记录", "交易记录", "全部", "全部类型", "筛选", "全部账单", "月份", "年账单",
        "支出", "收入", "不计收支", "本月支出", "本月收入", "合计支出", "合计收入", "共", "笔",
        "查看详情", "更多", "加载中...", "加载中…", "到底了", "没有更多了", "返回", "搜索", "完成",
        "币种", "人民币", "对账单", "申请转账电子凭证", "下载账单", "开具交易流水证明"
    )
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
        screenWidth: Int = 1080
    ): List<ScreenBillItem> {
        val cleaned = nodes.mapNotNull { n ->
            val t = n.text.trim()
            if (t.isEmpty()) null else n.copy(text = t)
        }.filter { it.top > 40 } // 略过极顶部系统状态栏

        val amountAnchors = cleaned.filter {
            val compact = it.text.replace(" ", "")
            AMOUNT_NODE_RE.matches(compact) && AMOUNT_VALUE_RE.find(compact)?.groupValues?.get(1)?.let { num ->
                // 排除纯序号 01.00？一般不会，但排除月份年份金额 2026.00 等
                !(num.startsWith("20") && num.endsWith(".00") && num.length >= 7)
            } == true
        }.sortedBy { it.top }

        if (amountAnchors.isEmpty()) return emptyList()

        // 左列文本块聚类：同一卡片内多行文字（商户/类型/时间）行距小，卡片间行距大；纯日期分组头独立隔断
        data class LeftBlock(val minTop: Int, val maxBottom: Int)
        val leftTexts = cleaned.filter { n ->
            n.left < screenWidth * 0.55 && n !in amountAnchors &&
                !isPureGroupHeader(n.text.replace(" ", ""))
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
            if (blocks.isNotEmpty()) {
                // 选择与当前金额锚点重叠最多（其次中心距离最近）的左列卡片块
                val cmp = compareByDescending<LeftBlock> {
                    val lo = maxOf(it.minTop, anchor.top)
                    val hi = minOf(it.maxBottom, anchor.bottom)
                    (hi - lo).coerceAtLeast(0)
                }.thenBy { Math.abs(((it.minTop + it.maxBottom) / 2) - anchor.centerY) }
                val bestBlock = blocks.sortedWith(cmp).first()
                winTop = bestBlock.minTop - 10
                winBottom = bestBlock.maxBottom + 10
            }

            val inWin = cleaned.filter { n ->
                n.centerY in winTop until winBottom && n.text != anchor.text
            }.sortedWith(compareBy({ it.top }, { it.left }))

            val texts = inWin.map { it.text }

            // 方向与状态识别
            val amtText = anchor.text
            val joined = texts.joinToString(" ")
            val isClosed = texts.any { it.contains("交易关闭") || it.contains("已撤销") || it.contains("支付失败") }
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
            val occurredAt = resolveTime(texts, dateStr, headerDate, refTimeMs)

            val amountCents = AMOUNT_VALUE_RE.find(amtText)?.let { MoneyUtils.parseToCents(it.groupValues[1]) } ?: 0L
            if (amountCents <= 0L) continue

            // 商户名与说明：剔除噪声、类型标签、时间、分组日期
            val infoTexts = texts.filter { t ->
                val compact = t.replace(" ", "")
                compact !in NOISE_EXACT &&
                    !isDateOrTimeOnly(compact) &&
                    !isPureGroupHeader(compact) &&
                    !compact.startsWith("本月") &&
                    !compact.startsWith("合计") &&
                    compact != amtText.replace(" ", "")
            }

            val mainMerchant = infoTexts.firstOrNull { t ->
                val k = t.trim()
                k !in TYPE_TAGS && !k.contains("支付方式") && !k.startsWith("单号") && !k.startsWith("交易时间")
            }?.trim() ?: texts.firstOrNull { it !in NOISE_EXACT && !isDateOrTimeOnly(it.replace(" ", "")) }?.trim() ?: "微信/支付宝账单"

            // 副说明（商品说明或类型标签）
            val extras = infoTexts.filter { it != mainMerchant && it != mainMerchant.trim() }.take(2).joinToString(" · ")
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
            Regex("^\\d{4}年\\d{1,2}月\\d{1,2}日?(\\d{1,2}:\\d{2})?$").matches(compact) ||
            Regex("^\\d{1,2}月\\d{1,2}日?(\\d{1,2}:\\d{2})?$").matches(compact) ||
            Regex("^\\d{1,2}-\\d{1,2}(\\s*\\d{1,2}:\\d{2})?$").matches(compact) ||
            Regex("^(今天|昨天|前天)$").matches(compact)
    }

    /** 找该金额上方最近的一个日期分组标题（微信列表典型布局：日期标题 + 下面多条 HH:mm） */
    private fun findNearestGroupDate(allNodes: List<ScreenTextNode>, anchorTop: Int): String? {
        val candidates = allNodes.filter { it.top < anchorTop && it.text.length <= 22 && isDateOrTimeOnly(it.text.replace(" ", "")) }
            .sortedByDescending { it.top }
        for (n in candidates) {
            val c = n.text.replace(" ", "")
            // 仅接受含日期信息的分组头（含 年/月/- 或 今天/昨天）
            if (c.contains("年") || c.contains("月") || c.contains("-") || c.contains("今天") || c.contains("昨天")) {
                // 若自身就是带 HH:mm 的单条时间（如「12-26 14:20」），取它的日期部分即可
                return c
            }
        }
        return null
    }

    private fun resolveTime(texts: List<String>, ownDateText: String?, headerDate: String?, refMs: Long): Long {
        val refDate = Instant.ofEpochMilli(refMs).atZone(ZONE).toLocalDate()
        val joined = texts.joinToString(" ")
        // 1) 完整日期时间 yyyy年M月d日 HH:mm 或 yyyy-MM-dd HH:mm
        Regex("(\\d{4})[年\\-](\\d{1,2})[月\\-](\\d{1,2})日?\\s*(\\d{1,2}):(\\d{2})").find(joined)?.let { m ->
            val (y, mo, d, h, mi) = m.destructured
            return LocalDate.of(y.toInt(), mo.toInt(), d.toInt()).atTime(h.toInt(), mi.toInt()).atZone(ZONE).toInstant().toEpochMilli()
        }
        // 2) 文本自带 HH:mm
        val hmMatch = Regex("(?<![0-9:])(\\d{1,2}):(\\d{2})(?![0-9:])").find(joined)
        val hour = hmMatch?.groupValues?.get(1)?.toIntOrNull()
        val min = hmMatch?.groupValues?.get(2)?.toIntOrNull()

        val rawDateSource = ownDateText ?: headerDate ?: ""
        val compact = rawDateSource.replace(" ", "")
        var baseDate: LocalDate? = null

        Regex("(\\d{4})年(\\d{1,2})月(\\d{1,2})日").find(compact)?.let { m ->
            baseDate = LocalDate.of(m.groupValues[1].toInt(), m.groupValues[2].toInt(), m.groupValues[3].toInt())
        } ?: Regex("(\\d{1,2})月(\\d{1,2})日").find(compact)?.let { m ->
            var d = LocalDate.of(refDate.year, m.groupValues[1].toInt(), m.groupValues[2].toInt())
            // 跨年修正：若推出来的日期比参考日还晚 2 天以上，说明属于上一年
            if (ChronoUnit.DAYS.between(refDate, d) > 2) d = d.minusYears(1)
            baseDate = d
        } ?: Regex("^(\\d{1,2})-(\\d{1,2})").find(compact)?.let { m ->
            var d = LocalDate.of(refDate.year, m.groupValues[1].toInt(), m.groupValues[2].toInt())
            if (ChronoUnit.DAYS.between(refDate, d) > 2) d = d.minusYears(1)
            baseDate = d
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
