package com.bompotis.etesian.messaging.ai

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.net.HttpURLConnection
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.URL
import java.net.URLDecoder
import java.net.URLEncoder
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64

/**
 * Signing in to an AI service in the browser, so that no key has to be found, made and copied. Only services that let
 * any app do so are here: OpenAI ([ChatGpt], the user's own plan) and OpenRouter ([OpenRouter], which gives a key of its
 * own). Both are OAuth with PKCE: the browser comes back to an address on the phone itself ([Loopback]) with a code that
 * is worth nothing without the secret this app kept. The password is only ever typed on the service's own page.
 */
object SignIn {
    /** The presets that are signed in to instead of being given a key. */
    fun offered(provider: String) = provider == Providers.CHATGPT || provider == Providers.OPENROUTER

    sealed class State {
        object None : State()
        data class Waiting(val provider: String, val url: String) : State()
        /** Signed in: the [service] is there and ready. */
        data class Done(val service: String) : State()
        data class Failed(val provider: String, val why: String) : State()
    }

    @Volatile var state: State = State.None
        private set
    private val listeners = java.util.concurrent.CopyOnWriteArrayList<() -> Unit>()
    fun listen(l: () -> Unit) { listeners += l }
    fun unlisten(l: () -> Unit) { listeners -= l }
    private fun now(s: State) { state = s; listeners.forEach { runCatching { it() } } }

    @Volatile private var open: Loopback? = null

    /** The outcome was seen. */
    fun seen() { if (state !is State.Waiting) state = State.None }
    fun cancel() { open?.close(); open = null; now(State.None) }

    /**
     * Begins to sign in to [provider]: the state becomes [State.Waiting] with the page to open in the browser, later
     * [State.Done] or [State.Failed]. [service]: one that is there already and gets the new sign-in.
     */
    fun begin(ctx: Context, provider: String, service: String? = null) {
        val app = ctx.applicationContext
        open?.close(); open = null
        val own = Ai.config(app) as? OwnAiConfig ?: return
        val old = own.backend(service)
        val flow = when (provider) {
            Providers.CHATGPT -> ChatGpt.Flow(ChatGpt.host(app), old?.let { ChatGpt.Session.of(own.key(it.id)) }?.client.orEmpty(), app.getString(R.string.ai_app_name))
            Providers.OPENROUTER -> OpenRouter.Flow()
            else -> return
        }
        val door = try { Loopback(flow.ports, flow.path) } catch (e: IOException) {
            return now(State.Failed(provider, app.getString(R.string.ai_signin_busy)))
        }
        open = door
        val url = flow.url(door.port)
        now(State.Waiting(provider, url))
        SignInService.start(app)
        Thread({
            val got = door.take(MINUTES * 60_000L, flow::mine, app.getString(R.string.ai_signin_back), app.getString(R.string.ai_signin_return), "intent://signed-in#Intent;scheme=$RETURN;package=${app.packageName};end")
            // cancelled, or another one began meanwhile
            if (open !== door) return@Thread
            open = null
            if (got == null) return@Thread now(State.Failed(provider, app.getString(R.string.ai_signin_late)))
            try {
                val key = flow.finish(got)
                val b = old ?: Backend(Ai.newId(), provider, Providers.of(provider).name, Providers.of(provider).defaultUrl, "")
                // a service only: no agent comes of it by itself
                if (old == null) ChatStore.of(app).service(b.id)
                own.save(b, key)
                now(State.Done(b.id))
            } catch (e: Exception) {
                now(State.Failed(provider, (e as? AiException)?.message ?: app.getString(R.string.ai_signin_failed)))
            }
        }, "messaging-sign-in").start()
    }

    const val RETURN = "etesian-messaging"
    private const val MINUTES = 15

    /** One way to sign in. */
    interface Flow {
        /** Where on the phone the browser may come back to: the first free one is taken; 0 is any. */
        val ports: List<Int>
        val path: String
        fun url(port: Int): String
        /** Whether an answer belongs to this sign-in; anything else that knocks is ignored. */
        fun mine(answer: Map<String, String>): Boolean
        /** What is kept for the service, from the browser's answer. Never on the main thread. */
        fun finish(answer: Map<String, String>): String
    }

    // ---- PKCE ----

    private val random = SecureRandom()
    fun secret(bytes: Int = 32): String = ByteArray(bytes).also { random.nextBytes(it) }.let { Base64.getUrlEncoder().withoutPadding().encodeToString(it) }
    fun challenge(verifier: String): String =
        Base64.getUrlEncoder().withoutPadding().encodeToString(MessageDigest.getInstance("SHA-256").digest(verifier.toByteArray(Charsets.US_ASCII)))
    fun form(p: Map<String, String>) = p.entries.joinToString("&") { (k, v) -> URLEncoder.encode(k, "UTF-8") + "=" + URLEncoder.encode(v, "UTF-8") }

    /** A POST and its status and body; [AiException] when there was no answer. Nothing of it is ever logged. */
    fun post(url: String, body: String, type: String): Pair<Int, String> {
        val c = URL(url).openConnection() as HttpURLConnection
        try {
            c.connectTimeout = Client.connectTimeoutMs; c.readTimeout = 30_000
            c.requestMethod = "POST"; c.doOutput = true; c.instanceFollowRedirects = false
            c.setRequestProperty("Content-Type", type); c.setRequestProperty("Accept", "application/json"); c.setRequestProperty("User-Agent", "EtesianMessaging")
            c.outputStream.use { it.write(body.toByteArray()) }
            val code = c.responseCode
            return code to (if (code in 200..299) c.inputStream else c.errorStream)?.reader()?.use { it.readText() }.orEmpty()
        } catch (e: IOException) { throw AiException(Client.networkError(e)) } finally { c.disconnect() }
    }
}

/**
 * The address on the phone that the browser comes back to: 127.0.0.1 only, so nothing off the phone reaches it, and one
 * answer, after which it is gone.
 */
class Loopback(ports: List<Int>, private val path: String) {
    private val server: ServerSocket = run {
        var last: IOException? = null
        ports.firstNotNullOfOrNull { p -> try { ServerSocket(p, 8, InetAddress.getByName("127.0.0.1")) } catch (e: IOException) { last = e; null } } ?: throw last!!
    }
    val port: Int get() = server.localPort
    fun close() { runCatching { server.close() } }

    /** Waits for the browser: what it brought, once that is [mine]; null when it never came or this was closed. */
    fun take(ms: Long, mine: (Map<String, String>) -> Boolean, said: String, button: String, back: String): Map<String, String>? {
        val end = System.nanoTime() + ms * 1_000_000
        try {
            while (true) {
                val left = (end - System.nanoTime()) / 1_000_000
                if (left <= 0) return null
                server.soTimeout = left.toInt().coerceAtLeast(1)
                val s = server.accept()
                val got = runCatching { s.use { answer(it, mine, said, button, back) } }.getOrNull()
                if (got != null) return got
            }
        } catch (e: IOException) { return null } finally { close() }
    }

    private fun answer(s: Socket, mine: (Map<String, String>) -> Boolean, said: String, button: String, back: String): Map<String, String>? {
        s.soTimeout = 5_000
        val line = StringBuilder()
        val input = s.getInputStream()
        while (line.length < 8192) { val c = input.read(); if (c < 0 || c == '\n'.code) break; line.append(c.toChar()) }
        val target = line.toString().trim().split(' ').takeIf { it.size == 3 && it[0] == "GET" }?.get(1).orEmpty()
        val got = if (target.substringBefore('?') == path) query(target.substringAfter('?', "")).takeIf(mine) else null
        fun esc(t: String) = t.replace("&", "&amp;").replace("<", "&lt;").replace("\"", "&quot;")
        val body = (if (got == null) "" else "<!doctype html><meta charset=utf-8><meta name=viewport content=\"width=device-width\">" +
            "<body style=\"font:18px sans-serif;text-align:center;margin:20vh 24px\"><p>${esc(said)}</p>" +
            "<p><a style=\"display:inline-block;padding:14px 28px;border-radius:14px;background:#1080dd;color:#fff;text-decoration:none\" href=\"${esc(back)}\">${esc(button)}</a></p>").toByteArray()
        s.getOutputStream().apply {
            write(("HTTP/1.1 ${if (got == null) "404 Not Found" else "200 OK"}\r\nContent-Type: text/html; charset=utf-8\r\nContent-Length: ${body.size}\r\n" +
                "Cache-Control: no-store\r\nReferrer-Policy: no-referrer\r\nConnection: close\r\n\r\n").toByteArray())
            write(body); flush()
        }
        return got
    }

    companion object {
        fun query(q: String): Map<String, String> = q.split('&').filter { '=' in it }.associate {
            URLDecoder.decode(it.substringBefore('='), "UTF-8") to URLDecoder.decode(it.substringAfter('='), "UTF-8") }
    }
}

/** OpenRouter's own sign-in: no app is registered for it, and what comes of it is a key that the user can take back there. */
object OpenRouter {
    @Volatile var site = "https://openrouter.ai"

    class Flow : SignIn.Flow {
        private val verifier = SignIn.secret()
        private val state = SignIn.secret(16)
        override val ports = listOf(0)
        /** OpenRouter hands back no state of its own, so it is part of the address. */
        override val path = "/openrouter/$state"
        override fun url(port: Int) = "$site/auth?" + SignIn.form(linkedMapOf("callback_url" to "http://127.0.0.1:$port$path",
            "code_challenge" to SignIn.challenge(verifier), "code_challenge_method" to "S256"))
        override fun mine(answer: Map<String, String>) = !answer["code"].isNullOrEmpty() || !answer["error"].isNullOrEmpty()
        override fun finish(answer: Map<String, String>): String {
            val code = answer["code"] ?: throw AiException("OpenRouter did not sign you in")
            val (status, body) = SignIn.post("$site/api/v1/auth/keys", JSONObject().put("code", code).put("code_verifier", verifier)
                .put("code_challenge_method", "S256").toString(), "application/json")
            if (status !in 200..299) throw AiException("OpenRouter did not sign you in: " + (Requests.errorMessage(body) ?: status.toString()))
            return runCatching { JSONObject(body).getString("key") }.getOrNull()?.takeIf { it.isNotBlank() } ?: throw AiException("OpenRouter's answer was not understood")
        }
    }
}

/**
 * "Sign in with ChatGPT" for open-source apps (developers.openai.com/siwc/token-sharing-open-source): what an agent is
 * asked counts towards the plan the user has there (Plus or Pro), with no key. The first sign-in registers this copy of
 * the app and gives it an id of its own. What is kept, encrypted as keys are, is a [Session].
 */
object ChatGpt {
    const val API = "https://api.openai.com/v1"
    const val USAGE = "https://chatgpt.com/settings/usage"
    const val ISSUER = "https://auth.openai.com"
    @Volatile var auth = "$ISSUER/api/accounts"
    private const val FIRST = "dynamic_agent_client"
    private const val SPEND = "chatgpt.tokens.use.direct"
    private const val SCOPE = "openid profile email offline_access resource.invoke $SPEND"

    /** Stands for this copy of the app at OpenAI: made up once, and says nothing about the phone or the user. */
    fun host(ctx: Context): String = ctx.getSharedPreferences("messaging_ai_signin", Context.MODE_PRIVATE).let { p ->
        synchronized(this) { p.getString("host", null) ?: "urn:uuid:${java.util.UUID.randomUUID()}".also { p.edit().putString("host", it).commit() } }
    }

    data class Session(val client: String, val access: String, val refresh: String, val until: Long, val who: String = "", val email: String = "") {
        fun json(): String = JSONObject().put("client", client).put("access", access).put("refresh", refresh).put("until", until).put("who", who).put("email", email).toString()
        override fun toString() = "Session($client)"
        companion object {
            fun of(s: String): Session? = runCatching { JSONObject(s).let { o ->
                Session(o.getString("client"), o.getString("access"), o.getString("refresh"), o.getLong("until"), o.optString("who"), o.optString("email")) } }.getOrNull()
        }
    }

    class Flow(private val host: String, private val client: String, private val app: String) : SignIn.Flow {
        private val verifier = SignIn.secret()
        private val state = SignIn.secret(16)
        private val nonce = SignIn.secret(16)
        private var port = 0
        /** The first sign-in has to come back to this one; later ones may use any. */
        override val ports = if (client.isEmpty()) listOf(1455) else listOf(1455, 0)
        override val path = "/auth/callback"
        private val redirect get() = "http://127.0.0.1:$port$path"

        override fun url(port: Int): String {
            this.port = port
            return "$auth/authorize?" + SignIn.form(buildMap {
                put("client_id", client.ifEmpty { FIRST })
                if (client.isEmpty()) put("agent_name_hint", app)
                put("ext_agent_host_id", host); put("response_type", "code"); put("redirect_uri", redirect); put("scope", SCOPE); put("resource", API)
                put("state", state); put("nonce", nonce); put("code_challenge_method", "S256"); put("code_challenge", SignIn.challenge(verifier))
            })
        }
        override fun mine(answer: Map<String, String>) = answer["state"] == state

        override fun finish(answer: Map<String, String>): String {
            answer["error"]?.let { throw AiException(if (it == "access_denied") "You did not allow it on ChatGPT's page" else "ChatGPT did not sign you in: ${answer["error_description"] ?: it}") }
            val id = answer["client_id"]?.takeIf { it.isNotEmpty() } ?: client
            if (id.isEmpty()) throw AiException("ChatGPT did not register this app: try again")
            val o = token(linkedMapOf("grant_type" to "authorization_code", "client_id" to id, "code" to answer["code"].orEmpty(), "code_verifier" to verifier,
                "redirect_uri" to redirect, "resource" to API))
            // straight from OpenAI over TLS, so what it says is OpenAI's word; it must still be about this sign-in
            val who = runCatching { JSONObject(String(Base64.getUrlDecoder().decode(o.getString("id_token").split('.')[1]))) }.getOrNull() ?: throw AiException("ChatGPT's answer was not understood")
            val to = who.optJSONArray("aud")?.let { a -> (0 until a.length()).map { a.optString(it) } } ?: listOf(who.optString("aud"))
            if (who.optString("iss").trimEnd('/') != ISSUER || id !in to || who.optString("nonce") != nonce || who.optLong("exp") * 1000 < System.currentTimeMillis())
                throw AiException("ChatGPT's answer was not for this sign-in: try again")
            if (SPEND !in (if (o.has("scope")) o.optString("scope") else answer["scope"].orEmpty()).split(' ')) throw AiException("ChatGPT did not let this app use your plan. That needs ChatGPT Plus or Pro.")
            return session(o, id, null).copy(who = who.optString("sub"), email = who.optString("email")).json()
        }
    }

    private fun session(o: JSONObject, client: String, old: Session?) = Session(client, o.getString("access_token"),
        o.optString("refresh_token").ifEmpty { old?.refresh.orEmpty() }, System.currentTimeMillis() + o.optLong("expires_in", 3600) * 1000, old?.who.orEmpty(), old?.email.orEmpty())

    /** Signing in again is the only way on. */
    class Ended : AiException("You are signed out of ChatGPT: sign in again in Settings, under Agents", 401)

    private fun token(p: Map<String, String>): JSONObject {
        val (status, body) = SignIn.post("$auth/oauth/token", SignIn.form(p), "application/x-www-form-urlencoded")
        if (status in 200..299) return runCatching { JSONObject(body).also { it.getString("access_token") } }.getOrNull() ?: throw AiException("ChatGPT's answer was not understood")
        if (status in 400..499 && status != 429) { if (p["grant_type"] == "refresh_token") throw Ended(); throw AiException("ChatGPT did not sign you in: try again") }
        throw AiException("ChatGPT can't be reached just now ($status): try again later")
    }

    /** Where a service's session is kept; the app's own settings, or a test's. */
    interface Keep { fun get(service: String): String; fun put(service: String, session: String) }
    @Volatile var keep: Keep? = null

    /**
     * [b] with what a request needs in place of the session: a token that is still good. One is asked for when the last is
     * about to end; each such answer also changes the session, so they are taken one at a time and kept at once.
     */
    fun ready(b: Backend): Backend {
        if (b.provider != Providers.CHATGPT) return b
        synchronized(this) {
            val kept = keep
            val s = Session.of(kept?.get(b.id)?.ifEmpty { null } ?: b.key) ?: throw Ended()
            if (s.until - System.currentTimeMillis() > 120_000) return b.copy(key = s.access)
            val new = session(token(linkedMapOf("grant_type" to "refresh_token", "client_id" to s.client, "refresh_token" to s.refresh, "resource" to API)), s.client, s)
            kept?.put(b.id, new.json())
            return b.copy(key = new.access)
        }
    }

    /** Tells OpenAI that the session is over. Without a connection it ends by itself there. */
    fun leave(session: String) {
        val s = Session.of(session) ?: return
        Thread({ runCatching { SignIn.post("$auth/oauth/revoke", SignIn.form(linkedMapOf("token" to s.refresh, "token_type_hint" to "refresh_token", "client_id" to s.client)),
            "application/x-www-form-urlencoded") } }, "messaging-sign-out").start()
    }

    // ---- OpenAI's Responses API, as far as a plan may use it ----

    /** The tools go as one group: the API takes them so, not one by one. */
    const val GROUP = "messaging"

    fun body(system: String, turns: List<Message>, model: String, tools: List<ToolSpec>): JSONObject = JSONObject().put("model", model).put("stream", true).put("store", false).apply {
        if (system.isNotEmpty()) put("instructions", system)
        put("input", JSONArray().apply { turns.forEach { m -> items(m).forEach { put(it) } } })
        if (tools.isNotEmpty()) put("tools", JSONArray().put(JSONObject().put("type", "namespace").put("name", GROUP).put("description", "What this app can do on the phone")
            .put("tools", JSONArray().apply { tools.forEach { t ->
                put(JSONObject().put("type", "function").put("name", t.name).put("description", t.description).put("parameters", t.schema).put("strict", false)) } })))
    }

    private fun items(m: Message): List<JSONObject> {
        fun said(role: String, content: JSONArray) = JSONObject().put("type", "message").put("role", role).put("content", content)
        fun words(kind: String, t: String) = JSONObject().put("type", kind).put("text", t)
        val seen = m.parts.flatMap { p -> Requests.base64(p)?.let { (mime, data) ->
            listOf(words("input_text", "Picture of item ${p.id}:"), JSONObject().put("type", "input_image").put("image_url", "data:$mime;base64,$data")) }.orEmpty() }
        ToolJson.of(m)?.let { (call, _) ->
            val o = JSONObject().put("type", "function_call_output").put("call_id", call.id).put("output", m.content)
            return if (seen.isEmpty()) listOf(o) else listOf(o, said(Message.USER, JSONArray(seen)))
        }
        if (m.role != Message.ASSISTANT) return listOf(said(Message.USER, JSONArray((if (m.content.isEmpty() && seen.isNotEmpty()) emptyList() else listOf(words("input_text", m.content))) + seen)))
        return listOfNotNull(m.content.takeIf { it.isNotEmpty() }?.let { said(Message.ASSISTANT, JSONArray().put(words("output_text", it))) }) +
            ToolJson.calls(m).map { JSONObject().put("type", "function_call").put("call_id", it.id).put("namespace", GROUP).put("name", it.name).put("arguments", it.arguments.ifBlank { "{}" }) }
    }

    fun events(event: String, data: String): List<Chunk> {
        val o = runCatching { JSONObject(data) }.getOrNull() ?: return emptyList()
        fun failed(e: JSONObject?) = listOf(Chunk.Error(why(e?.optString("code").orEmpty()) ?: e?.optString("message")?.takeIf { it.isNotEmpty() } ?: "ChatGPT reported an error"))
        return when (event.ifEmpty { o.optString("type") }) {
            "response.output_text.delta", "response.refusal.delta" -> listOfNotNull(o.optString("delta").takeIf { it.isNotEmpty() }?.let { Chunk.Text(it) })
            "response.output_item.added" -> listOfNotNull(o.optJSONObject("item")?.takeIf { it.optString("type") == "function_call" }
                ?.let { Chunk.ToolStart(o.optInt("output_index"), it.optString("call_id"), it.optString("name")) })
            "response.function_call_arguments.delta" -> listOfNotNull(o.optString("delta").takeIf { it.isNotEmpty() }?.let { Chunk.ToolArgs(o.optInt("output_index"), it) })
            "response.completed", "response.incomplete" -> listOf(Chunk.Done)
            "response.failed" -> failed(o.optJSONObject("response")?.optJSONObject("error"))
            "error" -> failed(o.optJSONObject("error") ?: o)
            else -> emptyList()
        }
    }

    /** What OpenAI's own names for a refusal mean for the user. */
    fun why(code: String): String? = when (code) {
        "subscription_sharing_usage_limit_exceeded" -> "The limit of your ChatGPT plan is reached. It opens again by itself: see chatgpt.com/settings/usage"
        "subscription_sharing_user_not_eligible" -> "Your ChatGPT plan can't be used in other apps. That needs ChatGPT Plus or Pro."
        "subscription_sharing_usage_unavailable" -> "ChatGPT can't tell how much of your plan is left just now: try again later"
        "subscription_sharing_invalid_user" -> Ended().message
        else -> null
    }

    fun models(body: String): List<Requests.Model> {
        val o = JSONObject(body); val a = o.optJSONArray("models") ?: o.optJSONArray("data") ?: return emptyList()
        return (0 until a.length()).mapNotNull { a.optJSONObject(it) }.filter { !it.has("visibility") || it.optString("visibility") == "list" }.mapNotNull { m ->
            m.optString("slug").ifEmpty { m.optString("id") }.takeIf { it.isNotEmpty() }?.let { Requests.Model(it, m.optString("display_name").ifEmpty { it }) } }
    }
}
