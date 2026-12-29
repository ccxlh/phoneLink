package caileinet.audiolink

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.widget.Toast

/**
 * 前台弹框恢复音量。
 *
 * 部分机型（如 OPPO）在应用处于后台时拒绝 setStreamVolume：2 小时到期自动断开、
 * PC 无响应 / DLNA / AirPlay 异常断开时，应用在后台恢复被静音的媒体音量会一直失败。
 * 本应用已持有悬浮窗与后台弹出窗口权限，需要恢复音量时拉起本透明界面把进程带回前台，
 * 前台写入成功后自行关闭。独立任务栈 + 不进最近任务，关闭后回到用户原来的界面。
 * 锁屏中不拉起（系统同样拒绝改音量），仍由 VolumeRecoveryService 解锁后兜底。
 */
class VolumeRestoreActivity : Activity() {

    private val handler = Handler(Looper.getMainLooper())
    private var attempts = 0
    private var done = false

    private val attempt: Runnable = Runnable {
        if (done || isFinishing) return@Runnable
        if (VolumeGuard.isKeyguardLocked(this)) {
            finish()
            return@Runnable
        }
        val restored = VolumeGuard.restore(this, "前台弹框恢复")
        attempts++
        if (restored >= 0 || !VolumeGuard.isMuted(this)) {
            done = true
            if (restored >= 0) {
                Logger.i("Volume", "前台弹框恢复音量成功 $restored（第 $attempts 次尝试）")
                Toast.makeText(this, "媒体音量已恢复", Toast.LENGTH_SHORT).show()
            }
            AlarmScheduler.cancel(this)
            finish()
        } else if (attempts >= MAX_ATTEMPTS) {
            Logger.w("Volume", "前台弹框恢复仍未生效，交由恢复服务兜底")
            finish()
        } else {
            handler.postDelayed(attempt, RETRY_MS)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        Logger.i("Volume", "前台弹框已拉起，准备恢复媒体音量")
    }

    override fun onResume() {
        super.onResume()
        // 回到前台稍等片刻再写入，确保进程已处于前台状态
        handler.postDelayed(attempt, 200)
    }

    override fun onPause() {
        super.onPause()
        handler.removeCallbacks(attempt)
    }

    override fun onDestroy() {
        done = true
        handler.removeCallbacks(attempt)
        super.onDestroy()
    }

    companion object {
        private const val MAX_ATTEMPTS = 8
        private const val RETRY_MS = 500L
        private const val LAUNCH_COOLDOWN_MS = 10_000L

        @Volatile private var lastLaunchMs = 0L

        /** 需要恢复音量且后台写入失败时拉起；无残留静音/锁屏中/冷却期内跳过。失败不影响既有兜底。 */
        fun launch(ctx: Context, reason: String) {
            if (!VolumeGuard.isMuted(ctx)) return
            if (VolumeGuard.isKeyguardLocked(ctx)) return
            val now = SystemClock.elapsedRealtime()
            if (now - lastLaunchMs < LAUNCH_COOLDOWN_MS) return
            lastLaunchMs = now
            try {
                ctx.startActivity(
                    Intent(ctx, VolumeRestoreActivity::class.java)
                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                )
                Logger.i("Volume", "后台恢复失败，拉起前台弹框恢复音量。原因 $reason")
            } catch (e: Exception) {
                Logger.w("Volume", "拉起前台弹框失败（依赖恢复服务兜底）：${e.message}")
            }
        }
    }
}