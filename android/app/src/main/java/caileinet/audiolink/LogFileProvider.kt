package caileinet.audiolink

import android.content.ContentProvider
import android.content.ContentValues
import android.database.Cursor
import android.database.MatrixCursor
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.provider.OpenableColumns
import java.io.File

/**
 * 只读文件提供者，仅用于把应用私有目录里的日志通过 content:// URI 交给系统分享面板。
 * 不引入 androidx，自行实现最小 ContentProvider。URI 路径即相对 filesDir 的路径，
 * 例如 content://caileinet.audiolink.logfiles/logs/session-xxx.log。
 * 做了路径校验，禁止越出 filesDir。
 * query 必须返回文件名与大小：很多接收应用先查元数据再取流，返回 null 会被判成「拿不到文件」。
 */
class LogFileProvider : ContentProvider() {

    override fun onCreate(): Boolean = true

    private fun resolve(uri: Uri): File? {
        val ctx = context ?: return null
        val rel = uri.path?.trimStart('/') ?: return null
        if (rel.isEmpty()) return null
        return try {
            val base = ctx.filesDir.canonicalFile
            // 只允许分享 logs 子目录（会话日志与导出副本），不暴露 filesDir 下其他私有文件
            val logsBase = File(base, "logs").canonicalFile
            val target = File(base, rel).canonicalFile
            if (!target.path.startsWith(logsBase.path + File.separator)) return null
            if (!target.exists() || !target.isFile) return null
            target
        } catch (_: java.io.IOException) {
            // canonicalFile 可能抛 IO 异常，query/openFile 不应因此崩溃
            null
        }
    }

    override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor? {
        val target = resolve(uri) ?: return null
        return try {
            ParcelFileDescriptor.open(target, ParcelFileDescriptor.MODE_READ_ONLY)
        } catch (_: java.io.IOException) {
            // 文件可能刚被清理或不可读，返回 null 让接收方判失败，而非崩溃
            null
        }
    }

    override fun query(uri: Uri, projection: Array<out String>?, selection: String?, selectionArgs: Array<out String>?, sortOrder: String?): Cursor? {
        val target = resolve(uri) ?: return null
        val cols = projection ?: arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE)
        val cursor = MatrixCursor(cols)
        val row = cursor.newRow()
        for (col in cols) {
            when (col) {
                OpenableColumns.DISPLAY_NAME -> row.add(target.name)
                OpenableColumns.SIZE -> row.add(target.length())
                else -> row.add(null)
            }
        }
        return cursor
    }

    override fun getType(uri: Uri): String {
        val path = uri.path ?: return "application/octet-stream"
        return when {
            path.endsWith(".zip") -> "application/zip"
            path.endsWith(".txt") || path.endsWith(".log") -> "text/plain"
            else -> "application/octet-stream"
        }
    }

    override fun insert(uri: Uri, values: ContentValues?): Uri? = null
    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?): Int = 0
    override fun update(uri: Uri, values: ContentValues?, selection: String?, selectionArgs: Array<out String>?): Int = 0
}