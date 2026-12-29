package caileinet.audiolink

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo
import android.database.ContentObserver
import android.graphics.PixelFormat
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioPlaybackCaptureConfiguration
import android.media.AudioRecord
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.net.wifi.WifiManager
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import android.provider.Settings
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import java.io.InputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

enum class CaptureState { IDLE, CONNECTING, STREAMING, STOPPED }

class CaptureService : Service() {

    companion object {
        const val EXTRA_RESULT_CODE = "resultCode"
        const val EXTRA_RESULT_DATA = "resultData"
        const val EXTRA_HOST = "host"
        const val EXTRA_PORT = "port"
        const val EXTRA_MUTE = "mute"
        const val EXTRA_KEEP_AWAKE = "keepAwake"
        const val EXTRA_MODE = "mode"
        const val EXTRA_TARGET_NAME = "targetName"
        const val EXTRA_DLNA_CONTROL = "dlnaControl"
        const val EXTRA_DLNA_RC = "dlnaRc"
        const val EXTRA_AP2 = "ap2"
        const val EXTRA_ALL_CHANNEL = "allChannel"

        const val MODE_PC = "pc"
        const val MODE_DLNA = "dlna"
        const val MODE_AIRPLAY = "airplay"

        const val ACTION_STOP = "caileinet.audiolink.STOP"
        const val ACTION_VOL_UP = "caileinet.audiolink.VOL_UP"
        const val ACTION_VOL_DOWN = "caileinet.audiolink.VOL_DOWN"
        const val ACTION_RESTORE = "caileinet.audiolink.RESTORE"
        const val EXTRA_STOP_REASON = "stopReason"
        const val CHANNEL_ID = "capture"
        const val NOTIF_ID = 1001
        /** 每次连接时限：2 小时，到时先恢复音量再断开并释放防锁屏 */
        const val SESSION_LIMIT_MS = 2L * 60 * 60 * 1000
        /** 源电平诊断开关：每 2s 在采集统计里附源峰值/RMS，用于区分手机停（峰值 0）与音箱停（源正常） */
        const val DIAG_SOURCE_LEVEL = true
        /** paus 后等待 play 的兜底重连延时（实测 paus→play 约 22~33s，留 40s） */
        const val PAUS_FALLBACK_MS = 40_000L
        /** 静默重连握手看门狗：超时释放守卫，避免卡死 */
        const val RECONNECT_WATCHDOG_MS = 8_000L

        @Volatile var state: CaptureState = CaptureState.IDLE
            private set
        @Volatile var status: String = "未开始"
            private set
        @Volatile var muteStatus: String = ""
            private set
        /** PC 墙钟减手机墙钟，毫秒 */
        @Volatile var clockOffsetMs: Long = 0
            private set
        /** 全通道（无线调试 REMOTE_SUBMIX）模式生效中：息屏/锁屏不停止 */
        @Volatile var allChannelActive: Boolean = false
            private set

        /** 运行中的服务实例：供应用内音量条静态访问（同进程主线程调用）。 */
        @Volatile private var instance: CaptureService? = null

        /** 应用内音量条加减（步进 5%），与通知按钮同一套逻辑。 */
        fun adjustVolume(delta: Int) { instance?.applyVolumeDelta(delta) }
        /** 应用内音量滑条设置绝对百分比。 */
        fun setVolumePercent(target: Int) { instance?.applyVolumeAbsolute(target) }
        /** 当前面板音量百分比，供应用内滑条同步。 */
        fun currentVolumePercent(): Int = instance?.volumePercent ?: 100
        /** true=接收端控制（拖动中预览、松手提交）；false=软件增益（拖动即时生效）。 */
        fun isVolumeReceiverControl(): Boolean = instance?.volumeReceiverControl ?: false
    }

    private var projection: MediaProjection? = null
    private var record: AudioRecord? = null
    @Volatile private var sender: AudioTransport? = null
    private var captureThread: Thread? = null
    private var mode = MODE_PC
    private var targetName = ""
    private var dlnaControl = ""
    private var dlnaRc = ""
    private var ap2 = false
    /** 通知栏音量面板当前值 0-100 */
    @Volatile private var volumePercent = 100
    /** true=调接收端音量（DLNA RenderingControl / AirPlay SET_PARAMETER）；false=发送端软件增益 */
    @Volatile private var volumeReceiverControl = false
    /** 用户已手动调过音量：初始音量读取不得再覆盖面板值 */
    @Volatile private var volumeUserAdjusted = false
    /** 音量命令串行执行：连点加减时保证按点击顺序到达设备，且不会无限开线程 */
    private val volumeExecutor = java.util.concurrent.Executors.newSingleThreadExecutor()
    private var wakeLock: PowerManager.WakeLock? = null
    private var wifiLock: WifiManager.WifiLock? = null
    @Volatile private var keepAwakeView: View? = null
    private var keepAwakeRequested = false
    private var volumeObserver: ContentObserver? = null
    private val handler = Handler(Looper.getMainLooper())

    @Volatile private var running = false
    private val stopGuard = AtomicBoolean(false)
    /** 会话代次：每次启动/停止递增，使上一会话残留的后台异步回调失效，避免顶掉新会话 */
    private val sessionGen = AtomicLong(0)
    @Volatile private var lastEnforceMs = 0L
    private var virtualDisplay: android.hardware.display.VirtualDisplay? = null
    /** 全通道模式资源回收：关闭本地套接字与 ADB shell 流 */
    @Volatile private var wirelessClose: (() -> Unit)? = null
    /** wirelessClose 的登记/摘除同步锁：防后台线程登记与主线程 stopAll 摘除交错覆盖 */
    private val wirelessLock = Any()
    /** 全通道连接后台线程：停止时 interrupt 立即中止 mDNS 等待，不必白等超时 */
    @Volatile private var wirelessThread: Thread? = null

    // ---- 静默整段重连：AirPlay2 小爱唤醒后音箱渲染器卡死，彻底重连恢复出声 ----
    /** 重连参数：连接时记录，恢复出声时新建 Sender 复用同一目标 */
    private var connHost = ""
    private var connPort = Protocol.PORT
    private var connAllChannel = false
    /** 重连串行守卫：同一时刻只允许一次重连，避免叠加 */
    private val reconnectGuard = AtomicBoolean(false)
    /** 重连代次：停止/新重连递增，使旧重连线程的延迟动作失效 */
    private val reconnectGen = AtomicLong(0)
    /** paus 后等待 play 的兜底重连任务（play 到达即取消并立即重连） */
    private var pausFallbackTask: Runnable? = null

    private val heartbeatTask = object : Runnable {
        override fun run() {
            if (!running) return
            if (VolumeGuard.isMuted(this@CaptureService)) {
                VolumeGuard.heartbeat(this@CaptureService)
            }
            handler.postDelayed(this, 5000)
        }
    }

    // 单应用投影时目标应用在前台、本应用在后台，连接瞬间的静音可能被系统拒绝。
    // 与音量恢复一样采用定时重试：只要还在串流就持续尝试，直到静音真正生效。
    @Volatile private var muteRetryActive = false
    private val muteRetryTask = object : Runnable {
        override fun run() {
            if (!running || !muteRetryActive) return
            when (VolumeGuard.mute(this@CaptureService)) {
                VolumeGuard.MuteResult.MUTED -> {
                    muteRetryActive = false
                    muteStatus = "已静音本机"
                    lastEnforceMs = SystemClock.elapsedRealtime()
                    startVolumeGuard()
                    updateNotification("$status，$muteStatus")
                    Logger.i("Volume", "重试静音成功")
                }
                VolumeGuard.MuteResult.ALREADY_SILENT -> {
                    muteRetryActive = false
                    muteStatus = "本机原本静音"
                    updateNotification("$status，$muteStatus")
                }
                VolumeGuard.MuteResult.FAILED -> handler.postDelayed(this, 2000)
            }
        }
    }

    private fun startMuteRetry() {
        if (muteRetryActive) return
        muteRetryActive = true
        Logger.i("Volume", "静音被系统拒绝，启动定时重试（每 2 秒）")
        handler.postDelayed(muteRetryTask, 2000)
    }

    /** 2 小时连接时限：到时 stopAll 统一先恢复音量、断开传输、释放防锁屏悬浮窗与唤醒锁。 */
    private val sessionTimeoutTask = Runnable {
        Logger.i("Service", "连接已达 2 小时时限，自动断开")
        stopAll("连接已达 2 小时时限，自动断开")
    }

    private val projectionCallback = object : MediaProjection.Callback() {
        override fun onStop() {
            stopAll("投影被系统停止")
        }
    }

    override fun onCreate() {
        super.onCreate()
        instance = this
        Logger.init(applicationContext)
        createChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            val reason = intent.getStringExtra(EXTRA_STOP_REASON) ?: "用户停止"
            // 连接中（CONNECTING）也算活跃会话：必须走 stopAll 释放已持有的唤醒锁/Wi-Fi 锁并置 STOPPED，
            // 否则后台无线调试线程完成后会误判 state 仍为 CONNECTING 而在销毁中的服务上强行串流。
            if (running || state == CaptureState.CONNECTING) {
                stopAll(reason)
            } else {
                // 进程被杀后旧通知按钮经 startForegroundService 拉起服务：必须先 startForeground
                // 再退出，否则系统抛 ForegroundServiceDidNotStartInTimeException。无投影令牌，用 specialUse 类型。
                startForegroundCompat("未在串流", allChannel = true)
                stopForegroundCompat()
                stopSelf()
            }
            return START_NOT_STICKY
        }
        // 通知栏音量面板加减按钮：仅串流中生效，不播报
        if (intent?.action == ACTION_VOL_UP || intent?.action == ACTION_VOL_DOWN) {
            if (running && state == CaptureState.STREAMING) {
                applyVolumeDelta(if (intent.action == ACTION_VOL_UP) 5 else -5)
            } else if (state == CaptureState.IDLE || state == CaptureState.STOPPED) {
                // 仅在完全空闲时兜底自停；连接中（CONNECTING）不得误杀正在进行的无线调试连接
                startForegroundCompat("未在串流", allChannel = true)
                stopForegroundCompat()
                stopSelf()
            }
            return START_NOT_STICKY
        }

        // 通知栏「恢复出声」按钮：AirPlay2 小爱唤醒后音箱卡死无声时，手动触发静默重连
        if (intent?.action == ACTION_RESTORE) {
            if (running && state == CaptureState.STREAMING) {
                silentReconnect("手动恢复出声")
            } else if (state == CaptureState.IDLE || state == CaptureState.STOPPED) {
                startForegroundCompat("未在串流", allChannel = true)
                stopForegroundCompat()
                stopSelf()
            }
            return START_NOT_STICKY
        }

        val allChannel = intent?.getBooleanExtra(EXTRA_ALL_CHANNEL, false) ?: false
        if (intent == null || (!allChannel && !intent.hasExtra(EXTRA_RESULT_DATA))) {
            Logger.w("Service", "启动缺少投影令牌，恢复音量后退出")
            // 经 startForegroundService 拉起须先进前台再退出，避免 FGS 超时崩溃
            startForegroundCompat("启动参数缺失", allChannel = true)
            VolumeGuard.restore(this, "服务被重启但无令牌")
            state = CaptureState.IDLE
            stopForegroundCompat()
            stopSelf()
            return START_NOT_STICKY
        }

        // 已有会话在运行或正在连接时收到新启动：先完整停止旧会话（释放采集/投影/锁），避免资源叠加泄漏。
        // finishService=false：不能 stopSelf，否则系统会销毁刚开始的新会话。
        if (running || state == CaptureState.CONNECTING) {
            Logger.w("Service", "已有会话在运行/连接，先停止旧会话再启动新会话")
            stopAll("重新启动", finishService = false)
        }
        val gen = sessionGen.incrementAndGet()

        Logger.startNewSession(applicationContext)
        val host = intent.getStringExtra(EXTRA_HOST) ?: ""
        val port = intent.getIntExtra(EXTRA_PORT, Protocol.PORT)
        val muteOnConnect = intent.getBooleanExtra(EXTRA_MUTE, true)
        keepAwakeRequested = intent.getBooleanExtra(EXTRA_KEEP_AWAKE, true)
        mode = intent.getStringExtra(EXTRA_MODE) ?: MODE_PC
        targetName = intent.getStringExtra(EXTRA_TARGET_NAME) ?: ""
        dlnaControl = intent.getStringExtra(EXTRA_DLNA_CONTROL) ?: ""
        dlnaRc = intent.getStringExtra(EXTRA_DLNA_RC) ?: ""
        ap2 = intent.getBooleanExtra(EXTRA_AP2, false)
        // 记录重连参数：恢复出声时新建 Sender 复用同一目标/通道模式
        connHost = host
        connPort = port
        connAllChannel = allChannel
        val displayName = if (mode == MODE_PC) host else targetName.ifBlank { host }

        startForegroundCompat("正在连接 $displayName", allChannel)
        state = CaptureState.CONNECTING
        status = "正在连接 $displayName"
        muteStatus = ""
        Logger.i("Service", "启动 模式=$mode 目标=$displayName($host:$port) 全通道=$allChannel 连接后静音=$muteOnConnect")

        if (allChannel) {
            allChannelActive = true
            acquireLocks()
            // 采样率/帧长在主线程按当前 mode 算好按值传入，避免后台线程读到被新会话改写的 mode
            val sr = if (mode == MODE_AIRPLAY) 44100 else Protocol.SAMPLE_RATE
            val fb = if (mode == MODE_AIRPLAY) 352 * 4 else Protocol.FRAME_BYTES
            beginWirelessCapture(host, port, gen, sr, fb)
            handler.post(heartbeatTask)
            return START_NOT_STICKY
        }

        val resultCode = intent.getIntExtra(EXTRA_RESULT_CODE, 0)
        val resultData: Intent? = if (Build.VERSION.SDK_INT >= 33) {
            intent.getParcelableExtra(EXTRA_RESULT_DATA, Intent::class.java)
        } else {
            @Suppress("DEPRECATION")
            intent.getParcelableExtra(EXTRA_RESULT_DATA)
        }
        if (resultData == null) {
            stopAll("投影数据缺失")
            return START_NOT_STICKY
        }

        acquireLocks()
        beginCapture(resultCode, resultData, host, port, muteOnConnect, gen)
        handler.post(heartbeatTask)
        return START_NOT_STICKY
    }

    private fun beginCapture(resultCode: Int, resultData: Intent, host: String, port: Int, muteOnConnect: Boolean, gen: Long) {
        try {
            val manager = getSystemService(MediaProjectionManager::class.java)
            val proj = manager.getMediaProjection(resultCode, resultData)
            if (proj == null) {
                stopAll("获取投影失败")
                return
            }
            projection = proj
            proj.registerCallback(projectionCallback, handler)
            virtualDisplay = proj.createVirtualDisplay(
                "dbao-audio", 2, 2, 160,
                android.hardware.display.DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
                null, null, null
            )
            Logger.i("Capture", "投影已建立")

            val config = AudioPlaybackCaptureConfiguration.Builder(proj)
                .addMatchingUsage(AudioAttributes.USAGE_MEDIA)
                .addMatchingUsage(AudioAttributes.USAGE_GAME)
                .addMatchingUsage(AudioAttributes.USAGE_UNKNOWN)
                .build()

            // AirPlay（RAOP）标准采样率 44100、每包 352 帧；其余模式沿用 48k/5ms
            val sampleRate = if (mode == MODE_AIRPLAY) 44100 else Protocol.SAMPLE_RATE
            val frameBytes = if (mode == MODE_AIRPLAY) 352 * 4 else Protocol.FRAME_BYTES

            val format = AudioFormat.Builder()
                .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                .setSampleRate(sampleRate)
                .setChannelMask(AudioFormat.CHANNEL_IN_STEREO)
                .build()

            val minBuf = AudioRecord.getMinBufferSize(
                sampleRate,
                AudioFormat.CHANNEL_IN_STEREO,
                AudioFormat.ENCODING_PCM_16BIT
            )
            val bufferBytes = maxOf(minBuf * 4, frameBytes * 20)

            val rec = AudioRecord.Builder()
                .setAudioPlaybackCaptureConfig(config)
                .setAudioFormat(format)
                .setBufferSizeInBytes(bufferBytes)
                .build()

            if (rec.state != AudioRecord.STATE_INITIALIZED) {
                rec.release()
                stopAll("录音器初始化失败")
                return
            }
            record = rec
            rec.startRecording()
            Logger.i("Capture", "采集开始 ${sampleRate}Hz/2ch/16bit，最小缓冲 $minBuf，实际 $bufferBytes")

            startTransportAndCapture(host, port, muteOnConnect, allChannel = false, gen = gen) { buf ->
                rec.read(buf, 0, buf.size, AudioRecord.READ_BLOCKING)
            }
        } catch (e: Exception) {
            Logger.e("Service", "启动采集失败", e)
            stopAll("启动失败：" + (e.message ?: ""))
        }
    }

    /**
     * 全通道采集：经内置无线调试拉起 UID 2000 的 ShellAudioServer（REMOTE_SUBMIX），
     * 本机 127.0.0.1 套接字回收 PCM。免投屏授权、本机原生静音、锁屏不断。
     * 网络/ADB 操作放后台线程，避免主线程 ANR。
     */
    /** 全通道资源 holder：@Volatile 保证后台登记线程与 stopAll 关闭线程间的可见性（ARM64 弱内存模型）。 */
    private class WirelessRes {
        @Volatile var server: ServerSocket? = null
        @Volatile var handle: WirelessAdb.ShellHandle? = null
        @Volatile var client: java.net.Socket? = null
    }

    private fun beginWirelessCapture(host: String, port: Int, gen: Long, sampleRate: Int, frameBytes: Int) {
        val res = WirelessRes()
        // 统一回收本地套接字与 ADB shell 流；关闭动作放后台线程，避免主线程网络异常
        fun closeQuietly() {
            try { res.client?.close() } catch (_: Exception) {}
            try { res.handle?.close() } catch (_: Exception) {}
            try { res.server?.close() } catch (_: Exception) {}
        }
        // 登记可取消引用：与 stopAll 的摘除同步，并核对代次，防旧会话覆盖新会话的 wirelessClose
        fun registerClose(): Boolean = synchronized(wirelessLock) {
            if (sessionGen.get() != gen) false else { wirelessClose = { closeQuietly() }; true }
        }
        val t = Thread {
            try {
                val connectPort = WirelessAdb.discoverPort(this, pairing = false, timeoutMs = 4000)
                if (sessionGen.get() != gen) { closeQuietly(); return@Thread }
                if (connectPort == null) {
                    handler.post { if (sessionGen.get() == gen) stopAll("无线调试未开启，请在开发者选项打开「无线调试」开关后重试") }
                    return@Thread
                }
                val srv = ServerSocket(0, 1, InetAddress.getByName("127.0.0.1")).apply { soTimeout = 12000 }
                res.server = srv
                // 立即登记：stopAll 随时可关闭监听套接字打断 accept 阻塞
                if (!registerClose()) { closeQuietly(); return@Thread }
                val token = WirelessAdb.randomToken()
                res.handle = WirelessAdb.launchShellServer(this, connectPort, srv.localPort, token, sampleRate, frameBytes)
                if (sessionGen.get() != gen) { closeQuietly(); return@Thread }
                val c = srv.accept()
                res.client = c
                c.tcpNoDelay = true
                // 鉴权读取设超时与长度上限，防本机误连/对端卡死导致无限挂起
                c.soTimeout = 3000
                val ins = c.getInputStream()
                val line = readTokenLine(ins, token.length + 1)
                if (line != token) {
                    closeQuietly()
                    handler.post { if (sessionGen.get() == gen) stopAll("全通道采集进程鉴权失败") }
                    return@Thread
                }
                c.soTimeout = 0
                Logger.i("Capture", "全通道采集已建立 ${sampleRate}Hz/2ch/16bit（REMOTE_SUBMIX）")
                handler.post {
                    // 启动期间用户可能已停止或另起新会话：代次失效或 state 非 CONNECTING 则放弃并后台回收
                    if (sessionGen.get() != gen || state != CaptureState.CONNECTING) {
                        Thread { closeQuietly() }.start()
                        return@post
                    }
                    synchronized(wirelessLock) { wirelessClose = { closeQuietly() } }
                    startTransportAndCapture(host, port, muteOnConnect = false, allChannel = true, gen = gen) { buf ->
                        readFully(ins, buf)
                    }
                }
            } catch (e: Exception) {
                Logger.e("Service", "全通道启动失败", e)
                closeQuietly()
                handler.post { if (sessionGen.get() == gen) stopAll("全通道启动失败：" + (e.message ?: "")) }
            } finally {
                if (wirelessThread === Thread.currentThread()) wirelessThread = null
            }
        }
        wirelessThread = t
        t.start()
    }

    /** 有界读取一行（token 鉴权用）：遇换行返回内容，EOF/超长返回 null。调用前须设 soTimeout。 */
    private fun readTokenLine(ins: InputStream, maxLen: Int): String? {
        val sb = StringBuilder()
        var count = 0
        while (count < maxLen) {
            val b = ins.read()
            if (b < 0) return null
            count++
            if (b == '\n'.code) return sb.toString()
            sb.append(b.toChar())
        }
        return null
    }

    /** 读满整帧，保证绝对帧对齐；遇 EOF 一律返回 -1（丢弃残缺尾帧，避免破坏下游帧对齐）。 */
    private fun readFully(ins: InputStream, buf: ByteArray): Int {
        var off = 0
        while (off < buf.size) {
            val n = ins.read(buf, off, buf.size - off)
            if (n < 0) return -1
            off += n
        }
        return off
    }

    /**
     * 建立传输并启动采集循环。投影与全通道共用：
     * readFrame 抽象采集源（AudioRecord.read 或套接字 readFully）。
     * 全通道模式不软件静音（REMOTE_SUBMIX 已原生静音）、不加常亮悬浮窗、不排音量恢复。
     */
    private fun startTransportAndCapture(
        host: String,
        port: Int,
        muteOnConnect: Boolean,
        allChannel: Boolean,
        gen: Long,
        readFrame: (ByteArray) -> Int,
    ) {
        val displayName = if (mode == MODE_PC) host else targetName.ifBlank { host }
        val onConnectedCb: (Long) -> Unit = { pcClockMs ->
            // 统一投递到主线程，与 stopAll 串行执行，彻底消除跨线程竞态；
            // 代次失效（旧会话延迟回调）或停止已发起时不再改状态，避免误停/误静音新会话
            handler.post {
                if (sessionGen.get() != gen || !running) return@post
                clockOffsetMs = if (pcClockMs > 0) pcClockMs - System.currentTimeMillis() else 0
                if (pcClockMs > 0) {
                    Logger.i("Sync", "PC 墙钟 $pcClockMs，手机 ${System.currentTimeMillis()}，差值 ${clockOffsetMs}ms")
                }
                if (allChannel) {
                    muteStatus = "全通道模式，本机自动静音"
                } else if (muteOnConnect) {
                    when (VolumeGuard.mute(this)) {
                        VolumeGuard.MuteResult.MUTED -> {
                            muteStatus = "已静音本机"
                            lastEnforceMs = SystemClock.elapsedRealtime()
                            startVolumeGuard()
                        }
                        VolumeGuard.MuteResult.ALREADY_SILENT -> {
                            muteStatus = "本机原本静音"
                        }
                        VolumeGuard.MuteResult.FAILED -> {
                            muteStatus = "静音失败，自动重试中"
                            startMuteRetry()
                        }
                    }
                } else {
                    muteStatus = "未静音（手动关闭）"
                }
                if (!allChannel && keepAwakeRequested) acquireScreenLock()
                state = CaptureState.STREAMING
                status = "已连接 $displayName"
                initVolumePanel()
                updateNotification("$status，$muteStatus")
                if (!allChannel) AlarmScheduler.schedule(this)
                // 每次连接成功开始记时，2 小时后自动断开（先恢复音量、释放防锁屏）
                handler.removeCallbacks(sessionTimeoutTask)
                handler.postDelayed(sessionTimeoutTask, SESSION_LIMIT_MS)
                Logger.i("Service", "连接成功，启动 2 小时连接时限计时")
            }
        }
        // 断线回调同样投递主线程，保证 stopAll 全部在主线程串行执行；代次失效的旧会话延迟断线不得误停新会话
        val transport: AudioTransport = when (mode) {
            MODE_DLNA -> DlnaSender(host, port, dlnaControl, dlnaRc.ifBlank { null }, displayName, onConnectedCb) { reason -> handler.post { if (sessionGen.get() == gen) stopAll(reason) } }
            MODE_AIRPLAY -> if (ap2) {
                AirPlay2Sender(
                    host, port, onConnectedCb,
                    { reason -> handler.post { if (sessionGen.get() == gen) stopAll(reason) } },
                    { cmd -> handleMediaCommand(cmd, gen) },
                )
            } else {
                RaopSender(host, port, onConnectedCb) { reason -> handler.post { if (sessionGen.get() == gen) stopAll(reason) } }
            }
            else -> UdpSender(host, port, onConnectedCb) { reason -> handler.post { if (sessionGen.get() == gen) stopAll(reason) } }
        }
        sender = transport
        // 必须先置 running 再启动传输：设备响应快时连接回调不能因 running 仍为 false 被丢弃
        running = true
        transport.start()

        captureThread = Thread({
            val buf = ByteArray(if (mode == MODE_AIRPLAY) 352 * 4 else Protocol.FRAME_BYTES)
            var readErrors = 0
            var lastReadMs = 0L
            var maxReadGapMs = 0L
            var gapOver20 = 0
            var readsInWindow = 0
            var lastReportMs = SystemClock.elapsedRealtime()
            var winPeak = 0
            var winSqSum = 0L
            var winSamples = 0L
            while (running) {
                val n = try {
                    readFrame(buf)
                } catch (e: Exception) {
                    if (running) Logger.e("Capture", "读取失败", e)
                    -1
                }
                if (n > 0) {
                    val nowMs = SystemClock.elapsedRealtime()
                    if (lastReadMs != 0L) {
                        val gap = nowMs - lastReadMs
                        if (gap > 20) gapOver20++
                        if (gap > maxReadGapMs) maxReadGapMs = gap
                    }
                    lastReadMs = nowMs
                    readsInWindow++
                    // 源电平诊断（缩放前测量）：峰值 0=手机播放器被停，RMS 偏低=被焦点压低，正常 7000~10000
                    if (DIAG_SOURCE_LEVEL) {
                        var i = 0
                        while (i + 1 < n) {
                            val s = (buf[i].toInt() and 0xFF) or (buf[i + 1].toInt() shl 8)
                            val a = if (s < 0) -s else s
                            if (a > winPeak) winPeak = a
                            winSqSum += s.toLong() * s
                            winSamples++
                            i += 2
                        }
                    }
                    // 软件音量：接收端不支持音量服务时（PC/旧RAOP/无RenderingControl的DLNA），按比例缩放 PCM
                    val p = volumePercent
                    if (!volumeReceiverControl && p < 100) applyGain(buf, n, p)
                    // 读 volatile sender：静默重连期间指向新 Sender，握手完成前 sendAudio 自动丢弃
                    sender?.sendAudio(buf, n)
                    readErrors = 0
                    if (nowMs - lastReportMs >= 2000) {
                        val rms = if (winSamples > 0) kotlin.math.sqrt(winSqSum.toDouble() / winSamples).toInt() else 0
                        val levelSuffix = if (DIAG_SOURCE_LEVEL) " 源峰值 $winPeak RMS $rms" else ""
                        Logger.i(
                            "Capture",
                            "读取 ${readsInWindow} 次/2s 间隔超20ms ${gapOver20} 次 最大间隔 ${maxReadGapMs}ms$levelSuffix"
                        )
                        readsInWindow = 0
                        gapOver20 = 0
                        maxReadGapMs = 0
                        winPeak = 0
                        winSqSum = 0
                        winSamples = 0
                        lastReportMs = nowMs
                    }
                } else if (n < 0) {
                    if (allChannel) {
                        // 全通道采集源（ShellAudioServer/adbd）断开是确定性终止：立即停止，
                        // 否则会停留在 STREAMING 无声空转，直到 2 小时上限才退出。
                        Logger.w("Capture", "全通道采集已断开（读取返回 $n），停止会话")
                        handler.post { if (sessionGen.get() == gen && running) stopAll("全通道采集已断开，请检查无线调试状态") }
                        break
                    }
                    readErrors++
                    if (readErrors == 1 || readErrors % 50 == 0) {
                        Logger.w("Capture", "读取返回 $n（累计 $readErrors 次）")
                    }
                    try {
                        Thread.sleep(20)
                    } catch (_: InterruptedException) {
                        // 停止时 interrupt 唤醒，退出循环
                    }
                }
            }
        }, "dbao-capture").apply { priority = Thread.MAX_PRIORITY }
        captureThread?.start()
    }

    /**
     * 接收端媒体命令处理（仅 AirPlay2）：小爱唤醒时音箱把渲染器静音/挂起并发 paus，说完发 play，
     * 但渲染器常卡死不恢复出声（会话内 re-RECORD/re-SETUP 均救不活）。策略：收到 play 即静默整段重连，
     * paus 后超时未收到 play 也兜底重连。不暂停手机音乐、不动音箱音量、不降 PCM。
     */
    private fun handleMediaCommand(cmd: String, gen: Long) {
        handler.post {
            if (sessionGen.get() != gen || !running || state != CaptureState.STREAMING) return@post
            if (mode != MODE_AIRPLAY || !ap2 || connAllChannel) return@post
            when (cmd) {
                "paus" -> {
                    Logger.i("Service", "接收端命令 paus（小爱唤醒），等待 play 或超时后静默重连恢复出声")
                    pausFallbackTask?.let { handler.removeCallbacks(it) }
                    val t = Runnable { silentReconnect("paus 超时未收到 play") }
                    pausFallbackTask = t
                    handler.postDelayed(t, PAUS_FALLBACK_MS)
                }
                "play" -> {
                    Logger.i("Service", "接收端命令 play（小爱说完），触发静默重连恢复出声")
                    pausFallbackTask?.let { handler.removeCallbacks(it) }
                    pausFallbackTask = null
                    silentReconnect("收到 play")
                }
                // dvlc 等音量通知忽略
            }
        }
    }

    /**
     * 静默整段重连：彻底关闭旧 Sender（RTSP+事件 TCP+UDP）强制音箱释放卡死的渲染器，延迟 400ms 后
     * 用已存 host:port 新建 Sender 走 transient 握手。采集线程/投影/无线调试全程不断，约 0.3~0.5s 恢复出声。
     * 与失败的会话内 re-SETUP（复用旧会话被 400 拒）本质不同：新实例=新会话=新 streamConnId/新 socket。
     */
    private fun silentReconnect(trigger: String) {
        if (mode != MODE_AIRPLAY || !ap2 || connAllChannel) return
        if (!running || state != CaptureState.STREAMING) return
        if (!reconnectGuard.compareAndSet(false, true)) return
        val gen = sessionGen.get()
        val myGen = reconnectGen.incrementAndGet()
        val displayName = targetName.ifBlank { connHost }
        Logger.i("Service", "静默重连开始（$trigger），目标 $displayName(${connHost}:${connPort})")
        status = "正在恢复出声…"
        updateNotification("$status，$muteStatus")
        // 看门狗：握手卡死时超时释放守卫并复位状态，避免永久卡在「正在恢复出声」
        val watchdog = Runnable {
            if (reconnectGen.get() == myGen && reconnectGuard.get()) {
                reconnectGuard.set(false)
                Logger.w("Service", "静默重连超时，释放守卫")
                if (sessionGen.get() == gen && running && state == CaptureState.STREAMING) {
                    status = "已连接 $displayName"
                    updateNotification("$status，$muteStatus")
                }
            }
        }
        handler.postDelayed(watchdog, RECONNECT_WATCHDOG_MS)
        Thread {
            try {
                try { sender?.stop() } catch (_: Exception) {}
                Thread.sleep(400)
                if (sessionGen.get() != gen || !running || reconnectGen.get() != myGen) {
                    handler.removeCallbacks(watchdog)
                    if (reconnectGen.get() == myGen) reconnectGuard.set(false)
                    return@Thread
                }
                val newSender = AirPlay2Sender(
                    connHost, connPort,
                    { _ ->
                        handler.post {
                            handler.removeCallbacks(watchdog)
                            if (reconnectGen.get() == myGen) reconnectGuard.set(false)
                            if (sessionGen.get() != gen || !running) return@post
                            state = CaptureState.STREAMING
                            status = "已连接 $displayName（已恢复出声）"
                            // 新握手默认 60%，回设用户当前面板音量，保持重连前后一致
                            if (volumeReceiverControl) {
                                val s = sender
                                val p = volumePercent
                                try {
                                    volumeExecutor.execute {
                                        try { (s as? AirPlay2Sender)?.setVolumeDb(percentToDb(p)) } catch (_: Exception) {}
                                    }
                                } catch (_: java.util.concurrent.RejectedExecutionException) {}
                            }
                            updateNotification("$status，$muteStatus")
                            Logger.i("Service", "静默重连成功，恢复出声")
                        }
                    },
                    { reason ->
                        handler.post {
                            handler.removeCallbacks(watchdog)
                            if (reconnectGen.get() == myGen) reconnectGuard.set(false)
                            if (sessionGen.get() == gen && running) {
                                Logger.w("Service", "静默重连失败：$reason")
                                stopAll("恢复出声失败：$reason")
                            }
                        }
                    },
                    { cmd -> handleMediaCommand(cmd, gen) },
                )
                sender = newSender
                newSender.start()
            } catch (e: Exception) {
                handler.removeCallbacks(watchdog)
                if (reconnectGen.get() == myGen) reconnectGuard.set(false)
                Logger.w("Service", "静默重连异常：${e.message}")
                handler.post {
                    if (sessionGen.get() == gen && running && state == CaptureState.STREAMING) {
                        status = "已连接 $displayName"
                        updateNotification("$status，$muteStatus")
                    }
                }
            }
        }.start()
    }

    /** 连接期间守护媒体音量：被外部改回非零就立即压回 0。 */
    private fun startVolumeGuard() {
        if (volumeObserver != null) return
        val observer = object : ContentObserver(handler) {
            override fun onChange(selfChange: Boolean) {
                enforceMute()
            }
        }
        try {
            contentResolver.registerContentObserver(
                Settings.System.getUriFor("volume_music"), false, observer
            )
            volumeObserver = observer
            Logger.i("Volume", "音量守卫已注册")
        } catch (e: Exception) {
            Logger.e("Volume", "音量守卫注册失败", e)
        }
    }

    private fun stopVolumeGuard() {
        val observer = volumeObserver ?: return
        try {
            contentResolver.unregisterContentObserver(observer)
        } catch (_: Exception) {
        }
        volumeObserver = null
        Logger.i("Volume", "音量守卫已注销")
    }

    private fun enforceMute() {
        if (!running || !VolumeGuard.isMuted(this)) return
        val now = SystemClock.elapsedRealtime()
        if (now - lastEnforceMs < 400) return
        val am = getSystemService(AudioManager::class.java)
        val current = am.getStreamVolume(AudioManager.STREAM_MUSIC)
        if (current == 0) return
        am.setStreamVolume(AudioManager.STREAM_MUSIC, 0, 0)
        lastEnforceMs = now
        Logger.w("Volume", "检测到音量被改到 $current，已压回 0")
    }

    private fun stopAll(reason: String, finishService: Boolean = true) {
        // 原子守卫：主线程与传输线程可能同时触发停止，避免双重释放
        if (!stopGuard.compareAndSet(false, true)) return
        running = false
        allChannelActive = false
        // 递增代次：使上一会话残留的后台异步回调失效，不再回写状态或顶掉新会话
        sessionGen.incrementAndGet()
        // 复位静默重连：使旧重连线程/看门狗失效，取消 paus 兜底任务
        reconnectGen.incrementAndGet()
        reconnectGuard.set(false)
        pausFallbackTask?.let { handler.removeCallbacks(it) }
        pausFallbackTask = null

        Logger.i("Service", "停止：$reason")

        handler.removeCallbacks(heartbeatTask)
        handler.removeCallbacks(sessionTimeoutTask)
        muteRetryActive = false
        handler.removeCallbacks(muteRetryTask)
        stopVolumeGuard()

        // 先 rec.stop()：READ_BLOCKING 阻塞在 native 层，interrupt 唤不醒，只有 stop 能解除阻塞
        val rec = record
        record = null
        try {
            if (rec != null && rec.recordingState == AudioRecord.RECORDSTATE_RECORDING) rec.stop()
        } catch (_: Exception) {
        }
        // 全通道：关闭套接字与 ADB shell 流，解除采集线程的 socket 阻塞并终止 ShellAudioServer。
        // 关闭 TLS/套接字属网络操作，放后台线程执行，避免主线程 NetworkOnMainThreadException 或卡顿。
        // 摘除与后台线程的登记同步，防交错覆盖；并 interrupt 连接线程立即中止 mDNS 等待。
        val wc = synchronized(wirelessLock) {
            val w = wirelessClose
            wirelessClose = null
            w
        }
        wirelessThread?.interrupt()
        if (wc != null) {
            Thread { try { wc.invoke() } catch (_: Exception) {} }.start()
        }

        // 先恢复音量再做其余资源清理，缩短全程静音的时间
        val restored = VolumeGuard.restore(this, reason)

        try {
            sender?.stop()
        } catch (_: Exception) {
        }
        sender = null

        val ct = captureThread
        captureThread = null
        try {
            ct?.interrupt()
        } catch (_: Exception) {
        }
        // 有界等待采集线程退出，再释放 AudioRecord，避免采集线程仍在 read 时 release 崩溃
        try {
            ct?.join(500)
        } catch (_: Exception) {
        }
        try {
            rec?.release()
        } catch (_: Exception) {
        }

        val vd = virtualDisplay
        virtualDisplay = null
        try {
            vd?.release()
        } catch (_: Exception) {
        }

        val proj = projection
        projection = null
        try {
            proj?.unregisterCallback(projectionCallback)
            proj?.stop()
        } catch (_: Exception) {
        }

        releaseLocks()

        state = CaptureState.STOPPED
        status = "已停止：" + reason
        muteStatus = if (restored >= 0) "音量已恢复到 $restored" else ""
        Logger.i("Service", "已停止，恢复音量结果 $restored")

        if (finishService) {
            if (VolumeGuard.isMuted(this)) {
                // 后台 setStreamVolume 可能被系统拒绝（如 OPPO）：先前台弹框恢复（已有悬浮窗/后台弹出权限），
                // 弹框失败/锁屏中仍由下面的独立恢复服务兜底
                VolumeRestoreActivity.launch(this, reason)
                // 投影已结束，mediaProjection 前台服务会被系统回收，无法继续监听解锁。
                // 交给独立的 specialUse 恢复服务（START_STICKY）在解锁后恢复残留静音。
                Logger.w("Service", "音量尚未恢复，交由独立恢复服务在解锁后恢复")
                AlarmScheduler.schedule(this)
                VolumeRecoveryService.start(this)
            } else {
                AlarmScheduler.cancel(this)
            }
            stopForegroundCompat()
            stopSelf()
        }
        stopGuard.set(false)
    }

    override fun onDestroy() {
        // 仅当会话仍活跃时才收尾：正常停止后 stopAll 已写入真实原因，
        // 此处再无条件 stopAll 会把状态覆盖成「服务销毁」，读屏永远播不到真实停止/错误原因。
        if (running || state == CaptureState.CONNECTING) {
            stopAll("服务销毁", finishService = false)
        }
        volumeExecutor.shutdownNow()
        if (instance === this) instance = null
        super.onDestroy()
    }

    override fun onTaskRemoved(rootIntent: Intent?) {
        if (running || state == CaptureState.CONNECTING) {
            stopAll("任务被移除")
        }
        super.onTaskRemoved(rootIntent)
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private fun acquireLocks() {
        try {
            val pm = getSystemService(PowerManager::class.java)
            wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "dbao:capture").apply {
                setReferenceCounted(false)
                acquire(8L * 60 * 60 * 1000)
            }
            val wm = applicationContext.getSystemService(WifiManager::class.java)
            wifiLock = wm.createWifiLock(WifiManager.WIFI_MODE_FULL_LOW_LATENCY, "dbao:wifi").apply {
                setReferenceCounted(false)
                acquire()
            }
            Logger.i("Service", "已持有 CPU 与 Wi-Fi 锁")
        } catch (e: Exception) {
            Logger.e("Service", "获取锁失败", e)
        }
    }

    /**
     * 只在握手成功后调用：连接中不拦锁屏，断线或停止时由 releaseLocks 释放。
     * Android 12+ 后台屏幕唤醒锁（SCREEN_DIM/BRIGHT_WAKE_LOCK）已弃用且常被系统忽略，
     * 改用 1×1 透明悬浮窗 + FLAG_KEEP_SCREEN_ON：非弃用、后台真正有效，不遮挡画面、不拦截触摸。
     * 需要“显示在其他应用上层”权限；未授予时记录提示，不强行弹窗。
     */
    private fun acquireScreenLock() {
        // stopAll 可能已在本 runnable 入队后执行完，此处必须再判 running，
        // 否则会在停止后添加常亮悬浮窗且再无人移除（releaseLocks 已先跑完）。
        if (!running) return
        if (keepAwakeView != null) return
        if (!Settings.canDrawOverlays(this)) {
            Logger.w("Service", "未授予悬浮窗权限，无法防止自动锁屏；请在设置里允许本应用显示在其他应用上层")
            return
        }
        try {
            val wm = getSystemService(WindowManager::class.java)
            val view = View(this)
            val params = WindowManager.LayoutParams(
                1, 1,
                WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
                WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                    WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                    WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON,
                PixelFormat.TRANSLUCENT
            ).apply {
                gravity = Gravity.TOP or Gravity.START
            }
            wm.addView(view, params)
            keepAwakeView = view
            Logger.i("Service", "连接已建立，开启屏幕常亮（悬浮窗 KEEP_SCREEN_ON），串流期间不会自动锁屏")
        } catch (e: Exception) {
            Logger.e("Service", "开启屏幕常亮失败", e)
        }
    }

    private fun releaseLocks() {
        val overlay = keepAwakeView
        keepAwakeView = null
        if (overlay != null) {
            handler.post {
                try {
                    getSystemService(WindowManager::class.java).removeView(overlay)
                } catch (_: Exception) {
                }
            }
        }
        try {
            if (wakeLock?.isHeld == true) wakeLock?.release()
        } catch (_: Exception) {
        }
        wakeLock = null
        try {
            if (wifiLock?.isHeld == true) wifiLock?.release()
        } catch (_: Exception) {
        }
        wifiLock = null
    }

    private fun createChannel() {
        val channel = NotificationChannel(
            CHANNEL_ID, "音频传输", NotificationManager.IMPORTANCE_LOW
        )
        channel.description = "手机音频转发到电脑时的常驻通知"
        getSystemService(NotificationManager::class.java).createNotificationChannel(channel)
    }

    private fun buildNotification(text: String): Notification {
        val stopIntent = Intent(this, CaptureService::class.java).setAction(ACTION_STOP)
        val flags = PendingIntent.FLAG_UPDATE_CURRENT or
                (if (Build.VERSION.SDK_INT >= 23) PendingIntent.FLAG_IMMUTABLE else 0)
        // 用 getForegroundService：进程被后台回收后点残留通知仍能拉起服务进前台再停止，
        // getService 会被 Android 8+ 后台启动限制静默拒绝，导致通知按钮失效。
        val stopPending = PendingIntent.getForegroundService(this, 2, stopIntent, flags)
        return Notification.Builder(this, CHANNEL_ID)
            .setContentTitle("手机音频转发")
            .setContentText(text)
            .setSmallIcon(android.R.drawable.ic_media_play)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .addAction(Notification.Action.Builder(null, "停止", stopPending).build())
            .build()
    }

    private fun startForegroundCompat(text: String, allChannel: Boolean) {
        val notification = buildNotification(text)
        // SPECIAL_USE 为 API 34 新增类型；低版本走两参 startForeground（类型由 manifest 声明），
        // 与 VolumeRecoveryService 保持一致，避免传入未知类型位的兼容风险。
        if (Build.VERSION.SDK_INT >= 34) {
            val type = if (allChannel) ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
            else ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION
            startForeground(NOTIF_ID, notification, type)
        } else {
            startForeground(NOTIF_ID, notification)
        }
    }

    private fun updateNotification(text: String) {
        try {
            if (state == CaptureState.STREAMING) {
                getSystemService(NotificationManager::class.java).notify(NOTIF_ID, buildVolumeNotification(text))
            } else {
                getSystemService(NotificationManager::class.java).notify(NOTIF_ID, buildNotification(text))
            }
        } catch (_: Exception) {
        }
    }

    // ------------------------------ 通知栏音量面板 ------------------------------

    /** 连接成功后初始化音量面板：能调接收端就调接收端，否则用发送端软件增益。 */
    private fun initVolumePanel() {
        volumeReceiverControl = when {
            mode == MODE_DLNA -> dlnaRc.isNotBlank()
            mode == MODE_AIRPLAY -> ap2
            else -> false
        }
        // AirPlay 默认 60%（ap2 握手发 -24dB 与此一致，AirPlay1 走软件增益）；
        // PC 默认 60%（软件增益）；DLNA 读音箱真实音量，读取失败回退 50%；
        // 无音量服务的 DLNA 设备走软件增益，从 100% 起
        volumePercent = when {
            mode == MODE_AIRPLAY -> 60
            mode == MODE_PC -> 60
            mode == MODE_DLNA && volumeReceiverControl -> 50
            else -> 100
        }
        volumeUserAdjusted = false
        Logger.i("Volume", "音量面板就绪 初始 $volumePercent% 接收端控制=$volumeReceiverControl")
        if (mode == MODE_DLNA && volumeReceiverControl) {
            // 读音箱真实音量作为初始值（网络操作放后台线程）
            val s = sender
            val gen = sessionGen.get()
            try {
                volumeExecutor.execute {
                    if (sessionGen.get() != gen) return@execute
                    val v = try { (s as? DlnaSender)?.getVolume() } catch (_: Exception) { null }
                    if (v != null) handler.post {
                        if (sessionGen.get() == gen && running && state == CaptureState.STREAMING && !volumeUserAdjusted) {
                            volumePercent = v.coerceIn(0, 100)
                            updateNotification("$status，$muteStatus")
                            Logger.i("Volume", "读到音箱当前音量 $volumePercent%")
                        }
                    }
                }
            } catch (_: java.util.concurrent.RejectedExecutionException) {
                // 线程池已关闭：跳过初始音量读取，保留回退默认值
            }
        }
    }

    /** 面板加减：步进 5%（AirPlay 合 3dB）。不播报；失败回退面板值。通知按钮与应用内按钮共用。 */
    private fun applyVolumeDelta(delta: Int) {
        val old = volumePercent
        val new = (old + delta).coerceIn(0, 100)
        if (new == old) return
        applyVolume(new, old)
    }

    /** 应用内音量滑条设置绝对百分比（0-100）。与通知按钮同一套接收端/软件增益逻辑。 */
    private fun applyVolumeAbsolute(target: Int) {
        val old = volumePercent
        val new = target.coerceIn(0, 100)
        if (new == old) return
        applyVolume(new, old)
    }

    private fun applyVolume(new: Int, old: Int) {
        // 断线瞬间（0–400ms 刷新窗口内）操作可能复活已移除的常驻通知或撞上已关闭的线程池，先做状态守卫
        if (!running || state != CaptureState.STREAMING) return
        volumeUserAdjusted = true
        volumePercent = new
        updateNotification("$status，$muteStatus")
        Logger.i("Volume", "面板音量 $old → $new（接收端控制=$volumeReceiverControl）")
        if (!volumeReceiverControl) return // 软件增益在采集循环即时生效
        val s = sender
        val gen = sessionGen.get()
        try {
            volumeExecutor.execute {
                if (sessionGen.get() != gen) return@execute // 跨会话不覆盖新连接音量
                val ok = try {
                    when (s) {
                        is DlnaSender -> s.setVolume(new)
                        is AirPlay2Sender -> s.setVolumeDb(percentToDb(new))
                        else -> true
                    }
                } catch (_: Exception) { false }
                if (!ok) handler.post {
                    if (sessionGen.get() == gen && running && volumePercent == new) {
                        volumePercent = old
                        updateNotification("$status，$muteStatus")
                    }
                    Logger.w("Volume", "接收端音量设置失败，面板回退 $old%")
                }
            }
        } catch (_: java.util.concurrent.RejectedExecutionException) {
            // 服务正在销毁、线程池已 shutdownNow：忽略本次音量提交，避免主线程崩溃
        }
    }

    /** 面板百分比 → AirPlay 分贝：0=-144（静音），其余线性映射 -60..0，60%=-24dB 与握手初值一致 */
    private fun percentToDb(p: Int): Double = if (p <= 0) -144.0 else -60.0 + p * 0.6

    /** 16bit 小端 PCM 按百分比原地缩放（p<100 只会衰减，不会溢出） */
    private fun applyGain(buf: ByteArray, n: Int, p: Int) {
        var i = 0
        while (i + 1 < n) {
            val sample = (buf[i].toInt() and 0xFF) or (buf[i + 1].toInt() shl 8)
            val v = sample * p / 100
            buf[i] = (v and 0xFF).toByte()
            buf[i + 1] = (v shr 8).toByte()
            i += 2
        }
    }

    /** 串流中的常驻通知：标准标题 + 自定义音量行（减 / 进度条 / 百分比 / 加），保留停止动作。 */
    private fun buildVolumeNotification(text: String): Notification {
        val flags = PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        val views = android.widget.RemoteViews(packageName, R.layout.notif_volume)
        views.setTextViewText(R.id.vol_text, "$volumePercent%")
        views.setProgressBar(R.id.vol_progress, 100, volumePercent, false)
        views.setContentDescription(R.id.vol_progress, "当前音量百分之$volumePercent")
        views.setOnClickPendingIntent(
            R.id.btn_minus,
            PendingIntent.getForegroundService(this, 3, Intent(this, CaptureService::class.java).setAction(ACTION_VOL_DOWN), flags)
        )
        views.setOnClickPendingIntent(
            R.id.btn_plus,
            PendingIntent.getForegroundService(this, 4, Intent(this, CaptureService::class.java).setAction(ACTION_VOL_UP), flags)
        )
        val stopPending = PendingIntent.getForegroundService(
            this, 2, Intent(this, CaptureService::class.java).setAction(ACTION_STOP), flags
        )
        val builder = Notification.Builder(this, CHANNEL_ID)
            .setContentTitle("手机音频转发")
            .setContentText(text)
            .setSmallIcon(android.R.drawable.ic_media_play)
            .setOngoing(true)
            // 更新时不再当作新提醒（声音/振动/heads-up 会抢占无障碍焦点）；
            // 配合固定布局让 SystemUI 走 reapply 复用视图，尽量保住读屏焦点以便连续点加减。
            .setOnlyAlertOnce(true)
            .setStyle(Notification.DecoratedCustomViewStyle())
            .setCustomContentView(views)
            .setCustomBigContentView(views)
        // AirPlay2 专属：小爱唤醒后音箱可能卡死无声，提供一键恢复出声（静默重连），读屏可聚焦
        if (mode == MODE_AIRPLAY && ap2) {
            val restorePending = PendingIntent.getForegroundService(
                this, 5, Intent(this, CaptureService::class.java).setAction(ACTION_RESTORE), flags
            )
            builder.addAction(Notification.Action.Builder(null, "恢复出声", restorePending).build())
        }
        return builder.addAction(Notification.Action.Builder(null, "停止", stopPending).build()).build()
    }

    private fun stopForegroundCompat() {
        try {
            stopForeground(STOP_FOREGROUND_REMOVE)
        } catch (_: Exception) {
        }
    }
}