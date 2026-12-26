package com.bompotis.etesian.messaging.ai

import android.app.PendingIntent
import android.content.ContentProvider
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.database.Cursor
import android.graphics.Bitmap
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.ParcelFileDescriptor
import com.bompotis.etesian.messaging.access.Access
import com.bompotis.etesian.messaging.access.Capability
import com.bompotis.etesian.messaging.access.Kin
import com.bompotis.etesian.messaging.access.Place
import com.bompotis.etesian.messaging.access.Where
import java.io.FileNotFoundException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import org.json.JSONArray
import org.json.JSONObject

/** The names of the workspace's interface for the desktop (docs/workspace-api.md), and its parts that need no phone. */
object Desktop {
    const val AUTHORITY_SUFFIX = ".workspace"
    /** Opens the workspace's conversation. */
    const val ACTION_OPEN = "com.bompotis.etesian.messaging.AI_WORKSPACE"
    const val STATE = "workspace/state"
    const val AGENTS = "workspace/agents"
    const val APPS = "workspace/apps"
    const val ADD = "workspace/add"
    const val REMOVE = "workspace/remove"
    const val ASK = "workspace/ask"
    const val ANSWER = "workspace/answer"
    /** Gives a PendingIntent, [INTENT], for a button of the answer. */
    const val OPEN = "workspace/open"
    const val STOP = "workspace/stop"
    /** The answer is not on the desktop's screen any more, since "at". */
    const val HIDE = "workspace/hide"
    val METHODS = setOf(STATE, AGENTS, APPS, ADD, REMOVE, ASK, ANSWER, OPEN, STOP, HIDE)
    const val INTENT = "intent"
    /** With [ANSWER], in the extras: a Binder of the desktop's, which shows the answer it asks for until it says [HIDE], and since when. */
    const val SHOWING = "showing"
    const val SINCE = "since"
    /** The picture of an agent, by its id, below the provider's address. */
    const val FACE = "face"
    /** The least time between two notices of an answer that is being written. */
    const val PAUSE_MS = 500L

    const val NOT_FOUND = -32601
    const val NOT_UNDERSTOOD = -32602
    const val FAILED = -32603
    /** The user does not let the desktop use the workspace. */
    const val NOT_ALLOWED = -32001
    /** The workspace is off. */
    const val OFF = -32002
    /** What a button opened is not there any more. */
    const val GONE = -32003

    class No(val code: Int, message: String) : Exception(message)

    /** One thing that is put in or taken out: just one of these. */
    sealed interface What {
        data class Agents(val ids: List<String>) : What
        data class App(val pkg: String) : What
        /** [from]: the package of the app it is of; [note]: a line about it. */
        data class Text(val text: String, val title: String, val from: String = "", val note: String = "") : What
        data class File(val uri: String) : What
        /** By the number [STATE] gives it. */
        data class Item(val id: String) : What
    }

    private val KEYS = listOf("agent", "agents", "app", "text", "uri", "item")
    fun what(o: JSONObject): What {
        val ids = (o.opt("agents") as? JSONArray)?.let { a -> (0 until a.length()).map { i -> (a.opt(i) as? String)?.takeIf { it.isNotBlank() } ?: throw No(NOT_UNDERSTOOD, "agents is a list of ids") }.distinct() }.orEmpty()
        val k = KEYS.filter { if (it == "agents") ids.isNotEmpty() else o.opt(it) is String && o.getString(it).isNotBlank() }.singleOrNull() ?: throw No(NOT_UNDERSTOOD, "Give one of " + KEYS.joinToString(", "))
        if (k == "agents") return What.Agents(ids)
        val v = o.getString(k)
        return when (k) { "agent" -> What.Agents(listOf(v)); "app" -> What.App(v); "text" -> What.Text(v, o.optString("title"), o.optString("from"), Features.line(o.optString("note"), NOTE)); "uri" -> What.File(v); else -> What.Item(v) }
    }

    private const val NOTE = 80

    /** Where an agent runs, in a word. */
    val PLACES = mapOf(Where.PHONE to "phone", Where.OWN to "own", Where.ELSEWHERE to "service")

    /** The newest exchange [x] as the desktop shows it. [busy]: somebody is speaking or about to; [stopped]: the user ended it; [waiting]: who has still to speak when the user says so. */
    fun answer(x: Exchange?, busy: Boolean, asks: Boolean, stopped: Boolean, waiting: List<String>): JSONObject = if (x == null) JSONObject() else JSONObject()
        .put("asked", x.asked).apply { if (x.askedMore) put("asked_more", true); if (x.given.isNotEmpty()) put("given", JSONArray(x.given)) }
        .put("state", (if (asks) Exchange.State.ASKS else if (busy) Exchange.State.WRITING else if (stopped || x.answers.lastOrNull()?.state == Exchange.State.STOPPED) Exchange.State.STOPPED else Exchange.State.DONE).id)
        .put("answers", JSONArray(x.answers.map { a ->
            JSONObject().put("agent", a.agent).put("name", a.name).put("text", a.text).put("state", a.state.id).apply { if (a.more) put("more", true); if (a.problem.isNotEmpty()) put("problem", a.problem) }
                .put("buttons", JSONArray(a.buttons.map { JSONObject().put("button", it.id).put("label", it.act.label).put("app", it.act.app).put("package", it.act.pkg) }))
        })).apply { if (x.more) put("more", true); if (waiting.isNotEmpty()) put("waiting", JSONArray(waiting)) }

    /** A thing's chip as the desktop is told of it: a file being copied has no thing yet, and one that was refused never will. */
    fun id(thing: String?, chip: Long) = thing ?: "c$chip"
}

/**
 * The [Workspace] for the desktop, which fills it: what is in it, putting in, taking out and asking there. For that one app alone, looked at anew at
 * each call ([Kin.desktop]), and as far as the user lets it ([Capability.WORKSPACE]). What it puts in is the user's own drag, so nothing more is asked.
 * Of what was said there it gets the newest exchange alone ([Exchange]). A change is told to those who watch "state" and "answer" at this address.
 */
class WorkspaceProvider : ContentProvider() {
    private companion object { const val FACE_PX = 192 }

    override fun onCreate(): Boolean {
        val app = context?.applicationContext ?: context ?: return false
        Ai.init(app)
        val state = at(app, "state"); val answer = at(app, "answer")
        val main = Handler(Looper.getMainLooper())
        val tell = { runCatching { app.contentResolver.notifyChange(state, null) }; Unit }
        val due = AtomicBoolean()
        // an answer grows many times a second: the last change is always told, but only so often
        val words = { if (due.compareAndSet(false, true)) main.postDelayed({ due.set(false); runCatching { app.contentResolver.notifyChange(answer, null) } }, Desktop.PAUSE_MS); Unit }
        Workspace.watch { tell(); words() }
        ChatEngine.onChange { chat -> if (chat == 0L) { tell(); words() } else if (Workspace.of(app, chat)) { state(app).let { if (it != last) { last = it; tell() } }; words() } }
        return true
    }

    private fun at(app: Context, path: String): Uri = Uri.parse("content://" + app.packageName + Desktop.AUTHORITY_SUFFIX + "/" + path)

    /** What of the conversation the desktop is told: an answer that is being written changes many times a second, and this does not. */
    @Volatile private var last = ""
    private fun state(app: Context) = Workspace.now(app).chat.let { "${Workspace.on(app)} $it ${ChatEngine.busy(it)} ${ChatEngine.pending(it) != null}" }

    override fun call(method: String, arg: String?, extras: Bundle?): Bundle {
        val app = context!!.applicationContext
        if (!Kin.desktop(this)) throw SecurityException("Only Etesian's desktop uses the workspace")
        val out = Bundle()
        fun no(code: Int, why: String) = out.apply { putString(Features.ERROR, JSONObject().put("code", code).put("message", why).toString()) }
        val who = Access.caller(this)
        val v = Access.gate.check(who, setOf(Capability.WORKSPACE))
        if (method == Desktop.ADD || method == Desktop.ASK || method == Desktop.OPEN) Access.used(app, who, v)
        Access.told(app, who, v)?.let { out.putAll(it); return no(Desktop.NOT_ALLOWED, app.getString(R.string.access_told)) }
        if (method !in Desktop.METHODS) return no(Desktop.NOT_FOUND, "No such method: $method")
        val o = runCatching { JSONObject(arg.orEmpty().ifBlank { "{}" }) }.getOrElse { return no(Desktop.NOT_UNDERSTOOD, "Not JSON") }
        val id = android.os.Binder.clearCallingIdentity()
        return try { Ai.started(app)
            if (method == Desktop.ANSWER) extras?.getBinder(Desktop.SHOWING).let { b -> Workspace.showing.asked(b?.let(Showing::Process), extras?.getLong(Desktop.SINCE) ?: 0) }
            out.apply { putString(Features.RESULT, run(app, method, o, this).toString()) } }
            catch (e: Desktop.No) { no(e.code, e.message.orEmpty()) }
            catch (e: Exception) { android.util.Log.w("MessagingWorkspace", "$method: ${e.javaClass.simpleName}"); no(Desktop.FAILED, "It did not work") }
            finally { android.os.Binder.restoreCallingIdentity(id) }
    }

    private fun run(app: Context, method: String, o: JSONObject, out: Bundle): JSONObject {
        if (method == Desktop.HIDE) { Workspace.showing.hidden(o.optLong("at")); return JSONObject() }
        val on = Workspace.on(app)
        if (method == Desktop.STATE) return if (on) now(app) else JSONObject().put("on", false).put("can_be_on", Workspace.can(app))
        if (!on) throw Desktop.No(Desktop.OFF, "The AI workspace is off")
        when (method) {
            Desktop.AGENTS -> return JSONObject().put("agents", agents(app, all = true))
            Desktop.APPS -> Workspace.apps(app).map { it.pkg }.let { there -> return JSONObject().put("apps", JSONArray(PhoneFeatures.offering(app).filter { it != Kin.DESKTOP }.mapNotNull { PhoneFeatures.describe(app, it) }.map { json(it).put("in", it.pkg in there) })) }
            Desktop.ASK -> {
                val text = o.optString("text").trim()
                if (text.isEmpty() || text.length > Agents.MAX_TEXT) throw Desktop.No(Desktop.NOT_UNDERSTOOD, "There is nothing to ask, or too much")
                if (ChatEngine.send(app, Workspace.chat(app), text) == null) throw Desktop.No(Desktop.FAILED, "There is no agent in the workspace")
                ChatEngine.onWork?.invoke(Workspace.chat(app))
            }
            Desktop.ANSWER -> { val chat = Workspace.chat(app); return Desktop.answer(ChatEngine.exchange(app, chat), ChatEngine.busy(chat), ChatEngine.pending(chat) != null, ChatEngine.stopped(app, chat), ChatEngine.waiting(app, chat)?.names.orEmpty()) }
            Desktop.OPEN -> out.putParcelable(Desktop.INTENT, open(app, o.optString("button")))
            Desktop.STOP -> ChatEngine.stop(Workspace.chat(app))
            Desktop.ADD -> return add(app, Desktop.what(o))
            Desktop.REMOVE -> remove(app, Desktop.what(o))
        }
        return JSONObject()
    }

    // ---- what is there ----

    private fun json(a: Feature) = JSONObject().put("package", a.pkg).put("title", a.title).put("reads", a.reads).put("prepares", a.prepares)

    private fun agents(app: Context, all: Boolean): JSONArray {
        val there = ChatEngine.present(app, Workspace.chat(app))
        return JSONArray(AgentStore.all(app).filter { all || it.id in there }.map { a ->
            val b = AgentStore.on(app, a)
            JSONObject().put("agent", a.id).put("name", there[a.id] ?: a.name).put("face", face(app, a)).put("in", a.id in there).put("ready", b != null).apply { if (b != null) Place.of(b).let { p -> put("runs", Access.words(app).runs(p)).put("place", Desktop.PLACES[p.where]).put("host", p.name) } }
        })
    }

    private fun item(c: Things.Chip) = JSONObject().put("item", Desktop.id(c.thing?.id, c.id)).put("name", c.name).put("size", c.size)
        .apply { c.thing?.let { put("kind", it.kind.id); if (it.from.isNotEmpty()) put("from", it.from).put("app", it.app); if (it.note.isNotEmpty()) put("note", it.note) }; if (c.busy) put("copying", true); c.why?.let { put("problem", it.name.lowercase()) } }

    private fun now(app: Context): JSONObject {
        val chat = Workspace.chat(app)
        return JSONObject().put("on", true).put("agents", agents(app, all = false)).put("apps", JSONArray(Workspace.apps(app).map { json(it).put("there", PhoneFeatures(app).stamp(it.pkg) != null) }))
            .put("items", JSONArray(Things.chips(app, Workspace.KEY).map { item(it) })).put("writing", ChatEngine.busy(chat)).put("asks", ChatEngine.pending(chat) != null)
    }

    // ---- buttons ----

    /**
     * What opens what an agent prepared, for the desktop to start where it is; it learns nothing of what is in it. Only from the newest exchange, and with every
     * check made now ([PhoneFeatures.intent]). Each time a task of its own: an event prepared before may still be open there, not saved.
     */
    private fun open(app: Context, button: String): PendingIntent {
        val a = ChatEngine.exchange(app, Workspace.chat(app))?.button(button) ?: throw Desktop.No(Desktop.FAILED, "There is no such button any more")
        val i = PhoneFeatures.intent(app, a) ?: throw Desktop.No(Desktop.GONE, "The app is not there any more, or has nothing that opens this")
        i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_MULTIPLE_TASK)
        // by its number: Android takes two for one that differ only in what is filled in
        return PendingIntent.getActivity(app, button.hashCode(), i, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_ONE_SHOT or PendingIntent.FLAG_CANCEL_CURRENT)
    }

    // ---- faces ----

    /** Where the picture of [a] is read; another address once it looks different. */
    private fun face(app: Context, a: Agent): String = at(app, Desktop.FACE).buildUpon().appendPath(a.id).appendQueryParameter("v", Integer.toHexString((a.name + "\n" + a.photo).hashCode())).build().toString()

    override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor {
        val app = context!!.applicationContext
        if (!Kin.desktop(this)) throw SecurityException("Only Etesian's desktop uses the workspace")
        val may = Capability.WORKSPACE in Access.gate.check(Access.caller(this), setOf(Capability.WORKSPACE)).allowed
        val id = uri.pathSegments.takeIf { it.size == 2 && it[0] == Desktop.FACE }?.get(1)
        val token = android.os.Binder.clearCallingIdentity()
        try {
            Ai.started(app)
            val png = if (!may || mode != "r" || id == null || !Workspace.on(app)) null else AgentStore.get(app, id)?.let { Ai.host?.face(app, it, FACE_PX) }
            if (png == null) throw FileNotFoundException("No such picture")
            return openPipeHelper(uri, "image/png", null, png) { to, _, _, _, b -> runCatching { ParcelFileDescriptor.AutoCloseOutputStream(to).use { b!!.compress(Bitmap.CompressFormat.PNG, 100, it) } } }
        } finally { android.os.Binder.restoreCallingIdentity(token) }
    }

    // ---- in and out ----

    private fun add(app: Context, w: Desktop.What): JSONObject = when (w) {
        is Desktop.What.Agents -> {
            if (w.ids.any { AgentStore.get(app, it) == null }) throw Desktop.No(Desktop.FAILED, "There is no such agent")
            val chat = Workspace.chat(app); val there = ChatEngine.present(app, chat)
            w.ids.filter { it !in there }.forEach { ChatEngine.joins(app, chat, it) }
            JSONObject()
        }
        is Desktop.What.App -> json(Workspace.add(app, w.pkg) ?: throw Desktop.No(Desktop.FAILED, "It offers agents nothing, does not answer, or there are too many apps in the workspace"))
        is Desktop.What.Text -> (if (w.from.isEmpty()) null else Workspace.label(app, w.from)).let { name -> put(app, Things.Source(text = w.text, title = w.title, from = if (name == null) "" else w.from, app = name.orEmpty(), note = w.note)) }
        is Desktop.What.File -> put(app, Things.Source(Uri.parse(w.uri)))
        is Desktop.What.Item -> throw Desktop.No(Desktop.NOT_UNDERSTOOD, "An item is there already")
    }

    /** Waits until it is here: only then the desktop takes back the leave to read it. */
    private fun put(app: Context, s: Things.Source): JSONObject {
        val over = CountDownLatch(1)
        val n = Things.give(app, Workspace.KEY, listOf(s)) { over.countDown() }.firstOrNull() ?: throw Desktop.No(Desktop.FAILED, "There is too much in the workspace")
        if (!over.await(3, TimeUnit.MINUTES)) throw Desktop.No(Desktop.FAILED, "It could not be copied in time")
        return Things.chips(app, Workspace.KEY).firstOrNull { it.id == n }?.let { item(it) } ?: JSONObject().put("already", true)
    }

    private fun remove(app: Context, w: Desktop.What) { when (w) {
        is Desktop.What.Agents -> w.ids.forEach { ChatEngine.leaves(app, Workspace.chat(app), it) }
        is Desktop.What.App -> Workspace.remove(app, w.pkg)
        is Desktop.What.Item -> Things.chips(app, Workspace.KEY).filter { Desktop.id(it.thing?.id, it.id) == w.id }.forEach { Things.remove(app, Workspace.KEY, it.id) }
        else -> throw Desktop.No(Desktop.NOT_UNDERSTOOD, "Give an agent, an app or an item")
    } }

    override fun query(uri: Uri, projection: Array<out String>?, selection: String?, args: Array<out String>?, sort: String?): Cursor? = throw UnsupportedOperationException()
    override fun getType(uri: Uri): String? = if (uri.pathSegments.firstOrNull() == Desktop.FACE) "image/png" else null
    override fun insert(uri: Uri, values: ContentValues?): Uri? = throw UnsupportedOperationException()
    override fun delete(uri: Uri, selection: String?, args: Array<out String>?): Int = throw UnsupportedOperationException()
    override fun update(uri: Uri, values: ContentValues?, selection: String?, args: Array<out String>?): Int = throw UnsupportedOperationException()
}
