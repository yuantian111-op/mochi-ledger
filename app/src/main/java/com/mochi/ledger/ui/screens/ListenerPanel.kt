package com.mochi.ledger.ui.screens

import android.app.Activity
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.provider.Settings
import android.widget.Toast
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.mochi.ledger.capture.ListenerHealthMonitor
import com.mochi.ledger.capture.ListenerKeepAliveService
import com.mochi.ledger.capture.ListenerStatus
import com.mochi.ledger.capture.ListenerWatchdog
import com.mochi.ledger.capture.RecoveryTrigger
import com.mochi.ledger.capture.TxNotificationListenerService
import com.mochi.ledger.ui.MainUiState
import com.mochi.ledger.ui.components.MochiCard
import com.mochi.ledger.ui.theme.AmberSoft
import com.mochi.ledger.ui.theme.DangerOver
import com.mochi.ledger.ui.theme.InkPrimary
import com.mochi.ledger.ui.theme.InkSecondary
import com.mochi.ledger.ui.theme.MintDeep
import com.mochi.ledger.ui.theme.MintPrimary
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

internal data class RomAutoStartTarget(
    val vendor: String,
    val packageName: String,
    val className: String
)

internal data class KeepAliveStatusDisplay(
    val label: String,
    val isHealthy: Boolean
)

internal object KeepAlivePanelLogic {
    fun romAutoStartTargets(): List<RomAutoStartTarget> = listOf(
        // 小米 / 红米 (MIUI / HyperOS)
        RomAutoStartTarget(
            vendor = "MIUI",
            packageName = "com.miui.securitycenter",
            className = "com.miui.permcenter.autostart.AutoStartManagementActivity"
        ),
        // 华为 / 荣耀 (HarmonyOS / EMUI / MagicOS)
        RomAutoStartTarget(
            vendor = "HarmonyOS",
            packageName = "com.huawei.systemmanager",
            className = "com.huawei.systemmanager.startupmgr.ui.StartupNormalAppListActivity"
        ),
        RomAutoStartTarget(
            vendor = "HarmonyOS",
            packageName = "com.huawei.systemmanager",
            className = "com.huawei.systemmanager.appcontrol.activity.StartupAppControlActivity"
        ),
        RomAutoStartTarget(
            vendor = "HarmonyOS",
            packageName = "com.huawei.systemmanager",
            className = "com.huawei.systemmanager.optimize.process.ProtectActivity"
        ),
        // OPPO / 一加 / 真我 (ColorOS / RealmeUI / OxygenOS)
        RomAutoStartTarget(
            vendor = "ColorOS",
            packageName = "com.coloros.safecenter",
            className = "com.coloros.safecenter.permission.startup.StartupAppListActivity"
        ),
        RomAutoStartTarget(
            vendor = "ColorOS",
            packageName = "com.coloros.safecenter",
            className = "com.coloros.safecenter.startupapp.StartupAppListActivity"
        ),
        RomAutoStartTarget(
            vendor = "ColorOS",
            packageName = "com.oplus.safecenter",
            className = "com.oplus.safecenter.permission.startup.StartupAppListActivity"
        ),
        RomAutoStartTarget(
            vendor = "ColorOS",
            packageName = "com.oppo.safe",
            className = "com.oppo.safe.permission.startup.StartupAppListActivity"
        ),
        // vivo / iQOO (OriginOS / FuntouchOS)
        RomAutoStartTarget(
            vendor = "OriginOS",
            packageName = "com.iqoo.secure",
            className = "com.iqoo.secure.ui.phoneoptimize.BgStartUpManagerActivity"
        ),
        RomAutoStartTarget(
            vendor = "OriginOS",
            packageName = "com.iqoo.secure",
            className = "com.iqoo.secure.ui.phoneoptimize.AddWhiteListActivity"
        ),
        RomAutoStartTarget(
            vendor = "OriginOS",
            packageName = "com.vivo.permissionmanager",
            className = "com.vivo.permissionmanager.activity.BgStartUpManagerActivity"
        )
    )

    fun resolveKeepAliveStatus(
        permissionGranted: Boolean,
        componentEnabled: Boolean,
        serviceRunning: Boolean,
        keepAlivePrefEnabled: Boolean,
        ignoringBatteryOptimizations: Boolean
    ): KeepAliveStatusDisplay = when {
        !permissionGranted || !componentEnabled -> KeepAliveStatusDisplay(
            label = "未就绪（需先开启权限）",
            isHealthy = false
        )
        serviceRunning && ignoringBatteryOptimizations -> KeepAliveStatusDisplay(
            label = "守护运行中",
            isHealthy = true
        )
        serviceRunning && !ignoringBatteryOptimizations -> KeepAliveStatusDisplay(
            label = "守护运行中 · 受省电限制",
            isHealthy = false
        )
        !keepAlivePrefEnabled && ignoringBatteryOptimizations -> KeepAliveStatusDisplay(
            label = "已开启周期看门狗",
            isHealthy = true
        )
        !ignoringBatteryOptimizations -> KeepAliveStatusDisplay(
            label = "受省电限制 · 仅周期看门狗",
            isHealthy = false
        )
        else -> KeepAliveStatusDisplay(
            label = "已开启周期看门狗（待唤醒）",
            isHealthy = false
        )
    }

    fun isCriticalListenerError(status: ListenerStatus, message: String?): Boolean {
        val text = message?.trim().orEmpty()
        if (text.isEmpty()) return false
        if (status == ListenerStatus.TIMEOUT || status == ListenerStatus.REJECTED) return true
        val hasErrorKeyword = listOf("失败", "拒绝", "超时", "受限", "异常", "错误").any { text.contains(it) }
        if (hasErrorKeyword) return true
        if (status == ListenerStatus.FIRST || status == ListenerStatus.SECOND) {
            val isProgressHint = listOf("等待回调", "已向系统重新请求绑定", "已自动刷新").any { text.contains(it) }
            return !isProgressHint
        }
        return true
    }
}

internal fun romAutoStartIntents(): List<Intent> =
    KeepAlivePanelLogic.romAutoStartTargets().map { target ->
        Intent().setComponent(ComponentName(target.packageName, target.className))
    }

private fun launchSettingsIntent(context: Context, intent: Intent): Boolean {
    if (context !is Activity) intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
    return runCatching { context.startActivity(intent) }.isSuccess
}

internal fun openAppDetailsSettings(context: Context) {
    val intent = Intent(
        Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
        Uri.fromParts("package", context.packageName, null)
    )
    if (!launchSettingsIntent(context, intent)) {
        launchSettingsIntent(context, Intent(Settings.ACTION_SETTINGS))
    }
}

internal fun openBatteryOptimizationSettings(context: Context) {
    if (!ListenerHealthMonitor.isIgnoringBatteryOptimizations(context)) {
        val requestIntent = Intent(
            Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
            Uri.parse("package:${context.packageName}")
        )
        if (launchSettingsIntent(context, requestIntent)) return
    }
    if (launchSettingsIntent(context, Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS))) return
    openAppDetailsSettings(context)
}

internal fun openAutoStartSettings(context: Context) {
    val pm = context.packageManager
    for (intent in romAutoStartIntents()) {
        val resolved = runCatching {
            if (Build.VERSION.SDK_INT >= 33) {
                pm.resolveActivity(intent, PackageManager.ResolveInfoFlags.of(PackageManager.MATCH_DEFAULT_ONLY.toLong()))
            } else {
                @Suppress("DEPRECATION")
                pm.resolveActivity(intent, PackageManager.MATCH_DEFAULT_ONLY)
            }
        }.getOrNull()
        if (resolved != null && launchSettingsIntent(context, intent)) {
            return
        }
    }
    openAppDetailsSettings(context)
    Toast.makeText(context, "请在应用信息中开启「允许自启动 / 允许后台运行」", Toast.LENGTH_LONG).show()
}

/**
 * 默认优先打开通用「通知使用权列表」(`ACTION_NOTIFICATION_LISTENER_SETTINGS`)，
 * 避免 API 30+ 国产 ROM（OriginOS / MIUI / ColorOS / HarmonyOS）接收详情 Intent 却弹出白屏或无开关页。
 */
internal fun openNotificationAccess(context: Context, listOnly: Boolean = true) {
    val health = TxNotificationListenerService.refreshHealth(context)
    if (!health.componentEnabled) {
        Toast.makeText(context, "监听组件被停用，请先点击「恢复监听组件并打开授权页」", Toast.LENGTH_LONG).show()
        return
    }
    if (!listOnly && Build.VERSION.SDK_INT >= 30) {
        val component = ComponentName(context, TxNotificationListenerService::class.java)
        val detailIntent = Intent(Settings.ACTION_NOTIFICATION_LISTENER_DETAIL_SETTINGS)
            .putExtra(Settings.EXTRA_NOTIFICATION_LISTENER_COMPONENT_NAME, component.flattenToString())
        if (launchSettingsIntent(context, detailIntent)) return
    }
    if (launchSettingsIntent(context, Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS))) return
    val opened = launchSettingsIntent(context, Intent(Settings.ACTION_SETTINGS))
    Toast.makeText(
        context,
        if (opened) "请搜索「通知使用权」，选择 Mochi 记账" else "请手动打开系统设置，搜索「通知使用权」",
        Toast.LENGTH_LONG
    ).show()
}

@Composable
internal fun ListenerPanel(
    state: MainUiState,
    onToggleKeepAlive: ((Boolean) -> Unit)? = null
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val service = TxNotificationListenerService
    val health by service.health.collectAsStateWithLifecycle()
    val keepAliveRunning by ListenerKeepAliveService.isRunning.collectAsStateWithLifecycle()
    val keepAlivePrefEnabled = state.settings.keepAliveForegroundEnabled
    var probing by remember { mutableStateOf(false) }

    val status = health.status
    val active = health.isLive
    val granted = health.permissionGranted
    val componentEnabled = health.componentEnabled
    val busy = status == ListenerStatus.FIRST || status == ListenerStatus.SECOND

    val keepAliveDisplay = KeepAlivePanelLogic.resolveKeepAliveStatus(
        permissionGranted = granted,
        componentEnabled = componentEnabled,
        serviceRunning = keepAliveRunning,
        keepAlivePrefEnabled = keepAlivePrefEnabled,
        ignoringBatteryOptimizations = health.ignoringBatteryOptimizations
    )
    val shouldAutoExpandGuide = !health.ignoringBatteryOptimizations ||
        status == ListenerStatus.TIMEOUT ||
        status == ListenerStatus.REJECTED
    var showKeepAliveGuide by remember(shouldAutoExpandGuide) {
        mutableStateOf(shouldAutoExpandGuide)
    }

    val green = Color(0xFF126D62)
    val amber = Color(0xFF89520A)
    val bgTint = if (!componentEnabled || (granted && !active)) Color(0xFFFFF5E6) else Color(0xFFE6F6F0)
    val titleColor = if (!componentEnabled || (granted && !active)) amber else green

    MochiCard(Modifier.fillMaxWidth(), bgColor = bgTint) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(
                if (!componentEnabled) "监听组件已停用" else status.title,
                color = titleColor,
                fontSize = 17.sp,
                fontWeight = FontWeight.Bold
            )
            StatusLine("1  通知使用权", if (granted) "已开启" else "未开启", if (granted) green else amber)
            StatusLine("2  监听组件", if (componentEnabled) "已启用" else "已停用", if (componentEnabled) green else amber)
            StatusLine("3  系统监听", status.binding, if (active) green else amber)
            StatusLine(
                "4  后台守护",
                keepAliveDisplay.label,
                if (keepAliveDisplay.isHealthy) green else amber
            )

            Text(
                if (!componentEnabled) {
                    "监听组件已停用，无法接收通知。恢复后，已有的通知使用权可能立即生效。你可以在系统授权页查看或管理它。"
                } else {
                    status.hint
                },
                fontSize = 13.sp,
                lineHeight = 19.sp,
                color = InkPrimary
            )

            if (health.lastScanStatus.isNotBlank()) {
                Text(health.lastScanStatus, color = InkPrimary, fontSize = 12.sp, lineHeight = 18.sp)
            }
            val errorMsg = health.lastError
            if (!errorMsg.isNullOrBlank()) {
                val isCritical = KeepAlivePanelLogic.isCriticalListenerError(status, errorMsg)
                Text(
                    if (isCritical) "异常信息：$errorMsg" else "当前状态：$errorMsg",
                    color = if (isCritical) DangerOver else InkSecondary,
                    fontSize = 12.sp,
                    lineHeight = 18.sp,
                    fontWeight = FontWeight.Medium
                )
            }

            Button(
                onClick = {
                    if (!componentEnabled) {
                        val restored = service.restoreAndRefreshComponent(context)
                        if (restored) {
                            service.recover(context, RecoveryTrigger.USER_MANUAL, scanIfLive = true)
                            openNotificationAccess(context, listOnly = true)
                        } else {
                            Toast.makeText(context, "未能恢复监听组件，请检查系统应用限制", Toast.LENGTH_LONG).show()
                        }
                    } else if (!active) {
                        openNotificationAccess(context, listOnly = true)
                    } else {
                        if (probing) return@Button
                        probing = true
                        scope.launch {
                            try {
                                val alive = withContext(Dispatchers.IO) {
                                    service.checkLivenessAndRecover(context, "manual_panel_check")
                                }
                                if (alive) {
                                    service.recover(context, RecoveryTrigger.USER_MANUAL, scanIfLive = true)
                                    Toast.makeText(context, "记录采样连接正常，正在检查通知栏", Toast.LENGTH_SHORT).show()
                                } else {
                                    service.refreshHealth(context)
                                    Toast.makeText(context, "检测到连接已失效，正在自动重新连接…", Toast.LENGTH_LONG).show()
                                }
                            } finally {
                                probing = false
                            }
                        }
                    }
                },
                enabled = !active || !probing,
                modifier = Modifier.fillMaxWidth(),
                colors = ButtonDefaults.buttonColors(containerColor = green, contentColor = Color.White)
            ) {
                Text(
                    when {
                        !componentEnabled -> "恢复监听组件并打开授权页"
                        active && probing -> "正在探活检测…"
                        active -> "探活并检查通知栏漏记"
                        else -> "打开通知使用权列表"
                    },
                    color = Color.White
                )
            }

            if (granted && componentEnabled && !active) {
                OutlinedButton(
                    onClick = { service.recover(context, RecoveryTrigger.USER_MANUAL, scanIfLive = true) },
                    enabled = !busy,
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Text(if (busy) "连接中…" else "立即重连", color = if (busy) InkPrimary else green)
                }

                if (status in setOf(ListenerStatus.IDLE, ListenerStatus.TIMEOUT, ListenerStatus.REJECTED)) {
                    OutlinedButton(
                        onClick = { service.recover(context, RecoveryTrigger.USER_FORCE_RESET, scanIfLive = true) },
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Text("深度刷新记录采样组件", color = amber)
                    }
                }
            }

            if (health.restrictedSettingsSuspected || !granted) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .background(AmberSoft, RoundedCornerShape(12.dp))
                        .padding(10.dp),
                    verticalArrangement = Arrangement.spacedBy(4.dp)
                ) {
                    Text(
                        "Android 13+ 侧载受限提示",
                        fontSize = 12.sp,
                        fontWeight = FontWeight.Bold,
                        color = amber
                    )
                    Text(
                        "若通知使用权开关为灰色无法点击：请先打开「应用详情 → 右上角更多菜单(⋮) → 允许受限设置」，再返回授权。",
                        fontSize = 11.5.sp,
                        lineHeight = 17.sp,
                        color = InkPrimary
                    )
                    OutlinedButton(
                        onClick = { openAppDetailsSettings(context) },
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Text("开关是灰色的？去应用详情允许受限设置", color = amber, fontSize = 12.sp)
                    }
                }
            }

            // 后台防清理守护区块
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(12.dp))
                    .background(Color.White.copy(alpha = 0.72f))
                    .padding(12.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column(modifier = Modifier.weight(1f).padding(end = 8.dp)) {
                        Text(
                            "常驻保活守护通知",
                            fontSize = 13.5.sp,
                            fontWeight = FontWeight.Bold,
                            color = InkPrimary
                        )
                        Spacer(Modifier.height(2.dp))
                        Text(
                            "开启后在通知栏显示低优先级静默常驻通知，大幅减少清理后台后断连，划卡清理后也会自动尝试后台重连。",
                            fontSize = 11.sp,
                            lineHeight = 16.sp,
                            color = InkSecondary
                        )
                    }
                    Switch(
                        checked = keepAlivePrefEnabled,
                        onCheckedChange = { enabled ->
                            if (onToggleKeepAlive != null) {
                                onToggleKeepAlive(enabled)
                            } else {
                                val appCtx = context.applicationContext
                                ListenerKeepAliveService.setEnabledPref(appCtx, enabled)
                                ListenerKeepAliveService.sync(appCtx, enabled, fromForeground = true)
                                ListenerWatchdog.syncSchedule(appCtx)
                            }
                        },
                        colors = SwitchDefaults.colors(
                            checkedThumbColor = Color.White,
                            checkedTrackColor = MintPrimary
                        )
                    )
                }

                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(10.dp))
                        .background(if (shouldAutoExpandGuide) Color(0xFFFDF7EC) else Color(0xFFF5FAF8))
                        .padding(10.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable { showKeepAliveGuide = !showKeepAliveGuide },
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            "防清理必做 2 步（国产手机）",
                            fontSize = 12.sp,
                            fontWeight = FontWeight.Bold,
                            color = if (shouldAutoExpandGuide) amber else MintDeep
                        )
                        Text(
                            if (showKeepAliveGuide) "收起 −" else "展开 ＋",
                            fontSize = 11.sp,
                            fontWeight = FontWeight.SemiBold,
                            color = if (shouldAutoExpandGuide) amber else green
                        )
                    }

                    if (showKeepAliveGuide) {
                        Text(
                            "1. 多任务界面下拉锁定 Mochi 记账，避免被「一键清理」强杀；\n2. 开启「允许自启动 / 后台运行」与「电池不受限制」；\n3. 小米/澎湃 OS 建议同时在多任务界面下拉/长按锁定 Mochi 卡片，并将省电策略设为“无限制”。",
                            fontSize = 11.5.sp,
                            lineHeight = 17.sp,
                            color = InkPrimary
                        )
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            OutlinedButton(
                                onClick = { openAutoStartSettings(context) },
                                modifier = Modifier.weight(1f),
                                contentPadding = PaddingValues(horizontal = 8.dp, vertical = 6.dp)
                            ) {
                                Text("开启自启动/后台权限", color = green, fontSize = 11.5.sp, maxLines = 1)
                            }
                            OutlinedButton(
                                onClick = { openBatteryOptimizationSettings(context) },
                                modifier = Modifier.weight(1f),
                                contentPadding = PaddingValues(horizontal = 8.dp, vertical = 6.dp)
                            ) {
                                Text(
                                    if (health.ignoringBatteryOptimizations) "电池已无限制" else "忽略电池优化",
                                    color = if (health.ignoringBatteryOptimizations) green else amber,
                                    fontSize = 11.5.sp,
                                    maxLines = 1
                                )
                            }
                        }
                    }
                }
            }

            if (!componentEnabled) {
                Text(
                    "只有恢复组件后，系统授权列表里才可能显示 Mochi 记账。",
                    color = InkPrimary,
                    fontSize = 12.sp,
                    lineHeight = 18.sp
                )
            } else if (active) {
                TextButton(onClick = { openNotificationAccess(context, listOnly = true) }) {
                    Text("管理通知使用权", color = green)
                }
            } else {
                TextButton(
                    onClick = { openNotificationAccess(context, listOnly = false) },
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Text("尝试直达 Mochi 详情页", color = green)
                }
                Text(
                    "部分国产系统直达详情页可能显示空白，建议优先使用上方「打开通知使用权列表」，并在系统设置中查找「通知使用权」或「通知读取权限」（不是「允许发送通知」）。",
                    color = InkPrimary,
                    fontSize = 12.sp,
                    lineHeight = 18.sp
                )
            }

            Text(
                "若微信/支付宝消费未计入，请确认两者均已开启『通知显示消息详情』，或在自动记账页开启『支付页辅助』兜底。",
                color = InkSecondary,
                fontSize = 11.5.sp,
                lineHeight = 17.sp
            )
        }
    }
}

@Composable
private fun StatusLine(label: String, value: String, color: Color) {
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(label, fontSize = 13.sp, color = InkPrimary, modifier = Modifier.weight(1f))
        Text(value, color = color, fontSize = 13.sp, fontWeight = FontWeight.SemiBold)
    }
}
