package caileinet.audiolink

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper

/**
 * 音量恢复服务。
 *
 * 手动锁屏时系统会终止媒体投影，而 mediaProjection 类型的前台服务在投影结束后会被系统回收，
 * 挂在它上面的解锁监听随之失效，残留的静音没人恢复。本服务用 specialUse 类型独立承担
 * “解锁后恢复残留静音”的职责：START_STICKY 保证被杀后由系统重启，重启后继续监听解锁与定时重试，
 * 恢复成功后才退出。锁屏期间系统拒绝改音量，故重试只在未锁屏时真正写入，避免无效调用刷屏。
 */
class VolumeRecoveryService : Service() {

    private val handler = Handler(Looper.getMainLooper())
    private var retry: Runnable? = null

    private val unlockReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent?) {
            val action = intent?.action ?: return
            if (action != Intent.ACTION_USER_PRESENT && action != Intent.ACTION_SCREEN_ON) return
            tryRestore("解锁监听")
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
        // 必须先无条件 startForeground：start() 用 startForegroundService 拉起，
        // 若未调用 startForeground 就 stopSelf，系统会抛 ForegroundServiceDidNotStartInTimeException 崩溃。
        val notif = buildNotification("等待解锁恢复音量")
        if (Build.VERSION.SDK_INT >= 34) {
            startForeground(NOTIF_ID, notif, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
        } else {
            startForeground(NOTIF_ID, notif)
        }
        if (!VolumeGuard.isMuted(this)) {
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
            return START_NOT_STICKY
        }
        Logger.i("Recovery", "音量恢复服务启动，等待解锁后恢复残留静音")
        startRetry()
        return START_STICKY
    }

    private fun startRetry() {
        if (retry != null) return
        val r = object : Runnable {
            override fun run() {
                if (!VolumeGuard.isMuted(this@VolumeRecoveryService)) {
                    retry = null
                    stopSelf()
                    return
                }
                // 锁屏期间写入会被系统拒绝，跳过以免无效调用与日志刷屏；解锁后再写
                if (!VolumeGuard.isKeyguardLocked(this@VolumeRecoveryService)) {
                    tryRestore("定时重试")
                    if (!VolumeGuard.isMuted(this@VolumeRecoveryService)) {
                        retry = null
                        return
                    }
                }
                handler.postDelayed(this, 3000)
            }
        }
        retry = r
        handler.postDelayed(r, 3000)
    }

    private fun tryRestore(reason: String) {
        if (!VolumeGuard.isMuted(this)) {
            stopSelf()
            return
        }
        val restored = VolumeGuard.restore(this, reason)
        if (restored >= 0 || !VolumeGuard.isMuted(this)) {
            Logger.i("Recovery", "音量已恢复，停止恢复服务")
            AlarmScheduler.cancel(this)
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
        } else {
            // 后台写入被系统拒绝（如 OPPO）：拉起前台弹框恢复；锁屏中/冷却期内自动跳过，不影响定时重试
            VolumeRestoreActivity.launch(this, reason)
        }
    }

    override fun onDestroy() {
        retry?.let { handler.removeCallbacks(it) }
        retry = null
        try {
            unregisterReceiver(unlockReceiver)
        } catch (_: Exception) {
        }
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private fun createChannel() {
        val channel = NotificationChannel(
            CaptureService.CHANNEL_ID, "音频传输", NotificationManager.IMPORTANCE_LOW
        )
        channel.description = "手机音频转发到电脑时的常驻通知"
        getSystemService(NotificationManager::class.java).createNotificationChannel(channel)
    }

    private fun buildNotification(text: String): Notification {
        return Notification.Builder(this, CaptureService.CHANNEL_ID)
            .setContentTitle("手机音频转发")
            .setContentText(text)
            .setSmallIcon(android.R.drawable.ic_media_play)
            .setOngoing(true)
            .build()
    }

    companion object {
        // 1002 已被 AdbPairingService 占用，同 ID 会互相顶掉通知
        private const val NOTIF_ID = 1003

        fun start(ctx: Context) {
            val intent = Intent(ctx, VolumeRecoveryService::class.java)
            try {
                if (Build.VERSION.SDK_INT >= 26) {
                    ctx.startForegroundService(intent)
                } else {
                    ctx.startService(intent)
                }
            } catch (e: Exception) {
                // Android 12+ 后台拉起前台服务可能抛 ForegroundServiceStartNotAllowedException，
                // 失败时依赖 AlarmScheduler 看门狗与 App 解锁广播兜底恢复。
                Logger.w("Recovery", "拉起恢复服务失败，依赖看门狗与解锁广播兜底：${e.message}")
            }
        }
    }
}