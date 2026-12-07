package caileinet.audiolink

import java.io.OutputStream
import java.net.HttpURLConnection
import java.net.ServerSocket
import java.net.Socket
import java.net.URL
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.LinkedBlockingDeque
import java.util.concurrent.atomic.AtomicLong

/**
 * DLNA 推送：手机起一个 HTTP 服务输出 WAV 直播流，
 * 用 UPnP AVTransport 的 SetAVTransportURI + Play 让渲染器来取流。
 * 渲染器自身有数秒缓冲，延迟明显高于 PC 连接，适合听音乐。
 */
class DlnaSender(
    private val host: String,
    private val port: Int,
    private val controlPath: String,
    /** RenderingControl 控制地址，null 表示设备不支持音量服务 */
    private val rcPath: String?,
    private val deviceName: String,
    private val onConnected: (Long) -> Unit,
    private val onDisconnected: (String) -> Unit,
) : AudioTransport {

    companion object {
        private const val SAMPLE_RATE = 48000
        private const val CHANNELS = 2
        private const val BLOCK_BYTES = 960 // 5 ms，与采集块一致
        private const val NO_CLIENT_TIMEOUT_MS = 15_000L
        private const val CLIENT_LOST_TIMEOUT_MS = 10_000L
    }

    @Volatile private var running = false
    @Volatile private var disposed = false
    @Volatile private var played = false
    @Volatile private var playedAtMs = 0L
    @Volatile private var lastClientMs = 0L
    @Volatile private var everHadClient = false

    private val audioQueue = LinkedBlockingDeque<ByteArray>(150) // 约 750 ms
    private val queueDrops = AtomicLong()
    private val silence = ByteArray(BLOCK_BYTES)

    private var server: ServerSocket? = null
    private var clientLock = Any()
    private var client: Socket? = null
    private var clientOut: OutputStream? = null

    override fun start() {
        val localIp = NetUtil.localIpv4()
        if (localIp == null) {
            onDisconnected("手机没有局域网 IP，请检查 Wi-Fi")
            return
        }
        val srv = try {
            ServerSocket(0)
        } catch (e: Exception) {
            Logger.e("Dlna", "创建音频服务失败", e)
            onDisconnected("手机音频服务启动失败")
            return
        }
        server = srv
        running = true
        val streamUrl = "http://$localIp:${srv.localPort}/stream.wav"
        Logger.i("Dlna", "音频服务 $streamUrl，目标 $deviceName $host:$port$controlPath")

        Thread({ acceptLoop(srv) }, "dbao-dlna-accept").apply { isDaemon = true }.start()
        Thread({ writeLoop() }, "dbao-dlna-write").apply { isDaemon = true }.start()
        Thread({ controlFlow(streamUrl) }, "dbao-dlna-ctl").apply { isDaemon = true }.start()
        Thread({ watchdogLoop() }, "dbao-dlna-wd").apply { isDaemon = true }.start()
    }

    /** 采集线程调用：只入队，满了丢最旧，保证直播延迟不增长 */
    override fun sendAudio(pcm: ByteArray, length: Int) {
        if (!running || disposed) return
        val chunk = if (length == pcm.size) pcm.copyOf() else pcm.copyOfRange(0, length)
        while (!audioQueue.offerLast(chunk)) {
            if (audioQueue.pollFirst() == null) break
            queueDrops.incrementAndGet()
        }
    }

    private fun acceptLoop(srv: ServerSocket) {
        while (running) {
            val socket = try {
                srv.accept()
            } catch (e: Exception) {
                if (running) Logger.w("Dlna", "accept 异常：${e.message}")
                return
            }
            try {
                socket.soTimeout = 3000
                val reader = socket.getInputStream().bufferedReader(Charsets.ISO_8859_1)
                var line = reader.readLine() ?: ""
                val method = line.substringBefore(' ').uppercase()
                // 读完请求头
                while (true) {
                    line = reader.readLine() ?: break
                    if (line.isEmpty()) break
                }
                Logger.i("Dlna", "设备请求 $method ${socket.inetAddress?.hostAddress}")
                val headers = "HTTP/1.1 200 OK\r\n" +
                        "Content-Type: audio/wav\r\n" +
                        "Content-Length: 2147483647\r\n" +
                        "Accept-Ranges: none\r\n" +
                        "transferMode.dlna.org: Streaming\r\n" +
                        "Cache-Control: no-cache\r\n" +
                        "Connection: close\r\n\r\n"
                val out = socket.getOutputStream()
                out.write(headers.toByteArray(Charsets.ISO_8859_1))
                out.flush()
                if (method == "HEAD") {
                    socket.close()
                    continue
                }
                // GET：切换为当前消费端，旧连接关闭；清空旧队列避免首段播放陈旧音频
                synchronized(clientLock) {
                    try { client?.close() } catch (_: Exception) {}
                    audioQueue.clear()
                    client = socket
                    clientOut = out
                    out.write(wavHeader())
                    out.flush()
                }
                everHadClient = true
                lastClientMs = System.currentTimeMillis()
                Logger.i("Dlna", "设备开始取流")
            } catch (e: Exception) {
                Logger.w("Dlna", "处理请求失败：${e.message}")
                try { socket.close() } catch (_: Exception) {}
            }
        }
    }

    /** 单一写线程：有消费端就写直播流，没有就丢弃，暂停时补静音维持流不断 */
    private fun writeLoop() {
        var lastReport = System.currentTimeMillis()
        var written = 0L
        while (running) {
            val chunk = try {
                // 等待真实音频块：采集存在调度抖动（实测最大间隔约 23ms，偶发更高），
                // 超时太短会在抖动间隙往直播流插静音，渲染器听起来就是卡顿。
                // 渲染器自身有数秒缓冲，短暂等待不影响播放；只有真正长时间无数据才补静音保活。
                audioQueue.pollFirst(250, java.util.concurrent.TimeUnit.MILLISECONDS) ?: silence
            } catch (_: InterruptedException) {
                return
            }
            synchronized(clientLock) {
                val out = clientOut ?: return@synchronized
                try {
                    out.write(chunk)
                    written += chunk.size
                    lastClientMs = System.currentTimeMillis()
                } catch (e: Exception) {
                    Logger.w("Dlna", "写流失败，设备可能断开：${e.message}")
                    try { client?.close() } catch (_: Exception) {}
                    client = null
                    clientOut = null
                }
            }
            val now = System.currentTimeMillis()
            if (now - lastReport >= 5000) {
                Logger.i("Dlna", "写流 ${written / 1024}KB/5s 队列 ${audioQueue.size}/150 丢旧块 ${queueDrops.get()}")
                written = 0
                lastReport = now
            }
        }
    }

    private fun controlFlow(streamUrl: String) {
        try {
            val didl = "<DIDL-Lite xmlns=\"urn:schemas-upnp-org:metadata-1-0/DIDL-Lite/\" " +
                    "xmlns:upnp=\"urn:schemas-upnp-org:metadata-1-0/upnp/\" " +
                    "xmlns:dc=\"http://purl.org/dc/elements/1.1/\">" +
                    "<item id=\"0\" parentID=\"-1\" restricted=\"1\">" +
                    "<dc:title>PhoneAudioLink</dc:title>" +
                    "<upnp:class>object.item.audioItem.musicTrack</upnp:class>" +
                    "<res protocolInfo=\"http-get:*:audio/wav:*\" sampleFrequency=\"$SAMPLE_RATE\" " +
                    "nrAudioChannels=\"$CHANNELS\" bitsPerSample=\"16\">$streamUrl</res>" +
                    "</item></DIDL-Lite>"
            val setBody = "<InstanceID>0</InstanceID>" +
                    "<CurrentURI>${escapeXml(streamUrl)}</CurrentURI>" +
                    "<CurrentURIMetaData>${escapeXml(didl)}</CurrentURIMetaData>"
            if (!soap("SetAVTransportURI", setBody)) {
                onDisconnected("设备拒绝了音频地址（SetAVTransportURI 失败）")
                return
            }
            if (!running) return
            if (!soap("Play", "<InstanceID>0</InstanceID><Speed>1</Speed>")) {
                onDisconnected("设备拒绝了播放指令（Play 失败）")
                return
            }
            if (!running) return
            // 先写时间戳再置 played：看门狗先读 played 后读 playedAtMs，
            // 反序会让看门狗瞬间看到 played=true 且 playedAtMs=0 而误判超时
            playedAtMs = System.currentTimeMillis()
            played = true
            Logger.i("Dlna", "设备已接受播放指令")
            onConnected(0L)
        } catch (e: Exception) {
            // 主动取消（stop 关闭套接字）引发的异常不算错误，不回调断线
            if (running) {
                Logger.e("Dlna", "控制流程失败", e)
                onDisconnected("连接设备失败：" + (e.message ?: ""))
            }
        }
    }

    private fun watchdogLoop() {
        val startMs = System.currentTimeMillis()
        while (running) {
            Thread.sleep(500)
            if (!played) {
                if (System.currentTimeMillis() - startMs > 20_000) {
                    onDisconnected("设备控制超时")
                    return
                }
                continue
            }
            val now = System.currentTimeMillis()
            // 取流超时从 Play 成功起算，而非 start()：设备响应 SetAVTransportURI+Play 可能耗时十几秒
            if (!everHadClient && now - playedAtMs > NO_CLIENT_TIMEOUT_MS) {
                onDisconnected("设备没有来取音频流，可能不支持 WAV 直播")
                return
            }
            if (everHadClient && clientOut == null && now - lastClientMs > CLIENT_LOST_TIMEOUT_MS) {
                onDisconnected("设备断开了音频流")
                return
            }
        }
    }

    private fun soap(action: String, body: String): Boolean =
        soapRequest("AVTransport", controlPath, action, body) != null

    /** 查询渲染器当前音量 0-100，失败返回 null。须在后台线程调用。 */
    fun getVolume(): Int? {
        val resp = soapRequest(
            "RenderingControl", rcPath ?: return null, "GetVolume",
            "<InstanceID>0</InstanceID><Channel>Master</Channel>"
        ) ?: return null
        // 兼容带命名空间前缀/属性/空白的节点（如 <u:CurrentVolume>50</u:CurrentVolume>）
        return Regex("<(?:\\w+:)?CurrentVolume[^>]*>\\s*(\\d+)\\s*</(?:\\w+:)?CurrentVolume>", RegexOption.IGNORE_CASE)
            .find(resp)?.groupValues?.get(1)?.toIntOrNull()
    }

    /** 设置渲染器音量 0-100。须在后台线程调用。 */
    fun setVolume(percent: Int): Boolean = soapRequest(
        "RenderingControl", rcPath ?: return false, "SetVolume",
        "<InstanceID>0</InstanceID><Channel>Master</Channel><DesiredVolume>$percent</DesiredVolume>"
    ) != null

    /** 发 SOAP 请求，2xx 返回应答体，否则返回 null。path 可为完整 URL（音量服务跨主机/端口时）。 */
    private fun soapRequest(service: String, path: String, action: String, body: String): String? {
        val url = if (path.startsWith("http")) URL(path) else URL("http", host, port, path)
        val conn = url.openConnection() as HttpURLConnection
        conn.connectTimeout = 3000
        conn.readTimeout = 5000
        conn.requestMethod = "POST"
        conn.doOutput = true
        conn.setRequestProperty("Content-Type", "text/xml; charset=\"utf-8\"")
        conn.setRequestProperty("SOAPAction", "\"urn:schemas-upnp-org:service:$service:1#$action\"")
        val envelope = "<?xml version=\"1.0\" encoding=\"utf-8\"?>" +
                "<s:Envelope xmlns:s=\"http://schemas.xmlsoap.org/soap/envelope/\" " +
                "s:encodingStyle=\"http://schemas.xmlsoap.org/soap/encoding/\">" +
                "<s:Body><u:$action xmlns:u=\"urn:schemas-upnp-org:service:$service:1\">" +
                body + "</u:$action></s:Body></s:Envelope>"
        return try {
            conn.outputStream.use { it.write(envelope.toByteArray(Charsets.UTF_8)) }
            val code = conn.responseCode
            if (code in 200..299) {
                Logger.i("Dlna", "$action 成功")
                try { conn.inputStream.bufferedReader().use { it.readText() } } catch (_: Exception) { "" }
            } else {
                val err = try {
                    conn.errorStream?.bufferedReader()?.use { it.readText() }?.take(300) ?: ""
                } catch (_: Exception) { "" }
                Logger.w("Dlna", "$action 失败 HTTP $code $err")
                null
            }
        } catch (e: Exception) {
            Logger.w("Dlna", "$action 异常：${e.message}")
            null
        } finally {
            conn.disconnect()
        }
    }

    private fun escapeXml(s: String): String = s
        .replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")
        .replace("\"", "&quot;").replace("'", "&apos;")

    /** 直播 WAV 头：长度字段填最大值，表示未知长度的流 */
    private fun wavHeader(): ByteArray {
        val byteRate = SAMPLE_RATE * CHANNELS * 2
        val buf = ByteBuffer.allocate(44).order(ByteOrder.LITTLE_ENDIAN)
        buf.put("RIFF".toByteArray(Charsets.US_ASCII))
        buf.putInt(0xFFFFFFFF.toInt())
        buf.put("WAVE".toByteArray(Charsets.US_ASCII))
        buf.put("fmt ".toByteArray(Charsets.US_ASCII))
        buf.putInt(16)
        buf.putShort(1) // PCM
        buf.putShort(CHANNELS.toShort())
        buf.putInt(SAMPLE_RATE)
        buf.putInt(byteRate)
        buf.putShort((CHANNELS * 2).toShort())
        buf.putShort(16)
        buf.put("data".toByteArray(Charsets.US_ASCII))
        buf.putInt(0xFFFFFFFF.toInt())
        return buf.array()
    }

    override fun stop() {
        if (disposed) return
        disposed = true
        running = false
        Logger.i("Dlna", "停止推送，丢旧块 ${queueDrops.get()}")
        Thread {
            try {
                if (played) soap("Stop", "<InstanceID>0</InstanceID>")
            } catch (_: Exception) {
            }
            synchronized(clientLock) {
                try { client?.close() } catch (_: Exception) {}
                client = null
                clientOut = null
            }
            try { server?.close() } catch (_: Exception) {}
        }.start()
    }
}