package caileinet.audiolink

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Log

/**
 * 系统音量是持久化的：如果被杀时停在 0，重启后仍是 0。开机必须自检一次。
 */
class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        if (intent?.action != Intent.ACTION_BOOT_COMPLETED) return
        if (VolumeGuard.isMuted(context)) {
            Log.w("PhoneAudioLink", "开机自检：发现残留静音，恢复音量")
            VolumeGuard.restore(context)
        }
    }
}
