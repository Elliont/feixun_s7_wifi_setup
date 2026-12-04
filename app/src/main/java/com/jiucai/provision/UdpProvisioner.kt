package com.jiucai.provision

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.wifi.WifiManager
import com.espressif.iot.esptouch.EsptouchTask
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.SocketTimeoutException

class UdpProvisioner(
    private val context: Context,
    private val log: suspend (String) -> Unit,
    private val step: suspend (ProvisionStep) -> Unit,
) {
    private data class Received(val bytes: ByteArray, val address: InetAddress)

    suspend fun run(request: ProvisionRequest, endpoint: ServerEndpoint, network: Network): ProvisionResult =
        withContext(Dispatchers.IO) {
            coroutineScope {
                val cm = context.getSystemService(ConnectivityManager::class.java)
                val previousNetwork = cm.boundNetworkForProcess
                val wifi = context.applicationContext.getSystemService(WifiManager::class.java)
                val lock = wifi.createMulticastLock("jiucai-multi-provision").apply { setReferenceCounted(false) }
                val sockets = mutableListOf<DatagramSocket>()
                val workers = mutableListOf<Job>()
                val inbox = Channel<Received>(64)
                var task: EsptouchTask? = null
                var sender: Job? = null
                var bound = false
                try {
                    check(cm.bindProcessToNetwork(network)) { "无法使用当前 Wi-Fi 网络" }
                    bound = true
                    lock.acquire()
                    for (port in ProvisionProtocol.LISTEN_PORTS) {
                        val socket = DatagramSocket(null)
                        try {
                            socket.bind(InetSocketAddress(port))
                            socket.soTimeout = 500
                            sockets.add(socket)
                            log("监听配网回包：UDP $port")
                        } catch (_: java.net.SocketException) { socket.close() }
                    }
                    if (sockets.isEmpty()) throw ProvisionException(26, "7551–7553 端口被占用，请关闭其它配网程序")
                    sockets.forEach { socket ->
                        workers += launch {
                            while (isActive) {
                                val buffer = ByteArray(512)
                                val packet = DatagramPacket(buffer, buffer.size)
                                try {
                                    socket.receive(packet)
                                    inbox.trySend(Received(buffer.copyOf(packet.length), packet.address))
                                } catch (_: SocketTimeoutException) { /* 定期检查取消 */ }
                                catch (e: java.net.SocketException) { if (!socket.isClosed) throw e else break }
                            }
                        }
                    }
                    step(ProvisionStep.SENDING_WIFI)
                    val broadcaster = if (request.model == ScaleModel.S7PE) {
                        val address = WifiNetwork.broadcast(context, network)
                        log("启动 FlyLink，目标为当前 Wi-Fi 网段广播地址")
                        launch { sendFlyLink(request.password, address) }
                    } else {
                        require(request.bssid.matches(Regex("([0-9a-fA-F]{2}:){5}[0-9a-fA-F]{2}")) &&
                            request.bssid != "02:00:00:00:00:00") { "无法读取有效 BSSID，请授予精确定位并重新读取 Wi-Fi" }
                        val esptouch = EsptouchTask(request.ssid, request.bssid, request.password, context)
                        esptouch.setPackageBroadcast(false) // 原厂 kr/a.java：234.x.x.x 组播。
                        task = esptouch
                        log("启动 Esptouch，等待体脂秤握手")
                        launch {
                            try { runInterruptible { esptouch.executeForResults(1) } }
                            catch (e: Exception) {
                                currentCoroutineContext().ensureActive()
                                log("Esptouch 发送结束，继续等待秤的握手")
                            }
                        }
                    }
                    workers += broadcaster
                    step(ProvisionStep.WAIT_WIFI)
                    val handshake = UdpHandshake(request.model)
                    // 比原厂更长的等待窗口，不在 Esptouch 尚未结束时提前关闭监听。
                    val timeout = if (request.model == ScaleModel.S7PE) 60_000L else 150_000L
                    val result = withTimeoutOrNull(timeout) {
                        var confirmed = false
                        while (!confirmed) {
                            val received = inbox.receive()
                            val frame = ProvisionProtocol.parseIncoming(received.bytes) ?: continue
                            when (handshake.accept(frame, received.address.hostAddress!!)) {
                                UdpHandshake.Action.IGNORE -> Unit
                                UdpHandshake.Action.SEND_ADDRESS -> {
                                    broadcaster.cancel()
                                    task?.interrupt()
                                    if (sender?.isActive != true) {
                                        log("${request.model.label} 已连上 Wi-Fi，设备 ${frame.mac}")
                                        step(ProvisionStep.SENDING_SERVER)
                                        val reply = ProvisionProtocol.buildServerReply(frame.mac, endpoint.ip, endpoint.port)
                                        sender = launch {
                                            repeat(10) {
                                                sockets.first().send(DatagramPacket(reply, reply.size, received.address, 7550))
                                                handshake.markAddressSent()
                                                if (it == 0) step(ProvisionStep.WAIT_CONFIRM)
                                                delay(500)
                                            }
                                        }
                                    }
                                }
                                UdpHandshake.Action.CONFIRMED -> confirmed = true
                            }
                        }
                        ProvisionResult(request.model, handshake.mac!!, endpoint.toString())
                    }
                    result ?: throw ProvisionException(if (request.model == ScaleModel.S7PE) 129 else 48,
                        "等待体脂秤超时，请检查配网模式、2.4GHz Wi-Fi、密码和路由器客户端隔离设置")
                } finally {
                    // 先中断阻塞操作再等待子任务退出，旧任务不会清理下一轮资源。
                    task?.interrupt()
                    sender?.cancel()
                    workers.forEach { it.cancel() }
                    sockets.forEach { it.close() }
                    inbox.close()
                    withContext(NonCancellable) {
                        sender?.join()
                        workers.joinAll()
                    }
                    if (lock.isHeld) lock.release()
                    if (bound) cm.bindProcessToNetwork(previousNetwork)
                }
            }
        }

    private suspend fun sendFlyLink(password: String, broadcast: InetAddress) = coroutineScope {
        // 原版接收端绑定 28888，发送端为独立的临时端口；没有路由器身份校验。
        val listener = DatagramSocket(null)
        val sender = DatagramSocket()
        try {
            listener.bind(InetSocketAddress(FlyLinkCodec.PORT))
            listener.soTimeout = 100
            sender.broadcast = true
            val wake = Channel<Unit>(Channel.CONFLATED)
            val receiver = launch {
                var timeouts = 0
                val buffer = ByteArray(1024)
                while (isActive) {
                    try { listener.receive(DatagramPacket(buffer, buffer.size)) }
                    catch (_: SocketTimeoutException) {
                        if (++timeouts > 10) { delay(1000); timeouts = 0 }
                        wake.trySend(Unit)
                    }
                    catch (e: java.net.SocketException) { if (isActive) throw e else break }
                }
            }
            try {
                val packets = FlyLinkCodec.lengths(password).map(FlyLinkCodec::packet)
                while (isActive) {
                    packets.forEach {
                        sender.send(DatagramPacket(it, it.size, broadcast, FlyLinkCodec.PORT))
                        delay(FlyLinkCodec.INTERVAL_MS)
                    }
                    wake.receive()
                }
            } finally { receiver.cancel(); wake.close() }
        } finally { listener.close(); sender.close() }
    }
}
