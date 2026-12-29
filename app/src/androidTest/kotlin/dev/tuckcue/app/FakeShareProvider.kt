package dev.tuckcue.app

import android.content.ContentProvider
import android.content.ContentValues
import android.database.Cursor
import android.database.MatrixCursor
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.provider.OpenableColumns
import java.io.File
import java.io.FileNotFoundException

/**
 * `content://dev.tuckcue.testshare/<behaviour>/<name>` where behaviour is `ok`, `denied` or `missing`.
 * Each name has distinct synthetic bytes so duplicate detection is predictable.
 */
class FakeShareProvider : ContentProvider() {
    override fun onCreate() = true

    override fun getType(uri: Uri) = when (uri.lastPathSegment!!.substringAfterLast('.')) {
        "png" -> "image/png"
        "pdf" -> "application/pdf"
        "m4a" -> "audio/mp4"
        "mp4" -> "video/mp4"
        "txt" -> "text/plain"
        else -> "application/octet-stream"
    }

    override fun query(uri: Uri, projection: Array<String>?, selection: String?, args: Array<String>?, sort: String?): Cursor =
        MatrixCursor(arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE)).apply {
            addRow(arrayOf<Any?>(uri.lastPathSegment, content(uri).size))
        }

    override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor {
        when (uri.pathSegments.first()) {
            "denied" -> throw SecurityException("synthetic denial")
            "missing" -> throw FileNotFoundException("synthetic")
        }
        val file = File(context!!.cacheDir, uri.lastPathSegment!!).apply { writeBytes(content(uri)) }
        return ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY)
    }

    private fun content(uri: Uri) = "synthetic bytes of ${uri.lastPathSegment}".toByteArray()

    override fun insert(uri: Uri, values: ContentValues?): Uri? = null
    override fun delete(uri: Uri, selection: String?, args: Array<String>?) = 0
    override fun update(uri: Uri, values: ContentValues?, selection: String?, args: Array<String>?) = 0
}
