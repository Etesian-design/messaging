package com.bompotis.etesian.messaging.access

import org.json.JSONArray
import org.json.JSONObject

/**
 * Who used what lately, on this phone only: at most [MAX] lines, and the last use of each app and model. The same use
 * again within [SAME_MS] (a search at each keystroke) moves its line's time. A history that cannot be read is an empty
 * one: it decides nothing.
 */
class History(private val keep: Keep, private val now: () -> Long = { System.currentTimeMillis() },
              /** Runs the writing, away from the caller's thread. */
              private val later: (() -> Unit) -> Unit = { it() }) {
    companion object {
        const val MAX = 100
        const val SAME_MS = 5 * 60_000L
        /** A moved time alone is written this often. */
        private const val WRITE_MS = 30_000L
    }

    private var uses: MutableList<Use>? = null
    private val last = HashMap<String, Use>()
    private var writtenAt = 0L

    private fun uses(): MutableList<Use> = uses ?: ArrayList<Use>().also { l ->
        runCatching {
            val o = JSONObject(keep.load() ?: return@runCatching)
            fun each(n: String, f: (Use) -> Unit) { val a = o.getJSONArray(n); for (i in 0 until a.length()) f(Use.fromJson(a.getJSONObject(i))) }
            each("uses") { l += it }
            each("last") { last[it.who] = it }
        }
        uses = l
    }

    @Synchronized fun add(who: Subject, name: String, what: Set<Capability>, allowed: Boolean) {
        if (what.isEmpty() || who === Self) return
        val l = uses(); val t = now()
        val u = Use(who.key, name, what, t, allowed)
        val i = l.indexOfFirst { it.who == u.who && it.what == what && it.allowed == allowed && t - it.at in 0..SAME_MS }
        if (i >= 0) l.removeAt(i)
        l.add(0, u)
        while (l.size > MAX) l.removeAt(l.size - 1)
        if (allowed) last[u.who] = u
        if (i < 0 || t - writtenAt > WRITE_MS) write()
    }

    private fun write() {
        writtenAt = now()
        val text = JSONObject().put("uses", JSONArray(uses().map { it.toJson() })).put("last", JSONArray(last.values.map { it.toJson() })).toString()
        later { runCatching { keep.save(text) } }
    }

    /** Newest first. */
    @Synchronized fun list(): List<Use> = uses().toList()
    /** The last time [who] used something it was allowed to. */
    @Synchronized fun last(who: String): Use? { uses(); return last[who] }
    @Synchronized fun clear() { uses().clear(); last.clear(); write() }
}
