package caileinet.audiolink

import android.content.Context
import android.util.Log
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 会话日志：每次开始连接时新建 files/logs/session-*.log，同步追加写，进程被杀也不丢。
 * 停止不再自动复制或清空；由界面上的「获取日志」按钮把所有日志合并复制到剪贴板，
 * 复制成功后才删除日志文件。
 */
object Logger {

    private const val TAG = "PhoneAudioLink"
    private const val DIR = "logs"
    private const val MAX_FILE_BYTES = 1L * 1024 * 1024
    private const val MAX_FILES = 10
    private val lock = Any()
    private val stamp = SimpleDateFormat("HH:mm:ss.SSS", Locale.getDefault())
    private var file: File? = null
    private var appCtx: Context? = null

    private fun logDir(ctx: Context): File = File(ctx.filesDir, DIR).apply {
        if (!exists()) mkdirs()
    }

    fun init(ctx: Context) {
        synchronized(lock) {
            appCtx = ctx.applicationContext
            if (file != null) return
            newSessionLocked(ctx)
        }
    }

    /** 每次开始连接都新建一份日志文件，便于按会话区分 */
    fun startNewSession(ctx: Context) {
        synchronized(lock) {
            newSessionLocked(ctx)
        }
    }

    private fun newSessionLocked(ctx: Context) {
        val dir = logDir(ctx)
        val base = "session-" + SimpleDateFormat("yyyyMMdd-HHmmss", Locale.getDefault()).format(Date())
        var f = File(dir, "$base.log")
        var index = 2
        while (f.exists()) {
            f = File(dir, "$base-$index.log")
            index++
        }
        file = f
        try {
            f.writeText("")
        } catch (e: Exception) {
            Log.w(TAG, "日志文件创建失败", e)
        }
        pruneLocked(dir)
    }

    /** 文件总数超过上限时删除最旧的（按文件名即时间排序），保留当前正在写的文件。 */
    private fun pruneLocked(dir: File) {
        try {
            val cur = file
            val files = dir.listFiles { x -> x.isFile && x.name.startsWith("session-") && x.name.endsWith(".log") }
                ?.sortedBy { it.name } ?: return
            var excess = files.size - MAX_FILES
            for (f in files) {
                if (excess <= 0) break
                if (cur != null && f.absolutePath == cur.absolutePath) continue
                if (f.delete()) excess--
            }
        } catch (_: Exception) {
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
                // 单文件超过上限即滚到新文件，避免单个会话日志无限增长
                if (f.length() >= MAX_FILE_BYTES) {
                    val ctx = appCtx
                    if (ctx != null) newSessionLocked(ctx)
                }
            } catch (_: Exception) {
            }
        }
    }

    /** 返回 文件数、字符数、合并文本（按文件名排序，带文件名分隔） */
    fun readAllSessions(ctx: Context): Triple<Int, Int, String> {
        synchronized(lock) {
            val files = logDir(ctx)
                .listFiles { f -> f.isFile && f.name.startsWith("session-") && f.name.endsWith(".log") }
                ?.sortedBy { it.name } ?: emptyList()
            val sb = StringBuilder()
            var used = 0
            for (f in files) {
                val text = try {
                    f.readText()
                } catch (_: Exception) {
                    ""
                }
                if (text.isBlank()) continue
                used++
                sb.append("=== ").append(f.name).append(" ===\n").append(text).append('\n')
            }
            return Triple(used, sb.length, sb.toString())
        }
    }

    /** 复制成功后清空日志。当前正在写的文件只清空不删除，避免句柄失效 */
    fun deleteAllSessions(ctx: Context): Int {
        synchronized(lock) {
            val cur = file
            val files = logDir(ctx)
                .listFiles { f -> f.isFile && f.name.startsWith("session-") && f.name.endsWith(".log") } ?: return 0
            var count = 0
            for (f in files) {
                try {
                    if (cur != null && f.absolutePath == cur.absolutePath) {
                        f.writeText("")
                        count++
                    } else if (f.delete()) {
                        count++
                    }
                } catch (_: Exception) {
                }
            }
            return count
        }
    }

    /**
     * 准备用于系统分享的文件：
     * - 没有非空日志返回 null；
     * - 只有一个非空会话文件时直接返回该文件；
     * - 多个时把所有内容合并成 filesDir 下的一个 log-export-*.txt 再返回。
     * 返回 (待分享文件, 原始会话文件数)。
     */
    fun prepareShareFile(ctx: Context): Pair<File, Int>? {
        synchronized(lock) {
            val files = logDir(ctx)
                .listFiles { f -> f.isFile && f.name.startsWith("session-") && f.name.endsWith(".log") }
                ?.sortedBy { it.name }
                ?.filter { it.length() > 0 } ?: emptyList()
            if (files.isEmpty()) return null
            if (files.size == 1) return files[0] to 1
            val sb = StringBuilder()
            for (f in files) {
                sb.append("=== ").append(f.name).append(" ===\n")
                try {
                    sb.append(f.readText())
                } catch (_: Exception) {
                }
                sb.append('\n')
            }
            val export = File(
                ctx.filesDir,
                "log-export-" + SimpleDateFormat("yyyyMMdd-HHmmss", Locale.getDefault()).format(Date()) + ".txt"
            )
            return try {
                export.writeText(sb.toString())
                export to files.size
            } catch (e: Exception) {
                Log.w(TAG, "合并日志失败", e)
                null
            }
        }
    }

    /** 分享成功后清理：删除全部会话日志，并删除合并产生的临时文件（若有）。返回清理的会话文件数。 */
    fun cleanupAfterShare(ctx: Context, shared: File): Int {
        synchronized(lock) {
            val cleared = deleteAllSessions(ctx)
            try {
                if (shared.name.startsWith("log-export-") && shared.exists()) shared.delete()
            } catch (_: Exception) {
            }
            return cleared
        }
    }

    fun path(): String = file?.absolutePath ?: ""
}
