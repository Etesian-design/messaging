// SPDX-License-Identifier: AGPL-3.0-only
package com.bompotis.etesian.messaging.chat

import android.app.Activity
import android.app.AlarmManager
import android.app.Application
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.net.ConnectivityManager
import android.net.Network
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import android.os.UserManager
import android.util.Log
import java.util.concurrent.CopyOnWriteArraySet
import java.util.concurrent.Executors

/**
 * The accounts the phone signs in to itself, on Android: what the app calls. It does nothing, and keeps nothing
 * running, until an account is added; nor in a build without a protocol ([available]).
 */
object Chat {
    /** What the module asks of the app that carries it. */
    interface App {
        fun conversation(ctx: Context, account: Long, peer: String): Intent
        fun accounts(ctx: Context): Intent
        /** The app's own channel for messages: one sound and setting for all of them. */
        fun channel(ctx: Context): String
        /** The message with this number came in, in a conversation that is not on the screen. Never on the main thread. */
        fun arrived(account: Long, message: Long) {}
        /**
         * Whether [text], the user's answer to [peer] in the notification with this [tag] and [number], is not to be sent. The app
         * has then told the user, in that notification, and kept the words. Never on the main thread.
         */
        fun held(account: Long, peer: String, text: String, tag: String, number: Int): Boolean = false
        val icon: Int
    }

    private const val TAG = "EtesianChat"
    private const val FILE = "etesian_chats.db"
    /** Android lets an alarm through a sleeping phone at most every nine minutes. */
    private const val LOOK_AGAIN = 10 * 60_000L
    /** Turning the phone or changing the screen is no leaving. */
    private const val GONE_AFTER = 5_000L

    val available get() = Drivers.AVAILABLE

    lateinit var host: App; private set
    private lateinit var app: Application
    private val main = Handler(Looper.getMainLooper())
    /** For everything that reads or writes; the accounts have threads of their own. */
    val io: java.util.concurrent.ExecutorService = Executors.newSingleThreadExecutor { r -> Thread(r, "chat-io").apply { isDaemon = true } }
    private val listeners = CopyOnWriteArraySet<Runnable>()
    @Volatile private var engine: Engine? = null
    /** The conversation on screen: its messages are read as they come. */
    @Volatile var open: Pair<Long, String>? = null
    /** Whether there is an account, as last read. */
    @Volatile var any = false; private set
    private var told = false

    /** With the app's start. Reads and starts nothing where no account was ever added. */
    fun start(a: Application, h: App) {
        app = a; host = h
        if (!available) return
        a.registerActivityLifecycleCallbacks(Screens)
        wake()
    }

    /** The accounts begin their work, if there are any; again does nothing. */
    fun wake() {
        if (!available || engine != null) return
        if (app.getSystemService(UserManager::class.java)?.isUserUnlocked == false || !app.getDatabasePath(FILE).exists()) return
        io.execute { runCatching { engine() }.onFailure { Log.w(TAG, "start: $it") } }
    }

    /** Never on the main thread. */
    fun engine(): Engine = engine ?: synchronized(this) {
        engine ?: Engine(ChatDb(AndroidSql(app, FILE, ChatDb.MAKE), PhoneVault), Drivers.of(app, PhoneVault), ::loop, Told).also { e ->
            val cm = app.getSystemService(ConnectivityManager::class.java)
            val now = cm.activeNetwork
            e.network(now != null)
            e.visible(Screens.on)
            engine = e
            e.load()
            cm.registerDefaultNetworkCallback(Networks(e, now))
        }
    }

    private val loops = HashMap<Long, Loop>()
    private fun loop(a: Account): Loop = loops.getOrPut(a.id) { ThreadLoop("chat-${a.id}", SystemClock::elapsedRealtime, ::hold) }

    /** Keeps a sleeping phone awake while a message is taken in. */
    private val lock by lazy { app.getSystemService(PowerManager::class.java).newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "etesian:chat").apply { setReferenceCounted(false) } }
    private var held = 0
    @Synchronized private fun hold(on: Boolean) { held += if (on) 1 else -1; if (held > 0) lock.acquire(60_000) else if (lock.isHeld) lock.release() }

    private class Networks(private val e: Engine, private var now: Network?) : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(network: Network) { if (network != now) { now = network; e.network(true) } }
        override fun onLost(network: Network) { if (network == now) { now = null; e.network(false) } }
    }

    private object Screens : Application.ActivityLifecycleCallbacks {
        private var n = 0
        val on get() = n > 0
        private val gone = Runnable { if (!on) tell(false) }
        private fun tell(v: Boolean) { val e = engine ?: return; io.execute { e.visible(v) } }
        override fun onActivityStarted(a: Activity) { if (n++ == 0) { main.removeCallbacks(gone); tell(true); if (any) ChatService.follow(app) } }
        override fun onActivityStopped(a: Activity) { if (--n == 0) main.postDelayed(gone, GONE_AFTER) }
        override fun onActivityCreated(a: Activity, s: Bundle?) {}
        override fun onActivityResumed(a: Activity) {}
        override fun onActivityPaused(a: Activity) {}
        override fun onActivitySaveInstanceState(a: Activity, s: Bundle) {}
        override fun onActivityDestroyed(a: Activity) {}
    }

    private object Told : AccountRun.Host {
        /** Many changes in a row are told as one. */
        override fun changed() {
            synchronized(this) { if (told) return; told = true }
            io.execute {
                synchronized(this) { told = false }
                val e = engine ?: return@execute
                any = e.all().isNotEmpty()
                main.post { listeners.forEach { it.run() } }
                ChatService.follow(app)
            }
        }
        override fun news(account: Account, peer: String, message: Long) { io.execute { if (open == account.id to peer) engine().seen(account.id, peer) else {
            ChatNotifier.show(app, account, peer)
            runCatching { host.arrived(account.id, message) }.onFailure { Log.w(TAG, "arrived: ${it.javaClass.simpleName}") }
        } } }
        override fun readElsewhere(account: Account, peer: String) = ChatNotifier.cancel(app, account.id, peer)
    }

    /** Called on the main thread after anything about the accounts or their messages changed. */
    fun listen(r: Runnable) { listeners += r }
    fun unlisten(r: Runnable) { listeners -= r }

    /** The conversation is on screen: its notification goes. */
    fun shown(account: Long, peer: String) = ChatNotifier.cancel(app, account, peer)

    /** Whether an account is to stay connected: only then is there a service, and an alarm. */
    fun staying(): Boolean = engine?.all()?.any { it.account.receive == Receive.ALWAYS } == true

    /** The next look at whether the connections still stand; the phone may sleep in between. */
    internal fun alarm(ctx: Context) {
        val am = ctx.getSystemService(AlarmManager::class.java)
        val i = PendingIntent.getBroadcast(ctx, 0, Intent(ctx, ChatReceiver::class.java).setAction(ChatReceiver.LOOK), PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        if (staying()) am.setAndAllowWhileIdle(AlarmManager.ELAPSED_REALTIME_WAKEUP, SystemClock.elapsedRealtime() + LOOK_AGAIN, i) else am.cancel(i)
    }

    /** The account, its messages and its keys leave the phone. Never on the main thread. */
    fun remove(account: Account) {
        val e = engine()
        e.db.convs().filter { it.account == account.id }.forEach { ChatNotifier.cancel(app, account.id, it.peer) }
        e.remove(account.id)
        // after the account's last work on its thread
        loop(account).post { Drivers.forget(app, PhoneVault, account.address) }
    }

    /** Whether Android lets the app's connection live while the phone sleeps. */
    fun exempt(ctx: Context) = ctx.getSystemService(PowerManager::class.java).isIgnoringBatteryOptimizations(ctx.packageName)
}
