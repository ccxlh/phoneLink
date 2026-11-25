package caileinet.audiolink

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo
import android.media.AudioAttributes
import android.media.AudioFormat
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
import android.util.Log

class CaptureService : Service() {

    companion object {
        private const val TAG = "PhoneAudioLink"

        const val EXTRA_RESULT_CODE = "resultCode"
        const val EXTRA_RESULT_DATA = "resultData"
        const val EXTRA_HOST = "host"
        const val EXTRA_PORT = "port"
        const val EXTRA_MUTE = "mute"

        const val ACTION_STOP = "caileinet.audiolink.STOP"
        const val CHANNEL_ID = "capture"
        const val NOTIF_ID = 1001

        @Volatile
        var status: String = "未开始"
            private set
    }

    private var projection: MediaProjection? = null
    private var record: AudioRecord? = null
    private var sender: UdpSender? = null
    private var captureThread: Thread? = null
    private var wakeLock: PowerManager.WakeLock? = null
    private var wifiLock: WifiManager.WifiLock? = null
    private val handler = Handler(Looper.getMainLooper())

    @Volatile private var running = false
    @Volatile private var cleaning = false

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
            // 用户从系统快捷设置撤掉投屏，或系统回收：必须立即恢复音量
            stopAll("投影被系统停止")
        }
    }

    override fun onCreate() {
        super.onCreate()
        createChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            stopAll("用户停止")
            return START_NOT_STICKY
        }

        // 服务被系统重启但拿不到投影令牌，无法采集，先恢复音量再退出
        if (intent == null || !intent.hasExtra(EXTRA_RESULT_DATA)) {
            Log.w(TAG, "服务启动缺少投影令牌，恢复音量后退出")
            VolumeGuard.restore(this)
            stopSelf()
            return START_NOT_STICKY
        }

        val host = intent.getStringExtra(EXTRA_HOST) ?: ""
        val port = intent.getIntExtra(EXTRA_PORT, Protocol.PORT)
        val muteOnConnect = intent.getBooleanExtra(EXTRA_MUTE, true)
        val resultCode = intent.getIntExtra(EXTRA_RESULT_CODE, 0)
        val resultData: Intent? = if (Build.VERSION.SDK_INT >= 33) {
            intent.getParcelableExtra(EXTRA_RESULT_DATA, Intent::class.java)
        } else {
            @Suppress("DEPRECATION")
            intent.getParcelableExtra(EXTRA_RESULT_DATA)
        }

        startForegroundCompat("正在连接 $host")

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
            // Android 14 起每个投影实例必须且只能创建一次虚拟显示
            proj.createVirtualDisplay(
                "dbao-audio", 2, 2, 160,
                android.hardware.display.DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
                null, null, null
            )

            val config = AudioPlaybackCaptureConfiguration.Builder(proj)
                .addMatchingUsage(AudioAttributes.USAGE_MEDIA)
                .addMatchingUsage(AudioAttributes.USAGE_GAME)
                .addMatchingUsage(AudioAttributes.USAGE_UNKNOWN)
                .build()

            val format = AudioFormat.Builder()
                .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                .setSampleRate(Protocol.SAMPLE_RATE)
                .setChannelMask(AudioFormat.CHANNEL_IN_STEREO)
                .build()

            val minBuf = AudioRecord.getMinBufferSize(
                Protocol.SAMPLE_RATE,
                AudioFormat.CHANNEL_IN_STEREO,
                AudioFormat.ENCODING_PCM_16BIT
            )
            val bufferBytes = maxOf(minBuf * 4, Protocol.FRAME_BYTES * 20)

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

            val udp = UdpSender(
                host = host,
                port = port,
                onConnected = {
                    // 只有 PC 确认握手成功才静音；实验开关可关闭，用于验证静音是否影响捕获电平
                    if (muteOnConnect) {
                        val muted = VolumeGuard.mute(this)
                        status = if (muted) "已连接 $host，已静音本机" else "已连接 $host"
                    } else {
                        status = "已连接 $host，未静音本机"
                    }
                    updateNotification(status)
                    AlarmScheduler.schedule(this)
                },
                onDisconnected = { reason ->
                    stopAll(reason)
                }
            )
            sender = udp
            udp.start()

            running = true
            status = "正在连接 $host"
            updateNotification(status)

            captureThread = Thread({
                val buf = ByteArray(Protocol.FRAME_BYTES)
                while (running) {
                    val n = try {
                        rec.read(buf, 0, buf.size, AudioRecord.READ_BLOCKING)
                    } catch (e: Exception) {
                        if (running) Log.w(TAG, "读取失败：" + e.message)
                        -1
                    }
                    if (n > 0) {
                        udp.sendAudio(buf, n)
                    } else if (n < 0) {
                        Thread.sleep(20)
                    }
                }
            }, "dbao-capture").apply { priority = Thread.MAX_PRIORITY }
            captureThread?.start()

        } catch (e: Exception) {
            Log.e(TAG, "启动采集失败", e)
            stopAll("启动失败：" + (e.message ?: ""))
        }
    }

    private fun stopAll(reason: String) {
        if (cleaning) return
        cleaning = true
        running = false

        handler.removeCallbacks(heartbeatTask)
        AlarmScheduler.cancel(this)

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

        // 任何退出路径都恢复音量
        VolumeGuard.restore(this)
        releaseLocks()

        status = "已停止：" + reason
        Log.i(TAG, "停止：" + reason)
        stopForegroundCompat()
        stopSelf()
        cleaning = false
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
            wifiLock = wm.createWifiLock(WifiManager.WIFI_MODE_FULL_HIGH_PERF, "dbao:wifi").apply {
                setReferenceCounted(false)
                acquire()
            }
        } catch (e: Exception) {
            Log.w(TAG, "获取锁失败：" + e.message)
        }
    }

    private fun releaseLocks() {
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
        if (Build.VERSION.SDK_INT >= 29) {
            startForeground(
                NOTIF_ID, notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION
            )
        } else {
            startForeground(NOTIF_ID, notification)
        }
    }

    private fun updateNotification(text: String) {
        try {
            getSystemService(NotificationManager::class.java).notify(NOTIF_ID, buildNotification(text))
        } catch (_: Exception) {
        }
    }

    private fun stopForegroundCompat() {
        try {
            if (Build.VERSION.SDK_INT >= 24) stopForeground(STOP_FOREGROUND_REMOVE)
            else @Suppress("DEPRECATION") stopForeground(true)
        } catch (_: Exception) {
        }
    }
}
