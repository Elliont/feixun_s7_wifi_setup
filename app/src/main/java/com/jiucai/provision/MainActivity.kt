package com.jiucai.provision

import android.Manifest
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import kotlinx.coroutines.launch

private val Teal = Color(0xFF00806B)
private val TealText = Color(0xFF007562)
private val TealBg = Color(0xFFDFF5F0)
private val PageBg = Color(0xFFFFFFFF)
private val CardBg = Color(0xFFF7F8FA)
private val TextMain = Color(0xFF1F2329)
private val TextSub = Color(0xFF4B5563)
private val TextDim = Color(0xFF667085)
private val ErrColor = Color(0xFFB42318)

class MainActivity : ComponentActivity() {

    private var pending: ((Boolean) -> Unit)? = null

    private val permissionLauncher =
        registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { results ->
            // 读取 SSID 需要精确定位；仅授予粗略定位或返回空结果均不能继续。
            val fineGranted = results[Manifest.permission.ACCESS_FINE_LOCATION] == true
            val nearbyGranted = Build.VERSION.SDK_INT < 33 ||
                results[Manifest.permission.NEARBY_WIFI_DEVICES] == true
            val granted = fineGranted && nearbyGranted
            pending?.invoke(granted)
            pending = null
        }

    private fun requestPermissions(then: (Boolean) -> Unit) {
        // 关键：读 SSID 在 Android 10+ 一律需要 ACCESS_FINE_LOCATION
        // Android 12+ 必须把 COARSE/FINE 放在同一次请求里，否则部分版本会忽略请求
        // Android 13+ 还需要 NEARBY_WIFI_DEVICES
        // ACCESS_WIFI_STATE / CHANGE_WIFI_STATE 是 normal 权限，安装即授予，无需运行时申请
        val perms = buildList {
            add(Manifest.permission.ACCESS_COARSE_LOCATION)
            add(Manifest.permission.ACCESS_FINE_LOCATION)
            if (Build.VERSION.SDK_INT >= 33) add(Manifest.permission.NEARBY_WIFI_DEVICES)
        }.toTypedArray()
        pending = then
        permissionLauncher.launch(perms)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent {
            MaterialTheme(colorScheme = lightColorScheme(
                primary = Teal, onPrimary = Color.White,
                primaryContainer = TealBg, onPrimaryContainer = TealText,
                secondary = TealText, error = ErrColor,
                surface = CardBg, onSurface = TextMain, onSurfaceVariant = TextSub,
                background = PageBg, onBackground = TextMain,
            )) {
                ProvisionScreen(onRequestPermission = ::requestPermissions)
            }
        }
    }

    @Composable
    private fun ProvisionScreen(onRequestPermission: ((Boolean) -> Unit) -> Unit) {
        val context: Context = LocalContext.current
        val scope = rememberCoroutineScope()
        val clipboard = LocalClipboardManager.current

        var ssid by remember { mutableStateOf("") }
        var bssid by remember { mutableStateOf("") }
        var phoneIp by remember { mutableStateOf("") }
        var locationEnabled by remember { mutableStateOf(false) }
        var locationGranted by remember { mutableStateOf(false) }
        var nearbyGranted by remember { mutableStateOf(true) }
        var bandText by remember { mutableStateOf("未知") }
        var is24G by remember { mutableStateOf(false) }
        var allIps by remember { mutableStateOf("") }
        var waited by remember { mutableStateOf(0) }
        var vpnActive by remember { mutableStateOf(false) }
        var password by remember { mutableStateOf("") }
        var passwordVisible by remember { mutableStateOf(false) }
        var serverIp by remember { mutableStateOf("") }
        var serverPort by remember { mutableStateOf("30101") }
        var step by remember { mutableStateOf(Provisioner.Step.IDLE) }
        var busy by remember { mutableStateOf(false) }
        var error by remember { mutableStateOf<String?>(null) }
        var errorField by remember { mutableStateOf<String?>(null) }
        var feedback by remember { mutableStateOf("") }
        var lastServerAddress by remember { mutableStateOf("") }
        val logs = remember { mutableStateListOf<String>() }

        val provisioner = remember {
            Provisioner(
                context = context,
                scope = scope,
                logSink = { line ->
                    logs.add(0, line)
                    if (logs.size > 200) logs.removeAt(logs.size - 1)
                },
                onStep = { step = it },
            )
        }

        fun refreshWifiInfo() {
            val info = WifiInfoReader.read(context)
            ssid = if (info.valid) info.ssid else ""
            bssid = info.bssid
            phoneIp = info.phoneIp
            locationEnabled = info.locationEnabled
            locationGranted = info.locationGranted
            nearbyGranted = info.nearbyGranted
            bandText = info.band
            is24G = info.is24G
            allIps = info.allIps.joinToString(" / ")
            vpnActive = info.vpnActive
            logs.add(
                0,
                if (info.valid) {
                    "WiFi：${info.ssid}  频段=${info.band}  BSSID=${info.bssid}  手机IP=${info.phoneIp}" +
                        if (info.vpnActive) "  ⚠VPN已开启" else ""
                } else {
                    "读取 SSID 失败：定位权限=${if (info.locationGranted) "已授予" else "未授予"}，" +
                        "定位开关=${if (info.locationEnabled) "开" else "关"}，" +
                        "附近设备权限=${if (info.nearbyGranted) "已授予" else "未授予"}"
                }
            )
        }

        // 进页面自动读一次 + 自动弹权限
        // LaunchedEffect(Unit) 每次组合生命周期只执行一次，无需额外的 autoAsked 状态去防重
        androidx.compose.runtime.LaunchedEffect(Unit) {
            refreshWifiInfo()
            onRequestPermission { granted ->
                if (granted) refreshWifiInfo()
                else {
                    errorField = "permissions"
                    error = "未获得读取 Wi-Fi 所需的权限。请在应用设置中允许精确定位和附近设备访问。"
                }
            }
        }

        // 等待阶段秒表
        androidx.compose.runtime.LaunchedEffect(busy) {
            waited = 0
            if (busy) {
                while (busy) {
                    kotlinx.coroutines.delay(1000)
                    waited++
                }
            }
        }

        // 终态时结束忙碌状态（不要在组合体内直接写状态）
        androidx.compose.runtime.LaunchedEffect(step) {
            if (step == Provisioner.Step.CONFIRMED || step == Provisioner.Step.FAILED) {
                busy = false
            }
        }

        Column(
            Modifier
                .fillMaxSize()
                .background(PageBg)
                .verticalScroll(rememberScrollState())
                .padding(20.dp),
        ) {
            Text("韭菜配网", fontSize = 24.sp, fontWeight = FontWeight.SemiBold, color = TextMain)
            Spacer(Modifier.height(4.dp))
            Text("为斐讯 S7 / S7P 设置 Wi-Fi 和称重服务器", fontSize = 14.sp, color = TextSub)
            Spacer(Modifier.height(16.dp))

            Card(Modifier.fillMaxWidth(), shape = RoundedCornerShape(16.dp),
                colors = CardDefaults.cardColors(containerColor = CardBg)) {
                Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                        Text("当前 WiFi", fontSize = 13.sp, color = TextSub)
                        Text(ssid.ifBlank { "未读取" }, fontSize = 13.sp, color = if (ssid.isBlank()) ErrColor else TextMain)
                    }
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                        Text("频段", fontSize = 13.sp, color = TextSub)
                        Text(
                            if (is24G) bandText else "$bandText  ← 秤只支持 2.4G",
                            fontSize = 12.sp,
                            color = if (is24G) TextMain else ErrColor,
                            fontWeight = if (is24G) FontWeight.Normal else FontWeight.Medium,
                        )
                    }
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                        Text("BSSID", fontSize = 13.sp, color = TextSub)
                        Text(bssid.ifBlank { "(无)" }, fontSize = 12.sp, color = TextMain)
                    }
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                        Text("定位权限 / 附近设备", fontSize = 13.sp, color = TextSub)
                        Text(
                            "${if (locationGranted) "✅" else "❌定位"}  ${if (nearbyGranted) "✅" else "❌附近"}",
                            fontSize = 12.sp,
                            color = if (locationGranted && nearbyGranted) TextMain else ErrColor,
                        )
                    }
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                        Text("手机 IP", fontSize = 13.sp, color = TextSub)
                        Text(phoneIp.ifBlank { "(未获取)" }, fontSize = 13.sp, color = TextMain)
                    }
                    if (allIps.isNotBlank()) {
                        Text("全部 IPv4：$allIps", fontSize = 12.sp, color = TextDim)
                    }
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                        Text("VPN 连接", fontSize = 13.sp, color = TextSub)
                        Text(
                            if (vpnActive) "检测到活动连接，请先关闭" else "未检测到活动连接",
                            fontSize = 12.sp,
                            color = if (vpnActive) ErrColor else TextMain,
                            fontWeight = if (vpnActive) FontWeight.Medium else FontWeight.Normal,
                        )
                    }
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                        Text("系统定位开关", fontSize = 13.sp, color = TextSub)
                        Text(
                            if (locationEnabled) "已开启" else "已关闭（读不到 SSID 就把它打开）",
                            fontSize = 12.sp,
                            color = if (locationEnabled) TextMain else ErrColor,
                        )
                    }
                    OutlinedTextField(
                        value = ssid, onValueChange = { ssid = it },
                        label = { Text("WiFi 名称（SSID）") }, singleLine = true,
                        enabled = !busy,
                        isError = errorField == "ssid",
                        supportingText = if (errorField == "ssid") { { Text(error.orEmpty()) } } else null,
                        keyboardOptions = KeyboardOptions(imeAction = ImeAction.Next),
                        modifier = Modifier.fillMaxWidth(),
                    )
                    OutlinedTextField(
                        value = password, onValueChange = { password = it },
                        label = { Text("WiFi 密码") }, singleLine = true,
                        enabled = !busy,
                        isError = errorField == "password",
                        supportingText = if (errorField == "password") { { Text(error.orEmpty()) } } else null,
                        visualTransformation = if (passwordVisible) VisualTransformation.None else PasswordVisualTransformation(),
                        trailingIcon = {
                            TextButton(onClick = { passwordVisible = !passwordVisible }, enabled = !busy) {
                                Text(if (passwordVisible) "隐藏" else "显示")
                            }
                        },
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password, imeAction = ImeAction.Next),
                        modifier = Modifier.fillMaxWidth(),
                    )
                    OutlinedTextField(
                        value = serverIp, onValueChange = { serverIp = it },
                        label = { Text("服务器局域网 IP") }, singleLine = true,
                        enabled = !busy,
                        isError = errorField == "serverIp",
                        supportingText = { Text(if (errorField == "serverIp") error.orEmpty() else "例如 192.168.1.10，填写运行称重服务的电脑或 NAS 地址") },
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Ascii, imeAction = ImeAction.Next),
                        modifier = Modifier.fillMaxWidth(),
                    )
                    OutlinedTextField(
                        value = serverPort, onValueChange = { serverPort = it },
                        label = { Text("称重上传端口") }, singleLine = true,
                        enabled = !busy,
                        isError = errorField == "serverPort",
                        supportingText = { Text(if (errorField == "serverPort") error.orEmpty() else "默认 30101；这是秤上传端口，与网页访问端口不同") },
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number, imeAction = ImeAction.Done),
                        modifier = Modifier.fillMaxWidth(),
                    )
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Button(
                            onClick = {
                                onRequestPermission { granted ->
                                    if (granted) {
                                        refreshWifiInfo()
                                        error = null; errorField = null
                                        feedback = "Wi-Fi 状态已更新"
                                    } else {
                                        errorField = "permissions"
                                        error = "请在应用设置中允许精确定位和附近设备访问，再重新读取 Wi-Fi。"
                                    }
                                }
                            },
                            shape = RoundedCornerShape(20.dp),
                            colors = ButtonDefaults.buttonColors(containerColor = TealBg, contentColor = TealText),
                            enabled = !busy,
                            modifier = Modifier.heightIn(min = 48.dp),
                        ) { Text("重新读取 WiFi", fontSize = 12.sp) }
                    }
                    Text("请连接 2.4GHz Wi-Fi，让秤进入配网状态并确认 @ 闪烁。读取 Wi-Fi 信息需要精确定位和附近设备权限。",
                        fontSize = 14.sp, color = TextDim)
                }
            }

            Spacer(Modifier.height(14.dp))

            Button(
                onClick = {
                    error = null
                    errorField = null
                    feedback = ""
                    if (ssid.isBlank()) { errorField = "ssid"; error = "请填写或重新读取 Wi-Fi 名称"; return@Button }
                    if (password.isBlank()) { errorField = "password"; error = "请填写当前 Wi-Fi 的密码"; return@Button }
                    val port = serverPort.toIntOrNull()
                    if (port == null || port !in 1..65535) { errorField = "serverPort"; error = "端口请输入 1–65535 之间的整数"; return@Button }
                    if (!isValidIpv4(serverIp)) { errorField = "serverIp"; error = "请输入完整 IPv4 地址，例如 192.168.1.10"; return@Button }
                    if (vpnActive) {
                        error = "检测到 VPN 连接，可能影响配网广播。请关闭后重新读取 Wi-Fi，再开始配网。"
                        return@Button
                    }
                    if (!is24G && bandText != "未知") {
                        error = "当前是 $bandText，秤只支持 2.4G —— 请连 2.4G 的 WiFi 再试"
                        return@Button
                    }

                    onRequestPermission { granted ->
                        if (!granted) {
                            errorField = "permissions"
                            error = "请在应用设置中允许精确定位和附近设备访问，再开始配网。"
                        } else {
                            busy = true
                            logs.clear()
                            lastServerAddress = "$serverIp:$port"
                            provisioner.start(ssid, bssid, password, serverIp, port)
                        }
                    }
                },
                enabled = !busy,
                shape = RoundedCornerShape(26.dp),
                colors = ButtonDefaults.buttonColors(containerColor = Teal, contentColor = Color.White),
                modifier = Modifier.fillMaxWidth().heightIn(min = 50.dp),
            ) { Text(if (busy) "配网进行中…" else "开始配网", fontSize = 16.sp) }

            if (busy) {
                Spacer(Modifier.height(8.dp))
                Button(
                    onClick = { provisioner.stop(); busy = false },
                    shape = RoundedCornerShape(26.dp),
                    colors = ButtonDefaults.buttonColors(containerColor = TealBg, contentColor = TealText),
                    modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp),
                ) { Text("停止配网", fontSize = 14.sp) }
            }

            Spacer(Modifier.height(14.dp))

            Card(Modifier.fillMaxWidth(), shape = RoundedCornerShape(16.dp),
                colors = CardDefaults.cardColors(containerColor = CardBg)) {
                Column(Modifier.padding(14.dp)) {
                    Text("进度", fontSize = 13.sp, color = TextSub)
                    Spacer(Modifier.height(6.dp))
                    Text(
                        stepText(step),
                        fontSize = 15.sp,
                        color = if (step == Provisioner.Step.CONFIRMED) Teal else TextMain,
                        fontWeight = FontWeight.Medium,
                        modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
                    )
                    if (busy) Text("本轮已等待 ${waited}s，请保持应用在前台", fontSize = 14.sp, color = TextSub)
                    if (errorField !in listOf("ssid", "password", "serverIp", "serverPort")) {
                        error?.let {
                            Text(it, fontSize = 14.sp, color = ErrColor,
                                modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite })
                        }
                    }
                    if (errorField == "permissions") {
                        TextButton(onClick = {
                            context.startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                                android.net.Uri.parse("package:${context.packageName}")))
                        }) { Text("打开应用权限设置") }
                    }
                    if (!locationEnabled && !busy) {
                        TextButton(onClick = { context.startActivity(Intent(Settings.ACTION_LOCATION_SOURCE_SETTINGS)) }) {
                            Text("打开系统定位设置")
                        }
                    }
                    if (step == Provisioner.Step.CONFIRMED) {
                        Text("秤已确认服务器配置：$lastServerAddress。请再称重一次，并在称重网页确认记录已出现。上传端口不是网页端口。",
                            fontSize = 14.sp, color = TextSub)
                        TextButton(onClick = {
                            clipboard.setText(AnnotatedString(lastServerAddress))
                            feedback = "称重上传地址已复制"
                        }) { Text("复制称重上传地址") }
                    } else if (step == Provisioner.Step.FAILED) {
                        Text("尚未完成配置。请检查 @ 是否闪烁、手机是否连接 2.4GHz Wi-Fi；修正后可再次开始。详细原因见下方日志。",
                            fontSize = 14.sp, color = TextSub)
                    }
                    if (feedback.isNotBlank()) Text(feedback, fontSize = 14.sp, color = TealText,
                        modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite })
                }
            }

            Spacer(Modifier.height(14.dp))
            Text("日志", fontSize = 13.sp, color = TextSub)
            Spacer(Modifier.height(6.dp))
            if (logs.isEmpty()) {
                Text("（暂无）", fontSize = 12.sp, color = TextDim)
            } else {
                TextButton(onClick = {
                    clipboard.setText(AnnotatedString(logs.joinToString("\n")))
                    android.widget.Toast.makeText(context, "诊断日志已复制", android.widget.Toast.LENGTH_SHORT).show()
                }) { Text("复制诊断日志") }
                SelectionContainer {
                    Column {
                        logs.forEach { line ->
                            Text(line, fontSize = 12.sp, color = TextSub,
                                fontFamily = FontFamily.Monospace, modifier = Modifier.padding(vertical = 1.dp))
                        }
                    }
                }
            }
            Spacer(Modifier.height(32.dp))
        }
    }
}

private fun isValidIpv4(ip: String): Boolean {
    val parts = ip.split(".")
    return parts.size == 4 && parts.all { part ->
        part.length in 1..3 && part.all { it in '0'..'9' } && part.toInt() in 0..255
    }
}

private fun stepText(step: Provisioner.Step): String = when (step) {
    Provisioner.Step.IDLE -> "待开始"
    Provisioner.Step.ESPTOUCH -> "① 正在广播 WiFi 信息…"
    Provisioner.Step.WAIT_SCALE -> "② 等待秤连上 WiFi…"
    Provisioner.Step.SERVER_SENT -> "③ 已发送服务器地址，等待确认…"
    Provisioner.Step.CONFIRMED -> "服务器配置已确认"
    Provisioner.Step.FAILED -> "配网未完成"
}
