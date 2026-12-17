package caileinet.audiolink

import android.os.SystemClock
import com.dd.plist.BinaryPropertyListWriter
import com.dd.plist.NSArray
import com.dd.plist.NSData
import com.dd.plist.NSDictionary
import com.dd.plist.NSNumber
import com.dd.plist.NSString
import com.dd.plist.PropertyListParser
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.util.UUID
import java.util.concurrent.LinkedBlockingDeque
import java.util.concurrent.atomic.AtomicLong
import javax.crypto.AEADBadTagException
import kotlin.random.Random

/**
 * AirPlay 2 音频推送（实时音频，社区逆向协议，流程对齐 owntone/cliairplay）：
 * 1. RTSP over TCP：OPTIONS → GET /info → /pair-setup（HomeKit transient 配对，SRP6a，PIN 3939）
 * 2. 配对成功后控制通道切换为 ChaCha20-Poly1305 加密（HAP 帧格式，SRP 会话密钥）；
 *    transient 模式不做 pair-verify，音频密钥取 SRP 会话密钥前 32 字节
 * 3. SETUP（会话，二进制 plist，NTP 计时）→ SETUP（流，ALAC/44100/16/2，type 96 实时）
 * 4. RECORD → 音量 → UDP 推送加密 RTP（ALAC 未压缩帧）+ NTP sync + timing/重传应答
 *
 * 仅支持允许「所有人/同一网络」临时配对的接收端；强制 MFi/FairPlay 或要求 PIN 的设备会失败。
 */
class AirPlay2Sender(
    private val host: String,
    private val port: Int,
    private val onConnected: (Long) -> Unit,
    private val onDisconnected: (String) -> Unit,
    /** 接收端经事件通道下发的媒体命令（paus/play/dvlc）；上层据此触发静默重连恢复出声。默认不处理。 */
    private val onMediaCommand: ((String) -> Unit)? = null,
) : AudioTransport {

    companion object {
        private const val SAMPLE_RATE = 44100
        private const val FRAMES_PER_PACKET = 352
        private const val BLOCK_BYTES = FRAMES_PER_PACKET * 2 * 2 // 1408
        private const val PERIOD_NS = 7_981_859L // 352 / 44100 秒
        private const val HISTORY_SIZE = 1000
        private const val LATENCY_SAMPLES = 11025 // 250ms，与 SETUP 的 latencyMin 一致
        private const val NTP_EPOCH_DELTA = 2208988800L
    }

    @Volatile private var running = false
    @Volatile private var disposed = false
    // 握手完成前不接收音频，避免采集线程在握手期间灌满队列造成永久额外延迟
    @Volatile private var connected = false

    // 会话 ID 必须落在 32 位内：部分接收端（如小米）按 uint32 解析 URL 里的会话号，
    // 超长会导致 SETUP 被静默丢弃（owntone 亦用 uint32）。
    private val sessionIdNum = Random.nextInt(1, Int.MAX_VALUE).toLong()
    // streamConnectionID 用完整 64 位（cidermill/pyatv 均按 u64 编码），部分接收端按 64 位解析
    private val streamConnId = Random.nextLong(1, Long.MAX_VALUE)
    private val sessionUUID = UUID.randomUUID().toString().uppercase()
    private val streamConnectionID = sessionIdNum
    private val deviceIDColon = run {
        val b = Random.nextBytes(6)
        b.joinToString(":") { "%02X".format(it) }
    }
    private val activeRemote = Random.nextInt(1, Int.MAX_VALUE).toString()
    private val clientInstance = "%016X".format(Random.nextLong(0, Long.MAX_VALUE))

    private val ssrc = Random.nextInt()
    private var rtpSeq = Random.nextInt(0, 65536)
    private val rtpPos = AtomicLong(Random.nextInt().toLong() and 0xFFFFFFFFL)
    private var firstPacket = true
    // 音频加密 nonce 用独立 64 位单调计数器，避免 16 位 seq 约 8.7 分钟回绕后 nonce 复用
    private var audioNonce = 0L

    private val audioQueue = LinkedBlockingDeque<ByteArray>(128)
    private val queueDrops = AtomicLong()
    private val silence = ByteArray(BLOCK_BYTES)

    // 握手线程赋值、stop() 线程读取，@Volatile 保证 ARM64 弱内存模型下可见，避免漏关 Socket
    @Volatile private var rtspSocket: Socket? = null
    private var plainIn: BufferedInputStream? = null
    private var plainOut: BufferedOutputStream? = null
    @Volatile private var hap: HapChannel? = null
    private val rtspLock = Any()
    private var cSeq = 0
    private var localIp = "0.0.0.0"

    /** pair-verify 后的 X25519 共享密钥（32 字节），同时用于音频加密 */
    private var sharedSecret = ByteArray(32)

    @Volatile private var audioSocket: DatagramSocket? = null
    @Volatile private var controlSocket: DatagramSocket? = null
    @Volatile private var timingSocket: DatagramSocket? = null
    private var serverDataPort = 0
    private var serverControlPort = 0
    private var deviceAddress: InetAddress? = null
    // 会话 SETUP 应答里设备指定的事件端口与计时端口
    private var deviceTimingPort = 0
    @Volatile private var timingOffset = 0L
    @Volatile private var eventSocket: Socket? = null
    private var eventChannel: HapChannel? = null

    private val historyLock = Any()
    private val history = object : LinkedHashMap<Int, ByteArray>(HISTORY_SIZE, 0.75f, false) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<Int, ByteArray>?): Boolean =
            size > HISTORY_SIZE
    }

    override fun start() {
        running = true
        Thread({ handshake() }, "dbao-ap2-ctl").apply { isDaemon = true }.start()
    }

    // ------------------------------ 握手 ------------------------------

    private fun handshake() {
        try {
            localIp = NetUtil.localIpv4() ?: run {
                onDisconnected("手机没有局域网 IP，请检查 Wi-Fi")
                return
            }
            deviceAddress = InetAddress.getByName(host)
            val sock = Socket()
            rtspSocket = sock // 先赋值再 connect，stop() 才能关闭它中断连接/读取阻塞
            sock.connect(InetSocketAddress(host, port), 4000)
            sock.soTimeout = 10000
            plainIn = BufferedInputStream(sock.getInputStream())
            plainOut = BufferedOutputStream(sock.getOutputStream())
            Logger.i("AP2", "RTSP 已连接 $host:$port")
            if (!running) return

            if (rtsp("OPTIONS").first != 200) {
                onDisconnected("设备没有响应 OPTIONS")
                return
            }
            if (!running) return

            // ---- GET /info（部分设备要求先取信息再配对；失败不致命）----
            try {
                val info = rtsp("GET", "/info", mapOf("Accept" to "application/x-apple-binary-plist"))
                Logger.i("AP2", "GET /info 代码 ${info.first}")
                try {
                    val d = com.dd.plist.PropertyListParser.parse(info.third) as com.dd.plist.NSDictionary
                    Logger.i("AP2", "/info 全量：${d.getHashMap()}")
                    val af = d.objectForKey("supportedAudioFormatsExtended") as? com.dd.plist.NSDictionary
                    if (af != null) {
                        val arr = af.objectForKey("audioStream") as? com.dd.plist.NSArray
                        if (arr != null) {
                            for (i in 0 until arr.count()) {
                                val el = arr.objectAtIndex(i)
                                if (el is com.dd.plist.NSDictionary) Logger.i("AP2", "/info audioStream[$i]：${el.getHashMap()}")
                                else Logger.i("AP2", "/info audioStream[$i]：$el")
                            }
                        }
                    }
                } catch (e: Exception) {
                    Logger.w("AP2", "/info 解析失败：${e.message}")
                }
            } catch (e: Exception) {
                Logger.w("AP2", "GET /info 失败（忽略）：${e.message}")
            }

            // ---- transient pair-setup（明文阶段）----
            // X-Apple-HKP:4 声明 transient 配对，缺这个头部分接收端（如小米）会直接拒绝
            val hkp = mapOf("X-Apple-HKP" to "4")
            val srp = HapCrypto.SrpClient()
            val m1 = HapCrypto.tlvEncode(
                6 to byteArrayOf(1),   // state M1
                0 to byteArrayOf(0),   // method PairSetup
                19 to byteArrayOf(0x10) // flags Transient
            )
            val r1 = rtsp("POST", "/pair-setup", hkp, m1, "application/octet-stream")
            if (r1.first != 200) {
                Logger.w("AP2", "pair-setup M1 被拒：代码 ${r1.first} 头 ${r1.second} 体 ${r1.third.take(64).joinToString("") { "%02x".format(it) }}")
                onDisconnected("设备拒绝配对（代码 ${r1.first}，可能要求 PIN 或苹果认证）")
                return
            }
            val t2 = HapCrypto.tlvDecode(r1.third)
            if (t2.containsKey(7)) {
                onDisconnected("设备返回配对错误（可能已配对数上限或需要 PIN）")
                return
            }
            val salt = t2[2] ?: throw IllegalStateException("配对 M2 缺少 salt")
            val pubB = t2[3] ?: throw IllegalStateException("配对 M2 缺少公钥")
            val pubA = srp.startAuth()
            val proofM1 = srp.processChallenge(salt, pubB)
            val m3 = HapCrypto.tlvEncode(
                6 to byteArrayOf(3),
                3 to pubA,
                4 to proofM1
            )
            val r2 = rtsp("POST", "/pair-setup", hkp, m3, "application/octet-stream")
            if (r2.first != 200) {
                Logger.w("AP2", "pair-setup M3 被拒：代码 ${r2.first} 头 ${r2.second}")
                onDisconnected("配对验证失败（代码 ${r2.first}）")
                return
            }
            val t4 = HapCrypto.tlvDecode(r2.third)
            val serverProof = t4[4] ?: throw IllegalStateException("配对 M4 缺少证明")
            if (!srp.verifySession(serverProof)) {
                onDisconnected("配对证明校验失败")
                return
            }
            val shared64 = srp.sessionKey

            // ---- 控制通道加密（SRP 会话密钥）----
            // transient 模式不做 pair-verify：控制通道直接用 SRP 会话密钥加密，
            // 音频密钥取 SRP 会话密钥前 32 字节（与 owntone/ap2-receiver 一致；
            // 小米 Sound 2 Pro 对 /pair-verify 返回 400，证实它只走 transient 两步）。
            val channel = HapChannel(plainIn!!, plainOut!!)
            channel.rekey(shared64)
            hap = channel
            sharedSecret = shared64.copyOf(32)
            Logger.i("AP2", "transient 配对完成，控制通道已加密")
            if (!running) return

            // ---- 本地 UDP 服务 ----
            audioSocket = DatagramSocket()
            controlSocket = DatagramSocket()
            timingSocket = DatagramSocket()

            // ---- SETUP 会话（字段对齐 pyatv/iOS，部分接收端需完整设备信息才接受流 SETUP）----
            val sessionPlist = NSDictionary().apply {
                put("deviceID", NSString(deviceIDColon))
                put("sessionUUID", NSString(sessionUUID))
                put("timingPort", NSNumber(timingSocket!!.localPort))
                put("timingProtocol", NSString("NTP"))
                put("isMultiSelectAirPlay", NSNumber(true))
                put("groupContainsGroupLeader", NSNumber(false))
                put("macAddress", NSString(deviceIDColon))
                put("model", NSString("iPhone14,3"))
                put("name", NSString("PhoneAudioLink"))
                put("osBuildVersion", NSString("20F66"))
                put("osName", NSString("iPhone OS"))
                put("osVersion", NSString("16.5"))
                put("senderSupportsRelay", NSNumber(false))
                put("sourceVersion", NSString("690.7.1"))
                put("statsCollectionEnabled", NSNumber(false))
            }
            val setupSession = rtsp(
                "SETUP", body = plistBytes(sessionPlist),
                contentType = "application/x-apple-binary-plist"
            )
            Logger.i("AP2", "会话 SETUP 应答 头=${setupSession.second} 体长=${setupSession.third.size} 体hex=${setupSession.third.joinToString("") { "%02x".format(it) }}")
            if (setupSession.first != 200) {
                onDisconnected("会话 SETUP 失败（代码 ${setupSession.first}）")
                return
            }
            // 解析设备返回的事件端口 / 计时端口
            val sessRoot = try {
                PropertyListParser.parse(setupSession.third) as? NSDictionary
            } catch (e: Exception) {
                null
            }
            val eventPort = (sessRoot?.objectForKey("eventPort") as? NSNumber)?.intValue() ?: 0
            deviceTimingPort = (sessRoot?.objectForKey("timingPort") as? NSNumber)?.intValue() ?: 0
            Logger.i("AP2", "会话 SETUP 完成 eventPort=$eventPort timingPort=$deviceTimingPort")
            // AirPlay 2 要求事件通道（TCP）必须先建立，否则设备不再应答后续 SETUP
            if (eventPort > 0) {
                openEventChannel(eventPort, shared64)
            }
            // 计时通道尽早启动：部分接收端需先收到计时请求才应答流 SETUP
            Thread({ timingLoop() }, "dbao-ap2-timing").apply { isDaemon = true }.start()

            // ---- SETUP 流（iOS 顺序：会话 SETUP → 流 SETUP → RECORD）----
            val setupStream = rtsp(
                "SETUP", path = "/streams/1", body = streamSetupBody(),
                contentType = "application/x-apple-binary-plist"
            )
            if (setupStream.first != 200) {
                Logger.w("AP2", "流 SETUP 应答 头=${setupStream.second} 体hex=${setupStream.third.joinToString("") { "%02x".format(it) }}")
                onDisconnected("流 SETUP 失败（代码 ${setupStream.first}）")
                return
            }
            val respRoot = try {
                PropertyListParser.parse(setupStream.third) as? NSDictionary
            } catch (e: Exception) {
                null
            }
            val respStream = (respRoot?.objectForKey("streams") as? NSArray)
                ?.array?.firstOrNull() as? NSDictionary
            serverDataPort = (respStream?.objectForKey("dataPort") as? NSNumber)?.intValue() ?: 0
            serverControlPort = (respStream?.objectForKey("controlPort") as? NSNumber)?.intValue() ?: 0
            if (serverDataPort == 0 || serverControlPort == 0) {
                onDisconnected("设备没有返回音频/控制端口")
                return
            }
            Logger.i("AP2", "流 SETUP 完成 数据端口 $serverDataPort 控制端口 $serverControlPort")

            // ---- RECORD ----
            val pos = rtpPos.get()
            val record = rtsp(
                "RECORD",
                headers = mapOf("RTP-Info" to "seq=$rtpSeq;rtptime=$pos")
            )
            if (record.first != 200) {
                onDisconnected("设备拒绝开始播放（RECORD 失败 ${record.first}）")
                return
            }
            Logger.i("AP2", "RECORD 完成")
            if (!running) return

            // ---- SETPEERS（告知对端地址列表，单接收端也需发送）----
            try {
                val peers = NSArray(NSString(host), NSString(localIp))
                val peersBody = ByteArrayOutputStream().also { BinaryPropertyListWriter.write(peers, it) }.toByteArray()
                val sp = rtsp("SETPEERS", body = peersBody, contentType = "/peer-list-changed")
                Logger.i("AP2", "SETPEERS 代码 ${sp.first}")
            } catch (e: Exception) {
                Logger.w("AP2", "SETPEERS 失败（忽略）：${e.message}")
            }

            // ---- 音量 ----
            // 默认 60%，与 CaptureService.percentToDb(60)=-24dB 一致，改默认值时两处同步
            try {
                rtsp(
                    "SET_PARAMETER",
                    body = "volume: -24.0\r\n".toByteArray(Charsets.US_ASCII),
                    contentType = "text/parameters"
                )
            } catch (e: Exception) {
                Logger.w("AP2", "设置音量失败（忽略）：${e.message}")
            }

            // ---- 启动各循环 ----
            // 握手期间可能已被 stop()，开放接收前再检一次，避免停止后仍启动推流
            if (!running) return
            // 握手期间采集线程可能已灌入音频，先清空再开放接收，避免起步积压数百毫秒
            audioQueue.clear()
            connected = true
            sendSync(true)
            Thread({ controlLoop() }, "dbao-ap2-control").apply { isDaemon = true }.start()
            Thread({ pacedSendLoop() }, "dbao-ap2-pace").apply {
                isDaemon = true
                priority = Thread.MAX_PRIORITY
            }.start()
            Thread({ syncLoop() }, "dbao-ap2-sync").apply { isDaemon = true }.start()
            Thread({ keepAliveLoop() }, "dbao-ap2-ka").apply { isDaemon = true }.start()

            Logger.i("AP2", "会话已建立，开始推送")
            onConnected(0L)
        } catch (e: Exception) {
            // 主动取消（stop 关闭 Socket）引发的异常不算错误，不回调断线
            if (running) {
                Logger.e("AP2", "握手失败", e)
                onDisconnected("连接 AirPlay 2 设备失败：" + (e.message ?: ""))
            }
        }
    }

    private fun plistBytes(root: NSDictionary): ByteArray {
        val bos = ByteArrayOutputStream()
        BinaryPropertyListWriter.write(root, bos)
        return bos.toByteArray()
    }

    // ------------------------------ RTSP（明文 / HAP 加密） ------------------------------

    /** 调整接收端音量（分贝，-144 静音..0 最大）。须在后台线程调用；返回设备是否接受。 */
    fun setVolumeDb(db: Double): Boolean {
        if (!running || !connected) return false
        return try {
            val body = String.format(java.util.Locale.US, "volume: %.1f\r\n", db)
            val r = rtsp("SET_PARAMETER", body = body.toByteArray(Charsets.US_ASCII), contentType = "text/parameters")
            Logger.i("AP2", "音量设置 ${db}dB 应答 ${r.first}")
            r.first in 200..299
        } catch (e: Exception) {
            Logger.w("AP2", "音量设置失败：${e.message}")
            false
        }
    }

    /** 流 SETUP 请求体。 */
    private fun streamSetupBody(): ByteArray {
        val stream = NSDictionary().apply {
            put("audioFormat", NSNumber(0x40000)) // ALAC/44100/16/2
            put("audioMode", NSString("default"))
            put("controlPort", NSNumber(controlSocket!!.localPort))
            put("ct", NSNumber(2))                // 2 = ALAC
            put("isMedia", NSNumber(true))
            put("latencyMax", NSNumber(88200))
            put("latencyMin", NSNumber(LATENCY_SAMPLES))
            put("shk", NSData(sharedSecret))
            put("spf", NSNumber(FRAMES_PER_PACKET))
            put("sr", NSNumber(SAMPLE_RATE))
            put("type", NSNumber(96))             // 96 = 实时音频
            put("supportsDynamicStreamID", NSNumber(false))
            put("streamConnectionID", NSNumber(streamConnId))
        }
        return plistBytes(NSDictionary().apply { put("streams", NSArray(stream)) })
    }

    private fun rtsp(
        method: String,
        path: String = "",
        headers: Map<String, String> = emptyMap(),
        body: ByteArray? = null,
        contentType: String? = null,
    ): Triple<Int, Map<String, String>, ByteArray> {
        synchronized(rtspLock) {
            val sb = StringBuilder()
            sb.append("$method rtsp://$localIp/$sessionIdNum$path RTSP/1.0\r\n")
            Logger.i("AP2", "RTSP 请求行 $method rtsp://$localIp/$sessionIdNum$path")
            sb.append("CSeq: ${++cSeq}\r\n")
            sb.append("User-Agent: AirPlay/550.10\r\n")
            sb.append("X-Apple-ProtocolVersion: 1\r\n")
            sb.append("X-Apple-Session-ID: ${sessionUUID.lowercase()}\r\n")
            sb.append("X-Apple-StreamID: 1\r\n")
            sb.append("X-Apple-Client-Name: PhoneAudioLink\r\n")
            sb.append("Client-Instance: $clientInstance\r\n")
            sb.append("DACP-ID: $clientInstance\r\n")
            sb.append("Active-Remote: $activeRemote\r\n")
            if (contentType != null) sb.append("Content-Type: $contentType\r\n")
            for ((k, v) in headers) sb.append("$k: $v\r\n")
            if (body != null) sb.append("Content-Length: ${body.size}\r\n")
            sb.append("\r\n")
            val head = sb.toString().toByteArray(Charsets.ISO_8859_1)
            val req = if (body != null) head + body else head

            val h = hap
            if (h != null) {
                h.write(req)
            } else {
                val out = plainOut ?: throw IllegalStateException("RTSP 未连接")
                out.write(req)
                out.flush()
            }

            while (true) {
                val statusLine = readLine() ?: throw IllegalStateException("RTSP 连接关闭")
                val respHeaders = LinkedHashMap<String, String>()
                while (true) {
                    val line = readLine() ?: break
                    if (line.isEmpty()) break
                    val idx = line.indexOf(':')
                    if (idx > 0) {
                        respHeaders[line.substring(0, idx).trim().lowercase()] = line.substring(idx + 1).trim()
                    }
                }
                val contentLength = respHeaders["content-length"]?.toIntOrNull() ?: 0
                val respBody = if (contentLength > 0) readFully(contentLength) else ByteArray(0)
                if (statusLine.startsWith("RTSP/")) {
                    val code = statusLine.split(' ').getOrNull(1)?.toIntOrNull() ?: 0
                    return Triple(code, respHeaders, respBody)
                }
                // 设备主动发来的请求：读掉并回 200，继续等自己的应答
                val theirSeq = respHeaders["cseq"] ?: "0"
                val reply = "RTSP/1.0 200 OK\r\nCSeq: $theirSeq\r\n\r\n".toByteArray(Charsets.ISO_8859_1)
                val hh = hap
                if (hh != null) hh.write(reply) else {
                    plainOut?.write(reply)
                    plainOut?.flush()
                }
            }
        }
    }

    private fun readLine(): String? {
        val sb = StringBuilder()
        while (true) {
            val c = hap?.readByte() ?: plainIn?.read() ?: return null
            if (c < 0) return if (sb.isEmpty()) null else sb.toString()
            if (c == '\n'.code) return sb.toString().trimEnd('\r')
            sb.append(c.toChar())
        }
    }

    private fun readFully(len: Int): ByteArray {
        val buf = ByteArray(len)
        var read = 0
        while (read < len) {
            val n = hap?.read(buf, read, len - read) ?: plainIn?.read(buf, read, len - read) ?: -1
            if (n < 0) break
            read += n
        }
        return buf
    }

    // ------------------------------ 音频发送 ------------------------------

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
            val packet = try {
                encryptPacket(rtpPacket(chunk))
            } catch (e: Exception) {
                Logger.e("AP2", "音频加密失败", e)
                onDisconnected("音频加密失败")
                return
            }
            try {
                sock.send(DatagramPacket(packet, packet.size, addr, serverDataPort))
                sent++
            } catch (e: Exception) {
                if (running) {
                    Logger.w("AP2", "音频发送失败：${e.message}")
                    onDisconnected("音频发送失败，设备可能已断开")
                    return
                }
            }
            val now = System.nanoTime()
            if (now - lastReport >= 2_000_000_000L) {
                Logger.i("AP2", "发送 $sent 包/2s 队列 ${audioQueue.size}/128 丢旧块 ${queueDrops.get()}")
                sent = 0
                lastReport = now
            }
        }
    }

    /** 12 字节 RTP 头（PT 96，首包带 marker）+ ALAC 未压缩帧 */
    private fun rtpPacket(pcm: ByteArray): ByteArray {
        val alac = AlacEncoder.encodeStereo16(pcm, FRAMES_PER_PACKET)
        val buf = ByteArray(12 + alac.size)
        buf[0] = 0x80.toByte()
        buf[1] = (if (firstPacket) 0xE0 else 0x60).toByte()
        firstPacket = false
        buf[2] = ((rtpSeq shr 8) and 0xFF).toByte()
        buf[3] = (rtpSeq and 0xFF).toByte()
        val ts = rtpPos.get()
        buf[4] = ((ts shr 24) and 0xFF).toByte()
        buf[5] = ((ts shr 16) and 0xFF).toByte()
        buf[6] = ((ts shr 8) and 0xFF).toByte()
        buf[7] = (ts and 0xFF).toByte()
        buf[8] = ((ssrc shr 24) and 0xFF).toByte()
        buf[9] = ((ssrc shr 16) and 0xFF).toByte()
        buf[10] = ((ssrc shr 8) and 0xFF).toByte()
        buf[11] = (ssrc and 0xFF).toByte()
        System.arraycopy(alac, 0, buf, 12, alac.size)
        rtpSeq = (rtpSeq + 1) and 0xFFFF
        rtpPos.set((ts + FRAMES_PER_PACKET) and 0xFFFFFFFFL)
        return buf
    }

    /**
     * AP2 音频加密：RTP 头不加密；载荷 ChaCha20-Poly1305，
     * nonce = 4 字节 0 + 8 字节小端 64 位单调计数器，AAD = 头部的 timestamp+SSRC（8 字节）。
     * 包尾追加 16 字节 tag 后再追加 nonce 的后 8 字节（与 owntone 一致），接收端读包尾还原 nonce。
     * 用 64 位计数器而非 16 位 seq，杜绝长时间播放后 nonce 回绕复用。
     */
    private fun encryptPacket(rtp: ByteArray): ByteArray {
        val seq = ((rtp[2].toInt() and 0xFF) shl 8) or (rtp[3].toInt() and 0xFF)
        val nonce = HapCrypto.counterNonce(audioNonce++)
        val aad = rtp.copyOfRange(4, 12)
        val enc = HapCrypto.chachaEncrypt(sharedSecret, nonce, aad, rtp.copyOfRange(12, rtp.size))
        val out = ByteArray(12 + enc.size + 8)
        System.arraycopy(rtp, 0, out, 0, 12)
        System.arraycopy(enc, 0, out, 12, enc.size)
        System.arraycopy(nonce, 4, out, 12 + enc.size, 8)
        synchronized(historyLock) { history[seq] = out }
        return out
    }

    // ------------------------------ sync / timing / 重传 / 保活 ------------------------------

    private fun syncLoop() {
        while (running) {
            try {
                Thread.sleep(1000)
            } catch (_: InterruptedException) {
                return
            }
            if (!running) return
            sendSync(false)
        }
    }

    /** NTP 格式 sync 包（20 字节），发往设备控制端口 */
    private fun sendSync(marker: Boolean) {
        val addr = deviceAddress ?: return
        val sock = controlSocket ?: return
        val pos = rtpPos.get()
        val b = ByteArray(20)
        b[0] = (if (marker) 0x90 else 0x80).toByte()
        b[1] = 0xD4.toByte()
        b[2] = 0
        b[3] = 7
        putIntBe(b, 4, ((pos - LATENCY_SAMPLES) and 0xFFFFFFFFL).toInt())
        putLongBe(b, 8, ntpNow() + timingOffset)
        putIntBe(b, 16, (pos and 0xFFFFFFFFL).toInt())
        try {
            sock.send(DatagramPacket(b, b.size, addr, serverControlPort))
        } catch (e: Exception) {
            if (running) Logger.w("AP2", "sync 发送失败：${e.message}")
        }
    }

    private fun timingLoop() {
        val sock = timingSocket ?: return
        val buf = ByteArray(64)
        try { sock.soTimeout = 1000 } catch (_: Exception) {}
        while (running) {
            val pkt = DatagramPacket(buf, buf.size)
            try {
                sock.receive(pkt)
            } catch (_: Exception) {
                continue
            }
            if (pkt.length < 32) continue
            val type = buf[1].toInt() and 0x7F
            if (type != 0x52) continue // 0xD2：接收端发来的计时请求，必须应答否则设备扣住流 SETUP
            // 应答 0xD3：reftime 回显请求的 sendtime（24..31），recv/send 填本机当前 NTP 时钟。
            // 发送端是时钟主，接收端靠这些应答跟随本机时钟。
            val now = ntpNow()
            val resp = ByteArray(32)
            resp[0] = 0x80.toByte()
            resp[1] = 0xD3.toByte()
            resp[2] = 0
            resp[3] = 7
            System.arraycopy(buf, 24, resp, 8, 8)
            putLongBe(resp, 16, now)
            putLongBe(resp, 24, now)
            try {
                sock.send(DatagramPacket(resp, resp.size, pkt.address, pkt.port))
                Logger.i("AP2", "计时请求已应答 ${pkt.address}:${pkt.port}")
            } catch (_: Exception) {
            }
        }
    }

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
            if (type != 0x54) continue
            val missed = ((buf[4].toInt() and 0xFF) shl 8) or (buf[5].toInt() and 0xFF)
            val count = ((buf[6].toInt() and 0xFF) shl 8) or (buf[7].toInt() and 0xFF)
            // 每个缺失序号单独封装一个 0xD6 重传报文：4 字节头（含被重传包的 seq）+ 完整原始包。
            // 不能把多包合并进单个 UDP（会超 65507 上限），也不能改写原包的 seq/长度字段。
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
            try {
                Thread.sleep(15_000)
            } catch (_: InterruptedException) {
                return
            }
            if (!running) return
            try {
                if (rtsp("OPTIONS").first != 200) {
                    onDisconnected("AirPlay 2 设备没有响应保活")
                    return
                }
            } catch (e: Exception) {
                if (running) {
                    Logger.w("AP2", "保活失败：${e.message}")
                    onDisconnected("AirPlay 2 设备连接已断开")
                }
                return
            }
        }
    }

    /** 单调时钟转 NTP 64 位时间戳（与 sync/timing 同一时钟基准） */
    private fun ntpNow(): Long {
        val ns = SystemClock.elapsedRealtimeNanos()
        val seconds = ns / 1_000_000_000L + NTP_EPOCH_DELTA
        val fraction = (ns % 1_000_000_000L) * 0x100000000L / 1_000_000_000L
        return (seconds shl 32) or fraction
    }

    private fun putIntBe(buf: ByteArray, offset: Int, value: Int) {
        for (i in 0..3) buf[offset + i] = ((value ushr (24 - i * 8)) and 0xFF).toByte()
    }

    private fun putLongBe(buf: ByteArray, offset: Int, value: Long) {
        for (i in 0..7) buf[offset + i] = ((value ushr (56 - i * 8)) and 0xFF).toByte()
    }

    private fun getLongBe(buf: ByteArray, offset: Int): Long {
        var v = 0L
        for (i in 0..7) v = (v shl 8) or (buf[offset + i].toLong() and 0xFF)
        return v
    }

    override fun stop() {
        if (disposed) return
        disposed = true
        running = false
        connected = false
        Logger.i("AP2", "停止推送，丢旧块 ${queueDrops.get()}")
        Thread {
            // 直接关闭所有 Socket 唤醒阻塞中的握手/读取线程。
            // 不再先发 TEARDOWN：握手进行中时它会等待 rtspLock 最长 10 秒，关闭连接同样能让设备停止。
            try { rtspSocket?.close() } catch (_: Exception) {}
            try { eventSocket?.close() } catch (_: Exception) {}
            try { audioSocket?.close() } catch (_: Exception) {}
            try { controlSocket?.close() } catch (_: Exception) {}
            try { timingSocket?.close() } catch (_: Exception) {}
        }.start()
    }

    // ------------------------------ 事件通道 ------------------------------

    /**
     * 建立到设备 eventPort 的 TCP 事件通道（HAP 加密，Events 通道密钥）。
     * 设备经此通道下发播放事件，须逐条应答 200，否则设备判定通道失效。
     * 该通道必须在会话 SETUP 后、流 SETUP 前建立，设备才会继续应答。
     */
    private fun openEventChannel(port: Int, shared64: ByteArray) {
        val sock = Socket()
        eventSocket = sock // 先赋值再 connect，stop() 才能关闭它中断连接阻塞
        try {
            sock.connect(InetSocketAddress(host, port), 4000)
            sock.tcpNoDelay = true
            sock.soTimeout = 0
            val ch = HapChannel(sock.getInputStream(), sock.getOutputStream())
            // 客户端在 Events 通道：加密用 Read 密钥、解密用 Write 密钥（与控制通道相反）
            ch.rekey(shared64, "Events-Salt", "Events-Read-Encryption-Key", "Events-Write-Encryption-Key")
            eventChannel = ch
            Logger.i("AP2", "事件通道已连接 $host:$port")
            Thread({
                try {
                    while (!disposed) {
                        // 读取一条完整 RTSP 事件（头 + Content-Length 体）
                        val header = ArrayList<Byte>(128)
                        var contentLength = 0
                        while (true) {
                            val b = ch.readByte()
                            if (b < 0) return@Thread
                            header.add(b.toByte())
                            val n = header.size
                            if (n >= 4 &&
                                header[n - 4] == '\r'.code.toByte() && header[n - 3] == '\n'.code.toByte() &&
                                header[n - 2] == '\r'.code.toByte() && header[n - 1] == '\n'.code.toByte()
                            ) break
                            if (n > 65536) return@Thread
                        }
                        val headers = String(header.toByteArray(), Charsets.US_ASCII)
                        val m = Regex("Content-Length:\\s*(\\d+)", RegexOption.IGNORE_CASE).find(headers)
                        contentLength = m?.groupValues?.get(1)?.toIntOrNull() ?: 0
                        // 事件体设上限，异常超大 Content-Length 直接丢弃并结束事件通道，避免 OutOfMemoryError
                        if (contentLength < 0 || contentLength > 256 * 1024) {
                            Logger.w("AP2", "事件体长度异常（$contentLength 字节），丢弃并结束事件通道")
                            return@Thread
                        }
                        val body = ByteArray(contentLength)
                        var off = 0
                        while (off < contentLength) {
                            val b = ch.readByte()
                            if (b < 0) return@Thread
                            body[off++] = b.toByte()
                        }
                        // 解码事件内容（binary plist），便于排查接收端唤醒/暂停/音量等命令
                        val parsed = if (contentLength > 0) try { PropertyListParser.parse(body) } catch (e: Exception) { null } else null
                        val bodyDesc = when {
                            contentLength == 0 -> "空"
                            parsed != null -> parsed.toXMLPropertyList()
                            else -> "解析失败 " + body.take(128).joinToString("") { "%02x".format(it) }
                        }
                        Logger.i("AP2", "事件通道收到消息 头=${headers.replace("\r\n", " | ")} 体长=$contentLength 内容=$bodyDesc")
                        // 提取媒体命令（paus/play/dvlc）交上层处理；本类不做任何暂停/降音量/门控
                        if (parsed is com.dd.plist.NSDictionary) {
                            val type = (parsed.objectForKey("type") as? com.dd.plist.NSString)?.content
                            if (type == "sendMediaRemoteCommand") {
                                val value = (parsed.objectForKey("value") as? com.dd.plist.NSString)?.content
                                if (value != null) onMediaCommand?.invoke(value)
                            }
                        }
                        // 应答 200 并回显请求的 CSeq，保持通道存活（部分设备校验 CSeq）
                        val evCseq = Regex("CSeq:\\s*(\\d+)", RegexOption.IGNORE_CASE).find(headers)?.groupValues?.get(1) ?: "0"
                        ch.write("RTSP/1.0 200 OK\r\nCSeq: $evCseq\r\nServer: PhoneAudioLink/1.0\r\n\r\n".toByteArray(Charsets.US_ASCII))
                    }
                } catch (e: Exception) {
                    if (!disposed) Logger.w("AP2", "事件通道读取结束：${e.message}")
                }
            }, "ap2-events").apply { isDaemon = true }.start()
        } catch (e: Exception) {
            try { sock.close() } catch (_: Exception) {}
            if (running) Logger.w("AP2", "事件通道连接失败（继续尝试）：${e.message}")
        }
    }

    // ------------------------------ HAP 加密帧通道 ------------------------------

    /**
     * HAP 控制通道：明文按 ≤1024 字节分块，
     * 每块 = 2 字节小端长度 + ChaCha20-Poly1305 密文 + 16 字节 tag，
     * AAD = 长度字节，nonce = 4 字节 0 + 8 字节小端块计数器，两个方向各自计数。
     */
    private class HapChannel(
        private val input: InputStream,
        private val output: OutputStream,
    ) {
        private var writeKey = ByteArray(32)
        private var readKey = ByteArray(32)
        private var outCounter = 0L
        private var inCounter = 0L
        private val writeLock = Any()
        private var buf = ByteArray(0)
        private var bufPos = 0

        fun rekey(
            shared: ByteArray,
            salt: String = "Control-Salt",
            encInfo: String = "Control-Write-Encryption-Key",
            decInfo: String = "Control-Read-Encryption-Key",
        ) {
            synchronized(writeLock) {
                writeKey = HapCrypto.hkdf(salt, shared, encInfo)
                readKey = HapCrypto.hkdf(salt, shared, decInfo)
                outCounter = 0
                inCounter = 0
                buf = ByteArray(0)
                bufPos = 0
            }
        }

        fun write(data: ByteArray) {
            synchronized(writeLock) {
                var off = 0
                val out = ByteArrayOutputStream()
                while (off < data.size) {
                    val len = minOf(1024, data.size - off)
                    val lenBytes = byteArrayOf((len and 0xFF).toByte(), ((len shr 8) and 0xFF).toByte())
                    val enc = HapCrypto.chachaEncrypt(
                        writeKey, HapCrypto.counterNonce(outCounter), lenBytes,
                        data.copyOfRange(off, off + len)
                    )
                    out.write(lenBytes)
                    out.write(enc)
                    outCounter++
                    off += len
                }
                output.write(out.toByteArray())
                output.flush()
            }
        }

        private fun fill(): Boolean {
            val lenBytes = readN(2) ?: return false
            val len = (lenBytes[0].toInt() and 0xFF) or ((lenBytes[1].toInt() and 0xFF) shl 8)
            val block = readN(len + 16) ?: return false
            val dec = try {
                HapCrypto.chachaDecrypt(readKey, HapCrypto.counterNonce(inCounter), lenBytes, block)
            } catch (e: AEADBadTagException) {
                throw IllegalStateException("HAP 帧解密失败（密钥或计数器失步）", e)
            }
            inCounter++
            buf = if (bufPos < buf.size) buf.copyOfRange(bufPos, buf.size) + dec else dec
            bufPos = 0
            return true
        }

        private fun readN(n: Int): ByteArray? {
            val b = ByteArray(n)
            var read = 0
            while (read < n) {
                val r = input.read(b, read, n - read)
                if (r < 0) return null
                read += r
            }
            return b
        }

        fun readByte(): Int {
            if (bufPos >= buf.size && !fill()) return -1
            return buf[bufPos++].toInt() and 0xFF
        }

        fun read(target: ByteArray, off: Int, len: Int): Int {
            if (len == 0) return 0
            if (bufPos >= buf.size && !fill()) return -1
            val n = minOf(len, buf.size - bufPos)
            System.arraycopy(buf, bufPos, target, off, n)
            bufPos += n
            return n
        }
    }
}