package caileinet.audiolink

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent

/**
 * 进程被杀时的兜底：系统唤醒后检查音量是否残留静音。
 * 服务仍在运行（同进程可读状态）时不干预，避免把正在静音中的音量恢复导致手机出声。
 */
class WatchdogReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        Logger.init(context)
        if (!VolumeGuard.isMuted(context)) return

        if (CaptureService.state != CaptureState.IDLE && CaptureService.state != CaptureState.STOPPED) {
            AlarmScheduler.schedule(context)
            return
        }

        val last = VolumeGuard.lastAlive(context)
        val now = System.currentTimeMillis()
        if (now - last > 12_000) {
            Logger.w("Watchdog", "服务已不在运行（上次心跳 ${now - last}ms 前），恢复音量")
            VolumeGuard.restore(context, "看门狗")
        }
        if (VolumeGuard.isMuted(context)) AlarmScheduler.schedule(context)
    }
}
