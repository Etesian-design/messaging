package com.bompotis.etesian.messaging.ai

import org.json.JSONArray
import org.json.JSONObject

/** An HTTP request, before it is sent: kept plain so tests can look at every part. */
data class Request(val method: String, val url: String, val headers: Map<String, String>, val body: String? = null)

/** What each preset's API wants: the URLs, the headers and the body, and what its answers look like. */
object Requests {
    /** Anthropic needs it; enough for a long answer on a phone. */
    const val MAX_TOKENS = 4096

    /** The base without a trailing slash; a bare host gets http:// (servers at home rarely have certificates). */
    fun base(b: Backend): String {
        val u = b.baseUrl.trim().ifEmpty { b.preset.defaultUrl }.trimEnd('/')
        if (u.startsWith(CloudCompanion.SCHEME)) return u
        return if (u.startsWith("http://") || u.startsWith("https://")) u else "http://$u"
    }

    fun headers(b: Backend): Map<String, String> = buildMap {
        put("Content-Type", "application/json")
        put("User-Agent", "EtesianMessaging")
        val key = b.key.trim()
        // through the Companion app the phone's signature is the sign-in: no key
        if (!b.baseUrl.trim().startsWith(CloudCompanion.SCHEME)) when (b.preset.auth) {
            // a sign-in that no token was taken from yet ([ChatGpt.ready]) is never sent
            Auth.BEARER -> if (key.isNotEmpty() && !(b.provider == Providers.CHATGPT && key.startsWith("{"))) put("Authorization", "Bearer $key")
            Auth.X_API_KEY -> if (key.isNotEmpty()) put("x-api-key", key)
            Auth.NONE -> {}
        }
        putAll(b.preset.headers)
    }

    /**
     * A streamed chat: [messages] as they are; the backend's system prompt first (Anthropic: its own field). [tools]
     * are offered when there are any; earlier tool calls and results ([ToolJson]) go back in each API's own shape.
     */
    fun chat(b: Backend, messages: List<Message>, model: String = b.model, tools: List<ToolSpec> = emptyList()): Request {
        val system = (listOf(b.systemPrompt) + messages.filter { it.role == Message.SYSTEM }.map { it.content })
            .map { it.trim() }.filter { it.isNotEmpty() }.joinToString("\n\n")
        val turns = messages.filter { it.role != Message.SYSTEM }
        var body = JSONObject().put("model", model).put("stream", true)
        when (b.preset.style) {
            ApiStyle.OPENAI_CHAT -> {
                body.put("messages", JSONArray().apply {
                    if (system.isNotEmpty()) put(JSONObject().put("role", "system").put("content", system))
                    // a tool gives only text here: its pictures follow all the results, on the user's side
                    var seen = emptyList<Part>()
                    fun flush() { if (seen.isNotEmpty()) put(JSONObject().put("role", Message.USER).put("content", pictures(seen))); seen = emptyList() }
                    turns.forEach { if (it.role != Message.TOOL) flush(); put(openAiMessage(it)); if (it.role == Message.TOOL) seen = seen + it.parts }
                    flush()
                })
                if (tools.isNotEmpty()) body.put("tools", JSONArray().apply {
                    tools.forEach { t ->
                        put(JSONObject().put("type", "function").put("function",
                            JSONObject().put("name", t.name).put("description", t.description).put("parameters", t.schema)))
                    }
                })
            }
            ApiStyle.ANTHROPIC_MESSAGES -> {
                body.put("max_tokens", MAX_TOKENS)
                if (system.isNotEmpty()) body.put("system", system)
                body.put("messages", anthropicMessages(turns))
                if (tools.isNotEmpty()) body.put("tools", JSONArray().apply {
                    tools.forEach { t -> put(JSONObject().put("name", t.name).put("description", t.description).put("input_schema", t.schema)) }
                })
            }
            ApiStyle.OPENAI_RESPONSES -> body = ChatGpt.body(system, turns, model, tools)
            ApiStyle.ON_DEVICE -> throw AiException("A model on the phone takes no HTTP request")
        }
        return Request("POST", base(b) + b.preset.chatPath, headers(b) + ("Accept" to "text/event-stream"), body.toString())
    }

    private fun openAiMessage(m: Message): JSONObject {
        ToolJson.of(m)?.let { (call, _) -> return JSONObject().put("role", "tool").put("tool_call_id", call.id).put("content", m.content) }
        val calls = if (m.role == Message.ASSISTANT) ToolJson.calls(m) else emptyList()
        val o = JSONObject().put("role", m.role)
        if (calls.isEmpty()) return o.put("content", pictures(m.parts).takeIf { it.length() > 0 }?.let { p -> if (m.content.isEmpty()) p else JSONArray().put(text(m.content)).apply { for (i in 0 until p.length()) put(p.get(i)) } } ?: m.content)
        o.put("content", if (m.content.isEmpty()) JSONObject.NULL else m.content)
        return o.put("tool_calls", JSONArray().apply {
            calls.forEach { put(JSONObject().put("id", it.id).put("type", "function")
                .put("function", JSONObject().put("name", it.name).put("arguments", it.arguments.ifBlank { "{}" }))) }
        })
    }

    private fun text(s: String) = JSONObject().put("type", "text").put("text", s)
    /** Each picture as a data address, after the item it is; one that is not there any more is left out. */
    private fun pictures(parts: List<Part>) = JSONArray().apply { for (p in parts) base64(p)?.let { (mime, data) ->
        put(text("Picture of item ${p.id}:")); put(JSONObject().put("type", "image_url").put("image_url", JSONObject().put("url", "data:$mime;base64,$data"))) } }
    private fun blocks(parts: List<Part>) = JSONArray().apply { for (p in parts) base64(p)?.let { (mime, data) ->
        put(text("Picture of item ${p.id}:")); put(JSONObject().put("type", "image").put("source", JSONObject().put("type", "base64").put("media_type", mime).put("data", data))) } }
    internal fun base64(p: Part): Pair<String, String>? = p.picture?.let { x -> x.load()?.let { x.mime to java.util.Base64.getEncoder().encodeToString(it) } }

    /** Anthropic: tool calls are tool_use blocks of the answer; results are tool_result blocks of one user turn. */
    private fun anthropicMessages(turns: List<Message>): JSONArray {
        val out = JSONArray()
        var results: JSONArray? = null
        fun flush() { results?.let { out.put(JSONObject().put("role", "user").put("content", it)) }; results = null }
        for (m in turns) {
            val tool = ToolJson.of(m)
            if (tool != null) {
                val (call, error) = tool
                (results ?: JSONArray().also { results = it }).put(JSONObject().put("type", "tool_result")
                    .put("tool_use_id", call.id).put("content", blocks(m.parts).let { if (it.length() > 0) it.put(text(m.content)) else m.content }).apply { if (error) put("is_error", true) })
                continue
            }
            flush()
            val calls = if (m.role == Message.ASSISTANT) ToolJson.calls(m) else emptyList()
            if (calls.isEmpty()) { out.put(JSONObject().put("role", m.role).put("content", blocks(m.parts).let { if (it.length() > 0) it.apply { if (m.content.isNotEmpty()) put(text(m.content)) } else m.content })); continue }
            out.put(JSONObject().put("role", "assistant").put("content", JSONArray().apply {
                if (m.content.isNotEmpty()) put(JSONObject().put("type", "text").put("text", m.content))
                calls.forEach { put(JSONObject().put("type", "tool_use").put("id", it.id).put("name", it.name).put("input", it.args())) }
            }))
        }
        flush()
        return out
    }

    /** Where the models are listed; Ollama's second choice is its OpenAI-compatible list. */
    fun models(b: Backend): List<Request> {
        val h = headers(b) - "Content-Type"
        val base = base(b)
        return when (b.preset.models) {
            ModelListing.OPENAI_MODELS, ModelListing.ANTHROPIC_MODELS, ModelListing.CHATGPT_MODELS -> listOf(Request("GET", "$base/models", h))
            ModelListing.OLLAMA_TAGS -> listOf(Request("GET", "$base/api/tags", h), Request("GET", "$base/v1/models", h))
            ModelListing.OPEN_WEBUI_MODELS -> listOf(Request("GET", "$base/api/models", h))
            ModelListing.ON_DEVICE_FILES -> emptyList()
        }
    }

    /** A model: its id for requests, a name to show. */
    data class Model(val id: String, val name: String = id)

    /** The models in a list answer, in any of the shapes the presets give, sorted by name. */
    fun parseModels(body: String): List<Model> {
        val o = JSONObject(body)
        val out = ArrayList<Model>()
        o.optJSONArray("data")?.let { a ->
            for (i in 0 until a.length()) {
                val m = a.optJSONObject(i) ?: continue
                val id = m.optString("id")
                if (id.isEmpty()) continue
                out += Model(id, m.optString("display_name").ifEmpty { m.optString("name") }.ifEmpty { id })
            }
        }
        // Ollama's tags.
        o.optJSONArray("models")?.let { a ->
            for (i in 0 until a.length()) {
                val m = a.optJSONObject(i) ?: continue
                val id = m.optString("model").ifEmpty { m.optString("name") }
                if (id.isEmpty()) continue
                out += Model(id, m.optString("name").ifEmpty { id })
            }
        }
        return out.distinctBy { it.id }.sortedBy { it.name.lowercase() }
    }

    /**
     * Where a server may say how much a model holds: in its model list, for one model where that can be asked, and Ollama
     * for the models it has loaded (with as much room as it gave them, not as much as they could have).
     */
    fun room(b: Backend): Request? = when (b.preset.models) {
        // a plan's list does not say it
        ModelListing.ON_DEVICE_FILES, ModelListing.CHATGPT_MODELS -> null
        ModelListing.OLLAMA_TAGS -> Request("GET", base(b) + "/api/ps", headers(b) - "Content-Type")
        ModelListing.ANTHROPIC_MODELS -> Request("GET", base(b) + "/models/" + java.net.URLEncoder.encode(b.model, "UTF-8"), headers(b) - "Content-Type")
        else -> models(b).first()
    }

    /** Where a service may say whether [Backend.model] sees pictures. */
    fun sight(b: Backend): Request? = when (b.preset.models) {
        ModelListing.ON_DEVICE_FILES, ModelListing.CHATGPT_MODELS -> null
        ModelListing.OLLAMA_TAGS -> Request("POST", base(b) + "/api/show", headers(b), JSONObject().put("model", b.model).toString())
        else -> room(b)
    }

    /** Whether [model] sees pictures, as [body] says; null when it does not say. */
    fun parseSight(body: String, model: String): Boolean? = runCatching {
        val o = JSONObject(body)
        fun has(a: JSONArray?, vararg what: String) = a?.let { (0 until it.length()).any { i -> it.optString(i).lowercase() in what } }
        val all = listOf("data", "models").mapNotNull { o.optJSONArray(it) }.flatMap { a -> (0 until a.length()).mapNotNull { a.optJSONObject(it) } }
        val m = if (all.isEmpty()) o else all.firstOrNull { x -> listOf("id", "model", "name").any { x.optString(it) == model } } ?: return null
        // OpenRouter and llama.cpp; Anthropic; Open WebUI, as its owner set it; Ollama
        has(m.optJSONObject("architecture")?.optJSONArray("input_modalities"), "image")
            ?: m.optJSONObject("capabilities")?.optJSONObject("image_input")?.let { if (it.has("supported")) it.getBoolean("supported") else null }
            ?: m.optJSONObject("info")?.optJSONObject("meta")?.optJSONObject("capabilities")?.let { if (it.has("vision")) it.getBoolean("vision") else null }
            ?: m.optJSONArray("capabilities")?.let { a -> has(a, "vision", "multimodal")!!.let { yes -> if (yes || has(a, "completion", "chat")!!) yes else null } }
    }.getOrNull()

    private val ROOM = listOf("loaded_context_length", "context_length", "max_model_len", "max_input_tokens", "context_window", "max_context_length", "n_ctx")

    /** How many tokens [model] holds, as [body] says; null when it does not. */
    fun parseRoom(body: String, model: String): Int? = runCatching {
        val o = JSONObject(body)
        val all = listOf("data", "models").mapNotNull { o.optJSONArray(it) }.flatMap { a -> (0 until a.length()).mapNotNull { a.optJSONObject(it) } } + o
        val m = all.firstOrNull { x -> listOf("id", "model", "name").any { x.optString(it) == model } }
        // OpenRouter's own provider may hold less than the model could; llama.cpp says it in "meta"
        listOfNotNull(m?.optJSONObject("top_provider"), m, m?.optJSONObject("meta"))
            .firstNotNullOfOrNull { x -> ROOM.firstNotNullOfOrNull { k -> x.optInt(k).takeIf { it > 0 } } }
    }.getOrNull()

    /** The message in an error answer: {"error": {"message"}} (OpenAI, Anthropic), {"error": "..."}, {"detail": "..."}. */
    fun errorMessage(body: String): String? = runCatching {
        val o = JSONObject(body)
        o.optJSONObject("error")?.optString("message")?.takeIf { it.isNotEmpty() }
            ?: o.optString("error").takeIf { it.isNotEmpty() && !it.startsWith("{") }
            ?: o.optString("detail").takeIf { it.isNotEmpty() }
            ?: o.optString("message").takeIf { it.isNotEmpty() }
    }.getOrNull()
}
