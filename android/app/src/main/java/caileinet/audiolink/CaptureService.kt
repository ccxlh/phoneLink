package caileinet.audiolink

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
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
    private var wakeLock: PowerManager.WakeLock? = null
    private var wifiLock: WifiManager.WifiLock? = null
    @Volatile private var keepAwakeView: View? = null
    private var keepAwakeRequested = false
    private var volumeObserver: ContentObserver? = null
    private val handler = Handler(Looper.getMainLooper())

    @Volatile private var running = false
    @Volatile private var cleaning = false
    @Volatile private var lastEnforceMs = 0L

    private val heartbeatTask = object : Runnable {
        override fun run() {
            if (!running) return
            if (VolumeGuard.isMuted(this@CaptureService)) {
                VolumeGuard.heartbeat(this@CaptureService)
            }
            handler.postDelayed(this, 5000)
        }
    }

    private val projectionCallback = object : MediaProjection.Callback() {
        override fun onStop() {
            stopAll("投影被系统停止")
        }
    }

    /**
     * 锁屏瞬间系统会拒绝改音量（setStreamVolume 回读仍为 0），导致音量残留。
     * 此时服务不退出，靠这个监听在解锁/亮屏时重试恢复，成功后再真正停止。
     */
    private val unlockReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent?) {
            val action = intent?.action ?: return
            if (action != Intent.ACTION_USER_PRESENT && action != Intent.ACTION_SCREEN_ON) return
            if (state != CaptureState.STOPPED || !VolumeGuard.isMuted(this@CaptureService)) return
            val restored = VolumeGuard.restore(this@CaptureService, "服务解锁重试")
            if (restored >= 0 || !VolumeGuard.isMuted(this@CaptureService)) {
                Logger.i("Service", "解锁后音量已恢复，停止服务")
                AlarmScheduler.cancel(this@CaptureService)
                stopForegroundCompat()
                stopSelf()
            }
        }
    }

    override fun onCreate() {
        super.onCreate()
        Logger.init(applicationContext)
        createChannel()
        val filter = IntentFilter().apply {
            addAction(Intent.ACTION_USER_PRESENT)
            addAction(Intent.ACTION_SCREEN_ON)
        }
        if (Build.VERSION.SDK_INT >= 33) {
            registerReceiver(unlockReceiver, filter, Context.RECEIVER_NOT_EXPORTED)
        } else {
            @Suppress("DEPRECATION")
            registerReceiver(unlockReceiver, filter)
        }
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

        Logger.startNewSession(applicationContext)
        val host = intent.getStringExtra(EXTRA_HOST) ?: ""
        val port = intent.getIntExtra(EXTRA_PORT, Protocol.PORT)
        val muteOnConnect = intent.getBooleanExtra(EXTRA_MUTE, true)
        keepAwakeRequested = intent.getBooleanExtra(EXTRA_KEEP_AWAKE, true)
        mode = intent.getStringExtra(EXTRA_MODE) ?: MODE_PC
        targetName = intent.getStringExtra(EXTRA_TARGET_NAME) ?: ""
        dlnaControl = intent.getStringExtra(EXTRA_DLNA_CONTROL) ?: ""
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
            proj.createVirtualDisplay(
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
                            muteStatus = "静音失败，系统拒绝"
                        }
                    }
                } else {
                    muteStatus = "未静音（手动关闭）"
                }
                if (keepAwakeRequested) handler.post { acquireScreenLock() }
                state = CaptureState.STREAMING
                status = "已连接 $displayName"
                updateNotification("$status，$muteStatus")
                AlarmScheduler.schedule(this)
            }
            val transport: AudioTransport = when (mode) {
                MODE_DLNA -> DlnaSender(host, port, dlnaControl, displayName, onConnectedCb) { reason -> stopAll(reason) }
                MODE_AIRPLAY -> RaopSender(host, port, onConnectedCb) { reason -> stopAll(reason) }
                else -> UdpSender(host, port, onConnectedCb) { reason -> stopAll(reason) }
            }
            sender = transport
            transport.start()

            running = true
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
                        Thread.sleep(20)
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

    private fun stopAll(reason: String) {
        if (cleaning) return
        cleaning = true
        running = false

        Logger.i("Service", "停止：$reason")

        handler.removeCallbacks(heartbeatTask)
        stopVolumeGuard()

        // 先恢复音量再做资源清理，缩短全程静音的时间
        val restored = VolumeGuard.restore(this, reason)

        try {
            sender?.stop()
        } catch (_: Exception) {
        }
        sender = null

        try {
            captureThread?.interrupt()
        } catch (_: Exception) {
        }
        captureThread = null

        val rec = record
        record = null
        try {
            if (rec != null) {
                if (rec.recordingState == AudioRecord.RECORDSTATE_RECORDING) rec.stop()
                rec.release()
            }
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

        // 恢复成功才取消看门狗；没恢复成功就继续排队重试，避免音量永久停在 0
        if (VolumeGuard.isMuted(this)) {
            Logger.w("Service", "音量尚未恢复，保留看门狗继续重试")
            AlarmScheduler.schedule(this)
        } else {
            AlarmScheduler.cancel(this)
        }

        state = CaptureState.STOPPED
        status = "已停止：" + reason
        muteStatus = if (restored >= 0) "音量已恢复到 $restored" else ""
        Logger.i("Service", "已停止，恢复音量结果 $restored")

        if (VolumeGuard.isMuted(this)) {
            // 音量没恢复（多为锁屏瞬间系统拒绝改音量）：保持前台服务存活，
            // 等解锁监听重试恢复，成功后再退出；同时保留看门狗兜底。
            Logger.w("Service", "音量尚未恢复，保持服务等待解锁重试")
            status = "等待解锁恢复音量"
            updateNotification(status)
            AlarmScheduler.schedule(this)
        } else {
            AlarmScheduler.cancel(this)
            stopForegroundCompat()
            stopSelf()
        }
        cleaning = false
    }

    override fun onDestroy() {
        try {
            unregisterReceiver(unlockReceiver)
        } catch (_: Exception) {
        }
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
