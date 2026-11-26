package caileinet.audiolink

import java.net.Inet4Address
import java.net.NetworkInterface

/** 网络小工具：取本机 WLAN 的 IPv4 地址，供 DLNA 回连与 AirPlay SDP 使用 */
object NetUtil {

    fun localIpv4(): String? {
        try {
            val interfaces = NetworkInterface.getNetworkInterfaces() ?: return null
            var fallback: String? = null
            for (ni in interfaces) {
                if (!ni.isUp || ni.isLoopback) continue
                for (addr in ni.inetAddresses) {
                    if (addr !is Inet4Address || addr.isLoopbackAddress) continue
                    if (!addr.isSiteLocalAddress) continue
                    val name = ni.name.lowercase()
                    if (name.startsWith("wlan") || name.startsWith("ap") || name.startsWith("eth")) {
                        return addr.hostAddress
                    }
                    if (fallback == null) fallback = addr.hostAddress
                }
            }
            return fallback
        } catch (e: Exception) {
            Logger.w("Net", "读取本机 IP 失败：" + e.message)
            return null
        }
    }
}