package com.bompotis.etesian.messaging.access

import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.provider.ContactsContract
import android.provider.ContactsContract.Contacts as Cards

/** The contacts the user picks for a rule: picked in the phone's own contacts app, kept by lookup key, found again. */
object ContactCards {
    fun readable(ctx: Context) = ctx.checkSelfPermission(android.Manifest.permission.READ_CONTACTS) == PackageManager.PERMISSION_GRANTED

    /** The phone's own list of contacts, with its search. */
    fun picker() = Intent(Intent.ACTION_PICK, Cards.CONTENT_URI)

    /** The contact picked, as it is kept. Never on the main thread. */
    fun read(ctx: Context, picked: Uri): Chosen? = runCatching {
        ctx.contentResolver.query(picked, arrayOf(Cards.LOOKUP_KEY, Cards.DISPLAY_NAME_PRIMARY), null, null, null)?.use { c ->
            if (c.moveToFirst() && !c.getString(0).isNullOrEmpty()) Chosen(c.getString(0), c.getString(1).orEmpty(), book(ctx) ?: return null) else null
        }
    }.getOrNull()

    /** When the phone's contacts were made; null when they do not say. */
    private fun book(ctx: Context): Long? = ctx.contentResolver.query(ContactsContract.ProviderStatus.CONTENT_URI,
        arrayOf(ContactsContract.ProviderStatus.DATABASE_CREATION_TIMESTAMP), null, null, null)?.use { if (it.moveToFirst()) it.getLong(0) else null }

    /**
     * The contact [c] is now; null when it is gone or in doubt. Its key names each account's part of it: after a split
     * the parts lead to two contacts, and neither is taken. In contacts made anew ids start over: there it must also
     * still have its name.
     */
    fun find(ctx: Context, c: Chosen): Long? = runCatching {
        val found = parts(c.key).mapNotNull { part ->
            ctx.contentResolver.query(Uri.withAppendedPath(Cards.CONTENT_LOOKUP_URI, Uri.encode(part)), arrayOf(Cards._ID, Cards.DISPLAY_NAME_PRIMARY), null, null, null)
                ?.use { if (it.moveToFirst()) it.getLong(0) to it.getString(1).orEmpty() else null }
        }.distinct()
        found.singleOrNull()?.takeIf { it.second == c.name || book(ctx) == c.book }?.first
    }.getOrNull()

    /** The parts of a lookup key, between single dots (a dot inside one is doubled). */
    fun parts(key: String): List<String> = key.split(Regex("(?<!\\.)\\.(?!\\.)")).filter { it.isNotEmpty() }
}
