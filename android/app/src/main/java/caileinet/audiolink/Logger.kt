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
     * 准备用于系统分享的导出文件（始终生成独立副本，绝不直接分享正在写的会话文件）：
     * - 没有非空日志返回 null；
     * - 不论一个还是多个会话文件，都把内容写入 files/logs/log-export-*.txt（多个时带文件名分隔）。
     * 原始会话日志一律保留：系统分享无法确认目标是否真正读到，提前清空会造成日志丢失。
     * 导出文件由 cleanupOldExports 在超过保护期后清理。
     */
    fun prepareShareFile(ctx: Context): File? {
        // 锁内只做本地快照与导出文件写入（快），MediaStore IPC/磁盘拷贝移到锁外，避免阻塞采集/网络线程日志
        val export: File? = synchronized(lock) {
            val files = logDir(ctx)
                .listFiles { f -> f.isFile && f.name.startsWith("session-") && f.name.endsWith(".log") }
                ?.sortedBy { it.name }
                ?.filter { it.length() > 0 } ?: emptyList()
            if (files.isEmpty()) return null
            val sb = StringBuilder()
            for (f in files) {
                sb.append("=== ").append(f.name).append(" ===\n")
                try {
                    sb.append(f.readText())
                } catch (_: Exception) {
                }
                sb.append('\n')
            }
            val e = File(
                logDir(ctx),
                "log-export-" + SimpleDateFormat("yyyyMMdd-HHmmss", Locale.getDefault()).format(Date()) + ".txt"
            )
            try {
                e.writeText(sb.toString())
                e
            } catch (ex: Exception) {
                Log.w(TAG, "导出日志失败", ex)
                null
            }
        }
        if (export != null) copyToPublicDownloads(ctx, export)
        return export
    }

    /** 另存一份到公共 Download/PhoneAudioLink，便于 adb 直接 pull 排查；失败不影响分享。 */
    private fun copyToPublicDownloads(ctx: Context, export: File) {
        try {
            val values = android.content.ContentValues().apply {
                put(android.provider.MediaStore.Downloads.DISPLAY_NAME, export.name)
                put(android.provider.MediaStore.Downloads.MIME_TYPE, "text/plain")
                put(
                    android.provider.MediaStore.Downloads.RELATIVE_PATH,
                    android.os.Environment.DIRECTORY_DOWNLOADS + "/PhoneAudioLink"
                )
            }
            val uri = ctx.contentResolver.insert(
                android.provider.MediaStore.Downloads.EXTERNAL_CONTENT_URI, values
            ) ?: return
            ctx.contentResolver.openOutputStream(uri)?.use { out ->
                export.inputStream().use { it.copyTo(out) }
            }
            prunePublicDownloads(ctx)
        } catch (e: Exception) {
            Log.w(TAG, "公共副本写入失败（忽略）", e)
        }
    }

    /**
     * 公共 Download/PhoneAudioLink 仅保留最新 5 份本应用导出副本，避免长期堆积。
     * 严格限定 RELATIVE_PATH 与 log-export- 前缀，只删本应用生成的调试副本；保留时间戳命名以兼容 adb 取最新日志。
     */
    private fun prunePublicDownloads(ctx: Context) {
        try {
            val resolver = ctx.contentResolver
            val collection = android.provider.MediaStore.Downloads.EXTERNAL_CONTENT_URI
            val relPath = android.os.Environment.DIRECTORY_DOWNLOADS + "/PhoneAudioLink/"
            val ids = ArrayList<Long>()
            resolver.query(
                collection,
                arrayOf(android.provider.MediaStore.Downloads._ID),
                "${android.provider.MediaStore.Downloads.RELATIVE_PATH}=? AND ${android.provider.MediaStore.Downloads.DISPLAY_NAME} LIKE ?",
                arrayOf(relPath, "log-export-%"),
                "${android.provider.MediaStore.Downloads.DATE_MODIFIED} DESC"
            )?.use { c ->
                val idIdx = c.getColumnIndexOrThrow(android.provider.MediaStore.Downloads._ID)
                while (c.moveToNext()) ids.add(c.getLong(idIdx))
            }
            ids.drop(5).forEach { id ->
                try {
                    resolver.delete(android.content.ContentUris.withAppendedId(collection, id), null, null)
                } catch (_: Exception) {
                }
            }
        } catch (_: Exception) {
        }
    }

    /**
     * 清理历史分享遗留的导出文件（log-export-*.txt）。
     * 只清理最后修改时间超过保护期的文件：目标应用异步读取，
     * 分享后立刻重启或再次分享时，上一份导出可能仍在被读取，不能删。
     */
    fun cleanupOldExports(ctx: Context, minAgeMs: Long = 5L * 60 * 1000) {
        synchronized(lock) {
            val now = System.currentTimeMillis()
            logDir(ctx).listFiles { f -> f.isFile && f.name.startsWith("log-export-") }
                ?.forEach {
                    try {
                        if (now - it.lastModified() >= minAgeMs) it.delete()
                    } catch (_: Exception) {
                    }
                }
        }
    }

    fun path(): String = file?.absolutePath ?: ""
}
