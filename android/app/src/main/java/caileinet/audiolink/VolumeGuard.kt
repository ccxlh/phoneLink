package caileinet.audiolink

import android.content.Context
import android.media.AudioManager

/**
 * 音量守卫：只有确认连通后才静音，任何可能的退出路径都要恢复。
 * 状态持久化，避免进程被杀后音量停在 0。
 */
object VolumeGuard {

    private const val PREFS = "audiolink_volume"
    private const val KEY_MUTED = "muted"
    private const val KEY_ORIGINAL = "original"
    private const val KEY_LAST_ALIVE = "lastAlive"

    private fun prefs(ctx: Context) = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    private fun audio(ctx: Context) =
        ctx.getSystemService(Context.AUDIO_SERVICE) as AudioManager

    /** 静音，返回是否真的接管了音量。原本就是 0 时不接管，避免误恢复成有声。 */
    fun mute(ctx: Context): Boolean {
        val am = audio(ctx)
        return try {
            val current = am.getStreamVolume(AudioManager.STREAM_MUSIC)
            if (current <= 0) return false
            prefs(ctx).edit()
                .putBoolean(KEY_MUTED, true)
                .putInt(KEY_ORIGINAL, current)
                .putLong(KEY_LAST_ALIVE, System.currentTimeMillis())
                .apply()
            am.setStreamVolume(AudioManager.STREAM_MUSIC, 0, 0)
            true
        } catch (e: Exception) {
            false
        }
    }

    fun restore(ctx: Context) {
        val p = prefs(ctx)
        if (!p.getBoolean(KEY_MUTED, false)) return
        val original = p.getInt(KEY_ORIGINAL, 0)
        try {
            if (original > 0) {
                audio(ctx).setStreamVolume(AudioManager.STREAM_MUSIC, original, 0)
            }
        } catch (_: Exception) {
        }
        p.edit().putBoolean(KEY_MUTED, false).remove(KEY_ORIGINAL).apply()
    }

    fun isMuted(ctx: Context): Boolean = prefs(ctx).getBoolean(KEY_MUTED, false)

    fun heartbeat(ctx: Context) {
        prefs(ctx).edit().putLong(KEY_LAST_ALIVE, System.currentTimeMillis()).apply()
    }

    fun lastAlive(ctx: Context): Long = prefs(ctx).getLong(KEY_LAST_ALIVE, 0L)
}
