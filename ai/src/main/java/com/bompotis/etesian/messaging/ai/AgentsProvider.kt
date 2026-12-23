package com.bompotis.etesian.messaging.ai

import android.content.ContentProvider
import android.content.ContentValues
import android.content.Context
import android.database.Cursor
import android.database.MatrixCursor
import android.net.Uri
import android.os.Bundle
import android.os.ParcelFileDescriptor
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

    const val ENABLED = "enabled"
    const val ANSWER = "answer"
    const val CANCEL = "cancel"
    const val ASK = "ask"
    const val SAVE = "save"

    val SEARCH_COLUMNS = arrayOf("_id", "chat", "message", "title", "snippet", "updated", "backend_label", "open")
    const val DEFAULT_LIMIT = 8
    const val MAX_LIMIT = 50
    /** A question longer than this is not one typed by a person. */
    const val MAX_TEXT = 32_000

    fun limit(param: String?) = (param?.trim()?.toIntOrNull() ?: DEFAULT_LIMIT).coerceIn(1, MAX_LIMIT)

    /**
     * The intent that opens chat [chat] (at [message] when not 0), as android.content.Intent.parseUri reads it with
     * URI_INTENT_SCHEME. The caller needs [PERMISSION] to start it.
     */
    fun openUri(pkg: String, chat: Long, message: Long = 0) = "intent:#Intent;action=$ACTION_CHAT;package=$pkg;l.$EXTRA_CHAT=$chat;" +
        (if (message > 0) "l.$EXTRA_MESSAGE=$message;" else "") + "end"

    /** Where an answer's text is read: opened once, for reading. */
    fun answerUri(pkg: String, request: String) = "content://$pkg$AUTHORITY_SUFFIX/$PATH_ANSWERS/$request"

    fun searchRow(n: Int, h: Hit, backendLabel: String, pkg: String): Array<Any?> =
        arrayOf(n.toLong(), h.chat.id, h.messageId, h.chat.title, h.snippet, h.chat.updated, backendLabel, openUri(pkg, h.chat.id, h.messageId))
}

/**
 * The assistant for other Etesian apps (docs/agents-api.md): whether it is set up, a one-shot answer streamed through a
 * pipe (asked for with a call, read by opening its URI), starting a chat with a prompt, keeping a finished question and answer as a chat, and searching the chats. Only
 * apps holding [Agents.PERMISSION] (signature) get in; no key and no setting ever leaves through here.
 */
class AgentsProvider : ContentProvider() {
    private val pool = Executors.newCachedThreadPool()
    private val answers = Answers(pool)

    override fun onCreate(): Boolean {
        val ctx = context ?: return false
        Ai.init(ctx)
        return true
    }

    private fun ctx(): Context = context!!.applicationContext

    /** The manifest guards the provider; a call is checked again here, as calls pass no read or write check of their own. */
    private fun enforce() { context!!.enforceCallingOrSelfPermission(Agents.PERMISSION, "Etesian Messaging's agents API") }

    override fun call(method: String, arg: String?, extras: Bundle?): Bundle? {
        enforce()
        val app = ctx()
        // what Glance kept comes over before the first answer, also when another app asks before Messaging was opened
        GlanceImport.runIfDue(app)
        val config = Ai.config(app)
        val out = Bundle()
        when (method) {
            Agents.ENABLED -> {
                val b = config.default()
                out.putBoolean("enabled", b != null)
                if (b != null) {
                    out.putString("backend", b.id); out.putString("backend_label", b.label); out.putString("model", b.model)
                    // a model on the phone takes seconds to load and the battery with it: not one to ask at every pause in typing
                    out.putBoolean("on_phone", b.preset.style == ApiStyle.ON_DEVICE)
                }
            }
            Agents.ANSWER -> {
                val text = extras?.getString("text")?.trim().orEmpty()
                if (text.isEmpty() || text.length > Agents.MAX_TEXT) return out.apply { putString("error", "Nothing to answer") }
                val b = (config.backend(extras?.getString(Agents.EXTRA_BACKEND)) ?: config.default())?.let { config.withKey(it) }
                    ?: return out.apply { putString("error", "No AI backend is set up in Messaging") }
                val model = extras?.getString("model")?.ifEmpty { null } ?: b.model
                // the answer is asked for when its stream is opened (openFile)
                val id = answers.prepare(b, model, text)
                out.putString("request", id); out.putString("stream", Agents.answerUri(app.packageName, id))
                out.putString("backend", b.id); out.putString("backend_label", b.label); out.putString("model", model)
            }
            Agents.CANCEL -> out.putBoolean("cancelled", answers.cancel(arg))
            Agents.ASK -> {
                val id = ChatEngine.send(app, 0, extras?.getString("text").orEmpty(), extras?.getString(Agents.EXTRA_BACKEND), extras?.getString("model"))
                out.putLong("chat", id ?: 0L)
                if (id != null) out.putString("open", Agents.openUri(app.packageName, id))
            }
            Agents.SAVE -> {
                val id = ChatEngine.create(app, extras?.getString("question").orEmpty(), extras?.getString("answer").orEmpty(),
                    extras?.getString(Agents.EXTRA_BACKEND), extras?.getString("model"))
                out.putLong("chat", id ?: 0L)
                if (id != null) out.putString("open", Agents.openUri(app.packageName, id))
            }
            else -> return null
        }
        return out
    }

    override fun query(uri: Uri, projection: Array<out String>?, selection: String?, args: Array<out String>?, sort: String?): Cursor? {
        enforce()
        val app = ctx()
        if (uri.pathSegments != listOf(Agents.PATH_CHATS, Agents.PATH_SEARCH)) throw IllegalArgumentException("Unknown URI $uri")
        val out = MatrixCursor(Agents.SEARCH_COLUMNS)
        val q = uri.getQueryParameter(Agents.PARAM_QUERY)?.trim().orEmpty()
        if (q.length < 2) return out
        val config = Ai.config(app)
        ChatStore.of(app).search(q, Agents.limit(uri.getQueryParameter(Agents.PARAM_LIMIT))).forEachIndexed { n, h ->
            val b = config.backend(h.chat.backend)
            out.addRow(Agents.searchRow(n, h, b?.label ?: Providers.of(b?.provider ?: "").name, app.packageName))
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
        val pipe = try { ParcelFileDescriptor.createReliablePipe() } catch (e: IOException) { throw java.io.FileNotFoundException("The answer could not be started") }
        if (!answers.open(seg[1], PipeSink(pipe[1]))) {
            runCatching { pipe[0].close() }; runCatching { pipe[1].close() }
            throw java.io.FileNotFoundException("No such request: it was opened already, cancelled, or waited too long")
        }
        return pipe[0]
    }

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
