// SPDX-License-Identifier: AGPL-3.0-only
package com.bompotis.etesian.messaging.chat

import android.app.Notification
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Handler
import android.os.Looper
import androidx.core.app.NotificationCompat
import androidx.core.app.Person
import androidx.core.app.RemoteInput

/** One notification a conversation: who wrote what, with Reply and Mark as read. */
internal object ChatNotifier {
    private const val TAG = "etesian_chat"
    private const val LINES = 8
    /** Notification.FLAG_LIFETIME_EXTENDED_BY_DIRECT_REPLY, which is no public name. */
    private const val KEPT = 0x00010000
    private val main = Handler(Looper.getMainLooper())

    private fun number(account: Long, peer: String) = "$account:$peer".hashCode()
    private fun nm(ctx: Context) = ctx.getSystemService(NotificationManager::class.java)

    /** Never on the main thread. */
    fun show(ctx: Context, a: Account, peer: String) {
        val db = Chat.engine().db
        val c = db.conv(a.id, peer) ?: return
        val news = db.unread(a.id, peer, LINES).ifEmpty { return }
        val them = Person.Builder().setName(c.title).setKey("${a.id}:$peer").setUri("xmpp:$peer").build()
        val style = NotificationCompat.MessagingStyle(Person.Builder().setName(ctx.getString(R.string.chat_me)).setKey("me").build())
        news.forEach { style.addMessage(words(ctx, it), it.time, them) }
        val n = number(a.id, peer)
        fun act(what: String, change: Boolean) = PendingIntent.getBroadcast(ctx, n, Intent(ctx, ChatReceiver::class.java).setAction(what)
            // the address makes two conversations' intents two
            .setData(Uri.fromParts("chat", "${a.id}:$peer", null)).putExtra(ChatReceiver.ACCOUNT, a.id).putExtra(ChatReceiver.PEER, peer),
            PendingIntent.FLAG_UPDATE_CURRENT or if (change) PendingIntent.FLAG_MUTABLE else PendingIntent.FLAG_IMMUTABLE)
        val reply = NotificationCompat.Action.Builder(0, ctx.getString(R.string.chat_reply), act(ChatReceiver.REPLY, true))
            .addRemoteInput(RemoteInput.Builder(ChatReceiver.TEXT).setLabel(ctx.getString(R.string.chat_reply)).build())
            .setSemanticAction(NotificationCompat.Action.SEMANTIC_ACTION_REPLY).setShowsUserInterface(false).setAllowGeneratedReplies(false).build()
        val read = NotificationCompat.Action.Builder(0, ctx.getString(R.string.chat_mark_read), act(ChatReceiver.READ, false))
            .setSemanticAction(NotificationCompat.Action.SEMANTIC_ACTION_MARK_AS_READ).setShowsUserInterface(false).build()
        nm(ctx).notify(TAG, n, NotificationCompat.Builder(ctx, Chat.host.channel(ctx))
            .setSmallIcon(Chat.host.icon).setStyle(style).setSubText(a.address).setWhen(news.last().time).setShowWhen(true)
            // Android's own "Open link" would open it without the question before a link
            .setAllowSystemGeneratedContextualActions(false)
            .setCategory(NotificationCompat.CATEGORY_MESSAGE).setNumber(c.unread)
            .setContentIntent(PendingIntent.getActivity(ctx, n, Chat.host.conversation(ctx, a.id, peer), PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE))
            .addAction(reply).addAction(read).setAutoCancel(true).build())
    }

    fun cancel(ctx: Context, account: Long, peer: String) {
        val nm = nm(ctx)
        val n = number(account, peer)
        // Android 15 keeps one that was answered in place, cancelled or not, until the app has posted it again
        val kept = nm.activeNotifications.firstOrNull { it.tag == TAG && it.id == n }?.notification?.takeIf { it.flags and KEPT != 0 }
        if (kept == null) { nm.cancel(TAG, n); return }
        kept.flags = kept.flags and KEPT.inv() or Notification.FLAG_ONLY_ALERT_ONCE
        nm.notify(TAG, n, kept)
        main.postDelayed({ nm.cancel(TAG, n) }, 300)
    }

    /** Whether the app holds back what was answered in place: nothing is sent, and the messages are not read. */
    fun held(account: Long, peer: String, text: String) = Chat.host.held(account, peer, text, TAG, number(account, peer))

    /** Answered in place: it goes once Android has shown the answer in it. */
    fun answered(ctx: Context, account: Long, peer: String) { main.postDelayed({ cancel(ctx, account, peer) }, 1500) }

    /** A message in one line: its words, or why there are none. */
    fun words(ctx: Context, m: Msg): String = Words.of(ctx, m.text, m.why)
}

/** The module's words for what has none of its own. */
object Words {
    fun of(ctx: Context, text: String, why: Why): String = when {
        text.isNotEmpty() -> text
        why == Why.NOT_FOR_US -> ctx.getString(R.string.chat_not_for_us)
        else -> ctx.getString(R.string.chat_unreadable)
    }

    fun note(ctx: Context, m: Msg, name: String): String = when (Note.entries.firstOrNull { it.name == m.text }) {
        Note.NEW_DEVICE -> ctx.getString(R.string.chat_new_device, name)
        Note.NEW_KEY -> ctx.getString(R.string.chat_new_key, name)
        Note.BEFORE_THIS_PHONE -> ctx.getString(R.string.chat_before)
        Note.NOT_ENCRYPTED -> ctx.getString(R.string.chat_cant_encrypt, name)
        Note.ENCRYPTED -> ctx.getString(R.string.chat_can_encrypt, name)
        null -> ""
    }

    /** Why a message was not sent. */
    fun failure(ctx: Context, m: Msg, name: String): String = when (m.why) {
        Why.NO_DEVICE -> ctx.getString(R.string.chat_no_device, name)
        Why.NOT_TRUSTED -> ctx.getString(R.string.chat_not_trusted, name)
        else -> if (m.note.isEmpty()) ctx.getString(R.string.chat_was_refused) else ctx.getString(R.string.chat_was_refused_with, m.note)
    }

    /** A key as people compare it: eight letters at a time. */
    fun fingerprint(f: String) = f.uppercase().chunked(8).chunked(4).joinToString("\n") { it.joinToString(" ") }
}
