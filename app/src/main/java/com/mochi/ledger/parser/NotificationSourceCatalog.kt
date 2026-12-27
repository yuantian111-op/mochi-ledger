package com.mochi.ledger.parser

import org.json.JSONObject

data class NotificationSourceApp(val pkg: String, val label: String)

/**
 * 支付类通知附加来源目录（银行 App、云闪付、数字人民币、电商支付）：
 * 白名单来自 assets/notification_packages.json，只用于通知监听本地解析。
 */
object NotificationSourceCatalog {
    fun fromJson(json: String): List<NotificationSourceApp> {
        val out = mutableListOf<NotificationSourceApp>()
        try {
            val root = JSONObject(json)
            val arr = root.optJSONArray("apps") ?: return emptyList()
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                val pkg = o.optString("pkg", "").trim()
                val label = o.optString("label", "").trim()
                if (pkg.isNotEmpty()) out.add(NotificationSourceApp(pkg, label.ifEmpty { pkg }))
            }
        } catch (_: Exception) { }
        return out
    }
}

/**
 * 附加来源通知的语境感知预筛：
 * - 有明确动账完成词 + 金额时，不因尾缀营销/积分/优惠/还款成功等词误杀；
 * - 仍严格拦截验证码、登录确认、账单已出、纯营销满减与提额等噪声。
 */
object NotificationPrefilter {
    private val MONEY_RE = Regex(
        "(?:[¥￥]|RMB|CNY|USD|\\$)\\s*[0-9]|[0-9][0-9,]*(?:\\.[0-9]{1,2})?\\s*元|(?:人民币|金额[:：]?)\\s*[0-9]",
        RegexOption.IGNORE_CASE
    )
    private val VERB_WORDS = listOf(
        "消费", "支付成功", "付款成功", "已支付", "支付完成", "交易成功", "扣款", "扣费",
        "支出", "转出", "入账", "到账", "收入", "退款", "交易提醒", "动账", "付款", "收款", "转入", "汇入",
        "还款成功", "自动还款"
    )
    private val STRONG_COMPLETED_VERBS = listOf(
        "支付成功", "付款成功", "已支付", "支付完成", "交易成功", "扣款成功", "已扣款", "扣费成功",
        "收款成功", "收款到账", "已到账", "退款成功", "已退款", "原路退回", "已支出", "成功消费",
        "刷卡消费", "交易金额", "实付", "实扣", "还款成功", "自动还款"
    )
    private val STRONG_COMPLETED_RE = Regex(
        "(?:消费|支出|扣款|入账|到账|转出|转入|汇入|退款)\\s*(?:人民币|RMB|CNY|USD|[¥￥\\$])?\\s*[0-9]+(?:,[0-9]{3})*(?:\\.[0-9]{1,2})?\\s*(?:元)?",
        RegexOption.IGNORE_CASE
    )
    private val HARD_NOISE_WORDS = listOf(
        "验证码", "校验码", "动态码", "动态密码", "异地", "登录确认", "登陆确认",
        "抽奖", "额度提升", "提额", "年利率", "红包封面", "直播",
        "分期低至", "手续费优惠", "账单已出", "本期账单", "还款提醒", "待还款", "账单日", "最低还款"
    )
    private val SOFT_NOISE_WORDS = listOf(
        "登录", "登陆", "优惠", "立减", "满减", "活动", "领取", "邀请",
        "理财", "基金", "推荐", "积分", "签到", "新品"
    )

    fun looksLikeTransactionNotification(title: String, content: String): Boolean {
        val text = (title + "\n" + content).trim()
        if (text.isEmpty()) return false
        if (HARD_NOISE_WORDS.any { text.contains(it) }) return false
        if (!MONEY_RE.containsMatchIn(text)) return false
        if (!VERB_WORDS.any { text.contains(it, ignoreCase = true) }) return false

        val hasStrongCompleted = STRONG_COMPLETED_VERBS.any { text.contains(it, ignoreCase = true) } ||
            STRONG_COMPLETED_RE.containsMatchIn(text)
        if (!hasStrongCompleted && SOFT_NOISE_WORDS.any { text.contains(it) }) return false
        return true
    }
}
