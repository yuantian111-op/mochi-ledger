package com.mochi.ledger.parser

import com.mochi.ledger.domain.dedup.IngestInput
import com.mochi.ledger.domain.model.*

/** 进入账本前先过滤聊天、验证码、扣款预告等；回调和补扫共用同一入口。 */
object PaymentNotification {
    private val reject = listOf("验证码", "校验码", "动态密码", "动态码", "解压码", "登录", "登陆", "待付款", "待支付",
        "付款失败", "支付失败", "扣款失败", "退款失败", "退款申请", "退款中", "预计到账", "付款请求", "申请收款",
        "即将扣", "将于", "即将到期", "续费提醒", "待领取", "请收款", "转账待确认", "待收款", "待入账", "预约扣款",
        "优惠券", "红包封面", "立减金", "点击领取", "邀请你", "撤回了一条消息", "拍了拍", "收款请求", "支付提醒：请", "支付未完成", "扣款未成功", "未支付", "尚未支付", "扣费失败", "扣款提醒：即将", "请尽快支付", "请及时支付", "已取消", "支付已取消", "转账已退还")
    private val actions = listOf("支付成功", "付款成功", "已支付", "交易成功", "扣款成功", "已扣款", "成功扣款", "扣费成功",
        "支付完成", "退款成功", "退款到账", "已退款", "原路退回", "收款到账", "收款成功", "收钱到账", "已存入零钱",
        "收到转账", "转账到账", "转账已收款", "已领取红包", "收到红包", "转账成功", "自动扣费成功", "自动续费成功", "缴费成功", "充值成功", "入账", "支出")
    private val directed = Regex("(?:您|你)?向[^，。\\n]{1,40}?(?:支付了|付款了|转账了|支付|付款)\\s*[:：]?\\s*[¥￥0-9]")
    private val titleHints = listOf("微信支付", "微信收款", "收款助手", "微信转账", "支付宝", "交易提醒", "交易通知", "支付凭证", "扣款通知", "收款通知", "付款成功", "支付成功", "收款到账", "退款到账", "账单通知", "转账通知", "服务通知", "支付通知", "红包到账", "收钱到账")
    fun recent(posted: Long, now: Long) = posted > 0 && posted in (now - 86_400_000L)..(now + 5_000L)

    fun build(pkg: String, title: String, body: String, key: String, posted: Long, now: Long,
              extras: Set<String>, parser: NotificationParser): IngestInput? {
        val platform = pkg == PKG_WECHAT || pkg == PKG_ALIPAY
        if (!platform && pkg !in extras) return null
        if (!recent(posted, now) || body.length + title.length > 4096) return null
        val text = "$title\n$body"
        if (reject.any { it in text }) return null
        if (platform) {
            if (pkg == PKG_WECHAT && titleHints.none { title.trim().startsWith(it) }) return null
            val strong = actions.any { it in text } || directed.containsMatchIn(text)
            val receipt = titleHints.any { title.trim().startsWith(it) } &&
                listOf("支出", "消费", "收款金额", "付款金额", "交易金额", "扣款金额", "支付金额", "微信支付凭证", "微信收款", "已扣费", "免密支付", "工资入账").any { it in text }
            if (!strong && !receipt) return null
            if (!strong && listOf("满减", "立减", "优惠", "活动", "可享").any { it in text }) return null
        } else if (!NotificationPrefilter.looksLikeTransactionNotification(title, body)) return null
        val parsed = parser.parse(pkg, title, body, posted, now)
        if (!platform && parsed !is ParseResult.Ok) return null
        val src = when (pkg) {
            PKG_WECHAT -> SourceType.WECHAT_NOTIF
            PKG_ALIPAY -> SourceType.ALIPAY_NOTIF
            else -> SourceType.BANK_SMS
        }
        // 不将平台通知强行转换为预解析交易，保留内部流转、工资与退款判定。
        return IngestInput(src, pkg, key, title, body, now, posted,
            preParsed = if (platform) null else (parsed as ParseResult.Ok).tx)
    }
}
