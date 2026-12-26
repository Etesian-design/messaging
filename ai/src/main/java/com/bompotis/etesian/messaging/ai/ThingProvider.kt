package com.bompotis.etesian.messaging.ai

import android.content.ContentProvider
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.database.Cursor
import android.database.MatrixCursor
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.provider.OpenableColumns

/**
 * Lets the app the user opens one of their [Thing]s with read that one: `content://<application id>.given/<id>/<name>`. Not
 * exported; Android gives the one app its leave with the intent ([open]).
 */
class ThingProvider : ContentProvider() {
    companion object {
        const val SUFFIX = ".given"

        /** What shows [t]; null when it is not kept any more. */
        fun open(ctx: Context, t: Thing): Intent? {
            if (t.kind == Thing.Kind.LINK) return Things.text(ctx, t)?.let { Intent(Intent.ACTION_VIEW, Uri.parse(it)).addCategory(Intent.CATEGORY_BROWSABLE) }
            if (!Things.there(ctx, t)) return null
            // whatever text it is, it is shown as text and never run
            return Intent(Intent.ACTION_VIEW).setDataAndType(Uri.Builder().scheme("content").authority(ctx.packageName + SUFFIX).appendPath(t.id).appendPath(t.name).build(), t.mime)
                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
    }

    private fun file(uri: Uri) = uri.pathSegments.takeIf { it.size == 2 }?.let { Things.shown(context!!, it[0]) }

    override fun onCreate() = true
    override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor {
        if (mode != "r") throw java.io.FileNotFoundException("only to read")
        return ParcelFileDescriptor.open(file(uri) ?: throw java.io.FileNotFoundException("not kept any more"), ParcelFileDescriptor.MODE_READ_ONLY)
    }
    override fun getType(uri: Uri): String? = file(uri)?.let { f -> if (f.name.endsWith(".pdf")) "application/pdf" else if (f.inputStream().use { it.read() == 0xff }) "image/jpeg" else "text/plain" }
    override fun query(uri: Uri, projection: Array<out String>?, selection: String?, args: Array<out String>?, sort: String?): Cursor {
        val f = file(uri); val cols = projection ?: arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE)
        return MatrixCursor(cols).apply { if (f != null) addRow(cols.map { when (it) { OpenableColumns.DISPLAY_NAME -> uri.lastPathSegment; OpenableColumns.SIZE -> f.length(); else -> null } }) }
    }
    override fun insert(uri: Uri, values: ContentValues?): Uri? = throw UnsupportedOperationException()
    override fun delete(uri: Uri, selection: String?, args: Array<out String>?): Int = throw UnsupportedOperationException()
    override fun update(uri: Uri, values: ContentValues?, selection: String?, args: Array<out String>?): Int = throw UnsupportedOperationException()
}
