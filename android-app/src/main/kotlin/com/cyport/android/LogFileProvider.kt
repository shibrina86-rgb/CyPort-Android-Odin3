package com.cyport.android

import android.content.ContentProvider
import android.content.ContentValues
import android.content.Context
import android.database.Cursor
import android.database.MatrixCursor
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.provider.OpenableColumns
import java.io.File
import java.io.FileNotFoundException

class LogFileProvider : ContentProvider() {
    companion object {
        /**
         * "<package>.logs": the manifest declares the same string. It follows the package because the APK is also
         * built under a second package name (tools/build_apk.py --ludashi), and two installed apps cannot share a
         * provider authority.
         */
        fun authority(ctx: Context): String = ctx.packageName + ".logs"

        fun uriForLogFile(ctx: Context, file: File): Uri =
            Uri.Builder()
                .scheme("content")
                .authority(authority(ctx))
                .appendPath(file.name)
                .build()

        fun uriForUpdateApk(ctx: Context, file: File): Uri =
            Uri.Builder()
                .scheme("content")
                .authority(authority(ctx))
                .appendPath("updates")
                .appendPath(file.name)
                .build()
    }

    private fun resolveSafeFile(uri: Uri): File {
        val ctx = context ?: throw FileNotFoundException("No context")
        val segs = uri.pathSegments
        if (segs.size == 2 && segs[0] == "updates") {
            val name = segs[1].takeIf { !it.contains('/') && !it.contains("..") && it.endsWith(".apk") }
                ?: throw FileNotFoundException("Invalid update URI: $uri")
            val upd = File(File(ctx.cacheDir, "updates"), name)
            if (upd.exists() && upd.isFile) return upd
            throw FileNotFoundException("Update APK not found: $name")
        }
        val name = uri.lastPathSegment?.takeIf { !it.contains('/') && !it.contains("..") }
            ?: throw FileNotFoundException("Invalid log URI: $uri")

        val primary = File(LogStorage.getLogsDir(ctx), name)
        if (primary.exists() && primary.isFile) return primary

        val fallback = File(File(ctx.getExternalFilesDir(null) ?: ctx.filesDir, "logs"), name)
        if (fallback.exists() && fallback.isFile) return fallback

        throw FileNotFoundException("Log not found: $name")
    }

    override fun onCreate(): Boolean = true

    override fun getType(uri: Uri): String =
        if (uri.lastPathSegment?.endsWith(".apk", ignoreCase = true) == true) {
            "application/vnd.android.package-archive"
        } else {
            "text/plain"
        }

    override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor {
        val file = resolveSafeFile(uri)
        return ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY)
    }

    override fun query(
        uri: Uri,
        projection: Array<out String>?,
        selection: String?,
        selectionArgs: Array<out String>?,
        sortOrder: String?,
    ): Cursor {
        val file = resolveSafeFile(uri)
        val cols = projection ?: arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE)
        val cursor = MatrixCursor(cols, 1)
        val row = Array<Any?>(cols.size) { i ->
            when (cols[i]) {
                OpenableColumns.DISPLAY_NAME -> file.name
                OpenableColumns.SIZE -> file.length()
                else -> null
            }
        }
        cursor.addRow(row)
        return cursor
    }

    override fun insert(uri: Uri, values: ContentValues?): Uri? = null
    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?): Int = 0
    override fun update(
        uri: Uri,
        values: ContentValues?,
        selection: String?,
        selectionArgs: Array<out String>?,
    ): Int = 0
}
