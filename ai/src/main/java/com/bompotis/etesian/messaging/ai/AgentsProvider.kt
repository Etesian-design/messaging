package com.bompotis.etesian.messaging.ai

import android.content.ContentProvider
import android.content.ContentValues
import android.content.Context
import android.database.Cursor
import android.database.MatrixCursor
import android.net.Uri
import android.os.Bundle
import android.os.ParcelFileDescriptor
import com.bompotis.etesian.messaging.access.Access
import com.bompotis.etesian.messaging.access.AgentSubject
import com.bompotis.etesian.messaging.access.AppSubject
import com.bompotis.etesian.messaging.access.Capability
import com.bompotis.etesian.messaging.access.Doors
import com.bompotis.etesian.messaging.access.Readback
import com.bompotis.etesian.messaging.access.Rule
import com.bompotis.etesian.messaging.access.Subject
import java.io.IOException
import java.util.concurrent.Executors

/** The agents API's names (docs/agents-api.md), and its parts that need no phone (tests use them). */
object Agents {
    /** Signature permission, declared by Messaging: apps signed as this Messaging is. */
    const val PERMISSION = "com.bompotis.etesian.permission.AGENTS"
    /** The provider's authority is the app's id and this (the id differs between the ROM and the standalone app). */
    const val AUTHORITY_SUFFIX = ".agents"
    const val PATH_CHATS = "chats"
    const val PATH_SEARCH = "search"
    const val PATH_ANSWERS = "answers"
    const val PARAM_QUERY = "q"
    const val PARAM_LIMIT = "limit"

    const val ACTION_CHAT = "com.bompotis.etesian.messaging.AI_CHAT"
    /** Opens the assistant's settings (the backends, their keys, the models, the MCP servers). The caller needs [PERMISSION]. */
    const val ACTION_SETTINGS = "com.bompotis.etesian.messaging.AI_SETTINGS"
    const val EXTRA_CHAT = "chat"
    const val EXTRA_MESSAGE = "message"
    const val EXTRA_PROMPT = "prompt"
    const val EXTRA_BACKEND = "backend"
    /** A few words for what a long request is, for the user. */
    const val EXTRA_TITLE = "title"
    /** Somebody is still typing: an answer that is only looked at, and not kept. */
    const val EXTRA_TYPING = "typing"
    const val MAX_TITLE = 80

    const val ENABLED = "enabled"
    const val AGENTS = "agents"
    const val ANSWER = "answer"
    const val CANCEL = "cancel"
    const val ASK = "ask"
    const val SAVE = "save"

    val SEARCH_COLUMNS = arrayOf("_id", "chat", "message", "title", "snippet", "updated", "backend_label", "open")
    const val DEFAULT_LIMIT = 8
    const val MAX_LIMIT = 50
    /** A question longer than this is not one typed by a person. */
    const val MAX_TEXT = 32_000

    fun title(given: String?) = given.orEmpty().filter { !it.isISOControl() || it.isWhitespace() }.replace(Regex("\\s+"), " ").trim().let { if (it.length <= MAX_TITLE) it else it.take(MAX_TITLE - 1).trimEnd() + "…" }

    fun limit(param: String?) = (param?.trim()?.toIntOrNull() ?: DEFAULT_LIMIT).coerceIn(1, MAX_LIMIT)

    /**
     * The intent that opens chat [chat] (at [message] when not 0), as android.content.Intent.parseUri reads it with
     * URI_INTENT_SCHEME. The caller needs [PERMISSION] to start it.
     */
    fun openUri(pkg: String, chat: Long, message: Long = 0) = "intent:#Intent;action=$ACTION_CHAT;package=$pkg;l.$EXTRA_CHAT=$chat;" +
        (if (message > 0) "l.$EXTRA_MESSAGE=$message;" else "") + "end"

    /** Where an answer's text is read: opened once, for reading. */
    fun answerUri(authority: String, request: String) = "content://$authority/$PATH_ANSWERS/$request"

    fun searchRow(n: Int, h: Hit, backendLabel: String, pkg: String): Array<Any?> =
        arrayOf(n.toLong(), h.chat.id, h.messageId, if (h.chat.kind == Chat.APP) h.chat.name(backendLabel) else h.chat.title.ifEmpty { backendLabel }, h.snippet, h.chat.updated, backendLabel, openUri(pkg, h.chat.id, h.messageId))
}

/**
 * The agents for other Etesian apps (docs/agents-api.md): which there are, an answer streamed through a pipe (asked for
 * with a call, read by opening its URI), a request answered in the conversation alone, keeping a finished question and
 * answer there, and searching the conversations. What an app asks stands in its conversation with the agent and the user.
 * Only apps holding [Agents.PERMISSION] (signature) get in, and each does only what the user lets it ([Access],
 * docs/access.md); no key and no setting ever leaves through here.
 */
open class AgentsProvider : ContentProvider() {
    private val pool = Executors.newCachedThreadPool()
    private val answers = Answers(pool)

    /** The suffix this provider's authority has after the app's id. */
    protected open val suffix get() = Agents.AUTHORITY_SUFFIX
    protected open fun openUri(uri: String) = uri
    /** A chat's or message's number, for the apps this provider is for. */
    protected open fun id(id: Long) = id

    override fun onCreate(): Boolean {
        val ctx = context ?: return false
        Ai.init(ctx)
        return true
    }

    private fun ctx(): Context = context!!.applicationContext

    /** The manifest guards the provider; a call is checked again here, as calls pass no read or write check of their own. */
    protected open fun enforce() { context!!.enforceCallingOrSelfPermission(Agents.PERMISSION, "Etesian Messaging's agents API") }

    override fun call(method: String, arg: String?, extras: Bundle?): Bundle? {
        enforce()
        val app = ctx()
        val who = Access.caller(this)
        if (method == Agents.CANCEL) return Bundle().apply { putBoolean("cancelled", answers.cancel(arg, owner(who))) }
        val v = Access.gate.check(who, setOf(Doors.call(method) ?: return null))
        // whether there is an agent is asked at every keystroke and is no use of it
        if (method != Agents.ENABLED && method != Agents.AGENTS) Access.used(app, who, v)
        fun asked() = AgentStore.find(app, extras?.getString(Agents.EXTRA_BACKEND), null)?.let { AgentStore.offered(app, it) }
        Access.told(app, who, v)?.let { told ->
            // nothing to allow while there is no agent to ask
            if (method == Agents.ENABLED && told.getString(Access.EXTRA_ACCESS) == Access.ASK) {
                GlanceImport.runIfDue(app)
                if (asked() == null) return Bundle().apply { putBoolean("enabled", false) }
            }
            // the words an app that knows nothing of access already understands
            when (method) {
                Agents.ENABLED -> told.putBoolean("enabled", false)
                Agents.ANSWER -> told.putString("error", app.getString(R.string.access_told))
                Agents.AGENTS -> {}
                else -> told.putLong("chat", 0L)
            }
            return told
        }
        val origin = who as? AppSubject
        // what Glance kept comes over before the first answer, also when another app asks before Messaging was opened
        GlanceImport.runIfDue(app)
        val out = Bundle()
        when (method) {
            Agents.ENABLED -> {
                val b = asked()
                out.putBoolean("enabled", b != null)
                if (b != null) {
                    out.putString("backend", b.agent); out.putString("backend_label", b.label); out.putString("model", b.model)
                    out.putString("agent", b.agent); out.putString("agent_name", b.label)
                    // a model on the phone takes seconds to load and the battery with it: not one to ask at every pause in typing
                    out.putBoolean("on_phone", b.preset.style == ApiStyle.ON_DEVICE)
                }
            }
            // an app gets to know their names, and nothing else of them
            Agents.AGENTS -> AgentStore.all(app).filter { AgentStore.offered(app, it) != null }.let { l ->
                out.putStringArray("agents", l.map { it.id }.toTypedArray()); out.putStringArray("names", l.map { it.name }.toTypedArray())
            }
            Agents.ANSWER -> {
                val text = extras?.getString("text")?.trim().orEmpty()
                if (text.isEmpty() || text.length > Agents.MAX_TEXT) return out.apply { putString("error", "Nothing to answer") }
                val a = AgentStore.find(app, extras?.getString(Agents.EXTRA_BACKEND), extras?.getString("model"))
                val b = a?.let { AgentStore.on(app, it) }?.let { Ai.config(app).withKey(it) }
                    ?: return out.apply { putString("error", "No agent is set up in Messaging") }
                // only an app of ours is believed that this is not worth keeping
                val typing = origin != null && !origin.foreign && extras?.get(Agents.EXTRA_TYPING).let { it == true || it == "true" }
                val keep = origin?.takeIf { !typing }?.let { o -> { call: Call -> ChatEngine.asked(app, a, b, o, text, title(extras), call) } }
                // the answer is asked for when its stream is opened (openFile), and kept from then on
                val id = answers.prepare(b, b.model, text, owner(who), keep)
                if (keep != null) opened(out, ChatEngine.conversation(app, a, origin), 0)
                out.putString("request", id); out.putString("stream", Agents.answerUri(app.packageName + suffix, id))
                out.putString("backend", b.agent); out.putString("backend_label", b.label); out.putString("model", b.model)
            }
            Agents.ASK -> origin?.let { ChatEngine.ask(app, it, extras?.getString("text").orEmpty(), title(extras), extras?.getString(Agents.EXTRA_BACKEND), extras?.getString("model")) }
                .let { opened(out, it?.first ?: 0, it?.second ?: 0) }
            Agents.SAVE -> origin?.let { ChatEngine.keep(app, it, extras?.getString("question").orEmpty(), extras?.getString("answer").orEmpty(), title(extras),
                    extras?.getString(Agents.EXTRA_BACKEND), extras?.getString("model")) }
                .let { opened(out, it?.first ?: 0, it?.second ?: 0) }
            else -> return null
        }
        return out
    }

    private fun title(extras: Bundle?) = Agents.title(extras?.getString(Agents.EXTRA_TITLE))

    /** The conversation, and the way to it: at [message], when it is known. */
    private fun opened(out: Bundle, chat: Long, message: Long) {
        out.putLong("chat", if (chat == 0L) 0L else id(chat))
        if (chat > 0) out.putString("open", openUri(Agents.openUri(ctx().packageName, id(chat), if (message == 0L) 0L else id(message))))
    }

    override fun query(uri: Uri, projection: Array<out String>?, selection: String?, args: Array<out String>?, sort: String?): Cursor? {
        enforce()
        val app = ctx()
        if (uri.pathSegments != listOf(Agents.PATH_CHATS, Agents.PATH_SEARCH)) throw IllegalArgumentException("Unknown URI $uri")
        val out = MatrixCursor(Agents.SEARCH_COLUMNS)
        val q = uri.getQueryParameter(Agents.PARAM_QUERY)?.trim().orEmpty()
        if (q.length < 2) return out
        val who = Access.caller(this)
        val v = Access.gate.check(who, setOf(Capability.AI_CHATS))
        Access.used(app, who, v)
        Access.told(app, who, v)?.let { out.extras = it; return out }
        val agents = AgentStore.all(app).associateBy { it.id }
        val store = ChatStore.of(app)
        val shown = Readback(Access.gate, who!!, { id, p -> Ai.messages?.within(id, p) == true }, { store.points(it).filter { p -> p.kind == Point.CLEAR }.map { p -> p.upto } }) { store.steps(it) }
        val users = store.users(who.key)   // what the user writes where the app asks is not for the app
        store.search(q, Agents.limit(uri.getQueryParameter(Agents.PARAM_LIMIT)), { chat, m -> m !in users && shown.may(chat, m) }).forEachIndexed { n, found ->
            val h = found.copy(chat = found.chat.copy(id = id(found.chat.id)), messageId = id(found.messageId))
            // beside a conversation with people: the one who wrote it, or was asked. With whom that is, nobody is told
            val by = if (found.chat.kind != Chat.BESIDE) found.chat.agent else store.message(found.messageId)?.let { ToolJson.to(it.message) ?: it.sender.removePrefix(AgentSubject.PREFIX) }.orEmpty()
            val row = Agents.searchRow(n, h, agents[by]?.name.orEmpty(), app.packageName)
            row[row.size - 1] = openUri(row.last() as String)
            out.addRow(row)
        }
        return out
    }

    /**
     * An answer's stream (`content://<authority>/answers/<request>`, read-only): the read end of a pipe the answer is
     * written to as it comes. A reliable pipe: the reader learns at the end whether the answer is complete or failed
     * (the failure in words, as its IOException), and this side that the reader left (the request is then stopped).
     * Returned from here, the platform hands the read end over and lets go of this process's copy.
     */
    override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor {
        enforce()
        val seg = uri.pathSegments
        if (seg.size != 2 || seg[0] != Agents.PATH_ANSWERS || mode != "r") throw java.io.FileNotFoundException("No such stream: $uri ($mode)")
        val who = Access.caller(this)
        fun may() = Access.gate.now(who, Capability.ASSISTANT) == Rule.ALLOW
        if (!may()) throw java.io.FileNotFoundException(ctx().getString(R.string.access_told))
        val pipe = try { ParcelFileDescriptor.createReliablePipe() } catch (e: IOException) { throw java.io.FileNotFoundException("The answer could not be started") }
        if (!answers.open(seg[1], PipeSink(pipe[1]), owner(who), ::may)) {
            runCatching { pipe[0].close() }; runCatching { pipe[1].close() }
            throw java.io.FileNotFoundException("No such request: it was opened already, cancelled, or waited too long")
        }
        return pipe[0]
    }

    /** A request is its app's own: no other opens or stops it. */
    private fun owner(who: Subject?) = who?.let { it.key + "#" + it.stamp } ?: "?"

    /** The write end of the pipe handed to the caller. */
    private class PipeSink(private val pfd: ParcelFileDescriptor) : AnswerSink {
        private val out = ParcelFileDescriptor.AutoCloseOutputStream(pfd)
        override fun write(bytes: ByteArray) { out.write(bytes); out.flush() }
        override fun close() { runCatching { out.close() } }
        override fun fail(message: String) { runCatching { pfd.closeWithError(message) }; runCatching { out.close() } }
    }

    override fun getType(uri: Uri): String? = null
    override fun insert(uri: Uri, values: ContentValues?): Uri? = throw UnsupportedOperationException()
    override fun delete(uri: Uri, selection: String?, args: Array<out String>?): Int = throw UnsupportedOperationException()
    override fun update(uri: Uri, values: ContentValues?, selection: String?, args: Array<out String>?): Int = throw UnsupportedOperationException()
}

/**
 * The same for other developers' apps, at an authority of its own (".apps.agents"): no permission guards it, so Android
 * keeps it switched off until the user lets such apps in ([Access.setOthers]), and the gate says no to every app the
 * user did not let in by name.
 */
class OtherAppsAgentsProvider : AgentsProvider() {
    override val suffix get() = ".apps" + Agents.AUTHORITY_SUFFIX
    override fun openUri(uri: String) = Doors.forOthersUri(uri)
    override fun id(id: Long) = Access.ids.out(id)
    override fun enforce() {}
}
