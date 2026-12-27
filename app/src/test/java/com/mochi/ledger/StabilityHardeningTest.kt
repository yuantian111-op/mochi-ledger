package com.mochi.ledger

import android.content.Context
import android.content.SharedPreferences
import com.mochi.ledger.capture.ActiveNotifSnapshot
import com.mochi.ledger.capture.BillAccessibilityService
import com.mochi.ledger.capture.DiagnosticEngine
import com.mochi.ledger.capture.DiagnosticReportSnapshot
import com.mochi.ledger.capture.ListenerKeepAliveService
import com.mochi.ledger.capture.StabilityMetricsSnapshot
import com.mochi.ledger.data.db.AppDatabase
import com.mochi.ledger.data.db.RawEventDao
import com.mochi.ledger.data.db.RawEventEntity
import com.mochi.ledger.data.prefs.UserPrefs
import com.mochi.ledger.data.repo.LedgerRepository
import com.mochi.ledger.domain.model.PKG_ALIPAY
import com.mochi.ledger.domain.model.PKG_WECHAT
import com.mochi.ledger.parser.NotificationParser
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.slot
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File

class StabilityHardeningTest {

    @TempDir
    lateinit var tempDir: File

    @Test
    fun `shouldBackoffAfterFailure respects cooldown foreground bypass and clock rollback`() {
        val cooldown = ListenerKeepAliveService.FGS_FAIL_COOLDOWN_MS
        assertEquals(5L * 60_000L, cooldown)

        val lastFail = 1_700_000_000_000L

        // 从未失败（0 或负数）-> 不退避
        assertFalse(ListenerKeepAliveService.shouldBackoffAfterFailure(0L, lastFail, fromForeground = false))
        assertFalse(ListenerKeepAliveService.shouldBackoffAfterFailure(-1L, lastFail, fromForeground = false))

        // 冷却期内后台触发 -> 退避
        assertTrue(ListenerKeepAliveService.shouldBackoffAfterFailure(lastFail, lastFail, fromForeground = false))
        assertTrue(ListenerKeepAliveService.shouldBackoffAfterFailure(lastFail, lastFail + 1_000L, fromForeground = false))
        assertTrue(ListenerKeepAliveService.shouldBackoffAfterFailure(lastFail, lastFail + cooldown - 1L, fromForeground = false))

        // 冷却期内前台触发 -> 不退避（允许立即重试并清除退避）
        assertFalse(ListenerKeepAliveService.shouldBackoffAfterFailure(lastFail, lastFail + 1_000L, fromForeground = true))

        // 时钟回拨时后台保守退避
        assertTrue(ListenerKeepAliveService.shouldBackoffAfterFailure(lastFail, lastFail - 10_000L, fromForeground = false))

        // 到达及超过冷却期 -> 放行
        assertFalse(ListenerKeepAliveService.shouldBackoffAfterFailure(lastFail, lastFail + cooldown, fromForeground = false))
        assertFalse(ListenerKeepAliveService.shouldBackoffAfterFailure(lastFail, lastFail + cooldown + 60_000L, fromForeground = false))

        // 自定义冷却窗口
        assertTrue(ListenerKeepAliveService.shouldBackoffAfterFailure(10_000L, 19_999L, fromForeground = false, cooldownMs = 10_000L))
        assertFalse(ListenerKeepAliveService.shouldBackoffAfterFailure(10_000L, 20_000L, fromForeground = false, cooldownMs = 10_000L))
    }

    @Test
    fun `BillAccessibilityService shouldHandlePackage only allows WeChat and Alipay`() {
        assertTrue(BillAccessibilityService.shouldHandlePackage(PKG_WECHAT))
        assertTrue(BillAccessibilityService.shouldHandlePackage(PKG_ALIPAY))

        assertFalse(BillAccessibilityService.shouldHandlePackage(null))
        assertFalse(BillAccessibilityService.shouldHandlePackage(""))
        assertFalse(BillAccessibilityService.shouldHandlePackage("   "))
        assertFalse(BillAccessibilityService.shouldHandlePackage("com.android.systemui"))
        assertFalse(BillAccessibilityService.shouldHandlePackage("com.tencent.tim"))
        assertFalse(BillAccessibilityService.shouldHandlePackage("$PKG_WECHAT.fake"))
        assertFalse(BillAccessibilityService.shouldHandlePackage("fake.$PKG_ALIPAY"))
    }

    @Test
    fun `computeRetentionCutoffMs enforces safe lower bound and exact 90 day window`() {
        val now = 1_800_000_000_000L
        val expected90d = now - 90L * 86_400_000L
        assertEquals(expected90d, LedgerRepository.computeRetentionCutoffMs(now, 90))
        assertEquals(expected90d, LedgerRepository.computeRetentionCutoffMs(now))

        // 非法天数（0 或负数）钳位到至少 1 天
        assertEquals(now - 86_400_000L, LedgerRepository.computeRetentionCutoffMs(now, 0))
        assertEquals(now - 86_400_000L, LedgerRepository.computeRetentionCutoffMs(now, -30))

        // 极小当前时间戳钳位到 0，避免负数 cutoff
        assertEquals(0L, LedgerRepository.computeRetentionCutoffMs(1_000L, 90))
    }

    @Test
    fun `pruneOldIgnoredRawEvents getStorageStats and getGoldenCandidates use bounded DAO queries`() = runTest {
        val rawDao = mockk<RawEventDao>()
        val db = mockk<AppDatabase>(relaxed = true)
        every { db.rawEventDao() } returns rawDao
        val ctx = mockk<Context>(relaxed = true)
        val prefs = mockk<UserPrefs>(relaxed = true)
        val parser = mockk<NotificationParser>(relaxed = true)

        val deleteCutoff = slot<Long>()
        coEvery { rawDao.deletePrunableIgnoredBefore(capture(deleteCutoff)) } returns 17
        val countCutoff = slot<Long>()
        coEvery { rawDao.countAll() } returns 120
        coEvery { rawDao.countPrunableIgnoredBefore(capture(countCutoff)) } returns 17
        val latestLimit = slot<Int>()
        coEvery { rawDao.getLatestSync(capture(latestLimit)) } returns listOf(
            RawEventEntity(
                id = 120L,
                sourceType = "WECHAT_NOTIF",
                notifKey = "k1",
                rawHash = "h1",
                packageName = PKG_WECHAT,
                rawTitle = "微信支付",
                rawContent = "支付成功10元",
                postTime = 1_700_000_000_000L,
                capturedAt = 1_700_000_000_000L,
                decision = "NEW",
                linkedTxId = 5L
            )
        )

        val repo = LedgerRepository(ctx, db, prefs, parser)

        val before = System.currentTimeMillis()
        val deleted = repo.pruneOldIgnoredRawEvents(90)
        val after = System.currentTimeMillis()
        assertEquals(17, deleted)
        assertTrue(deleteCutoff.captured in (before - 90L * 86_400_000L)..(after - 90L * 86_400_000L))
        val (lastRemoved, lastAt) = DiagnosticEngine.getLastPruneResult()
        assertEquals(17, lastRemoved)
        assertTrue(lastAt in before..after)

        val beforeStats = System.currentTimeMillis()
        val (total, prunable) = repo.getStorageStats(90)
        val afterStats = System.currentTimeMillis()
        assertEquals(120, total)
        assertEquals(17, prunable)
        assertTrue(countCutoff.captured in (beforeStats - 90L * 86_400_000L)..(afterStats - 90L * 86_400_000L))

        val candidates = repo.getGoldenCandidates(limit = 50)
        assertEquals(50, latestLimit.captured)
        assertEquals(1, candidates.size)
        assertEquals(120L, candidates[0].id)
        coVerify(exactly = 0) { rawDao.getAllSync() }
    }

    @Test
    fun `DiagnosticEngine recordPruneResult DB sizing and shareable stability section work cleanly`() = runTest {
        DiagnosticEngine.recordPruneResult(removedCount = -5, atMs = 1_700_123_456_000L)
        assertEquals(0 to 1_700_123_456_000L, DiagnosticEngine.getLastPruneResult())

        DiagnosticEngine.recordPruneResult(removedCount = 42, atMs = 1_700_123_456_789L)
        assertEquals(42 to 1_700_123_456_789L, DiagnosticEngine.getLastPruneResult())

        val dbBase = File(tempDir, "mochi_ledger.db").apply { writeBytes(ByteArray(100)) }
        File("${dbBase.path}-wal").writeBytes(ByteArray(250))
        File("${dbBase.path}-shm").writeBytes(ByteArray(50))

        val ctx = mockk<Context>(relaxed = true)
        every { ctx.applicationContext } returns ctx
        every { ctx.getDatabasePath("mochi_ledger.db") } returns dbBase
        every { ctx.filesDir } returns tempDir

        assertEquals(400L, DiagnosticEngine.computeDatabaseTotalBytes(ctx))
        assertEquals("512 B", DiagnosticEngine.formatBytes(512L))
        assertEquals("2.0 KB", DiagnosticEngine.formatBytes(2048L))
        assertEquals("1.50 MB", DiagnosticEngine.formatBytes((1.5 * 1024 * 1024).toLong()))

        val collected = DiagnosticEngine.collectStabilityMetrics(ctx)
        assertEquals(400L, collected.dbSizeBytes)
        assertEquals(42, collected.lastPruneRemovedCount)
        assertEquals(1_700_123_456_789L, collected.lastPruneAtMs)

        // 即使 Context 抛出异常，collectStabilityMetrics 也必须安全降级不抛出
        val brokenCtx = mockk<Context>(relaxed = true)
        every { brokenCtx.applicationContext } returns brokenCtx
        every { brokenCtx.getDatabasePath(any()) } throws IllegalStateException("disk error")
        every { brokenCtx.getSharedPreferences(any(), any()) } throws IllegalStateException("prefs error")
        val fallback = DiagnosticEngine.collectStabilityMetrics(brokenCtx)
        assertEquals(0L, fallback.dbSizeBytes)
        assertEquals(0, fallback.bgExceptionCount)
        assertEquals(0, fallback.keepAliveBlockedCount)

        val snapshot = DiagnosticReportSnapshot(
            appVersion = "v0.8.3 (12)",
            deviceInfo = "TestDevice / Android 15 (SDK 35)",
            generatedAtMs = 1_700_123_456_789L,
            checks = emptyList(),
            totalAnyNotifReceived = 0,
            lastAnyNotifAtMs = 0L,
            lastTargetNotifAtMs = 0L,
            activeSnapshot = ActiveNotifSnapshot(available = false, totalCount = 0, targetCount = 0),
            crashLogPreview = null,
            stability = StabilityMetricsSnapshot(
                dbSizeBytes = 2048L,
                rawEventCount = 300,
                prunableIgnoreRawCount = 85,
                bgExceptionCount = 2,
                lastPruneRemovedCount = 42,
                lastPruneAtMs = 1_700_123_456_789L,
                keepAliveBlockedCount = 1
            )
        )
        val report = DiagnosticEngine.buildShareableReportInternal(snapshot, null, emptyList(), emptyList())
        assertTrue(report.contains("[稳定性与存储健康]"))
        assertTrue(report.contains("2.0 KB"))
        assertTrue(report.contains("300"))
        assertTrue(report.contains("85"))
        assertTrue(report.contains("2 次"))
        assertTrue(report.contains("1 次"))
        assertTrue(report.contains("42"))
    }

    @Test
    fun `CrashLogger tracks background exception count and resets on clearCrashLog`() {
        val backing = mutableMapOf<String, Any>()
        val editor = mockk<SharedPreferences.Editor>(relaxed = true)
        val sp = mockk<SharedPreferences>(relaxed = true)
        every { sp.getInt(any(), any()) } answers {
            val k = firstArg<String>()
            val d = secondArg<Int>()
            (backing[k] as? Int) ?: d
        }
        every { sp.edit() } returns editor
        every { editor.putInt(any(), any()) } answers {
            backing[firstArg()] = secondArg<Int>()
            editor
        }
        every { editor.apply() } answers { }

        val ctx = mockk<Context>(relaxed = true)
        every { ctx.applicationContext } returns ctx
        every { ctx.filesDir } returns tempDir
        every { ctx.getSharedPreferences("mochi_stability_prefs", Context.MODE_PRIVATE) } returns sp

        assertEquals(0, CrashLogger.getBackgroundExceptionCount(ctx))
        CrashLogger.logBackgroundException(ctx, "TestTag", IllegalStateException("boom1"))
        CrashLogger.logBackgroundException(ctx, "TestTag", RuntimeException("boom2"))
        assertEquals(2, CrashLogger.getBackgroundExceptionCount(ctx))

        CrashLogger.clearCrashLog(ctx)
        assertEquals(0, CrashLogger.getBackgroundExceptionCount(ctx))
    }
}
