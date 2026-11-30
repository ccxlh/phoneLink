package caileinet.audiolink

import android.content.Context
import android.media.AudioManager

/**
 * 音量守卫。串音与恢复都必须可追溯、可回滚：
 * - 静音前把原值、上限、我们设置的值写入持久化（同步提交，防止进程被杀时丢失）；
 * - 静音后立即回读校验，失败就回滚标记并报告；
 * - 恢复时如果当前值不是我们设的 0（说明用户手动改过），只清标记不覆盖用户操作。
 */
object VolumeGuard {

    private const val PREFS = "audiolink_volume"
    private const val KEY_MUTED = "muted"
    private const val KEY_ORIGINAL = "original"
    private const val KEY_MAX = "max"
    private const val KEY_LAST_ALIVE = "lastAlive"
    private const val KEY_MUTED_AT = "mutedAt"

    enum class MuteResult { MUTED, ALREADY_SILENT, FAILED }

    private fun prefs(ctx: Context) = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    private fun audio(ctx: Context) = ctx.getSystemService(Context.AUDIO_SERVICE) as AudioManager

    fun mute(ctx: Context): MuteResult {
        val am = audio(ctx)
        return try {
            val current = am.getStreamVolume(AudioManager.STREAM_MUSIC)
            val max = am.getStreamMaxVolume(AudioManager.STREAM_MUSIC)
            if (current <= 0) {
                Logger.i("Volume", "当前已经是静音（0/$max），不接管")
                return MuteResult.ALREADY_SILENT
            }
            booleanCommit(ctx, true, current, max)
            am.setStreamVolume(AudioManager.STREAM_MUSIC, 0, 0)
            val readback = am.getStreamVolume(AudioManager.STREAM_MUSIC)
            Logger.i("Volume", "静音：原值 $current/$max，设置 0，回读 $readback")
            if (readback != 0) {
                booleanCommit(ctx, false, 0, max)
                Logger.w("Volume", "静音失败，系统拒绝把音量压到 0")
                MuteResult.FAILED
            } else {
                MuteResult.MUTED
            }
        } catch (e: Exception) {
            Logger.e("Volume", "静音异常", e)
            try {
                booleanCommit(ctx, false, 0, am.getStreamMaxVolume(AudioManager.STREAM_MUSIC))
            } catch (_: Exception) {
            }
            MuteResult.FAILED
        }
    }

    private fun booleanCommit(ctx: Context, muted: Boolean, original: Int, max: Int) {
        val editor = prefs(ctx).edit()
        if (muted) {
            editor.putBoolean(KEY_MUTED, true)
                .putInt(KEY_ORIGINAL, original)
                .putInt(KEY_MAX, max)
                .putLong(KEY_MUTED_AT, System.currentTimeMillis())
        } else {
            editor.putBoolean(KEY_MUTED, false)
                .remove(KEY_ORIGINAL)
                .remove(KEY_MAX)
        }
        // 同步提交：进程被强杀时也不能丢
        editor.commit()
    }

    /** @return 恢复到的音量，未做恢复返回 -1。写入未生效时保留标记，等下次重试 */
    fun restore(ctx: Context, reason: String): Int {
        val p = prefs(ctx)
        if (!p.getBoolean(KEY_MUTED, false)) return -1
        val am = audio(ctx)
        val locked = isKeyguardLocked(ctx)
        return try {
            val original = p.getInt(KEY_ORIGINAL, 0)
            val savedMax = p.getInt(KEY_MAX, 0)
            val currentMax = am.getStreamMaxVolume(AudioManager.STREAM_MUSIC)
            val current = am.getStreamVolume(AudioManager.STREAM_MUSIC)
            // 极端异常设备返回上限 <=0 时 coerceIn(1, currentMax) 会抛异常，直接放弃本次恢复
            if (currentMax <= 0) {
                Logger.w("Volume", "恢复跳过：当前设备音量上限异常 $currentMax。原因 $reason")
                return -1
            }
            if (current != 0) {
                Logger.w("Volume", "恢复跳过：当前已是 $current，判定用户手动改过，清除标记。原因 $reason")
                clearFlag(ctx)
                return -1
            }
            if (original <= 0) {
                Logger.w("Volume", "恢复跳过：记录的原值 $original 不合法，清除标记。原因 $reason")
                clearFlag(ctx)
                return -1
            }
            // 切换输出设备后最大音量可能变小（如外放 160 级→耳机 15 级），按比例折算并夹紧，
            // 避免原值大于新上限时永久卡在恢复重试里。
            val target = if (savedMax > 0) {
                (original.toLong() * currentMax / savedMax).toInt().coerceIn(1, currentMax)
            } else {
                original.coerceIn(1, currentMax)
            }
            am.setStreamVolume(AudioManager.STREAM_MUSIC, target, 0)
            val readback = am.getStreamVolume(AudioManager.STREAM_MUSIC)
            if (readback == target) {
                Logger.i("Volume", "恢复成功：设置 $target/$currentMax（原值 $original/$savedMax），回读 $readback，锁屏中=$locked。原因 $reason")
                clearFlag(ctx)
                readback
            } else {
                Logger.w("Volume", "恢复未生效：想设 $target/$currentMax，回读 $readback，锁屏中=$locked，保留标记等下次重试。原因 $reason")
                -1
            }
        } catch (e: Exception) {
            Logger.e("Volume", "恢复异常，锁屏中=$locked，保留标记等下次重试。原因 $reason", e)
            -1
        }
    }

    fun isKeyguardLocked(ctx: Context): Boolean = try {
        val km = ctx.getSystemService(Context.KEYGUARD_SERVICE) as android.app.KeyguardManager
        km.isKeyguardLocked
    } catch (_: Exception) {
        false
    }

    private fun clearFlag(ctx: Context) {
        prefs(ctx).edit().putBoolean(KEY_MUTED, false).remove(KEY_ORIGINAL).remove(KEY_MAX).commit()
    }

    fun isMuted(ctx: Context): Boolean = prefs(ctx).getBoolean(KEY_MUTED, false)

    fun heartbeat(ctx: Context) {
        prefs(ctx).edit().putLong(KEY_LAST_ALIVE, System.currentTimeMillis()).apply()
    }

    fun lastAlive(ctx: Context): Long = prefs(ctx).getLong(KEY_LAST_ALIVE, 0L)

    fun mutedAt(ctx: Context): Long = prefs(ctx).getLong(KEY_MUTED_AT, 0L)
}
