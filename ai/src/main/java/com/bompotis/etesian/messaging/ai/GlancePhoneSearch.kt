package com.bompotis.etesian.messaging.ai

import android.content.Context
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Bundle

/**
 * Etesian Glance's search of the phone, for the assistant's search_phone tool (docs/search-phone-contract.md). Glance
 * offers it through a content provider guarded by a signature permission that Glance declares; Messaging only asks.
 * Nothing is offered while Glance is not installed, was signed with another key, or does not answer.
 *
 * - call `available`: a Bundle with the boolean `available`;
 * - query `content://<authority>/search?q=<text>&kinds=<a,b>&limit=<n>`: columns `ref`, `kind`, `title`, `detail`, `time`;
 * - call `open_result` (arg: a row's `ref`): a Bundle with the boolean `opened` (false: no such result any more) and
 *   `open`, the intent URI of Glance's opener for it, which Messaging starts.
 */
class GlancePhoneSearch(ctx: Context) : PhoneSearch {
    companion object {
        const val AUTHORITY = "com.bompotis.etesian.glance.search.phone"
        const val PERMISSION = "com.bompotis.etesian.glance.permission.SEARCH_PHONE"
        const val LIMIT = 20
        val COLUMNS = arrayOf("ref", "kind", "title", "detail", "time")
    }

    private val app = ctx.applicationContext

    override fun available(): Boolean = runCatching {
        @Suppress("DEPRECATION")
        app.packageManager.resolveContentProvider(AUTHORITY, 0) != null &&
            app.checkSelfPermission(PERMISSION) == PackageManager.PERMISSION_GRANTED &&
            app.contentResolver.call(AUTHORITY, "available", null, null)?.getBoolean("available") == true
    }.getOrDefault(false)

    override fun search(query: String, kinds: Set<String>): List<PhoneResult> = runCatching {
        val uri = Uri.Builder().scheme("content").authority(AUTHORITY).appendPath("search").appendQueryParameter("q", query)
            .appendQueryParameter("kinds", kinds.joinToString(",")).appendQueryParameter("limit", LIMIT.toString()).build()
        app.contentResolver.query(uri, COLUMNS, null, null, null)?.use { c ->
            fun s(n: String) = c.getColumnIndex(n).let { if (it < 0) "" else c.getString(it).orEmpty() }
            buildList {
                while (c.moveToNext()) {
                    val ref = s("ref"); if (ref.isEmpty()) continue
                    add(PhoneResult(ref, s("kind"), s("title"), s("detail"), s("time").toLongOrNull() ?: 0L))
                }
            }
        }
    }.getOrNull().orEmpty()

    /**
     * Glance answers with the intent of its own opener for the result; Messaging starts it, since Android lets only
     * the app in front start a screen. Kept to Glance's package whatever the answer says.
     */
    override fun open(ref: String): Boolean = runCatching {
        val out = app.contentResolver.call(AUTHORITY, "open_result", ref, Bundle()) ?: return false
        if (!out.getBoolean("opened")) return false
        @Suppress("DEPRECATION")
        val glance = app.packageManager.resolveContentProvider(AUTHORITY, 0)?.packageName ?: return false
        val intent = android.content.Intent.parseUri(out.getString("open") ?: return false, android.content.Intent.URI_INTENT_SCHEME)
        intent.component = null; intent.selector = null
        app.startActivity(intent.setPackage(glance).addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK))
        true
    }.getOrDefault(false)
}
