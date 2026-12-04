package com.jiucai.provision

/** 每轮独立的握手状态，防止其它型号/设备/旧确认包被误判为成功。 */
class UdpHandshake(private val model: ScaleModel) {
    enum class Action { IGNORE, SEND_ADDRESS, CONFIRMED }
    var mac: String? = null
        private set
    var address: String? = null
        private set
    @Volatile private var sent = false

    fun accept(frame: ProvisionProtocol.Incoming, source: String): Action {
        if (!model.matchesProduct(frame.productCode)) return Action.IGNORE
        if (mac != null && (mac != frame.mac || address != source)) return Action.IGNORE
        if (frame.type == ProvisionProtocol.TYPE_AP_CONNECTED) {
            mac = frame.mac
            address = source
            return Action.SEND_ADDRESS
        }
        return if (frame.type == ProvisionProtocol.TYPE_CONFIRM && mac != null && sent)
            Action.CONFIRMED else Action.IGNORE
    }

    fun markAddressSent() { check(mac != null); sent = true }
}
