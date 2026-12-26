package com.mochi.ledger.ui.screens

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.provider.Settings
import android.widget.Toast
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.mochi.ledger.capture.ListenerStatus
import com.mochi.ledger.capture.TxNotificationListenerService
import com.mochi.ledger.ui.MainUiState
import com.mochi.ledger.ui.components.MochiCard
import com.mochi.ledger.ui.theme.InkPrimary

private fun listenerDisabled(context: Context): Boolean = runCatching {
    val component = ComponentName(context, TxNotificationListenerService::class.java)
    context.packageManager.getComponentEnabledSetting(component) in setOf(
        PackageManager.COMPONENT_ENABLED_STATE_DISABLED,
        PackageManager.COMPONENT_ENABLED_STATE_DISABLED_USER,
        PackageManager.COMPONENT_ENABLED_STATE_DISABLED_UNTIL_USED)
}.getOrDefault(false)

/** 厂商可能接受详情 Intent 却不显示页面，因此另有不依赖详情的列表按钮。 */
internal fun openNotificationAccess(context: Context, listOnly: Boolean = false) {
    if (listenerDisabled(context)) {
        Toast.makeText(context, "监听组件被停用，请在自动记账页点「恢复监听组件并打开授权页」", Toast.LENGTH_LONG).show()
        return
    }
    fun launch(intent: Intent) = runCatching { context.startActivity(intent) }.isSuccess
    if (!listOnly && Build.VERSION.SDK_INT >= 30) {
        val component = ComponentName(context, TxNotificationListenerService::class.java)
        if (launch(Intent(Settings.ACTION_NOTIFICATION_LISTENER_DETAIL_SETTINGS)
                .putExtra(Settings.EXTRA_NOTIFICATION_LISTENER_COMPONENT_NAME, component.flattenToString()))) return
    }
    if (launch(Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS))) return
    val opened = launch(Intent(Settings.ACTION_SETTINGS))
    Toast.makeText(context, if (opened) "请搜索「通知使用权」，选择 Mochi 记账" else "请手动打开系统设置，搜索「通知使用权」", Toast.LENGTH_LONG).show()
}

@Composable
internal fun ListenerPanel(state: MainUiState) {
    val context = LocalContext.current
    val service = TxNotificationListenerService
    val retry by service.retry.collectAsState()
    val scan by service.lastScan.collectAsState()
    val status = ListenerStatus.of(state.permissionGranted, state.listenerConnected, retry)
    val active = status == ListenerStatus.LIVE
    val granted = status != ListenerStatus.OFF
    var disabled by remember { mutableStateOf(listenerDisabled(context)) }
    val owner = androidx.lifecycle.compose.LocalLifecycleOwner.current
    DisposableEffect(owner) {
        val observer = androidx.lifecycle.LifecycleEventObserver { _, event ->
            if (event == androidx.lifecycle.Lifecycle.Event.ON_RESUME) disabled = listenerDisabled(context)
        }
        owner.lifecycle.addObserver(observer)
        onDispose { owner.lifecycle.removeObserver(observer) }
    }
    val green = Color(0xFF126D62)
    val amber = Color(0xFF89520A)
    val busy = status == ListenerStatus.FIRST || status == ListenerStatus.SECOND
    MochiCard(Modifier.fillMaxWidth(), bgColor = if (granted && !active) Color(0xFFFFF5E6) else Color(0xFFE6F6F0)) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(status.title, color = if (granted && !active) amber else green, fontSize = 17.sp, fontWeight = FontWeight.Bold)
            StatusLine("1  通知使用权", if (granted) "已开启" else "未开启", if (granted) green else amber)
            StatusLine("2  系统监听", status.binding, if (active) green else amber)
            Text(if (disabled) "监听组件已停用，无法接收通知。恢复后，已有的通知使用权可能立即生效。你可以在系统授权页查看或关闭它。" else status.hint, fontSize = 13.sp, lineHeight = 19.sp, color = InkPrimary)
            if (active && scan.isNotBlank()) Text(scan, color = InkPrimary, fontSize = 12.sp, lineHeight = 18.sp)
            Button(onClick = {
                if (disabled) {
                    // 仅由明确点击恢复自身组件的清单默认状态，绝不修改授权开关。
                    val restored = runCatching {
                        context.packageManager.setComponentEnabledSetting(
                            ComponentName(context, TxNotificationListenerService::class.java),
                            PackageManager.COMPONENT_ENABLED_STATE_DEFAULT, PackageManager.DONT_KILL_APP)
                        !listenerDisabled(context)
                    }.getOrDefault(false)
                    if (restored) {
                        disabled = false
                        service.recover(context, manual = true)
                        openNotificationAccess(context)
                    } else Toast.makeText(context, "未能恢复监听组件，请检查系统应用限制", Toast.LENGTH_LONG).show()
                } else if (!active) openNotificationAccess(context)
                else service.recover(context, scanIfLive = true)
            }, modifier = Modifier.fillMaxWidth(), colors = ButtonDefaults.buttonColors(containerColor = green, contentColor = Color.White)) {
                Text(if (disabled) "恢复监听组件并打开授权页" else if (active) "检查通知栏漏记" else "打开通知使用权授权页", color = Color.White)
            }
            if (granted && !active) {
                OutlinedButton(onClick = { service.recover(context, scanIfLive = true, manual = true) },
                    enabled = !busy, modifier = Modifier.fillMaxWidth()) {
                    Text(if (busy) "连接中…" else "立即重连", color = if (busy) InkPrimary else green)
                }
            }
            if (disabled) {
                Text("只有恢复组件后，系统授权列表里才可能显示 Mochi 记账。", color = InkPrimary, fontSize = 12.sp, lineHeight = 18.sp)
            } else if (active) {
                TextButton(onClick = { openNotificationAccess(context) }) { Text("管理通知使用权", color = green) }
            } else {
                TextButton(onClick = { openNotificationAccess(context, listOnly = true) }, modifier = Modifier.fillMaxWidth()) {
                    Text("没跳转？打开系统授权列表", color = green)
                }
                Text("也可在系统设置搜索「通知使用权」或「通知读取权限」，找到 Mochi 记账。不是「允许发送通知」。", color = InkPrimary, fontSize = 12.sp, lineHeight = 18.sp)
            }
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
