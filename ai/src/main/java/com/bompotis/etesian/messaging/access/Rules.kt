package com.bompotis.etesian.messaging.access

import org.json.JSONArray
import org.json.JSONObject

/** What the user decided for one capability of one app or agent. In order: a later one is stricter. */
enum class Rule(val id: String) {
    ALLOW("allow"), ASK("ask"), DENY("deny");

    /** The stricter of the two. */
    infix fun and(o: Rule): Rule = if (ordinal >= o.ordinal) this else o

    companion object {
        /** A word this version does not know is a no. */
        fun of(id: String?): Rule = entries.firstOrNull { it.id == id } ?: DENY
    }
}

/** What an app ([apps]) or an agent ([models]) can be allowed to do with Messaging. [id] is what is kept on disk. */
enum class Capability(val id: String, val apps: Boolean, val models: Boolean) {
    /** Search the texts (SMS and MMS). */
    TEXTS("texts", true, true),
    /** Search the chats from other networks. */
    CHATS("chats", true, true),
    /** Search the chats that are encrypted from end to end. */
    ENCRYPTED("encrypted_chats", true, true),
    /** Write to somebody over SMS or a chat, in the user's name ([Sending]). */
    SEND("send", true, true),
    /**
     * A model: act by itself when a message arrives; an app: be told of it ([Listeners]). Of the people chosen for it.
     * Allowed or not, there is nobody to ask.
     */
    NEWS("new_messages", true, true),
    /** The list of conversations: names and times; the latest words only with the search of that kind of message. */
    CONVERSATIONS("conversations", true, false),
    /** Show a conversation, an AI chat or the assistant's settings on the screen. */
    OPEN("open", true, false),
    /** Whether an assistant is set up, and one-shot answers. */
    ASSISTANT("assistant", true, false),
    /** Start an AI chat, or keep a finished question and answer as one. */
    START_AI("start_ai_chats", true, false),
    /** Search the AI chats. */
    AI_CHATS("ai_chats", true, false),
    /** See and change what is in the AI workspace, and ask there: Etesian's desktop alone ([AppSubject.desktop]). */
    WORKSPACE("workspace", true, false),
    /** Search the rest of the phone through Etesian Glance. */
    PHONE("phone", false, true),
    /** Use what other apps offer ([com.bompotis.etesian.messaging.ai.FeatureBox]), of those the user put into the AI workspace, and only there. */
    FEATURES("smart_features", false, true),
    /** Call the tools of the user's MCP servers. */
    MCP("mcp", false, true),
    /** Open results, links, the dialer, a new text or email (written, never sent). */
    LEAVE("open_apps", false, true);

    companion object {
        fun of(id: String?): Capability? = entries.firstOrNull { it.id == id }
        /** What an app can be allowed at all, as its page and its question have it. */
        fun of(app: AppSubject): List<Capability> = entries.filter { it.apps && (it != WORKSPACE || app.desktop) }
        /** The kinds of messages: what reading one of them needs. */
        val MESSAGES: Set<Capability> = setOf(TEXTS, CHATS, ENCRYPTED)
        /** Those the user also chooses the people for: whose messages, or who is written to. */
        val PEOPLE: Set<Capability> = MESSAGES + SEND + NEWS
    }
}

/** Who asks. [stamp] tells one installation, or one address, from another that has the same [key]. */
sealed interface Subject {
    val key: String
    val stamp: String
    /** The rule while the user has not decided. */
    fun default(c: Capability): Rule
    /** Whose messages, while the user has not decided. */
    fun people(c: Capability): People = People.EVERYONE
}

/** Messaging itself: always let through, also when the rules cannot be read. */
object Self : Subject {
    override val key = "self"
    override val stamp = ""
    override fun default(c: Capability) = Rule.ALLOW
}

/**
 * Another app: its package and the certificate it is signed with, never the name alone. Apps that share a user id
 * ([shared], its name) can use each other's access, so they are one subject. [stamp] is when it was installed: an app
 * that was removed and installed again starts anew. [glance]: Etesian Glance, signed as Messaging is. [foreign]:
 * another developer's app: it has only what the user gave it when it asked, and that only while the user lets such
 * apps in at all ([Rules.others]). [desktop]: Etesian's home screen ([Kin.DESKTOP]).
 */
data class AppSubject(val pkg: String, val cert: String, override val stamp: String, val shared: String = "",
                      val glance: Boolean = false, val foreign: Boolean = false, val desktop: Boolean = false) : Subject {
    override val key get() = PREFIX + (if (shared.isEmpty()) pkg else "uid:$shared") + "@" + cert

    /** Glance keeps what it could do before there were rules; what is new asks. */
    override fun default(c: Capability) = when {
        // there is no way to fill the workspace but the desktop, and what comes from there is the user's own drag
        c == Capability.WORKSPACE -> if (desktop) Rule.ALLOW else Rule.DENY
        foreign || c == Capability.NEWS -> Rule.DENY
        glance && c != Capability.ENCRYPTED && c != Capability.SEND -> Rule.ALLOW
        else -> Rule.ASK
    }

    override fun people(c: Capability) = if (foreign) People.SAVED else People.EVERYONE

    /** Kept with a chat the app started. */
    fun toJson(): String = JSONObject().put("package", pkg).put("cert", cert).put("stamp", stamp).put("shared", shared)
        .put("glance", glance).put("foreign", foreign).toString()

    companion object {
        const val PREFIX = "app:"
        /** What [toJson] wrote; null for none. Text that is not that is an app nobody knows ([UNKNOWN]). */
        fun fromJson(s: String): AppSubject? = if (s.isEmpty()) null else runCatching {
            val o = JSONObject(s)
            AppSubject(o.getString("package"), o.getString("cert"), o.getString("stamp"), o.optString("shared"),
                o.optBoolean("glance"), o.optBoolean("foreign"))
        }.getOrDefault(UNKNOWN)
        val UNKNOWN = AppSubject("?", "?", "?", foreign = true)
    }
}

/**
 * An agent, by its [id]. [stamp] is where its model runs ([Place.stamp]): what was allowed for one place says nothing
 * about another, so an agent that is given a model somewhere else has to ask again. [was]: how results were marked
 * that this same model at this same place was given before there were agents.
 */
data class AgentSubject(val id: String, override val stamp: String, val onPhone: Boolean, val was: String = "") : Subject {
    override val key get() = PREFIX + id
    /** Where what is found is sent: this agent at this place. Kept with each result, so no other gets it. */
    val destination get() = "$key@$stamp"
    /** Whether what is marked with [by] went to this agent, here. */
    fun has(by: String) = by == destination || (was.isNotEmpty() && by == was)
    /** Whether what is marked with [by] was written where this agent runs, by whichever agent. */
    fun there(by: String) = has(by) || by.startsWith(PREFIX) && by.substringAfter('@', "").let { it.isNotEmpty() && it == stamp }

    override fun default(c: Capability) = when {
        // that the user put an app into the workspace is the yes
        c == Capability.FEATURES -> Rule.ALLOW
        c == Capability.ENCRYPTED || c == Capability.NEWS -> Rule.DENY
        // nothing leaves the phone
        onPhone && (c == Capability.TEXTS || c == Capability.CHATS || c == Capability.PHONE) -> Rule.ALLOW
        else -> Rule.ASK
    }

    /** Only the contacts the user names, one by one. */
    override fun people(c: Capability) = if (c == Capability.NEWS) People.NOBODY else People.EVERYONE

    companion object {
        const val PREFIX = "agent:"
    }
}

/** A read-only tool of one of the user's MCP servers, as it was when the user ticked it: the server's id and address, and the tool's name there. */
data class Tick(val server: String, val address: String, val tool: String)

/**
 * What a model may use when a message arrives ([Capability.NEWS]), each only once the user switched it on for that:
 * [lookUp] on Wikipedia, the [calendar], some [tools]. All of it only reads. [alone]: the contacts, each named by the
 * user, whom it may answer by itself.
 */
data class Aids(val lookUp: Boolean = false, val calendar: Boolean = false, val tools: Set<Tick> = emptySet(), val alone: List<Chosen> = emptyList()) {
    fun toJson(): JSONObject = JSONObject().put("look_up", lookUp).put("calendar", calendar)
        .put("tools", JSONArray(tools.map { JSONObject().put("server", it.server).put("address", it.address).put("tool", it.tool) }))
        .put("alone", People(People.Kind.CHOSEN, alone).toJson())

    companion object {
        val NONE = Aids()
        fun fromJson(o: JSONObject): Aids = o.getJSONArray("tools").let { a ->
            Aids(o.getBoolean("look_up"), o.getBoolean("calendar"),
                (0 until a.length()).map { i -> a.getJSONObject(i).let { Tick(it.getString("server"), it.getString("address"), it.getString("tool")) } }.toSet(),
                People.fromJson(o.getJSONObject("alone")).chosen)
        }
    }
}

/** What is kept about one subject: its [stamp] when the rules were given, how to show it, and the rules,
 * [people] whose messages, [task] what a model does with new ones, in the
 * user's words, or the component of an app that is told of them, [aids] what it may use for them.
 * [foreign]: another developer's app. [beside]: the conversations with people the user let the agent read, one by one
 * ([com.bompotis.etesian.messaging.ai.Talk.key]), and whether that was said for an encrypted one. */
data class Entry(val stamp: String, val pkg: String = "", val name: String = "", val rules: Map<Capability, Rule> = emptyMap(),
                 val foreign: Boolean = false, val people: Map<Capability, People> = emptyMap(), val task: String = "",
                 val aids: Aids = Aids.NONE, val beside: Map<String, Boolean> = emptyMap())

/** Every decision of the user's, as kept on disk. [others]: other developers' apps may ask for access. */
data class Rules(val who: Map<String, Entry> = emptyMap(), val others: Boolean = false) {
    fun toJson(): String = JSONObject().put("version", VERSION).put("others", others).put("who", JSONObject().apply {
        who.forEach { (k, e) ->
            put(k, JSONObject().put("stamp", e.stamp).put("package", e.pkg).put("name", e.name).put("foreign", e.foreign).put("rules", JSONObject().apply {
                e.rules.forEach { (c, r) -> put(c.id, r.id) }
            }).put("people", JSONObject().apply { e.people.forEach { (c, p) -> put(c.id, p.toJson()) } })
                .apply { if (e.task.isNotEmpty()) put("task", e.task); if (e.aids != Aids.NONE) put("aids", e.aids.toJson()); if (e.beside.isNotEmpty()) put("beside", JSONObject(e.beside)) })
        }
    }).toString()

    companion object {
        const val VERSION = 1

        /** Throws when [s] is not what [toJson] writes: half a file must not read as fewer rules. */
        fun parse(s: String): Rules {
            val o = JSONObject(s)
            require(o.getInt("version") == VERSION) { "rules of another version" }
            val who = o.getJSONObject("who")
            return Rules(who.keys().asSequence().associateWith { k ->
                val e = who.getJSONObject(k)
                val r = e.getJSONObject("rules")
                Entry(e.getString("stamp"), e.optString("package"), e.optString("name"),
                    r.keys().asSequence().mapNotNull { id -> Capability.of(id)?.let { it to Rule.of(r.getString(id)) } }.toMap(), e.getBoolean("foreign"),
                    e.getJSONObject("people").let { p -> p.keys().asSequence().mapNotNull { id -> Capability.of(id)?.let { it to People.fromJson(p.getJSONObject(id)) } }.toMap() }, e.optString("task"),
                    e.optJSONObject("aids")?.let { Aids.fromJson(it) } ?: Aids.NONE,
                    e.optJSONObject("beside")?.let { b -> b.keys().asSequence().associateWith { b.getBoolean(it) } }.orEmpty())
            }, o.getBoolean("others"))
        }
    }
}

/** One use of an access, or one that was refused: who, what kind and when. Never what was searched or found. */
data class Use(val who: String, val name: String, val what: Set<Capability>, val at: Long, val allowed: Boolean) {
    fun toJson(): JSONObject = JSONObject().put("who", who).put("name", name).put("what", JSONArray(what.map { it.id })).put("at", at).put("allowed", allowed)

    companion object {
        fun fromJson(o: JSONObject): Use {
            val a = o.getJSONArray("what")
            return Use(o.getString("who"), o.optString("name"), (0 until a.length()).mapNotNull { Capability.of(a.getString(it)) }.toSet(),
                o.getLong("at"), o.optBoolean("allowed"))
        }
    }
}
