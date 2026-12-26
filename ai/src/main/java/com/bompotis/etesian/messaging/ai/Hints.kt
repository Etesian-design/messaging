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
    /** What an app prepared by its smart feature ([FeatureBox]), and only that app [pkg], called [app], opens it. [extras]: texts, whole and other numbers, yes or no. */
    data class Open(val pkg: String, val app: String, val label: String, val action: String, val type: String = "", val data: String = "", val extras: Map<String, Any> = emptyMap()) : Act {
        fun toJson(): JSONObject = JSONObject().put("package", pkg).put("app", app).put("label", label).put("action", action).put("type", type).put("data", data).put("extras", JSONObject(extras))

        companion object {
            private const val EXTRAS = 30
            private const val MOST = 20_000
            private val ACTION = Regex("[A-Za-z0-9_.]{1,200}")
            private val TYPE = Regex("[A-Za-z0-9.+*_-]{1,100}/[A-Za-z0-9.+*_-]{1,100}")
            /** These are not an app's own: files, code, and whole intents in one line. */
            private val NOT = setOf("file", "javascript", "intent", "android-app", "data")

            /** [o] as the app [pkg] gave it, or as it was kept. What it says beside this (another app, a component, flags, grants) is not read. Null when it is no use. */
            fun of(pkg: String, app: String, o: JSONObject): Open? {
                val label = Features.line(o.optString("label"), 200); val action = o.optString("action"); val type = o.optString("type"); val data = o.optString("data")
                if (label.isEmpty() || !ACTION.matches(action) || type.isNotEmpty() && !TYPE.matches(type)) return null
                if (data.isNotEmpty() && (data.length > 2000 || data.any { it.isWhitespace() || it.isISOControl() } || data.substringBefore(':', "").lowercase().let { it.isEmpty() || it in NOT })) return null
                val x = o.optJSONObject("extras") ?: JSONObject()
                if (x.length() > EXTRAS || x.toString().length > MOST) return null
                val extras = LinkedHashMap<String, Any>()
                for (k in x.keys()) when (val v = x.get(k)) {
                    is String, is Boolean -> extras[k] = v
                    is Int -> extras[k] = v.toLong()
                    is Long, is Double -> extras[k] = v
                    is kotlin.Number -> extras[k] = v.toDouble()
                    else -> return null
                }
                return Open(pkg, app, label, action, type, data, extras)
            }
        }
    }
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
            is Act.Open -> a.toJson()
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
                    a.has("package") -> Act.Open.of(a.getString("package"), a.getString("app"), a)!!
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
