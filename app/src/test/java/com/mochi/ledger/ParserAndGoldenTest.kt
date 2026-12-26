package com.mochi.ledger

import com.mochi.ledger.parser.*
import org.json.JSONObject
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.MethodSource
import java.io.File
import java.nio.charset.Charset
import java.util.stream.Stream

class ParserAndGoldenTest {

    @Test
    fun `编码自动识别UTF8无BOM与GBK及BOM`() {
        val sample = "交易时间,交易类型,交易对方,商品,收/支,金额(元),支付方式,当前状态,交易单号,商户单号,备注\n2026-12-20 12:00:00,消费,沙县小吃,鸡腿饭,支出,15.00,零钱,支付成功,1234567890123456,,\"\"\n"
        val (encUtf, textUtf) = CsvBillParser.decodeCsvBytes(sample.toByteArray(Charsets.UTF_8))
        assertEquals("UTF-8", encUtf)
        assertTrue(textUtf.contains("沙县小吃"))

        val (encGbk, textGbk) = CsvBillParser.decodeCsvBytes(sample.toByteArray(Charset.forName("GBK")))
        assertTrue(encGbk.startsWith("GB18030"))
        assertEquals(textUtf, textGbk)

        val bomBytes = byteArrayOf(0xEF.toByte(), 0xBB.toByte(), 0xBF.toByte()) + sample.toByteArray(Charsets.UTF_8)
        val (encBom, textBom) = CsvBillParser.decodeCsvBytes(bomBytes)
        assertEquals("UTF-8(BOM)", encBom)
        assertFalse(textBom.startsWith("﻿"))
    }

    @Test
    fun `CSV状态机处理转义双引号与跨行字段`() {
        val csv = "a,b,c\n\"hello, world\",\"say \"\"hi\"\"\",\"line1\nline2\"\n"
        val m = CsvBillParser.parseCsvMatrix(csv)
        assertEquals(2, m.size)
        assertEquals(3, m[1].size)
        assertEquals("hello, world", m[1][0])
        assertEquals("say \"hi\"", m[1][1])
        assertEquals("line1\nline2", m[1][2])
    }

    @Test
    fun `支付宝CSV区分交易号与商户订单号并过滤交易关闭与不计收支`() {
        val header = "交易号,商户订单号,交易创建时间,付款时间,最近修改时间,交易对方,商品名称,金额（元）,收/支,交易状态,成功退款（元）\n"
        val r1 = "\"T20261220001\", \"M_SHOP_888\", 2026-12-20 12:00:00, 2026-12-20 12:00:05, 2026-12-20 13:00:00, 淘宝商户A, 卫衣, 199.00, 支出, 交易成功, 0.00 \n"
        val r2 = "T20261220002, M_SHOP_999, 2026-12-20 12:10:00, , 2026-12-20 12:10:00, 某店, 耳机, 99.00, 支出, 交易关闭, 0.00 \n"
        val r3 = "T20261220003, M_SHOP_100, 2026-12-20 12:20:00, 2026-12-20 12:20:00, 2026-12-20 12:20:00, 余额宝, 余额宝转入, 500.00, , 交易成功, 0.00 \n"
        val tail = "----------------------------------------\n共3笔记录\n"
        val text = "支付宝交易记录明细查询\n账号：[xxx]\n起始日期：[...]    终止日期：[...]\n$header$r1$r2$r3$tail"
        val outcome = CsvBillParser.parse(text.toByteArray(Charset.forName("GBK")))
        assertEquals(com.mochi.ledger.domain.model.Channel.ALIPAY, outcome.channel)
        assertEquals(3, outcome.rows.size)

        val r1Parsed = outcome.rows[0]
        assertEquals("T20261220001", r1Parsed.orderNo) // 绝不能是 M_SHOP_888
        assertEquals(19900L, r1Parsed.amountCents)
        assertEquals(ParsedKind.EXPENSE, r1Parsed.kind)
        assertFalse(r1Parsed.isClosed)

        assertTrue(outcome.rows[1].isClosed) // 交易关闭

        assertTrue(outcome.rows[2].isInternal) // 空收/支 = 不计收支
        assertNull(outcome.rows[2].kind)
    }

    @Test
    fun `脱敏导出保留金额且替换卡号单号并可被解析器重新解析`() {
        val parser = TestHarness.loadParser()
        val content = "支付成功 商户全称：真实咖啡店 金额：¥19.90元 卡号：6222021234567890123"
        val orig = parser.parse("com.tencent.mm", "微信支付", content, 1_700_000_000_000L, 1_700_000_000_000L) as ParseResult.Ok
        val golden = SanitizeUtils.buildGoldenCase("com.tencent.mm", "微信支付", content, "EXPENSE", orig.tx.amountCents, "真实咖啡店")
        val maskedContent = golden.getString("raw_content")
        assertTrue(maskedContent.contains("19.90"), "金额数字必须保留")
        assertFalse(maskedContent.contains("6222021234567890123"), "卡号不得保留")
        assertFalse(maskedContent.contains("真实咖啡店"), "真实商户名不得保留")

        val reparsed = parser.parse(golden.getString("package_name"), golden.getString("raw_title"), maskedContent, 1_700_000_000_000L, 1_700_000_000_000L)
        assertTrue(reparsed is ParseResult.Ok)
        assertEquals(orig.tx.amountCents, (reparsed as ParseResult.Ok).tx.amountCents)
    }

    companion object {
        @JvmStatic
        fun goldenStream(): Stream<JSONObject> {
            val dir = File("src/test/resources/golden")
            if (!dir.exists()) return Stream.empty()
            val stream = mutableListOf<JSONObject>()
            dir.listFiles { f -> f.extension == "json" }?.sortedBy { it.name }?.forEach { f ->
                val arr = org.json.JSONArray(f.readText(Charsets.UTF_8))
                for (i in 0 until arr.length()) stream.add(arr.getJSONObject(i))
            }
            return stream.stream()
        }
    }

    @ParameterizedTest(name = "Golden #{0}")
    @MethodSource("goldenStream")
    fun `Golden 样本全部通过且金额与方向一致`(g: JSONObject) {
        val parser = TestHarness.loadParser()
        val pkg = g.getString("package_name")
        val title = g.optString("raw_title", "")
        val content = g.getString("raw_content")
        val exp = g.getJSONObject("expected")

        val r = parser.parse(pkg, title, content, 1_700_000_000_000L, 1_700_000_000_000L)
        assertTrue(r is ParseResult.Ok, "Golden 样本解析失败：$title / $content")
        val tx = (r as ParseResult.Ok).tx
        assertEquals(exp.getLong("amount_cents"), tx.amountCents, "金额不符：$title")
        assertEquals(exp.getString("kind"), tx.kind.name, "方向不符：$title")
        if (exp.has("merchant_key")) {
            val mk = exp.getString("merchant_key")
            assertNotNull(tx.merchant)
            assertTrue(tx.merchant!!.contains(mk) || mk.contains(tx.merchant!!), "商户关键字未匹配：期望 $mk 实得 ${tx.merchant}")
        }
    }
}
