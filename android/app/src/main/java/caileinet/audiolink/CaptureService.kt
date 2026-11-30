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
import java.util.concurrent.atomic.AtomicBoolean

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
        const val EXTRA_AP2 = "ap2"

        const val MODE_PC = "pc"
        const val MODE_DLNA = "dlna"
        const val MODE_AIRPLAY = "airplay"

        const val ACTION_STOP = "caileinet.audiolink.STOP"
        const val EXTRA_STOP_REASON = "stopReason"
        const val CHANNEL_ID = "capture"
        const val NOTIF_ID = 1001

        @Volatile var state: CaptureState = CaptureState.IDLE
            private set
        @Volatile var status: String = "未开始"
            private set
        @Volatile var muteStatus: String = ""
            private set
        /** PC 墙钟减手机墙钟，毫秒 */
        @Volatile var clockOffsetMs: Long = 0
            private set
    }

    private var projection: MediaProjection? = null
    private var record: AudioRecord? = null
    private var sender: AudioTransport? = null
    private var captureThread: Thread? = null
    private var mode = MODE_PC
    private var targetName = ""
    private var dlnaControl = ""
    private var ap2 = false
    private var wakeLock: PowerManager.WakeLock? = null
    private var wifiLock: WifiManager.WifiLock? = null
    @Volatile private var keepAwakeView: View? = null
    private var keepAwakeRequested = false
    private var volumeObserver: ContentObserver? = null
    private val handler = Handler(Looper.getMainLooper())

    @Volatile private var running = false
    private val stopGuard = AtomicBoolean(false)
    @Volatile private var lastEnforceMs = 0L
    private var virtualDisplay: android.hardware.display.VirtualDisplay? = null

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

    private val projectionCallback = object : MediaProjection.Callback() {
        override fun onStop() {
            stopAll("投影被系统停止")
        }
    }

    override fun onCreate() {
        super.onCreate()
        Logger.init(applicationContext)
        createChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            val reason = intent.getStringExtra(EXTRA_STOP_REASON) ?: "用户停止"
            stopAll(reason)
            return START_NOT_STICKY
        }

        if (intent == null || !intent.hasExtra(EXTRA_RESULT_DATA)) {
            Logger.w("Service", "启动缺少投影令牌，恢复音量后退出")
            VolumeGuard.restore(this, "服务被重启但无令牌")
            state = CaptureState.IDLE
            stopSelf()
            return START_NOT_STICKY
        }

        // 已有会话在运行时收到新启动：先完整停止旧会话（释放采集/投影/锁），避免资源叠加泄漏。
        // finishService=false：不能 stopSelf，否则系统会销毁刚开始的新会话。
        if (running) {
            Logger.w("Service", "已有会话在运行，先停止旧会话再启动新会话")
            stopAll("重新启动", finishService = false)
        }

        Logger.startNewSession(applicationContext)
        val host = intent.getStringExtra(EXTRA_HOST) ?: ""
        val port = intent.getIntExtra(EXTRA_PORT, Protocol.PORT)
        val muteOnConnect = intent.getBooleanExtra(EXTRA_MUTE, true)
        keepAwakeRequested = intent.getBooleanExtra(EXTRA_KEEP_AWAKE, true)
        mode = intent.getStringExtra(EXTRA_MODE) ?: MODE_PC
        targetName = intent.getStringExtra(EXTRA_TARGET_NAME) ?: ""
        dlnaControl = intent.getStringExtra(EXTRA_DLNA_CONTROL) ?: ""
        ap2 = intent.getBooleanExtra(EXTRA_AP2, false)
        val displayName = if (mode == MODE_PC) host else targetName.ifBlank { host }
        val resultCode = intent.getIntExtra(EXTRA_RESULT_CODE, 0)
        val resultData: Intent? = if (Build.VERSION.SDK_INT >= 33) {
            intent.getParcelableExtra(EXTRA_RESULT_DATA, Intent::class.java)
        } else {
            @Suppress("DEPRECATION")
            intent.getParcelableExtra(EXTRA_RESULT_DATA)
        }

        startForegroundCompat("正在连接 $displayName")
        state = CaptureState.CONNECTING
        status = "正在连接 $displayName"
        muteStatus = ""
        Logger.i("Service", "启动 模式=$mode 目标=$displayName($host:$port) 连接后静音=$muteOnConnect")

        if (resultData == null) {
            stopAll("投影数据缺失")
            return START_NOT_STICKY
        }

        acquireLocks()
        beginCapture(resultCode, resultData, host, port, muteOnConnect)
        handler.post(heartbeatTask)
        return START_NOT_STICKY
    }

    private fun beginCapture(resultCode: Int, resultData: Intent, host: String, port: Int, muteOnConnect: Boolean) {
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

            val displayName = if (mode == MODE_PC) host else targetName.ifBlank { host }
            val onConnectedCb: (Long) -> Unit = { pcClockMs ->
                // 统一投递到主线程，与 stopAll 串行执行，彻底消除跨线程竞态；
                // 停止已发起时不再二次静音/改状态，避免把刚恢复的音量又压回 0
                handler.post {
                    if (!running) return@post
                    clockOffsetMs = if (pcClockMs > 0) pcClockMs - System.currentTimeMillis() else 0
                    if (pcClockMs > 0) {
                        Logger.i("Sync", "PC 墙钟 $pcClockMs，手机 ${System.currentTimeMillis()}，差值 ${clockOffsetMs}ms")
                    }
                    if (muteOnConnect) {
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
                    if (keepAwakeRequested) acquireScreenLock()
                    state = CaptureState.STREAMING
                    status = "已连接 $displayName"
                    updateNotification("$status，$muteStatus")
                    AlarmScheduler.schedule(this)
                }
            }
            // 断线回调同样投递主线程，保证 stopAll 全部在主线程串行执行
            val transport: AudioTransport = when (mode) {
                MODE_DLNA -> DlnaSender(host, port, dlnaControl, displayName, onConnectedCb) { reason -> handler.post { stopAll(reason) } }
                MODE_AIRPLAY -> if (ap2) {
                    AirPlay2Sender(host, port, onConnectedCb) { reason -> handler.post { stopAll(reason) } }
                } else {
                    RaopSender(host, port, onConnectedCb) { reason -> handler.post { stopAll(reason) } }
                }
                else -> UdpSender(host, port, onConnectedCb) { reason -> handler.post { stopAll(reason) } }
            }
            sender = transport
            // 必须先置 running 再启动传输：设备响应快时连接回调不能因 running 仍为 false 被丢弃
            running = true
            transport.start()

            captureThread = Thread({
                val buf = ByteArray(frameBytes)
                var readErrors = 0
                var lastReadMs = 0L
                var maxReadGapMs = 0L
                var gapOver20 = 0
                var readsInWindow = 0
                var lastReportMs = SystemClock.elapsedRealtime()
                while (running) {
                    val n = try {
                        rec.read(buf, 0, buf.size, AudioRecord.READ_BLOCKING)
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
                        transport.sendAudio(buf, n)
                        readErrors = 0
                        if (nowMs - lastReportMs >= 2000) {
                            Logger.i(
                                "Capture",
                                "读取 ${readsInWindow} 次/2s 间隔超20ms ${gapOver20} 次 最大间隔 ${maxReadGapMs}ms"
                            )
                            readsInWindow = 0
                            gapOver20 = 0
                            maxReadGapMs = 0
                            lastReportMs = nowMs
                        }
                    } else if (n < 0) {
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

        } catch (e: Exception) {
            Logger.e("Service", "启动采集失败", e)
            stopAll("启动失败：" + (e.message ?: ""))
        }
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

        Logger.i("Service", "停止：$reason")

        handler.removeCallbacks(heartbeatTask)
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
        stopAll("服务销毁")
        super.onDestroy()
    }

    override fun onTaskRemoved(rootIntent: Intent?) {
        stopAll("任务被移除")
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
        val stopPending = PendingIntent.getService(this, 2, stopIntent, flags)
        return Notification.Builder(this, CHANNEL_ID)
            .setContentTitle("手机音频转发")
            .setContentText(text)
            .setSmallIcon(android.R.drawable.ic_media_play)
            .setOngoing(true)
            .addAction(Notification.Action.Builder(null, "停止", stopPending).build())
            .build()
    }

    private fun startForegroundCompat(text: String) {
        val notification = buildNotification(text)
        startForeground(NOTIF_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION)
    }

    private fun updateNotification(text: String) {
        try {
            getSystemService(NotificationManager::class.java).notify(NOTIF_ID, buildNotification(text))
        } catch (_: Exception) {
        }
    }

    private fun stopForegroundCompat() {
        try {
            stopForeground(STOP_FOREGROUND_REMOVE)
        } catch (_: Exception) {
        }
    }
}
