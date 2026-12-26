package com.bompotis.etesian.messaging.access

import android.app.Activity
import android.app.AppOpsManager
import android.app.KeyguardManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.ContentProvider
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Binder
import android.os.Bundle
import android.os.Process
import android.os.SystemClock
import com.bompotis.etesian.messaging.ai.Agents
import com.bompotis.etesian.messaging.ai.Workspace
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.nio.file.NoSuchFileException
import java.security.MessageDigest
import java.util.concurrent.Executors

/** A text in a file of its own, replaced whole or not at all. */
class FileKeep(private val file: () -> File) : Keep {
    override fun load(): String? = try {
        String(java.nio.file.Files.readAllBytes(file().toPath()), Charsets.UTF_8)
    } catch (e: NoSuchFileException) { null }

    override fun save(text: String) {
        val f = file()
        val tmp = File(f.path + ".new")
        FileOutputStream(tmp).use { it.write(text.toByteArray(Charsets.UTF_8)); it.fd.sync() }
        if (!tmp.renameTo(f)) throw IOException("could not replace ${f.name}")
    }
}

/**
 * Who may do what with Messaging ([Gate]), on the phone: who the caller is, the user's rules (files/access.json), the
 * history of uses (files/access_history.json), and the question an app has to put to the user (docs/access.md).
 */
object Access {
    const val GLANCE = "com.bompotis.etesian.glance"
    private const val SEARCH_PERMISSION = "com.bompotis.etesian.permission.SEARCH_MESSAGES"

    /** What an answer to an app says about its access; none when everything it asked for was allowed. */
    const val EXTRA_ACCESS = "access"
    const val ASK = "ask"
    const val DENIED = "denied"
    /** With [ASK]: a PendingIntent that opens Messaging's question, and words for a row that does. */
    const val EXTRA_QUESTION = "access_question"
    const val EXTRA_TEXT = "access_text"

    /** The question screen, in Messaging itself: its data names the question. */
    const val ACTION_QUESTION = "com.bompotis.etesian.messaging.ACCESS_QUESTION"
    private const val SCHEME = "access-question"

    /** Marks, in the manifest, each component that is there for other developers' apps: enabled only with the switch. */
    private const val FOR_OTHERS = "com.bompotis.etesian.messaging.FOR_OTHER_APPS"

    @Volatile private var app: Context? = null
    private val writer by lazy { Executors.newSingleThreadExecutor { r -> Thread(r, "messaging-access").apply { isDaemon = true } } }
    private fun file(name: String) = FileKeep { File(checkNotNull(app).filesDir, name) }

    val gate = Gate(file("access.json"), { SystemClock.elapsedRealtime() }, {
        app?.getSystemService(KeyguardManager::class.java)?.isKeyguardLocked != false
    })
    /** The messages sent for models and apps in the last while, whoever asked for them. */
    val sends = Sends(file("access_sends.json"), later = { w -> writer.execute(w) })
    /** And the times a model was asked about a message that arrived. */
    val runs = Sends(file("access_runs.json"), later = { w -> writer.execute(w) })
    val history = History(file("access_history.json"), later = { w -> writer.execute(w) })

    /** The numbers other developers' apps are given for messages and chats; their key is made once and stays here. */
    val ids: Ids by lazy {
        val f = file("access_ids")
        Ids(runCatching { f.load()?.takeIf { it.length == 64 }?.chunked(2)?.map { it.toInt(16).toByte() }?.toByteArray() }.getOrNull()
            ?: ByteArray(32).also { java.security.SecureRandom().nextBytes(it) }.also { k -> runCatching { f.save(k.joinToString("") { "%02x".format(it) }) } })
    }

    /** Before anything else is asked; again does nothing. Reads no file. */
    fun init(ctx: Context) {
        synchronized(this) { if (app != null) return; app = ctx.applicationContext ?: ctx }
        // What was allowed for a while ends when the phone is locked. The screen coming on counts as well: a process
        // that was asleep hears only that.
        app!!.registerReceiver(object : BroadcastReceiver() {
            override fun onReceive(c: Context, i: Intent) = gate.lock()
        }, IntentFilter().apply { addAction(Intent.ACTION_SCREEN_OFF); addAction(Intent.ACTION_SCREEN_ON); addAction(Intent.ACTION_USER_PRESENT) },
            Context.RECEIVER_NOT_EXPORTED)
        // Android writes down what is switched on or off only after a while: a phone that lost its power has the old state
        val ctx = app!!
        Thread({ runCatching { doors(ctx) } }, "access-doors").start()
    }

    fun words(ctx: Context) = AccessWords(ctx)

    // ---- who ----

    /** The installed app [pkg]; null when it is not there (or cannot be seen). */
    fun app(ctx: Context, pkg: String): AppSubject? = runCatching {
        val pm = ctx.packageManager
        val i = pm.getPackageInfo(pkg, PackageManager.GET_SIGNING_CERTIFICATES)
        val cert = i.signingInfo!!.apkContentsSigners.map { s ->
            MessageDigest.getInstance("SHA-256").digest(s.toByteArray()).joinToString("") { "%02x".format(it) }
        }.sorted().joinToString("+").ifEmpty { return null }
        @Suppress("DEPRECATION") val shared = i.sharedUserId.orEmpty()
        val ai = i.applicationInfo!!
        val since = if (shared.isEmpty()) i.firstInstallTime
            else pm.getPackagesForUid(ai.uid).orEmpty().minOfOrNull { pm.getPackageInfo(it, 0).firstInstallTime } ?: i.firstInstallTime
        // one of ours: signed as Messaging is, or let in by Android itself with a permission only such apps get
        val signed = pm.checkSignatures(ctx.packageName, pkg) == PackageManager.SIGNATURE_MATCH
        val ours = signed || listOf(SEARCH_PERMISSION, Agents.PERMISSION).any { pm.checkPermission(it, pkg) == PackageManager.PERMISSION_GRANTED }
        val desktop = pkg == Kin.DESKTOP && shared.isEmpty() && Kin.may(ctx, pkg, setOf(Kin.DESKTOP))
        AppSubject(pkg, cert, since.toString(), shared, foreign = !ours && !desktop, desktop = desktop,
            glance = pkg == GLANCE && shared.isEmpty() && (signed || (ours && ai.flags and ApplicationInfo.FLAG_SYSTEM != 0)))
    }.getOrNull()

    // What Android gives an app past Messaging: looked up each time it is shown, and no part of any rule.

    /** Whether [pkg] reads every text straight from Android now: it holds READ_SMS, and it is not switched off underneath. */
    fun readsSms(ctx: Context, pkg: String): Boolean = runCatching {
        ctx.packageManager.checkPermission(android.Manifest.permission.READ_SMS, pkg) == PackageManager.PERMISSION_GRANTED &&
            ctx.getSystemService(AppOpsManager::class.java).unsafeCheckOpNoThrow(AppOpsManager.OPSTR_READ_SMS,
                ctx.packageManager.getPackageUid(pkg, 0), pkg) == AppOpsManager.MODE_ALLOWED
    }.getOrDefault(false)

    /** Whether the user gave [pkg], or an app it shares its user id with, notification access. */
    fun readsNotifications(ctx: Context, pkg: String): Boolean = runCatching {
        val all = ctx.packageManager.getPackagesForUid(ctx.packageManager.getPackageUid(pkg, 0)).orEmpty()
        androidx.core.app.NotificationManagerCompat.getEnabledListenerPackages(ctx).any { it in all }
    }.getOrDefault(false)

    /** Android's own page of [pkg], where its permissions are; and the one with the apps that read notifications. */
    fun androidSettings(pkg: String) = Intent(android.provider.Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", pkg, null))
    fun listenerSettings() = Intent(android.provider.Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS)

    /** Who is calling [p] on this thread; null when it cannot be told, which is a no. */
    fun caller(p: ContentProvider): Subject? {
        val ctx = p.context ?: return null
        val uid = Binder.getCallingUid()
        if (uid == Process.myUid()) return Self
        val all = ctx.packageManager.getPackagesForUid(uid).orEmpty()
        // the name the caller gives is one of its own user id's: Android has checked it
        val pkg = runCatching { p.callingPackage }.getOrNull()?.takeIf { it in all } ?: all.firstOrNull() ?: return null
        return app(ctx, pkg)?.also { gate.seen(it, words(ctx).app(it)) }
    }

    /**
     * Who started [a] with its present intent, as Android saw it: whatever the intent itself claims is taken out
     * first. Null when it cannot be told, which is a no.
     */
    fun starter(a: Activity): Subject? = runCatching {
        a.intent?.removeExtra(Intent.EXTRA_REFERRER); a.intent?.removeExtra(Intent.EXTRA_REFERRER_NAME)
        val pkg = a.referrer?.takeIf { it.scheme == "android-app" }?.host ?: return null
        if (pkg == a.packageName) Self else app(a, pkg)?.also { gate.seen(it, words(a).app(it)) }
    }.getOrNull()

    /**
     * The other developer's app that started [a] for a result, asking for access: the one Android will give the result
     * to, and it must be the one that started it. Null for anyone else.
     */
    fun asker(a: Activity): AppSubject? {
        val pkg = a.callingPackage ?: return null
        return (starter(a) as? AppSubject)?.takeIf { it.pkg == pkg }
    }

    /** The app that started a chat, as it is now; one that is gone, or was installed anew, keeps only what it was. */
    fun origin(ctx: Context, json: String): AppSubject? = AppSubject.fromJson(json)?.let { old ->
        app(ctx, old.pkg)?.takeIf { it.key == old.key && it.stamp == old.stamp } ?: old
    }

    /** The apps to show: those that asked or were given something and are still installed, and Glance and, with the workspace, the desktop, which have access from the start. */
    fun apps(ctx: Context): List<AppSubject> {
        val kept = gate.entries().filterKeys { it.startsWith(AppSubject.PREFIX) }
        val there = kept.mapNotNull { (key, e) -> app(ctx, e.pkg)?.takeIf { it.key == key && (!it.foreign || it.stamp == e.stamp) } }
        // one that is gone, or was signed anew, is not shown; what was refused to one of ours stays refused should it come back
        val keys = there.map { it.key }.toSet()
        gate.forget { key, e -> key in kept && key !in keys && (e.foreign || Rule.DENY !in e.rules.values) }
        return (there + listOfNotNull(app(ctx, GLANCE)?.takeIf { it.glance }, if (Workspace.on(ctx)) app(ctx, Kin.DESKTOP)?.takeIf { it.desktop } else null)).distinctBy { it.key }.sortedBy { words(ctx).app(it).lowercase() }
    }

    // ---- other developers' apps ----

    /**
     * Lets other developers' apps ask for access, or shuts them all out at once. Off, their ways in are not there at
     * all: each is a component of its own that Android has switched off, in the manifest and until this says otherwise.
     * The rule says no as well, for an app that still holds a connection from before.
     */
    fun setOthers(ctx: Context, on: Boolean): Boolean {
        val ok = gate.setOthers(on)
        doors(ctx, ok)
        return ok
    }

    /**
     * The components as the rules say: called wherever the two could have come apart (rules that were started over, the
     * app's start). Switched off in any case when the rules could not be [saved].
     */
    @Synchronized fun doors(ctx: Context, saved: Boolean = true) {
        val on = saved && gate.others()
        val pm = ctx.packageManager
        val q = Intent(FOR_OTHERS).setPackage(ctx.packageName)
        val flags = PackageManager.MATCH_DISABLED_COMPONENTS
        val all = pm.queryIntentActivities(q, flags).map { it.activityInfo.name } +
            pm.queryIntentContentProviders(q, flags).map { it.providerInfo.name }
        all.distinct().forEach { name ->
            val c = ComponentName(ctx.packageName, name)
            val state = if (on) PackageManager.COMPONENT_ENABLED_STATE_ENABLED else PackageManager.COMPONENT_ENABLED_STATE_DEFAULT
            if (pm.getComponentEnabledSetting(c) != state) pm.setComponentEnabledSetting(c, state, PackageManager.DONT_KILL_APP)
        }
    }

    // ---- the answer to an app ----

    /** Notes the use; Messaging's own are not. */
    fun used(ctx: Context, who: Subject?, v: Verdict) {
        if (who !is AppSubject || (who.foreign && gate.entries()[who.key] == null)) return
        val name = words(ctx).app(who)
        history.add(who, name, v.allowed, true)
        history.add(who, name, v.denied, false)
    }

    /** What an app is told when not everything it asked for was allowed; null when it was. */
    fun told(ctx: Context, who: Subject?, v: Verdict): Bundle? {
        if (v.ask.isEmpty() && v.denied.isEmpty()) return null
        val q = (who as? AppSubject)?.let { gate.question(it, v.ask) }
        return Bundle().apply {
            putString(EXTRA_ACCESS, DENIED)
            if (q != null) ask(ctx, q, this)
        }
    }

    /** Puts the way to the question [q] into an answer to the app. */
    fun ask(ctx: Context, q: Question, b: Bundle) {
        b.putString(EXTRA_ACCESS, ASK)
        b.putParcelable(EXTRA_QUESTION, PendingIntent.getActivity(ctx, 0, questionIntent(ctx, q),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT))
        b.putString(EXTRA_TEXT, words(ctx).row(q))
    }

    /** Messaging's question screen for [q]: not exported, so an app reaches it only with the PendingIntent it was given. */
    fun questionIntent(ctx: Context, q: Question): Intent = Intent(ACTION_QUESTION, Uri.fromParts(SCHEME, q.id, null)).setPackage(ctx.packageName)
        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
    fun questionId(i: Intent?): String? = i?.data?.takeIf { it.scheme == SCHEME }?.schemeSpecificPart
}
