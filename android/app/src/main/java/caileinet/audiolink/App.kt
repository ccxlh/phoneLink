package caileinet.audiolink

import android.app.Application
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter

/**
 * 进程入口。任何原因启动进程时先做一次音量自检：
 * 若持久化里还留着"静音未恢复"的记录，立刻恢复，避免音量永久停在 0。
 * 同时常驻监听解锁与亮屏，在锁屏状态下写入失败时，等解锁后重试恢复。
 */
class App : Application() {

    private var unlockReceiver: BroadcastReceiver? = null

    override fun onCreate() {
        super.onCreate()
        Logger.init(this)
        val restored = VolumeGuard.restore(this, "进程启动自检")
        if (restored >= 0) Logger.i("Volume", "进程启动自检恢复了音量 $restored")
        registerUnlockReceiver()
    }

    private fun registerUnlockReceiver() {
        try {
            val receiver = object : BroadcastReceiver() {
                override fun onReceive(context: Context, intent: Intent?) {
                    val action = intent?.action ?: return

                    // 灭屏后系统会停止媒体投影，这里先主动收尾，保证音量一定恢复
                    if (action == Intent.ACTION_SCREEN_OFF) {
                        // 全通道（无线调试 REMOTE_SUBMIX）模式不依赖投影，息屏/锁屏持续转发，不停止
                        if (CaptureService.allChannelActive) {
                            Logger.i("App", "屏幕关闭，全通道模式持续转发，不停止")
                            return
                        }
                        Logger.i("App", "收到屏幕关闭，连接状态 " + CaptureService.state)
                        val s = CaptureService.state
                        if (s == CaptureState.STREAMING || s == CaptureState.CONNECTING) {
                            Logger.w("App", "屏幕关闭，主动停止连接并恢复音量")
                            try {
                                context.startService(
                                    Intent(context, CaptureService::class.java)
                                        .setAction(CaptureService.ACTION_STOP)
                                        .putExtra(CaptureService.EXTRA_STOP_REASON, "屏幕关闭")
                                )
                            } catch (e: Exception) {
                                Logger.e("App", "主动停止失败", e)
                            }
                        }
                        return
                    }

                    if (!VolumeGuard.isMuted(context)) return
                    if (CaptureService.state == CaptureState.STREAMING ||
                        CaptureService.state == CaptureState.CONNECTING
                    ) return
                    Logger.w("Volume", "$action 收到，连接不在运行，尝试恢复音量")
                    VolumeGuard.restore(context, "亮屏或解锁重试")
                }
            }
            val filter = IntentFilter().apply {
                addAction(Intent.ACTION_SCREEN_OFF)
                addAction(Intent.ACTION_USER_PRESENT)
                addAction(Intent.ACTION_SCREEN_ON)
            }
            if (android.os.Build.VERSION.SDK_INT >= 33) {
                registerReceiver(receiver, filter, Context.RECEIVER_NOT_EXPORTED)
            } else {
                @Suppress("DEPRECATION")
                registerReceiver(receiver, filter)
            }
            unlockReceiver = receiver
        } catch (e: Exception) {
            Logger.e("App", "注册解锁监听失败", e)
        }
    }
}
