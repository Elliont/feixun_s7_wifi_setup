package com.jiucai.provision

enum class ScaleModel(val label: String, val method: String, val bleName: String? = null) {
    S7("S7 / S7P", "Esptouch"),
    S7PE("S7PE", "FlyLink"),
    S9("S9", "蓝牙", "PHICOMM S9"),
    H10("H10", "蓝牙", "LAISITECH H10");

    val usesBle: Boolean get() = bleName != null

    fun matchesProduct(code: ByteArray): Boolean = code.contentEquals(when (this) {
        S7 -> byteArrayOf(0, 0, 0, 1, 0, 0, 0, 1)
        S7PE -> byteArrayOf(0, 0, 0, 1, 0, 0, 0, 3)
        S9 -> byteArrayOf(0, 0, 0, 1, 0, 0, 0, 2)
        H10 -> byteArrayOf() // H10 只走 BLE，不猜测 UDP 产品码。
    })
}

data class ProvisionRequest(
    val model: ScaleModel, val ssid: String, val bssid: String, val password: String,
    val host: String, val port: Int,
)

data class ProvisionResult(val model: ScaleModel, val mac: String, val endpoint: String)

enum class ProvisionStep(val label: String) {
    IDLE("准备配网"), RESOLVING("检查服务器地址"), SCANNING("扫描附近的秤"),
    SELECT_DEVICE("选择要配置的秤"), CONNECTING("连接蓝牙"), SENDING_WIFI("发送 Wi-Fi 配置"), WAIT_WIFI("等待秤连接 Wi-Fi"),
    SENDING_SERVER("发送服务器地址"), WAIT_CONFIRM("等待秤确认"),
    COMPLETE("秤已确认配置"), FAILED("配网未完成"), CANCELLED("已停止配网")
}

class ProvisionException(val code: Int, message: String) : Exception("$message（$code）")
