package com.mochi.ledger

import com.mochi.ledger.domain.dedup.IngestInput
import com.mochi.ledger.domain.model.SourceType
import com.mochi.ledger.parser.*
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import java.time.LocalDate
import java.time.ZoneId

class ScreenAndZipTest {
    private val zone = ZoneId.of("Asia/Shanghai")

    private fun ts(y: Int, m: Int, d: Int, h: Int = 12, mi: Int = 0): Long =
        LocalDate.of(y, m, d).atTime(h, mi).atZone(zone).toInstant().toEpochMilli()

    @Test
    fun `ZipCrypto 传统加密 Deflate 压缩包正确密码解密与密码错误拒绝`() {
        val zipBytes = java.io.File("src/test/resources/zip_crypto_deflate.zip").readBytes()
        val expectedPlain = java.io.File("src/test/resources/zip_expected_plain.csv").readBytes()

        val files = ZipCryptoDecryptor.extractFiles(zipBytes, "830426")
        assertEquals(1, files.size)
        val picked = ZipCryptoDecryptor.pickBillCsv(files)
        assertNotNull(picked)
        assertEquals("bill_deflate.csv", picked!!.first)
        assertTrue(expectedPlain.contentEquals(picked.second), "解压后的 CSV 字节必须与原文件完全一致")

        assertThrows<ZipPasswordException> { ZipCryptoDecryptor.extractFiles(zipBytes, "000000") }
        assertThrows<ZipPasswordException> { ZipCryptoDecryptor.extractFiles(zipBytes, "wrong") }
    }

    @Test
    fun `ZipCrypto Store 不压缩模式与中文文件名解压正确`() {
        val zipBytes = java.io.File("src/test/resources/zip_crypto_store.zip").readBytes()
        val expectedPlain = java.io.File("src/test/resources/zip_expected_plain.csv").readBytes()
        val files = ZipCryptoDecryptor.extractFiles(zipBytes, "830426")
        assertTrue(files.containsKey("账单_store.csv"), "UTF-8 中文文件名必须正确解码：实际=${files.keys}")
        assertTrue(expectedPlain.contentEquals(files.values.first()))
    }

    @Test
    fun `屏幕解析器解析微信日期分组加HHmm布局（商户、金额、方向、时间准确）`() {
        val ref = ts(2026, 12, 26, 20, 0)
        val nodes = listOf(
            ScreenTextNode("2026年12月26日", 60, 200, 300, 240), // 分组头
            ScreenTextNode("瑞幸咖啡(高新店)", 60, 270, 360, 310),
            ScreenTextNode("商户消费", 60, 315, 200, 350),
            ScreenTextNode("19.90", 560, 270, 680, 315), // 第一笔金额锚点
            ScreenTextNode("12:15", 60, 360, 150, 395),
            ScreenTextNode("盒马鲜生", 60, 430, 300, 470), // 第二笔
            ScreenTextNode("退款", 60, 475, 140, 510),
            ScreenTextNode("+30.00", 550, 430, 680, 475), // 第二笔金额锚点
            ScreenTextNode("13:02", 60, 520, 150, 555),
            ScreenTextNode("转账给张三", 60, 590, 300, 630), // 第三笔
            ScreenTextNode("200.00", 560, 590, 680, 635),
            ScreenTextNode("14:05", 60, 640, 150, 675)
        )
        val items = ScreenBillParser.parseScreen(nodes, "WECHAT", ref)
        assertEquals(3, items.size, "必须解析出 3 条且互不串行：实际 $items")

        val a = items[0]
        assertEquals("瑞幸咖啡(高新店)", a.merchant)
        assertEquals(1990L, a.amountCents)
        assertEquals(ParsedKind.EXPENSE, a.kind)
        assertEquals(ts(2026, 12, 26, 12, 15), a.occurredAt)
        assertFalse(a.skip)

        val b = items[1]
        assertTrue(b.merchant.contains("盒马"), "第二笔商户应归属盒马，不能串到第一笔：${b.merchant}")
        assertEquals(3000L, b.amountCents)
        assertEquals(ParsedKind.REFUND, b.kind) // 含「退款」字自动识别退款

        val c = items[2]
        assertTrue(c.merchant.contains("张三") || c.merchant.contains("转账"), "第三笔商户归属正确")
        assertEquals(20000L, c.amountCents)
    }

    @Test
    fun `屏幕解析器识别支付宝列表交易关闭跳过`() {
        val ref = ts(2026, 12, 26, 20, 0)
        val nodes = listOf(
            ScreenTextNode("美团外卖", 50, 200, 260, 240),
            ScreenTextNode("交易关闭", 50, 245, 200, 280),
            ScreenTextNode("-45.80", 540, 200, 680, 245)
        )
        val items = ScreenBillParser.parseScreen(nodes, "ALIPAY", ref)
        assertEquals(1, items.size)
        assertTrue(items[0].skip, "交易关闭必须标记 skip=true 不入账")
    }


    @Test
    fun `跨月日期分组头正确生效（条目内纯HHmm不得顶掉上方分组日期）`() {
        val ref = ts(2026, 12, 26, 20, 0)
        val nodes = listOf(
            ScreenTextNode("2026年12月26日", 60, 150, 300, 190),
            ScreenTextNode("十二月店", 60, 230, 300, 270),
            ScreenTextNode("10:15", 60, 276, 150, 310),
            ScreenTextNode("19.90", 760, 230, 900, 275),
            ScreenTextNode("2026年11月28日", 60, 420, 300, 460),
            ScreenTextNode("上月店", 60, 500, 300, 540),
            ScreenTextNode("11:05", 60, 546, 150, 580),
            ScreenTextNode("50.00", 760, 500, 900, 545)
        )
        val items = ScreenBillParser.parseScreen(nodes, "WECHAT", ref)
        assertEquals(2, items.size)
        val dec = items.first { it.merchant.contains("十二月店") }
        val nov = items.first { it.merchant.contains("上月店") }
        assertEquals(ts(2026, 12, 26, 10, 15), dec.occurredAt)
        assertEquals(ts(2026, 11, 28, 11, 5), nov.occurredAt, "11月分组头条目必须解析到11月28日，不能落回参考日12月")
        val start = ts(2026, 12, 1, 0)
        val fr = com.mochi.ledger.parser.MonthlySyncFilter.filter(items, start)
        assertEquals(1, fr.inMonth.size)
        assertTrue(fr.reachedBeforeMonth)
        assertEquals("十二月店", fr.inMonth[0].merchant)
        assertTrue(fr.inMonth.none { it.merchant.contains("上月店") })
    }

    @Test
    fun `端到端：屏幕同步伪单号幂等二次抓取零新增，且合并已有实时通知记录`() {
        val sim = TestHarness.SimulatedLedger()
        val t = ts(2026, 12, 26, 12, 15)
        // 先用实时通知抓了一笔瑞幸 ¥19.90（无单号）
        sim.ingest(IngestInput(
            sourceType = SourceType.WECHAT_NOTIF, packageName = "com.tencent.mm",
            notifKey = "wx_n1", rawTitle = "微信支付", rawContent = "支付成功 ¥19.90 商户全称：瑞幸咖啡(高新店)",
            capturedAt = t, postTime = t
        ))
        assertEquals(1, sim.txs.size)
        val notifTxId = sim.txs[0].id

        // 构造屏幕同步抓到的同笔消费 ScreenBillItem
        val nodes = listOf(
            ScreenTextNode("2026年12月26日", 60, 200, 300, 240),
            ScreenTextNode("瑞幸咖啡(高新店)", 60, 270, 360, 310),
            ScreenTextNode("19.90", 560, 270, 680, 315),
            ScreenTextNode("12:15", 60, 320, 150, 355)
        )
        val screenItems = ScreenBillParser.parseScreen(nodes, "WECHAT", ts(2026, 12, 26, 20, 0)).filter { !it.skip }

        fun feedScreenOnce(): Triple<Int, Int, Int> {
            sim.beginCsvBatch()
            var added = 0; var merged = 0; var ignored = 0
            for (it in screenItems) {
                val pre = ParsedTx(it.kind, it.amountCents, it.merchant, null, it.pseudoOrderNo, it.occurredAt)
                val out = sim.ingest(IngestInput(
                    sourceType = SourceType.SCREEN_WECHAT, packageName = "SCREEN_WECHAT",
                    rawTitle = it.merchant, rawContent = it.rawSummary,
                    capturedAt = System.currentTimeMillis(), postTime = it.occurredAt,
                    preParsed = pre, csvOrderNo = it.pseudoOrderNo
                ), batchMode = false)
                when (out.action) {
                    TestHarness.Action.NEW -> added++
                    TestHarness.Action.MERGE -> merged++
                    TestHarness.Action.IGNORE -> ignored++
                    TestHarness.Action.UNPARSED -> { }
                }
            }
            return Triple(added, merged, ignored)
        }

        // 第 1 次抓屏：应合并到已有通知记录（总数仍为 1，且回填了 SCR_ 单号）
        val r1 = feedScreenOnce()
        assertEquals(1, sim.txs.size, "屏幕同步应合并到通知记录而非新增：r1=$r1")
        assertEquals(r1.first, 0)
        assertEquals(r1.second, 1)
        assertTrue(sim.txs[0].orderNo!!.startsWith("SCR_"))
        assertTrue(sim.txs[0].mergedSourceTypes.contains(SourceType.SCREEN_WECHAT))

        // 第 2 次重复抓屏：命中 SCR_ 伪单号幂等，0 新增、0 合并、全部 IGNORE
        val r2 = feedScreenOnce()
        assertEquals(1, sim.txs.size)
        assertEquals(Triple(0, 0, 1), r2)
    }
}
