package caileinet.audiolink

import android.content.Context
import android.net.wifi.WifiManager
import android.util.Xml
import org.xmlpull.v1.XmlPullParser
import java.io.StringReader
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.HttpURLConnection
import java.net.InetAddress
import java.net.URI
import java.net.URL

/**
 * DLNA / UPnP 设备发现：SSDP 组播搜索 MediaRenderer，
 * 拉取设备描述 XML，取 friendlyName 与 AVTransport 控制地址。
 * 调用方必须在后台线程执行。
 */
object DlnaDiscovery {

    data class Device(
        val name: String,
        val host: String,
        val port: Int,
        val controlPath: String,
        /** RenderingControl 控制地址（音量服务），设备不支持时为 null */
        val rcPath: String? = null,
    )

    private const val SSDP_ADDR = "239.255.255.250"
    private const val SSDP_PORT = 1900
    private const val RENDERER_ST = "urn:schemas-upnp-org:device:MediaRenderer:1"

    fun scan(ctx: Context, timeoutMs: Long = 3000): List<Device> {
        val wm = ctx.applicationContext.getSystemService(WifiManager::class.java)
        val multicastLock = try {
            wm.createMulticastLock("dbao:ssdp").apply {
                setReferenceCounted(false)
                acquire()
            }
        } catch (e: Exception) {
            Logger.w("Dlna", "组播锁获取失败：" + e.message)
            null
        }

        val locations = LinkedHashMap<String, String>()
        val socket = try {
            DatagramSocket().apply { soTimeout = 300 }
        } catch (e: Exception) {
            Logger.e("Dlna", "创建 SSDP 套接字失败", e)
            try { multicastLock?.release() } catch (_: Exception) {}
            return emptyList()
        }

        try {
            val search = ("M-SEARCH * HTTP/1.1\r\n" +
                    "HOST: $SSDP_ADDR:$SSDP_PORT\r\n" +
                    "MAN: \"ssdp:discover\"\r\n" +
                    "MX: 2\r\n" +
                    "ST: $RENDERER_ST\r\n\r\n").toByteArray(Charsets.UTF_8)
            val group = InetAddress.getByName(SSDP_ADDR)
            val deadline = System.currentTimeMillis() + timeoutMs
            var sent = 0
            while (System.currentTimeMillis() < deadline) {
                if (sent < 2) {
                    try {
                        socket.send(DatagramPacket(search, search.size, group, SSDP_PORT))
                    } catch (e: Exception) {
                        Logger.w("Dlna", "SSDP 发送失败：" + e.message)
                    }
                    sent++
                }
                val buf = ByteArray(2048)
                val pkt = DatagramPacket(buf, buf.size)
                try {
                    socket.receive(pkt)
                } catch (_: Exception) {
                    continue
                }
                val text = String(buf, 0, pkt.length, Charsets.UTF_8)
                val location = text.lineSequence()
                    .firstOrNull { it.startsWith("LOCATION:", ignoreCase = true) }
                    ?.substringAfter(':')?.trim() ?: continue
                val st = text.lineSequence()
                    .firstOrNull { it.startsWith("ST:", ignoreCase = true) }
                    ?.substringAfter(':')?.trim() ?: ""
                if (!st.contains("MediaRenderer")) continue
                if (!locations.containsKey(location)) {
                    locations[location] = pkt.address?.hostAddress ?: continue
                }
            }
        } finally {
            try { socket.close() } catch (_: Exception) {}
            try { multicastLock?.release() } catch (_: Exception) {}
        }

        Logger.i("Dlna", "SSDP 收到 ${locations.size} 个渲染器地址")
        val devices = mutableListOf<Device>()
        for ((location, ip) in locations.entries.take(8)) {
            val device = try {
                describe(location, ip)
            } catch (e: Exception) {
                Logger.w("Dlna", "读取设备描述失败 $location：${e.message}")
                null
            }
            if (device != null) {
                devices.add(device)
                Logger.i("Dlna", "发现设备 ${device.name} ${device.host}:${device.port}${device.controlPath}")
            }
        }
        return devices
    }

    private fun describe(location: String, fallbackIp: String): Device? {
        val url = URL(location)
        // 只接受 http/https，拒绝 SSDP 应答里可能出现的 file/ftp 等危险协议
        val proto = url.protocol?.lowercase()
        if (proto != "http" && proto != "https") return null
        val conn = url.openConnection() as HttpURLConnection
        conn.connectTimeout = 2000
        conn.readTimeout = 2500
        conn.instanceFollowRedirects = true
        try {
            if (conn.responseCode != 200) return null
            // 设备描述 XML 限制 256KB，避免恶意/异常设备返回超大 body 耗尽内存
            val xml = conn.inputStream.bufferedReader(Charsets.UTF_8).use { reader ->
                val sb = StringBuilder()
                val buf = CharArray(8192)
                var total = 0
                while (total < 256 * 1024) {
                    val n = reader.read(buf)
                    if (n < 0) break
                    sb.append(buf, 0, n)
                    total += n
                }
                sb.toString()
            }
            val parsed = parseDescription(xml) ?: return null
            val base = URI(location)
            val control = base.resolve(parsed.controlUrl)
            val host = control.host ?: fallbackIp
            val port = if (control.port > 0) control.port else 80
            val path = (control.rawPath ?: "/") + (control.rawQuery?.let { "?$it" } ?: "")
            val rcPath = parsed.rcUrl?.let { rc ->
                try {
                    val u = base.resolve(rc)
                    val uPort = if (u.port > 0) u.port else 80
                    val path = (u.rawPath ?: "/") + (u.rawQuery?.let { "?$it" } ?: "")
                    // 音量服务与 AVTransport 不同主机/端口时保留完整地址，避免请求发错地方
                    if (u.host == host && uPort == port) path else u.toString()
                } catch (_: Exception) { null }
            }
            return Device(parsed.name.ifBlank { "未命名设备" }, host, port, path, rcPath)
        } finally {
            conn.disconnect()
        }
    }

    private data class Description(val name: String, val controlUrl: String, val rcUrl: String?)

    private fun parseDescription(xml: String): Description? {
        val parser = Xml.newPullParser()
        parser.setInput(StringReader(xml))
        var friendlyName = ""
        var inService = false
        var serviceType = ""
        var controlUrl = ""
        var avControl: String? = null
        var rcControl: String? = null
        var event = parser.eventType
        while (event != XmlPullParser.END_DOCUMENT) {
            when (event) {
                XmlPullParser.START_TAG -> when (parser.name) {
                    "friendlyName" -> if (friendlyName.isEmpty()) {
                        friendlyName = parser.nextText() ?: ""
                    }
                    "service" -> {
                        inService = true
                        serviceType = ""
                        controlUrl = ""
                    }
                    "serviceType" -> if (inService) serviceType = parser.nextText() ?: ""
                    "controlURL" -> if (inService) controlUrl = parser.nextText() ?: ""
                }
                XmlPullParser.END_TAG -> if (parser.name == "service") {
                    if (serviceType.contains("AVTransport") && controlUrl.isNotBlank()) {
                        avControl = controlUrl
                    }
                    if (serviceType.contains("RenderingControl") && controlUrl.isNotBlank()) {
                        rcControl = controlUrl
                    }
                    inService = false
                }
            }
            event = parser.next()
        }
        val control = avControl ?: return null
        return Description(friendlyName, control, rcControl)
    }
}