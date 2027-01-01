package com.bompotis.etesian.messaging.ai

import android.content.Context
import com.bompotis.etesian.messaging.access.Access
import com.bompotis.etesian.messaging.access.Place
import com.bompotis.etesian.messaging.access.AgentSubject
import java.io.File
import java.io.FileOutputStream

/**
 * The user's agents, as every part of Messaging gets them. Reading them first brings over what is still there from
 * before there were any ([Moving]); so not on the main thread where it can be helped.
 */
object AgentStore {
    private const val PHOTOS = "agents"
    /** The longer side of a photo that is kept. */
    private const val PHOTO_PX = 512

    @Volatile private var after: (() -> Unit)? = null
    /** [f] is told when agents came, changed or went. */
    fun onChange(f: () -> Unit) { after = f }

    /** Whether everything is moved over: false while the rules cannot be read. */
    @Synchronized fun sync(ctx: Context): Boolean {
        val app = ctx.applicationContext
        Access.init(app)
        val config = Ai.config(app)
        return runCatching {
            Moving(Access.gate, ChatStore.of(app)).run(config.backends(), config.defaultId() ?: config.default()?.id, app.getString(R.string.ai_agent_nameless)) { b, m ->
                if (b.preset.style == ApiStyle.ON_DEVICE) LocalCatalogue.of(m)?.name ?: m else CloudCompanion.modelName(b, m)
            }
        }.onFailure { android.util.Log.w("MessagingAgents", "not moved over: ${it.message}") }.getOrDefault(false)
    }

    fun all(ctx: Context): List<Agent> { sync(ctx); return ChatStore.of(ctx).agents() }
    fun get(ctx: Context, id: String?): Agent? = all(ctx).firstOrNull { it.id == id }

    /** The agent for questions that name none: the one the user chose, else one that can answer. */
    fun main(ctx: Context): Agent? {
        val all = all(ctx); val id = ChatStore.of(ctx).main()
        return all.firstOrNull { it.id == id } ?: all.firstOrNull { on(ctx, it) != null }
    }

    /** The service [a] runs on, ready for its requests but for the key; null when it has none, or it is gone. */
    fun on(ctx: Context, a: Agent): Backend? = Ai.config(ctx).backend(a.service)?.let { a.on(it) }

    /** As [on], and null too when its service is a Cloud Companion that is not set up: nothing to offer. Never on the main thread. */
    fun offered(ctx: Context, a: Agent): Backend? = on(ctx, a)?.takeIf { b -> CloudCompanion.offered(ctx, b) { Ai.config(ctx).key(b.id) } }

    /**
     * The agent an app means with a [backend] (an agent's id, or a service's) and a [model]: the one that has just that
     * model. An agent has one model and what it may do is for that one, so it is never made to use another.
     */
    fun find(ctx: Context, backend: String?, model: String?): Agent? {
        val all = all(ctx)
        val named = all.firstOrNull { it.id == backend } ?: all.firstOrNull { it.service == backend } ?: return main(ctx)
        if (model.isNullOrEmpty() || on(ctx, named)?.model == model) return named
        return all.firstOrNull { it.service == named.service && on(ctx, it)?.model == model } ?: named
    }

    fun save(ctx: Context, a: Agent) {
        val old = ChatStore.of(ctx).agents().firstOrNull { it.id == a.id }
        ChatStore.of(ctx).save(a)
        if (old != null && old.photo != a.photo) photoFile(ctx, old)?.delete()
        changed()
    }

    fun setMain(ctx: Context, id: String) { ChatStore.of(ctx).setMain(id); changed() }

    /** The agent, its conversations, its photo and what it was allowed. In groups its messages stay, with its name and photo. */
    fun remove(ctx: Context, id: String) {
        val store = ChatStore.of(ctx)
        store.with(id, groups = false).forEach { ChatEngine.halt(it); Things.forget(ctx, Things.of(it)) }
        store.with(id, groups = true).forEach { ChatEngine.leaves(ctx, it, id) }
        store.remove(id)
        Access.gate.forget { key, _ -> key == AgentSubject.PREFIX + id }
        Beside.left(ctx)
        Workspace.agents(ctx)
        tidy(ctx)
        changed()
    }

    /** Photos that nothing shows any more go, and what the user gave that no message brings. */
    internal fun tidy(ctx: Context) {
        Things.sweep(ctx)
        val store = ChatStore.of(ctx)
        val used = store.agents().map { it.photo }.toSet() + store.photos()
        // one that was just chosen is saved a moment later
        File(ctx.filesDir, PHOTOS).listFiles()?.filter { it.name !in used && System.currentTimeMillis() - it.lastModified() > 60_000 }?.forEach { it.delete() }
    }

    /** Something the agents run on changed. */
    fun touched() = changed()

    private fun changed() { after?.invoke(); ChatEngine.listChanged() }

    /** Whether [b] runs somewhere else than [a] does now: then all that [a] was allowed is asked about again. */
    fun moves(a: Backend?, b: Backend): Boolean = a != null && Place.stamp(a) != Place.stamp(b)

    // ---- photos ----

    fun photoFile(ctx: Context, a: Agent): File? = photoFile(ctx, a.photo)
    fun photoFile(ctx: Context, photo: String): File? = photo.takeIf { it.isNotEmpty() }?.let { File(File(ctx.filesDir, PHOTOS), File(it).name) }

    /** Keeps a copy of the picture at [uri], made small, for [a]; false when it is no picture. */
    fun setPhoto(ctx: Context, a: Agent, uri: android.net.Uri): Boolean = runCatching {
        val src = android.graphics.ImageDecoder.createSource(ctx.contentResolver, uri)
        val bmp = android.graphics.ImageDecoder.decodeBitmap(src) { d, info, _ ->
            d.allocator = android.graphics.ImageDecoder.ALLOCATOR_SOFTWARE
            val side = minOf(info.size.width, info.size.height)
            val scale = (PHOTO_PX.toFloat() / side).coerceAtMost(1f)
            val w = (info.size.width * scale).toInt().coerceAtLeast(1); val h = (info.size.height * scale).toInt().coerceAtLeast(1)
            d.setTargetSize(w, h)
            // a tile is square: the middle of the picture
            minOf(w, h).let { s -> d.crop = android.graphics.Rect((w - s) / 2, (h - s) / 2, (w - s) / 2 + s, (h - s) / 2 + s) }
        }
        val dir = File(ctx.filesDir, PHOTOS).apply { mkdirs() }
        // a new name each time, so that no list shows the old one
        val name = "${a.id.filter { it.isLetterOrDigit() || it == '-' }}-${System.currentTimeMillis()}.jpg"
        FileOutputStream(File(dir, name)).use { bmp.compress(android.graphics.Bitmap.CompressFormat.JPEG, 88, it) }
        save(ctx, a.copy(photo = name))
        true
    }.getOrDefault(false)
}
