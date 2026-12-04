package com.jiucai.provision

import android.Manifest
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver

class MainActivity : ComponentActivity() {
    private var permissionResult: (() -> Unit)? = null
    private val permissions = registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
        permissionResult?.invoke()
        permissionResult = null
    }
    private fun neededPermissions(ble: Boolean) = buildList {
        add(Manifest.permission.ACCESS_COARSE_LOCATION)
        add(Manifest.permission.ACCESS_FINE_LOCATION)
        if (Build.VERSION.SDK_INT >= 33) add(Manifest.permission.NEARBY_WIFI_DEVICES)
        if (ble && Build.VERSION.SDK_INT >= 31) {
            add(Manifest.permission.BLUETOOTH_SCAN)
            add(Manifest.permission.BLUETOOTH_CONNECT)
        }
    }
    private fun granted(ble: Boolean) = neededPermissions(ble).all {
        checkSelfPermission(it) == PackageManager.PERMISSION_GRANTED
    }
    private fun requestPermissions(ble: Boolean, then: () -> Unit) {
        if (granted(ble)) then()
        else { permissionResult = then; permissions.launch(neededPermissions(ble).toTypedArray()) }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent {
            MaterialTheme(colorScheme = lightColorScheme(
                primary = Color(0xFF007562), secondary = Color(0xFF007562),
                background = Color(0xFFF5F7F9), surface = Color.White,
            )) { Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) { Screen() } }
        }
    }

    @Composable
    private fun Screen() {
        val context = LocalContext.current
        val scope = rememberCoroutineScope()
        var modelName by rememberSaveable { mutableStateOf(ScaleModel.S7.name) }
        val model = ScaleModel.fromSavedName(modelName) ?: ScaleModel.S7
        var info by remember { mutableStateOf(WifiInfoReader.read(context)) }
        var ssid by rememberSaveable { mutableStateOf("") }
        // 密码不写入 preferences，也不放进 Activity 的持久化状态。
        var password by remember { mutableStateOf("") }
        var visible by remember { mutableStateOf(false) }
        var serverIp by rememberSaveable { mutableStateOf("") }
        var port by rememberSaveable { mutableStateOf("30101") }
        var ready by rememberSaveable { mutableStateOf(false) }
        var busy by remember { mutableStateOf(false) }
        var step by remember { mutableStateOf(ProvisionStep.IDLE) }
        var error by remember { mutableStateOf("") }
        var feedback by remember { mutableStateOf("") }
        var result by remember { mutableStateOf<ProvisionResult?>(null) }
        var devices by remember { mutableStateOf(emptyList<BleDeviceInfo>()) }
        var showLogs by rememberSaveable { mutableStateOf(false) }
        var elapsed by remember { mutableIntStateOf(0) }
        var lastConfiguration by remember { mutableStateOf("") }
        val logs = remember { mutableStateListOf<String>() }
        val controller = remember {
            ProvisionController(context, scope,
                onLog = { logs.add(it); if (logs.size > 200) logs.removeAt(0) },
                onStep = { step = it }, onBusy = { busy = it }, onDevices = { devices = it },
                onResult = { result = it; lastConfiguration = "${it.model.label} · ${it.mac} · ${it.endpoint}" },
                onError = { error = it })
        }
        fun refresh() {
            info = WifiInfoReader.read(context)
            if (info.valid) ssid = info.ssid
        }
        fun openSettings(action: String) {
            runCatching { startActivity(Intent(action)) }.onFailure { error = "无法打开系统设置，请手动打开" }
        }
        LaunchedEffect(Unit) {
            refresh()
            val preferences = context.getSharedPreferences("provision", Context.MODE_PRIVATE)
            val previous = preferences.getString("last_mac", "").orEmpty()
            val previousModel = ScaleModel.fromSavedName(preferences.getString("last_model", null))
            if (previous.isNotBlank() && previousModel != null)
                lastConfiguration = "${previousModel.label} · $previous · ${preferences.getString("last_endpoint", "")}"
        }
        LaunchedEffect(busy) {
            elapsed = 0
            if (busy) {
                window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                try { while (true) { kotlinx.coroutines.delay(1_000); elapsed++ } }
                finally { window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON) }
            }
        }
        DisposableEffect(controller) {
            val observer = LifecycleEventObserver { _, event ->
                // 配网是前台操作，离开页面即停止，避免后台继续配置其它设备。
                if (event == Lifecycle.Event.ON_STOP) controller.stop()
                if (event == Lifecycle.Event.ON_RESUME) refresh()
            }
            lifecycle.addObserver(observer)
            onDispose { lifecycle.removeObserver(observer); controller.stop(); window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON) }
        }
        BackHandler(enabled = busy) { controller.stop(); feedback = "正在停止配网…" }

        Column(Modifier.fillMaxSize().safeDrawingPadding().verticalScroll(rememberScrollState()).padding(20.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp)) {
            Text("韭菜配网", fontSize = 28.sp, fontWeight = FontWeight.Bold)
            Text("把体脂秤连接到自己的称重服务器", color = MaterialTheme.colorScheme.onSurfaceVariant)
            Section("1. 选择体脂秤") {
                ScaleModel.entries.chunked(2).forEach { row ->
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        row.forEach { item ->
                            FilterChip(selected = model == item, enabled = !busy,
                                onClick = { modelName = item.name; ready = false; result = null; error = "" },
                                label = { Text(item.label) }, modifier = Modifier.weight(1f))
                        }
                    }
                }
                Text(when (model) {
                    ScaleModel.S7 -> "使用 Wi-Fi 广播配网。请按机身 RESET，让屏幕上的 @ 标记闪烁。"
                    ScaleModel.S7PE -> "使用 FlyLink 配网。请连接普通 2.4GHz Wi-Fi，并让秤进入配网模式。"
                    else -> "使用蓝牙发送 Wi-Fi 配置。请开启蓝牙，让秤进入配网模式；扫描后选择你的设备。"
                }, fontSize = 14.sp)
                Row {
                    Checkbox(checked = ready, onCheckedChange = { ready = it }, enabled = !busy)
                    Text("体脂秤已进入配网模式", modifier = Modifier.padding(top = 12.dp))
                }
            }
            Section("2. 连接 Wi-Fi") {
                Text(if (info.valid) "当前：${info.ssid} · ${info.band}" else "尚未读取到 Wi-Fi，请授权后重新读取", fontSize = 14.sp)
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    TextButton(enabled = !busy, onClick = {
                        requestPermissions(model.usesBle) {
                            refresh()
                            error = if (granted(model.usesBle)) "" else "请允许精确定位和所需的附近设备权限"
                        }
                    }) { Text("授权并读取 Wi-Fi") }
                    TextButton(enabled = !busy, onClick = { openSettings(Settings.ACTION_WIFI_SETTINGS) }) { Text("Wi-Fi 设置") }
                }
                if (!info.locationEnabled) {
                    TextButton(enabled = !busy, onClick = { openSettings(Settings.ACTION_LOCATION_SOURCE_SETTINGS) }) { Text("开启系统定位以读取 Wi-Fi") }
                }
                if (model.usesBle) {
                    TextButton(enabled = !busy, onClick = { openSettings(Settings.ACTION_BLUETOOTH_SETTINGS) }) { Text("蓝牙设置") }
                }
                if (info.frequencyMhz > 0 && !info.is24G) Text("请切换到 2.4GHz Wi-Fi", color = MaterialTheme.colorScheme.error)
                if (info.vpnActive) Text("请先关闭 VPN，以便正常发现和连接体脂秤", color = MaterialTheme.colorScheme.error)
                OutlinedTextField(value = ssid, onValueChange = { ssid = it }, label = { Text("Wi-Fi 名称") },
                    enabled = !busy, singleLine = true, modifier = Modifier.fillMaxWidth())
                if (model == ScaleModel.S7PE) Text("S7PE 使用手机当前连接的 Wi-Fi。", fontSize = 12.sp)
                OutlinedTextField(value = password, onValueChange = { password = it }, label = { Text("Wi-Fi 密码") },
                    supportingText = { Text("开放网络可留空。密码仅用于本次配网。") }, enabled = !busy,
                    visualTransformation = if (visible) VisualTransformation.None else PasswordVisualTransformation(),
                    trailingIcon = { TextButton(onClick = { visible = !visible }) { Text(if (visible) "隐藏" else "显示") } },
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password), singleLine = true, modifier = Modifier.fillMaxWidth())
            }
            Section("3. 设置称重服务器") {
                OutlinedTextField(value = serverIp, onValueChange = { serverIp = it }, label = { Text("服务器 IPv4 地址") },
                    supportingText = { Text("例如 192.168.1.10，填写运行称重服务的设备 IP") },
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Ascii), enabled = !busy, singleLine = true, modifier = Modifier.fillMaxWidth())
                OutlinedTextField(value = port, onValueChange = { port = it }, label = { Text("收秤端口") },
                    supportingText = { Text("默认 30101，请填写数据接收端口") }, keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                    enabled = !busy, singleLine = true, modifier = Modifier.fillMaxWidth())
            }
            if (error.isNotEmpty()) Text(error, color = MaterialTheme.colorScheme.error,
                modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite })
            Button(modifier = Modifier.fillMaxWidth().heightIn(min = 52.dp), onClick = {
                if (busy) { controller.stop(); feedback = "正在停止配网…" }
                else requestPermissions(model.usesBle) {
                    try {
                        info = WifiInfoReader.read(context)
                        require(granted(model.usesBle)) { "请允许精确定位和所需的附近设备权限" }
                        require(info.locationEnabled) { "请先开启系统定位" }
                        require(WifiNetwork.current(context) != null) { "请先连接 Wi-Fi" }
                        require(info.frequencyMhz == 0 || info.is24G) { "请先连接 2.4GHz Wi-Fi" }
                        require(!info.vpnActive) { "请先关闭 VPN" }
                        require(ready) { "请确认体脂秤已进入配网模式" }
                        if (!model.usesBle) require(info.valid && ssid == info.ssid) { "请选择手机当前连接的 Wi-Fi，再点击重新读取" }
                        val serverPort = port.toIntOrNull()?.takeIf { it in 1..65535 } ?: error("端口必须为 1–65535")
                        val endpoint = ServerEndpoint.fromInput(serverIp, serverPort)
                        ServerEndpoint.validateWifi(ssid, password, model)
                        error = ""; feedback = ""; result = null; logs.clear()
                        controller.start(ProvisionRequest(model, ssid, info.bssid, password, endpoint.ip, endpoint.port))
                    } catch (e: IllegalArgumentException) { error = e.message.orEmpty() }
                    catch (e: IllegalStateException) { error = e.message.orEmpty() }
                }
            }) { Text(if (busy) "停止配网" else if (step == ProvisionStep.FAILED) "重新配网" else "开始配网") }
            if (busy || step != ProvisionStep.IDLE) {
                Section("配网进度") {
                    Text(step.label + if (busy) " · ${elapsed}秒" else "", fontWeight = FontWeight.SemiBold,
                        modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite })
                    if (busy && step != ProvisionStep.SELECT_DEVICE) LinearProgressIndicator(Modifier.fillMaxWidth())
                    devices.forEach { device ->
                        OutlinedButton(onClick = { controller.choose(device) }, modifier = Modifier.fillMaxWidth()) {
                            Column { Text(device.name); Text("${device.address} · ${device.rssi} dBm", fontSize = 12.sp) }
                        }
                    }
                    if (step == ProvisionStep.SELECT_DEVICE) Text("核对设备后点击选择。若附近有多台同型号秤，请只让目标秤保持配网状态。", fontSize = 13.sp)
                    result?.let { Text("${it.model.label} · ${it.mac}\n服务器 ${it.endpoint}\n请称重一次，在称重服务中确认记录已收到。", fontSize = 14.sp) }
                }
            }
            if (lastConfiguration.isNotEmpty()) Text("最近配网：$lastConfiguration", fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
            Row {
                TextButton(onClick = { showLogs = !showLogs }) { Text(if (showLogs) "收起日志" else "查看日志") }
                TextButton(enabled = logs.isNotEmpty(), onClick = {
                    context.getSystemService(ClipboardManager::class.java).setPrimaryClip(ClipData.newPlainText("配网日志", logs.joinToString("\n")))
                    feedback = "日志已复制"
                }) { Text("复制日志") }
            }
            if (feedback.isNotEmpty()) Text(feedback, fontSize = 13.sp)
            if (showLogs) Section("本次配网日志") {
                SelectionContainer { Text(logs.joinToString("\n").ifEmpty { "尚未开始配网" }, fontSize = 12.sp, fontFamily = FontFamily.Monospace) }
            }
            TextButton(onClick = {
                runCatching { startActivity(Intent(Intent.ACTION_VIEW, Uri.parse("https://github.com/Elliont/feixun_s7_wifi_setup"))) }
                    .onFailure { error = "未找到浏览器" }
            }) { Text("多机型版 v${BuildConfig.VERSION_NAME} · GitHub") }
            Text("S7/S7P · S7PE · S9\n协议已按原版源码实现；不同固件仍需真机验证。", fontSize = 12.sp,
                color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}

@Composable
private fun Section(title: String, content: @Composable ColumnScope.() -> Unit) {
    Card(Modifier.fillMaxWidth(), colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface)) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Text(title, fontSize = 17.sp, fontWeight = FontWeight.SemiBold)
            content()
        }
    }
}
