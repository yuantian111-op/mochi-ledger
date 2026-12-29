package com.mochi.ledger.parser

import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId

/**
 * 无障碍自动监听解析器：
 * 1) 支付成功页 / 付款完成页 / 收款到账页 → 无感实时自动入账
 * 2) 零钱/余额提现结果页、零钱通/余额宝互转、信用卡还款结果页 → 自动识别并保留内部互转关键词由 DedupEngine 标为 EXCLUDED
 * 3) 微信/支付宝单笔账单详情页 → 精确提取真实单号、时间、金额、商户与支付方式
 * 4) 用户自己打开账单列表页时 → 顺路静默抓当前屏（不翻页、不打扰）
 * 5) 严格排除聊天页等含「支付成功」「提现成功」字样但非真实页面的误触发
 */
sealed class PageAutoResult {
    /** 支付、收款、提现结果或单笔账单详情页 */
    data class PaymentSuccess(val item: ScreenBillItem, val pageType: String) : PageAutoResult()
    /** 用户当前就在账单明细列表页（顺路静默抓当前屏） */
    data class BillListItems(val items: List<ScreenBillItem>) : PageAutoResult()
    /** 不是可自动入账的页面 */
    object None : PageAutoResult()
}

object PaymentPageParser {
    private val AMOUNT_TOKEN_RE = Regex("^[+\\-−]?[¥￥]?\\s*[0-9]{1,7}(?:,[0-9]{3})*\\.[0-9]{2}\\s*元?$")
    private val AMOUNT_ANY_RE = Regex("([0-9]{1,7}(?:,[0-9]{3})*\\.[0-9]{2})")
    private val PURE_SYMBOL_RE = Regex("^[¥￥\\-−+]$")
    private val PURE_AMOUNT_AFTER_SYMBOL_RE = Regex("^[¥￥]?\\s*[0-9]{1,7}(?:,[0-9]{3})*\\.[0-9]{2}\\s*元?$")
    private val ORDER_NO_TOKEN_RE = Regex("(?<![A-Za-z0-9])(?=[A-Za-z0-9]*\\d)[A-Za-z0-9]{10,48}(?![A-Za-z0-9])")

    private val PAY_SUCCESS_WORDS = listOf("支付成功", "付款成功", "已支付", "支付完成", "交易成功")
    private val COLLECT_WORDS = listOf("收款到账", "收款成功", "已收钱", "已存入零钱", "二维码收款到账", "微信收款")

    private val WITHDRAWAL_STRONG_RESULT_TITLES = listOf(
        "零钱提现申请已提交", "提现申请已提交", "提现发起成功", "提现已提交",
        "零钱通转入成功", "转入零钱通成功", "零钱通转出成功",
        "余额宝转入成功", "余额宝转出成功", "信用卡还款成功", "还款成功",
        "余额充值成功", "零钱充值成功"
    )
    private val WITHDRAWAL_TITLE_WORDS = listOf(
        "零钱提现申请已提交", "提现申请已提交", "提现发起成功", "提现已提交", "提现成功",
        "零钱提现已到账", "提现到账", "零钱提现", "余额提现", "提现到银行卡",
        "零钱通转入成功", "转入零钱通成功", "零钱通转出成功",
        "余额宝转入成功", "余额宝转出成功", "信用卡还款成功", "还款成功",
        "余额充值成功", "零钱充值成功", "充值成功"
    )
    private val WITHDRAWAL_RESULT_CONFIRM_WORDS = listOf(
        "申请已提交", "发起成功", "提现成功", "充值成功", "充值完成", "已充值", "已到账",
        "转入成功", "转出成功",
        "还款成功", "提现已到账", "提现到账", "到账银行卡", "提现金额", "服务费", "手续费", "预计"
    )
    private val WITHDRAWAL_ANCHORS = listOf(
        "提现金额", "充值金额", "到账银行卡", "收款银行", "储蓄卡", "银行卡", "预计", "到账时间",
        "服务费", "手续费", "完成", "零钱", "零钱通", "余额宝", "余额充值", "零钱充值", "余额", "信用卡", "查看账单", "返回"
    )
    private val WITHDRAWAL_PAID_LABELS = listOf(
        "提现金额", "充值金额", "转入金额", "转出金额", "还款金额", "实付金额", "实付", "实扣金额", "实扣"
    )
    private val PAY_PAID_LABELS = listOf(
        "实付金额", "实付", "实扣金额", "实扣", "实际支付", "实际扣款", "支付金额", "交易金额", "收款金额", "转账金额"
    )

    private val DETAIL_FIELD_LABELS = listOf(
        "当前状态", "支付时间", "转账时间", "提现时间", "充值时间", "退款时间", "收款时间", "创建时间", "申请时间",
        "交易单号", "商户单号", "订单号", "提现单号", "转账单号",
        "支付方式", "付款方式", "付款银行", "收款银行", "到账银行卡", "提现银行",
        "商品", "商品说明", "收款方全称", "商户全称", "到账时间", "账单分类",
        "提现金额", "服务费", "账单详情"
    )
    private val DETAIL_STRONG_KEYS = listOf("当前状态", "交易单号", "商户单号", "订单号", "提现单号", "转账单号")
    private val DETAIL_REQUIRED_STRONG_FIELDS = listOf(
        "当前状态", "交易单号", "提现单号", "转账单号", "商户单号",
        "支付时间", "提现时间", "充值时间", "退款时间", "转账时间", "收款时间",
        "账单详情", "商户全称", "收款方全称", "到账时间"
    )
    private val DETAIL_CLOSED_WORDS = listOf("交易关闭", "已撤销", "支付失败", "待支付")
    private val DETAIL_REFUND_WORDS = listOf("退款成功", "已退款", "已全额退款")

    /** 支付成功页常见的辅助锚点（至少命中其一才视为真实支付结果页） */
    private val PAY_PAGE_ANCHORS = listOf(
        "支付方式", "付款方式", "零钱", "银行卡", "花呗", "账单详情", "查看账单详情",
        "完成", "商家", "收款方", "交易单号", "商户单号", "付款方", "已收钱", "存入零钱", "微信支付", "支付宝"
    )

    /** 聊天/输入界面特征：出现这些一律不自动入账，防止聊天文字误触发 */
    private val CHAT_PAGE_SIGNS = listOf(
        "按住 说话", "按住说话", "发送消息", "输入消息", "聊天信息", "撤回了一条消息", "拍了拍", "语音通话", "视频通话"
    )

    /** 非交易界面内容反证拦截：Mochi 自身界面、电商/外卖/待付款订单页、理财/视频/社交页 */
    private val NON_TX_CONTENT_BLOCKLIST = listOf(
        // Mochi 自身界面自免疫
        "Mochi 记账", "本月净支出", "左滑账单", "自动记账故障诊断", "再省一点点就够啦",
        // 电商/外卖/点餐/待付款页
        "加入购物车", "立即购买", "去结算", "提交订单", "立即支付", "确认付款",
        "选规格", "月售", "起送", "配送费", "购物车", "待付款", "等待买家付款",
        "去付款", "立即抢购", "领券购买", "商品评价", "店铺首页",
        // 理财/视频/社交页
        "七日年化", "近一年涨跌幅", "单位净值", "涨跌幅", "发弹幕", "投币", "播放", "粉丝", "点赞"
    )

    private val BILL_LIST_CHROME_KEYWORDS = listOf(
        "筛选交易", "查找交易", "收支统计", "全部交易类型", "月账单", "年账单",
        "本月支出", "本月收入", "合计支出", "合计收入"
    )
    private val SUMMARY_EXPENSE_RE = Regex("支出\\s*[¥￥]?\\s*[0-9]+(?:,[0-9]{3})*\\.[0-9]{2}")
    private val SUMMARY_INCOME_RE = Regex("收入\\s*[¥￥]?\\s*[0-9]+(?:,[0-9]{3})*\\.[0-9]{2}")
    private val NET_SPEED_UNIT_RE = Regex("(?i)(?:[KM]?B/s)")

    private val BILL_LIST_FEATURE_WORDS = listOf(
        "账单", "全部交易类型", "月账单", "商户消费", "扫二维码付款", "二维码收款",
        "转账", "零钱提现", "支出", "收入", "今天", "昨天"
    )
    private val BILL_LIST_DATE_HEADER_RE = Regex("(?:\\d{4}年)?\\d{1,2}月\\d{1,2}日")
    private val BILL_LIST_TIME_EVIDENCE_RE = Regex("(\\d{1,2}:\\d{2}|\\d{1,2}月\\d{1,2}日|\\d{4}[-/年]\\d{1,2}[-/月]\\d{1,2}|\\d{1,2}-\\d{1,2})")

    private val TX_RESULT_OR_DETAIL_ANCHORS = listOf(
        "支付成功", "付款成功", "已支付", "充值成功", "提现申请已提交", "提现成功",
        "当前状态", "交易单号", "提现单号", "订单号", "商户单号",
        "收款成功", "收款到账", "转账成功", "还款成功",
        "零钱通转入成功", "零钱通转出成功", "余额宝转入成功", "余额宝转出成功"
    )
    private val ASSET_OVERVIEW_KEYWORDS = listOf(
        "可用余额", "账户余额", "总资产", "零钱余额", "我的零钱", "余额(元)", "余额（元）"
    )
    private val ASSET_ACTION_KEYWORDS = listOf("充值", "提现", "转入", "转出")
    private val INPUT_AMOUNT_KEYWORDS = listOf("充值方式", "充值金额", "转入金额", "付款金额", "提现金额", "转账金额")
    private val KEYPAD_DIGIT_SET = setOf("1", "2", "3", "4", "5", "6", "7", "8", "9")
    private val TIMESTAMP_ROW_RE = Regex("(\\d{1,2}:\\d{2}|\\d{1,2}月\\d{1,2}日|\\d{4}[-/年]\\d{1,2}[-/月]\\d{1,2}|\\d{1,2}-\\d{1,2}\\s+\\d{1,2}:\\d{2})")

    /**
     * 拦截非交易资产/余额总览页与数字键盘金额输入页，防止把「可用余额」「|余额」等误记为收支。
     */
    fun isNonTransactionAssetOrInputPage(nodes: List<ScreenTextNode>, joined: String): Boolean {
        if (joined.isBlank()) return false
        val hasTxAnchor = TX_RESULT_OR_DETAIL_ANCHORS.any { joined.contains(it) }
        if (hasTxAnchor) return false

        // 1) 资产/余额总览页
        val hasAssetKeyword = ASSET_OVERVIEW_KEYWORDS.any { joined.contains(it) }
        if (hasAssetKeyword) {
            val hasActionBtn = ASSET_ACTION_KEYWORDS.any { joined.contains(it) }
            val timestampedCount = nodes.count { n -> TIMESTAMP_ROW_RE.containsMatchIn(n.text.trim()) }
            if (hasActionBtn || timestampedCount < 2) {
                return true
            }
        }

        // 2) 数字键盘金额输入页（独立节点包含 1..9 中至少 7 个 + 输入提示词 + 无成交状态词）
        val hasInputKeyword = INPUT_AMOUNT_KEYWORDS.any { joined.contains(it) }
        if (hasInputKeyword) {
            val distinctDigits = nodes.map { it.text.trim() }.filter { it in KEYPAD_DIGIT_SET }.toSet()
            if (distinctDigits.size >= 7) {
                return true
            }
        }
        return false
    }

    /** 支付结果页里会出现的非商户噪声文本 */
    private val RESULT_PAGE_NOISE = setOf(
        "支付成功", "付款成功", "已支付", "支付完成", "交易成功", "完成", "查看账单详情", "账单详情",
        "交易详情", "交易详情>", "交易详情〉", "账单详情>", "账单详情〉",
        "商家小程序", "小程序", "账单服务", "联系商家", "对订单有疑惑", "发起群收款", "在此商户的交易", "申请电子凭证", "收单机构", "服务",
        "微信支付", "支付宝", "商家", "收款方", "付款方", "支付方式", "付款方式", "交易单号", "商户单号", "订单号",
        "收款成功", "收款到账", "已收钱", "已存入零钱", "微信收款", "二维码收款到账", "当前状态", "零钱", "余额",
        "银行卡", "花呗", "信用卡", "继续付款", "再付一笔", "返回商家", "知道了", "好的", "查看零钱明细", "查看账单",
        "零钱通", "余额宝", "微信零钱", "零钱余额", "账户余额", "零钱通支付",
        "账单", "全部账单", "商品", "商品说明", "支付时间", "转账时间", "提现时间", "收款时间", "创建时间",
        "到账时间", "预计到账", "到账银行卡", "收款银行", "提现银行", "付款银行", "服务费", "手续费", "账单分类",
        "提现金额", "转入金额", "转出金额", "还款金额", "收款方全称", "商户全称",
        "提现单号", "转账单号", "申请时间", "零钱提现申请已提交", "预计2小时内到账",
        "退款成功", "已退款", "已全额退款", "提现已到账", "已到账", "申请已提交", "提现发起成功", "返回"
    )
    private val MERCHANT_LABELS = listOf("商户全称", "收款方全称", "商家", "收款方", "收款商户", "付款给", "商户名称")
    private val ORDER_NO_LABELS = listOf("交易单号", "订单号", "商户单号", "提现单号", "转账单号")
    private val WITHDRAWAL_BANK_LABELS = listOf("到账银行卡", "收款银行", "提现银行", "付款银行", "支付方式", "付款方式")

    private val EXTRA_INTERFERENCE_LABELS = listOf(
        "预计可省", "最高立减", "满减", "立减", "优惠券", "金币", "积分"
    )
    private val TRADE_TIME_LINE_LABELS = listOf(
        "支付时间", "交易时间", "转账时间", "提现时间", "充值时间", "退款时间", "申请时间", "到账时间", "收款时间", "创建时间"
    )
    private val NON_TX_TIME_SKIP_WORDS = listOf(
        "预计到账", "有效期", "截止", "到期", "活动"
    )
    private val FULL_DATETIME_RE = Regex("(\\d{4})\\s*[年\\-/]\\s*(\\d{1,2})\\s*[月\\-/]\\s*(\\d{1,2})\\s*日?\\s*(\\d{1,2})\\s*:\\s*(\\d{2})(?:\\s*:\\s*(\\d{2}))?")
    private val ALIPAY_STRONG_CHANNEL_WORDS = listOf("支付宝", "花呗", "余额宝", "蚂蚁财富")
    private val WECHAT_ANY_CHANNEL_WORDS = listOf("微信支付", "微信零钱", "零钱通", "微信收款", "财付通")
    private val WECHAT_STRONG_CHANNEL_WORDS = listOf("微信支付", "微信零钱", "零钱通", "微信收款")
    private val ALIPAY_ANY_CHANNEL_WORDS = listOf("支付宝", "花呗", "余额宝")

    /**
     * 校验 OCR 识别文本与触发截图的目标 App 渠道是否一致，杜绝跨渠道来源错乱。
     */
    internal fun isChannelConsistentWithOcrText(expectedChannel: String, joinedText: String): Boolean {
        if (joinedText.isBlank()) return true
        return when (expectedChannel.uppercase()) {
            "WECHAT" -> !(ALIPAY_STRONG_CHANNEL_WORDS.any { joinedText.contains(it) } &&
                WECHAT_ANY_CHANNEL_WORDS.none { joinedText.contains(it) })
            "ALIPAY" -> !(WECHAT_STRONG_CHANNEL_WORDS.any { joinedText.contains(it) } &&
                ALIPAY_ANY_CHANNEL_WORDS.none { joinedText.contains(it) })
            else -> true
        }
    }

    private fun filterAllInterference(
        amountNodes: List<ScreenTextNode>,
        allNodes: List<ScreenTextNode>
    ): List<ScreenTextNode> {
        val base = ScreenBillParser.filterInterferenceAmountNodes(amountNodes, allNodes)
        return base.filter { n ->
            val isPaid = ScreenBillParser.isRowLabeled(n, allNodes, PAY_PAID_LABELS + WITHDRAWAL_PAID_LABELS)
            val isExtraInterf = ScreenBillParser.isRowLabeled(n, allNodes, EXTRA_INTERFERENCE_LABELS)
            isPaid || !isExtraInterf
        }
    }

    private val NEAR_MISS_KEYWORDS = listOf(
        "支付成功", "付款成功", "提现", "交易单号", "当前状态", "收款到账"
    )

    /**
     * 预处理：合并新版微信/支付宝中被拆分为独立节点的货币符号/正负号与纯数字金额。
     * 例：「¥」+「100.00」→「¥100.00」，「-」+「¥19.90」→「-¥19.90」。
     */
    internal fun mergeAdjacentCurrencyNodes(rawNodes: List<ScreenTextNode>): List<ScreenTextNode> {
        if (rawNodes.size < 2) return rawNodes
        // 执行两轮：第一轮合并 ¥/￥ + 数字，第二轮合并 -/−/+ + (¥)数字
        var current = rawNodes
        for (pass in 0..1) {
            val symbolSet = if (pass == 0) setOf("¥", "￥") else setOf("-", "−", "+")
            val consumed = BooleanArray(current.size)
            val result = ArrayList<ScreenTextNode>(current.size)
            for (i in current.indices) {
                if (consumed[i]) continue
                val n = current[i]
                val nt = n.text.trim()
                if (nt in symbolSet) {
                    val h1 = (n.bottom - n.top).coerceAtLeast(1)
                    var bestIdx = -1
                    var bestGap = Int.MAX_VALUE
                    for (j in current.indices) {
                        if (j == i || consumed[j]) continue
                        val cand = current[j]
                        val ct = cand.text.trim()
                        if (!PURE_AMOUNT_AFTER_SYMBOL_RE.matches(ct)) continue
                        if (pass == 0 && (ct.startsWith("¥") || ct.startsWith("￥"))) continue
                        val h2 = (cand.bottom - cand.top).coerceAtLeast(1)
                        val maxH = maxOf(h1, h2)
                        val yDiff = kotlin.math.abs(n.centerY - cand.centerY)
                        val gapX = cand.left - n.right
                        if (yDiff <= maxOf(24, maxH / 2) && gapX in 0..40 && gapX < bestGap) {
                            bestGap = gapX
                            bestIdx = j
                        }
                    }
                    if (bestIdx >= 0) {
                        val right = current[bestIdx]
                        consumed[i] = true
                        consumed[bestIdx] = true
                        result.add(
                            ScreenTextNode(
                                text = "$nt${right.text.trim()}",
                                left = minOf(n.left, right.left),
                                top = minOf(n.top, right.top),
                                right = maxOf(n.right, right.right),
                                bottom = maxOf(n.bottom, right.bottom)
                            )
                        )
                        continue
                    }
                }
                result.add(n)
            }
            current = result
        }
        return current
    }

    /** 供无障碍服务判断 None 结果是否属于疑似支付页（排除聊天页与非交易反证页）。 */
    fun isNearMissCandidate(rawNodes: List<ScreenTextNode>): Boolean {
        val joined = rawNodes.mapNotNull { it.text.trim().takeIf(String::isNotEmpty) }.joinToString("\n")
        if (joined.isEmpty()) return false
        if (CHAT_PAGE_SIGNS.any { joined.contains(it) }) return false
        if (NON_TX_CONTENT_BLOCKLIST.any { joined.contains(it) }) return false
        return NEAR_MISS_KEYWORDS.any { joined.contains(it) }
    }

    /**
     * 识别账单列表页独有顶栏/统计栏特征（或滑动过渡动画残影），命中时绝不进入单笔结果页/详情页解析。
     */
    internal fun isBillListChromePresent(joined: String): Boolean {
        if (joined.isBlank()) return false
        if (BILL_LIST_CHROME_KEYWORDS.any { joined.contains(it) }) return true
        return SUMMARY_EXPENSE_RE.containsMatchIn(joined) && SUMMARY_INCOME_RE.containsMatchIn(joined)
    }

    /** 账单列表准入门禁（仅用于主动截图导入防误判价格表/菜单/理财页）。 */
    internal fun isPlausibleBillListPage(
        nodes: List<ScreenTextNode>,
        joined: String,
        items: List<ScreenBillItem>
    ): Boolean {
        if (items.size < 2) return false
        val hasBillFeature = BILL_LIST_FEATURE_WORDS.any { joined.contains(it) } ||
            BILL_LIST_DATE_HEADER_RE.containsMatchIn(joined)
        if (!hasBillFeature) return false
        return nodes.any { BILL_LIST_TIME_EVIDENCE_RE.containsMatchIn(it.text.trim()) }
    }

    /**
     * 解析当前屏幕文本节点。
     * @param screenWidth 用于账单列表顺路抓解析
     */
    fun parse(rawNodes: List<ScreenTextNode>, channel: String, refTimeMs: Long, screenWidth: Int = 1080): PageAutoResult {
        val nodes = mergeAdjacentCurrencyNodes(rawNodes)
        val texts = nodes.map { it.text.trim() }.filter { it.isNotEmpty() }
        if (texts.isEmpty()) return PageAutoResult.None
        val joined = texts.joinToString("\n")

        // 0) 聊天页/输入页直接放弃，绝不误记（零妥协）
        if (CHAT_PAGE_SIGNS.any { joined.contains(it) }) return PageAutoResult.None

        // 0.2) Mochi 自身界面、电商/外卖/待付款、理财/视频/社交页硬反证拦截
        if (NON_TX_CONTENT_BLOCKLIST.any { joined.contains(it) }) return PageAutoResult.None

        // 0.5) 资产/余额总览页与金额输入键盘页直接放弃，绝不把余额数字误记为消费
        if (isNonTransactionAssetOrInputPage(nodes, joined)) return PageAutoResult.None

        // 0.8) 账单列表页或滑动动画过渡帧：跳过步骤 1~4 单笔页识别，仅允许步骤 5 供手动截图导入
        if (!isBillListChromePresent(joined)) {
            val hasStrongDetailKey = DETAIL_STRONG_KEYS.any { joined.contains(it) }
            val isStrongWithdrawalResult = WITHDRAWAL_STRONG_RESULT_TITLES.any { joined.contains(it) }

            // 1) 强提现/内部互转结果页（无「当前状态/交易单号/商户单号/订单号」详情字段时优先走 WITHDRAWAL_PAGE）
            if (isStrongWithdrawalResult && !hasStrongDetailKey) {
                tryParseWithdrawalPage(nodes, joined, channel, refTimeMs)?.let { return it }
            }

            // 2) 单笔账单详情页（含消费详情页与提现详情页）
            tryParseBillDetailPage(nodes, joined, channel, refTimeMs, screenWidth)?.let { return it }

            // 3) 常规提现/零钱通/余额宝/信用卡还款结果页
            tryParseWithdrawalPage(nodes, joined, channel, refTimeMs)?.let { return it }

            // 4) 支付成功页 / 收款到账页（兼容多金额同屏，按优先级选中主实付金额）
            val hasPaySuccess = PAY_SUCCESS_WORDS.any { joined.contains(it) }
            val hasCollect = COLLECT_WORDS.any { joined.contains(it) }
            if (hasPaySuccess || hasCollect) {
                val rawAmountNodes = extractAmountNodes(nodes)
                val filteredAmountNodes = filterAllInterference(rawAmountNodes, nodes)
                val inlinePaidNodes = findInlinePaidNodes(nodes, PAY_PAID_LABELS)
                val hasAnchor = PAY_PAGE_ANCHORS.any { joined.contains(it) }
                if (hasAnchor && (filteredAmountNodes.isNotEmpty() || inlinePaidNodes.isNotEmpty() || rawAmountNodes.isNotEmpty())) {
                    val anchorNode = when {
                        filteredAmountNodes.size == 1 -> filteredAmountNodes[0]
                        inlinePaidNodes.size == 1 -> inlinePaidNodes[0]
                        else -> pickPrimaryAmountNode(nodes, filteredAmountNodes, inlinePaidNodes, PAY_PAID_LABELS)
                            ?: if (rawAmountNodes.size == 1 && !ScreenBillParser.isRowLabeled(rawAmountNodes[0], nodes, EXTRA_INTERFERENCE_LABELS)) {
                                rawAmountNodes[0]
                            } else null
                    }
                    if (anchorNode != null) {
                        val amtCents: Long = extractAmountCentsFromNode(anchorNode)
                            ?: (if (rawAmountNodes.size == 1 && filteredAmountNodes.isNotEmpty()) AnchoredAmountExtractor.extract(joined) else null)
                            ?: 0L
                        if (amtCents > 0L) {
                            val merchant = extractResultMerchant(nodes, anchorNode, joined, channel)
                            val kind = if (hasCollect && !hasPaySuccess) ParsedKind.INCOME else ParsedKind.EXPENSE
                            val occurredAt = extractOccurredTimeOrFallback(joined, refTimeMs, isLiveResultPage = true)
                            val pseudo = ScreenBillParser.buildPseudoOrderNo(channel, amtCents, occurredAt, merchant)
                            val payMethod = extractPayMethod(nodes, joined)
                            val realOrderNo = extractRealOrderNo(nodes, joined)
                            val item = ScreenBillItem(
                                merchant = merchant.take(50),
                                amountCents = amtCents,
                                kind = kind,
                                skip = false,
                                occurredAt = occurredAt,
                                note = listOfNotNull(
                                    payMethod?.let { "支付方式:$it" },
                                    if (kind == ParsedKind.INCOME) "收款到账" else "支付成功页自动记账"
                                ).joinToString("；"),
                                rawSummary = joined.take(160),
                                pseudoOrderNo = pseudo,
                                payMethod = payMethod,
                                realOrderNo = realOrderNo
                            )
                            return PageAutoResult.PaymentSuccess(item, if (hasCollect && !hasPaySuccess) "COLLECT_PAGE" else "PAY_SUCCESS_PAGE")
                        }
                    }
                }
            }
        }

        // 5) 账单列表页（需满足特征词/日期分组头且含时间证据，排除无时间戳纯价目表）
        val items = ScreenBillParser.parseScreen(nodes, channel, refTimeMs, screenWidth, requireTimestamp = true)
        if (isPlausibleBillListPage(nodes, joined, items)) return PageAutoResult.BillListItems(items)

        return PageAutoResult.None
    }

    private fun tryParseWithdrawalPage(
        nodes: List<ScreenTextNode>,
        joined: String,
        channel: String,
        refTimeMs: Long
    ): PageAutoResult.PaymentSuccess? {
        if (!WITHDRAWAL_TITLE_WORDS.any { joined.contains(it) }) return null
        if (!WITHDRAWAL_RESULT_CONFIRM_WORDS.any { joined.contains(it) }) return null
        if (!WITHDRAWAL_ANCHORS.any { joined.contains(it) }) return null
        if (DETAIL_CLOSED_WORDS.any { joined.contains(it) }) return null
        // 话费/手机/流量充值是真实消费，不得误判为内部余额/零钱充值
        val isPhoneTopUp = listOf("话费充值", "手机充值", "流量充值", "话费", "流量").any { joined.contains(it) }
        val isBareTopUpSuccess = joined.contains("充值成功") &&
            !joined.contains("提现") && !joined.contains("转入") && !joined.contains("转出") && !joined.contains("还款")
        if (isBareTopUpSuccess) {
            if (isPhoneTopUp) return null
            val isBalanceTopUp = listOf("余额充值", "零钱充值", "充值零钱", "充值至余额", "充值到零钱", "余额", "零钱")
                .any { joined.contains(it) }
            if (!isBalanceTopUp) return null
        }

        val rawAmountNodes = extractAmountNodes(nodes)
        val filteredAmountNodes = filterAllInterference(rawAmountNodes, nodes)
        val inlinePaidNodes = findInlinePaidNodes(nodes, WITHDRAWAL_PAID_LABELS)
        val anchorNode = pickPrimaryAmountNode(nodes, filteredAmountNodes, inlinePaidNodes, WITHDRAWAL_PAID_LABELS)
            ?: return null
        val amtCents = extractAmountCentsFromNode(anchorNode) ?: 0L
        if (amtCents <= 0L) return null

        val merchant = resolveInternalMerchant(joined, channel)
        val payMethod = extractBankCardPayMethod(nodes, joined)
        val kind = when {
            joined.contains("零钱通转出") || joined.contains("余额宝转出") ||
                joined.contains("提现已到账") || joined.contains("提现到账") -> ParsedKind.INCOME
            else -> ParsedKind.EXPENSE
        }
        val occurredAt = extractOccurredTimeOrFallback(joined, refTimeMs, isLiveResultPage = true)
        val pseudo = ScreenBillParser.buildPseudoOrderNo(channel, amtCents, occurredAt, merchant)
        val realOrderNo = extractRealOrderNo(nodes, joined)
        val summaryPrefix = if (joined.contains(merchant)) "" else "$merchant "
        val rawSummary = (summaryPrefix + joined).take(160)
        val item = ScreenBillItem(
            merchant = merchant.take(50),
            amountCents = amtCents,
            kind = kind,
            skip = false,
            occurredAt = occurredAt,
            note = listOfNotNull(payMethod?.let { "到账/账户:$it" }, "内部互转/提现自动识别").joinToString("；"),
            rawSummary = rawSummary,
            pseudoOrderNo = pseudo,
            payMethod = payMethod,
            realOrderNo = realOrderNo
        )
        return PageAutoResult.PaymentSuccess(item, "WITHDRAWAL_PAGE")
    }

    private fun tryParseBillDetailPage(
        nodes: List<ScreenTextNode>,
        joined: String,
        channel: String,
        refTimeMs: Long,
        screenWidth: Int
    ): PageAutoResult.PaymentSuccess? {
        val labelHitCount = countDistinctDetailLabels(nodes, joined)
        if (labelHitCount < 2) return null
        if (!DETAIL_REQUIRED_STRONG_FIELDS.any { joined.contains(it) }) return null
        if (DETAIL_CLOSED_WORDS.any { joined.contains(it) }) return null

        val hasStrongDetailKey = DETAIL_STRONG_KEYS.any { joined.contains(it) }
        // 排除账单列表页：无强详情键时若能解析出 >=2 笔独立账单，则判为列表页
        if (!hasStrongDetailKey) {
            val listItems = ScreenBillParser.parseScreen(nodes, channel, refTimeMs, screenWidth)
            if (listItems.size >= 2) return null
        } else {
            // 即使包含某些标签，若出现多个彼此独立且无干扰标签的主金额（带各自商户行），仍防止误判列表页
            val rawAmt = extractAmountNodes(nodes)
            val filtered = ScreenBillParser.filterInterferenceAmountNodes(rawAmt, nodes)
            val nonInterfCount = filtered.size
            if (nonInterfCount >= 3) {
                val listItems = ScreenBillParser.parseScreen(nodes, channel, refTimeMs, screenWidth)
                if (listItems.size >= 2) return null
            }
        }

        val rawAmountNodes = extractAmountNodes(nodes)
        val filteredAmountNodes = filterAllInterference(rawAmountNodes, nodes)
        val inlinePaidNodes = findInlinePaidNodes(nodes, PAY_PAID_LABELS + WITHDRAWAL_PAID_LABELS)
        val anchorNode = pickPrimaryAmountNode(
            nodes,
            filteredAmountNodes,
            inlinePaidNodes,
            PAY_PAID_LABELS + WITHDRAWAL_PAID_LABELS
        ) ?: return null
        val amtCents = extractAmountCentsFromNode(anchorNode) ?: 0L
        if (amtCents <= 0L) return null

        val isInternalDetail = isInternalDetailText(joined)
        val isRefund = DETAIL_REFUND_WORDS.any { joined.contains(it) }
        val amtText = anchorNode?.text?.trim().orEmpty()
        val hasIncomeSign = amtText.startsWith("+") ||
            (listOf("已收钱", "已存入零钱", "收款到账", "收款成功").any { joined.contains(it) } &&
                listOf("支出", "支付成功", "付款成功", "已支付").none { joined.contains(it) })
        val kind = when {
            isRefund -> ParsedKind.REFUND
            hasIncomeSign -> ParsedKind.INCOME
            else -> ParsedKind.EXPENSE
        }

        val merchant = if (isInternalDetail) {
            resolveInternalMerchant(joined, channel)
        } else {
            extractDetailMerchant(nodes, anchorNode, joined, channel)
        }
        val occurredAt = extractOccurredTimeOrFallback(joined, refTimeMs, isLiveResultPage = false)
        val payMethod = if (isInternalDetail) {
            extractBankCardPayMethod(nodes, joined)
        } else {
            extractPayMethod(nodes, joined)
        }
        val realOrderNo = extractRealOrderNo(nodes, joined)
        val pseudo = ScreenBillParser.buildPseudoOrderNo(channel, amtCents, occurredAt, merchant)
        val summaryPrefix = if (isInternalDetail && !joined.startsWith(merchant)) "$merchant " else ""
        val rawSummary = (summaryPrefix + joined).take(160)
        val item = ScreenBillItem(
            merchant = merchant.take(50),
            amountCents = amtCents,
            kind = kind,
            skip = false,
            occurredAt = occurredAt,
            note = listOfNotNull(
                payMethod?.let { "支付方式:$it" },
                realOrderNo?.let { "单号:$it" },
                "账单详情页解析"
            ).joinToString("；").take(80),
            rawSummary = rawSummary,
            pseudoOrderNo = pseudo,
            payMethod = payMethod,
            realOrderNo = realOrderNo
        )
        return PageAutoResult.PaymentSuccess(item, "BILL_DETAIL_PAGE")
    }

    private fun countDistinctDetailLabels(nodes: List<ScreenTextNode>, joined: String): Int {
        val hits = mutableSetOf<String>()
        for (label in DETAIL_FIELD_LABELS) {
            if (label == "商品") {
                val hasStandaloneGoods = nodes.any { n ->
                    val t = n.text.trim()
                    t == "商品" || (t.startsWith("商品") && !t.startsWith("商品说明") && !t.startsWith("商品总价") && t.contains(Regex("[:：\\s]")))
                }
                if (hasStandaloneGoods) hits.add("商品")
            } else if (joined.contains(label)) {
                hits.add(label)
            }
        }
        return hits.size
    }

    private fun isInternalDetailText(joined: String): Boolean =
        listOf(
            "零钱提现", "余额提现", "提现到银行卡", "提现成功", "提现已到账", "提现到账", "提现银行", "提现单号",
            "零钱通转入", "转入零钱通", "零钱通转出", "余额宝转入", "转入余额宝", "余额宝转出",
            "信用卡还款", "花呗还款", "还款成功",
            "零钱充值", "余额充值", "充值零钱", "充值至余额", "充值到零钱"
        ).any { joined.contains(it) } ||
            (joined.contains("申请时间") && joined.contains("提现"))

    private fun resolveInternalMerchant(joined: String, channel: String): String = when {
        joined.contains("零钱通转入") || joined.contains("转入零钱通") -> "零钱通转入"
        joined.contains("零钱通转出") || joined.contains("转出零钱通") -> "零钱通转出"
        joined.contains("余额宝转入") || joined.contains("转入余额宝") -> "余额宝转入"
        joined.contains("余额宝转出") || joined.contains("转出余额宝") -> "余额宝转出"
        joined.contains("零钱充值") || (joined.contains("充值成功") && joined.contains("零钱") && !joined.contains("余额充值")) -> "零钱充值"
        joined.contains("余额充值") || (joined.contains("充值成功") && joined.contains("余额")) -> "余额充值"
        joined.contains("信用卡还款") || joined.contains("还款") -> "信用卡还款"
        joined.contains("余额提现") || (channel == "ALIPAY" && joined.contains("提现")) -> "余额提现"
        else -> "零钱提现"
    }

    private fun isVirtualNode(n: ScreenTextNode): Boolean =
        n.top == 0 && n.bottom == 0

    private fun isMostlyVirtual(nodes: List<ScreenTextNode>): Boolean =
        nodes.isNotEmpty() && nodes.count(::isVirtualNode) * 2 >= nodes.size

    private fun isNetworkSpeedContext(node: ScreenTextNode, allNodes: List<ScreenTextNode>): Boolean {
        if (NET_SPEED_UNIT_RE.containsMatchIn(node.text)) return true
        if (isVirtualNode(node)) {
            val idx = allNodes.indexOfFirst { it === node }
            if (idx >= 0) {
                val next = allNodes.getOrNull(idx + 1)?.text.orEmpty()
                if (NET_SPEED_UNIT_RE.containsMatchIn(next)) return true
            }
            return false
        }
        val h = (node.bottom - node.top).coerceAtLeast(16)
        return allNodes.any { other ->
            other !== node &&
                NET_SPEED_UNIT_RE.containsMatchIn(other.text) &&
                kotlin.math.abs(other.centerY - node.centerY) <= maxOf(24, h) &&
                (other.left - node.right in -12..140 || node.left - other.right in -12..140)
        }
    }

    private fun extractAmountNodes(nodes: List<ScreenTextNode>): List<ScreenTextNode> =
        nodes.filter { n ->
            val compact = n.text.trim().replace(" ", "")
            AMOUNT_TOKEN_RE.matches(compact) &&
                !isYearLikeAmount(compact) &&
                !isNetworkSpeedContext(n, nodes) &&
                (extractAmountCentsFromNode(n) ?: 0L) > 0L
        }

    private fun isYearLikeAmount(compact: String): Boolean {
        val num = AMOUNT_ANY_RE.find(compact)?.groupValues?.get(1) ?: return false
        return num.startsWith("20") && num.endsWith(".00") && num.length >= 7
    }

    private fun findInlinePaidNodes(nodes: List<ScreenTextNode>, labels: List<String>): List<ScreenTextNode> =
        nodes.filter { n ->
            val t = n.text.trim()
            labels.any { t.contains(it) } && (AnchoredAmountExtractor.extract(t) ?: 0L) > 0L
        }

    private fun pickPrimaryAmountNode(
        allNodes: List<ScreenTextNode>,
        filteredAmountNodes: List<ScreenTextNode>,
        inlinePaidNodes: List<ScreenTextNode>,
        preferredLabels: List<String>
    ): ScreenTextNode? {
        // 1) 内联带明确标签的实付/提现金额节点
        inlinePaidNodes.firstOrNull()?.let { return it }
        if (filteredAmountNodes.isEmpty()) return null
        // 2) 同行或正上方带明确标签的金额节点
        filteredAmountNodes.firstOrNull { ScreenBillParser.isRowLabeled(it, allNodes, preferredLabels) }?.let { return it }
        // 3) 视觉高度最大（主金额字号远大于底部小字），高度接近时取位置靠上（top 较小）
        val maxH = filteredAmountNodes.maxOf { (it.bottom - it.top).coerceAtLeast(0) }
        return filteredAmountNodes
            .filter { maxH - (it.bottom - it.top).coerceAtLeast(0) <= 4 }
            .minByOrNull { it.top }
            ?: filteredAmountNodes.maxByOrNull { (it.bottom - it.top).coerceAtLeast(0) }
    }

    private fun extractAmountCentsFromNode(node: ScreenTextNode): Long? {
        val text = node.text.trim()
        AnchoredAmountExtractor.extract(text)?.takeIf { it > 0L }?.let { return it }
        return AMOUNT_ANY_RE.find(text.replace(" ", ""))?.let { MoneyUtils.parseAbsToCents(it.groupValues[1]) }?.takeIf { it > 0L }
    }

    internal fun extractRealOrderNo(nodes: List<ScreenTextNode>, joined: String): String? {
        for (label in ORDER_NO_LABELS) {
            // 1) 同行内联（如 "交易单号：4200001234567890123456"）
            for (n in nodes) {
                val t = n.text.trim()
                val idx = t.indexOf(label)
                if (idx < 0) continue
                val after = t.substring(idx + label.length).trimStart(':', '：', ' ', '\t')
                ORDER_NO_TOKEN_RE.find(after)?.value?.let { return it }

                // 2) 虚拟节点按阅读顺序取紧邻下一节点；真实节点按同行右侧/下一行匹配
                if (isVirtualNode(n)) {
                    val idx = nodes.indexOfFirst { it === n }
                    if (idx >= 0) {
                        for (k in (idx + 1)..minOf(idx + 2, nodes.lastIndex)) {
                            ORDER_NO_TOKEN_RE.find(nodes[k].text.trim())?.value?.let { return it }
                        }
                    }
                    continue
                }
                val h = (n.bottom - n.top).coerceAtLeast(20)
                val sameRowTol = maxOf(24, h / 2 + 12)
                val rightCandidate = nodes.filter { other ->
                    other !== n &&
                        kotlin.math.abs(other.centerY - n.centerY) <= sameRowTol &&
                        other.left >= n.left
                }.sortedBy { it.left }.firstNotNullOfOrNull { other ->
                    ORDER_NO_TOKEN_RE.find(other.text.trim())?.value
                }
                if (rightCandidate != null) return rightCandidate

                val nextRowLimit = maxOf(60, h * 2)
                val belowCandidate = nodes.filter { other ->
                    other !== n && (other.top - n.bottom) in -4..nextRowLimit
                }.sortedBy { it.top }.firstNotNullOfOrNull { other ->
                    ORDER_NO_TOKEN_RE.find(other.text.trim())?.value
                }
                if (belowCandidate != null) return belowCandidate
            }
            // 4) 兜底从 joined 中跨行匹配
            val re = Regex("${Regex.escape(label)}\\s*[:：]?\\s*\\n?\\s*([A-Za-z0-9]{10,48})")
            re.find(joined)?.groupValues?.get(1)?.takeIf { token -> token.any(Char::isDigit) }?.let { return it }
        }
        return null
    }

    internal fun extractOccurredTimeOrFallback(
        joined: String,
        refTimeMs: Long,
        isLiveResultPage: Boolean = false
    ): Long {
        val zone = ZoneId.of("Asia/Shanghai")
        val refYear = Instant.ofEpochMilli(refTimeMs).atZone(zone).year
        val oneDayMs = 24L * 3_600_000L

        fun parseDateTime(line: String): Long? {
            val m = FULL_DATETIME_RE.find(line) ?: return null
            val y = m.groupValues[1].toIntOrNull() ?: return null
            val mo = m.groupValues[2].toIntOrNull() ?: return null
            val d = m.groupValues[3].toIntOrNull() ?: return null
            val h = m.groupValues[4].toIntOrNull() ?: return null
            val mi = m.groupValues[5].toIntOrNull() ?: return null
            val sec = m.groupValues.getOrNull(6)?.takeIf { it.isNotEmpty() }?.toIntOrNull() ?: 0
            return runCatching {
                LocalDate.of(y, mo, d).atTime(h, mi, sec.coerceIn(0, 59)).atZone(zone).toInstant().toEpochMilli()
            }.getOrNull()
        }

        fun fence(ts: Long): Long? {
            return if (isLiveResultPage) {
                if (kotlin.math.abs(ts - refTimeMs) <= oneDayMs) ts else null
            } else {
                val tsYear = Instant.ofEpochMilli(ts).atZone(zone).year
                if (tsYear in 2018..(refYear + 1) && ts <= refTimeMs + oneDayMs) ts else null
            }
        }

        val lines = joined.lines().map { it.trim() }.filter { it.isNotEmpty() }
        // 1) 优先从带交易时间标签的行提取（显式跳过含预计到账/有效期/截止/到期/活动的行）
        for (i in lines.indices) {
            val line = lines[i]
            if (NON_TX_TIME_SKIP_WORDS.any { line.contains(it) }) continue
            if (TRADE_TIME_LINE_LABELS.any { line.contains(it) }) {
                parseDateTime(line)?.let { ts -> fence(ts)?.let { return it } }
                val nextLine = lines.getOrNull(i + 1)
                val nextLineSafe = nextLine != null && NON_TX_TIME_SKIP_WORDS.none { nextLine.contains(it) }
                if (nextLineSafe) {
                    parseDateTime(nextLine)?.let { ts -> fence(ts)?.let { return it } }
                    parseDateTime("$line $nextLine")?.let { ts -> fence(ts)?.let { return it } }
                    val next2Line = lines.getOrNull(i + 2)
                    if (next2Line != null && NON_TX_TIME_SKIP_WORDS.none { next2Line.contains(it) }) {
                        parseDateTime("$nextLine $next2Line")?.let { ts -> fence(ts)?.let { return it } }
                    }
                }
            }
        }
        // 2) 兜底：从非干扰行提取首个合理完整日期时间（支持日期与时间跨行拆分）
        for (i in lines.indices) {
            val line = lines[i]
            if (NON_TX_TIME_SKIP_WORDS.any { line.contains(it) }) continue
            parseDateTime(line)?.let { ts -> fence(ts)?.let { return it } }
            val nextLine = lines.getOrNull(i + 1)
            if (nextLine != null && NON_TX_TIME_SKIP_WORDS.none { nextLine.contains(it) }) {
                parseDateTime("$line $nextLine")?.let { ts -> fence(ts)?.let { return it } }
            }
        }
        return refTimeMs
    }

    private fun extractBankCardPayMethod(nodes: List<ScreenTextNode>, joined: String): String? {
        extractLabeledFieldValue(nodes, joined, WITHDRAWAL_BANK_LABELS, maxLen = 28)?.let { v ->
            val cleaned = v.trimEnd('。', '，', ',')
            if (cleaned.isNotEmpty()) return cleaned.take(28)
        }
        Regex("((?:中国)?[\\u4e00-\\u9fa5]{2,8}银行(?:储蓄卡|信用卡)?\\s*[（(]\\d{4}[）)])").find(joined)?.let {
            return it.groupValues[1].replace(" ", "")
        }
        return extractPayMethod(nodes, joined)
    }

    private fun extractPayMethod(nodes: List<ScreenTextNode>, joined: String): String? {
        extractLabeledFieldValue(nodes, joined, listOf("支付方式", "付款方式"), maxLen = 24)?.let { v ->
            val cleaned = v.trimEnd('。', '，', ',')
            if (cleaned.isNotEmpty()) return cleaned.take(24)
        }
        for (kw in listOf("零钱通", "零钱", "花呗", "招商银行", "工商银行", "建设银行", "农业银行", "中国银行", "交通银行", "邮储银行", "信用卡", "储蓄卡", "银行卡")) {
            if (joined.contains(kw)) return kw
        }
        return null
    }

    private fun extractLabeledFieldValue(
        nodes: List<ScreenTextNode>,
        joined: String,
        labels: List<String>,
        maxLen: Int = 24
    ): String? {
        for (label in labels) {
            for (n in nodes) {
                val t = n.text.trim()
                if (t == label) {
                    // 纯标签，继续去右侧/下一节点取值
                } else if (
                    t.startsWith(label) &&
                    t.length > label.length &&
                    (t[label.length].isWhitespace() || t[label.length] == ':' || t[label.length] == '：')
                ) {
                    val inline = t.substring(label.length).trim().trimStart(':', '：', ' ', '\t')
                    if (inline.isNotEmpty() && inline.length <= maxLen) return inline
                } else {
                    continue
                }
                if (isVirtualNode(n)) {
                    val nIdx = nodes.indexOfFirst { it === n }
                    if (nIdx >= 0 && nIdx + 1 < nodes.size) {
                        val rv = nodes[nIdx + 1].text.trim()
                        if (rv.isNotEmpty() && rv.length <= maxLen && rv != label && !labels.contains(rv)) return rv
                    }
                    continue
                }
                val h = (n.bottom - n.top).coerceAtLeast(20)
                val sameRowTol = maxOf(22, h / 2 + 12)
                val rightNode = nodes.filter { other ->
                    other !== n &&
                        kotlin.math.abs(other.centerY - n.centerY) <= sameRowTol &&
                        other.left >= n.left
                }.minByOrNull { it.left }
                if (rightNode != null) {
                    val rv = rightNode.text.trim()
                    if (rv.isNotEmpty() && rv.length <= maxLen && rv != label) return rv
                }
            }
            val m = Regex("(?m)^[ \\t]*${Regex.escape(label)}(?:[ \\t]*[:：][ \\t]*|[ \\t]+)([^\\n]{1,$maxLen})$").find(joined)
            if (m != null) {
                val v = m.groupValues[1].trim()
                if (v.isNotEmpty() && !labels.contains(v)) return v
            }
        }
        return null
    }

    private fun isMerchantNoiseText(text: String): Boolean {
        val t = text.trim()
        if (t.isEmpty()) return true
        if (t in RESULT_PAGE_NOISE) return true
        if (t.contains("已成功付款") || t.contains("交易详情") || t.contains("账单详情")) return true
        if (NET_SPEED_UNIT_RE.containsMatchIn(t)) return true
        if (t.startsWith("收单机构")) return true
        if (t.endsWith(">") || t.endsWith("〉") || t.endsWith("›")) return true
        return false
    }

    private fun extractDetailMerchant(
        nodes: List<ScreenTextNode>,
        amountNode: ScreenTextNode?,
        joined: String,
        channel: String
    ): String {
        for (label in MERCHANT_LABELS) {
            val v = extractLabeledFieldValue(nodes, joined, listOf(label), maxLen = 30)
            if (!v.isNullOrBlank() && !isMerchantNoiseText(v) && !AMOUNT_TOKEN_RE.matches(v.replace(" ", ""))) {
                return v.trim()
            }
        }
        if (amountNode != null) {
            return extractResultMerchant(nodes, amountNode, joined, channel)
        }
        return if (channel == "ALIPAY") "支付宝" else "微信支付"
    }

    private fun extractResultMerchant(nodes: List<ScreenTextNode>, amountNode: ScreenTextNode, joined: String, channel: String = "WECHAT"): String {
        // 1) 带标签的商家名：「商家 瑞幸咖啡」同一行（行首严格匹配，防止截断「商家小程序」「联系商家」等复合词）
        for (label in MERCHANT_LABELS) {
            val m = Regex("(?m)^[ \\t]*${Regex.escape(label)}(?:[ \\t]*[:：][ \\t]*|[ \\t]+)([^\\n]{1,24})$").find(joined)
            val after = m?.groupValues?.get(1)?.trim()?.trimStart(':', '：', ' ', '\t')
            if (!after.isNullOrBlank() && after.length <= 24 && !isMerchantNoiseText(after) && !AMOUNT_TOKEN_RE.matches(after.replace(" ", ""))) {
                return after.trim()
            }
        }
        // 2) 以金额节点为锚，取垂直距离最近的非噪声文本（商户名通常在金额正上方；自动跳过顶部 ActionBar 标题；兼容 XWeb 虚拟节点）
        val mostlyVirtual = isMostlyVirtual(nodes)
        val payMethodValue = extractPayMethod(nodes, joined)?.trim()
        val bankCardLineRe = Regex("^[\\u4e00-\\u9fa5]{2,10}(?:储蓄卡|信用卡|借记卡|贷记卡)(?:\\s*[（(]\\d{4}[）)])?$")
        val candNodes = nodes.filter { n ->
            val t = n.text.trim()
            val centerY = (n.top + n.bottom) / 2
            t.length in 2..24 &&
                (mostlyVirtual || isVirtualNode(n) || centerY > 150) && // 跳过状态栏与 Activity 顶栏标题，放宽 XWeb 虚拟节点
                !isMerchantNoiseText(t) &&
                (payMethodValue == null || t != payMethodValue) &&
                !bankCardLineRe.matches(t) &&
                !DETAIL_FIELD_LABELS.any { t.startsWith(it) } &&
                !t.startsWith("支付方式") && !t.startsWith("付款方式") &&
                !t.startsWith("交易时间") && !t.startsWith("支付时间") &&
                !ScreenBillParser.isAmountLabelLine(t) &&
                !t.contains("成功") &&
                !t.contains("到账") &&
                !AMOUNT_TOKEN_RE.matches(t.replace(" ", "")) &&
                !Regex("^[0-9:\\-年月日/ ]+$").matches(t) &&
                !ORDER_NO_TOKEN_RE.matches(t) &&
                !PAY_SUCCESS_WORDS.any { t.contains(it) } &&
                !COLLECT_WORDS.any { t.contains(it) && !t.contains("咖啡") && !t.contains("店") }
        }
        if (mostlyVirtual) {
            return candNodes.firstOrNull()?.text?.trim()
                ?: if (channel == "ALIPAY") "支付宝" else "微信支付"
        }
        val amtCenterY = (amountNode.top + amountNode.bottom) / 2
        val primary = candNodes.sortedWith(
            compareBy<ScreenTextNode> {
                if (((it.top + it.bottom) / 2) < amtCenterY) 0 else 1
            }.thenBy { kotlin.math.abs(((it.top + it.bottom) / 2) - amtCenterY) }
        ).firstOrNull()
            ?: return if (channel == "ALIPAY") "支付宝" else "微信支付"
        // 若主商户节点上方紧邻一行较长折行文本（如公司全称+分店名），合并为完整商户名；
        // 排除 2~4 字头像 logo 艺术字（如「姜团」）及同名重复行（如「美团美团」）。
        val primaryText = primary.text.trim()
        val prevLine = candNodes.filter { it !== primary && it.bottom <= primary.top + 8 }
            .sortedByDescending { it.bottom }
            .firstOrNull { prev ->
                val prevText = prev.text.trim()
                val gap = primary.top - prev.bottom
                val h = (primary.bottom - primary.top).coerceAtLeast(18)
                prevText.length >= 5 &&
                    prevText != primaryText &&
                    gap in -4..(h * 1.1).toInt().coerceAtLeast(24) &&
                    prevText.length + primaryText.length <= 42 &&
                    kotlin.math.abs(prev.left - primary.left) <= 120
            }
        return if (prevLine != null) "${prevLine.text.trim()}$primaryText" else primaryText
    }
}
