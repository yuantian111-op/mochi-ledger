package com.mochi.ledger.parser

import org.json.JSONArray
import org.json.JSONObject

object SanitizeUtils {

    /**
     * 回归样本脱敏：保留金额数字（\d+\.\d{1,2} 或带元金额的数值），卡号/单号等长数字替换为同长度 0，
     * 商户名替换为「测试商户N」并同步 expected.merchant_key，保证回归测试仍能验证金额与方向解析。
     */
    fun buildGoldenCase(
        packageName: String,
        rawTitle: String,
        rawContent: String,
        expectedKind: String,
        expectedAmountCents: Long,
        merchantRaw: String?
    ): JSONObject {
        val merchantMap = linkedMapOf<String, String>()
        var merchantCounter = 1

        fun replaceMerchant(text: String): String {
            var t = text
            val list = mutableListOf<String>()
            if (!merchantRaw.isNullOrBlank() && merchantRaw.length >= 2) list.add(merchantRaw)
            for (m in list.sortedByDescending { it.length }) {
                if (t.contains(m)) {
                    val ph = merchantMap.getOrPut(m) { "测试商户${merchantCounter++}" }
                    t = t.replace(m, ph)
                }
            }
            return t
        }

        val titleOut = replaceMerchant(rawTitle)
        // 先保护金额数字段（含小数点的金额），替换其余 >=6 位连续数字
        val amountPlaceholders = mutableListOf<String>()
        val withAmountProtected = Regex("\\d{1,3}(?:,\\d{3})+\\.\\d{1,2}|\\d+\\.\\d{1,2}").replace(rawContent) { mr ->
            val idx = amountPlaceholders.size
            amountPlaceholders.add(mr.value)
            "AMTPROT$idx"
        }
        val digitsMasked = Regex("\\d{6,}").replace(withAmountProtected) { mr ->
            "0".repeat(mr.value.length)
        }
        var contentOut = digitsMasked
        amountPlaceholders.forEachIndexed { i, real -> contentOut = contentOut.replace("AMTPROT$i", real) }
        contentOut = replaceMerchant(contentOut)

        val expected = JSONObject()
            .put("kind", expectedKind)
            .put("amount_cents", expectedAmountCents)
        val mk = merchantRaw?.let { merchantMap[it] }
        if (mk != null) expected.put("merchant_key", mk)

        return JSONObject()
            .put("package_name", packageName)
            .put("raw_title", titleOut)
            .put("raw_content", contentOut)
            .put("expected", expected)
    }

    /** 纯文案结构样本：金额也替换为 AMOUNT，仅供人肉看模板，绝不进 Golden 断言 */
    fun buildPrivacyStructureOnly(packageName: String, rawTitle: String, rawContent: String): JSONObject {
        val allDigits = Regex("\\d+(?:\\.\\d+)?").replace(rawContent, "AMOUNT")
        return JSONObject()
            .put("package_name", packageName)
            .put("raw_title", rawTitle)
            .put("raw_content", allDigits)
    }

    fun goldenCasesToJsonArray(cases: List<JSONObject>): String {
        val arr = JSONArray()
        cases.forEach { arr.put(it) }
        return arr.toString(2)
    }
}
