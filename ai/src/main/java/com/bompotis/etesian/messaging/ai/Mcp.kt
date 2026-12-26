package com.bompotis.etesian.messaging.ai

import com.bompotis.etesian.messaging.access.Capability
import com.bompotis.etesian.messaging.access.Scope
import com.bompotis.etesian.messaging.access.Place
import com.bompotis.etesian.messaging.access.Tick
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL

/** A remote MCP server the user added: its tools are offered to the models. [token] is the secret ([Secrets]). */
data class McpServer(val id: String, val label: String, val url: String, val enabled: Boolean = true, val token: String = "") {
    override fun toString() = "McpServer($id, $label, $url, $enabled)"

    /** The prefix its tools get: the label in letters, digits and _ (models allow only those in names). */
    val prefix: String get() = Mcp.slug(label).ifEmpty { "mcp_$id" }
}

/**
 * A tool as an MCP server, or an app ([FeatureBox]), listed it. [readOnly]: it is said to change nothing
 * (annotations.readOnlyHint): a server's may run unasked while no message was read. [meta]: its "_meta".
 */
data class McpTool(val name: String, val description: String, val schema: JSONObject, val readOnly: Boolean = false, val title: String = "", val meta: JSONObject? = null)

/**
 * A client for one MCP server over Streamable HTTP (spec 2025-06-18): JSON-RPC messages POSTed to its address; an
 * answer comes as JSON or as an event stream holding it. [initialize] first (the server may give a session id, sent
 * with every later message), then tools/list and tools/call. Never keeps the token anywhere but in memory.
 */
class Mcp(private val server: McpServer) {
    companion object {
        const val PROTOCOL = "2025-06-18"
        var connectTimeoutMs = 10_000
        var readTimeoutMs = 60_000

        fun slug(s: String) = s.lowercase().replace(Regex("[^a-z0-9]+"), "_").trim('_').take(24)

        /** A tool's text for the model: its text blocks joined; other blocks named. */
        fun text(result: JSONObject): String {
            val content = result.optJSONArray("content") ?: return result.optJSONObject("structuredContent")?.toString() ?: ""
            return (0 until content.length()).mapNotNull { i ->
                val b = content.optJSONObject(i) ?: return@mapNotNull null
                when (b.optString("type")) {
                    "text" -> b.optString("text")
                    "resource" -> b.optJSONObject("resource")?.let { r -> r.optString("text").ifEmpty { "[resource ${r.optString("uri")}]" } }
                    "resource_link" -> "[${b.optString("name").ifEmpty { "link" }}: ${b.optString("uri")}]"
                    else -> "[${b.optString("type")}]"
                }
            }.joinToString("\n").ifEmpty { result.optJSONObject("structuredContent")?.toString() ?: "" }
        }

        /** The tools a result of tools/list holds. */
        fun tools(result: JSONObject): List<McpTool> = (result.optJSONArray("tools") ?: JSONArray()).let { a ->
            (0 until a.length()).mapNotNull { i ->
                val t = a.optJSONObject(i) ?: return@mapNotNull null
                val name = t.optString("name").ifEmpty { return@mapNotNull null }
                val title = t.optString("title")
                McpTool(name, t.optString("description").ifEmpty { title }, t.optJSONObject("inputSchema") ?: JSONObject().put("type", "object"),
                    t.optJSONObject("annotations")?.optBoolean("readOnlyHint") == true, title, t.optJSONObject("_meta"))
            }
        }

        /** The page that follows a result of a list; null: that was all. */
        fun next(result: JSONObject): String? = result.optString("nextCursor").takeIf { it.isNotEmpty() && !result.isNull("nextCursor") }

        /** What a result of tools/call gives the model. */
        fun result(r: JSONObject) = ToolResult(text(r).ifEmpty { "(no output)" }, r.optBoolean("isError"))
    }

    private var session: String? = null
    private var nextId = 1
    @Volatile var connection: HttpURLConnection? = null

    fun initialize() {
        val r = request("initialize", JSONObject().put("protocolVersion", PROTOCOL).put("capabilities", JSONObject())
            .put("clientInfo", JSONObject().put("name", "Etesian Messaging").put("version", "1")))
        if (!r.has("protocolVersion")) throw AiException("${server.label} did not answer as an MCP server")
        notify("notifications/initialized")
    }

    fun tools(): List<McpTool> {
        val out = ArrayList<McpTool>()
        var cursor: String? = null
        do {
            val r = request("tools/list", JSONObject().apply { cursor?.let { put("cursor", it) } })
            out += tools(r)
            cursor = next(r)
        } while (cursor != null && out.size < 500)
        return out
    }

    fun call(name: String, args: JSONObject): ToolResult = result(request("tools/call", JSONObject().put("name", name).put("arguments", args)))

    /** Ends the session (a DELETE, as the spec asks); failures do not matter. */
    fun close() {
        val s = session ?: return
        runCatching {
            val c = URL(server.url).openConnection() as HttpURLConnection
            c.requestMethod = "DELETE"; c.connectTimeout = 3000; c.readTimeout = 3000
            headers().forEach { (k, v) -> c.setRequestProperty(k, v) }
            c.setRequestProperty("Mcp-Session-Id", s)
            c.responseCode; c.disconnect()
        }
        session = null
    }

    fun cancel() { runCatching { connection?.disconnect() } }

    private fun headers() = buildMap {
        put("Content-Type", "application/json")
        put("Accept", "application/json, text/event-stream")
        put("User-Agent", "EtesianMessaging")
        if (server.token.isNotBlank()) put("Authorization", "Bearer ${server.token.trim()}")
        if (session != null) put("MCP-Protocol-Version", PROTOCOL)
        session?.let { put("Mcp-Session-Id", it) }
    }

    private fun notify(method: String) { post(JSONObject().put("jsonrpc", "2.0").put("method", method), null) }

    /** A request's result; a JSON-RPC error as an [AiException] with the server's message. */
    private fun request(method: String, params: JSONObject): JSONObject {
        val id = nextId++
        val msg = post(JSONObject().put("jsonrpc", "2.0").put("id", id).put("method", method).put("params", params), id)
            ?: throw AiException("${server.label} gave no answer to $method")
        msg.optJSONObject("error")?.let { e -> throw AiException("${server.label}: ${e.optString("message").ifEmpty { "error ${e.optInt("code")}" }}") }
        return msg.optJSONObject("result") ?: JSONObject()
    }

    /** Sends [body]; for a request ([id]), the answer with that id (from JSON or from the stream). */
    private fun post(body: JSONObject, id: Int?): JSONObject? {
        val c = try { URL(server.url.trim()).openConnection() as HttpURLConnection } catch (e: Exception) {
            throw AiException("The MCP server's address is not valid")
        }
        connection = c
        try {
            c.connectTimeout = connectTimeoutMs; c.readTimeout = readTimeoutMs
            c.requestMethod = "POST"; c.doOutput = true
            headers().forEach { (k, v) -> c.setRequestProperty(k, v) }
            c.outputStream.use { it.write(body.toString().toByteArray(Charsets.UTF_8)) }
            val code = c.responseCode
            if (code == 404 && session != null) { session = null; throw AiException("${server.label}: the session ended; try again") }
            if (code !in 200..299) {
                val err = runCatching { c.errorStream?.reader(Charsets.UTF_8)?.use { it.readText() } }.getOrNull().orEmpty()
                val detail = runCatching { JSONObject(err).optJSONObject("error")?.optString("message") }.getOrNull() ?: Requests.errorMessage(err)
                throw AiException(server.label + ": " + Client.httpError(code, detail).replace("The API key", "The token"), code, detail.orEmpty())
            }
            c.getHeaderField("Mcp-Session-Id")?.takeIf { it.isNotBlank() }?.let { session = it }
            if (id == null) return null
            val type = c.contentType.orEmpty()
            return if (type.startsWith("text/event-stream")) fromStream(c, id)
            else c.inputStream.reader(Charsets.UTF_8).use { it.readText() }.let { t -> answer(t, id) }
        } catch (e: AiException) {
            throw e
        } catch (e: IOException) {
            throw AiException("${server.label}: " + Client.networkError(e))
        } finally {
            connection = null
            c.disconnect()
        }
    }

    /** The answer with [id] in a JSON body: one message, or a batch. */
    private fun answer(text: String, id: Int): JSONObject? {
        val t = text.trim()
        if (t.startsWith("[")) {
            val a = JSONArray(t)
            return (0 until a.length()).mapNotNull { a.optJSONObject(it) }.firstOrNull { it.optInt("id", -1) == id }
        }
        return runCatching { JSONObject(t) }.getOrElse { throw AiException("${server.label} sent an answer that was not understood") }
    }

    private fun fromStream(c: HttpURLConnection, id: Int): JSONObject? {
        var found: JSONObject? = null
        val parser = SseParser { _, data ->
            if (found == null) runCatching { JSONObject(data) }.getOrNull()?.takeIf { it.optInt("id", -1) == id && (it.has("result") || it.has("error")) }?.let { found = it }
        }
        c.inputStream.reader(Charsets.UTF_8).use { rd ->
            val buf = CharArray(2048)
            while (found == null) {
                val n = rd.read(buf)
                if (n < 0) { parser.finish(); break }
                parser.feed(java.nio.CharBuffer.wrap(buf, 0, n))
            }
        }
        return found
    }
}

/**
 * The enabled MCP servers' tools for one chat, named `<server>__<tool>`. Each server is connected once per chat and
 * left out (with a note in [failures]) when it cannot be reached. [only]: just these tools, and each only while its
 * server still says that it reads and changes nothing.
 */
class McpToolbox(private val servers: List<McpServer>, private val only: Set<Tick>? = null) : Toolbox {
    private class Entry(val server: McpServer, val client: Mcp, val tool: McpTool, val spec: ToolSpec)

    val failures = java.util.concurrent.CopyOnWriteArrayList<String>()
    /** The clients made so far: [cancel] must not wait for [entries] to connect. */
    private val clients = java.util.concurrent.CopyOnWriteArrayList<Mcp>()
    private val entries: List<Entry> by lazy {
        servers.filter { s -> s.enabled && s.url.isNotBlank() && (only == null || only.any { it.server == s.id && it.address == s.url }) }.flatMap { s ->
            val client = Mcp(s).also { clients += it }
            runCatching { client.initialize(); client.tools() }.fold({ tools ->
                tools.filter { only == null || (it.readOnly && Tick(s.id, s.url, it.name) in only) }.map { t ->
                    val name = (s.prefix + "__" + t.name.replace(Regex("[^A-Za-z0-9_-]"), "_")).take(64)
                    Entry(s, client, t, ToolSpec(name, "${s.label}: ${t.description}".take(1024), t.schema, Capability.MCP, confirm = !t.readOnly))
                }
            }, { failures += it.message ?: s.label; emptyList() })
        }
    }

    override fun specs() = entries.map { it.spec }
    override fun run(call: ToolCall, scope: Scope): ToolResult {
        val e = entries.firstOrNull { it.spec.name == call.name } ?: return ToolResult("No such tool: ${call.name}", true)
        return e.client.call(e.tool.name, call.args()).copy(mcp = true)
    }
    override fun recipient(call: ToolCall): String? = entries.firstOrNull { it.spec.name == call.name }?.server?.let { "${it.label} (${Place.host(it.url)})" }
    override fun describe(call: ToolCall): String {
        val e = entries.firstOrNull { it.spec.name == call.name } ?: return call.name
        return "Called ${e.server.label} · ${e.tool.name}"
    }
    override fun close() = clients.forEach { it.close() }
    /** Stops a call in flight (the user pressed Stop). */
    fun cancel() = clients.forEach { it.cancel() }
}
