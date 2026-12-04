package com.jiucai.provision

import android.content.Context
import kotlinx.coroutines.*

class ProvisionController(
    context: Context,
    private val scope: CoroutineScope,
    private val onLog: (String) -> Unit,
    private val onStep: (ProvisionStep) -> Unit,
    private val onBusy: (Boolean) -> Unit,
    private val onDevices: (List<BleDeviceInfo>) -> Unit,
    private val onResult: (ProvisionResult) -> Unit,
    private val onError: (String) -> Unit,
) {
    private val context = context.applicationContext
    private var job: Job? = null
    private var selection: CompletableDeferred<BleDeviceInfo>? = null
    private var candidates = emptyList<BleDeviceInfo>()

    fun choose(device: BleDeviceInfo) {
        if (device in candidates) selection?.complete(device)
    }

    fun start(request: ProvisionRequest) {
        if (job != null) return
        onBusy(true)
        job = scope.launch {
            try {
                ServerEndpoint.validateWifi(request.ssid, request.password, request.model)
                onStep(ProvisionStep.RESOLVING)
                val network = WifiNetwork.current(context) ?: throw ProvisionException(24, "请先连接 2.4GHz Wi-Fi")
                val endpoint = withTimeoutOrNull(10_000) {
                    runInterruptible(Dispatchers.IO) { WifiNetwork.resolve(request.host, request.port, network) }
                } ?: throw ProvisionException(24, "服务器域名解析超时")
                onLog("服务器：$endpoint")
                if (ServerEndpoint.ipv4(request.host.trim()) == null)
                    onLog("已解析域名。秤保存的是 IPv4；IP 变化后需要重新配网。")
                val step: suspend (ProvisionStep) -> Unit = { value -> withContext(Dispatchers.Main.immediate) { onStep(value) } }
                val log: suspend (String) -> Unit = { value -> withContext(Dispatchers.Main.immediate) { onLog(value) } }
                val result = if (request.model.usesBle) {
                    onStep(ProvisionStep.SCANNING)
                    candidates = BleTransport.scan(context, request.model)
                    selection = CompletableDeferred()
                    onDevices(candidates)
                    onStep(ProvisionStep.SELECT_DEVICE)
                    val device = withTimeoutOrNull(120_000) { selection!!.await() }
                        ?: throw ProvisionException(17, "等待选择设备超时")
                    onDevices(emptyList())
                    onLog("连接 ${device.name}（${device.address}）")
                    onStep(ProvisionStep.CONNECTING)
                    val transport = BleTransport(context, device.address)
                    try {
                        transport.connect()
                        BleWorkflow(transport, BleCodec(device.address)).configure(request, endpoint, step, log)
                    } finally { transport.close() }
                } else UdpProvisioner(context, log, step).run(request, endpoint, network)
                // 只记录非敏感的最近配网信息，不存 Wi-Fi 密码。
                context.getSharedPreferences("provision", Context.MODE_PRIVATE).edit()
                    .putString("last_model", result.model.name).putString("last_mac", result.mac)
                    .putString("last_endpoint", result.endpoint).apply()
                onResult(result)
                onStep(ProvisionStep.COMPLETE)
                onLog("${result.model.label} 配网完成，设备 ${result.mac}。请称重一次验证数据上报。")
            } catch (e: CancellationException) {
                onStep(ProvisionStep.CANCELLED)
                throw e
            } catch (e: Exception) {
                val message = e.message ?: "配网失败，请重试"
                onStep(ProvisionStep.FAILED)
                onError(message)
                // 不打印凭据或业务写帧。
                onLog(message)
            } finally {
                selection = null
                candidates = emptyList()
                onDevices(emptyList())
                onBusy(false)
                job = null
            }
        }
    }

    fun stop() { job?.cancel() }
}
