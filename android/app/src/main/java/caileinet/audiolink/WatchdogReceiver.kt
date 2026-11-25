package caileinet.audiolink

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent

class WatchdogReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        Logger.init(context)
        if (!VolumeGuard.isMuted(context)) return
        val last = VolumeGuard.lastAlive(context)
        val now = System.currentTimeMillis()
        if (now - last > 40_000) {
            Logger.w("Watchdog", "服务心跳过期（${now - last}ms），恢复音量")
            VolumeGuard.restore(context, "看门狗")
        } else {
            AlarmScheduler.schedule(context)
        }
    }
}
