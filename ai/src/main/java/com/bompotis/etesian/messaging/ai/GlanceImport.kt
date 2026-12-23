package com.bompotis.etesian.messaging.ai

import android.content.Context
import android.content.pm.PackageManager
import org.json.JSONObject

/**
 * What Etesian Glance hands over once, through its AI chats provider (a call and a stream) (docs/agents-api.md, "Import from
 * Glance"): its AI settings with the keys, and its chats. Tests give a fake.
 */
interface GlanceExport {
    /** The settings as JSON ([GlanceImport] reads them); null when Glance is not there or does not answer. */
    fun config(): String?
    /** Every chat, one JSON object at a time to [each]; false when Glance is not there, does not answer, or stopped midway. */
    fun chats(each: (String) -> Unit): Boolean
}

/** Where the import puts things and remembers what it did: Messaging's own settings and chats; a fake in tests. */
interface ImportTarget {
    fun done(): Boolean
    fun markDone()
    /** Whether Glance's chat [glanceChat] was brought over already (an import that stopped midway goes on after it). */
    fun imported(glanceChat: Long): Boolean
    fun markImported(glanceChat: Long, chat: Long)
    fun backendIds(): Set<String>
    fun defaultId(): String?
    fun saveBackend(b: Backend, key: String)
    fun setDefault(id: String)
    fun mcpIds(): Set<String>
    fun saveMcp(m: McpServer, token: String)
    fun addChat(title: String, backend: String, model: String, created: Long, updated: Long, messages: List<Pair<Message, Long>>): Long
}

/**
 * The one-time import of Glance's AI settings and chats, from when Glance kept the assistant. Glance's data is only
 * read, never changed or deleted. It can run any number of times: nothing is brought twice (backends and MCP servers
 * keep Glance's ids and one already here is left as it is; each chat is remembered by Glance's id), and once both
 * calls were answered in full it is marked done and never asks again. Until then (no Glance, an older Glance, a
 * failure midway) it is tried again at the next start, and as soon as Glance is installed or updated ([due]).
 */
class GlanceImport(private val from: GlanceExport, private val to: ImportTarget) {

    class Result(val backends: Int, val mcp: Int, val chats: Int, val done: Boolean)

    fun run(): Result {
        if (to.done()) return Result(0, 0, 0, true)
        val json = runCatching { from.config() }.getOrNull() ?: return Result(0, 0, 0, false)
        val o = runCatching { JSONObject(json) }.getOrNull() ?: return Result(0, 0, 0, false)
        var backends = 0; var mcp = 0; var chats = 0
        val had = to.backendIds()
        o.optJSONArray("backends")?.let { a ->
            for (i in 0 until a.length()) {
                val j = a.optJSONObject(i) ?: continue
                val b = Backend(j.optString("id"), j.optString("provider"), j.optString("label"), j.optString("base_url"),
                    j.optString("model"), j.optString("system_prompt"), tools = j.optBoolean("tools", true))
                // a model on the phone needs its runtime and files: not here yet
                if (b.id.isEmpty() || b.id in had || b.preset.style == ApiStyle.ON_DEVICE) continue
                to.saveBackend(b, j.optString("key")); backends++
            }
        }
        // Glance's default becomes the default only when there was none here
        val def = o.optString("default")
        if (had.isEmpty() && to.defaultId() == null && def in to.backendIds()) to.setDefault(def)
        val hadMcp = to.mcpIds()
        o.optJSONArray("mcp_servers")?.let { a ->
            for (i in 0 until a.length()) {
                val j = a.optJSONObject(i) ?: continue
                val m = McpServer(j.optString("id"), j.optString("label"), j.optString("url"), j.optBoolean("enabled", true))
                if (m.id.isEmpty() || m.id in hadMcp) continue
                to.saveMcp(m, j.optString("token")); mcp++
            }
        }
        var bad = false
        val all = runCatching {
            from.chats { line ->
                val c = runCatching { JSONObject(line) }.getOrNull()
                val id = c?.optLong("id") ?: 0L
                if (c == null || id <= 0) { bad = true; return@chats }
                if (to.imported(id)) return@chats
                val ms = c.optJSONArray("messages")
                val messages = (0 until (ms?.length() ?: 0)).mapNotNull { i ->
                    ms!!.optJSONObject(i)?.let { m -> Message(m.optString("role"), m.optString("content"), m.optString("extra")) to m.optLong("created") }
                }
                val local = to.addChat(c.optString("title"), c.optString("backend"), c.optString("model"), c.optLong("created"),
                    c.optLong("updated"), messages)
                to.markImported(id, local); chats++
            }
        }.getOrDefault(false)
        val done = all && !bad
        if (done) to.markDone()
        return Result(backends, mcp, chats, done)
    }

    /** Glance's provider, as [GlanceExport]: answers only to an app holding Glance's AI_CHATS permission (the same signature). */
    class FromGlance(ctx: Context) : GlanceExport {
        companion object {
            const val AUTHORITY = "com.bompotis.etesian.glance.ai.chats"
            const val PERMISSION = "com.bompotis.etesian.glance.permission.AI_CHATS"
            const val EXPORT_CONFIG = "export_config"
            const val EXPORT_CHATS = "export_chats"
        }
        private val app = ctx.applicationContext

        @Suppress("DEPRECATION")
        private fun there() = app.packageManager.resolveContentProvider(AUTHORITY, 0) != null &&
            app.checkSelfPermission(PERMISSION) == PackageManager.PERMISSION_GRANTED

        override fun config(): String? = if (!there()) null else
            runCatching { app.contentResolver.call(AUTHORITY, EXPORT_CONFIG, null, null)?.getString("config") }.getOrNull()

        override fun chats(each: (String) -> Unit): Boolean {
            if (!there()) return false
            // a reliable pipe: the last read throws when Glance could not write every chat
            val input = app.contentResolver.openInputStream(android.net.Uri.parse("content://$AUTHORITY/$EXPORT_CHATS")) ?: return false
            input.bufferedReader(Charsets.UTF_8).use { r ->
                while (true) { val line = r.readLine() ?: break; if (line.isNotBlank()) each(line) }
            }
            return true
        }
    }

    /** Messaging's own settings and chats, as [ImportTarget]. What was done is kept in the preferences "messaging_ai_import". */
    class ToMessaging(ctx: Context) : ImportTarget {
        private val app = ctx.applicationContext
        private val prefs = app.getSharedPreferences("messaging_ai_import", Context.MODE_PRIVATE)
        private val own = Ai.config(app) as? OwnAiConfig
        private val store = ChatStore.of(app)
        override fun done() = prefs.getBoolean("glance_done", false)
        override fun markDone() { prefs.edit().putBoolean("glance_done", true).apply() }
        override fun imported(glanceChat: Long) = prefs.contains("glance_chat_$glanceChat")
        override fun markImported(glanceChat: Long, chat: Long) { prefs.edit().putLong("glance_chat_$glanceChat", chat).commit() }
        override fun backendIds() = own?.backends()?.map { it.id }?.toSet().orEmpty()
        override fun defaultId() = own?.defaultId()
        override fun saveBackend(b: Backend, key: String) { own?.save(b, key) }
        override fun setDefault(id: String) { own?.setDefault(id) }
        override fun mcpIds() = own?.mcpServers()?.map { it.id }?.toSet().orEmpty()
        override fun saveMcp(m: McpServer, token: String) { own?.saveMcp(m, token) }
        override fun addChat(title: String, backend: String, model: String, created: Long, updated: Long, messages: List<Pair<Message, Long>>) =
            store.import(title, backend, model, created, updated, messages)
    }

    companion object {
        /** Glance as it was at the last try in this process ([stamp]); null before the first. */
        private var tried: Long? = null

        /**
         * Whether to try now: never once it completed; else at the first use in a process, and again whenever Glance
         * was installed or updated since the last try ([stamp] changed). A try with the same Glance as before would
         * end the same way, so it is not repeated at every use.
         */
        fun due(done: Boolean, tried: Long?, stamp: Long) = !done && tried != stamp

        /** What tells one installed Glance from another: when its package last changed; 0 without Glance. */
        @Suppress("DEPRECATION")
        fun stamp(ctx: Context): Long = runCatching {
            val pkg = ctx.packageManager.resolveContentProvider(FromGlance.AUTHORITY, 0)?.packageName ?: return 0L
            ctx.packageManager.getPackageInfo(pkg, 0).lastUpdateTime.coerceAtLeast(1L)
        }.getOrDefault(0L)

        /**
         * The import, when it is still to do ([due]): asked at every use of the assistant, never on the main thread.
         * Whoever asks while it runs waits for it, so nothing reads the settings or the chats halfway through.
         */
        @Synchronized fun runIfDue(ctx: Context): Result? {
            val app = ctx.applicationContext
            val to = ToMessaging(app)
            val stamp = stamp(app)
            if (!due(to.done(), tried, stamp)) return null
            tried = stamp
            return runCatching { GlanceImport(FromGlance(app), to).run() }.getOrNull()
        }
    }
}
