package com.bompotis.etesian.messaging.ai

import android.content.Context
import org.json.JSONObject
import java.io.InputStream

/**
 * Cloud Companion's AI models, as the server tells a phone paired with it (GET /phe/ai, signed as the phone).
 * - [gateway]: its AI gateway (OpenAI's API in front of every service its owner connected); a paired phone uses it through
 *   the Companion app with the phone's signature, so no key.
 * - [kind]/[url]: an older server's Open WebUI or Ollama (before the gateway), or one the owner names besides it.
 * Messaging's AI never holds the pairing: the Etesian Companion app signs the requests ([CcBridge]).
 */
data class CcAi(
    val configured: Boolean,
    val kind: String = "",
    val url: String = "",
    val reachable: Boolean = false,
    val gateway: CcGateway? = null,
) {
    val ollama get() = kind == "ollama"
}

/** The gateway: its path on the server ("/phe/ai/v1"), its address for other apps, and its services (id → name). */
data class CcGateway(val path: String, val url: String = "", val providers: Map<String, String> = emptyMap())

/** An answer through the Companion app: its HTTP status and its body as it comes. */
class CcResponse(val status: Int, val body: InputStream)

/** Cloud Companion through the Companion app (Messaging links its client library). */
interface CcBridge {
    /** Whether the phone is paired with Cloud Companion; null: not known. May wait a moment, so never on the main thread. */
    fun paired(ctx: Context): Boolean? = null

    /** Asks for /phe/ai; [done] runs on the main thread with the answer, or a readable error. */
    fun ai(ctx: Context, done: (CcAi?, String?) -> Unit)

    /** One request of those that the Companion app makes for others: its HTTP status (0: none) and body. On the main thread, as [done]. */
    fun rest(ctx: Context, method: String, path: String, body: String?, done: (Int, String?) -> Unit) = done(0, null)

    /**
     * A gateway request ([path] under /phe/ai/v1), signed as the phone: blocks until the answer starts, then its body
     * streams. [call]'s cancel stops it. Throws [AiException] when the Companion app can't make it. Never on the main thread.
     */
    fun open(ctx: Context, method: String, path: String, body: String?, call: Call): CcResponse
}

object CloudCompanion {

    /** A backend address that goes through the Companion app: "companion:" and the gateway's path. */
    const val SCHEME = "companion:"

    /** The app, for requests made away from a screen (set by [Ai.init]). */
    @Volatile var app: Context? = null
    fun init(ctx: Context) { if (app == null) app = ctx.applicationContext }

    /**
     * The bridge: Messaging links the Companion client, so there always is one (whether the Companion app is on the
     * phone is known only when it is asked). Tests set a fake.
     */
    @Volatile var bridge: CcBridge? = null
        get() {
            if (field == null) field = com.bompotis.etesian.messaging.ai.companion.CompanionBridge()
            return field
        }

    /** The gateway's services by id, as the server last named them: model ids start with one ("nous/Hermes-4-70B"). */
    @Volatile var providers: Map<String, String> = emptyMap()

    /** The server's answer; anything else is an error worth showing. */
    fun parse(body: String): CcAi {
        val o = runCatching { JSONObject(body) }.getOrNull() ?: throw AiException("Cloud Companion's answer was not understood")
        if (!o.optBoolean("configured")) return CcAi(false)
        val gateway = o.optJSONObject("gateway")?.let { g ->
            val path = g.optString("path").trim().trimEnd('/')
            if (!path.startsWith("/")) return@let null
            val names = LinkedHashMap<String, String>()
            g.optJSONArray("providers")?.let { a ->
                for (i in 0 until a.length()) a.optJSONObject(i)?.let { p ->
                    val id = p.optString("id"); if (id.isNotEmpty()) names[id] = p.optString("name").ifEmpty { id }
                }
            }
            CcGateway(path, g.optString("url").trim().trimEnd('/'), names)
        }
        val url = o.optString("url").trim().trimEnd('/')
        val kind = o.optString("kind").ifEmpty { if (url.isNotEmpty()) "open-webui" else "" }
        if (gateway == null && url.isEmpty()) throw AiException("Cloud Companion gave no address for its models")
        gateway?.let { providers = it.providers }
        return CcAi(true, kind, url, o.optBoolean("reachable"), gateway)
    }

    /**
     * [b] pointed at what the server said. Its gateway, through the Companion app (no key); an older server's Open WebUI
     * (a key needed) or Ollama (no key) by their own presets. The name is kept unless it was the preset's own.
     */
    fun apply(b: Backend, ai: CcAi): Backend {
        if (!ai.configured) return b
        val label = if (b.label == Providers.of(b.provider).name) "Cloud Companion" else b.label
        ai.gateway?.let { g -> return b.copy(provider = Providers.CLOUD_COMPANION, baseUrl = SCHEME + g.path, label = label) }
        val provider = if (ai.ollama) Providers.OLLAMA else Providers.OPEN_WEBUI
        return b.copy(provider = provider, baseUrl = ai.url, label = label)
    }

    /** Whether [b] goes through the Companion app. */
    fun viaBridge(b: Backend) = b.baseUrl.trim().startsWith(SCHEME)

    /**
     * Whether [b] can be offered to the user: always, but for a Cloud Companion that is not set up, neither by pairing the
     * phone with it nor with an address and [key] of its own. Not known counts as yes. Never on the main thread.
     */
    fun offered(ctx: Context, b: Backend, key: () -> String): Boolean = when {
        viaBridge(b) -> bridge?.paired(ctx) != false
        b.provider == Providers.CLOUD_COMPANION -> key().isNotBlank()
        else -> true
    }

    /** The path of a request URL made for a [viaBridge] backend ("companion:/phe/ai/v1/models" → "/phe/ai/v1/models"). */
    fun path(url: String) = url.removePrefix(SCHEME)

    /**
     * How a gateway model shows: "Hermes-4-70B · Nous Portal" for "nous/Hermes-4-70B" (the service's name when the server
     * gave it, else its id). Other backends' models as they are.
     */
    fun modelName(b: Backend, id: String): String {
        if (b.provider != Providers.CLOUD_COMPANION || '/' !in id) return id
        val svc = id.substringBefore('/'); val model = id.substringAfter('/')
        if (svc.isEmpty() || model.isEmpty()) return id
        return model + " · " + (providers[svc] ?: svc)
    }

    /** What the HTTP status of /phe/ai means. */
    fun httpError(code: Int): String = when (code) {
        403 -> "This phone is not signed in to Cloud Companion"
        404 -> "This Cloud Companion is too old to share its AI models: update it"
        else -> "Cloud Companion answered $code"
    }
}
