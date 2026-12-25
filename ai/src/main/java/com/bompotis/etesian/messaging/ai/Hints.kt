package com.bompotis.etesian.messaging.ai

import com.bompotis.etesian.messaging.access.Sending
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.ZoneId
import java.time.ZoneOffset
import org.json.JSONArray
import org.json.JSONObject

/** Something the assistant looked up for a message that arrived: [what], in Wikipedia, the calendar (the days, from/to) or [where], an MCP server. */
data class Look(val kind: Kind, val what: String, val where: String = "") {
    enum class Kind { WIKIPEDIA, CALENDAR, TOOL }
}

/** Something it prepared beside its words. A button; nothing happens before the user taps it, and then another app opens, filled in. */
sealed interface Act {
    /** An event, which the user saves in the calendar app. Whole days: [start] and [end] are midnights in UTC. */
    data class Event(val title: String, val start: Long, val end: Long, val wholeDay: Boolean, val place: String) : Act
    data class Place(val address: String) : Act
    data class Number(val number: String) : Act
    data class Link(val url: String) : Act
}

/** What the assistant has to say about messages that arrived, for the user alone: [text], up to three [replies] to choose from, [acts], and what it [looked] up. */
data class Hint(val text: String = "", val replies: List<String> = emptyList(), val acts: List<Act> = emptyList(), val looked: List<Look> = emptyList()) {
    /** Nothing in it but what was looked up. */
    val silent get() = text.isEmpty() && replies.isEmpty() && acts.isEmpty()

    fun toJson(): String = JSONObject().put("text", text).put("replies", JSONArray(replies)).put("acts", JSONArray(acts.map { a ->
        when (a) {
            is Act.Event -> JSONObject().put("event", a.title).put("start", a.start).put("end", a.end).put("whole_day", a.wholeDay).put("place", a.place)
            is Act.Place -> JSONObject().put("address", a.address)
            is Act.Number -> JSONObject().put("number", a.number)
            is Act.Link -> JSONObject().put("url", a.url)
        }
    })).put("looked", JSONArray(looked.map { JSONObject().put("kind", it.kind.name).put("what", it.what).put("where", it.where) })).toString()

    companion object {
        const val REPLIES = 3
        const val ACTS = 3
        const val MAX_TEXT = 1200
        const val MAX_REPLY = 500

        private fun <T> list(a: JSONArray, one: (JSONObject) -> T) = (0 until a.length()).map { one(a.getJSONObject(it)) }
        fun fromJson(s: String): Hint = JSONObject(s).let { o ->
            Hint(o.getString("text"), o.getJSONArray("replies").let { a -> (0 until a.length()).map { a.getString(it) } }, list(o.getJSONArray("acts")) { a ->
                when {
                    a.has("event") -> Act.Event(a.getString("event"), a.getLong("start"), a.getLong("end"), a.getBoolean("whole_day"), a.getString("place"))
                    a.has("address") -> Act.Place(a.getString("address"))
                    a.has("number") -> Act.Number(a.getString("number"))
                    else -> Act.Link(a.getString("url"))
                }
            }, list(o.getJSONArray("looked")) { Look(Look.Kind.valueOf(it.getString("kind")), it.getString("what"), it.getString("where")) })
        }

        /** An event as a model gives it: "2027-01-02T20:00", or a date alone for whole days. Null when it is none. */
        fun event(a: JSONObject, zone: ZoneId): Act.Event? {
            val title = Sending.text(a.optString("title")).replace('\n', ' ').take(200).ifEmpty { return null }
            val place = Sending.text(a.optString("place")).replace('\n', ' ').take(200)
            val from = a.optString("start").trim(); val to = a.optString("end").trim()
            return runCatching {
                if (from.length <= 10) {
                    val d = LocalDate.parse(from); val e = runCatching { LocalDate.parse(to.take(10)) }.getOrNull()?.takeIf { it >= d } ?: d
                    // the calendar counts the day after the last one as the end
                    fun at(x: LocalDate) = x.atStartOfDay(ZoneOffset.UTC).toInstant().toEpochMilli()
                    Act.Event(title, at(d), at(e.plusDays(1)), true, place)
                } else {
                    // the time as it is written, in the phone's own zone: what a model adds behind it is a guess
                    fun at(s: String) = LocalDateTime.parse(Regex("^\\d{4}-\\d\\d-\\d\\d[T ]\\d\\d:\\d\\d").find(s)!!.value.replace(' ', 'T')).atZone(zone).toInstant().toEpochMilli()
                    val s = at(from)
                    Act.Event(title, s, runCatching { at(to) }.getOrNull()?.takeIf { it > s } ?: (s + 3600_000L), false, place)
                }
            }.getOrNull()
        }
    }
}
