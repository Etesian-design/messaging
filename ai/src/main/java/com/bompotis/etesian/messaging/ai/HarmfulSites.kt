// SPDX-License-Identifier: AGPL-3.0-only
package com.bompotis.etesian.messaging.ai

import android.app.job.JobInfo
import android.app.job.JobParameters
import android.app.job.JobScheduler
import android.app.job.JobService
import android.content.ComponentName
import android.content.Context
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.net.ConnectivityManager
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import java.io.BufferedInputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest
import java.util.concurrent.Executors
import org.json.JSONObject

/**
 * Whether the site of a link is on a list of harmful sites. Cloud Companion has such lists for all of the user's devices, and is told
 * the site's name. Without it an Etesian phone has one in Shield, its firewall, and any other phone keeps a small list here. No link
 * and no name goes to anybody else.
 */
object HarmfulSites {
    /** [known]: there was a list to look in. [lists]: the names of those that have the site. */
    data class Found(val known: Boolean, val lists: List<String>)

    const val NAME = "HaGeZi Threat Intelligence Feeds"
    private const val URL_MINI = "https://cdn.jsdelivr.net/gh/hagezi/dns-blocklists@latest/wildcard/tif.mini-onlydomains.txt"
    private const val JOB = 1005
    private const val DAY = 24 * 3600_000L
    private const val ANSWER_MS = 4000L
    private val io = Executors.newSingleThreadExecutor()
    private val main by lazy { Handler(Looper.getMainLooper()) }

    private fun prefs(ctx: Context) = ctx.getSharedPreferences("harmful_sites", Context.MODE_PRIVATE)
    private fun list(ctx: Context) = SiteList(File(ctx.filesDir, "harmful.sites"), URL_MINI)

    fun on(ctx: Context) = prefs(ctx).getBoolean("on", true)

    /** Off: the list is deleted and none is fetched. */
    fun set(ctx: Context, on: Boolean) {
        prefs(ctx).edit().putBoolean("on", on).apply()
        start(ctx)
        if (!on) ctx.applicationContext.let { c -> io.execute { list(c).delete(); Shield.keep(c, false) } }
    }

    /** Once a day, also after a restart of the phone's app; Android keeps the job. */
    fun start(ctx: Context) {
        val jobs = ctx.getSystemService(JobScheduler::class.java) ?: return
        if (!on(ctx)) return jobs.cancel(JOB)
        if (jobs.getPendingJob(JOB) == null) jobs.schedule(JobInfo.Builder(JOB, ComponentName(ctx, HarmfulSitesJob::class.java))
            .setRequiredNetworkType(JobInfo.NETWORK_TYPE_ANY).setRequiresBatteryNotLow(true).setPeriodic(DAY).build())
    }

    /** Looks [site] up; [done] runs on the main thread, once. */
    fun look(ctx: Context, site: String, done: (Found) -> Unit) {
        val app = ctx.applicationContext
        ask(app, "POST", "/phe/linkcheck/check", JSONObject().put("site", site).toString()) { body ->
            val server = body?.let(::parse)
            if (server?.known == true) done(server)
            else io.execute {
                val found = Shield.check(app, site) ?: list(app).has(site).let { own -> Found(own != null, if (own == true) listOf(NAME) else emptyList()) }
                main.post { done(found) }
            }
        }
    }

    fun parse(body: String): Found? = runCatching {
        val o = JSONObject(body)
        val l = o.getJSONArray("lists")
        Found(o.getBoolean("ready"), (0 until l.length()).map { l.getString(it) })
    }.getOrNull()

    /** The server has lists of its own: this phone needs none. */
    fun serves(body: String): Boolean = runCatching {
        val o = JSONObject(body)
        val l = o.getJSONArray("lists")
        o.getBoolean("on") && (0 until l.length()).any { l.getJSONObject(it).optLong("ts") > 0 }
    }.getOrDefault(false)

    /** Cloud Companion's answer through the Companion app; null when it has none in time. On the main thread. */
    private fun ask(ctx: Context, method: String, path: String, body: String?, done: (String?) -> Unit) {
        var over = false
        fun end(b: String?) { if (!over) { over = true; done(b) } }
        main.post {
            val bridge = CloudCompanion.bridge ?: return@post end(null)
            main.postDelayed({ end(null) }, ANSWER_MS)
            bridge.rest(ctx, method, path, body) { status, b -> end(b.takeIf { status == 200 }) }
        }
    }

    internal fun renew(ctx: Context, done: () -> Unit) = ask(ctx, "GET", "/phe/linkcheck", null) { body ->
        io.execute {
            val own = list(ctx)
            val served = body != null && serves(body)
            // Shield keeps its list while it is asked for one; what it has needs no copy here
            val shield = Shield.keep(ctx, on(ctx) && !served)
            if (!on(ctx) || served || shield) own.delete()
            else {
                // on mobile data once a week is enough
                val metered = ctx.getSystemService(ConnectivityManager::class.java)?.isActiveNetworkMetered != false
                if (own.age() > (if (metered) 7 * DAY else DAY / 2)) runCatching { own.renew() }
                if (!on(ctx)) own.delete()
            }
            main.post(done)
        }
    }
}

/** The list of an Etesian phone, in Shield (vendor/etesian/shield, HarmfulSites.kt there). Not on the main thread: Shield may have to start. */
internal object Shield {
    const val AUTHORITY = "com.bompotis.etesian.shield.sites"
    const val PERMISSION = "com.bompotis.etesian.shield.permission.CHECK_SITES"

    /** Only the phone's own Shield, not an app that took its name. */
    private fun there(ctx: Context) = ctx.checkSelfPermission(PERMISSION) == PackageManager.PERMISSION_GRANTED &&
        ctx.packageManager.resolveContentProvider(AUTHORITY, 0)?.applicationInfo?.let { it.flags and ApplicationInfo.FLAG_SYSTEM != 0 } == true

    private fun call(ctx: Context, method: String, arg: String?, extras: Bundle?): Bundle? =
        if (!there(ctx)) null else runCatching { ctx.contentResolver.call(AUTHORITY, method, arg, extras) }.getOrNull()

    /** null: there is no Shield, or it has no list yet. */
    fun check(ctx: Context, site: String): HarmfulSites.Found? =
        call(ctx, "check", site, null)?.let { answer(it.getBoolean("known"), it.getBoolean("harmful"), it.getString("list")) }

    fun answer(known: Boolean, harmful: Boolean, list: String?): HarmfulSites.Found? =
        if (!known) null else HarmfulSites.Found(true, if (harmful) listOf(list ?: HarmfulSites.NAME) else emptyList())

    /** false: there is no Shield, so the app needs a list of its own. */
    fun keep(ctx: Context, on: Boolean): Boolean = call(ctx, "keep", null, Bundle().apply { putBoolean("on", on) }) != null
}

/** The list is renewed. */
class HarmfulSitesJob : JobService() {
    override fun onStartJob(p: JobParameters): Boolean { HarmfulSites.renew(applicationContext) { jobFinished(p, false) }; return true }
    override fun onStopJob(p: JobParameters) = false
}

/** A list of sites from [url], a name on each line, kept in [file] as the names' hashes. A site below a listed one is meant as well. */
class SiteList(
    private val file: File, private val url: String,
    private val open: (String) -> HttpURLConnection = { URL(it).openConnection() as HttpURLConnection },
    private val now: () -> Long = System::currentTimeMillis,
) {
    private class Kept(val tag: String, val time: Long, val names: LongArray)

    /** Since it was last the newest. */
    fun age(): Long = read()?.let { (now() - it.time).takeIf { a -> a >= 0 } } ?: Long.MAX_VALUE

    /** null: there is no list, or one so old that it says nothing any more. */
    fun has(site: String): Boolean? {
        val k = read()?.takeIf { now() - it.time in 0..OLD } ?: return null
        var n = clean(site) ?: return false
        while (true) {
            if (k.names.binarySearch(hash(n)) >= 0) return true
            n = n.substringAfter('.')
            if ('.' !in n) return false
        }
    }

    fun delete() { file.delete() }

    /** Throws when it can't be had; what was there stays then. */
    fun renew() {
        val was = read()
        val c = open(url)
        try {
            c.connectTimeout = 15_000; c.readTimeout = 30_000
            if (was != null && was.tag.isNotEmpty()) c.setRequestProperty("If-None-Match", was.tag)
            val status = c.responseCode
            if (status == 304 && was != null) return write(Kept(was.tag, now(), was.names))
            if (status != 200) throw IOException("HTTP $status")
            var bad = 0
            var names = LongArray(1 shl 16)
            var n = 0
            var room = MAX
            c.inputStream.bufferedReader().useLines { lines ->
                for (l in lines) {
                    room -= l.length + 1
                    if (room < 0) throw IOException("too long")
                    val t = l.trim()
                    if (t.isEmpty() || t[0] == '#') continue
                    val name = clean(t)
                    if (name == null) { bad++; continue }
                    if (n == names.size) names = names.copyOf(2 * n)
                    names[n++] = hash(name)
                }
            }
            // a page with an error, or half of a list, is worse than yesterday's
            if (n == 0 || bad > n / 10 || was != null && 2 * n < was.names.size) throw IOException("no list: $n names, $bad other lines")
            write(Kept(c.getHeaderField("ETag").orEmpty(), now(), names.copyOf(n).apply { sort() }))
        } finally { c.disconnect() }
    }

    private fun write(k: Kept) {
        val tmp = File(file.path + ".new")
        DataOutputStream(tmp.outputStream().buffered()).use { o ->
            o.writeInt(MAGIC); o.writeUTF(k.tag); o.writeLong(k.time); o.writeInt(k.names.size); k.names.forEach(o::writeLong)
        }
        if (!tmp.renameTo(file)) { tmp.delete(); throw IOException("can't write $file") }
    }

    private fun read(): Kept? = if (!file.exists()) null else runCatching {
        DataInputStream(BufferedInputStream(file.inputStream(), 1 shl 16)).use { i ->
            check(i.readInt() == MAGIC)
            val tag = i.readUTF(); val time = i.readLong(); val n = i.readInt()
            check(n > 0 && 8L * n < file.length())
            Kept(tag, time, LongArray(n) { i.readLong() })
        }
    }.getOrNull()

    private val sha = MessageDigest.getInstance("SHA-256")
    private fun hash(n: String): Long { val d = sha.digest(n.toByteArray()); var h = 0L; for (i in 0 until 8) h = h shl 8 or (d[i].toLong() and 0xff); return h }

    companion object {
        private const val MAGIC = 0x45534c31
        private const val OLD = 14 * 24 * 3600_000L
        private const val MAX = 32 shl 20
        private val NAME = Regex("[a-z0-9_-]+(\\.[a-z0-9_-]+)+")
        private val NUMBER = Regex("[0-9.]+")

        /** A site's name as the lists write it, without a port; null for what is none, as a number. */
        internal fun clean(site: String): String? =
            site.trim().lowercase().substringBefore(':').removeSuffix(".").takeIf { it.length <= 253 && NAME.matches(it) && !NUMBER.matches(it) }
    }
}
