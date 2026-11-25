package caileinet.audiolink

import android.os.SystemClock
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import kotlin.random.Random

/**
 * UDP 发送端：先握手，握手应答到达后才算连通。
 * 连通后由调用方静音；连续 3 秒收不到 PC 的任何包即判定断线。
 */
class UdpSender(
    private val host: String,
    private val port: Int,
    private val onConnected: () -> Unit,
    private val onDisconnected: (String) -> Unit,
) {
    private val socket = DatagramSocket()
    private val sessionId = Random.nextInt(1, Int.MAX_VALUE)
    private val lock = Any()

    @Volatile private var running = true
    @Volatile private var connected = false
    @Volatile private var lastRxMs = 0L
    @Volatile private var lastAudioSentMs = 0L
    @Volatile private var disposed = false

    private var seq = 0
    private var address: InetAddress? = null

    private val helloText =
        "${Protocol.SAMPLE_RATE},${Protocol.CHANNELS},${Protocol.BITS},1.0.0,${android.os.Build.MODEL}"

    fun start() {
        try {
            address = InetAddress.getByName(host)
        } catch (e: Exception) {
            onDisconnected("IP 地址无效：$host")
            return
        }
        Thread({ receiveLoop() }, "dbao-rx").apply { isDaemon = true }.start()
        Thread({ helloLoop() }, "dbao-hello").apply { isDaemon = true }.start()
        Thread({ keepAliveLoop() }, "dbao-ka").apply { isDaemon = true }.start()
        Thread({ watchdogLoop() }, "dbao-wd").apply { isDaemon = true }.start()
    }

    private fun nowUs() = SystemClock.elapsedRealtimeNanos() / 1000

    private fun sendRaw(bytes: ByteArray) {
        val addr = address ?: return
        try {
            synchronized(lock) {
                socket.send(DatagramPacket(bytes, bytes.size, addr, port))
            }
        } catch (_: Exception) {
        }
    }

    private fun helloLoop() {
        val hello = Protocol.build(
            Protocol.TYPE_HELLO, 0, nowUs(), sessionId,
            helloText.toByteArray(Charsets.UTF_8)
        )
        var attempts = 0
        while (running && !connected && attempts < 12) {
            sendRaw(hello)
            attempts++
            Thread.sleep(500)
        }
        if (running && !connected) {
            onDisconnected("PC 未响应，请检查 IP、防火墙与同一局域网")
        }
    }

    private fun receiveLoop() {
        val buffer = ByteArray(4096)
        while (running) {
            try {
                val packet = DatagramPacket(buffer, buffer.size)
                socket.receive(packet)
                val parsed = Protocol.parse(packet.data.copyOfRange(0, packet.length)) ?: continue
                if (parsed.sessionId != sessionId) continue
                when (parsed.type) {
                    Protocol.TYPE_HELLO_ACK -> {
                        if (!connected) {
                            connected = true
                            lastRxMs = SystemClock.elapsedRealtime()
                            onConnected()
                        } else {
                            lastRxMs = SystemClock.elapsedRealtime()
                        }
                    }
                    Protocol.TYPE_KEEPALIVE -> lastRxMs = SystemClock.elapsedRealtime()
                    Protocol.TYPE_BYE -> {
                        if (running) onDisconnected("PC 端已停止")
                    }
                    else -> {}
                }
            } catch (e: Exception) {
                if (!running) return
                Thread.sleep(50)
            }
        }
    }

    private fun keepAliveLoop() {
        val ka = Protocol.build(Protocol.TYPE_KEEPALIVE, 0, nowUs(), sessionId)
        while (running) {
            Thread.sleep(200)
            if (!connected) continue
            val now = SystemClock.elapsedRealtime()
            if (now - lastAudioSentMs >= 500) {
                sendRaw(ka)
            }
        }
    }

    private fun watchdogLoop() {
        while (running) {
            Thread.sleep(200)
            if (!connected) continue
            val now = SystemClock.elapsedRealtime()
            if (now - lastRxMs > 3000) {
                connected = false
                onDisconnected("连接超时，3 秒未收到 PC 数据")
                return
            }
        }
    }

    /** 仅在连通后发送音频；未连通时丢弃，避免把数据灌给未知对端。 */
    fun sendAudio(pcm: ByteArray, length: Int) {
        if (!connected || disposed) return
        val payload = if (length == pcm.size) pcm else pcm.copyOfRange(0, length)
        val bytes = Protocol.build(Protocol.TYPE_AUDIO, seq, nowUs(), sessionId, payload)
        seq++
        lastAudioSentMs = SystemClock.elapsedRealtime()
        sendRaw(bytes)
    }

    fun stop() {
        if (disposed) return
        disposed = true
        running = false
        if (connected) {
            sendRaw(Protocol.build(Protocol.TYPE_BYE, 0, nowUs(), sessionId))
        }
        connected = false
        try {
            socket.close()
        } catch (_: Exception) {
        }
    }
}
