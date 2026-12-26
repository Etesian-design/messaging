package com.bompotis.etesian.messaging.ai

import org.json.JSONArray
import org.json.JSONObject

/**
 * Who speaks in a group of the user and several agents, one after the other. What the user writes goes to those it
 * names, in that order, or else to everybody in turn. An agent that names another gives that one the next turn. After
 * [MOST] messages of agents without a word from the user it waits ([paused]) until they say that it goes on, so agents
 * that never stop naming each other cost no more than that. One that was kept ([fromJson]) goes on only when the user
 * writes or says so ([held]). Used under one lock at a time; needs no phone.
 */
class Round(private var queue: List<Turn> = emptyList(), said: Int = 0, private var held: Boolean = false) {
    /** [by]: the agent that wanted it; empty: the user. [must]: the user named it, so it answers in any case. */
    data class Turn(val agent: String, val by: String = "", val must: Boolean = false)

    /** Messages of agents since the user wrote, or let it go on. */
    var said = said
        private set
    /** Who speaks now. */
    var now: Turn? = null
        private set
    /** The user wrote while somebody was speaking. */
    private var fresh = false

    val waiting: List<Turn> get() = queue
    val paused get() = now == null && queue.isNotEmpty() && said >= MOST
    val over get() = now == null && queue.isEmpty()

    /** The user wrote: it goes to [named], or to all [members]. It comes before all that was still to be said. */
    fun wrote(named: List<String>, members: List<String>) {
        val new = if (named.isNotEmpty()) named.map { Turn(it, must = true) } else members.map { Turn(it) }
        queue = (queue.filter { it.must && it.by.isEmpty() } + new + queue).distinctBy { it.agent }
        said = 0; held = false
        fresh = now != null
    }

    /** Whose turn it is now; null: nobody's, or it waits for the user ([paused]). */
    fun next(): Turn? {
        if (held || said >= MOST) return null
        now = queue.firstOrNull()
        queue = queue.drop(1)
        return now
    }

    /** Who had the turn wrote something ([message]) or not, and named others in it. */
    fun spoke(message: Boolean, named: List<String> = emptyList()) {
        val who = now ?: return
        if (message) said++
        val new = named.distinct().filter { it != who.agent }.map { n -> Turn(n, who.agent, queue.any { it.agent == n && it.must }) }
        queue = (if (fresh) queue + new else new + queue).distinctBy { it.agent }
        now = null; fresh = false
    }

    fun goOn() { said = 0; held = false }

    /** The user stopped it. What they wrote meanwhile, and nobody has seen yet, stays to be answered. */
    fun stop() { queue = if (fresh) queue.filter { it.by.isEmpty() } else emptyList() }

    /** [agent] is not in the group any more. */
    fun without(agent: String) { queue = queue.filter { it.agent != agent } }

    /** To be kept: whoever speaks now has not spoken yet when it is read again. */
    fun toJson(): String = if (over) "" else JSONObject().put("said", said).put("speaking", now != null)
        .put("queue", JSONArray((listOfNotNull(now) + queue).map { JSONObject().put("agent", it.agent).put("by", it.by).put("must", it.must) })).toString()

    companion object {
        const val MOST = 6

        /** Whoever was speaking and is wanted again speaks once: they see all that was written since. */
        fun fromJson(s: String): Round = runCatching {
            val o = JSONObject(s); val a = o.getJSONArray("queue")
            Round((0 until a.length()).map { i -> a.getJSONObject(i).let { Turn(it.getString("agent"), it.optString("by"), it.optBoolean("must")) } }.let { l -> l.distinctBy { it.agent }.map { t -> t.copy(must = l.any { it.agent == t.agent && it.must }) } }, o.optInt("said"), held = true)
        }.getOrDefault(Round())
        /** Whether somebody was in the middle of an answer when this was kept. */
        fun cut(s: String): Boolean = runCatching { JSONObject(s).optBoolean("speaking") }.getOrDefault(false)

        // ---- names ----

        /** What agents are called where there are several, by id: the second of a name gets a number. */
        fun names(agents: List<Pair<String, String>>): Map<String, String> {
            val out = LinkedHashMap<String, String>()
            val taken = agents.map { it.second.trim().lowercase() }.toMutableSet()
            val seen = HashSet<String>()
            for ((id, name) in agents) {
                val n = name.trim()
                out[id] = if (seen.add(n.lowercase())) n else generateSequence(2) { it + 1 }.map { "$n $it" }.first { taken.add(it.lowercase()) }
            }
            return out
        }

        private class Mention(val agent: String, val from: Int, val to: Int)

        /** Where [text] has one of [names] as a whole, the longest that fits. */
        private fun mentions(text: String, names: Map<String, String>): List<Mention> {
            val by = names.entries.filter { it.value.isNotEmpty() }.sortedByDescending { it.value.length }
            fun word(i: Int) = i in text.indices && text[i].isLetterOrDigit()
            val out = ArrayList<Mention>()
            var i = 0
            while (i < text.length) {
                val hit = if (word(i - 1)) null else by.firstOrNull { (_, n) -> text.regionMatches(i, n, 0, n.length, ignoreCase = true) && !(n.last().isLetterOrDigit() && word(i + n.length)) }
                if (hit == null) { i++; continue }
                out += Mention(hit.key, i, i + hit.value.length)
                i += hit.value.length
            }
            return out
        }

        private fun at(text: String, m: Mention) = m.from > 0 && text[m.from - 1] == '@' && !(m.from > 1 && text[m.from - 2].isLetterOrDigit())

        /** Whether a line of [text] begins with [m], and it is spoken to there: "News editor, …" or "News editor: …". */
        private fun called(text: String, m: Mention) = text.substring(text.lastIndexOf('\n', m.from - 1) + 1, m.from).all { it.isWhitespace() || it in "*_>#-" } &&
            text.substring(m.to).trimStart('*', '_').firstOrNull().let { it == ',' || it == ':' }

        /**
         * Whom the user names in [text], in that order: "@news editor" anywhere, "news editor, …" at the beginning of a line,
         * or the name anywhere just as it is written. "What should I cook?" is not for the agent "Cook" alone.
         */
        fun named(text: String, names: Map<String, String>): List<String> =
            mentions(text, names).filter { at(text, it) || called(text, it) || text.substring(it.from, it.to) == names[it.agent] }.map { it.agent }.distinct()

        /**
         * Whom an agent speaks to in [text]: "@News editor" anywhere, or "News editor, …" at the beginning of a line. One it
         * only speaks of is not asked.
         */
        fun addressed(text: String, names: Map<String, String>): List<String> = mentions(text, names).filter { at(text, it) || called(text, it) }.map { it.agent }.distinct()

        /** Those that [text] has after an "@", in that order. */
        fun at(text: String, names: Map<String, String>): List<String> = mentions(text, names).filter { at(text, it) }.map { it.agent }.distinct()

        // ---- nothing to say ----

        /** What an agent answers that has nothing to say. */
        const val PASS = "NOTHING TO ADD"
        private val PASSES = listOf("nothing to add", "i have nothing to add")
        private fun plain(text: String) = text.lowercase().replace(Regex("[^\\p{L}]+"), " ").trim()

        fun passes(text: String) = plain(text).let { it.isEmpty() || it in PASSES }
        /** Whether an answer that begins with [text] can still become that. */
        fun mayPass(text: String) = plain(text).let { t -> PASSES.any { it.startsWith(t) } }

        /** An answer without its writer's own [name] in front, which some models put there. */
        fun clean(text: String, name: String): String {
            val t = text.trimStart()
            val start = t.trimStart('*', '_')
            if (name.isEmpty() || !start.startsWith(name, ignoreCase = true)) return text
            val after = start.substring(name.length).trimStart('*', '_')
            return if (after.startsWith(":")) after.drop(1).trimStart('*', '_', ' ', '\n') else text
        }
    }
}

/**
 * What the user let an agent have of what others in its group were given, and what not: by kind, the conversations, or
 * null for all, as not known which. It holds for the same messages, at the same place, until they clear the group's memory.
 */
class Handed(private val place: String, yes: Map<String, Set<String>?> = emptyMap(), no: Map<String, Set<String>?> = emptyMap(), told: Map<String, Set<String>?> = emptyMap()) {
    private val yes = HashMap(yes); private val no = HashMap(no); private val told = HashMap(told)

    private fun holds(m: Map<String, Set<String>?>, what: Map<String, Set<String>?>) = what.all { (k, c) -> k in m && m[k].let { it == null || c != null && it.containsAll(c) } }
    private fun put(m: MutableMap<String, Set<String>?>, what: Map<String, Set<String>?>) =
        what.forEach { (k, c) -> m[k] = if (c == null || k in m && m[k] == null) null else m[k].orEmpty() + c }

    /** What the user said about this before; null: nothing. */
    fun said(what: Map<String, Set<String>?>): Boolean? = if (holds(no, what)) false else if (holds(yes, what)) true else null
    fun say(what: Map<String, Set<String>?>, may: Boolean) = put(if (may) yes else no, what)
    /** Whether the user has to be told that this was left out: once. */
    fun tell(what: Map<String, Set<String>?>): Boolean = !holds(told, what).also { put(told, what) }

    /** Whether the user was told that something found before was left out for where the agent runs now; it counts as told from here on. */
    fun told() = !tell(mapOf("place" to null))

    private fun json(m: Map<String, Set<String>?>) = JSONObject().apply { m.forEach { (k, c) -> put(k, c?.let { JSONArray(it) } ?: JSONObject.NULL) } }
    fun toJson(): String = JSONObject().put("place", place).put("yes", json(yes)).put("no", json(no)).put("told", json(told)).toString()

    companion object {
        /** As it was kept; what was said about the agent at another place counts no longer. */
        fun fromJson(s: String, place: String): Handed = runCatching {
            val o = JSONObject(s)
            if (o.getString("place") != place) return Handed(place)
            fun map(n: String) = o.getJSONObject(n).let { m -> m.keys().asSequence().associateWith { k -> if (m.isNull(k)) null else m.getJSONArray(k).let { a -> (0 until a.length()).map { a.getString(it) }.toSet() } } }
            Handed(place, map("yes"), map("no"), map("told"))
        }.getOrDefault(Handed(place))
    }
}
