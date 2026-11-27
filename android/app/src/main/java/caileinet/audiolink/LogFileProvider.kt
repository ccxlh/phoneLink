package caileinet.audiolink

import android.content.ContentProvider
import android.content.ContentValues
import android.database.Cursor
import android.net.Uri
import android.os.ParcelFileDescriptor
import java.io.File

/**
 * 只读文件提供者，仅用于把应用私有目录里的日志通过 content:// URI 交给系统分享面板。
 * 不引入 androidx，自行实现最小 ContentProvider。URI 路径即相对 filesDir 的路径，
 * 例如 content://caileinet.audiolink.logfiles/logs/session-xxx.log。
 * 做了路径校验，禁止越出 filesDir。
 */
class LogFileProvider : ContentProvider() {

    override fun onCreate(): Boolean = true

    override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor? {
        val ctx = context ?: return null
        val rel = uri.path?.trimStart('/') ?: return null
        if (rel.isEmpty()) return null
        val base = ctx.filesDir.canonicalFile
        val target = File(base, rel).canonicalFile
        if (!target.path.startsWith(base.path + File.separator)) return null
        if (!target.exists() || !target.isFile) return null
        return ParcelFileDescriptor.open(target, ParcelFileDescriptor.MODE_READ_ONLY)
    }

    override fun getType(uri: Uri): String {
        val path = uri.path ?: return "application/octet-stream"
        return when {
            path.endsWith(".zip") -> "application/zip"
            path.endsWith(".txt") || path.endsWith(".log") -> "text/plain"
            else -> "application/octet-stream"
        }
    }

    override fun query(uri: Uri, projection: Array<out String>?, selection: String?, selectionArgs: Array<out String>?, sortOrder: String?): Cursor? = null
    override fun insert(uri: Uri, values: ContentValues?): Uri? = null
    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?): Int = 0
    override fun update(uri: Uri, values: ContentValues?, selection: String?, selectionArgs: Array<out String>?): Int = 0
}