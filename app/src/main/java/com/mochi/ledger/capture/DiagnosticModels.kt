package com.mochi.ledger.capture

enum class DiagnosticSeverity { PASS, WARN, FAIL }

data class DiagnosticCheckItem(
    val id: String,
    val title: String,
    val statusText: String,
    val severity: DiagnosticSeverity,
    val detail: String,
    val actionHint: String? = null
)

data class DiagnosticEvent(
    val timestampMs: Long,
    val tag: String,
    val message: String,
    val level: DiagnosticSeverity = DiagnosticSeverity.PASS
)

data class ActiveNotifProbeItem(
    val packageName: String,
    val isGroupSummary: Boolean,
    val flagsHex: String,
    val titlePreview: String,
    val bodyPreview: String,
    val extrasKeys: String,
    val inspectionSummary: String
)

data class ActiveNotifSnapshot(
    val available: Boolean,
    val totalCount: Int,
    val targetCount: Int,
    val errorMessage: String? = null,
    val items: List<ActiveNotifProbeItem> = emptyList()
)

data class LoopbackTestResult(
    val success: Boolean,
    val latencyMs: Long,
    val stage: String,
    val message: String
)

data class StabilityMetricsSnapshot(
    val dbSizeBytes: Long = 0L,
    val rawEventCount: Int = 0,
    val prunableIgnoreRawCount: Int = 0,
    val bgExceptionCount: Int = 0,
    val lastPruneRemovedCount: Int = 0,
    val lastPruneAtMs: Long = 0L,
    val keepAliveBlockedCount: Int = 0
)

data class UnlistedPackageStat(
    val packageName: String,
    val count: Int,
    val lastSeenAtMs: Long
)

data class AccessibilityCaptureRecord(
    val timestampMs: Long,
    val packageName: String,
    val nodeCount: Int,
    val pageType: String,
    val outcome: String,
    val summaryPreview: String
)

data class AccessibilityHeartbeatSnapshot(
    val serviceConnected: Boolean = false,
    val lastConnectedAtMs: Long = 0L,
    val totalEventCount: Int = 0,
    val wechatEventCount: Int = 0,
    val alipayEventCount: Int = 0,
    val lastWechatEventAtMs: Long = 0L,
    val lastWechatWindowCount: Int = 0,
    val lastWechatNodeCount: Int = 0,
    val lastWechatActivityOrClass: String = "",
    val lastWechatSamplePreview: String = "",
    val autoCheckRunCount: Int = 0,
    val peakWechatNodeCount: Int = 0,
    val lastNonZeroWechatAtMs: Long = 0L,
    val lastNonZeroWechatPreview: String = "",
    val lastWechatEventTextPreview: String = "",
    val lastWindowStateClass: String = "",
    val ocrFallbackAttempts: Int = 0,
    val ocrFallbackSuccessCount: Int = 0,
    val lastOcrFallbackStatus: String = "",
    val lastOcrNodeCount: Int = 0,
    val lastOcrSamplePreview: String = ""
)

data class DiagnosticReportSnapshot(
    val appVersion: String,
    val deviceInfo: String,
    val generatedAtMs: Long,
    val checks: List<DiagnosticCheckItem>,
    val totalAnyNotifReceived: Int,
    val lastAnyNotifAtMs: Long,
    val lastTargetNotifAtMs: Long,
    val activeSnapshot: ActiveNotifSnapshot,
    val crashLogPreview: String?,
    val stability: StabilityMetricsSnapshot? = null,
    val recentUnlistedPackages: List<UnlistedPackageStat> = emptyList(),
    val accessibilityEnabled: Boolean = false,
    val accessibilityComponentEnabled: Boolean = false,
    val recentAccessibilityLogs: List<AccessibilityCaptureRecord> = emptyList(),
    val accessibilityHeartbeat: AccessibilityHeartbeatSnapshot = AccessibilityHeartbeatSnapshot()
)
