package com.bompotis.etesian.messaging.ai

import android.content.ContentResolver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.ImageDecoder
import android.net.Uri
import android.os.CancellationSignal
import android.os.Handler
import android.os.Looper
import android.os.Process
import android.provider.OpenableColumns
import android.system.Os
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.InputStream
import java.util.concurrent.CopyOnWriteArraySet
import java.util.concurrent.ExecutionException
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import org.json.JSONArray
import org.json.JSONObject

/** It can't be given, and why; [name] and [size] when they were known before the rest. */
internal class Refused(val why: Why, val name: String = "", val size: Long = 0) : Exception()

/**
 * The user's [Thing]s for agents: Messaging's own copies, and the chips above a text field until they are sent. A copy is one file
 * with a random name in a folder that Android neither backs up nor moves to another phone. It is there as long as a message
 * after the last Clear, or a chip, names it ([sweep]).
 *
 * This is the one door for all that comes in, dropped, pasted, picked or shared. Nothing is kept of where it was: no address, no path.
 */
object Things {
    private const val FOLDER = "given"
    private const val DRAFTS = "drafts.json"
    private const val PDF = ".pdf"
    /** The longer side of a picture that is kept: more is made smaller again by the services. */
    private const val SIDE = 1568
    private const val MOST_PICTURE = 1_000_000
    private const val MOST_PIXELS = 200_000_000L
    /** Until an app has opened what it offers, and until all of it is here. */
    private const val OPEN_S = 30L
    private const val ALL_S = 60L

    /** One chip. [thing]: null while it is copied, and for what can't be given ([why]). [name] and [size]: as far as they are known. */
    class Chip internal constructor(val id: Long, val name: String, val size: Long = 0, val thing: Thing? = null, val why: Why? = null) {
        val busy get() = thing == null && why == null
    }

    private val main = Handler(Looper.getMainLooper())
    /** One after the other: what is large stays small in memory. */
    private val io = Executors.newSingleThreadExecutor { r -> Thread(r, "messaging-things") }
    /** Where another app may keep a thread for as long as it likes. */
    private val waits = Executors.newCachedThreadPool { r -> Thread(r, "messaging-things-in").apply { isDaemon = true } }
    private val sweeps = Executors.newSingleThreadExecutor { r -> Thread(r, "messaging-things-out").apply { isDaemon = true } }
    /** By conversation. */
    private val chips = HashMap<String, ArrayList<Chip>>()
    private var read = false
    private var next = 0L
    /** The files being written, and those of a message that is being saved. */
    private val held = HashSet<String>()
    private val watchers = CopyOnWriteArraySet<(String) -> Unit>()

    /** [f] is told, on the main thread, of a conversation whose chips changed. */
    fun watch(f: (String) -> Unit) { watchers += f }
    fun unwatch(f: (String) -> Unit) { watchers -= f }
    private fun tell(key: String) { main.post { watchers.forEach { it(key) } }; if (key == Workspace.KEY) Workspace.changed() }

    private fun folder(ctx: Context) = File(ctx.noBackupFilesDir, FOLDER)
    private fun file(ctx: Context, id: String, end: String = "") = File(folder(ctx), id.filter { it in '0'..'9' || it in 'a'..'f' } + end)

    // ---- chips ----

    @Synchronized private fun load(ctx: Context) {
        if (read) return
        read = true
        runCatching {
            val o = JSONObject(File(folder(ctx), DRAFTS).readText())
            o.keys().forEach { k -> chips[k] = Thing.all(o.getJSONArray(k)).filter { file(ctx, it.id).exists() }.mapTo(ArrayList()) { Chip(++next, it.name, it.size, it) } }
        }
    }

    @Synchronized private fun save(ctx: Context) {
        val o = JSONObject()
        chips.forEach { (k, l) -> l.mapNotNull { it.thing }.let { t -> if (t.isNotEmpty()) o.put(k, JSONArray(t.map { it.toJson() })) } }
        val f = File(folder(ctx).apply { mkdirs() }, DRAFTS); val new = File(f.path + ".new")
        if (o.length() == 0) f.delete() else { new.writeText(o.toString()); new.renameTo(f) }
    }

    @Synchronized fun chips(ctx: Context, key: String): List<Chip> { load(ctx); return chips[key].orEmpty().toList() }

    /** The chips above the text field of the conversation [chat], and of the one for agents beside the people of [talk] ([Talk.key]). */
    fun of(chat: Long) = "chat:$chat"
    fun beside(talk: String) = "beside:$talk"

    fun ready(ctx: Context, key: String): List<Thing> = chips(ctx, key).mapNotNull { it.thing }

    /**
     * What goes with the message that is sent there now: the chips are gone at once, so nothing goes twice. The files are kept until
     * [sent] is told whether there is a message with them; where there is none the chips come back. Without [pictures] these stay behind.
     */
    fun take(ctx: Context, key: String, pictures: Boolean = true): List<Thing> {
        val l = synchronized(this) { load(ctx); val l = chips.remove(key)?.mapNotNull { it.thing }?.filter { pictures || it.kind != Thing.Kind.PICTURE } ?: return emptyList(); l.forEach { held += it.id }; save(ctx); l }
        tell(key)
        return l
    }
    fun sent(ctx: Context, key: String, l: List<Thing>, yes: Boolean) {
        if (l.isEmpty()) return
        synchronized(this) { if (!yes) { chips.getOrPut(key) { ArrayList() }.addAll(0, l.map { Chip(++next, it.name, it.size, it) }); save(ctx) }; l.forEach { held -= it.id } }
        if (!yes) tell(key)
        sweep(ctx)
    }

    fun remove(ctx: Context, key: String, chip: Long) {
        synchronized(this) { load(ctx); chips[key]?.removeAll { it.id == chip }; save(ctx) }
        tell(key); sweep(ctx)
    }

    /** The chips of the conversation go: it is no more. */
    fun forget(ctx: Context, key: String) {
        synchronized(this) { load(ctx); if (chips.remove(key) == null) return; save(ctx) }
        tell(key); sweep(ctx)
    }

    /** The same for every conversation with people that is [gone]. */
    fun forget(ctx: Context, gone: (String) -> Boolean) = synchronized(this) { load(ctx); chips.keys.filter { it.startsWith("beside:") && gone(it.removePrefix("beside:")) } }.forEach { forget(ctx, it) }

    /** Something from outside: a file by its content address, or a text; [title]: what the text is called, where it has a name; [from], [app] and [note]: see [Thing]. */
    class Source(val uri: Uri? = null, val text: String = "", val title: String = "", val from: String = "", val app: String = "", val note: String = "")

    /**
     * Puts [all] above the text field of the conversation [key], each as a chip that is copied now. [over] is run on the main
     * thread when nothing is needed any more of who gave it, whatever came of it. In the [Workspace] what is there already is not added again.
     * Returns the numbers of the chips.
     */
    fun give(ctx: Context, key: String, all: List<Source>, over: () -> Unit = {}): List<Long> {
        val app = ctx.applicationContext
        val new = synchronized(this) {
            load(app)
            val l = chips.getOrPut(key) { ArrayList() }
            val free = ((if (key == Workspace.KEY) Workspace.MOST_THINGS else Thing.MOST_THINGS) - l.count { it.why == null }).coerceAtLeast(0)
            val c = all.take(free).map { s -> Chip(++next, if (s.uri == null) nameOf(app, s) else app.getString(R.string.ai_thing_copying)) to s }
            l += c.map { it.first }
            if (all.size > free) l += Chip(++next, app.resources.getQuantityString(R.plurals.ai_thing_more, all.size - free, all.size - free), why = Why.MANY)
            c
        }
        tell(key)
        io.execute {
            for ((c, s) in new) {
                val id = java.util.UUID.randomUUID().toString().filter { it != '-' }.take(12)
                synchronized(this) { held += id }
                var name = c.name; var size = 0L
                val r = try { Chip(c.id, "", 0, copy(app, key, id, s) { n, z -> name = n; size = z }) } catch (e: Refused) { Chip(c.id, e.name.ifEmpty { name }.also { name = it }, maxOf(size, e.size).also { size = it }, why = e.why) }
                    catch (e: Throwable) { android.util.Log.w("MessagingThings", "not copied: ${e.javaClass.simpleName}"); Chip(c.id, name, size, why = Why.GONE) }
                synchronized(this) {
                    // taken away meanwhile: the file goes with the next sweep
                    val l = chips[key]; val at = l?.indexOfFirst { it.id == c.id } ?: -1
                    val twin = if (key == Workspace.KEY && at >= 0) r.thing?.let { t -> l!!.indexOfFirst { o -> o.thing?.let { it.name == t.name && it.from == t.from && it.kind == t.kind && it.size == t.size && it.chars == t.chars && same(file(app, it.id), file(app, t.id)) } == true } } ?: -1 else -1
                    // what was said of it may be newer
                    if (twin >= 0) { l!![twin].let { o -> l[twin] = Chip(o.id, o.name, o.size, o.thing!!.copy(note = r.thing!!.note)) }; l.removeAt(at); runCatching { save(app) } }
                    else if (at >= 0) { l!![at] = r.thing?.let { Chip(c.id, it.name, it.size, it) } ?: Chip(c.id, if (s.uri != null && name == c.name) app.getString(R.string.ai_thing_file) else name, size, why = r.why); runCatching { save(app) } }
                    held -= id
                }
                tell(key)
            }
            sweep(app)
            main.post { over() }
        }
        return new.map { it.first.id }
    }

    private fun same(a: File, b: File) = runCatching { a.length() == b.length() && a.readBytes().contentEquals(b.readBytes()) }.getOrDefault(false)

    private fun nameOf(ctx: Context, s: Source): String = if (s.title.isNotBlank()) Thing.name(s.title.replace('/', ' ').replace('\\', ' '), ctx.getString(R.string.ai_thing_text)) else nameOf(ctx, s.text)
    private fun nameOf(ctx: Context, text: String): String = Thing.address(text)?.let { Thing.addressName(it) } ?: Thing.name(text.trim().take(200).replace('/', ' ').replace('\\', ' ').let { if (it.length > 40) it.take(39) + "…" else it }, ctx.getString(R.string.ai_thing_text))

    private fun copy(ctx: Context, key: String, id: String, s: Source, known: (String, Long) -> Unit): Thing {
        val dir = folder(ctx).apply { mkdirs() }
        if (dir.listFiles().orEmpty().sumOf { it.length() } > Thing.MOST_KEPT) throw Refused(Why.FULL)
        if (s.uri == null) {
            if (s.text.isBlank()) throw Refused(Why.EMPTY)
            if (s.text.length > Thing.MOST_CHARS) throw Refused(Why.BIG)
            val url = Thing.address(s.text); val t = url ?: s.text
            file(ctx, id).writeText(t)
            return Thing(id, nameOf(ctx, s), if (url != null) Thing.Kind.LINK else Thing.Kind.TEXT, "text/plain", t.toByteArray().size.toLong(), t.length, s.from, s.app, s.note)
        }
        val got = fetch(ctx, s.uri, id)
        val raw = got.file
        try {
            val used = ready(ctx, key).sumOf { it.size }
            known(got.name, raw.length())
            if (raw.length() == 0L) throw Refused(Why.EMPTY)
            if (used + raw.length() > if (key == Workspace.KEY) Workspace.MOST_BYTES else Thing.MOST_MESSAGE) throw Refused(Why.MANY)
            val kind = Thing.kind(got.mime, got.name, raw.inputStream().use { it.readNBytes(4096) }) ?: throw Refused(Why.KIND)
            val thing = Thing(id, got.name, kind, got.mime, raw.length())
            return when (kind) {
                Thing.Kind.PICTURE -> { file(ctx, id).writeBytes(small(ImageDecoder.createSource(raw), SIDE, MOST_PICTURE)); thing.copy(mime = "image/jpeg") }
                Thing.Kind.PDF -> {
                    val t = PdfText.read(ctx, raw)
                    file(ctx, id).writeText(t); raw.renameTo(file(ctx, id, PDF))
                    thing.copy(mime = "application/pdf", chars = t.length)
                }
                else -> {
                    if (raw.length() > Thing.MOST_TEXT) throw Refused(Why.BIG)
                    val t = Thing.text(raw.readBytes(), ctx.resources.configuration.locales.let { l -> (0 until l.size()).map { l[it].language } }) ?: throw Refused(Why.KIND)
                    if (t.isBlank()) throw Refused(Why.EMPTY)
                    if (t.length > Thing.MOST_CHARS) throw Refused(Why.BIG)
                    file(ctx, id).writeText(t); thing.copy(mime = "text/plain", chars = t.length)
                }
            }
        } finally { raw.delete() }
    }

    private class Got(val file: File, val name: String, val mime: String)

    /** The file at [uri] as it is, with the name and the kind that its app gives it. An app that takes too long is not waited for. */
    private fun fetch(ctx: Context, uri: Uri, id: String): Got {
        if (uri.scheme != ContentResolver.SCHEME_CONTENT) throw Refused(Why.GONE)
        // no other app may have us read our own
        ctx.packageManager.resolveContentProvider(uri.authority.orEmpty().substringAfterLast('@'), 0)?.let { if (it.applicationInfo.uid == Process.myUid()) throw Refused(Why.GONE)
            // what this app may read by a permission of its own (texts, contacts), and was not given, no other app may point it to
            val needs = it.readPermission
            if (needs != null && ctx.checkSelfPermission(needs) == PackageManager.PERMISSION_GRANTED && ctx.checkUriPermission(uri, Process.myPid(), Process.myUid(), Intent.FLAG_GRANT_READ_URI_PERMISSION) != PackageManager.PERMISSION_GRANTED) throw Refused(Why.GONE)
        }
        val stop = CancellationSignal()
        val end = System.nanoTime() + TimeUnit.SECONDS.toNanos(ALL_S)
        val left = java.util.concurrent.atomic.AtomicBoolean()
        fun <T> wait(s: Long, f: () -> T): T {
            val job = waits.submit(java.util.concurrent.Callable { f() })
            try { return job.get(s, TimeUnit.SECONDS) } catch (e: TimeoutException) { stop.cancel(); job.cancel(true); throw Refused(Why.GONE) } catch (e: ExecutionException) { throw e.cause ?: e }
        }
        val raw = file(ctx, id, ".raw")
        // unstable: when the other app dies, this one does not
        val c = ctx.contentResolver.acquireUnstableContentProviderClient(uri) ?: throw Refused(Why.GONE)
        try {
            var name = ""; var mime = ""; var size = -1L
            val fd = wait(OPEN_S) {
                mime = runCatching { c.getType(uri) }.getOrNull().orEmpty()
                runCatching { c.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE), null, null, null, stop)?.use { q ->
                    if (q.moveToFirst()) { q.getColumnIndex(OpenableColumns.DISPLAY_NAME).let { if (it >= 0) name = q.getString(it).orEmpty() }; q.getColumnIndex(OpenableColumns.SIZE).let { if (it >= 0 && !q.isNull(it)) size = q.getLong(it) } }
                } }
                if (mime.startsWith("vnd.android.document") || mime.startsWith("audio/") || mime.startsWith("video/") && !name.endsWith(".ts", true)) null
                else c.openTypedAssetFile(uri, "*/*", null, stop).also { if (left.get()) it?.close() } ?: throw Refused(Why.GONE)
            }
            name = Thing.name(name, ctx.getString(if (mime.startsWith("image/")) R.string.ai_thing_picture else R.string.ai_thing_file))
            if (fd == null) throw Refused(Why.KIND, name, size)
            fd.use { a ->
                val at = runCatching { Os.readlink("/proc/self/fd/${a.parcelFileDescriptor.fd}") }.getOrDefault("")
                if (listOf(ctx.dataDir, ctx.createDeviceProtectedStorageContext().dataDir).any { at.startsWith(it.canonicalPath + "/") }) throw Refused(Why.GONE)
                if (size > Thing.MOST) throw Refused(Why.BIG, name, size)
                try {
                    wait(TimeUnit.NANOSECONDS.toSeconds(end - System.nanoTime()).coerceAtLeast(1)) { a.createInputStream().use { i -> raw.outputStream().use { o -> pour(i, o, Thing.MOST) { left.get() } } } }
                } catch (e: Refused) { throw Refused(e.why, name, size) } catch (e: java.io.IOException) { throw Refused(Why.GONE, name, size) }
                // where the other app ended meanwhile, the end of what came is not the end of the file
                val dead = wait(OPEN_S) { try { c.getType(uri); false } catch (e: android.os.DeadObjectException) { true } catch (e: Exception) { false } }
                if (dead || raw.length() < size) throw Refused(Why.GONE, name, size)
            }
            return Got(raw, name, mime)
        } catch (e: Throwable) { raw.delete(); throw e } finally { left.set(true); c.close() }
    }

    private fun pour(i: InputStream, o: java.io.OutputStream, most: Long, stop: () -> Boolean) {
        val buf = ByteArray(64 * 1024); var n = 0L
        while (true) {
            val r = i.read(buf)
            if (r < 0) return
            n += r
            if (n > most) throw Refused(Why.BIG)
            if (stop()) return
            o.write(buf, 0, r)
        }
    }

    // ---- pictures ----

    /** The picture as a JPEG of at most [bytes]: its pixels, the way it is held, on white, and nothing else that stood in the file. */
    private fun small(src: ImageDecoder.Source, side: Int, bytes: Int): ByteArray {
        var bmp = try { ImageDecoder.decodeBitmap(src) { d, info, _ ->
            d.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
            if (info.size.width.toLong() * info.size.height > MOST_PIXELS) throw Refused(Why.BIG)
            val k = side.toFloat() / maxOf(info.size.width, info.size.height)
            if (k < 1) d.setTargetSize((info.size.width * k).toInt().coerceAtLeast(1), (info.size.height * k).toInt().coerceAtLeast(1))
        } } catch (e: java.io.IOException) { throw Refused(Why.BROKEN) }
        if (bmp.hasAlpha()) bmp = Bitmap.createBitmap(bmp.width, bmp.height, Bitmap.Config.ARGB_8888).also { w -> android.graphics.Canvas(w).apply { drawColor(android.graphics.Color.WHITE); drawBitmap(bmp, 0f, 0f, null) } }
        var q = 85
        while (true) {
            val out = ByteArrayOutputStream(); bmp.compress(Bitmap.CompressFormat.JPEG, q, out)
            if (out.size() <= bytes || maxOf(bmp.width, bmp.height) < 200) return out.toByteArray()
            if (q > 65) q -= 20 else bmp = Bitmap.createScaledBitmap(bmp, (bmp.width * 3 / 4).coerceAtLeast(1), (bmp.height * 3 / 4).coerceAtLeast(1), true)
        }
    }

    // ---- for the agents, and for the user to look at ----

    /** What it says; null when it is not kept any more. */
    fun text(ctx: Context, t: Thing): String? = if (t.kind == Thing.Kind.PICTURE) null else runCatching { file(ctx, t.id).readText() }.getOrNull()

    /** The picture for a service that takes at most [bytes]; null when it is not kept any more. */
    fun picture(ctx: Context, t: Thing, bytes: Int): Picture? = file(ctx, t.id).takeIf { t.kind == Thing.Kind.PICTURE && it.exists() }?.let { f -> Picture(t.id, "image/jpeg") {
        runCatching { if (f.length() <= bytes) f.readBytes() else small(ImageDecoder.createSource(f), 1024, bytes) }.getOrNull() } }

    fun there(ctx: Context, t: Thing) = file(ctx, t.id).exists()

    /** Its file for another app to show: for a PDF the PDF itself. */
    internal fun shown(ctx: Context, id: String): File? = listOf(file(ctx, id, PDF), file(ctx, id)).firstOrNull { it.isFile }

    /** The small picture of [t] for a chip; not on the main thread. */
    fun tile(ctx: Context, t: Thing, px: Int): Bitmap? = if (t.kind != Thing.Kind.PICTURE) null else runCatching { ImageDecoder.decodeBitmap(ImageDecoder.createSource(file(ctx, t.id))) { d, info, _ ->
        d.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
        val k = px.toFloat() / minOf(info.size.width, info.size.height); val w = (info.size.width * k).toInt().coerceAtLeast(px); val h = (info.size.height * k).toInt().coerceAtLeast(px)
        d.setTargetSize(w, h); d.crop = android.graphics.Rect((w - px) / 2, (h - px) / 2, (w - px) / 2 + px, (h - px) / 2 + px)
    } }.getOrNull()

    // ---- what goes ----

    /** Every file goes that no chip and no message names that an agent still knows of. */
    fun sweep(ctx: Context) {
        val app = ctx.applicationContext
        sweeps.execute { runCatching {
            // the files first, then the chips, then the messages: a thing only ever goes on in this order
            val files = folder(app).listFiles().orEmpty().filter { it.name != DRAFTS }
            val keep = HashSet<String>()
            synchronized(this) { load(app); chips.values.forEach { l -> l.forEach { c -> c.thing?.let { keep += it.id } } }; keep += held }
            if (files.isEmpty()) return@execute
            ChatStore.of(app).gave(0).forEach { m -> ToolJson.things(m.message).forEach { keep += it.id } }
            files.filter { it.name.substringBefore('.') !in keep }.forEach { it.delete() }
        }.onFailure { android.util.Log.w("MessagingThings", "not swept: ${it.javaClass.simpleName}") } }
    }
}
