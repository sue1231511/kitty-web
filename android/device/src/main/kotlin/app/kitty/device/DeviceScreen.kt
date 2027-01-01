package app.kitty.device

import android.Manifest.permission
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsFocusedAsState
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.selection.toggleable
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.scale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextOverflow
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.findViewTreeLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import app.kitty.ui.*

private fun Context.openSettings(intent: Intent) {
    try {
        startActivity(intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
    } catch (_: RuntimeException) {
        runCatching {
            startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:$packageName"))
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        }
    }
}

@Composable
fun DeviceScreen(onBack: () -> Unit) {
    val app = LocalContext.current.applicationContext
    val view = LocalView.current
    val scan = remember(app) { BleScan(app) }
    val notifications = remember(app) { DeviceNotification(app) }
    var canNotify by remember { mutableStateOf(false) }
    var issue by remember { mutableStateOf<String?>(null) }
    val session = DeviceSession.state

    fun refresh() {
        issue = app.bleIssue()
        canNotify = notifications.visible()
    }

    DisposableEffect(view, app) {
        DeviceSession.restore(app)
        notifications.createChannel()
        refresh()
        val owner = view.findViewTreeLifecycleOwner()
        val observer = LifecycleEventObserver { _, event ->
            when (event) {
                Lifecycle.Event.ON_RESUME -> refresh()
                Lifecycle.Event.ON_STOP -> scan.stop()
                else -> Unit
            }
        }
        owner?.lifecycle?.addObserver(observer)
        onDispose {
            owner?.lifecycle?.removeObserver(observer)
            scan.stop()
        }
    }

    // 不依赖授权回调的 Map：旧 target 的拆分权限在部分系统上不随 Map 返回。
    val nearbyRequest = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
        refresh()
        if (app.missingBlePermissions().isEmpty()) scan.start()
        else scan.message = "请在应用权限中允许附近设备"
    }
    val locationRequest = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
        refresh()
        val missing = app.missingBlePermissions()
        when {
            permission.ACCESS_COARSE_LOCATION in missing -> scan.message = "请在应用权限中允许使用期间访问位置"
            missing.isNotEmpty() -> nearbyRequest.launch(missing.toTypedArray())
            else -> scan.start()
        }
    }
    fun requestScan() {
        refresh()
        val missing = app.missingBlePermissions()
        when {
            permission.ACCESS_COARSE_LOCATION in missing -> locationRequest.launch(missing.toTypedArray())
            missing.isNotEmpty() -> nearbyRequest.launch(missing.toTypedArray())
            else -> scan.start()
        }
    }

    LaunchedEffect(view) {
        view.findViewTreeLifecycleOwner()?.lifecycle?.repeatOnLifecycle(Lifecycle.State.STARTED) {
            while (true) {
                Intiface.refresh()
                kotlinx.coroutines.delay(2000)
            }
        }
    }
    DeviceContent(
        session = session,
        intiface = Intiface.state,
        onService = Intiface::toggle,
        onAutomatic = { Intiface.automatic(app, it) },
        canNotify = canNotify,
        issue = issue,
        scanning = scan.scanning,
        scanMessage = scan.message.ifBlank {
            if (Build.VERSION.SDK_INT >= 31) "扫描需要位置和附近设备权限，仅显示广播匹配的候选设备。"
            else "扫描需要位置权限，仅显示广播匹配的候选设备。"
        },
        devices = scan.results.values.toList(),
        onBack = onBack,
        onStop = { DeviceSession.command(app, DeviceService.STOP) },
        onDisconnect = { DeviceSession.command(app, DeviceService.DISCONNECT) },
        onNotificationSettings = {
            val settings = if (notifications.appAllowed()) {
                Intent(Settings.ACTION_CHANNEL_NOTIFICATION_SETTINGS)
                    .putExtra(Settings.EXTRA_CHANNEL_ID, DeviceNotification.CHANNEL)
            } else Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS)
            app.openSettings(settings.putExtra(Settings.EXTRA_APP_PACKAGE, app.packageName))
        },
        onSystemSettings = {
            val intent = when {
                app.missingBlePermissions().isNotEmpty() -> Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:${app.packageName}"))
                issue?.contains("定位") == true -> Intent(Settings.ACTION_LOCATION_SOURCE_SETTINGS)
                else -> Intent(Settings.ACTION_BLUETOOTH_SETTINGS)
            }
            app.openSettings(intent)
        },
        onScan = { if (scan.scanning) scan.stop() else requestScan() },
        onConnect = { device ->
            refresh()
            if (canNotify && issue == null && scan.stop()) {
                scan.results.clear()
                scan.message = ""
                DeviceSession.connect(app, device)
            }
        },
    )
}

@Composable
internal fun DeviceContent(
    session: DeviceState,
    canNotify: Boolean,
    issue: String?,
    scanning: Boolean,
    scanMessage: String,
    devices: List<Nearby>,
    onBack: () -> Unit,
    onStop: () -> Unit,
    onDisconnect: () -> Unit,
    onNotificationSettings: () -> Unit,
    onSystemSettings: () -> Unit,
    onScan: () -> Unit,
    onConnect: (Nearby) -> Unit,
    intiface: IntifaceState = IntifaceState(),
    onService: () -> Unit = {},
    onAutomatic: (Boolean) -> Unit = {},
) {
    val c = Kitty.colors
    val s = DeviceStyle
    Column(
        Modifier.fillMaxSize().background(c.paper)
            .windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Bottom)),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        KittyHeader(
            title = "设备", status = session.title, onMenu = onBack, onBack = onBack,
            dot = when {
                session.warning -> c.bad
                session.stopping || session.disconnecting -> c.riverText
                session.title == "已连接" -> c.ok
                session.active -> c.riverText
                else -> c.ink3
            },
        )
        Column(Modifier.padding(horizontal = s.horizontal).widthIn(max = s.maxWidth).fillMaxSize()) {
            // 不放进滚动列表，长说明和大字体时也能直接停止。
            if (session.active) StopAll(session.stopping || session.disconnecting, onStop)
            LazyColumn(
                modifier = Modifier.weight(1f).fillMaxWidth(),
                contentPadding = PaddingValues(vertical = s.sectionGap),
            ) {
                item {
                    Column(verticalArrangement = Arrangement.spacedBy(s.smallGap)) {
                        if (session.name.isNotBlank() || session.address.isNotBlank()) {
                            DeviceIdentity(session.name, session.address)
                        }
                        val note = session.note.ifBlank { "打开设备电源，扫描后选择要连接的设备。" }
                        if (session.warning) DeviceError(note) else Text(note, color = c.ink2, style = s.hint)
                        if (session.active) {
                            KittyButton(
                                text = if (session.disconnecting) "正在断开" else "停止并断开",
                                onClick = onDisconnect, enabled = !session.disconnecting,
                            )
                        }
                    }
                }
                item {
                    Column(Modifier.padding(top = s.sectionGap), verticalArrangement = Arrangement.spacedBy(s.smallGap)) {
                        HorizontalDivider(thickness = s.line, color = c.line)
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Text("Intiface 本机服务", Modifier.weight(1f), color = c.ink, style = s.heading)
                            KittyButton(when {
                                intiface.busy -> if (intiface.running) "正在停止" else "正在启动"
                                intiface.running -> "停止服务"
                                else -> "启动服务"
                            }, onService, enabled = !intiface.busy, primary = !intiface.running)
                        }
                        val label = if (intiface.running) "已监听" else "未监听"
                        Text("$label · ${Intiface.URL}", color = if (intiface.running) c.ok else c.ink2, style = s.hint)
                        Text("启动后，本机应用无需密码即可控制已连接的设备。", color = c.ink2, style = s.hint)
                        intiface.error?.let { DeviceError(it) }
                        Row(Modifier.fillMaxWidth().toggleable(intiface.automatic, role = Role.Switch, onValueChange = onAutomatic),
                            verticalAlignment = Alignment.CenterVertically) {
                            Text("打开时自动启动服务", Modifier.weight(1f), color = c.ink, style = s.name)
                            Switch(checked = intiface.automatic, onCheckedChange = null,
                                colors = SwitchDefaults.colors(checkedTrackColor = c.river, checkedThumbColor = c.riverInk))
                        }
                        HorizontalDivider(thickness = s.line, color = c.line)
                    }
                }
                if (!canNotify) {
                    item {
                        Spacer(Modifier.height(s.sectionGap))
                        val reason = if (session.active) "通知栏停止入口不可用，请在本页操作。"
                            else "连接前需要开启通知，离开页面后才可从通知栏全部停止。"
                        DeviceError("请开启蓝牙设备控制通知\n$reason", "打开通知设置", onNotificationSettings)
                    }
                }
                if (session.active) {
                    if (canNotify) item {
                        Text("离开本页不会断开连接。可在通知栏选择“全部停止”。",
                            Modifier.padding(top = s.sectionGap), color = c.ink2, style = s.hint)
                    }
                } else {
                    item {
                        Column(
                            Modifier.padding(top = s.sectionGap, bottom = s.gap),
                            verticalArrangement = Arrangement.spacedBy(s.smallGap),
                        ) {
                            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                                Text("附近设备", Modifier.weight(1f), color = c.ink, style = s.heading)
                                KittyButton(if (scanning) "结束扫描" else "扫描设备", onScan, primary = true)
                            }
                            if (scanning) {
                                LinearProgressIndicator(
                                    modifier = Modifier.fillMaxWidth().height(s.scanProgress),
                                    color = c.riverText, trackColor = c.line, strokeCap = StrokeCap.Butt,
                                )
                            }
                            if (issue != null) DeviceError(issue, "打开系统设置", onSystemSettings)
                            if (scanMessage != issue) {
                                if (scanMessage.isScanError()) DeviceError(scanMessage)
                                else Text(scanMessage, color = c.ink2, style = s.hint)
                            }
                        }
                    }
                    items(devices, key = { it.address }) { device ->
                        HorizontalDivider(thickness = s.line, color = c.line)
                        Row(
                            Modifier.fillMaxWidth().heightIn(min = s.rowMinHeight).padding(vertical = s.rowVertical),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(s.rowGap),
                        ) {
                            DeviceGlyph(s.bluetooth, c.ink2)
                            DeviceIdentity(device.name, device.address, device.rssi, Modifier.weight(1f))
                            KittyButton("连接", { onConnect(device) }, enabled = canNotify)
                        }
                    }
                }
            }
        }
    }
}

// BleScan 只提供显示文本；此分类仅决定提示样式，不参与扫描和权限判断。
private fun String.isScanError() = startsWith("扫描失败") || startsWith("无法") || startsWith("未能") ||
    startsWith("蓝牙扫描不可用") || startsWith("蓝牙授权") || startsWith("请在应用权限")

@Composable
private fun DeviceIdentity(name: String, address: String, rssi: Int? = null, modifier: Modifier = Modifier) {
    val c = Kitty.colors
    val s = DeviceStyle
    Column(modifier) {
        if (name.isNotBlank()) {
            Text(name, color = c.ink, style = s.name, maxLines = s.nameLines, overflow = TextOverflow.Ellipsis)
        }
        FlowRow(horizontalArrangement = Arrangement.spacedBy(s.gap)) {
            if (address.isNotBlank()) Text(address, color = c.ink2, style = s.detail)
            if (rssi != null) Text("信号 $rssi dBm", color = c.ink2, style = s.detail)
        }
    }
}

@Composable
private fun DeviceError(message: String, action: String? = null, onClick: () -> Unit = {}) {
    val c = Kitty.colors
    val s = DeviceStyle
    Column(
        Modifier.fillMaxWidth().background(c.bad.copy(alpha = s.errorFillAlpha), s.errorShape)
            .border(s.line, c.bad.copy(alpha = s.errorLineAlpha), s.errorShape)
            .padding(horizontal = s.errorHorizontal, vertical = s.errorVertical),
        verticalArrangement = Arrangement.spacedBy(s.smallGap),
    ) {
        Text(message, color = c.bad, style = s.hint)
        if (action != null) KittyButton(action, onClick)
    }
}

@Composable
private fun StopAll(busy: Boolean, onClick: () -> Unit) {
    val s = DeviceStyle
    val c = Kitty.colors
    val interactions = remember { MutableInteractionSource() }
    val pressed by interactions.collectIsPressedAsState()
    val focused by interactions.collectIsFocusedAsState()
    Row(
        Modifier.fillMaxWidth().padding(top = s.sectionGap).heightIn(min = s.stopMinHeight)
            .drawBehind {
                if (focused) {
                    val stroke = s.focusWidth.toPx()
                    val outset = s.focusOffset.toPx() + stroke / 2
                    drawRoundRect(
                        c.sun, Offset(-outset, -outset), Size(size.width + outset * 2, size.height + outset * 2),
                        CornerRadius(s.stopRadius.toPx() + outset), style = Stroke(stroke),
                    )
                }
            }
            .background(c.bad.copy(alpha = s.errorFillAlpha), s.stopShape)
            .then(if (pressed) Modifier.background(c.ink.copy(alpha = s.pressedAlpha), s.stopShape) else Modifier)
            .border(s.line, c.bad, s.stopShape)
            .clickable(interactionSource = interactions, indication = null, enabled = !busy, role = Role.Button, onClick = onClick),
        horizontalArrangement = Arrangement.spacedBy(s.gap, Alignment.CenterHorizontally),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        DeviceGlyph(s.stop, c.bad)
        Text(if (busy) "正在停止" else "全部停止", color = c.bad, style = s.heading)
    }
}

@Composable
private fun DeviceGlyph(path: Path, color: Color) {
    val s = DeviceStyle
    Canvas(Modifier.size(s.iconSize)) {
        scale(size.width / s.iconViewport, pivot = Offset.Zero) {
            drawPath(path, color, style = Stroke(s.iconStroke, cap = StrokeCap.Round, join = StrokeJoin.Round))
        }
    }
}
