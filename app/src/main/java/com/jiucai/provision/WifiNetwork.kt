package com.jiucai.provision

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import java.net.Inet4Address
import java.net.InetAddress

object WifiNetwork {
    @Suppress("DEPRECATION")
    fun current(context: Context): Network? {
        val cm = context.getSystemService(ConnectivityManager::class.java)
        return cm.allNetworks.firstOrNull {
            cm.getNetworkCapabilities(it)?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true
        }
    }

    fun broadcast(context: Context, network: Network): InetAddress {
        val cm = context.getSystemService(ConnectivityManager::class.java)
        val link = cm.getLinkProperties(network)?.linkAddresses?.firstOrNull { it.address is Inet4Address }
            ?: throw ProvisionException(26, "无法读取 Wi-Fi IPv4 地址，请重新连接 Wi-Fi")
        require(link.prefixLength in 1..30) { "当前 Wi-Fi 网段不支持广播" }
        val ip = link.address.address.fold(0) { n, b -> (n shl 8) or (b.toInt() and 255) }
        val mask = -1 shl (32 - link.prefixLength)
        val value = ip or mask.inv()
        return InetAddress.getByAddress(ByteArray(4) { (value ushr (24 - it * 8)).toByte() })
    }

    fun resolve(host: String, port: Int, network: Network): ServerEndpoint {
        val normalized = ServerEndpoint.normalizeHost(host)
        val literal = ServerEndpoint.ipv4(normalized)
        val ip = if (literal != null) InetAddress.getByAddress(literal) else {
            val addresses = try { network.getAllByName(normalized) }
            catch (_: java.net.UnknownHostException) { throw ProvisionException(24, "域名解析失败，请检查 Wi-Fi 网络和域名") }
            addresses.filterIsInstance<Inet4Address>().firstOrNull()
                ?: throw ProvisionException(25, "该域名没有 IPv4 地址，体脂秤无法使用 IPv6")
        }
        require(!ip.isAnyLocalAddress && !ip.isLoopbackAddress && !ip.isMulticastAddress &&
            !ip.address.all { it == 255.toByte() }) { "请填写秤可以访问的服务器地址" }
        return ServerEndpoint(ip.hostAddress!!, port)
    }
}
