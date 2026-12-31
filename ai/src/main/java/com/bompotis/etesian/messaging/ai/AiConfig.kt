package com.bompotis.etesian.messaging.ai

import android.content.Context
import android.content.SharedPreferences
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Bundle
import org.json.JSONArray
import org.json.JSONObject

/**
 * The AI services' settings, wherever they live: Messaging's own (its Settings → Agents) or Etesian Settings once it
 * offers them ([EtesianAiConfig]); [Ai.config] picks. Messaging never keeps a copy of Etesian's.
 */
interface AiConfig {
    /** Managed elsewhere (Etesian Settings): Messaging shows them and changes nothing. */
    val readOnly: Boolean
    /** Without keys: [key] gives one when a request needs it. */
    fun backends(): List<Backend>
    fun defaultId(): String?
    fun key(id: String): String
    /** A short answer shows in the Ask row while typing (off by default: it sends what is typed). */
    fun askAsYouType(): Boolean
    /** Search looks through earlier chats (they stay on the phone). */
    fun chatsInSearch(): Boolean
    /** The MCP servers whose tools the models may call; without tokens ([mcpToken] gives one). */
    fun mcpServers(): List<McpServer>
    fun mcpToken(id: String): String
    /** The MCP servers ready to connect: the enabled ones, with their tokens. */
    fun mcpReady(): List<McpServer> = mcpServers().filter { it.enabled }.map { it.copy(token = mcpToken(it.id)) }

    fun default(): Backend? = backends().let { l -> l.firstOrNull { it.id == defaultId() } ?: l.firstOrNull() }
    fun backend(id: String?): Backend? = backends().firstOrNull { it.id == id }
    /** The backend ready for a request: with its key. */
    fun withKey(b: Backend): Backend = b.copy(key = key(b.id))
}

/** Whether Etesian Settings offers the AI settings on this phone: the seam tests fake. */
fun interface EtesianLookup {
    fun present(): Boolean
}

object Ai {
    /** Picks the settings: Etesian's when it offers them, else Messaging's own. */
    fun choose(lookup: EtesianLookup, etesian: () -> AiConfig, own: () -> AiConfig): AiConfig =
        if (runCatching { lookup.present() }.getOrDefault(false)) etesian() else own()

    fun config(ctx: Context): AiConfig {
        val app = ctx.applicationContext
        return choose({ EtesianAiConfig.present(app) }, { EtesianAiConfig(app) }, { OwnAiConfig(app) })
    }

    /** What the pages here need of Messaging's screens: set by the app. */
    interface Host {
        /** The agent's photo or letter tile, as contacts have it. */
        fun tile(ctx: Context, a: Agent): android.graphics.drawable.Drawable?
        /** The same as a bitmap, [px] wide. Never on the main thread. */
        fun face(ctx: Context, a: Agent, px: Int): android.graphics.Bitmap?
        /** Opens a conversation with an agent, by its number. */
        fun chat(ctx: Context, chat: Long): android.content.Intent
        /** The picture of the app in a conversation. */
        fun app(ctx: Context, chat: Chat): android.graphics.drawable.Drawable?
        /** Opens what an agent may do. */
        fun access(ctx: Context, agent: String): android.content.Intent
    }
    @Volatile var host: Host? = null

    /** Messaging's own search of its messages, for the search_messages tool: set by the app; null leaves the tool out. */
    @Volatile var messages: MessageSearch? = null

    /** Messaging's own way of sending, for the send_message tool: set by the app; null leaves the tool out. */
    @Volatile var outbox: com.bompotis.etesian.messaging.access.Outbox? = null

    /** Messaging's conversations with people, for the agents beside them ([Beside]): set by the app; null: there can be none. */
    @Volatile var talks: Talks? = null

    /** The search of the whole phone, for search_phone: Glance's ([GlancePhoneSearch]) unless a test set another. */
    @Volatile var phone: PhoneSearch? = null

    /** Makes everything of the app's ready that the conversations with agents need ([host], their notifications, staying alive while they write): set by the app. */
    @Volatile var start: ((Context) -> Unit)? = null

    /**
     * For a provider that begins such a conversation: no screen may have been open in this process. Its first call can come while the app is still
     * starting, on the main thread, so that is waited for. Never on the main thread.
     */
    fun started(ctx: Context) {
        if (start == null) java.util.concurrent.CountDownLatch(1).let { l -> android.os.Handler(android.os.Looper.getMainLooper()).post { l.countDown() }; l.await(5, java.util.concurrent.TimeUnit.SECONDS) }
        start?.invoke(ctx.applicationContext)
    }

    /** Once per process, before anything is asked: where requests made away from a screen find the app. */
    fun init(ctx: Context) {
        val app = ctx.applicationContext
        com.bompotis.etesian.messaging.access.Access.init(app)
        CloudCompanion.init(app)
        if (ChatGpt.keep == null) ChatGpt.keep = object : ChatGpt.Keep {
            override fun get(service: String) = OwnAiConfig(app).key(service)
            override fun put(service: String, session: String) { OwnAiConfig(app).let { o -> o.backend(service)?.let { o.save(it, session) } } }
        }
        Local.init(app)
        if (phone == null) phone = GlancePhoneSearch(app)
    }

    /** At least one agent is set up: until then nothing is ever sent anywhere. Not on the main thread. */
    fun enabled(ctx: Context) = AgentStore.all(ctx).isNotEmpty()

    /** A new backend's id: short, unique, never reused. */
    fun newId() = java.util.UUID.randomUUID().toString().substring(0, 8)
}

/**
 * Messaging's own AI settings, in its private preferences: the backends as JSON (no keys), the keys in a file of their
 * own, encrypted with a key in the Android Keystore ([Secrets]). Backups take the first file and never the second.
 */
class OwnAiConfig(private val ctx: Context) : AiConfig {
    companion object {
        private const val FILE = "messaging_ai"
        internal const val KEYS = "messaging_ai_keys"
        private const val BACKENDS = "backends"
        private const val DEFAULT = "default"
        private const val ASK_AS_YOU_TYPE = "ask_as_you_type"
        private const val CHATS_IN_SEARCH = "chats_in_search"
        private const val MCP = "mcp_servers"
        private fun keyName(id: String) = "key_$id"
        private fun tokenName(id: String) = "mcp_token_$id"

        /** Until 0.5.2 the keys lay between the settings: they are written to [to] first, and only then leave [from]. */
        internal fun move(from: SharedPreferences, to: SharedPreferences) {
            val keys = from.all.filter { (k, v) -> v is String && (k.startsWith(keyName("")) || k.startsWith(tokenName(""))) }
            if (keys.isEmpty()) return
            if (to.edit().apply { keys.forEach { (k, v) -> if (!to.contains(k)) putString(k, v as String) } }.commit())
                from.edit().apply { keys.keys.forEach { remove(it) } }.commit()
        }

        /** Before a backup: no key is left between the settings, also when Messaging was not used since it was updated. */
        fun keysApart(ctx: Context) { OwnAiConfig(ctx).keys }

        fun mcpToJson(l: List<McpServer>): String = JSONArray().apply {
            l.forEach { put(JSONObject().put("id", it.id).put("label", it.label).put("url", it.url).put("enabled", it.enabled)) }
        }.toString()

        fun mcpFromJson(s: String): List<McpServer> = runCatching {
            val a = JSONArray(s)
            (0 until a.length()).map { i ->
                val o = a.getJSONObject(i)
                McpServer(o.getString("id"), o.optString("label"), o.optString("url"), o.optBoolean("enabled", true))
            }
        }.getOrDefault(emptyList())

        fun toJson(l: List<Backend>): String = JSONArray().apply {
            l.forEach { b ->
                put(JSONObject().put("id", b.id).put("provider", b.provider).put("label", b.label).put("base_url", b.baseUrl)
                    .put("model", b.model).put("system_prompt", b.systemPrompt).put("tools", b.tools))
            }
        }.toString()

        fun fromJson(s: String): List<Backend> = runCatching {
            val a = JSONArray(s)
            (0 until a.length()).map { i ->
                val o = a.getJSONObject(i)
                Backend(o.getString("id"), o.getString("provider"), o.optString("label"), o.optString("base_url"),
                    o.optString("model"), o.optString("system_prompt"), tools = o.optBoolean("tools", true))
            }
        }.getOrDefault(emptyList())
    }

    private val prefs get() = ctx.getSharedPreferences(FILE, Context.MODE_PRIVATE)
    private val keys get() = ctx.getSharedPreferences(KEYS, Context.MODE_PRIVATE).also { k -> synchronized(OwnAiConfig) { move(prefs, k) } }
    override val readOnly = false
    override fun backends() = fromJson(prefs.getString(BACKENDS, "[]")!!)
    override fun defaultId(): String? = prefs.getString(DEFAULT, null)
    override fun key(id: String): String = keys.getString(keyName(id), null)?.let { Secrets.decrypt(it) }.orEmpty()
    override fun askAsYouType() = prefs.getBoolean(ASK_AS_YOU_TYPE, false)
    override fun chatsInSearch() = prefs.getBoolean(CHATS_IN_SEARCH, true)
    override fun mcpServers() = mcpFromJson(prefs.getString(MCP, "[]")!!)
    override fun mcpToken(id: String): String = keys.getString(tokenName(id), null)?.let { Secrets.decrypt(it) }.orEmpty()
    fun mcpServer(id: String) = mcpServers().firstOrNull { it.id == id }

    /** Adds or replaces [m] (by id); its token only when [token] is given (empty removes it). */
    fun saveMcp(m: McpServer, token: String? = null) {
        val l = mcpServers().toMutableList()
        val i = l.indexOfFirst { it.id == m.id }
        if (i >= 0) l[i] = m.copy(token = "") else l += m.copy(token = "")
        prefs.edit().putString(MCP, mcpToJson(l)).apply()
        keys.edit().apply {
            if (token != null) { if (token.isEmpty()) remove(tokenName(m.id)) else putString(tokenName(m.id), Secrets.encrypt(token)) }
        }.apply()
    }

    fun removeMcp(id: String) = prefs.edit().putString(MCP, mcpToJson(mcpServers().filter { it.id != id })).apply().also { keys.edit().remove(tokenName(id)).apply() }

    /** Adds or replaces [b] (by id); its key only when [key] is given (null keeps the stored one). */
    fun save(b: Backend, key: String? = null) {
        val l = backends().toMutableList()
        val i = l.indexOfFirst { it.id == b.id }
        if (i >= 0) l[i] = b.copy(key = "") else l += b.copy(key = "")
        prefs.edit().putString(BACKENDS, toJson(l)).apply()
        keys.edit().apply {
            if (key != null) { if (key.isEmpty()) remove(keyName(b.id)) else putString(keyName(b.id), Secrets.encrypt(key)) }
        }.apply()
    }

    fun remove(id: String) {
        prefs.edit().putString(BACKENDS, toJson(backends().filter { it.id != id })).apply {
            if (defaultId() == id) remove(DEFAULT)
        }.apply()
        keys.edit().remove(keyName(id)).apply()
    }

    fun setDefault(id: String) = prefs.edit().putString(DEFAULT, id).apply()
    fun setAskAsYouType(on: Boolean) = prefs.edit().putBoolean(ASK_AS_YOU_TYPE, on).apply()
    fun setChatsInSearch(on: Boolean) = prefs.edit().putBoolean(CHATS_IN_SEARCH, on).apply()
}

/**
 * The AI settings kept by Etesian Settings (docs/ai-settings-contract.md), read only. Etesian Settings offers them
 * through a ContentProvider:
 *
 * - authority [AUTHORITY], guarded by the signature permission [PERMISSION] (read);
 * - `content://com.bompotis.etesian.settings.ai/backends`: one row per backend, columns [COLUMNS]
 *   (`id`, `provider` a [Providers] id, `label`, `base_url`, `model`, `system_prompt`, `is_default` 0/1); no keys;
 * - `content://com.bompotis.etesian.settings.ai/flags`: one row, `ask_as_you_type` and `chats_in_search` (0/1);
 *   and optionally `use_tools` (0/1, 1 when missing);
 * - `content://com.bompotis.etesian.settings.ai/mcp`: one row per MCP server, columns [MCP_COLUMNS]
 *   (`id`, `label`, `url`, `enabled` 0/1); no tokens;
 * - call `api_key` (arg: a backend's id): a Bundle with the string `key`, never put in a cursor;
 * - call `mcp_token` (arg: an MCP server's id): a Bundle with the string `token`;
 * - changes announced with notifyChange on `content://com.bompotis.etesian.settings.ai`.
 */
class EtesianAiConfig(private val ctx: Context) : AiConfig {
    companion object {
        const val AUTHORITY = "com.bompotis.etesian.settings.ai"
        const val PERMISSION = "com.bompotis.etesian.settings.permission.AI"
        val ROOT: Uri = Uri.parse("content://$AUTHORITY")
        val BACKENDS: Uri = Uri.parse("content://$AUTHORITY/backends")
        val FLAGS: Uri = Uri.parse("content://$AUTHORITY/flags")
        val MCP: Uri = Uri.parse("content://$AUTHORITY/mcp")
        val COLUMNS = arrayOf("id", "provider", "label", "base_url", "model", "system_prompt", "is_default")
        val MCP_COLUMNS = arrayOf("id", "label", "url", "enabled")

        /** On an Etesian phone whose Settings offer the AI settings, and let Messaging read them. */
        @Suppress("DEPRECATION")
        fun present(ctx: Context): Boolean =
            ctx.packageManager.resolveContentProvider(AUTHORITY, 0) != null &&
                ctx.checkSelfPermission(PERMISSION) == PackageManager.PERMISSION_GRANTED
    }

    override val readOnly = true

    private class Snapshot(val backends: List<Backend>, val default: String?)
    private val snapshot by lazy {
        val rows = runCatching {
            ctx.contentResolver.query(BACKENDS, null, null, null, null)?.use { c ->
                fun s(n: String) = c.getColumnIndex(n).let { if (it < 0) "" else c.getString(it).orEmpty() }
                buildList {
                    while (c.moveToNext()) add(Backend(s("id"), s("provider"), s("label"), s("base_url"), s("model"), s("system_prompt"),
                        tools = s("use_tools") != "0") to (s("is_default") == "1"))
                }
            }
        }.getOrNull().orEmpty().filter { it.first.id.isNotEmpty() }
        Snapshot(rows.map { it.first }, rows.firstOrNull { it.second }?.first?.id)
    }
    private val flags: Map<String, Boolean> by lazy {
        runCatching {
            ctx.contentResolver.query(FLAGS, null, null, null, null)?.use { c ->
                if (!c.moveToFirst()) emptyMap() else (0 until c.columnCount).associate { c.getColumnName(it) to (c.getInt(it) != 0) }
            }
        }.getOrNull().orEmpty()
    }

    override fun backends() = snapshot.backends
    override fun defaultId() = snapshot.default
    override fun key(id: String): String = runCatching {
        ctx.contentResolver.call(ROOT, "api_key", id, Bundle())?.getString("key")
    }.getOrNull().orEmpty()
    override fun askAsYouType() = flags["ask_as_you_type"] ?: false
    override fun chatsInSearch() = flags["chats_in_search"] ?: true
    private val mcp: List<McpServer> by lazy {
        runCatching {
            ctx.contentResolver.query(MCP, MCP_COLUMNS, null, null, null)?.use { c ->
                fun s(n: String) = c.getColumnIndex(n).let { if (it < 0) "" else c.getString(it).orEmpty() }
                buildList { while (c.moveToNext()) add(McpServer(s("id"), s("label"), s("url"), s("enabled") != "0")) }
            }
        }.getOrNull().orEmpty().filter { it.id.isNotEmpty() }
    }
    override fun mcpServers() = mcp
    override fun mcpToken(id: String): String = runCatching {
        ctx.contentResolver.call(ROOT, "mcp_token", id, Bundle())?.getString("token")
    }.getOrNull().orEmpty()
}
