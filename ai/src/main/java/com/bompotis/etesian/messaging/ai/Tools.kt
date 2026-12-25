package com.bompotis.etesian.messaging.ai

import com.bompotis.etesian.messaging.access.Capability
import com.bompotis.etesian.messaging.access.Scope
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
                      val from: Map<Capability, Set<String>>? = null, val own: Boolean = false)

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
 * Both also hold "by", the model that wrote it or was given it ([ModelSubject.destination]).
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
            .apply { if (r.own) put("own", true) }
            .apply { r.from?.let { f -> put("from", JSONObject().apply { f.forEach { (c, ids) -> put(c.id, JSONArray(ids)) } }) } }.toString())

    /** [extra] with the model that wrote the message. */
    fun by(extra: String, by: String): String = (if (extra.isBlank()) JSONObject() else JSONObject(extra)).put("by", by).toString()
    /** The model that wrote the message or was given the result; empty for one from before this was kept. */
    fun by(m: Message): String = if (m.extra.isBlank()) "" else runCatching { JSONObject(m.extra).optString("by") }.getOrDefault("")

    /** What a tool message's result was read from. One from before this was kept is told by its tool's name. */
    fun reads(m: Message): Set<Capability> {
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

    /** Whether a tool message holds what somebody else wrote, other than the user's messages ([reads]); in doubt it does. */
    fun outside(m: Message): Boolean = m.role == Message.TOOL &&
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
