package com.mochi.ledger.ui.screens

import com.mochi.ledger.capture.AccessibilityHeartbeatSnapshot
import com.mochi.ledger.capture.CaptureDropReason
import com.mochi.ledger.capture.DiagnosticCheckItem
import com.mochi.ledger.capture.DiagnosticSeverity
import com.mochi.ledger.capture.StabilityMetricsSnapshot
import com.mochi.ledger.capture.UnlistedPackageStat
import com.mochi.ledger.domain.model.PKG_ALIPAY
import com.mochi.ledger.domain.model.PKG_WECHAT
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale
import kotlin.math.roundToLong

internal data class DiagnosticHealthSummary(
    val passCount: Int,
    val warnCount: Int,
    val failCount: Int,
    val headline: String
)

internal data class StabilityHealthSummary(
    val severity: DiagnosticSeverity,
    val badgeText: String,
    val headline: String
)

internal object DiagnosticUiFormatter {
    private val zoneShanghai: ZoneId = ZoneId.of("Asia/Shanghai")
    private val dateTimeFmt: DateTimeFormatter = DateTimeFormatter.ofPattern("MM-dd HH:mm:ss")
    private val timeOnlyFmt: DateTimeFormatter = DateTimeFormatter.ofPattern("HH:mm:ss")

    fun summarizeChecks(checks: List<DiagnosticCheckItem>): DiagnosticHealthSummary =
        summarizeSeverities(checks.map { it.severity })

    fun summarizeSeverities(severities: List<DiagnosticSeverity>): DiagnosticHealthSummary {
        var pass = 0
        var warn = 0
        var fail = 0
        for (sev in severities) {
            when (sev) {
                DiagnosticSeverity.PASS -> pass++
                DiagnosticSeverity.WARN -> warn++
                DiagnosticSeverity.FAIL -> fail++
            }
        }
        val headline = when {
            severities.isEmpty() -> "尚无体检数据，请点击刷新体检"
            fail > 0 -> "发现 $fail 项阻塞问题${if (warn > 0) "、$warn 项警告" else ""}，建议优先处理红标项"
            warn > 0 -> "核心通道可用，但有 $warn 项风险提示，建议一并优化防漏记"
            else -> "全部 $pass 项体检均正常，自动记账通道处于健康状态"
        }
        return DiagnosticHealthSummary(
            passCount = pass,
            warnCount = warn,
            failCount = fail,
            headline = headline
        )
    }

    fun formatTimestamp(timestampMs: Long, emptyText: String = "暂无记录"): String {
        if (timestampMs <= 0L) return emptyText
        return Instant.ofEpochMilli(timestampMs).atZone(zoneShanghai).format(dateTimeFmt)
    }

    fun formatTimeOnly(timestampMs: Long, emptyText: String = "--:--:--"): String {
        if (timestampMs <= 0L) return emptyText
        return Instant.ofEpochMilli(timestampMs).atZone(zoneShanghai).format(timeOnlyFmt)
    }

    fun dropReasonLabel(reason: CaptureDropReason): String = when (reason) {
        CaptureDropReason.PARSED_NEW -> "已新增"
        CaptureDropReason.PARSED_MERGE -> "已合并"
        CaptureDropReason.DUPLICATE_REPLAY -> "重复回放"
        CaptureDropReason.REJECT_NOISE -> "噪音过滤"
        CaptureDropReason.TITLE_MISMATCH -> "标题不匹配"
        CaptureDropReason.EMPTY_CONTENT -> "无正文"
        CaptureDropReason.NO_AMOUNT -> "无金额"
        CaptureDropReason.NO_RULE_MATCH -> "未命中规则"
        CaptureDropReason.GROUP_SUMMARY_SKIPPED -> "汇总跳过"
        CaptureDropReason.EXCEPTION -> "处理异常"
    }

    fun formatPackageDisplay(packageName: String): String = when (packageName) {
        PKG_WECHAT -> "微信 ($packageName)"
        PKG_ALIPAY -> "支付宝 ($packageName)"
        else -> packageName
    }

    fun formatUnlistedPackageLine(stat: UnlistedPackageStat): String =
        "${stat.packageName} · ${stat.count} 次 · 最近 ${formatTimeOnly(stat.lastSeenAtMs)}"

    fun summarizeUnlistedPackages(list: List<UnlistedPackageStat>): String {
        if (list.isEmpty()) return "暂无非白名单通知记录"
        val totalCount = list.sumOf { it.count.coerceAtLeast(0) }
        return "共 ${list.size} 个来源，累计 $totalCount 条通知"
    }

    fun formatStorageSize(bytes: Long): String {
        if (bytes <= 0L) return "0 B"
        val kb = 1024L
        val mb = kb * 1024L
        val gb = mb * 1024L
        return when {
            bytes < kb -> "$bytes B"
            bytes < mb -> "${(bytes / kb.toDouble()).roundToLong().coerceAtLeast(1L)} KB"
            bytes < gb -> String.format(Locale.US, "%.1f MB", bytes / mb.toDouble())
            else -> String.format(Locale.US, "%.2f GB", bytes / gb.toDouble())
        }
    }

    fun summarizeStability(metrics: StabilityMetricsSnapshot): StabilityHealthSummary = when {
        metrics.bgExceptionCount > 0 -> StabilityHealthSummary(
            severity = DiagnosticSeverity.FAIL,
            badgeText = "有异常",
            headline = "检测到 ${metrics.bgExceptionCount} 次后台拦截异常，建议查看崩溃日志或复制报告排查"
        )
        metrics.keepAliveBlockedCount > 0 && metrics.prunableIgnoreRawCount > 0 -> StabilityHealthSummary(
            severity = DiagnosticSeverity.WARN,
            badgeText = "待优化",
            headline = "发生 ${metrics.keepAliveBlockedCount} 次保活启动受限，且有 ${metrics.prunableIgnoreRawCount} 条过期忽略日志可清理"
        )
        metrics.keepAliveBlockedCount > 0 -> StabilityHealthSummary(
            severity = DiagnosticSeverity.WARN,
            badgeText = "待优化",
            headline = "发生 ${metrics.keepAliveBlockedCount} 次保活后台启动受限，建议关闭 Mochi 的系统电池优化"
        )
        metrics.prunableIgnoreRawCount > 0 -> StabilityHealthSummary(
            severity = DiagnosticSeverity.WARN,
            badgeText = "可清理",
            headline = "发现 ${metrics.prunableIgnoreRawCount} 条过期忽略抓包日志，可一键清理释放存储空间"
        )
        else -> StabilityHealthSummary(
            severity = DiagnosticSeverity.PASS,
            badgeText = "健康",
            headline = "后台运行稳定，数据库与抓包缓存处于健康状态"
        )
    }

    fun accessibilityPageTypeLabel(pageType: String): String = when (pageType) {
        "PAY_SUCCESS_PAGE" -> "支付成功页"
        "PAY_SUCCESS_PAGE_OCR" -> "支付成功页(OCR)"
        "COLLECT_PAGE" -> "收款到账页"
        "COLLECT_PAGE_OCR" -> "收款到账页(OCR)"
        "WITHDRAWAL_PAGE" -> "提现/互转页"
        "WITHDRAWAL_PAGE_OCR" -> "提现/互转页(OCR)"
        "BILL_DETAIL_PAGE" -> "账单详情页"
        "BILL_DETAIL_PAGE_OCR" -> "账单详情页(OCR)"
        "BILL_LIST" -> "账单列表顺路抓"
        "NEAR_MISS" -> "疑似支付页未命中"
        "NEAR_MISS_OCR" -> "疑似支付页未命中(OCR)"
        "ERROR" -> "采集异常"
        else -> pageType.ifBlank { "未知页面" }
    }

    fun summarizeAccessibilityStatus(
        componentEnabled: Boolean,
        serviceEnabled: Boolean,
        logCount: Int
    ): String = when {
        componentEnabled && serviceEnabled -> "支付页辅助运行中 · 近期记录 ${logCount.coerceAtLeast(0)} 条"
        componentEnabled -> "辅助组件已启，待系统无障碍开启"
        else -> "未启用（开启后可捕获微信前台付款、提现与账单详情）"
    }

    fun formatAccessibilityHeartbeatSummary(hb: AccessibilityHeartbeatSnapshot): String = when {
        !hb.serviceConnected -> "无障碍服务未建立实时连接（若系统开关已开，请关闭重开一次 Mochi 无障碍）"
        hb.totalEventCount <= 0 -> "服务已真实连接，暂未收到微信/支付宝界面事件"
        else -> "已真实连接 · 收到事件 ${hb.totalEventCount} 次（微信 ${hb.wechatEventCount} / 支付宝 ${hb.alipayEventCount}）· 采检 ${hb.autoCheckRunCount} 次 · 微信最近 ${hb.lastWechatWindowCount} 窗/${hb.lastWechatNodeCount} 节点（峰值 ${hb.peakWechatNodeCount}）"
    }

    fun formatOcrFallbackSummary(hb: AccessibilityHeartbeatSnapshot): String =
        if (hb.ocrFallbackAttempts <= 0) {
            "离线 OCR 穿透：尚未触发（仅在微信/支付宝无障碍节点为空时自动启用）"
        } else {
            "离线 OCR 穿透：尝试 ${hb.ocrFallbackAttempts} 次 · 命中 ${hb.ocrFallbackSuccessCount} 次 · 最近：${hb.lastOcrFallbackStatus.ifBlank { "未知" }}（${hb.lastOcrNodeCount} 节点）"
        }
}
