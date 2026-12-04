package com.jiucai.provision

interface BleLink {
    fun clear(vararg opcodes: Int)
    suspend fun send(bytes: ByteArray)
    suspend fun receive(timeoutMs: Long, vararg opcodes: Int): BleCodec.Frame?
}

/** 业务时序独立于 Android GATT，按原版 t9/d.java 及 fragment/a.java 的调用关系实现。 */
class BleWorkflow(private val link: BleLink, private val codec: BleCodec) {
    suspend fun configure(
        request: ProvisionRequest,
        endpoint: ServerEndpoint,
        step: suspend (ProvisionStep) -> Unit,
        log: suspend (String) -> Unit,
    ): ProvisionResult {
        link.clear(13)
        link.send(codec.encode(13))
        val mac = link.receive(2_000, 13)?.payload?.takeIf { it.size == 6 }
            ?: throw ProvisionException(112, "无法读取体脂秤 Wi-Fi MAC")
        val macText = mac.joinToString(":") { "%02X".format(it.toInt() and 255) }
        log("已读取设备 Wi-Fi MAC：$macText")
        step(ProvisionStep.SENDING_WIFI)
        command(10, listOf(codec.encode(10, byteArrayOf(0))))
        command(1, codec.fragments(1, request.ssid))
        // 通知可能先于密码写入完成到达，提前监听并缓存；opcode 12 不是 Wi-Fi 结果。
        link.clear(14)
        command(2, codec.fragments(2, request.password))
        step(ProvisionStep.WAIT_WIFI)
        val wifi = link.receive(20_000, 14) ?: throw ProvisionException(48, "等待秤连接 Wi-Fi 超时，请检查密码和频段")
        checkResult(wifi, false)
        log("体脂秤已连接 Wi-Fi")
        step(ProvisionStep.SENDING_SERVER)
        link.clear(11, 12)
        val serverFrame = codec.encode(11, endpoint.bytes())
        link.send(serverFrame)
        step(ProvisionStep.WAIT_CONFIRM)
        var accepted = false
        // 原版 t9/d.A：t=2s、4s 重发；11 仅表示接收地址，12 才是连接服务器结果。
        for (window in listOf(2_000L, 2_000L, 6_000L)) {
            val connected = kotlinx.coroutines.withTimeoutOrNull(window) {
                while (true) {
                    val response = link.receive(window, 11, 12) ?: return@withTimeoutOrNull false
                    if (response.opcode == 11) {
                        checkResult(response, false)
                        accepted = true
                    } else {
                        checkResult(response, true)
                        return@withTimeoutOrNull true
                    }
                }
                @Suppress("UNREACHABLE_CODE")
                false
            } ?: false
            if (connected) return ProvisionResult(request.model, macText, endpoint.toString())
            if (window != 6_000L && !accepted) link.send(serverFrame)
        }
        throw ProvisionException(80, if (accepted) "秤已接收服务器地址，但未确认连接成功，请检查服务端和端口"
            else "秤未确认服务器地址，请重新配网")
    }

    private suspend fun command(opcode: Int, frames: List<ByteArray>) {
        repeat(3) {
            link.clear(opcode)
            frames.forEach { frame -> link.send(frame) }
            val result = link.receive(2_000, opcode)
            if (result != null) { checkResult(result, false); return }
        }
        throw ProvisionException(19, "蓝牙指令 $opcode 无响应")
    }

    private fun checkResult(frame: BleCodec.Frame, server: Boolean) {
        val status = frame.payload.firstOrNull()?.toInt()?.and(255)
        if (status == 0) return
        val reason = frame.payload.getOrNull(1)?.toInt()?.and(255)
        val code = if (server) if (reason in 0..3) 64 + reason!! else 80
            else if (frame.opcode == 14 && reason != null) reason else 19
        val message = if (frame.opcode == 14) when (reason) {
            32 -> "Wi-Fi 加密方式不支持"
            33 -> "Wi-Fi 密码错误"
            34 -> "Wi-Fi 认证失败"
            35 -> "Wi-Fi 握手失败"
            36 -> "秤未找到指定 Wi-Fi"
            37 -> "秤未能获取 IP 地址"
            else -> "秤连接 Wi-Fi 失败"
        } else if (server) "秤连接服务器失败，请检查服务器地址、端口和服务状态"
        else "体脂秤拒绝了蓝牙指令 ${frame.opcode}"
        throw ProvisionException(code, message)
    }
}
