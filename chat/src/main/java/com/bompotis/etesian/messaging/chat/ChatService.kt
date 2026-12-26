// SPDX-License-Identifier: AGPL-3.0-only
package com.bompotis.etesian.messaging.chat

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.app.RemoteInput
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat

/**
 * Keeps the app's process, and with it the accounts' connections, alive while an account is set to stay connected:
 * Android asks for a notification that stays for that. Without such an account it never runs.
 */
class ChatService : Service() {
    companion object {
        private const val CHANNEL = "etesian_chat_link"
        private const val ID = 0x657463
        @Volatile private var here: ChatService? = null
        @Volatile private var asked = false
        @Volatile private var armed = false

        /** Starts, ends or renews it, as the accounts are now. */
        fun follow(ctx: Context) {
            val want = Chat.staying()
            val s = here
            if (want != armed) { armed = want; Chat.alarm(ctx) }
            if (!want) { asked = false; s?.end(); return }
            if (s != null) { s.renew(); return }
            if (asked) return
            // from the background Android may refuse: the accounts work on as long as it lets the process live, and
            // it is started with the next screen or start of the phone
            asked = runCatching { ContextCompat.startForegroundService(ctx, Intent(ctx, ChatService::class.java)) }.onFailure { Log.w("EtesianChat", "service: $it") }.isSuccess
        }

        private fun words(ctx: Context): String {
            val runs = Chat.engine().all().filter { it.account.receive == Receive.ALWAYS }
            val bad = runs.firstOrNull { it.trouble != Trouble.NONE && it.trouble != Trouble.NETWORK }
            return when {
                bad != null -> bad.account.address + ": " + state(ctx, bad)
                runs.any { it.link == Link.ONLINE } -> ctx.getString(R.string.chat_link_on)
                runs.any { it.link == Link.NO_NETWORK } -> ctx.getString(R.string.chat_no_network)
                else -> ctx.getString(R.string.chat_connecting)
            }
        }

        fun state(ctx: Context, r: AccountRun?): String = ctx.getString(when (r?.trouble) {
            Trouble.PASSWORD -> R.string.chat_bad_password
            Trouble.CERTIFICATE -> R.string.chat_bad_certificate
            Trouble.NOT_SECURE -> R.string.chat_not_secure
            Trouble.NO_SERVER -> R.string.chat_no_server
            Trouble.OTHER -> R.string.chat_refused
            Trouble.NETWORK -> R.string.chat_unreachable
            else -> when (r?.link) {
                Link.ONLINE -> R.string.chat_online
                Link.NO_NETWORK -> R.string.chat_no_network
                Link.CONNECTING, Link.WAITING -> R.string.chat_connecting
                else -> R.string.chat_offline
            }
        })
    }

    private var shown = ""

    private fun notification(text: String) = NotificationCompat.Builder(this, CHANNEL)
        .setSmallIcon(Chat.host.icon).setContentTitle(getString(R.string.chat_accounts)).setContentText(text)
        .setOngoing(true).setShowWhen(false).setSilent(true).setPriority(NotificationCompat.PRIORITY_MIN).setCategory(NotificationCompat.CATEGORY_SERVICE)
        .setContentIntent(PendingIntent.getActivity(this, 0, Chat.host.accounts(this), PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE))
        .build()

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        getSystemService(NotificationManager::class.java).createNotificationChannel(
            NotificationChannel(CHANNEL, getString(R.string.chat_link_channel), NotificationManager.IMPORTANCE_MIN).apply { setShowBadge(false) })
        shown = getString(R.string.chat_connecting)
        val type = if (Build.VERSION.SDK_INT >= 34) ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE else 0
        runCatching { ServiceCompat.startForeground(this, ID, notification(shown), type) }.onFailure { Log.w("EtesianChat", "foreground: $it"); stopSelf(); return START_NOT_STICKY }
        here = this
        // Android started it again after ending the process: the accounts begin with it
        Chat.wake()
        Chat.io.execute { runCatching { follow(this) } }
        return START_STICKY
    }

    private fun renew() {
        val now = words(this)
        if (now == shown) return
        shown = now
        getSystemService(NotificationManager::class.java).notify(ID, notification(now))
    }

    private fun end() { here = null; ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE); stopSelf() }
    override fun onDestroy() { if (here === this) here = null; asked = false; super.onDestroy() }
    override fun onBind(intent: Intent?): IBinder? = null
}

/** The phone started, the app was updated, the time to look at the connections came, or a notification was answered. */
class ChatReceiver : BroadcastReceiver() {
    companion object {
        const val LOOK = "com.bompotis.etesian.messaging.chat.LOOK"
        const val REPLY = "com.bompotis.etesian.messaging.chat.REPLY"
        const val READ = "com.bompotis.etesian.messaging.chat.READ"
        const val ACCOUNT = "account"
        const val PEER = "peer"
        const val TEXT = "text"
    }

    override fun onReceive(ctx: Context, i: Intent) {
        if (!Chat.available) return
        Chat.wake()
        val account = i.getLongExtra(ACCOUNT, 0)
        val peer = i.getStringExtra(PEER).orEmpty()
        val done = goAsync()
        Chat.io.execute {
            try {
                when (i.action) {
                    LOOK -> { Chat.engine().tick(); Chat.alarm(ctx) }
                    REPLY -> RemoteInput.getResultsFromIntent(i)?.getCharSequence(TEXT)?.toString()?.trim()?.takeIf { it.isNotEmpty() && !ChatNotifier.held(account, peer, it) }?.let {
                        Chat.engine().write(account, peer, it)
                        Chat.engine().seen(account, peer); ChatNotifier.answered(ctx, account, peer)
                    }
                    READ -> { Chat.engine().seen(account, peer); ChatNotifier.cancel(ctx, account, peer) }
                }
            } catch (e: Exception) {
                Log.w("EtesianChat", "${i.action}: $e")
            } finally {
                done.finish()
            }
        }
    }
}
