package com.bompotis.etesian.messaging.ai

import android.Manifest
import android.content.ContentUris
import android.content.Context
import android.content.pm.PackageManager
import android.provider.CalendarContract.Instances
import com.bompotis.etesian.messaging.access.Tick
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.ZoneOffset
import java.util.Locale
import org.json.JSONObject

/** A page a search found: its first sentences, and where it is. */
data class Found(val title: String, val extract: String, val url: String)

/** Looks words up in public. Never on the main thread; throws when it cannot. */
fun interface LookUp { fun find(words: String, language: String, call: Call): List<Found> }

/** An entry of the user's calendar: what, when and where, and nothing else that stands in it. */
data class Appointment(val title: String, val start: Long, val end: Long, val wholeDay: Boolean, val place: String)

/** The user's calendar on some days, the last one included. Null while Messaging may not read it. Never on the main thread. */
fun interface Agenda { fun between(from: LocalDate, to: LocalDate): List<Appointment>? }

/** What a model can be let use when a message arrives. None of them changes anything. */
class Sources(val lookUp: LookUp? = null, val agenda: Agenda? = null,
              /** The tools of the user's MCP servers that they ticked for it. */
              val tools: (Set<Tick>) -> Toolbox? = { null })

/**
 * Wikipedia's own public search (its API; no key, no account): the first sentences of the pages that fit best. No page
 * is opened by its address, so there is none for anybody to make up.
 */
object Wikipedia : LookUp {
    const val PAGES = 3
    /** %s: the language. Tests have their own. */
    var site = "https://%s.wikipedia.org"
    private const val MAX = 200_000
    /** As Wikimedia asks of every app: its name, and where to find who makes it. */
    private const val AGENT = "EtesianMessaging/1.0 (https://github.com/Etesian-design/messaging)"

    fun address(words: String, language: String): String {
        val l = language.lowercase().takeIf { Regex("[a-z]{2,3}").matches(it) } ?: Locale.getDefault().language.takeIf { Regex("[a-z]{2,3}").matches(it) } ?: "en"
        return site.format(l) + "/w/api.php?action=query&format=json&formatversion=2&generator=search&gsrlimit=$PAGES" +
            "&prop=extracts%7Cinfo&inprop=url&exintro=1&explaintext=1&exlimit=$PAGES&exchars=700&gsrsearch=" + URLEncoder.encode(words, "UTF-8")
    }

    fun parse(body: String): List<Found> {
        val pages = JSONObject(body).optJSONObject("query")?.optJSONArray("pages") ?: return emptyList()
        return (0 until pages.length()).map { pages.getJSONObject(it) }.sortedBy { it.optInt("index") }
            .map { Found(it.optString("title"), it.optString("extract").trim(), it.optString("fullurl")) }.filter { it.extract.isNotEmpty() }
    }

    override fun find(words: String, language: String, call: Call): List<Found> {
        val c = URL(address(words, language)).openConnection() as HttpURLConnection
        val stop = { c.disconnect() }
        call.alsoCancel += stop
        try {
            c.connectTimeout = 10_000; c.readTimeout = 15_000
            c.setRequestProperty("User-Agent", AGENT)
            if (c.responseCode != 200) throw IOException("Wikipedia answered ${c.responseCode}")
            return parse(c.inputStream.use { s -> s.reader(Charsets.UTF_8).let { r ->
                val out = StringBuilder(); val buf = CharArray(8192)
                while (out.length < MAX) { val n = r.read(buf); if (n < 0) break; out.append(buf, 0, n) }
                out.toString()
            } })
        } finally { call.alsoCancel -= stop; c.disconnect() }
    }
}

/** Android's calendar, as the user sees it: calendars that are hidden there are left out here. */
class PhoneAgenda(private val ctx: Context, private val zone: ZoneId = ZoneId.systemDefault()) : Agenda {
    companion object {
        private const val MOST = 40
        fun readable(ctx: Context) = ctx.checkSelfPermission(Manifest.permission.READ_CALENDAR) == PackageManager.PERMISSION_GRANTED
    }

    override fun between(from: LocalDate, to: LocalDate): List<Appointment>? {
        if (!readable(ctx)) return null
        val start = from.atStartOfDay(zone).toInstant().toEpochMilli(); val end = to.plusDays(1).atStartOfDay(zone).toInstant().toEpochMilli()
        val uri = Instances.CONTENT_URI.buildUpon().also { ContentUris.appendId(it, start); ContentUris.appendId(it, end) }.build()
        return ctx.contentResolver.query(uri, arrayOf(Instances.TITLE, Instances.BEGIN, Instances.END, Instances.ALL_DAY, Instances.EVENT_LOCATION),
            Instances.VISIBLE + "=1", null, Instances.BEGIN + " ASC")?.use { c ->
            buildList {
                while (c.moveToNext() && size < MOST) {
                    val a = Appointment(c.getString(0).orEmpty(), c.getLong(1), c.getLong(2), c.getInt(3) != 0, c.getString(4).orEmpty())
                    // whole days are kept in UTC, so those of a neighbouring day can come along
                    if (!a.wholeDay || (day(a.start) <= to && day(a.end - 1) >= from)) add(a)
                }
            }
        }
    }

    private fun day(utc: Long) = Instant.ofEpochMilli(utc).atZone(ZoneOffset.UTC).toLocalDate()
}
