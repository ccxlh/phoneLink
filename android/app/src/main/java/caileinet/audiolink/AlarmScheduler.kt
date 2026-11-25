package caileinet.audiolink

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Build

/**
 * 进程被杀时的兜底：每 30 秒由系统唤醒一次接收器，检查音量是否残留静音。
 */
object AlarmScheduler {

    private const val REQUEST_CODE = 3001

    private fun pendingIntent(ctx: Context): PendingIntent {
        val intent = Intent(ctx, WatchdogReceiver::class.java)
        val flags = PendingIntent.FLAG_UPDATE_CURRENT or
                (if (Build.VERSION.SDK_INT >= 23) PendingIntent.FLAG_IMMUTABLE else 0)
        return PendingIntent.getBroadcast(ctx, REQUEST_CODE, intent, flags)
    }

    fun schedule(ctx: Context) {
        try {
            val am = ctx.getSystemService(AlarmManager::class.java)
            val pi = pendingIntent(ctx)
            val triggerAt = System.currentTimeMillis() + 30_000
            if (Build.VERSION.SDK_INT >= 23) {
                am.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, triggerAt, pi)
            } else {
                am.set(AlarmManager.RTC_WAKEUP, triggerAt, pi)
            }
        } catch (_: Exception) {
        }
    }

    fun cancel(ctx: Context) {
        try {
            ctx.getSystemService(AlarmManager::class.java).cancel(pendingIntent(ctx))
        } catch (_: Exception) {
        }
    }
}
