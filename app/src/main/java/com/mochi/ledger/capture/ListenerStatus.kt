package com.mochi.ledger.capture

enum class RetryState { IDLE, FIRST, SECOND, TIMEOUT, REJECTED }

/** 只有系统授权与实际连接同时成立，才可显示成功。 */
enum class ListenerStatus(val title: String, val binding: String, val hint: String) {
    OFF("第 1 步 · 开启通知使用权", "尚未启动", "在系统里允许 Mochi 记账读取通知。应用只在本机筛选交易，命中的通知内容可能保存在账本里。"),
    IDLE("第 2 步 · 监听未连接", "未连接", "通知使用权已开启，但还不能自动记账。请点「立即重连」。"),
    FIRST("第 2 步 · 正在连接", "首次连接中", "自动记账尚未启动。正在请求系统连接，最多等 8 秒。"),
    SECOND("第 2 步 · 正在重试", "第二次连接中", "系统还没有接通监听，正在重试。也可以直接检查授权开关。"),
    TIMEOUT("第 2 步 · 连接超时", "未连接", "8 秒内未收到系统连接确认，暂时不能自动记账。请打开授权页，把 Mochi 记账的开关关掉再打开，然后返回。"),
    REJECTED("第 2 步 · 重连请求失败", "请求失败", "暂时不能自动记账。请打开授权页，关闭再开启 Mochi 记账的通知使用权。"),
    LIVE("自动记账已开启", "已连接", "收到可识别的交易通知时会自动记账。检查结果为 0 笔也可能只是没有新交易。 ");

    companion object {
        fun of(granted: Boolean, connected: Boolean, retry: RetryState): ListenerStatus = when {
            !granted -> OFF
            connected -> LIVE
            else -> when (retry) {
                RetryState.IDLE -> IDLE
                RetryState.FIRST -> FIRST
                RetryState.SECOND -> SECOND
                RetryState.TIMEOUT -> TIMEOUT
                RetryState.REJECTED -> REJECTED
            }
        }
    }
}

enum class RecoveryTrigger {
    SYSTEM_EVENT,
    WATCHDOG,
    APP_RESUME,
    USER_MANUAL,
    USER_FORCE_RESET
}

data class ListenerHealthState(
    val permissionGranted: Boolean = false,
    val componentEnabled: Boolean = true,
    val connected: Boolean = false,
    val retryState: RetryState = RetryState.IDLE,
    val ignoringBatteryOptimizations: Boolean = true,
    val restrictedSettingsSuspected: Boolean = false,
    val lastConnectedAt: Long = 0L,
    val lastScanStatus: String = "",
    val lastError: String? = null,
    val isSystemBound: Boolean = false,
    val isErrorCritical: Boolean = false
) {
    val status: ListenerStatus
        get() = ListenerStatus.of(permissionGranted && componentEnabled, connected, retryState)
    val isLive: Boolean get() = status == ListenerStatus.LIVE
}

enum class CaptureDropReason {
    PARSED_NEW,
    PARSED_MERGE,
    DUPLICATE_REPLAY,
    REJECT_NOISE,
    TITLE_MISMATCH,
    NO_AMOUNT,
    NO_RULE_MATCH,
    GROUP_SUMMARY_SKIPPED,
    EMPTY_CONTENT,
    EXCEPTION
}

data class CaptureDiagnosticRecord(
    val timestampMs: Long,
    val packageName: String,
    val titlePreview: String,
    val bodyPreview: String,
    val reason: CaptureDropReason,
    val detail: String
)
