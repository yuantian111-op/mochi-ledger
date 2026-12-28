package com.mochi.ledger.capture

import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

internal object DiagnosticReportBuilder {
    const val CRASH_PREVIEW_MAX_LEN = 1_500
    const val SHARE_ACCESSIBILITY_LIMIT = 15

    fun formatBytes(bytes: Long): String {
        val safe = bytes.coerceAtLeast(0L)
        return when {
            safe >= 1024L * 1024L -> String.format(Locale.US, "%.2f MB", safe / (1024.0 * 1024.0))
            safe >= 1024L -> String.format(Locale.US, "%.1f KB", safe / 1024.0)
            else -> "$safe B"
        }
    }

    fun buildChecks(
        health: ListenerHealthState,
        postNotifEnabled: Boolean,
        keepAlivePref: Boolean,
        keepAliveRunning: Boolean,
        a11yComponentEnabled: Boolean,
        a11yServiceEnabled: Boolean,
        a11yHeartbeat: AccessibilityHeartbeatSnapshot,
        totalAny: Int,
        lastAny: Long,
        lastTarget: Long,
        crashRaw: String?
    ): List<DiagnosticCheckItem> = listOf(
        buildPermCheck(health),
        buildComponentCheck(health),
        buildBoundCheck(health),
        buildPostNotifCheck(postNotifEnabled),
        buildBatteryOptCheck(health),
        buildKeepAliveCheck(keepAlivePref, keepAliveRunning, health.permissionGranted),
        buildAccessibilityCheck(a11yComponentEnabled, a11yServiceEnabled, a11yHeartbeat),
        buildTrafficCheck(health, totalAny, lastAny, lastTarget),
        buildCrashCheck(crashRaw)
    )

    private fun buildPermCheck(health: ListenerHealthState): DiagnosticCheckItem =
        if (health.permissionGranted) {
            DiagnosticCheckItem(
                id = "perm_listener",
                title = "通知使用权",
                statusText = "已授权",
                severity = DiagnosticSeverity.PASS,
                detail = "系统已允许 Mochi 读取通知内容（仅本地解析，不联网）。"
            )
        } else {
            val hint = if (health.restrictedSettingsSuspected) {
                "Android 13+ 侧载安装请先在「应用信息 → 右上角 → 允许受限设置」解锁，再开启通知使用权。"
            } else {
                "请前往系统「通知使用权」开启 Mochi 记账。"
            }
            DiagnosticCheckItem(
                id = "perm_listener",
                title = "通知使用权",
                statusText = "未授权",
                severity = DiagnosticSeverity.FAIL,
                detail = "未获得通知使用权，自动记账无法工作。",
                actionHint = hint
            )
        }

    private fun buildComponentCheck(health: ListenerHealthState): DiagnosticCheckItem =
        if (health.componentEnabled) {
            DiagnosticCheckItem(
                id = "component_enabled",
                title = "记录采样组件",
                statusText = "已启用",
                severity = DiagnosticSeverity.PASS,
                detail = "TxNotificationListenerService 组件处于可绑定状态。"
            )
        } else {
            DiagnosticCheckItem(
                id = "component_enabled",
                title = "记录采样组件",
                statusText = "已禁用",
                severity = DiagnosticSeverity.FAIL,
                detail = "采样服务组件被系统或异常禁用，系统不会派发通知。",
                actionHint = "请点击「重置并重连」或重装应用恢复组件。"
            )
        }

    private fun buildBoundCheck(health: ListenerHealthState): DiagnosticCheckItem = when {
        health.isLive -> DiagnosticCheckItem(
            id = "system_bound",
            title = "系统服务绑定态",
            statusText = "已完全连接",
            severity = DiagnosticSeverity.PASS,
            detail = "已收到 onListenerConnected 回调，正在实时监听通知。"
        )
        health.isSystemBound -> DiagnosticCheckItem(
            id = "system_bound",
            title = "系统服务绑定态",
            statusText = "已绑定待连接",
            severity = DiagnosticSeverity.WARN,
            detail = "已完成 onBind，正在等待系统回调 onListenerConnected（部分 ROM 会延迟或卡住）。",
            actionHint = "请尝试执行「通道环回自检」验证实际派发，或关闭再开启通知使用权。"
        )
        health.permissionGranted -> DiagnosticCheckItem(
            id = "system_bound",
            title = "系统服务绑定态",
            statusText = "未绑定",
            severity = DiagnosticSeverity.FAIL,
            detail = "已授权但系统尚未绑定采样服务（${health.lastError ?: health.status.binding}）。",
            actionHint = "请点击「立即重连」，或检查系统自启动与后台冻结策略。"
        )
        else -> DiagnosticCheckItem(
            id = "system_bound",
            title = "系统服务绑定态",
            statusText = "未启动",
            severity = DiagnosticSeverity.FAIL,
            detail = "请先开启通知使用权。"
        )
    }

    private fun buildPostNotifCheck(enabled: Boolean): DiagnosticCheckItem =
        if (enabled) {
            DiagnosticCheckItem(
                id = "post_notif",
                title = "应用通知发送权限",
                statusText = "已开启",
                severity = DiagnosticSeverity.PASS,
                detail = "可正常发送记账轻提醒、守护通知及通道环回自检通知。"
            )
        } else {
            DiagnosticCheckItem(
                id = "post_notif",
                title = "应用通知发送权限",
                statusText = "未开启",
                severity = DiagnosticSeverity.WARN,
                detail = "无法发送自检通知和入账提醒（不影响监听其他 App，但会导致无法执行环回自检）。",
                actionHint = "请在系统设置中开启 Mochi 记账的通知权限。"
            )
        }

    private fun buildBatteryOptCheck(health: ListenerHealthState): DiagnosticCheckItem =
        if (health.ignoringBatteryOptimizations) {
            DiagnosticCheckItem(
                id = "battery_opt",
                title = "忽略电池优化",
                statusText = "已加白名单",
                severity = DiagnosticSeverity.PASS,
                detail = "已忽略电池优化，后台存活更稳定。"
            )
        } else {
            DiagnosticCheckItem(
                id = "battery_opt",
                title = "忽略电池优化",
                statusText = "受限中",
                severity = DiagnosticSeverity.WARN,
                detail = "未加入电池优化白名单，息屏或后台运行后可能被系统冻结断连。",
                actionHint = "建议设为「无限制 / 忽略电池优化」。"
            )
        }

    private fun buildKeepAliveCheck(
        prefEnabled: Boolean,
        isRunning: Boolean,
        permissionGranted: Boolean
    ): DiagnosticCheckItem = when {
        !prefEnabled -> DiagnosticCheckItem(
            id = "keep_alive",
            title = "常驻保活前台服务",
            statusText = "已关闭",
            severity = DiagnosticSeverity.WARN,
            detail = "用户已关闭后台守护服务，在国产 ROM 上更容易被清理断连。",
            actionHint = "如遇断连，建议开启「后台常驻守护」。"
        )
        isRunning -> DiagnosticCheckItem(
            id = "keep_alive",
            title = "常驻保活前台服务",
            statusText = "运行中",
            severity = DiagnosticSeverity.PASS,
            detail = "静默前台守护服务正在运行，降低系统回收风险。"
        )
        permissionGranted -> DiagnosticCheckItem(
            id = "keep_alive",
            title = "常驻保活前台服务",
            statusText = "已开启未运行",
            severity = DiagnosticSeverity.WARN,
            detail = "开关已开启但服务尚未启动（可能受电池优化或后台启动限制影响）。",
            actionHint = "返回首页或点击「立即重连」并加入电池优化白名单。"
        )
        else -> DiagnosticCheckItem(
            id = "keep_alive",
            title = "常驻保活前台服务",
            statusText = "待授权启动",
            severity = DiagnosticSeverity.WARN,
            detail = "开启通知使用权后将自动启动守护。"
        )
    }

    fun buildAccessibilityCheck(
        componentEnabled: Boolean,
        serviceEnabled: Boolean,
        heartbeat: AccessibilityHeartbeatSnapshot
    ): DiagnosticCheckItem = when {
        serviceEnabled && heartbeat.serviceConnected -> DiagnosticCheckItem(
            id = "accessibility_helper",
            title = "无障碍支付页辅助",
            statusText = "已真实连接",
            severity = DiagnosticSeverity.PASS,
            detail = "无障碍服务已真实连接：累计事件 ${heartbeat.totalEventCount} 次，微信事件 ${heartbeat.wechatEventCount} 次，最近微信节点 ${heartbeat.lastWechatNodeCount} 个。"
        )
        serviceEnabled && !heartbeat.serviceConnected -> DiagnosticCheckItem(
            id = "accessibility_helper",
            title = "无障碍支付页辅助",
            statusText = "系统已开但服务未连接",
            severity = DiagnosticSeverity.WARN,
            detail = "系统无障碍开关已开，但尚未收到 onServiceConnected 回调（常见于覆盖升级或后台冻结导致的失联）。",
            actionHint = "请在系统「无障碍」设置中关闭 Mochi 记账后再重新开启，以强制系统重新绑定。"
        )
        componentEnabled && !serviceEnabled -> DiagnosticCheckItem(
            id = "accessibility_helper",
            title = "无障碍支付页辅助",
            statusText = "待系统开启",
            severity = DiagnosticSeverity.WARN,
            detail = "组件已启用，但系统无障碍设置中尚未开启 Mochi 支付页辅助。",
            actionHint = "请前往系统「无障碍」服务中开启 Mochi 记账，提升微信前台支付与提现捕获率。"
        )
        else -> DiagnosticCheckItem(
            id = "accessibility_helper",
            title = "无障碍支付页辅助",
            statusText = "未启用（建议开启）",
            severity = DiagnosticSeverity.WARN,
            detail = "微信前台扫码与提现常无系统通知，建议开启支付页辅助以补齐自动记账。",
            actionHint = "可在设置中开启「支付页无障碍辅助」并完成系统授权。"
        )
    }

    private fun buildTrafficCheck(
        health: ListenerHealthState,
        totalAny: Int,
        lastAnyAtMs: Long,
        lastTargetAtMs: Long
    ): DiagnosticCheckItem = when {
        totalAny > 0 -> {
            val anyTime = formatShortTime(lastAnyAtMs)
            val targetTime = if (lastTargetAtMs > 0L) formatShortTime(lastTargetAtMs) else "暂无"
            DiagnosticCheckItem(
                id = "notif_traffic",
                title = "实时通知接收心跳",
                statusText = "已收到 $totalAny 条",
                severity = DiagnosticSeverity.PASS,
                detail = "最近任意通知：$anyTime · 最近白名单支付/短信通知：$targetTime。"
            )
        }
        health.isLive || health.isSystemBound -> DiagnosticCheckItem(
            id = "notif_traffic",
            title = "实时通知接收心跳",
            statusText = "暂无到达",
            severity = DiagnosticSeverity.WARN,
            detail = "当前进程启动后收到 0 条通知回调，尚不能证明系统实际在派发通知。",
            actionHint = "请点击「通道环回自检」立刻验证系统派发通道是否畅通。"
        )
        else -> DiagnosticCheckItem(
            id = "notif_traffic",
            title = "实时通知接收心跳",
            statusText = "未连接",
            severity = DiagnosticSeverity.FAIL,
            detail = "服务未连接，累计接收 0 条通知。"
        )
    }

    private fun buildCrashCheck(crashRaw: String?): DiagnosticCheckItem =
        if (crashRaw.isNullOrBlank()) {
            DiagnosticCheckItem(
                id = "crash_log",
                title = "最近异常/崩溃日志",
                statusText = "无异常",
                severity = DiagnosticSeverity.PASS,
                detail = "未检测到崩溃或后台异常记录。"
            )
        } else {
            val firstLine = crashRaw.lineSequence().firstOrNull { it.isNotBlank() }?.take(80).orEmpty()
            DiagnosticCheckItem(
                id = "crash_log",
                title = "最近异常/崩溃日志",
                statusText = "有记录",
                severity = DiagnosticSeverity.WARN,
                detail = "发现异常日志：$firstLine",
                actionHint = "请复制完整诊断报告查看崩溃摘要并反馈排查。"
            )
        }

    fun buildShareableReportInternal(
        snapshot: DiagnosticReportSnapshot,
        loopback: LoopbackTestResult?,
        recentEvents: List<DiagnosticEvent>,
        recentDiagnostics: List<CaptureDiagnosticRecord>,
        stability: StabilityMetricsSnapshot? = snapshot.stability
    ): String {
        val timeFmt = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.CHINA)
        return buildString {
            appendLine("=== Mochi 记账 · 自动记账故障诊断报告 ===")
            appendLine("应用版本：${snapshot.appVersion}")
            appendLine("设备信息：${snapshot.deviceInfo}")
            appendLine("生成时间：${timeFmt.format(Date(snapshot.generatedAtMs))}")
            appendLine()
            appendLine("[1] 核心体检项（${snapshot.checks.size} 项）")
            snapshot.checks.forEach { item ->
                val icon = when (item.severity) {
                    DiagnosticSeverity.PASS -> "PASS"
                    DiagnosticSeverity.WARN -> "WARN"
                    DiagnosticSeverity.FAIL -> "FAIL"
                }
                appendLine("- [$icon] ${item.title}：${item.statusText} | ${maskSensitive(item.detail, 120)}")
                if (!item.actionHint.isNullOrBlank()) {
                    appendLine("  建议：${item.actionHint}")
                }
            }
            appendLine()
            appendLine("[2] 通道环回自检")
            if (loopback == null) {
                appendLine("- 未执行")
            } else {
                appendLine("- 结果：${if (loopback.success) "成功" else "失败"} (${loopback.stage}, ${loopback.latencyMs}ms)")
                appendLine("- 说明：${maskSensitive(loopback.message, 160)}")
            }
            appendLine()
            appendLine("[3] 通知到达心跳")
            appendLine("- 累计任意通知：${snapshot.totalAnyNotifReceived} 条")
            appendLine("- 最近任意通知：${formatFullTime(snapshot.lastAnyNotifAtMs)}")
            appendLine("- 最近白名单通知：${formatFullTime(snapshot.lastTargetNotifAtMs)}")
            if (snapshot.recentUnlistedPackages.isNotEmpty()) {
                appendLine("- 最近非白名单包名：")
                snapshot.recentUnlistedPackages.take(10).forEach { stat ->
                    appendLine("  · ${stat.packageName} (${stat.count}次, ${formatShortTime(stat.lastSeenAtMs)})")
                }
            }
            appendLine()
            appendLine("[4] 当前通知栏快照")
            val active = snapshot.activeSnapshot
            if (!active.available) {
                appendLine("- 不可用：${active.errorMessage ?: "服务未连接"}")
            } else {
                appendLine("- 总通知数：${active.totalCount}，白名单相关：${active.targetCount}")
                active.items.forEachIndexed { idx, item ->
                    appendLine(
                        "  #${idx + 1} pkg=${item.packageName} summary=${item.isGroupSummary} flags=${item.flagsHex} " +
                            "title=\"${maskSensitive(item.titlePreview, 40)}\" body=\"${maskSensitive(item.bodyPreview, 60)}\""
                    )
                    appendLine("     extras=[${item.extrasKeys}] => ${maskSensitive(item.inspectionSummary, 100)}")
                }
            }
            val a11yLogs = snapshot.recentAccessibilityLogs.takeLast(SHARE_ACCESSIBILITY_LIMIT)
            val hb = snapshot.accessibilityHeartbeat
            appendLine()
            appendLine("[无障碍支付页辅助与近期捕获]")
            appendLine(
                "- 组件状态：${if (snapshot.accessibilityComponentEnabled) "已启用" else "未启用"} · 系统开关：${if (snapshot.accessibilityEnabled) "已开启" else "未开启"} · 真实连接：${if (hb.serviceConnected) "已连接" else "未连接"}"
            )
            appendLine(
                "- 事件心跳：累计 ${hb.totalEventCount} 次 · 微信 ${hb.wechatEventCount} 次 · 支付宝 ${hb.alipayEventCount} 次"
            )
            appendLine(
                "- 最近微信事件：${formatFullTime(hb.lastWechatEventAtMs)} · 类名：${hb.lastWechatActivityOrClass.ifBlank { "暂无" }} · 窗口数：${hb.lastWechatWindowCount} · 节点数：${hb.lastWechatNodeCount}"
            )
            appendLine(
                "- 采检执行：${hb.autoCheckRunCount} 次 · 微信峰值节点：${hb.peakWechatNodeCount} 个"
            )
            appendLine("- 最近窗口 Activity：${hb.lastWindowStateClass.ifBlank { "未知" }}")
            appendLine(
                "- 离线 OCR 穿透兜底：尝试 ${hb.ocrFallbackAttempts} 次 · 命中 ${hb.ocrFallbackSuccessCount} 次 · 最近状态：${hb.lastOcrFallbackStatus.ifBlank { "未触发" }}（${hb.lastOcrNodeCount} 节点）"
            )
            if (hb.lastOcrSamplePreview.isNotBlank()) {
                appendLine("- 最近 OCR 采样预览：${maskSensitive(hb.lastOcrSamplePreview, 100)}")
            }
            if (hb.lastNonZeroWechatAtMs > 0L) {
                appendLine(
                    "- 最近非零微信采样（${formatFullTime(hb.lastNonZeroWechatAtMs)}）：${maskSensitive(hb.lastNonZeroWechatPreview, 100)}"
                )
            }
            if (hb.lastWechatEventTextPreview.isNotBlank()) {
                appendLine(
                    "- 最近微信事件直出文本：${maskSensitive(hb.lastWechatEventTextPreview, 100)}"
                )
            }
            if (hb.lastConnectedAtMs > 0L) {
                appendLine("- 最近连接时间：${formatFullTime(hb.lastConnectedAtMs)}")
            }
            if (hb.lastWechatSamplePreview.isNotBlank()) {
                appendLine("- 最近微信节点预览：\"${maskSensitive(hb.lastWechatSamplePreview, 100)}\"")
            }
            if (a11yLogs.isEmpty()) {
                appendLine("- 近期捕获日志：暂无记录")
            } else {
                appendLine("- 近期捕获日志（最近 ${a11yLogs.size} 条）：")
                a11yLogs.forEach { rec ->
                    appendLine(
                        "  · ${timeFmt.format(Date(rec.timestampMs))} [${rec.pageType}/${rec.outcome}] ${rec.packageName} " +
                            "nodes=${rec.nodeCount} \"${maskSensitive(rec.summaryPreview, 80)}\""
                    )
                }
            }
            appendLine()
            appendLine("[5] 生命周期与开机自启动事件（最近 ${recentEvents.size} 条）")
            if (recentEvents.isEmpty()) {
                appendLine("- 暂无记录")
            } else {
                recentEvents.forEach { ev ->
                    appendLine("- ${timeFmt.format(Date(ev.timestampMs))} [${ev.level.name}] ${ev.tag}: ${maskSensitive(ev.message, 140)}")
                }
            }
            appendLine()
            appendLine("[6] 通知处理诊断（最近 ${recentDiagnostics.size} 条）")
            if (recentDiagnostics.isEmpty()) {
                appendLine("- 暂无记录")
            } else {
                recentDiagnostics.forEach { rec ->
                    appendLine(
                        "- ${timeFmt.format(Date(rec.timestampMs))} [${rec.reason.name}] ${rec.packageName} " +
                            "title=\"${maskSensitive(rec.titlePreview, 32)}\" body=\"${maskSensitive(rec.bodyPreview, 48)}\" | ${maskSensitive(rec.detail, 80)}"
                    )
                }
            }
            if (!snapshot.crashLogPreview.isNullOrBlank()) {
                appendLine()
                appendLine("[7] 崩溃/异常日志摘要")
                appendLine(maskSensitive(snapshot.crashLogPreview, CRASH_PREVIEW_MAX_LEN))
            }
            val metrics = stability ?: StabilityMetricsSnapshot()
            appendLine()
            appendLine("[稳定性与存储健康]")
            appendLine("- 数据库体积（含 WAL/SHM）：${formatBytes(metrics.dbSizeBytes)}（${metrics.dbSizeBytes} bytes）")
            appendLine("- raw_events 总数：${metrics.rawEventCount} 条（可清理超过 90 天未关联 IGNORE：${metrics.prunableIgnoreRawCount} 条）")
            appendLine("- 后台捕获异常计数：${metrics.bgExceptionCount} 次")
            appendLine("- 保活前台服务受限次数：${metrics.keepAliveBlockedCount} 次")
            if (metrics.lastPruneAtMs > 0L) {
                appendLine("- 最近自动清理：删除 ${metrics.lastPruneRemovedCount} 条（${formatFullTime(metrics.lastPruneAtMs)}）")
            }
        }.trimEnd()
    }

    private fun maskSensitive(text: String, maxLen: Int): String =
        ListenerHealthMonitor.maskPreview(text, maxLen)

    private fun formatShortTime(ts: Long): String {
        if (ts <= 0L) return "暂无"
        return SimpleDateFormat("HH:mm:ss", Locale.CHINA).format(Date(ts))
    }

    private fun formatFullTime(ts: Long): String {
        if (ts <= 0L) return "暂无"
        return SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.CHINA).format(Date(ts))
    }
}
