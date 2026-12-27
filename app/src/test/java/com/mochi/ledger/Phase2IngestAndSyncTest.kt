package com.mochi.ledger

import android.content.Context
import android.content.pm.PackageManager
import com.mochi.ledger.capture.ListenerHealthMonitor
import com.mochi.ledger.capture.TxNotificationListenerService
import com.mochi.ledger.data.ocr.MlKitOcrEngine
import com.mochi.ledger.data.sync.DownloadSyncHelper
import com.mochi.ledger.data.sync.ScreenshotLedgerImport
import com.mochi.ledger.domain.dedup.DedupEngine
import com.mochi.ledger.domain.dedup.IngestInput
import com.mochi.ledger.domain.dedup.ManualOps
import com.mochi.ledger.domain.model.Channel
import com.mochi.ledger.domain.model.PKG_ALIPAY
import com.mochi.ledger.domain.model.PKG_WECHAT
import com.mochi.ledger.domain.model.SourceType
import com.mochi.ledger.domain.model.TxType
import com.mochi.ledger.parser.CsvBillParser
import com.mochi.ledger.parser.CsvRow
import com.mochi.ledger.parser.MoneyUtils
import com.mochi.ledger.parser.PageAutoResult
import com.mochi.ledger.parser.ParsedKind
import com.mochi.ledger.parser.ParsedTx
import com.mochi.ledger.parser.PaymentPageParser
import com.mochi.ledger.parser.ScreenBillParser
import com.mochi.ledger.parser.ScreenTextNode
import com.mochi.ledger.parser.ZipCryptoDecryptor
import com.mochi.ledger.parser.ZipFormatException
import io.mockk.every
import io.mockk.mockk
import io.mockk.verifyOrder
import io.mockk.verify
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import java.io.ByteArrayOutputStream
import java.nio.charset.Charset
import java.time.LocalDate
import java.time.ZoneId
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

class Phase2IngestAndSyncTest {
    private val zone = ZoneId.of("Asia/Shanghai")

    private fun ts(y: Int, m: Int, d: Int, h: Int = 12, mi: Int = 0, s: Int = 0): Long =
        LocalDate.of(y, m, d).atTime(h, mi, s).atZone(zone).toInstant().toEpochMilli()

    private fun notif(
        content: String,
        at: Long,
        key: String,
        pkg: String = PKG_WECHAT,
        title: String = if (pkg == PKG_WECHAT) "微信支付" else "支付宝",
        orderNo: String? = null
    ) = IngestInput(
        sourceType = when (pkg) {
            PKG_WECHAT -> SourceType.WECHAT_NOTIF
            PKG_ALIPAY -> SourceType.ALIPAY_NOTIF
            else -> SourceType.BANK_SMS
        },
        packageName = pkg,
        notifKey = key,
        rawTitle = title,
        rawContent = content,
        capturedAt = at,
        postTime = at,
        csvOrderNo = orderNo
    )

    @Test
    fun `P2-01 微信与支付宝同金额同时刻通知绝不跨渠道误并`() {
        val sim = TestHarness.SimulatedLedger()
        val t = ts(2026, 12, 26, 12, 0, 0)
        sim.ingest(notif("支付成功 ¥25.00 商户：瑞幸咖啡", t, "wx-1", PKG_WECHAT))
        sim.ingest(notif("付款成功 ¥25.00 商户：瑞幸咖啡", t + 10_000L, "ali-1", PKG_ALIPAY))
        assertEquals(2, sim.txs.size, "微信与支付宝实时通知不得互并")
        assertEquals(setOf(Channel.WECHAT, Channel.ALIPAY), sim.txs.map { it.channel }.toSet())

        // 即使第一笔已关联银行短信，支付宝 CSV 也不得跨平台认领微信交易
        sim.ingest(notif("【招商银行】您尾号8888账户消费25.00元 商户：瑞幸咖啡", t + 15_000L, "sms-1", "95555", title = ""))
        val wxTx = sim.txs.first { it.channel == Channel.WECHAT }
        assertFalse(DedupEngine.isSourceComplementary(wxTx, SourceType.CSV_ALIPAY))
        assertTrue(DedupEngine.isSourceComplementary(wxTx, SourceType.CSV_WECHAT))
    }

    @Test
    fun `P2-02 一分钟内连刷两次地铁同金额不被误吞且重放严格判重`() {
        val sim = TestHarness.SimulatedLedger()
        val t = ts(2026, 12, 26, 8, 30, 0)
        // 不同 notifKey + 不同 postTime（间隔 25 秒），保留两笔
        val r1 = sim.ingest(notif("支付成功 ¥4.00 商户：深圳地铁", t, "metro-1"))
        val r2 = sim.ingest(notif("支付成功 ¥4.00 商户：深圳地铁", t + 25_000L, "metro-2"))
        assertEquals(TestHarness.Action.NEW, r1.action)
        assertEquals(TestHarness.Action.NEW, r2.action)
        assertEquals(2, sim.txs.size)

        // 同 notifKey + 同 rawHash 重放 -> 严格忽略
        val replay = sim.ingest(notif("支付成功 ¥4.00 商户：深圳地铁", t + 30_000L, "metro-1"))
        assertEquals(TestHarness.Action.IGNORE, replay.action)
        assertEquals(2, sim.txs.size)

        // 即使 1 秒内到达，但明确携带不同 orderNo -> 保留两笔
        val v1 = sim.ingest(notif("支付成功 ¥5.00 商户：自动售货机", t + 60_000L, "vm-1", orderNo = "ORD_VM_001"))
        val v2 = sim.ingest(notif("支付成功 ¥5.00 商户：自动售货机", t + 61_000L, "vm-2", orderNo = "ORD_VM_002"))
        assertEquals(TestHarness.Action.NEW, v1.action)
        assertEquals(TestHarness.Action.NEW, v2.action)
        assertEquals(4, sim.txs.size)

        // 相同 orderNo 重放 -> 严格忽略
        val vDup = sim.ingest(notif("支付成功 ¥5.00 商户：自动售货机", t + 62_000L, "vm-3", orderNo = "ORD_VM_001"))
        assertEquals(TestHarness.Action.IGNORE, vDup.action)
        assertEquals("DUPLICATE_ORDER_NO", vDup.reason)
        assertEquals(4, sim.txs.size)
    }

    @Test
    fun `P2-03 用户手改记录在CSV合并时仅补单号与支付方式不覆盖手改字段`() {
        val sim = TestHarness.SimulatedLedger()
        val t = ts(2026, 12, 26, 12, 0)
        sim.ingest(notif("支付成功 ¥35.00 商户：微信支付", t, "wx-edit"))
        val userCatId = sim.categories.first { it.name == "娱乐" && it.type == TxType.EXPENSE }.id
        sim.txs[0] = sim.txs[0].copy(
            merchant = "我手改的店名",
            categoryId = userCatId,
            note = "聚餐AA备注",
            userEdited = true
        )

        val row = CsvRow(
            channel = Channel.WECHAT,
            orderNo = "WX_REAL_999",
            occurredAt = t + 30_000L,
            kind = ParsedKind.EXPENSE,
            isInternal = false,
            amountCents = 3500L,
            merchant = "瑞幸咖啡(高新店)",
            payMethod = "招行信用卡(8888)"
        )
        val res = sim.importCsvRows(listOf(row))
        assertEquals(1, res["merge"])
        val merged = sim.txs.single()
        assertEquals("我手改的店名", merged.merchant)
        assertEquals(userCatId, merged.categoryId)
        assertEquals("聚餐AA备注", merged.note)
        assertEquals(3500L, merged.amountCents)
        assertEquals("WX_REAL_999", merged.orderNo)
        assertEquals("招行信用卡(8888)", merged.payMethod)
        assertTrue(merged.userEdited)

        // ManualOps.mergeTwo 也不得覆盖 userEdited 的商户名与渠道
        val keep = merged.copy(channel = Channel.BANK, userEdited = true)
        val absorb = merged.copy(id = 99L, channel = Channel.ALIPAY, merchant = "其他商户")
        val two = ManualOps.mergeTwo(keep, absorb, t + 60_000L)
        assertEquals("我手改的店名", two.keepUpdated.merchant)
        assertEquals(Channel.BANK, two.keepUpdated.channel)

        // ManualOps.restoreIncluded 保留工资收入类型
        val excludedSalary = keep.copy(type = TxType.EXCLUDED, isSalary = true)
        val restored = ManualOps.restoreIncluded(excludedSalary, userCatId, t + 90_000L)
        assertEquals(TxType.INCOME, restored.type)
    }

    @Test
    fun `P2-04 退款按关联单号前缀和30天窗口等额优先精准关联不误配无关商户`() {
        val sim = TestHarness.SimulatedLedger()
        val t0 = ts(2026, 12, 1, 10, 0)
        // 1) 20 天前的等额瑞幸支出 & 另一笔更大额肯德基支出
        sim.ingest(notif("支付成功 ¥50.00 商户：肯德基", t0 + 10_000L, "kfc", PKG_WECHAT))
        sim.ingest(notif("支付成功 ¥30.00 商户：瑞幸咖啡", t0, "luckin", PKG_WECHAT, orderNo = "ORD_LUCKIN"))
        val luckinId = sim.txs.first { it.merchant.contains("瑞幸") }.id

        // 20 天后瑞幸退款 ¥30 -> 精准命中瑞幸（而非肯德基，也不超窗）
        sim.ingest(notif("退款成功 退款金额 ¥30.00 商户：瑞幸咖啡 原路退回", t0 + 20L * 86_400_000L, "rf-luckin", PKG_WECHAT))
        val rfLuckin = sim.txs.first { it.isRefundOffset }
        assertEquals(luckinId, rfLuckin.refundOfTxId)

        // 无关商户退款 ¥20 -> 不得误挂到肯德基上，应标记待确认退款
        sim.ingest(notif("退款成功 退款金额 ¥20.00 商户：未知书店 原路退回", t0 + 21L * 86_400_000L, "rf-unknown", PKG_WECHAT))
        val rfUnknown = sim.txs.last()
        assertNull(rfUnknown.refundOfTxId)
        assertTrue(rfUnknown.isPendingRefund)

        // 通过 :REFUND 关联单号即使超过 30 天仍精准关联原单
        val pre = ParsedTx(ParsedKind.REFUND, 5000L, "肯德基", null, "ORD_KFC:REFUND", t0 + 45L * 86_400_000L)
        sim.txs[0] = sim.txs[0].copy(orderNo = "ORD_KFC")
        sim.ingest(
            IngestInput(
                sourceType = SourceType.CSV_WECHAT,
                packageName = "CSV_WECHAT",
                rawTitle = "肯德基退款",
                rawContent = "退款 5000",
                capturedAt = t0 + 45L * 86_400_000L,
                preParsed = pre,
                csvOrderNo = "ORD_KFC:REFUND"
            )
        )
        val rfKfc = sim.txs.last()
        assertEquals(sim.txs[0].id, rfKfc.refundOfTxId)
    }

    @Test
    fun `P2-05 CSV解析支持BOM千分位负号及零钱通余额宝真实消费不误判EXCLUDED`() {
        val wxCsv = "\uFEFF微信支付账单明细\n" +
            "交易时间,交易类型,交易对方,商品,收/支,金额(元),支付方式,当前状态,交易单号,商户单号,备注\n" +
            "2026-12-20 12:00:00,商户消费,\"瑞幸咖啡, 高新店\",拿铁,支出,\"-¥1,234.50\",零钱通,支付成功,`WX_LQT_1,,\"\"\n" +
            "2026-12-20 13:00:00,零钱通,零钱通,零钱通转入,支出,RMB 500.00,零钱,转入成功,`WX_LQT_IN,,\"\"\n" +
            "2026-12-20 14:00:00,商户消费,某店,取消单,支出,¥99.00,零钱,等待付款,`WX_WAIT_1,,\"\"\n" +
            "2026-12-20 15:00:00,商户消费,盒马鲜生,商品,支出,¥80.00,零钱,已全额退款,`WX_FULLRF_1,,\"\"\n" +
            "2026-12-20 16:00:00,退款,盒马鲜生,退款,收入,¥80.00,零钱,退款成功,`WX_RF_1,,\"\"\n" +
            "2026/12/20 17:00,零钱通支付,蜜雪冰城,奶茶,支出,¥12.00,零钱通,支付成功,`WX_LQT_2,,\"\"\n"

        val wxOut = CsvBillParser.parse(wxCsv.toByteArray(Charsets.UTF_8))
        assertEquals("UTF-8(BOM)", wxOut.encodingName)
        assertEquals(6, wxOut.rows.size)

        val buyWithLqt = wxOut.rows[0]
        assertEquals("瑞幸咖啡, 高新店", buyWithLqt.merchant)
        assertEquals(123450L, buyWithLqt.amountCents)
        assertEquals(ParsedKind.EXPENSE, buyWithLqt.kind)
        assertFalse(buyWithLqt.isInternal)

        val lqtTransfer = wxOut.rows[1]
        assertTrue(lqtTransfer.isInternal)
        assertNull(lqtTransfer.kind)

        assertTrue(wxOut.rows[2].isClosed)
        assertTrue(wxOut.rows[3].isClosed)
        assertEquals(ParsedKind.REFUND, wxOut.rows[4].kind)
        assertFalse(wxOut.rows[4].isClosed)

        val buyWithLqt2 = wxOut.rows[5]
        assertEquals(ParsedKind.EXPENSE, buyWithLqt2.kind)
        assertFalse(buyWithLqt2.isInternal)

        // 支付宝：余额宝付款的消费应为 EXPENSE，余额宝-自动转入为 INTERNAL（GBK 全角 ￥）
        val aliCsv = "交易号,交易创建时间,付款时间,最近修改时间,交易对方,商品名称,金额（元）,收/支,交易状态,成功退款（元）\n" +
            "ALI_1,2026-12-20 10:00:00,2026-12-20 10:00:01,2026-12-20 10:00:01,星巴克,余额宝支付美式,￥32.00,支出,交易成功,0.00\n" +
            "ALI_2,2026-12-20 11:00:00,2026-12-20 11:00:01,2026-12-20 11:00:01,余额宝,余额宝-自动转入,200.00,支出,交易成功,0.00\n"
        val aliOut = CsvBillParser.parse(aliCsv.toByteArray(Charset.forName("GBK")))
        assertEquals(ParsedKind.EXPENSE, aliOut.rows[0].kind)
        assertFalse(aliOut.rows[0].isInternal)
        assertTrue(aliOut.rows[1].isInternal)
        assertEquals(123450L, MoneyUtils.parseAbsToCents("-¥1,234.50"))
    }

    @Test
    fun `P2-06 截屏解析支持双行折行商户与实付优惠并存及中文日期时间`() {
        val nodes = listOf(
            ScreenTextNode("支付成功", 60, 220, 300, 260),
            ScreenTextNode("北京瑞幸咖啡有限公司", 60, 300, 560, 336),
            ScreenTextNode("高新南路旗舰店", 60, 344, 420, 380),
            ScreenTextNode("原价", 60, 420, 160, 456),
            ScreenTextNode("¥50.00", 760, 420, 960, 456),
            ScreenTextNode("优惠", 60, 470, 160, 506),
            ScreenTextNode("-¥10.00", 760, 470, 960, 506),
            ScreenTextNode("实付金额", 60, 520, 240, 560),
            ScreenTextNode("¥40.00", 760, 520, 960, 560),
            ScreenTextNode("支付方式", 60, 590, 240, 626),
            ScreenTextNode("零钱通", 760, 590, 960, 626),
            ScreenTextNode("2026 年 12 月 26 日 14:30:22", 60, 650, 620, 686)
        )
        val screenItems = ScreenBillParser.parseScreen(nodes, "WECHAT", ts(2026, 12, 26, 20, 0))
        assertEquals(1, screenItems.size, "原价/优惠/实付并存应仅产出一笔实付：$screenItems")
        val item = screenItems.single()
        assertEquals(4000L, item.amountCents)
        assertEquals("北京瑞幸咖啡有限公司高新南路旗舰店", item.merchant)
        assertEquals(ts(2026, 12, 26, 14, 30, 22), item.occurredAt)

        val pageRes = PaymentPageParser.parse(nodes, "WECHAT", ts(2026, 12, 26, 20, 0))
        assertTrue(pageRes is PageAutoResult.PaymentSuccess)
        val pageItem = (pageRes as PageAutoResult.PaymentSuccess).item
        assertEquals(4000L, pageItem.amountCents)
        assertTrue(pageItem.merchant.contains("北京瑞幸咖啡有限公司"))
        assertEquals(ts(2026, 12, 26, 14, 30, 22), pageItem.occurredAt)
    }

    @Test
    fun `P2-07 OCR采样率上限2048与视觉行序重排与截图SHA256去重`() {
        assertEquals(1, MlKitOcrEngine.computeInSampleSize(1080, 2000))
        assertEquals(2, MlKitOcrEngine.computeInSampleSize(1080, 2400))
        assertEquals(4, MlKitOcrEngine.computeInSampleSize(1080, 6000))

        // 模拟 MLKit 块序打乱：左侧列先全部出现，右侧列后出现
        val scrambled = listOf(
            ScreenTextNode("付款方式", 60, 400, 240, 438),
            ScreenTextNode("支付时间", 60, 480, 240, 518),
            ScreenTextNode("零钱", 780, 402, 920, 440),
            ScreenTextNode("2026-12-26 14:30", 540, 482, 920, 520)
        )
        val reordered = MlKitOcrEngine.reorderNodesByVisualLines(scrambled)
        assertEquals(listOf("付款方式", "零钱", "支付时间", "2026-12-26 14:30"), reordered.map { it.text })

        ScreenshotLedgerImport.resetRecentHashes()
        val imgA = "fake-png-bytes-A".toByteArray()
        val imgB = "fake-png-bytes-B".toByteArray()
        val hashA = ScreenshotLedgerImport.computeImageSha256(imgA)
        assertEquals(hashA, ScreenshotLedgerImport.computeImageSha256(imgA))
        assertNotEquals(hashA, ScreenshotLedgerImport.computeImageSha256(imgB))
        assertFalse(ScreenshotLedgerImport.isDuplicateImageHash(hashA))
        ScreenshotLedgerImport.markImageHashProcessed(hashA)
        assertTrue(ScreenshotLedgerImport.isDuplicateImageHash(hashA))
        ScreenshotLedgerImport.resetRecentHashes()
    }

    @Test
    fun `P2-08 ZIP路径穿越与ZipBomb超限防护`() {
        assertEquals("bill/2026.csv", DownloadSyncHelper.validateZipEntryPath("bill\\2026.csv"))
        assertThrows<IllegalArgumentException> { DownloadSyncHelper.validateZipEntryPath("../evil.csv") }
        assertThrows<IllegalArgumentException> { DownloadSyncHelper.validateZipEntryPath("/etc/passwd") }
        assertThrows<IllegalArgumentException> { DownloadSyncHelper.validateZipEntryPath("C:/evil.csv") }

        fun buildZip(entryName: String, content: ByteArray): ByteArray {
            val out = ByteArrayOutputStream()
            ZipOutputStream(out).use { zos ->
                zos.putNextEntry(ZipEntry(entryName))
                zos.write(content)
                zos.closeEntry()
            }
            return out.toByteArray()
        }

        val traversalZip = buildZip("../escape.csv", "a,b\n1,2\n".toByteArray())
        assertThrows<ZipFormatException> {
            ZipCryptoDecryptor.extractFiles(traversalZip, "")
        }

        val bombZip = buildZip("big.csv", ByteArray(2048) { 'A'.code.toByte() })
        assertThrows<ZipFormatException> {
            ZipCryptoDecryptor.extractFiles(bombZip, "", maxEntryBytes = 512, maxTotalBytes = 1024L)
        }
    }

    @Test
    fun `P2-09 forceToggle为true即使组件已ENABLED仍执行DISABLED到ENABLED切换`() {
        val pm = mockk<PackageManager>(relaxed = true)
        val ctx = mockk<Context>(relaxed = true)
        every { ctx.packageManager } returns pm
        every { ctx.packageName } returns "com.mochi.ledger"
        every { pm.getComponentEnabledSetting(any()) } returns PackageManager.COMPONENT_ENABLED_STATE_ENABLED

        // forceToggle = false 且已 ENABLED：不做无谓切换
        val (okNoToggle, errNoToggle) = ListenerHealthMonitor.restoreAndRefreshComponent(ctx, forceToggle = false)
        assertTrue(okNoToggle)
        assertNull(errNoToggle)
        verify(exactly = 0) { pm.setComponentEnabledSetting(any(), any(), any()) }

        // forceToggle = true 且已 ENABLED：必须执行 DISABLED -> ENABLED
        val (okToggle, errToggle) = ListenerHealthMonitor.restoreAndRefreshComponent(ctx, forceToggle = true)
        assertTrue(okToggle)
        assertNull(errToggle)
        verifyOrder {
            pm.setComponentEnabledSetting(
                any(),
                PackageManager.COMPONENT_ENABLED_STATE_DISABLED,
                PackageManager.DONT_KILL_APP
            )
            pm.setComponentEnabledSetting(
                any(),
                PackageManager.COMPONENT_ENABLED_STATE_ENABLED,
                PackageManager.DONT_KILL_APP
            )
        }

        // 若 DISABLED 阶段抛异常，finally 中仍尝试恢复 ENABLED，并返回失败信息
        val pmFail = mockk<PackageManager>(relaxed = true)
        val ctxFail = mockk<Context>(relaxed = true)
        every { ctxFail.packageManager } returns pmFail
        every { ctxFail.packageName } returns "com.mochi.ledger"
        every { pmFail.getComponentEnabledSetting(any()) } returns PackageManager.COMPONENT_ENABLED_STATE_ENABLED
        every {
            pmFail.setComponentEnabledSetting(any(), PackageManager.COMPONENT_ENABLED_STATE_DISABLED, any())
        } throws SecurityException("mock denied")

        val (okFail, errFail) = ListenerHealthMonitor.restoreAndRefreshComponent(ctxFail, forceToggle = true)
        assertFalse(okFail)
        assertNotNull(errFail)
        verify(exactly = 1) {
            pmFail.setComponentEnabledSetting(
                any(),
                PackageManager.COMPONENT_ENABLED_STATE_ENABLED,
                PackageManager.DONT_KILL_APP
            )
        }
    }
}
