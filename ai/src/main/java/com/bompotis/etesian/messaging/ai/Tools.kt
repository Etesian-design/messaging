package com.bompotis.etesian.messaging.ai

import com.bompotis.etesian.messaging.access.AgentSubject
import com.bompotis.etesian.messaging.access.Capability
import com.bompotis.etesian.messaging.access.Scope
import com.bompotis.etesian.messaging.access.ToolGuard
import com.bompotis.etesian.messaging.access.Whom
import org.json.JSONArray
import org.json.JSONObject

/**
 * A tool the model may call: its [name] as the model sees it, what it does, and its arguments as a JSON Schema.
 * [capability]: what the model must be allowed for it; a tool that names none and is not [free] is never offered nor run.
 * [confirm]: an MCP tool that may change something: asked for also before any message was read.
 */
data class ToolSpec(val name: String, val description: String, val schema: JSONObject, val capability: Capability? = null,
                    val confirm: Boolean = false, val free: Boolean = false) {
    companion object {
        /** A schema of plain properties: name to (type, description); [required] by name. */
        fun schema(props: Map<String, Pair<String, String>>, required: List<String> = emptyList()): JSONObject =
            JSONObject().put("type", "object").put("properties", JSONObject().apply {
                props.forEach { (k, v) -> put(k, JSONObject().put("type", v.first).put("description", v.second)) }
            }).put("required", JSONArray(required))
    }
}

/** A call the model asked for: [arguments] as the JSON text it sent ("{}" when it sent none). */
data class ToolCall(val id: String, val name: String, val arguments: String) {
    fun args(): JSONObject = runCatching { JSONObject(arguments.ifBlank { "{}" }) }.getOrDefault(JSONObject())
}

/**
 * What a call gave back, as text for the model; [isError] when it failed or was not allowed. [reads]: what it was read
 * from, when that is the user's messages or phone; [from]: the conversations of each kind of message in it, null when
 * that is not known. [own]: Messaging's own fixed words, or the model's back to it. All else was written by somebody
 * else, and a message a model sends after it is shown to the user first: so a tool that says nothing here counts as that.
 */
data class ToolResult(val content: String, val isError: Boolean = false, val reads: Set<Capability> = emptySet(),
                      val from: Map<Capability, Set<String>>? = null, val own: Boolean = false,
                      /** It came from one of the user's MCP servers. */
                      val mcp: Boolean = false,
                      /** What the user gave ([Thing]) that it was read from: ids and names. */
                      val used: Map<String, String> = emptyMap())

/** The tools offered in one chat: their specs, and running a call (off the main thread). */
interface Toolbox {
    fun specs(): List<ToolSpec>
    /** [scope]: what the call may read, as it was allowed; nothing beyond it is looked at. */
    fun run(call: ToolCall, scope: Scope = Scope.NONE): ToolResult
    /** Who else gets what the call is given (an MCP server, by name); null when nobody does. */
    fun recipient(call: ToolCall): String? = null
    /** Whom a call that sends a message writes to; null when it sends none. */
    fun person(call: ToolCall): Whom? = null
    /** A short line for the chat: "Searched the phone for “x”". */
    fun describe(call: ToolCall): String = call.name
    /** Ends what the toolbox opened for the chat (MCP sessions). */
    fun close() {}

    companion object {
        val NONE = object : Toolbox {
            override fun specs() = emptyList<ToolSpec>()
            override fun run(call: ToolCall, scope: Scope) = ToolResult("No such tool: ${call.name}", true)
        }
    }
}

/** Several toolboxes as one: the first that offers a name runs it. */
class Toolboxes(private val all: List<Toolbox>) : Toolbox {
    private fun owner(name: String) = all.firstOrNull { b -> b.specs().any { it.name == name } }
    override fun specs() = all.flatMap { it.specs() }.distinctBy { it.name }
    override fun run(call: ToolCall, scope: Scope) = owner(call.name)?.run(call, scope) ?: ToolResult("No such tool: ${call.name}", true)
    override fun recipient(call: ToolCall) = owner(call.name)?.recipient(call)
    override fun person(call: ToolCall) = owner(call.name)?.person(call)
    override fun describe(call: ToolCall) = owner(call.name)?.describe(call) ?: call.name
    override fun close() = all.forEach { runCatching { it.close() } }
}

/**
 * How tool calls and results live in a [Message]'s extra JSON, so a resumed chat replays them to the API:
 * - an assistant message that called tools: `{"tool_calls": [{"id", "name", "arguments"}]}`;
 * - a tool message (role "tool"): `{"tool_call_id", "name", "arguments", "is_error", "line", "reads", "from", "own"}`, its
 *   content the result; "reads" is what it was read from ([Capability] ids), "from" the conversations by kind, when known,
 *   "own" is there when it is [ToolResult.own].
 * - the summary of older messages ([Memory]): `{"summary": true, "held", "reads", "from", "outside"}`: "reads" is what the
 *   one who wrote it was given, "held" all that there was in those messages.
 * - in a group, an agent's own words: `{"given": {"reads", "from", "outside"}, "unfinished"}`: what all that it was given
 *   for them had been read from, itself or by another agent, with [Capability.MCP] for the user's servers; and the same
 *   words as another agent gets them (role "user"): `{"agent", "reads", "from"}`.
 * - beside a conversation with people: its last messages as they are quoted for an agent (never kept): `{"talk": true, "reads",
 *   "from"}`; what the user wrote to one of the agents there: `{"to", "reads", "from"}`, with the agent's id; and with an
 *   agent's own words, `{"hint", "arrival"}`: what it offers beside them ([Hint]), and that a message which came began it.
 * - what the user wrote and gave things with: `{"things", "for"}`: each [Thing], and which agents, where, they were given to; and with
 *   whatever was made from things (a result, a summary, an agent's words), `"used"`: their ids and names.
 * All also hold "by", the agent that wrote it or was given it ([AgentSubject.destination]).
 */
object ToolJson {
    fun calls(calls: List<ToolCall>): String = if (calls.isEmpty()) "" else JSONObject().put("tool_calls", JSONArray().apply {
        calls.forEach { put(JSONObject().put("id", it.id).put("name", it.name).put("arguments", it.arguments)) }
    }).toString()

    fun calls(m: Message): List<ToolCall> {
        if (m.extra.isBlank()) return emptyList()
        val a = runCatching { JSONObject(m.extra).optJSONArray("tool_calls") }.getOrNull() ?: return emptyList()
        return (0 until a.length()).mapNotNull { i ->
            a.optJSONObject(i)?.let { ToolCall(it.optString("id"), it.optString("name"), it.optString("arguments", "{}")) }
        }
    }

    /** [line]: what the chat shows for it ("Searched the phone for …"), kept so a resumed chat shows it too. */
    fun result(call: ToolCall, r: ToolResult, line: String = "", by: String = ""): Message = Message(Message.TOOL, r.content,
        JSONObject().put("tool_call_id", call.id).put("name", call.name).put("arguments", call.arguments).put("is_error", r.isError)
            .put("line", line).put("reads", JSONArray(r.reads.map { it.id })).put("by", by)
            .apply { if (r.own) put("own", true); if (r.mcp) put("mcp", true); used(r.used) }
            .apply { r.from?.let { f -> put("from", JSONObject().apply { f.forEach { (c, ids) -> put(c.id, JSONArray(ids)) } }) } }.toString())

    /** [extra] with the model that wrote the message. */
    fun by(extra: String, by: String): String = (if (extra.isBlank()) JSONObject() else JSONObject(extra)).put("by", by).toString()
    /** The model that wrote the message or was given the result; empty for one from before this was kept. */
    fun by(m: Message): String = if (m.extra.isBlank()) "" else runCatching { JSONObject(m.extra).optString("by") }.getOrDefault("")

    // ---- what the user gave ----

    /** [extra] with the [things] the user gave with the message, to the agents [to] ([AgentSubject.destination]). */
    fun things(extra: String, things: List<Thing>, to: List<String>): String = if (things.isEmpty()) extra
        else JSONObject(extra.ifEmpty { "{}" }).put("things", JSONArray(things.map { it.toJson() })).put("for", JSONArray(to)).toString()
    fun things(m: Message): List<Thing> = if (m.role != Message.USER || !m.extra.contains("\"things\"")) emptyList() else runCatching { Thing.all(JSONObject(m.extra).optJSONArray("things")) }.getOrDefault(emptyList())
    /** The agents, and where, that the things of a message were given to. */
    fun holders(m: Message): Set<String> = runCatching { JSONObject(m.extra).getJSONArray("for").let { a -> (0 until a.length()).map { a.getString(it) }.toSet() } }.getOrDefault(emptySet())
    /** [extra] without them. */
    fun nothing(extra: String): String = runCatching { JSONObject(extra).apply { remove("things"); remove("for") }.toString() }.getOrDefault("")

    private fun JSONObject.used(what: Map<String, String>) = apply { if (what.isNotEmpty()) put("used", JSONObject(what)) }
    /** The things a message brings, or was made from: ids and names. */
    fun used(m: Message): Map<String, String> = if (m.extra.isEmpty() || !m.extra.contains("\"used\"") && !m.extra.contains("\"things\"")) emptyMap() else things(m).associate { it.id to it.name } + runCatching {
        val o = JSONObject(m.extra)
        (if (m.role == Message.ASSISTANT) o.optJSONObject("given") else o)?.optJSONObject("used")?.let { u -> u.keys().asSequence().associateWith { u.optString(it) } }
    }.getOrNull().orEmpty()

    /** Of a message as it is sent: what was taken out of it is not among its parts. */
    private fun got(m: Message) = if (things(m).isEmpty()) used(m) else used(m).filterKeys { id -> m.parts.any { it.id == id } }

    private fun caps(o: JSONObject, name: String): Set<Capability>? = o.optJSONArray(name)?.let { a -> (0 until a.length()).mapNotNull { Capability.of(a.optString(it)) }.toSet() }

    /**
     * The marks of a summary written by [by] from [given], which is what the rules let it have of [all]. What each kind
     * was read from is known only when it is for every message of it. [group]: MCP servers count as well; [beside]: a
     * conversation with people, whose messages are not among [all].
     */
    fun summary(all: List<Message>, given: List<Message>, by: String, group: Boolean = false, beside: Boolean = false): String {
        // beside a conversation with people its messages are not among [all]: the words made from them say so
        fun reads(m: Message) = this.reads(m) + (if (group && mcp(m)) setOf(Capability.MCP) else emptySet()) + if (beside && marked(m)) marks(m).keys else emptySet()
        fun from(m: Message, c: Capability) = if (beside && marked(m)) marks(m)[c] else this.from(m, c)
        val reads = given.flatMap { m -> if (isSummary(m)) inside(m) else if (m.content == ToolGuard.LEFT_OUT) emptySet() else reads(m) }.toSet()
        val held = all.flatMap { reads(it) }.toSet()
        val from = JSONObject()
        for (c in held) {
            val l = all.filter { c in reads(it) }.map { from(it, c) }
            if (l.none { it == null }) from.put(c.id, JSONArray(l.flatMap { it!! }.distinct()))
        }
        val agents = all.flatMap { m -> listOfNotNull(agent(m)) + if (isSummary(m)) agents(m) else emptySet() }.distinct()
        return JSONObject().put("summary", true).apply { if (agents.isNotEmpty()) put("agents", JSONArray(agents)) }.put("reads", JSONArray(reads.map { it.id })).put("held", JSONArray(held.map { it.id }))
            .put("from", from).put("outside", all.any { outside(it) }).put("by", by).used(given.filter { it.content != ToolGuard.LEFT_OUT }.flatMap { got(it).entries }.associate { it.key to it.value }).toString()
    }

    /** What an app asked: marked with the app's name, and with a short [title] for it, if it gave one. */
    fun asked(app: String, title: String): String = JSONObject().put("app", app).apply { if (title.isNotEmpty()) put("title", title) }.toString()
    /** The app that wrote the message, by name; null when it was none. */
    fun app(m: Message): String? = if (m.role != Message.USER || m.extra.isEmpty()) null else runCatching { JSONObject(m.extra).optString("app") }.getOrNull()?.ifEmpty { null }
    fun title(m: Message): String = runCatching { JSONObject(m.extra).optString("title") }.getOrDefault("")
    /** Why an app's request has no answer, or not all of it; null when it has. */
    fun failed(m: Message): String? = runCatching { JSONObject(m.extra).optString("failed") }.getOrNull()?.ifEmpty { null }
    fun failed(extra: String, why: String): String = JSONObject(extra).put("failed", why).toString()
    /** The extra of a note that says why an agent has no answer, or not all of one; [noAnswer] tells it from the other notes. */
    const val NO_ANSWER = "{\"no_answer\":true}"
    fun noAnswer(m: Message) = m.role == Message.NOTE && has(m, "no_answer")
    /** [extra] of an agent's words that the user stopped. */
    fun stopped(extra: String): String = JSONObject(extra.ifEmpty { "{}" }).put("stopped", true).toString()
    fun stopped(m: Message) = m.role == Message.ASSISTANT && has(m, "stopped")
    /** The app that gave an answer to be kept, which nobody saw the agent write; null when the agent wrote it here. */
    fun keptBy(m: Message): String? = if (m.role != Message.ASSISTANT || m.extra.isEmpty()) null else runCatching { JSONObject(m.extra).optString("kept_by") }.getOrNull()?.ifEmpty { null }
    fun keptBy(app: String): String = JSONObject().put("kept_by", app).toString()

    // ---- in a group ----

    private val ALL = Capability.MESSAGES + Capability.PHONE + Capability.MCP

    // ---- beside a conversation with people ----

    private fun has(m: Message, name: String) = m.extra.isNotEmpty() && runCatching { JSONObject(m.extra).has(name) }.getOrDefault(false)
    /** The marks of the conversation [key]'s own messages, of [kind]. */
    fun talk(kind: Capability, key: String): String = JSONObject().put("talk", true).marks(mapOf(kind to setOf(key))).toString()
    fun isTalk(m: Message) = m.role == Message.USER && has(m, "talk")
    /** Those of what the user writes to the agent [to] there. */
    fun to(to: String, kind: Capability, key: String): String = JSONObject().put("to", to).marks(mapOf(kind to setOf(key))).toString()
    /** The agent the user wrote to; null where it is said by the conversation alone. */
    fun to(m: Message): String? = if (m.role != Message.USER || !has(m, "to")) null else JSONObject(m.extra).optString("to")
    /** Whether an agent's words have marks of their own ([marks] is everything when they have none). */
    fun marked(m: Message) = m.role == Message.ASSISTANT && has(m, "given")
    /** An agent's words about messages that arrived: made from these kinds; [outside]: and from what was looked up. */
    fun arrived(what: Map<Capability, Set<String>?>, outside: Boolean, by: String, h: Hint): String =
        JSONObject().put("given", JSONObject().marks(what).put("outside", outside)).put("by", by).put("arrival", true).put("hint", JSONObject(h.copy(text = "").toJson())).toString()
    fun isArrival(m: Message) = m.role == Message.ASSISTANT && has(m, "arrival")
    /** [extra] with what is offered beside the words. */
    fun hint(extra: String, h: Hint): String = JSONObject(extra.ifEmpty { "{}" }).put("hint", JSONObject(h.copy(text = "").toJson())).toString()
    /** What an agent offers beside its words; null when nothing. */
    fun hint(m: Message): Hint? = if (m.role != Message.ASSISTANT || !has(m, "hint")) null else runCatching { Hint.fromJson(JSONObject(m.extra).getJSONObject("hint").toString()) }.getOrNull()

    private fun mcp(m: Message) = m.role == Message.TOOL && runCatching { JSONObject(m.extra).optBoolean("mcp") }.getOrDefault(false)

    /** Marks as they are kept: the kinds, and the conversations of each where they are known. */
    private fun JSONObject.marks(what: Map<Capability, Set<String>?>) = put("reads", JSONArray(what.keys.map { it.id }))
        .put("from", JSONObject().apply { what.forEach { (c, l) -> if (l != null) put(c.id, JSONArray(l)) } })

    /**
     * What an agent's words in a group are marked with that it writes at [by], given [messages] (as they are sent, so without
     * what was left out): all that any of them was read from. [unfinished]: until the last word is written.
     */
    fun given(messages: List<Message>, by: String, unfinished: Boolean = false): String {
        val what = HashMap<Capability, Set<String>?>()
        var outside = false
        val used = LinkedHashMap<String, String>()
        for (m in messages) {
            if (m.content == ToolGuard.LEFT_OUT) continue
            used += got(m)
            val kinds = when {
                m.role == Message.TOOL -> reads(m) + if (mcp(m)) setOf(Capability.MCP) else emptySet()
                isSummary(m) -> inside(m)
                agent(m) != null || isTalk(m) -> reads(m)
                m.role == Message.ASSISTANT && m.content.isNotEmpty() -> marks(m).keys
                else -> continue
            }
            outside = outside || outside(m) || m.role == Message.ASSISTANT && m.extra.isNotEmpty() && runCatching { JSONObject(m.extra).getJSONObject("given").getBoolean("outside") }.getOrDefault(true)
            val from = if (m.role == Message.ASSISTANT) marks(m) else kinds.associateWith { from(m, it) }
            for (c in kinds) what[c] = if (c in what && what[c] == null) null else from[c]?.let { what[c].orEmpty() + it }
        }
        return JSONObject().put("given", JSONObject().marks(what).put("outside", outside || used.isNotEmpty()).used(used)).put("by", by).apply { if (unfinished) put("unfinished", true) }.toString()
    }

    /** What an agent had been given for its words [m]; all there is when that was not kept. */
    fun marks(m: Message): Map<Capability, Set<String>?> = runCatching {
        val o = JSONObject(m.extra).getJSONObject("given"); val from = o.getJSONObject("from")
        caps(o, "reads")!!.associateWith { c -> from.optJSONArray(c.id)?.let { a -> (0 until a.length()).map { a.getString(it) }.toSet() } }
    }.getOrDefault(ALL.associateWith { null })
    fun unfinished(m: Message) = m.extra.isNotEmpty() && runCatching { JSONObject(m.extra).optBoolean("unfinished") }.getOrDefault(false)
    /** [extra] with the marks of [marks], another extra. */
    fun marked(extra: String, marks: String): String = JSONObject(marks).let { o -> if (extra.isNotEmpty()) JSONObject(extra).optJSONArray("tool_calls")?.let { o.put("tool_calls", it) }; o.toString() }

    /** The words [m] of the agent called [name] as another agent is given them. */
    fun quoted(name: String, m: Message, content: String) = Message(Message.USER, content, JSONObject().put("agent", name).marks(marks(m)).put("by", by(m)).used(used(m)).toString())
    /** The other agents whose words went into a summary. */
    fun agents(m: Message): Set<String> = runCatching { JSONObject(m.extra).optJSONArray("agents")?.let { a -> (0 until a.length()).map { a.getString(it) }.toSet() } }.getOrNull().orEmpty()
    /** The same without what it said. */
    fun quotedNothing(m: Message, content: String) = Message(Message.USER, content, JSONObject().put("agent", agent(m)).marks(emptyMap()).toString())
    /** The agent another agent's words are of, as it is given them; null for all else. */
    fun agent(m: Message): String? = if (m.role != Message.USER || m.extra.isEmpty()) null else runCatching { JSONObject(m.extra).optString("agent") }.getOrNull()?.ifEmpty { null }

    fun isSummary(m: Message): Boolean = m.role == Message.USER && m.extra.isNotEmpty() &&
        runCatching { JSONObject(m.extra).optBoolean("summary") }.getOrDefault(false)
    /** What the one who wrote a summary had been given, itself: less than what there was in the messages ([reads]). */
    fun inside(m: Message): Set<Capability> = runCatching { caps(JSONObject(m.extra), "reads") }.getOrNull() ?: Capability.MESSAGES

    /** What a tool message's result, or the messages of a summary, were read from. One from before this was kept is told by its tool's name. */
    fun reads(m: Message): Set<Capability> {
        if (isSummary(m)) return runCatching { caps(JSONObject(m.extra), "held") }.getOrNull() ?: Capability.MESSAGES
        if (agent(m) != null) return runCatching { caps(JSONObject(m.extra), "reads") }.getOrNull() ?: ALL
        if (isTalk(m) || to(m) != null) return runCatching { caps(JSONObject(m.extra), "reads") }.getOrNull() ?: Capability.MESSAGES
        if (m.role != Message.TOOL) return emptySet()
        val o = runCatching { JSONObject(m.extra) }.getOrNull() ?: return Capability.MESSAGES
        o.optJSONArray("reads")?.let { a -> return (0 until a.length()).mapNotNull { Capability.of(a.optString(it)) }.toSet() }
        return when {
            o.optBoolean("is_error") -> emptySet()
            o.optString("name") == PhoneTools.SEARCH_MESSAGES -> setOf(Capability.TEXTS, Capability.CHATS)
            o.optString("name") == PhoneTools.SEARCH -> setOf(Capability.PHONE, Capability.TEXTS, Capability.CHATS)
            else -> emptySet()
        }
    }

    /** Whether a tool message, what an app asked or what another agent wrote, holds what somebody else wrote, other than the user's messages ([reads]); in doubt it does. */
    fun outside(m: Message): Boolean = app(m) != null || agent(m) != null || m.role != Message.ASSISTANT && used(m).isNotEmpty() || if (isSummary(m)) runCatching { JSONObject(m.extra).getBoolean("outside") }.getOrDefault(true) else m.role == Message.TOOL &&
        !runCatching { JSONObject(m.extra).optBoolean("own") }.getOrDefault(false) && reads(m).let { r -> r.isEmpty() || r.any { it !in Capability.MESSAGES } }

    /** The conversations of the kind [c] a tool message's result was read from; null when that is not known. */
    fun from(m: Message, c: Capability): Set<String>? {
        val a = runCatching { JSONObject(m.extra).optJSONObject("from")?.optJSONArray(c.id) }.getOrNull() ?: return null
        return (0 until a.length()).map { a.optString(it) }.toSet()
    }

    fun line(m: Message): String = runCatching { JSONObject(m.extra).optString("line") }.getOrNull().orEmpty()

    /** A tool message's call (id, name, arguments) and whether it failed. */
    fun of(m: Message): Pair<ToolCall, Boolean>? {
        if (m.role != Message.TOOL) return null
        val o = runCatching { JSONObject(m.extra) }.getOrNull() ?: return null
        return ToolCall(o.optString("tool_call_id"), o.optString("name"), o.optString("arguments", "{}")) to o.optBoolean("is_error")
    }
}
