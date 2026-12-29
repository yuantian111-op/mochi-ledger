package com.mochi.ledger.parser

import com.mochi.ledger.capture.CaptureDropReason
import com.mochi.ledger.domain.dedup.IngestInput
import com.mochi.ledger.domain.model.PKG_ALIPAY
import com.mochi.ledger.domain.model.PKG_WECHAT
import com.mochi.ledger.domain.model.SourceType

/** 进入账本前先过滤聊天、验证码、扣款预告等；回调和补扫共用同一入口。 */
object PaymentNotification {
    const val MAX_PAST_MS = 7L * 86_400_000L
    const val MAX_FUTURE_SKEW_MS = 60_000L

    private val titlePrefixRe = Regex("^\\[\\s*\\d+\\s*条\\s*]\\s*")
    private val titleSuffixRe = Regex("\\s*[(\\[（]\\s*\\d+\\s*[)\\]）]$")
    private val chatTitleRejectRe = Regex("聊天群|工作群|班级群|家族群|讨论组|群聊|闲聊|通知群|微信群")
    private val chatSenderColonRe = Regex("^([^\\n:：]{1,12})[:：]\\s*(?!\\d)")
    private val nonChatPrefixRe = Regex("^(?:消费|扣费|扣款|付款|支付|实付|实扣|转账|收款|退款)(?:成功|完成)?\\s+[¥￥]?\\d")
    private val paymentFieldPrefixes = listOf(
        "商户", "收款方", "付款方", "交易对方", "金额", "支付方式", "付款方式",
        "交易时间", "支付时间", "交易单号", "商户单号", "订单号", "备注", "服务商"
    )
    private val wechatStructuredBillFields = listOf(
        "商户", "收款方", "付款方", "支付方式", "付款方式",
        "交易单号", "商户单号", "订单号",
        "消费金额", "实付金额", "支付金额", "扣款金额", "收款金额",
        "微信支付凭证"
    )

    // 硬拒绝：无论是否含交易完成词，一律拦截（防验证码/失败交易/撤回消息/明确未完成态）
    private val hardReject = listOf(
        "验证码", "校验码", "动态密码", "动态码", "解压码", "支付密码",
        "登录确认", "登陆确认", "异地登录",
        "付款失败", "支付失败", "扣款失败", "退款失败", "支付未完成", "扣款未成功", "扣费失败",
        "已取消", "支付已取消", "转账已退还",
        "撤回了一条消息", "拍了拍",
        "退款申请已提交", "商家已同意退款申请"
    )

    // 待付/预告/未完成态拒绝：仅当正文含「明确已完成强词 + 金额」时才允许跳过（防止「将于明天扣款¥12.00」被裸「扣款」放行）
    private val pendingOrFutureReject = listOf(
        "登录", "登陆", "待付款", "待支付", "退款申请", "退款中", "预计到账",
        "付款请求", "申请收款", "即将扣", "将于", "即将到期", "续费提醒",
        "待领取", "请收款", "转账待确认", "待收款", "待入账", "预约扣款",
        "收款请求", "支付提醒：请", "未支付", "尚未支付", "扣款提醒：即将", "请尽快支付", "请及时支付",
        "额度调整", "账单已出", "本期账单",
        "提现申请已提交", "提现处理中"
    )

    // 营销尾缀软拒绝：真实付款（含强交易完成词/消费词 + 金额）携带积分/立减/优惠尾缀时放行
    private val marketingSoftReject = listOf(
        "优惠券", "红包封面", "立减金", "点击领取", "邀请你",
        "满减", "立减", "优惠", "活动", "积分"
    )

    private val unambiguousCompletedActions = listOf(
        "支付成功", "付款成功", "已支付", "已付款", "成功支付", "成功付款",
        "交易成功", "扣款成功", "已扣款", "成功扣款", "扣费成功", "已扣费",
        "支付完成", "微信支付凭证", "退款成功", "退款到账", "已退款", "原路退回",
        "收款到账", "收款成功", "收钱到账", "收钱", "已收钱", "已存入零钱",
        "收到转账", "向你转账", "转账到账", "转账已收款", "已收款",
        "已领取红包", "收到红包", "转账成功",
        "自动扣费成功", "自动续费成功", "缴费成功", "充值成功",
        "入账", "支出", "花呗消费", "花呗付款", "刷卡消费", "已消费",
        "支付了", "付款了", "消费了",
        "提现成功", "提现到账", "已提现", "提现已到账", "提现完成"
    )

    private val strongCompletedActions = unambiguousCompletedActions + listOf(
        "扣款", "扣费", "免密支付"
    )

    private val receiptIndicators = listOf(
        "支出", "消费", "付款", "支付", "扣款", "刷卡", "花呗", "零钱", "余额宝", "收款方", "商户",
        "收款金额", "付款金额", "交易金额", "扣款金额", "支付金额",
        "微信支付凭证", "微信收款", "已扣费", "免密支付", "工资入账",
        "零钱提现", "余额提现", "提现金额", "提现到银行卡", "收款银行", "到账银行卡"
    )

    private val contactTransferSignals = listOf(
        "[微信红包]", "微信红包", "收到转账", "向你转账", "已收款", "已收钱", "收钱", "已存入零钱", "转账已收款", "转账到账", "收到红包", "已领取红包"
    )

    private val directed = Regex(
        "(?:(?:您|你)?向\\s*(?![你您](?:\\s|转账|支付|付款))[^，。\\n]{1,40}?(?:支付了|付款了|转账了|支付|付款)" +
            "|(?:付款给|支付给|转账给)\\s*[^，。\\n]{1,40}?" +
            "|(?:通过|使用)[^，。\\n]{1,20}?(?:向[^，。\\n]{1,30}?)?(?:付款|支付))\\s*[:：]?\\s*(?:[¥￥\\$]|RMB|CNY|USD|人民币)?\\s*[0-9]",
        RegexOption.IGNORE_CASE
    )
    private val titleHints = listOf(
        "微信支付", "微信收款助手", "微信收款", "收款助手", "微信转账",
        "支付宝", "花呗", "余额宝", "账单", "动账", "消费提醒", "付款提醒", "消费通知", "支付消息", "扣费通知",
        "交易提醒", "交易通知", "支付凭证", "扣款通知", "收款通知",
        "付款成功", "支付成功", "收款到账", "退款到账", "账单通知", "转账通知",
        "服务通知", "支付通知", "红包到账", "收钱到账", "零钱通", "服务号", "公众号"
    )

    data class InspectionResult(
        val input: IngestInput?,
        val reason: CaptureDropReason?,
        val detail: String
    )

    fun normalizeTitle(title: String): String {
        return title.trim()
            .replace(titlePrefixRe, "")
            .replace(titleSuffixRe, "")
            .trim()
    }

    fun recent(posted: Long, now: Long): Boolean =
        posted > 0 && posted in (now - MAX_PAST_MS)..(now + MAX_FUTURE_SKEW_MS)

    fun build(
        pkg: String, title: String, body: String, key: String, posted: Long, now: Long,
        extras: Set<String>, parser: NotificationParser
    ): IngestInput? = inspectAndBuild(pkg, title, body, key, posted, now, extras, parser).input

    fun inspectAndBuild(
        pkg: String, title: String, body: String, key: String, posted: Long, now: Long,
        extras: Set<String>, parser: NotificationParser,
        allowUnlistedBankFallback: Boolean = true
    ): InspectionResult {
        val platform = pkg == PKG_WECHAT || pkg == PKG_ALIPAY
        val normalizedTitle = normalizeTitle(title)
        val unlistedBankFallback = !platform && pkg !in extras &&
            allowUnlistedBankFallback &&
            NotificationPrefilter.looksLikeUnlistedBankOrSmsNotification(normalizedTitle, body)
        if (!platform && pkg !in extras && !unlistedBankFallback) {
            return InspectionResult(null, CaptureDropReason.TITLE_MISMATCH, "非白名单包名")
        }
        if (!recent(posted, now)) {
            return InspectionResult(null, CaptureDropReason.REJECT_NOISE, "超出7天补查窗口或时间异常")
        }
        if (body.length + title.length > 4096) {
            return InspectionResult(null, CaptureDropReason.REJECT_NOISE, "通知文本过长")
        }

        val text = "$normalizedTitle\n$body"

        val hitHard = hardReject.firstOrNull { it in text }
        if (hitHard != null) {
            return InspectionResult(null, CaptureDropReason.REJECT_NOISE, "命中拦截词：$hitHard")
        }

        val hasAmount = AnchoredAmountExtractor.hasMoneySignal(text)
        val hasDirected = directed.containsMatchIn(text)
        val hasUnambiguousCompleted = unambiguousCompletedActions.any { it in text } || hasDirected
        val hasStrong = strongCompletedActions.any { it in text } || hasDirected
        val hasCompletedEvidence = hasStrong && hasAmount
        val hasUnambiguousEvidence = hasUnambiguousCompleted && hasAmount

        if (platform) {
            val trimmedBody = body.trimStart()
            val isChatGroupTitle = chatTitleRejectRe.containsMatchIn(normalizedTitle) || normalizedTitle.endsWith("群")
            val isChatLikeBody = titlePrefixRe.containsMatchIn(trimmedBody) ||
                (chatSenderColonRe.containsMatchIn(trimmedBody) &&
                    paymentFieldPrefixes.none { trimmedBody.startsWith(it) } &&
                    !nonChatPrefixRe.containsMatchIn(trimmedBody))

            if (pkg == PKG_WECHAT && isChatLikeBody) {
                return InspectionResult(null, CaptureDropReason.REJECT_NOISE, "疑似微信聊天消息")
            }

            val hasTitlePrefix = titlePrefixRe.containsMatchIn(title.trim())
            val titleMatched = titleHints.any { normalizedTitle.contains(it) } || normalizedTitle.startsWith("微信")
            val contactTransfer = pkg == PKG_WECHAT &&
                contactTransferSignals.any { it in text } &&
                !isChatGroupTitle &&
                !isChatLikeBody &&
                !hasTitlePrefix
            val hasStructuredBillEvidence = wechatStructuredBillFields.any { body.contains(it) } || hasDirected
            val wechatMerchantEvidence = pkg == PKG_WECHAT &&
                hasCompletedEvidence &&
                hasStructuredBillEvidence &&
                !isChatGroupTitle &&
                !isChatLikeBody &&
                !hasTitlePrefix

            if (pkg == PKG_WECHAT && !titleMatched && !contactTransfer && !wechatMerchantEvidence) {
                return InspectionResult(null, CaptureDropReason.TITLE_MISMATCH, "微信标题未命中：$normalizedTitle")
            }

            if (!hasUnambiguousEvidence) {
                val hitPending = pendingOrFutureReject.firstOrNull { it in text }
                if (hitPending != null) {
                    return InspectionResult(null, CaptureDropReason.REJECT_NOISE, "命中非动账/预告词：$hitPending")
                }
            }
            if (!hasCompletedEvidence) {
                val hitMarketing = marketingSoftReject.firstOrNull { it in text }
                if (hitMarketing != null) {
                    return InspectionResult(null, CaptureDropReason.REJECT_NOISE, "命中非动账/营销词：$hitMarketing")
                }
            }

            val isReceipt = titleMatched && receiptIndicators.any { it in text }
            if (!hasStrong && !isReceipt && !(contactTransfer && hasAmount)) {
                return InspectionResult(null, CaptureDropReason.NO_RULE_MATCH, "缺少交易完成关键词")
            }
            if (!hasAmount) {
                return InspectionResult(null, CaptureDropReason.NO_AMOUNT, "未检测到有效金额")
            }
        } else {
            val prefilterOk = NotificationPrefilter.looksLikeTransactionNotification(normalizedTitle, body)
            if (!prefilterOk) {
                val reason = if (!hasAmount) CaptureDropReason.NO_AMOUNT else CaptureDropReason.REJECT_NOISE
                return InspectionResult(null, reason, "附加来源预筛未通过")
            }
        }

        val parsed = parser.parse(pkg, normalizedTitle, body, posted, now)
        if (!platform && parsed !is ParseResult.Ok) {
            val failReason = (parsed as ParseResult.Fail).reason
            val drop = if (!hasAmount) CaptureDropReason.NO_AMOUNT else CaptureDropReason.NO_RULE_MATCH
            return InspectionResult(null, drop, "解析失败：$failReason")
        }

        val src = when (pkg) {
            PKG_WECHAT -> SourceType.WECHAT_NOTIF
            PKG_ALIPAY -> SourceType.ALIPAY_NOTIF
            else -> SourceType.BANK_SMS
        }
        // 不将平台通知强行转换为预解析交易，保留内部流转、工资与退款判定。
        val input = IngestInput(
            sourceType = src,
            packageName = pkg,
            notifKey = key,
            rawTitle = title,
            rawContent = body,
            capturedAt = now,
            postTime = posted,
            preParsed = if (platform) null else (parsed as ParseResult.Ok).tx
        )
        val detail = when {
            parsed is ParseResult.Ok && unlistedBankFallback -> "rule=${parsed.ruleId} unlisted_bank_fallback"
            parsed is ParseResult.Ok -> "rule=${parsed.ruleId}"
            unlistedBankFallback -> "unlisted_bank_fallback"
            else -> "platform_pass"
        }
        return InspectionResult(input, null, detail)
    }
}
