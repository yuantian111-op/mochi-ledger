package com.mochi.ledger.parser

data class ScreenshotBillResult(
    val channel: String, // "WECHAT" / "ALIPAY"
    val items: List<ScreenBillItem>,
    val pageType: String
)

/**
 * 截图 OCR 文本 → 账单条目（纯 Kotlin，可 JVM 单测）。
 * 输入是本地 OCR 识别出的带坐标文本行/词块（与无障碍节点同构的 ScreenTextNode），
 * 复用已验证的 PaymentPageParser（支付成功页 / 账单详情页 / 账单列表页）。
 */
object ScreenshotBillParser {
    fun toParsedTx(item: ScreenBillItem) = ParsedTx(
        item.kind, item.amountCents, item.merchant, item.payMethod, item.pseudoOrderNo, item.occurredAt
    )

    private val BARE_AMOUNT_RE = Regex("^[+\\-−]?[0-9]{1,7}(?:,[0-9]{3})*\\.[0-9]{2}$")
    private val WECHAT_STRONG = listOf("微信支付", "零钱通", "零钱", "财付通")
    private val ALIPAY_STRONG = listOf("支付宝", "花呗", "余额宝", "蚂蚁")

    /** OCR 常把「¥」识别丢：纯金额行补回 ¥ 前缀，交给统一金额节点解析 */
    fun normalizeNodes(nodes: List<ScreenTextNode>): List<ScreenTextNode> =
        nodes.map { n ->
            val t = n.text.trim()
            if (BARE_AMOUNT_RE.matches(t)) n.copy(text = "¥$t") else n
        }

    /**
     * 截图没有包名可判断渠道，按票面支付方式线索推断：
     * 零钱/零钱通/财付通/微信支付 → 微信；花呗/余额宝/支付宝 → 支付宝；无线索默认按微信处理（截图兜底主要面向被无障碍限制的微信）。
     */
    fun detectChannel(text: String): String {
        val we = WECHAT_STRONG.any { text.contains(it) } || text.contains("微信")
        val ali = ALIPAY_STRONG.any { text.contains(it) }
        return when {
            we && !ali -> "WECHAT"
            ali && !we -> "ALIPAY"
            we && ali -> if (WECHAT_STRONG.any { text.contains(it) }) "WECHAT" else "ALIPAY"
            else -> "WECHAT"
        }
    }

    fun parse(nodes: List<ScreenTextNode>, refTimeMs: Long, screenWidth: Int): ScreenshotBillResult? {
        val cleaned = normalizeNodes(nodes).filter { it.text.isNotBlank() }
        if (cleaned.isEmpty()) return null
        val joined = cleaned.joinToString("\n") { it.text.trim() }
        val channel = detectChannel(joined)
        return when (val r = PaymentPageParser.parse(cleaned, channel, refTimeMs, screenWidth.coerceAtLeast(720))) {
            is PageAutoResult.PaymentSuccess -> ScreenshotBillResult(channel, listOf(r.item), r.pageType)
            is PageAutoResult.BillListItems -> {
                val valid = r.items.filter { !it.skip }.take(20)
                if (valid.isEmpty()) null else ScreenshotBillResult(channel, valid, "BILL_LIST")
            }
            else -> null
        }
    }
}
