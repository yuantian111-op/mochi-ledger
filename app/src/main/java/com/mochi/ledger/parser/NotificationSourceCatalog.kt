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
 * 附加来源通知的严格预筛：只放行「像一笔真实动账」的银行/支付 App 通知，
 * 过滤营销优惠、验证码、登录提醒等噪声，避免污染未识别通知箱。
 */
object NotificationPrefilter {
    private val MONEY_RE = Regex("(?:[¥￥]|RMB)\\s*[0-9]|[0-9][0-9,]*(?:\\.[0-9]{1,2})?\\s*元|(?:人民币|金额[:：]?)\\s*[0-9]")
    private val VERB_WORDS = listOf(
        "消费", "支付成功", "付款成功", "已支付", "支付完成", "交易成功", "扣款", "扣费",
        "支出", "转出", "入账", "到账", "收入", "退款", "交易提醒", "动账", "付款", "收款", "转入", "汇入"
    )
    private val NOISE_WORDS = listOf(
        "验证码", "校验码", "动态码", "动态密码", "登录", "登陆", "异地", "优惠", "立减", "满减",
        "活动", "抽奖", "领取", "额度提升", "提额", "邀请", "年利率", "理财", "基金", "推荐",
        "积分", "签到", "红包封面", "直播", "新品", "分期低至", "手续费优惠", "账单已出", "本期账单",
        "还款成功", "自动还款", "还款提醒", "待还款", "账单日", "最低还款"
    )

    fun looksLikeTransactionNotification(title: String, content: String): Boolean {
        val text = (title + "\n" + content).trim()
        if (text.isEmpty()) return false
        if (NOISE_WORDS.any { text.contains(it) }) return false
        if (!VERB_WORDS.any { text.contains(it, ignoreCase = true) }) return false
        if (!MONEY_RE.containsMatchIn(text)) return false
        return true
    }
}
