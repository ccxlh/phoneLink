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
            if (VolumeGuard.isKeyguardLocked(context)) {
                // 锁屏时系统拒绝后台改音量，restore 必然失败；交给恢复服务监听解锁，
                // 看门狗放宽到 60s 兜底，避免每 15s 唤醒 CPU 空转。
                VolumeRecoveryService.start(context)
                if (VolumeGuard.isMuted(context)) AlarmScheduler.schedule(context, 60_000)
                return
            }
            Logger.w("Watchdog", "服务已不在运行（上次心跳 ${now - last}ms 前），恢复音量")
            VolumeGuard.restore(context, "看门狗")
        }
        if (VolumeGuard.isMuted(context)) AlarmScheduler.schedule(context)
    }
}
