package caileinet.audiolink

import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.NetworkInterface

/**
 * 局域网自动发现电脑端：
 * 向广播地址发送发现请求，电脑端回一条应答，负载是「机器名,端口,版本」。
 * 调用方必须在后台线程执行，不能在主线程收发。
 */
object Discovery {

    data class Pc(val name: String, val host: String, val port: Int)

    fun scan(timeoutMs: Long = 2500): List<Pc> {
        val found = LinkedHashMap<String, Pc>()
        val socket = try {
            DatagramSocket().apply {
                broadcast = true
                soTimeout = 400
            }
        } catch (e: Exception) {
            Logger.e("Discover", "创建发现套接字失败", e)
            return emptyList()
        }

        try {
            val request = Protocol.build(
                Protocol.TYPE_DISCOVER, 0, System.currentTimeMillis() * 1000, 0
            )
            val targets = broadcastTargets()
            Logger.i("Discover", "开始查找，广播目标 ${targets.joinToString { it.hostAddress ?: "" }}")

            val deadline = System.currentTimeMillis() + timeoutMs
            var round = 0
            while (System.currentTimeMillis() < deadline && round < 3) {
                round++
                for (target in targets) {
                    try {
                        socket.send(DatagramPacket(request, request.size, target, Protocol.PORT))
                    } catch (_: Exception) {
                    }
                }
                // 收一小段时间的应答，然后再发下一轮
                val roundEnd = minOf(deadline, System.currentTimeMillis() + 600)
                while (System.currentTimeMillis() < roundEnd) {
                    val buf = ByteArray(256)
                    val pkt = DatagramPacket(buf, buf.size)
                    try {
                        socket.receive(pkt)
                    } catch (_: Exception) {
                        break
                    }
                    val packet = Protocol.parse(buf.copyOf(pkt.length)) ?: continue
                    if (packet.type != Protocol.TYPE_ANNOUNCE) continue
                    val parts = packet.payloadText.split(',')
                    if (parts.size < 2) continue
                    val name = parts[0].ifBlank { "未命名电脑" }
                    val port = parts[1].toIntOrNull() ?: Protocol.PORT
                    val host = pkt.address?.hostAddress ?: continue
                    val pc = Pc(name, host, port)
                    if (!found.containsKey(host)) {
                        found[host] = pc
                        Logger.i("Discover", "发现电脑 $name $host:$port")
                    }
                }
            }
        } catch (e: Exception) {
            Logger.e("Discover", "查找过程异常", e)
        } finally {
            try {
                socket.close()
            } catch (_: Exception) {
            }
        }

        Logger.i("Discover", "查找结束，共发现 ${found.size} 台电脑")
        return found.values.toList()
    }

    private fun broadcastTargets(): List<InetAddress> {
        val list = mutableListOf<InetAddress>()
        try {
            list.add(InetAddress.getByName("255.255.255.255"))
        } catch (_: Exception) {
        }
        try {
            for (ni in NetworkInterface.getNetworkInterfaces()) {
                if (!ni.isUp || ni.isLoopback) continue
                for (ia in ni.interfaceAddresses) {
                    val broadcast = ia.broadcast ?: continue
                    list.add(broadcast)
                }
            }
        } catch (e: Exception) {
            Logger.w("Discover", "读取广播地址失败：" + e.message)
        }
        return list.distinctBy { it.hostAddress }
    }
}
