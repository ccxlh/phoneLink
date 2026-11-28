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
 * 1. RTSP over TCP：OPTIONS → /pair-setup（HomeKit transient 配对，SRP6a，PIN 3939）
 * 2. 配对成功后控制通道切换为 ChaCha20-Poly1305 加密（HAP 帧格式）
 * 3. /pair-verify（X25519 + Ed25519）→ 用 X25519 共享密钥重新密钥化控制通道
 * 4. SETUP（会话，二进制 plist，NTP 计时）→ SETUP（流，ALAC/44100/16/2，type 96 实时）
 * 5. RECORD → 音量 → UDP 推送加密 RTP（ALAC 未压缩帧）+ NTP sync + timing/重传应答
 *
 * 仅支持允许「所有人/同一网络」临时配对的接收端；强制 MFi/FairPlay 或要求 PIN 的设备会失败。
 */
class AirPlay2Sender(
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
        private const val HISTORY_SIZE = 1000
        private const val LATENCY_SAMPLES = 11025 // 250ms，与 SETUP 的 latencyMin 一致
        private const val NTP_EPOCH_DELTA = 2208988800L
    }

    @Volatile private var running = false
    @Volatile private var disposed = false

    private val sessionIdNum = Random.nextLong(1, Long.MAX_VALUE)
    private val sessionUUID = UUID.randomUUID().toString().uppercase()
    private val streamConnectionID = Random.nextLong(1, Long.MAX_VALUE)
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

    private val audioQueue = LinkedBlockingDeque<ByteArray>(128)
    private val queueDrops = AtomicLong()
    private val silence = ByteArray(BLOCK_BYTES)

    private var rtspSocket: Socket? = null
    private var plainIn: BufferedInputStream? = null
    private var plainOut: BufferedOutputStream? = null
    private var hap: HapChannel? = null
    private val rtspLock = Any()
    private var cSeq = 0
    private var localIp = "0.0.0.0"

    /** pair-verify 后的 X25519 共享密钥（32 字节），同时用于音频加密 */
    private var sharedSecret = ByteArray(32)

    private var audioSocket: DatagramSocket? = null
    private var controlSocket: DatagramSocket? = null
    private var timingSocket: DatagramSocket? = null
    private var serverDataPort = 0
    private var serverControlPort = 0
    private var deviceAddress: InetAddress? = null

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
            sock.connect(InetSocketAddress(host, port), 4000)
            sock.soTimeout = 10000
            rtspSocket = sock
            plainIn = BufferedInputStream(sock.getInputStream())
            plainOut = BufferedOutputStream(sock.getOutputStream())
            Logger.i("AP2", "RTSP 已连接 $host:$port")

            if (rtsp("OPTIONS").first != 200) {
                onDisconnected("设备没有响应 OPTIONS")
                return
            }

            // ---- GET /info（部分设备要求先取信息再配对；失败不致命）----
            try {
                val info = rtsp("GET", "/info", mapOf("Accept" to "application/x-apple-binary-plist"))
                Logger.i("AP2", "GET /info 代码 ${info.first}")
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
            Logger.i("AP2", "transient 配对完成，启用控制通道加密")

            // ---- 控制通道加密（SRP 会话密钥）----
            val channel = HapChannel(plainIn!!, plainOut!!)
            channel.rekey(shared64)
            hap = channel

            // ---- pair-verify（加密阶段）----
            val (xSk, xPk) = HapCrypto.x25519KeyPair()
            val v1 = HapCrypto.tlvEncode(6 to byteArrayOf(1), 3 to xPk)
            val vr1 = rtsp("POST", "/pair-verify", hkp, v1, "application/octet-stream")
            if (vr1.first != 200) {
                Logger.w("AP2", "pair-verify M1 被拒：代码 ${vr1.first} 头 ${vr1.second}")
                onDisconnected("pair-verify 失败（代码 ${vr1.first}）")
                return
            }
            val vt2 = HapCrypto.tlvDecode(vr1.third)
            val serverPk = vt2[3] ?: throw IllegalStateException("verify M2 缺少公钥")
            val enc2 = vt2[5] ?: throw IllegalStateException("verify M2 缺少加密数据")
            val xShared = HapCrypto.x25519Shared(xSk, serverPk)
            val verifyKey = HapCrypto.hkdf("Pair-Verify-Encrypt-Salt", xShared, "Pair-Verify-Encrypt-Info")
            // transient 模式没有设备长期公钥，无法也无需校验其签名
            HapCrypto.tlvDecode(HapCrypto.chachaDecrypt(verifyKey, HapCrypto.msgNonce("PV-Msg02"), null, enc2))
            val (edSk, _) = HapCrypto.ed25519KeyPair()
            val idBytes = deviceIDColon.toByteArray(Charsets.US_ASCII)
            val sig = HapCrypto.ed25519Sign(edSk, xPk + idBytes + serverPk)
            val subTlv = HapCrypto.tlvEncode(1 to idBytes, 10 to sig)
            val enc3 = HapCrypto.chachaEncrypt(verifyKey, HapCrypto.msgNonce("PV-Msg03"), null, subTlv)
            val v3 = HapCrypto.tlvEncode(6 to byteArrayOf(3), 5 to enc3)
            val vr2 = rtsp("POST", "/pair-verify", hkp, v3, "application/octet-stream")
            if (vr2.first != 200) {
                Logger.w("AP2", "pair-verify M3 被拒：代码 ${vr2.first} 头 ${vr2.second}")
                onDisconnected("pair-verify 完成失败（代码 ${vr2.first}）")
                return
            }
            val vt4 = HapCrypto.tlvDecode(vr2.third)
            if (vt4.containsKey(7)) {
                onDisconnected("设备拒绝了配对验证")
                return
            }
            sharedSecret = xShared
            channel.rekey(xShared)
            Logger.i("AP2", "pair-verify 完成，控制通道已重新密钥化")

            // ---- 本地 UDP 服务 ----
            audioSocket = DatagramSocket()
            controlSocket = DatagramSocket()
            timingSocket = DatagramSocket()

            // ---- SETUP 会话 ----
            val sessionPlist = NSDictionary().apply {
                put("deviceID", NSString(deviceIDColon))
                put("sessionUUID", NSString(sessionUUID))
                put("timingPort", NSNumber(timingSocket!!.localPort))
                put("timingProtocol", NSString("NTP"))
            }
            val setupSession = rtsp(
                "SETUP", body = plistBytes(sessionPlist),
                contentType = "application/x-apple-binary-plist"
            )
            if (setupSession.first != 200) {
                onDisconnected("会话 SETUP 失败（代码 ${setupSession.first}）")
                return
            }

            // ---- SETUP 流 ----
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
                put("streamConnectionID", NSNumber(streamConnectionID))
            }
            val streamPlist = NSDictionary().apply { put("streams", NSArray(stream)) }
            val setupStream = rtsp(
                "SETUP", body = plistBytes(streamPlist),
                contentType = "application/x-apple-binary-plist"
            )
            if (setupStream.first != 200) {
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

            // ---- 音量 ----
            try {
                rtsp(
                    "SET_PARAMETER",
                    body = "volume: -15.0\r\n".toByteArray(Charsets.US_ASCII),
                    contentType = "text/parameters"
                )
            } catch (e: Exception) {
                Logger.w("AP2", "设置音量失败（忽略）：${e.message}")
            }

            // ---- 启动各循环 ----
            sendSync(true)
            Thread({ timingLoop() }, "dbao-ap2-timing").apply { isDaemon = true }.start()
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
            Logger.e("AP2", "握手失败", e)
            onDisconnected("连接 AirPlay 2 设备失败：" + (e.message ?: ""))
        }
    }

    private fun plistBytes(root: NSDictionary): ByteArray {
        val bos = ByteArrayOutputStream()
        BinaryPropertyListWriter.write(root, bos)
        return bos.toByteArray()
    }

    // ------------------------------ RTSP（明文 / HAP 加密） ------------------------------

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
            sb.append("CSeq: ${++cSeq}\r\n")
            sb.append("User-Agent: AirPlay/550.10\r\n")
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
        if (!running || disposed) return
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
            val remain = nextNs - System.nanoTime()
            if (remain > 1_500_000L) {
                try {
                    Thread.sleep((remain - 800_000L) / 1_000_000L)
                } catch (_: InterruptedException) {
                    return
                }
            }
            while (System.nanoTime() < nextNs) {
                // 自旋校准到节拍边界
            }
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
     * nonce = 4 字节 0 + 2 字节小端 seq + 6 字节 0，AAD = 头部的 timestamp+SSRC（8 字节）。
     * 包尾追加 16 字节 tag 后再追加 nonce 的后 8 字节（与 owntone 一致）。
     */
    private fun encryptPacket(rtp: ByteArray): ByteArray {
        val seq = ((rtp[2].toInt() and 0xFF) shl 8) or (rtp[3].toInt() and 0xFF)
        val nonce = ByteArray(12)
        nonce[4] = (seq and 0xFF).toByte()
        nonce[5] = ((seq shr 8) and 0xFF).toByte()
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
        putLongBe(b, 8, ntpNow())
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
        while (running) {
            val pkt = DatagramPacket(buf, buf.size)
            try {
                sock.receive(pkt)
            } catch (_: Exception) {
                if (running) continue else return
            }
            if (pkt.length < 32) continue
            val type = buf[1].toInt() and 0x7F
            if (type != 0x52) continue
            val recvNtp = ntpNow()
            val resp = ByteArray(32)
            resp[0] = 0x80.toByte()
            resp[1] = 0xD3.toByte()
            resp[2] = 0
            resp[3] = 7
            System.arraycopy(buf, 24, resp, 8, 8)
            putLongBe(resp, 16, recvNtp)
            putLongBe(resp, 24, ntpNow())
            try {
                sock.send(DatagramPacket(resp, resp.size, pkt.address, pkt.port))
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
            val resp = ArrayList<Byte>()
            resp.add(0x80.toByte())
            resp.add(0xD6.toByte())
            resp.add(buf[2])
            resp.add(buf[3])
            synchronized(historyLock) {
                for (n in 0 until minOf(count, 64)) {
                    val seq = (missed + n) and 0xFFFF
                    val original = history[seq] ?: continue
                    resp.add(original[0])
                    resp.add(original[1])
                    val len = original.size - 4
                    resp.add(((len shr 8) and 0xFF).toByte())
                    resp.add((len and 0xFF).toByte())
                    for (i in 4 until original.size) resp.add(original[i])
                }
            }
            val bytes = resp.toByteArray()
            try {
                sock.send(DatagramPacket(bytes, bytes.size, pkt.address, pkt.port))
            } catch (_: Exception) {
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

    override fun stop() {
        if (disposed) return
        disposed = true
        running = false
        Logger.i("AP2", "停止推送，丢旧块 ${queueDrops.get()}")
        Thread {
            try {
                if (hap != null) rtsp("TEARDOWN")
            } catch (_: Exception) {
            }
            try { rtspSocket?.close() } catch (_: Exception) {}
            try { audioSocket?.close() } catch (_: Exception) {}
            try { controlSocket?.close() } catch (_: Exception) {}
            try { timingSocket?.close() } catch (_: Exception) {}
        }.start()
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

        fun rekey(shared: ByteArray) {
            synchronized(writeLock) {
                writeKey = HapCrypto.hkdf("Control-Salt", shared, "Control-Write-Encryption-Key")
                readKey = HapCrypto.hkdf("Control-Salt", shared, "Control-Read-Encryption-Key")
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