package caileinet.audiolink

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Log

class WatchdogReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        if (!VolumeGuard.isMuted(context)) return
        val last = VolumeGuard.lastAlive(context)
        val now = System.currentTimeMillis()
        if (now - last > 40_000) {
            // 服务已不再更新心跳，说明进程可能已被杀，立即恢复音量
            Log.w("PhoneAudioLink", "看门狗：服务心跳过期，恢复音量")
            VolumeGuard.restore(context)
        } else {
            // 服务还活着，排下一次检查
            AlarmScheduler.schedule(context)
        }
    }
}
