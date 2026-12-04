package com.jiucai.provision

data class ServerEndpoint(val ip: String, val port: Int) {
    init {
        val address = requireNotNull(ipv4(ip)) { "请输入完整 IPv4 地址，例如 192.168.1.10" }
        val first = address[0].toInt() and 255
        require(!address.all { it == 0.toByte() } && first != 127 && first !in 224..239 &&
            !address.all { it == 255.toByte() }) { "请填写秤可以访问的服务器 IPv4 地址" }
        require(port in 1..65535) { "端口必须为 1–65535" }
    }
    fun bytes(): ByteArray = ipv4(ip)!! + byteArrayOf((port shr 8).toByte(), port.toByte())
    override fun toString(): String = "$ip:$port"

    companion object {
        fun ipv4(text: String): ByteArray? {
            val parts = text.split('.')
            if (parts.size != 4) return null
            val values = parts.map { part ->
                if (part.isEmpty() || part.length > 3 || part.any { it !in '0'..'9' }) return null
                if (part.length > 1 && part.startsWith('0')) return null
                val value = part.toIntOrNull() ?: return null
                if (value !in 0..255) return null
                value.toByte()
            }
            return values.toByteArray()
        }

        fun fromInput(input: String, port: Int): ServerEndpoint = ServerEndpoint(input.trim(), port)

        fun validateWifi(ssid: String, password: String, model: ScaleModel) {
            require(ssid.toByteArray(Charsets.UTF_8).size in 1..32) { "Wi-Fi 名称需为 1–32 字节" }
            val bytes = password.toByteArray(Charsets.UTF_8)
            require(password.isEmpty() || bytes.size in 8..63 ||
                (bytes.size == 64 && password.all { it in "0123456789abcdefABCDEF" })) {
                "Wi-Fi 密码需为 8–63 字节或 64 位十六进制；开放网络可留空"
            }
            if (model == ScaleModel.S7PE) {
                require(bytes.size <= 63 && password.all { it.code in 32..126 }) {
                    "当前 FlyLink 编码支持不超过 63 位的英文、数字和符号密码"
                }
            }
        }
    }
}
