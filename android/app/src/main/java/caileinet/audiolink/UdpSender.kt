package caileinet.audiolink

import android.os.SystemClock
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.util.concurrent.LinkedBlockingDeque
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.locks.LockSupport
import kotlin.random.Random

/**
 * UDP 发送端：先握手，握手应答到达后才算连通。
 * 应答里带 PC 墙钟，用于算两端时钟差；连续 3 秒收不到 PC 任何包即判定断线。
 */
class UdpSender(
    private val host: String,
    private val port: Int,
    private val onConnected: (pcClockMs: Long) -> Unit,
    private val onDisconnected: (String) -> Unit,
) : AudioTransport {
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
    private var sentPackets = 0L
    private var sendErrors = 0L

    /** 采集线程与发送线程解耦：采集块先入队，发送线程按 5 ms 节拍均匀出包 */
    private val audioQueue = LinkedBlockingDeque<ByteArray>(120) // 120 × 5 ms = 600 ms
    private val queueDrops = AtomicLong()

    private val helloText = buildString {
        append(Protocol.SAMPLE_RATE).append(',')
        append(Protocol.CHANNELS).append(',')
        append(Protocol.BITS).append(",1.0.0,")
        append(android.os.Build.MODEL).append(',')
        append(System.currentTimeMillis())
    }

    override fun start() {
        try {
            address = InetAddress.getByName(host)
        } catch (e: Exception) {
            Logger.e("Udp", "IP 解析失败 $host", e)
            onDisconnected("IP 地址无效：$host")
            return
        }
        Logger.i("Udp", "开始发送 目标=$host:$port 会话=$sessionId")
        Thread({ receiveLoop() }, "dbao-rx").apply { isDaemon = true }.start()
        Thread({ helloLoop() }, "dbao-hello").apply { isDaemon = true }.start()
        Thread({ keepAliveLoop() }, "dbao-ka").apply { isDaemon = true }.start()
        Thread({ watchdogLoop() }, "dbao-wd").apply { isDaemon = true }.start()
        Thread({ pacedSendLoop() }, "dbao-pace").apply { isDaemon = true; priority = Thread.MAX_PRIORITY }.start()
    }

    private fun nowUs() = SystemClock.elapsedRealtimeNanos() / 1000

    private fun sendRaw(bytes: ByteArray): Boolean {
        val addr = address ?: return false
        return try {
            synchronized(lock) {
                socket.send(DatagramPacket(bytes, bytes.size, addr, port))
            }
            sentPackets++
            true
        } catch (e: Exception) {
            sendErrors++
            if (sendErrors == 1L || sendErrors % 100 == 0L) {
                Logger.w("Udp", "发送失败 $sendErrors 次：${e.javaClass.simpleName} ${e.message}")
            }
            false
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
            if (attempts == 1 || attempts % 4 == 0) {
                Logger.i("Udp", "发送握手，第 $attempts 次")
            }
            Thread.sleep(500)
        }
        if (running && !connected) {
            Logger.w("Udp", "握手超时，PC 未响应")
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
                        val first = !connected
                        connected = true
                        lastRxMs = SystemClock.elapsedRealtime()
                        if (first) {
                            val parts = parsed.payloadText.split(',')
                            val pcClock = parts.getOrNull(1)?.toLongOrNull() ?: 0L
                            Logger.i("Udp", "收到握手应答：${parsed.payloadText}")
                            onConnected(pcClock)
                        }
                    }
                    Protocol.TYPE_KEEPALIVE -> lastRxMs = SystemClock.elapsedRealtime()
                    Protocol.TYPE_BYE -> {
                        Logger.w("Udp", "PC 发来结束包")
                        if (running) onDisconnected("PC 端已停止")
                    }
                    else -> {}
                }
            } catch (e: Exception) {
                if (!running) return
                Logger.w("Udp", "接收异常：${e.javaClass.simpleName} ${e.message}")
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
                Logger.w("Udp", "3 秒未收到 PC 数据，判定断线。已发 ${sentPackets} 包，失败 ${sendErrors} 次")
                onDisconnected("连接超时，3 秒未收到 PC 数据")
                return
            }
        }
    }

    /** 采集线程调用：只是入队，不做任何阻塞或发送 */
    override fun sendAudio(pcm: ByteArray, length: Int) {
        if (!connected || disposed) return
        val chunk = if (length == pcm.size) pcm.copyOf() else pcm.copyOfRange(0, length)
        while (!audioQueue.offerLast(chunk)) {
            // 队列满说明发送线程落后，丢最旧一块，保证端到端延迟不增长
            if (audioQueue.pollFirst() == null) break
            queueDrops.incrementAndGet()
        }
    }

    private fun pacedSendLoop() {
        val periodNs = 5_000_000L
        var nextNs = System.nanoTime()
        var lastReportNs = nextNs
        var sentInWindow = 0L
        var maxDepth = 0
        var lateNs = 0L
        while (running) {
            nextNs += periodNs
            // 用 parkNanos 休眠到节拍边界，替代忙等自旋，避免每包空转烧 CPU/耗电；
            // 亚毫秒级抖动由 PC 端抖动缓冲吸收。
            var remain = nextNs - System.nanoTime()
            while (remain > 0) {
                LockSupport.parkNanos(remain)
                remain = nextNs - System.nanoTime()
            }
            val behind = System.nanoTime() - nextNs
            if (behind > 100_000_000L) {
                // 落后超过 100 ms（线程被长阻塞），重置节拍，避免连续补发
                nextNs = System.nanoTime()
            } else if (behind > lateNs) {
                lateNs = behind
            }

            val chunk = audioQueue.pollFirst()
            if (chunk != null) {
                val bytes = Protocol.build(Protocol.TYPE_AUDIO, seq, nowUs(), sessionId, chunk)
                seq++
                lastAudioSentMs = SystemClock.elapsedRealtime()
                sendRaw(bytes)
                sentInWindow++
            }

            val depth = audioQueue.size
            if (depth > maxDepth) maxDepth = depth

            val nowNs = System.nanoTime()
            if (nowNs - lastReportNs >= 2_000_000_000L) {
                Logger.i(
                    "Pace",
                    "队列 ${maxDepth}/120 丢旧块 ${queueDrops.get()} 发送 ${sentInWindow} 包/2s 最大节拍延迟 ${lateNs / 1_000_000}ms"
                )
                maxDepth = 0
                sentInWindow = 0
                lateNs = 0
                lastReportNs = nowNs
            }
        }
    }

    override fun stop() {
        if (disposed) return
        disposed = true
        running = false
        Logger.i("Udp", "停止发送。累计发 ${sentPackets} 包，失败 ${sendErrors} 次，音频包 ${seq} 个")
        val wasConnected = connected
        connected = false
        if (wasConnected) {
            val bye = Protocol.build(Protocol.TYPE_BYE, 0, nowUs(), sessionId)
            // 停止包不能在主线程发送，否则 NetworkOnMainThreadException
            Thread {
                try {
                    sendRaw(bye)
                } catch (_: Exception) {
                }
                try {
                    socket.close()
                } catch (_: Exception) {
                }
            }.start()
        } else {
            try {
                socket.close()
            } catch (_: Exception) {
            }
        }
    }
}
