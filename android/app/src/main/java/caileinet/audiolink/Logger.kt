package caileinet.audiolink

import android.content.Context
import android.util.Log
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 会话日志：写入应用私有目录 files/logs/session-*.log，同时输出 logcat。
 * 停止时可整体读出复制到剪贴板，然后清空。
 */
object Logger {

    private const val TAG = "PhoneAudioLink"
    private const val DIR = "logs"
    private val lock = Any()
    private val stamp = SimpleDateFormat("HH:mm:ss.SSS", Locale.getDefault())
    private var file: File? = null

    fun init(ctx: Context) {
        synchronized(lock) {
            if (file != null) return
            val dir = File(ctx.filesDir, DIR)
            if (!dir.exists()) dir.mkdirs()
            val name = "session-" + SimpleDateFormat("yyyyMMdd-HHmmss", Locale.getDefault()).format(Date()) + ".log"
            file = File(dir, name)
            try {
                file?.writeText("")
            } catch (e: Exception) {
                Log.w(TAG, "日志文件创建失败", e)
            }
        }
    }

    fun i(tag: String, message: String) {
        Log.i(TAG, "[$tag] $message")
        append("I", tag, message)
    }

    fun w(tag: String, message: String) {
        Log.w(TAG, "[$tag] $message")
        append("W", tag, message)
    }

    fun e(tag: String, message: String, tr: Throwable? = null) {
        Log.e(TAG, "[$tag] $message", tr)
        append("E", tag, message + (tr?.let { " | " + it.javaClass.simpleName + ": " + it.message } ?: ""))
    }

    private fun append(level: String, tag: String, message: String) {
        synchronized(lock) {
            val f = file ?: return
            try {
                f.appendText("${stamp.format(Date())} $level [$tag] $message\n")
            } catch (_: Exception) {
            }
        }
    }

    fun readAll(): String {
        synchronized(lock) {
            val f = file ?: return ""
            return try {
                f.readText()
            } catch (_: Exception) {
                ""
            }
        }
    }

    fun clear() {
        synchronized(lock) {
            try {
                file?.writeText("")
            } catch (_: Exception) {
            }
        }
    }

    fun path(): String = file?.absolutePath ?: ""

    /** 读取最近一次不是当前会话、且有内容的日志文件，返回 文件名 to 内容 */
    fun readLatestPrevious(ctx: Context): Pair<String, String>? {
        synchronized(lock) {
            val dir = File(ctx.filesDir, DIR)
            if (!dir.exists()) return null
            val currentName = file?.name
            val files = dir.listFiles { f ->
                f.isFile && f.name.startsWith("session-") && f.name.endsWith(".log")
            } ?: return null
            for (f in files.sortedByDescending { it.name }) {
                if (f.name == currentName) continue
                val text = try {
                    f.readText()
                } catch (_: Exception) {
                    ""
                }
                if (text.isNotBlank()) return f.name to text
            }
            return null
        }
    }
}
