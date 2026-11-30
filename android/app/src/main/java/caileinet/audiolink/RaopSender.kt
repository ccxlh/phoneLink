package caileinet.audiolink

import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.util.concurrent.LinkedBlockingDeque
import java.util.concurrent.atomic.AtomicLong
import kotlin.random.Random

/**
 * AirPlay 音频推送（RAOP，AirPlay 1 社区逆向协议）：
 * RTSP ANNOUNCE/SETUP/RECORD 建会话，UDP 发 RTP L16/44100/2 明文 PCM，
 * 按协议应答 timing 与重传请求。
 * 只支持 AirPlay 1 接收端（shairport-sync、旧款 AirPort Express 等）；
 * 仅支持 AirPlay 2 的新设备会拒绝握手。
 */
class RaopSender(
    private val host: String,
    private val port: Int,
    private val onConnected: (Long) -> Unit,
    private val onDisconnected: (String) -> Unit,
) : AudioTransport {

    companion object {
        private const val SAMPLE_RATE = 44100
        private const val FRAMES_PER_PACKET = 352
        private const val BLOCK_BYTES = FRAMES_PER_PACKET * 2 * 2 // 1408
        private const val PERIOD_NS = 7_981_859L // 352 / 44100 秒
        private const val HISTORY_SIZE = 128
    }

    @Volatile private var running = false
    @Volatile private var disposed = false
    // 握手完成前不接收音频，避免握手期间灌满队列造成永久额外延迟
    @Volatile private var connected = false

    private val sessionIdNum = Random.nextInt(1, Int.MAX_VALUE).toLong()
    private val ssrc = Random.nextInt()
    private var rtpSeq = Random.nextInt(0, 65536)
    private var rtpTimestamp = Random.nextInt().toLong() and 0xFFFFFFFFL
    private var firstPacket = true

    private val audioQueue = LinkedBlockingDeque<ByteArray>(128) // 约 1 秒
    private val queueDrops = AtomicLong()
    private val silence = ByteArray(BLOCK_BYTES)

    // 握手线程赋值、stop() 线程读取，@Volatile 保证 ARM64 弱内存模型下可见，避免漏关 Socket
    @Volatile private var rtspSocket: Socket? = null
    private var rtspIn: BufferedInputStream? = null
    private var rtspOut: BufferedOutputStream? = null
    private val rtspLock = Any()
    private var cSeq = 0
    private var sessionHeader: String? = null

    @Volatile private var audioSocket: DatagramSocket? = null
    @Volatile private var controlSocket: DatagramSocket? = null
    @Volatile private var timingSocket: DatagramSocket? = null
    private var serverAudioPort = 0
    private var deviceAddress: InetAddress? = null

    private val historyLock = Any()
    private val history = object : LinkedHashMap<Int, ByteArray>(HISTORY_SIZE, 0.75f, false) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<Int, ByteArray>?): Boolean =
            size > HISTORY_SIZE
    }

    override fun start() {
        running = true
        Thread({ handshake() }, "dbao-raop-ctl").apply { isDaemon = true }.start()
    }

    private fun handshake() {
        try {
            val localIp = NetUtil.localIpv4() ?: run {
                onDisconnected("手机没有局域网 IP，请检查 Wi-Fi")
                return
            }
            deviceAddress = InetAddress.getByName(host)
            val sock = Socket()
            rtspSocket = sock // 先赋值再 connect，stop() 才能关闭它中断阻塞
            sock.connect(InetSocketAddress(host, port), 3000)
            sock.soTimeout = 5000
            rtspIn = BufferedInputStream(sock.getInputStream())
            rtspOut = BufferedOutputStream(sock.getOutputStream())
            Logger.i("Raop", "RTSP 已连接 $host:$port")
            if (!running) return

            if (rtsp("OPTIONS").first != 200) {
                onDisconnected("设备没有响应 OPTIONS")
                return
            }
            if (!running) return

            val sdp = "v=0\r\n" +
                    "o=iTunes $sessionIdNum 0 IN IP4 $localIp\r\n" +
                    "s=iTunes\r\n" +
                    "c=IN IP4 $host\r\n" +
                    "t=0 0\r\n" +
                    "m=audio 0 RTP/AVP 96\r\n" +
                    "a=rtpmap:96 L16/$SAMPLE_RATE/2\r\n" +
                    "a=fmtp:96 352 0 16 40 10 14 2 255 0 0 $SAMPLE_RATE\r\n"
            val announce = rtsp(
                "ANNOUNCE",
                mapOf("Content-Type" to "application/sdp"),
                sdp
            )
            if (announce.first != 200) {
                onDisconnected("设备拒绝了音频格式（可能仅支持 AirPlay 2）")
                return
            }

            audioSocket = DatagramSocket()
            controlSocket = DatagramSocket()
            timingSocket = DatagramSocket()
            val setup = rtsp(
                "SETUP",
                mapOf(
                    "Transport" to ("RTP/AVP/UDP;unicast;interleaved=0-1;mode=record;" +
                            "control_port=${controlSocket!!.localPort};timing_port=${timingSocket!!.localPort}")
                )
            )
            if (setup.first != 200) {
                onDisconnected("设备拒绝了会话建立（SETUP 失败）")
                return
            }
            val transport = setup.second["transport"] ?: ""
            serverAudioPort = Regex("server_port=(\\d+)").find(transport)?.groupValues?.get(1)?.toIntOrNull() ?: 0
            sessionHeader = setup.second["session"]?.substringBefore(';')
            if (serverAudioPort == 0) {
                onDisconnected("设备没有返回音频端口")
                return
            }
            Logger.i("Raop", "SETUP 完成 音频端口 $serverAudioPort 会话 $sessionHeader")

            val record = rtsp("RECORD", mapOf("Range" to "npt=0-"))
            if (record.first != 200) {
                onDisconnected("设备拒绝了开始播放（RECORD 失败）")
                return
            }
            if (!running) return

            // 握手期间采集线程可能已灌入音频，先清空再开放接收，避免起步积压
            audioQueue.clear()
            connected = true
            Thread({ timingLoop() }, "dbao-raop-timing").apply { isDaemon = true }.start()
            Thread({ controlLoop() }, "dbao-raop-control").apply { isDaemon = true }.start()
            Thread({ pacedSendLoop() }, "dbao-raop-pace").apply {
                isDaemon = true
                priority = Thread.MAX_PRIORITY
            }.start()
            Thread({ keepAliveLoop() }, "dbao-raop-ka").apply { isDaemon = true }.start()

            Logger.i("Raop", "会话已建立，开始推送")
            onConnected(0L)
        } catch (e: Exception) {
            // 主动取消（stop 关闭 Socket）引发的异常不算错误，不回调断线
            if (running) {
                Logger.e("Raop", "握手失败", e)
                onDisconnected("连接 AirPlay 设备失败：" + (e.message ?: ""))
            }
        }
    }

    /** 发 RTSP 请求并读应答；顺带应答设备主动发来的请求（如 SET_PARAMETER） */
    private fun rtsp(
        method: String,
        headers: Map<String, String> = emptyMap(),
        body: String? = null,
    ): Pair<Int, Map<String, String>> {
        synchronized(rtspLock) {
            val out = rtspOut ?: throw IllegalStateException("RTSP 未连接")
            val input = rtspIn ?: throw IllegalStateException("RTSP 未连接")
            val localIp = NetUtil.localIpv4() ?: "0.0.0.0"
            val sb = StringBuilder()
            sb.append("$method rtsp://$localIp/$sessionIdNum RTSP/1.0\r\n")
            sb.append("CSeq: ${++cSeq}\r\n")
            sb.append("User-Agent: PhoneAudioLink/1.0\r\n")
            sessionHeader?.let { sb.append("Session: $it\r\n") }
            for ((k, v) in headers) sb.append("$k: $v\r\n")
            if (body != null) sb.append("Content-Length: ${body.toByteArray(Charsets.ISO_8859_1).size}\r\n")
            sb.append("\r\n")
            if (body != null) sb.append(body)
            out.write(sb.toString().toByteArray(Charsets.ISO_8859_1))
            out.flush()

            while (true) {
                val statusLine = readLine(input) ?: throw IllegalStateException("RTSP 连接关闭")
                val respHeaders = LinkedHashMap<String, String>()
                while (true) {
                    val line = readLine(input) ?: break
                    if (line.isEmpty()) break
                    val idx = line.indexOf(':')
                    if (idx > 0) {
                        respHeaders[line.substring(0, idx).trim().lowercase()] =
                            line.substring(idx + 1).trim()
                    }
                }
                val contentLength = respHeaders["content-length"]?.toIntOrNull() ?: 0
                if (contentLength > 0) {
                    val buf = ByteArray(contentLength)
                    var read = 0
                    while (read < contentLength) {
                        val n = input.read(buf, read, contentLength - read)
                        if (n < 0) break
                        read += n
                    }
                }
                if (statusLine.startsWith("RTSP/")) {
                    val code = statusLine.split(' ').getOrNull(1)?.toIntOrNull() ?: 0
                    return code to respHeaders
                }
                // 设备主动发来的请求：读掉并回 200，继续等自己的应答
                val theirSeq = respHeaders["cseq"] ?: "0"
                val reply = "RTSP/1.0 200 OK\r\nCSeq: $theirSeq\r\n\r\n"
                out.write(reply.toByteArray(Charsets.ISO_8859_1))
                out.flush()
            }
        }
    }

    private fun readLine(input: BufferedInputStream): String? {
        val sb = StringBuilder()
        while (true) {
            val c = input.read()
            if (c < 0) return if (sb.isEmpty()) null else sb.toString()
            if (c == '\n'.code) return sb.toString().trimEnd('\r')
            sb.append(c.toChar())
        }
    }

    /** 采集线程调用：只入队，满了丢最旧 */
    override fun sendAudio(pcm: ByteArray, length: Int) {
        if (!running || disposed || !connected) return
        val chunk = ByteArray(BLOCK_BYTES)
        System.arraycopy(pcm, 0, chunk, 0, minOf(length, BLOCK_BYTES))
        while (!audioQueue.offerLast(chunk)) {
            if (audioQueue.pollFirst() == null) break
            queueDrops.incrementAndGet()
        }
    }

    private fun pacedSendLoop() {
        val addr = deviceAddress ?: return
        val sock = audioSocket ?: return
        var nextNs = System.nanoTime()
        var sent = 0L
        var lastReport = System.nanoTime()
        while (running) {
            nextNs += PERIOD_NS
            // parkNanos 休眠到节拍边界，替代忙等自旋，避免每包空转耗电；抖动由接收端缓冲吸收
            var remain = nextNs - System.nanoTime()
            while (remain > 0 && running) {
                java.util.concurrent.locks.LockSupport.parkNanos(remain)
                remain = nextNs - System.nanoTime()
            }
            if (!running) return
            if (System.nanoTime() - nextNs > 100_000_000L) nextNs = System.nanoTime()

            val chunk = audioQueue.pollFirst() ?: silence
            val packet = rtpPacket(chunk)
            try {
                sock.send(DatagramPacket(packet, packet.size, addr, serverAudioPort))
                sent++
            } catch (e: Exception) {
                if (running) {
                    Logger.w("Raop", "音频发送失败：${e.message}")
                    onDisconnected("音频发送失败，设备可能已断开")
                    return
                }
            }
            val now = System.nanoTime()
            if (now - lastReport >= 2_000_000_000L) {
                Logger.i("Raop", "发送 $sent 包/2s 队列 ${audioQueue.size}/128 丢旧块 ${queueDrops.get()}")
                sent = 0
                lastReport = now
            }
        }
    }

    private fun rtpPacket(pcm: ByteArray): ByteArray {
        val buf = ByteArray(12 + BLOCK_BYTES)
        buf[0] = 0x80.toByte()
        buf[1] = (if (firstPacket) 0xE0 else 0x60).toByte()
        firstPacket = false
        buf[2] = ((rtpSeq shr 8) and 0xFF).toByte()
        buf[3] = (rtpSeq and 0xFF).toByte()
        rtpSeq = (rtpSeq + 1) and 0xFFFF
        val ts = rtpTimestamp
        buf[4] = ((ts shr 24) and 0xFF).toByte()
        buf[5] = ((ts shr 16) and 0xFF).toByte()
        buf[6] = ((ts shr 8) and 0xFF).toByte()
        buf[7] = (ts and 0xFF).toByte()
        rtpTimestamp = (rtpTimestamp + FRAMES_PER_PACKET) and 0xFFFFFFFFL
        buf[8] = ((ssrc shr 24) and 0xFF).toByte()
        buf[9] = ((ssrc shr 16) and 0xFF).toByte()
        buf[10] = ((ssrc shr 8) and 0xFF).toByte()
        buf[11] = (ssrc and 0xFF).toByte()
        // L16 为大端：把采集的小端 PCM 逐样本字节交换
        var i = 0
        while (i < BLOCK_BYTES) {
            buf[12 + i] = pcm[i + 1]
            buf[13 + i] = pcm[i]
            i += 2
        }
        synchronized(historyLock) {
            history[buf[2].toInt() and 0xFF shl 8 or (buf[3].toInt() and 0xFF)] = buf
        }
        return buf
    }

    /** timing 通道：应答设备的时钟同步请求，否则部分接收端会停播 */
    private fun timingLoop() {
        val sock = timingSocket ?: return
        val buf = ByteArray(64)
        while (running) {
            val pkt = DatagramPacket(buf, buf.size)
            try {
                sock.receive(pkt)
            } catch (_: Exception) {
                if (running) continue else return
            }
            if (pkt.length < 32) continue
            val type = buf[1].toInt() and 0x7F
            if (type != 0x52) continue // 只处理 timing 请求
            val recvNtp = ntpNow()
            val resp = ByteArray(32)
            resp[0] = 0x80.toByte()
            resp[1] = 0xD3.toByte()
            resp[2] = 0
            resp[3] = 7
            // 回显请求里的发送时刻，再带上收到与发出时刻
            System.arraycopy(buf, 24, resp, 8, 8)
            putLongBe(resp, 16, recvNtp)
            putLongBe(resp, 24, ntpNow())
            try {
                sock.send(DatagramPacket(resp, resp.size, pkt.address, pkt.port))
            } catch (_: Exception) {
            }
        }
    }

    /** control 通道：应答重传请求，从最近 128 包历史里补发 */
    private fun controlLoop() {
        val sock = controlSocket ?: return
        val buf = ByteArray(64)
        while (running) {
            val pkt = DatagramPacket(buf, buf.size)
            try {
                sock.receive(pkt)
            } catch (_: Exception) {
                if (running) continue else return
            }
            if (pkt.length < 8) continue
            val type = buf[1].toInt() and 0x7F
            if (type != 0x54) continue // 重传请求
            val missed = ((buf[4].toInt() and 0xFF) shl 8) or (buf[5].toInt() and 0xFF)
            val count = ((buf[6].toInt() and 0xFF) shl 8) or (buf[7].toInt() and 0xFF)
            // 每个缺失序号单独发一个 0xD6 重传报文：4 字节头（含被重传包 seq）+ 完整原始 RTP 包。
            // 合并多包会超 UDP 上限，改写原包 seq/长度会让接收端无法识别。
            val toSend = ArrayList<ByteArray>()
            synchronized(historyLock) {
                for (n in 0 until minOf(count, 64)) {
                    val seq = (missed + n) and 0xFFFF
                    history[seq]?.let { toSend.add(it) }
                }
            }
            for (original in toSend) {
                val resp = ByteArray(4 + original.size)
                resp[0] = 0x80.toByte()
                resp[1] = 0xD6.toByte()
                resp[2] = original[2]
                resp[3] = original[3]
                System.arraycopy(original, 0, resp, 4, original.size)
                try {
                    sock.send(DatagramPacket(resp, resp.size, pkt.address, pkt.port))
                } catch (_: Exception) {
                }
            }
        }
    }

    private fun keepAliveLoop() {
        while (running) {
            Thread.sleep(10_000)
            if (!running) return
            try {
                if (rtsp("OPTIONS").first != 200) {
                    onDisconnected("AirPlay 设备没有响应保活")
                    return
                }
            } catch (e: Exception) {
                if (running) {
                    Logger.w("Raop", "保活失败：${e.message}")
                    onDisconnected("AirPlay 设备连接已断开")
                }
                return
            }
        }
    }

    private fun ntpNow(): Long {
        val ms = System.currentTimeMillis()
        val seconds = ms / 1000 + 2208988800L
        val fraction = (ms % 1000) * 0x100000000L / 1000
        return (seconds shl 32) or fraction
    }

    private fun putLongBe(buf: ByteArray, offset: Int, value: Long) {
        for (i in 0..7) buf[offset + i] = ((value shr (56 - i * 8)) and 0xFF).toByte()
    }

    override fun stop() {
        if (disposed) return
        disposed = true
        running = false
        connected = false
        Logger.i("Raop", "停止推送，丢旧块 ${queueDrops.get()}")
        Thread {
            // 直接关闭 Socket 唤醒阻塞中的握手/读取线程，避免 TEARDOWN 等待 rtspLock 数秒
            try { rtspSocket?.close() } catch (_: Exception) {}
            try { audioSocket?.close() } catch (_: Exception) {}
            try { controlSocket?.close() } catch (_: Exception) {}
            try { timingSocket?.close() } catch (_: Exception) {}
        }.start()
    }
}