package com.bompotis.etesian.messaging.ai

import android.content.ContentProvider
import android.content.ContentValues
import android.content.Context
import android.database.Cursor
import android.net.Uri
import android.os.Bundle
import com.bompotis.etesian.messaging.access.Access
import com.bompotis.etesian.messaging.access.Capability
import com.bompotis.etesian.messaging.access.Kin
import com.bompotis.etesian.messaging.access.Place
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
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
    val METHODS = setOf(STATE, AGENTS, APPS, ADD, REMOVE, ASK)

    const val NOT_FOUND = -32601
    const val NOT_UNDERSTOOD = -32602
    const val FAILED = -32603
    /** The user does not let the desktop use the workspace. */
    const val NOT_ALLOWED = -32001
    /** The workspace is off. */
    const val OFF = -32002

    class No(val code: Int, message: String) : Exception(message)

    /** One thing that is put in or taken out: just one of these. */
    sealed interface What {
        data class Agent(val id: String) : What
        data class App(val pkg: String) : What
        data class Text(val text: String, val title: String) : What
        data class File(val uri: String) : What
        /** By the number [STATE] gives it. */
        data class Item(val id: String) : What
    }

    private val KEYS = listOf("agent", "app", "text", "uri", "item")
    fun what(o: JSONObject): What {
        val k = KEYS.filter { o.opt(it) is String && o.getString(it).isNotBlank() }.singleOrNull() ?: throw No(NOT_UNDERSTOOD, "Give one of " + KEYS.joinToString(", "))
        val v = o.getString(k)
        return when (k) { "agent" -> What.Agent(v); "app" -> What.App(v); "text" -> What.Text(v, o.optString("title")); "uri" -> What.File(v); else -> What.Item(v) }
    }

    /** A thing's chip as the desktop is told of it: a file being copied has no thing yet, and one that was refused never will. */
    fun id(thing: String?, chip: Long) = thing ?: "c$chip"
}

/**
 * The [Workspace] for the desktop, which fills it: what is in it, putting in, taking out and asking there. For that one app alone, looked at anew at
 * each call ([Kin.desktop]), and as far as the user lets it ([Capability.WORKSPACE]). What it puts in is the user's own drag, so nothing more is asked.
 * It is not told what the agents answer. A change is told to those who watch [Desktop.STATE] at this address.
 */
class WorkspaceProvider : ContentProvider() {
    override fun onCreate(): Boolean {
        val app = context?.applicationContext ?: context ?: return false
        Ai.init(app)
        val uri = Uri.parse("content://" + app.packageName + Desktop.AUTHORITY_SUFFIX + "/state")
        val tell = { runCatching { app.contentResolver.notifyChange(uri, null) }; Unit }
        Workspace.watch(tell)
        ChatEngine.onChange { chat -> if (chat == 0L) tell() else if (Workspace.of(app, chat)) state(app).let { if (it != last) { last = it; tell() } } }
        return true
    }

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
        if (method == Desktop.ADD || method == Desktop.ASK) Access.used(app, who, v)
        Access.told(app, who, v)?.let { out.putAll(it); return no(Desktop.NOT_ALLOWED, app.getString(R.string.access_told)) }
        if (method !in Desktop.METHODS) return no(Desktop.NOT_FOUND, "No such method: $method")
        val o = runCatching { JSONObject(arg.orEmpty().ifBlank { "{}" }) }.getOrElse { return no(Desktop.NOT_UNDERSTOOD, "Not JSON") }
        val id = android.os.Binder.clearCallingIdentity()
        return try { out.apply { putString(Features.RESULT, run(app, method, o).toString()) } }
            catch (e: Desktop.No) { no(e.code, e.message.orEmpty()) }
            catch (e: Exception) { android.util.Log.w("MessagingWorkspace", "$method: ${e.javaClass.simpleName}"); no(Desktop.FAILED, "It did not work") }
            finally { android.os.Binder.restoreCallingIdentity(id) }
    }

    private fun run(app: Context, method: String, o: JSONObject): JSONObject {
        val on = Workspace.on(app)
        if (method == Desktop.STATE) return if (on) now(app) else JSONObject().put("on", false).put("can_be_on", Workspace.can(app))
        if (!on) throw Desktop.No(Desktop.OFF, "The AI workspace is off")
        when (method) {
            Desktop.AGENTS -> return JSONObject().put("agents", agents(app, all = true))
            Desktop.APPS -> Workspace.now(app).apps.map { it.pkg }.let { there -> return JSONObject().put("apps", JSONArray(PhoneFeatures.offering(app).mapNotNull { PhoneFeatures.describe(app, it) }.map { json(it).put("in", it.pkg in there) })) }
            Desktop.ASK -> {
                val text = o.optString("text").trim()
                if (text.isEmpty() || text.length > Agents.MAX_TEXT) throw Desktop.No(Desktop.NOT_UNDERSTOOD, "There is nothing to ask, or too much")
                if (ChatEngine.send(app, Workspace.chat(app), text) == null) throw Desktop.No(Desktop.FAILED, "There is no agent in the workspace")
                ChatEngine.onWork?.invoke(Workspace.chat(app))
            }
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
            JSONObject().put("agent", a.id).put("name", there[a.id] ?: a.name).put("in", a.id in there).put("ready", b != null).apply { if (b != null) put("runs", Access.words(app).runs(Place.of(b))) }
        })
    }

    private fun item(c: Things.Chip) = JSONObject().put("item", Desktop.id(c.thing?.id, c.id)).put("name", c.name).put("size", c.size)
        .apply { c.thing?.let { put("kind", it.kind.id) }; if (c.busy) put("copying", true); c.why?.let { put("problem", it.name.lowercase()) } }

    private fun now(app: Context): JSONObject {
        val chat = Workspace.chat(app)
        return JSONObject().put("on", true).put("agents", agents(app, all = false)).put("apps", JSONArray(Workspace.now(app).apps.map { json(it).put("there", PhoneFeatures(app).stamp(it.pkg) != null) }))
            .put("items", JSONArray(Things.chips(app, Workspace.KEY).map { item(it) })).put("writing", ChatEngine.busy(chat)).put("asks", ChatEngine.pending(chat) != null)
    }

    // ---- in and out ----

    private fun add(app: Context, w: Desktop.What): JSONObject = when (w) {
        is Desktop.What.Agent -> {
            if (AgentStore.get(app, w.id) == null) throw Desktop.No(Desktop.FAILED, "There is no such agent")
            Workspace.chat(app).let { chat -> if (w.id !in ChatEngine.present(app, chat)) ChatEngine.joins(app, chat, w.id) }
            JSONObject()
        }
        is Desktop.What.App -> json(Workspace.add(app, w.pkg) ?: throw Desktop.No(Desktop.FAILED, "It offers agents nothing, does not answer, or there are too many apps in the workspace"))
        is Desktop.What.Text -> put(app, Things.Source(text = w.text, title = w.title))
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
        is Desktop.What.Agent -> ChatEngine.leaves(app, Workspace.chat(app), w.id)
        is Desktop.What.App -> Workspace.remove(app, w.pkg)
        is Desktop.What.Item -> Things.chips(app, Workspace.KEY).filter { Desktop.id(it.thing?.id, it.id) == w.id }.forEach { Things.remove(app, Workspace.KEY, it.id) }
        else -> throw Desktop.No(Desktop.NOT_UNDERSTOOD, "Give an agent, an app or an item")
    } }

    override fun query(uri: Uri, projection: Array<out String>?, selection: String?, args: Array<out String>?, sort: String?): Cursor? = throw UnsupportedOperationException()
    override fun getType(uri: Uri): String? = null
    override fun insert(uri: Uri, values: ContentValues?): Uri? = throw UnsupportedOperationException()
    override fun delete(uri: Uri, selection: String?, args: Array<out String>?): Int = throw UnsupportedOperationException()
    override fun update(uri: Uri, values: ContentValues?, selection: String?, args: Array<out String>?): Int = throw UnsupportedOperationException()
}
