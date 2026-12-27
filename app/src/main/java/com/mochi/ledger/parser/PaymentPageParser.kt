package com.mochi.ledger.parser

/**
 * 无障碍自动监听解析器：
 * 1) 支付成功页 / 付款完成页 / 收款到账页 → 无感实时自动入账（无需用户点任何按钮、无需打开本 App）
 * 2) 用户自己打开账单列表页时 → 顺路静默抓当前屏（不翻页、不打扰）
 * 3) 严格排除聊天页等含「支付成功」字样但非真实支付页面的误触发
 */
sealed class PageAutoResult {
    /** 支付或收款成功页（实时发生，用当前时间） */
    data class PaymentSuccess(val item: ScreenBillItem, val pageType: String) : PageAutoResult()
    /** 用户当前就在账单明细列表页（顺路静默抓当前屏） */
    data class BillListItems(val items: List<ScreenBillItem>) : PageAutoResult()
    /** 不是可自动入账的页面 */
    object None : PageAutoResult()
}

object PaymentPageParser {
    private val AMOUNT_TOKEN_RE = Regex("^[+\\-−]?[¥￥]?\\s*[0-9]{1,7}(?:,[0-9]{3})*\\.[0-9]{2}\\s*元?$")
    private val AMOUNT_ANY_RE = Regex("([0-9]{1,7}(?:,[0-9]{3})*\\.[0-9]{2})")

    private val PAY_SUCCESS_WORDS = listOf("支付成功", "付款成功", "已支付", "支付完成", "交易成功")
    private val COLLECT_WORDS = listOf("收款到账", "收款成功", "已收钱", "已存入零钱", "二维码收款到账", "微信收款")

    /** 支付成功页常见的辅助锚点（至少命中其一才视为真实支付结果页） */
    private val PAY_PAGE_ANCHORS = listOf(
        "支付方式", "付款方式", "零钱", "银行卡", "花呗", "账单详情", "查看账单详情",
        "完成", "商家", "收款方", "交易单号", "商户单号", "付款方", "已收钱", "存入零钱", "微信支付", "支付宝"
    )

    /** 聊天/输入界面特征：出现这些一律不自动入账，防止聊天文字误触发 */
    private val CHAT_PAGE_SIGNS = listOf(
        "按住 说话", "按住说话", "发送消息", "输入消息", "聊天信息", "撤回了一条消息", "拍了拍", "语音通话", "视频通话"
    )

    /** 支付结果页里会出现的非商户噪声文本 */
    private val RESULT_PAGE_NOISE = setOf(
        "支付成功", "付款成功", "已支付", "支付完成", "交易成功", "完成", "查看账单详情", "账单详情",
        "微信支付", "支付宝", "商家", "收款方", "付款方", "支付方式", "付款方式", "交易单号", "商户单号",
        "收款成功", "收款到账", "已收钱", "已存入零钱", "微信收款", "二维码收款到账", "当前状态", "零钱", "余额",
        "银行卡", "花呗", "信用卡", "继续付款", "再付一笔", "返回商家", "知道了", "好的", "查看零钱明细", "查看账单",
        "零钱通", "余额宝", "微信零钱", "零钱余额", "账户余额", "零钱通支付"
    )
    private val MERCHANT_LABELS = listOf("商家", "收款方", "商户全称", "收款商户", "付款给", "商户名称")

    /**
     * 解析当前屏幕文本节点。
     * @param screenWidth 用于账单列表顺路抓解析
     */
    fun parse(nodes: List<ScreenTextNode>, channel: String, refTimeMs: Long, screenWidth: Int = 1080): PageAutoResult {
        val texts = nodes.map { it.text.trim() }.filter { it.isNotEmpty() }
        if (texts.isEmpty()) return PageAutoResult.None
        val joined = texts.joinToString("\n")

        // 0) 聊天页/输入页直接放弃，绝不误记
        if (CHAT_PAGE_SIGNS.any { joined.contains(it) }) return PageAutoResult.None

        // 1) 尝试支付成功页
        val hasPaySuccess = PAY_SUCCESS_WORDS.any { joined.contains(it) }
        val hasCollect = COLLECT_WORDS.any { joined.contains(it) }

        if (hasPaySuccess || hasCollect) {
            val rawAmountNodes = nodes.filter { AMOUNT_TOKEN_RE.matches(it.text.trim().replace(" ", "")) }
            val filteredAmountNodes = ScreenBillParser.filterInterferenceAmountNodes(rawAmountNodes, nodes)
            val inlinePaidNodes = nodes.filter { n ->
                val t = n.text.trim()
                (t.contains("实付") || t.contains("实扣") || t.contains("实际支付")) && AnchoredAmountExtractor.extract(t) != null
            }
            val effectiveAmountNodes = when {
                filteredAmountNodes.size == 1 -> filteredAmountNodes
                inlinePaidNodes.size == 1 -> inlinePaidNodes
                else -> rawAmountNodes
            }
            // 支付结果页通常只有一个主金额（或原价/优惠并存时经锚定筛选出唯一的实付金额）
            val hasAnchor = PAY_PAGE_ANCHORS.any { joined.contains(it) }
            if (effectiveAmountNodes.size == 1 && hasAnchor) {
                val anchorNode = effectiveAmountNodes[0]
                val amtCents = AnchoredAmountExtractor.extract(joined)
                    ?: AMOUNT_ANY_RE.find(anchorNode.text.replace(" ", ""))?.let { MoneyUtils.parseAbsToCents(it.groupValues[1]) }
                    ?: 0L
                if (amtCents > 0L) {
                    // 找商户：优先「商家/收款方」锚点同一行或下方最近文本；否则取结果页非噪声文本里最像称号的一段（支持双行折行商户）
                    val merchant = extractResultMerchant(nodes, anchorNode, joined, channel)
                    val kind = if (hasCollect && !hasPaySuccess) ParsedKind.INCOME else ParsedKind.EXPENSE
                    val occurredAt = extractOccurredTimeOrFallback(joined, refTimeMs)
                    val pseudo = ScreenBillParser.buildPseudoOrderNo(channel, amtCents, occurredAt, merchant)
                    val payMethod = extractPayMethod(joined)
                    val item = ScreenBillItem(
                        merchant = merchant.take(50),
                        amountCents = amtCents,
                        kind = kind,
                        skip = false,
                        occurredAt = occurredAt,
                        note = listOfNotNull(payMethod?.let { "支付方式:$it" }, if (kind == ParsedKind.INCOME) "收款到账" else "支付成功页自动记账").joinToString("；"),
                        rawSummary = ("$joined").take(160),
                        pseudoOrderNo = pseudo,
                        payMethod = payMethod
                    )
                    return PageAutoResult.PaymentSuccess(item, if (hasCollect && !hasPaySuccess) "COLLECT_PAGE" else "PAY_SUCCESS_PAGE")
                }
            }
        }

        // 2) 顺路账单列表页：至少 2 笔可识别账单条目，且不是支付结果页
        val items = ScreenBillParser.parseScreen(nodes, channel, refTimeMs, screenWidth)
        if (items.size >= 2) return PageAutoResult.BillListItems(items)

        return PageAutoResult.None
    }

    private fun extractOccurredTimeOrFallback(joined: String, refTimeMs: Long): Long {
        val zone = java.time.ZoneId.of("Asia/Shanghai")
        Regex("(\\d{4})\\s*[年\\-/]\\s*(\\d{1,2})\\s*[月\\-/]\\s*(\\d{1,2})\\s*日?\\s*(\\d{1,2})\\s*:\\s*(\\d{2})(?:\\s*:\\s*(\\d{2}))?").find(joined)?.let { m ->
            val y = m.groupValues[1].toIntOrNull()
            val mo = m.groupValues[2].toIntOrNull()
            val d = m.groupValues[3].toIntOrNull()
            val h = m.groupValues[4].toIntOrNull()
            val mi = m.groupValues[5].toIntOrNull()
            val sec = m.groupValues.getOrNull(6)?.takeIf { it.isNotEmpty() }?.toIntOrNull() ?: 0
            if (y != null && mo != null && d != null && h != null && mi != null) {
                runCatching {
                    java.time.LocalDate.of(y, mo, d).atTime(h, mi, sec.coerceIn(0, 59)).atZone(zone).toInstant().toEpochMilli()
                }.getOrNull()?.let { return it }
            }
        }
        return refTimeMs
    }

    private fun extractPayMethod(joined: String): String? {
        // 同行「支付方式：零钱」「付款方式 招商银行信用卡(8888)」或出现「零钱/花呗/银行卡」单独标签
        val m = Regex("(?:支付方式|付款方式)[:：]?\\s*([^\\n]{1,20})").find(joined)
        if (m != null) {
            val v = m.groupValues[1].trim().trimEnd('。', '，', ',')
            if (v.isNotEmpty()) return v.take(20)
        }
        for (kw in listOf("零钱", "花呗", "招商银行", "工商银行", "建设银行", "农业银行", "中国银行", "信用卡", "银行卡")) {
            if (joined.contains(kw)) return kw
        }
        return null
    }

    private fun extractResultMerchant(nodes: List<ScreenTextNode>, amountNode: ScreenTextNode, joined: String, channel: String = "WECHAT"): String {
        // 1) 带标签的商家名：「商家 瑞幸咖啡」同一行 或 「商家」下一行
        for (label in MERCHANT_LABELS) {
            val idx = joined.indexOf(label)
            if (idx >= 0) {
                val after = joined.substring(idx + label.length).lineSequence().firstOrNull()?.trim()?.trimStart(':', '：', ' ')
                if (!after.isNullOrBlank() && after.length <= 24 && after !in RESULT_PAGE_NOISE && !AMOUNT_TOKEN_RE.matches(after.replace(" ", ""))) {
                    return after.trim()
                }
            }
        }
        // 2) 以金额节点为锚，取垂直距离最近的非噪声文本（商户名通常在金额正上方；自动跳过顶部 ActionBar 标题）
        val candNodes = nodes.filter { n ->
            val t = n.text.trim()
            val centerY = (n.top + n.bottom) / 2
            t.length in 2..24 &&
                centerY > 150 && // 跳过状态栏与 Activity 顶栏标题
                t !in RESULT_PAGE_NOISE &&
                // OCR 可能把标签和值合成一行，例如「支付方式零钱」，不能拿它当商户。
                !t.startsWith("支付方式") && !t.startsWith("付款方式") &&
                !t.startsWith("交易时间") && !t.startsWith("支付时间") &&
                !ScreenBillParser.isAmountLabelLine(t) &&
                !t.contains("成功") &&
                !t.contains("到账") &&
                !AMOUNT_TOKEN_RE.matches(t.replace(" ", "")) &&
                !Regex("^[0-9:\\-年月日/ ]+$").matches(t) &&
                !PAY_SUCCESS_WORDS.any { t.contains(it) } &&
                !COLLECT_WORDS.any { t.contains(it) && !t.contains("咖啡") && !t.contains("店") }
        }
        val amtCenterY = (amountNode.top + amountNode.bottom) / 2
        val primary = candNodes.sortedWith(
            compareBy<ScreenTextNode> {
                if (((it.top + it.bottom) / 2) < amtCenterY) 0 else 1
            }.thenBy { Math.abs(((it.top + it.bottom) / 2) - amtCenterY) }
        ).firstOrNull()
            ?: return if (channel == "ALIPAY") "支付宝" else "微信支付"
        // 若主商户节点上方紧邻一行折行文本（如公司全称+分店名），合并为完整商户名
        val prevLine = candNodes.filter { it !== primary && it.bottom <= primary.top + 8 }
            .sortedByDescending { it.bottom }
            .firstOrNull { prev ->
                val gap = primary.top - prev.bottom
                val h = (primary.bottom - primary.top).coerceAtLeast(18)
                gap in -4..(h * 1.1).toInt().coerceAtLeast(24) &&
                    prev.text.length + primary.text.length <= 42 &&
                    Math.abs(prev.left - primary.left) <= 120
            }
        return if (prevLine != null) "${prevLine.text.trim()}${primary.text.trim()}" else primary.text.trim()
    }
}
