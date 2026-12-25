package com.bompotis.etesian.messaging.ai

import android.content.Context
import android.content.Intent
import android.os.Handler
import android.os.Looper
import android.widget.Toast
import com.bompotis.etesian.messaging.access.Access
import com.bompotis.etesian.messaging.access.AppSubject
import com.bompotis.etesian.messaging.access.Capability
import com.bompotis.etesian.messaging.access.Reply
import com.bompotis.etesian.messaging.access.Rule
import com.bompotis.etesian.messaging.access.ToolGuard
import com.bompotis.etesian.messaging.access.subject
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CopyOnWriteArraySet
import java.util.concurrent.Executors

/**
 * The turns of the conversations with agents, for every screen that shows them (Messaging's conversation screen and its list) and for other
 * apps through [AgentsProvider]. A turn runs here, not in a screen, so it carries on while the screen changes and every screen
 * watching the chat sees the same answer stream in, the same tool steps and the same question.
 *
 * Everything a [Watcher] hears comes on the main thread; [onChange] hears every change on any thread.
 */
object ChatEngine {

    /**
     * What a chat asks before a tool runs: what the model wants, where it goes, and whether "Always for this agent" is
     * offered. [message]: the whole text that would be sent to somebody; empty when it is no message.
     */
    class Ask(val title: String, val detail: String, val always: Boolean, val message: String = "")

    /** What a screen showing chats is told. */
    interface Watcher {
        /** A message was saved (the user's, a new answer, a tool step). */
        fun added(st: Stored) {}
        /** A message's text (streaming) or its tool calls changed. */
        fun changed(chat: Long, id: Long, text: String, extra: String?) {}
        fun removed(chat: Long, id: Long) {}
        /** The model remembers less: a summary, or nothing, stands for the older part; or all messages are gone ([ChatStore.points]). */
        fun points(chat: Long) {}
        /** The chat's turn started or ended, its status line or its question changed. */
        fun state(chat: Long) {}
    }

    private class Turn(val call: Call) {
        @Volatile var status = ""
        @Volatile var pending: Pair<Ask, CompletableFuture<Reply>>? = null
        /** The answer being written: its message id and text so far (saved to the store only now and then). */
        @Volatile var replyId = 0L
        val answer = StringBuilder()
        /** What waits for the turn to end. */
        @Volatile var then: (() -> Unit)? = null
    }

    /** The model has no room left, and the user does not want older parts summed up by themselves. */
    private class Full(why: String) : AiException(why)

    private val main = Handler(Looper.getMainLooper())
    private val io = Executors.newCachedThreadPool()
    private val turns = ConcurrentHashMap<Long, Turn>()
    /** What the last turn of a chat left to say (an error, Stopped, tools dropped), until the next one. */
    private val lastStatus = ConcurrentHashMap<Long, String>()
    /** The chats whose last message waits: there was no room for it ([full]). */
    private val waiting = ConcurrentHashMap.newKeySet<Long>()
    private val watchers = CopyOnWriteArraySet<Watcher>()
    /** Told (any thread) when a chat changes, with the chat (0: the list itself, a chat added or deleted). */
    private val changes = CopyOnWriteArraySet<(Long) -> Unit>()

    fun watch(w: Watcher) { watchers += w }
    fun unwatch(w: Watcher) { watchers -= w }
    fun onChange(f: (Long) -> Unit) { changes += f }
    /** The list itself changed. */
    internal fun listChanged() = tell(0) { }
    /** Told (any thread) when a turn ended with an answer, and when one waits for the user's yes. */
    @Volatile var onNews: ((chat: Long, asks: Boolean) -> Unit)? = null

    private fun tell(chat: Long, f: (Watcher) -> Unit) {
        changes.forEach { runCatching { it(chat) } }
        main.post { watchers.forEach(f) }
    }

    fun busy(chat: Long) = turns.containsKey(chat)
    /** Whether any answer is being written, and does not wait for the user. */
    fun working() = turns.values.any { it.pending?.second?.isDone != false }
    /** Whether the last message was not answered because the model has no room for more: [compact] or [clear] goes on with it. */
    fun full(chat: Long) = chat in waiting
    fun status(chat: Long): String = turns[chat]?.status?.takeIf { it.isNotEmpty() } ?: lastStatus[chat].orEmpty()
    /** The question a tool waits for; null when none waits. */
    fun pending(chat: Long): Ask? = turns[chat]?.pending?.takeIf { !it.second.isDone }?.first
    /** The text of an answer still being written (the store has it only every second or so). */
    fun live(id: Long): String? = turns.values.firstOrNull { it.replyId == id }?.let { t -> synchronized(t.answer) { t.answer.toString() } }

    fun answer(chat: Long, reply: Reply) {
        val t = turns[chat] ?: return
        t.pending?.second?.complete(reply)
        t.pending = null
        tell(chat) { it.state(chat) }
    }

    fun stop(chat: Long) {
        val t = turns[chat] ?: return
        t.call.cancel()
        t.pending?.second?.complete(Reply.NO)
    }

    /**
     * Sends [text] to [chat] and has its agent answer. 0: a chat that [origin], an app, begins with [agent] (else the
     * user's main one; [model]: see [AgentStore.find]); the app's rules hold in that chat from then on.
     * The chat and the message are saved before this returns; the answer comes on a worker. Returns the chat, or null
     * when there is nothing to send, no agent that could answer, or the chat is still answering or only there to be read.
     */
    fun send(ctx: Context, chat: Long, text: String, agent: String? = null, model: String? = null, origin: AppSubject? = null): Long? {
        val app = ctx.applicationContext
        Ai.init(app)
        val prompt = text.trim()
        if (prompt.isEmpty() || (chat > 0 && busy(chat))) return null
        val store = ChatStore.of(app)
        val existing = if (chat > 0) store.chat(chat)?.takeIf { it.kind != Chat.EARLIER } ?: return null else null
        val a = (if (existing != null) AgentStore.get(app, existing.agent) else AgentStore.find(app, agent, model)) ?: return null
        val b = AgentStore.on(app, a) ?: return null
        val id = existing?.id ?: store.create(prompt, a, b.model, origin = origin?.toJson().orEmpty())
        val turn = Turn(Call())
        if (turns.putIfAbsent(id, turn) != null) return null
        lastStatus.remove(id); waiting.remove(id)
        val by = if (existing == null) origin else Access.origin(app, existing.origin)
        val sender = if (existing == null && origin != null) origin.key else Who.USER
        val said = Message(Message.USER, prompt)
        val userId = store.add(id, said, sender)
        tell(id) { it.added(Stored(userId, id, said, System.currentTimeMillis(), sender)); it.state(id) }
        io.execute { run(app, id, a, b, turn, by) }
        return id
    }

    /**
     * Sums up all but the last exchange now, for the model only; when a message waited for room ([full]) it is
     * answered then. False when the chat is busy or its agent has no service.
     */
    fun compact(ctx: Context, chat: Long): Boolean {
        val app = ctx.applicationContext
        Ai.init(app)
        val c = ChatStore.of(app).chat(chat)?.takeIf { it.kind != Chat.EARLIER } ?: return false
        val a = AgentStore.get(app, c.agent) ?: return false
        val b = AgentStore.on(app, a) ?: return false
        val turn = Turn(Call())
        if (turns.putIfAbsent(chat, turn) != null) return false
        val waited = waiting.remove(chat)
        lastStatus.remove(chat)
        turn.status = app.getString(R.string.ai_compacting)
        tell(chat) { it.state(chat) }
        io.execute { run(app, chat, a, b, turn, Access.origin(app, c.origin), compact = true, answer = waited) }
        return true
    }

    /**
     * The agent forgets everything up to now ([messages]: and all of it is deleted). A turn that runs is stopped first.
     * A message that waited for room stays, and is answered.
     */
    fun clear(ctx: Context, chat: Long, messages: Boolean) {
        val app = ctx.applicationContext
        val running = turns[chat]
        if (running != null) {
            running.then = { clear(app, chat, messages) }
            stop(chat)
            // it ended in between
            if (turns[chat] !== running) running.then?.let { running.then = null; it() }
            return
        }
        val store = ChatStore.of(app)
        val c = store.chat(chat)?.takeIf { it.kind != Chat.EARLIER } ?: return
        val waited = waiting.remove(chat) && !messages
        lastStatus.remove(chat)
        if (messages) store.empty(chat)
        else {
            val all = store.messages(chat)
            val upto = if (waited) all.lastOrNull { it.message.role == Message.USER }?.let { u -> all.lastOrNull { it.id < u.id }?.id } else all.lastOrNull()?.id
            if (upto != null && upto > (store.points(chat).lastOrNull { it.kind == Point.CLEAR }?.upto ?: 0)) store.add(Point(0, chat, upto, Point.CLEAR))
        }
        // a model on the phone holds what was said in its memory
        Local.release()
        tell(chat) { it.points(chat); it.state(chat) }
        if (!waited) return
        val a = AgentStore.get(app, c.agent) ?: return
        val b = AgentStore.on(app, a) ?: return
        val turn = Turn(Call())
        if (turns.putIfAbsent(chat, turn) == null) io.execute { run(app, chat, a, b, turn, Access.origin(app, c.origin)) }
    }

    /** One turn: the agent answers what stands last. [compact]: the older part is summed up first, or, without [answer], that is all. */
    private fun run(app: Context, chat: Long, a: Agent, service: Backend, turn: Turn, origin: AppSubject?, compact: Boolean = false, answer: Boolean = true) {
        val store = ChatStore.of(app)
        val b = Ai.config(app).withKey(service)
        val c = turn.call
        val notes = CopyOnWriteArrayList<String>()
        var savedAt = 0L
        var toldAt = 0L
        fun newReply() {
            synchronized(turn.answer) { turn.answer.setLength(0) }
            val rid = store.add(chat, Message(Message.ASSISTANT, ""), Who.agent(a.id))
            turn.replyId = rid
            tell(chat) { it.added(Stored(rid, chat, Message(Message.ASSISTANT, ""), System.currentTimeMillis(), Who.agent(a.id))) }
        }
        if (answer && runCatching { newReply() }.isFailure) { turns.remove(chat); return } // deleted this moment
        val who = b.subject()
        val mcp = McpToolbox(if (b.tools && Access.gate.rule(who, Capability.MCP) != Rule.DENY) Ai.config(app).mcpReady() else emptyList())
        c.alsoCancel += { mcp.cancel() }
        val phone = PhoneTools(app, start = { i ->
            main.post {
                runCatching { app.startActivity(Intent(i).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }
                    .onFailure { Toast.makeText(app, app.getString(R.string.ai_tool_no_app), Toast.LENGTH_SHORT).show() }
            }
        }, messages = Ai.messages, phoneSearch = Ai.phone, outbox = Ai.outbox)
        val toolbox = Toolboxes(listOf(phone, mcp))
        fun ask(ask: Ask): Reply {
            val f = CompletableFuture<Reply>()
            c.alsoCancel += { f.complete(Reply.NO) }
            if (c.cancelled) return Reply.NO
            turn.pending = ask to f
            tell(chat) { it.state(chat) }
            onNews?.invoke(chat, true)
            val reply = runCatching { f.get() }.getOrDefault(Reply.NO)
            if (turn.pending?.second === f) turn.pending = null
            tell(chat) { it.state(chat) }
            return reply
        }
        val guard = ToolGuard(Access.gate, who, origin, { Ai.messages?.kinds() ?: setOf(Capability.TEXTS) },
            ask = { q -> ask(Access.words(app).ask(q, b, origin, toolbox.recipient(q.call), toolbox.describe(q.call))) },
            within = { id, p -> Ai.messages?.within(id, p) == true },
            used = { caps, yes -> Access.history.add(who, a.name, caps, yes) },
            person = { toolbox.person(it) }, among = { to, p -> Ai.outbox?.within(to, p) == true }, sends = Access.sends)

        // ---- room ----
        fun given() = Memory.given(store.messages(chat), store.points(chat))
        /** Sums up what is older than about [keep] tokens. False when there is less than [least] of it; throws when no summary comes of it. */
        fun shorten(keep: Int, room: Int, least: Int = 0): Boolean {
            val g = given()
            val at = Memory.cut(g.messages, keep)
            if (at == 0 || g.messages.take(at).sumOf { Memory.tokens(it.message) } < least) return false
            turn.status = app.getString(R.string.ai_compacting); tell(chat) { it.state(chat) }
            try {
                val all = Memory.Given(g.summary, g.messages.take(at)).all()
                val may = guard.outgoing(all)
                val text = Memory.sum(may, room) { Client.chat(b.copy(systemPrompt = Memory.INSTRUCTION, tools = false), it, b.model, c) }
                if (c.cancelled) return false
                store.add(Point(0, chat, g.messages[at - 1].id, Point.COMPACT, text, ToolJson.summary(all, may, who.destination)))
            } finally { turn.status = "" }
            tell(chat) { it.points(chat); it.state(chat) }
            return true
        }
        fun failed(e: AiException) { if (!c.cancelled) notes += app.getString(R.string.ai_compact_failed, e.message.orEmpty()) }
        var tried = compact
        fun fit(messages: List<Message>, tools: List<ToolSpec>, refused: AiException?): List<Message>? {
            if (refused != null) {
                // some of the answer may be there already
                synchronized(turn.answer) { turn.answer.setLength(0) }
                store.setContent(turn.replyId, "")
                val old = Memory.cut(given().messages, 0) > 0
                if (!a.compact && old && !compact) throw Full(refused.message.orEmpty())
                val shorter = old && try { shorten(0, Rooms.ask(b, c) ?: Rooms.careful(b)) } catch (e: AiException) { failed(e); false }
                val now = (if (shorter) given().all() else messages).let { Memory.shorter(it) }
                return now.takeIf { it != messages }
            }
            val size = Memory.tokens(b.systemPrompt, messages, tools)
            val careful = Rooms.careful(b)
            if (size <= Memory.limit(careful)) return null
            val room = Rooms.ask(b, c)
            // what is left for the answer
            val most = room?.let { it - minOf(Requests.MAX_TOKENS, it / 6) }
            val limit = Memory.limit(room ?: careful)
            if (size <= limit) return null
            if (!a.compact && !compact) {
                if (most != null && size > most && !tried && Memory.cut(given().messages, 0) > 0) throw Full("")
            } else if (!tried) {
                tried = true
                // with little that is older, each message would sum up the one before
                val least = if (size > (most ?: (careful * 9 / 10))) 0 else limit / 5
                try { if (shorten(limit / 4, room ?: careful, least)) return given().all() } catch (e: AiException) { failed(e) }
            }
            return if (most != null && size > most) Memory.shorter(messages).takeIf { it != messages } else null
        }

        val loop = ToolLoop(b, b.model, toolbox, c, object : ToolLoop.Listener {
            override fun text(piece: String) {
                val now = synchronized(turn.answer) { turn.answer.append(piece); turn.answer.toString() }
                val rid = turn.replyId
                val t = System.currentTimeMillis()
                if (t - savedAt > 1000) { store.setContent(rid, now); savedAt = t }
                if (t - toldAt < 80) return
                toldAt = t
                tell(chat) { it.changed(chat, rid, now, null) }
            }
            override fun answered(text: String, calls: List<ToolCall>) {
                val rid = turn.replyId; val extra = written(ToolJson.calls(calls))
                if (text.isEmpty() && calls.isEmpty()) { store.deleteMessage(rid); tell(chat) { it.removed(chat, rid) }; return }
                store.setContent(rid, text); store.setExtra(rid, extra)
                tell(chat) { it.changed(chat, rid, text, extra) }
            }
            override fun written(extra: String) = ToolJson.by(extra, who.destination)
            override fun running(call: ToolCall, line: String) { turn.status = "$line…"; tell(chat) { it.state(chat) } }
            override fun result(call: ToolCall, line: String, result: ToolResult): Message {
                val tm = ToolJson.result(call, result, line, who.destination)
                val tid = store.add(chat, tm, Who.agent(a.id))
                turn.status = ""
                tell(chat) { it.added(Stored(tid, chat, tm, System.currentTimeMillis(), Who.agent(a.id))); it.state(chat) }
                return tm
            }
            override fun nextAnswer() = newReply()
            override fun toolsDropped() { notes += app.getString(R.string.ai_tools_dropped) }
        }, guard, fit = ::fit)
        var summed = !compact
        val result = runCatching {
            if (compact) {
                val done = shorten(0, Rooms.ask(b, c) ?: Rooms.careful(b))
                if (!done && !c.cancelled && !answer) notes += app.getString(R.string.ai_compact_nothing)
                summed = true
            }
            if (answer && !c.cancelled) loop.run(given().all())
        }
        runCatching { toolbox.close() }
        if (guard.withheld) notes += app.getString(R.string.access_withheld)
        mcp.failures.forEach { notes += app.getString(R.string.ai_mcp_failed, it) }
        // what was streamed before a failure or Stop stays; an empty answer goes
        val full = result.exceptionOrNull() is Full || (answer && !summed)
        val left = synchronized(turn.answer) { turn.answer.toString() }
        val lastId = turn.replyId
        val keep = store.messages(chat).firstOrNull { it.id == lastId }
        var gone = false
        if (keep != null && left.isEmpty() && keep.message.extra.isEmpty() && keep.message.content.isEmpty()) { store.deleteMessage(lastId); gone = true }
        else if (keep != null && left.isNotEmpty()) {
            if (keep.message.content.isEmpty()) store.setContent(lastId, left)
            if (keep.message.extra.isEmpty()) store.setExtra(lastId, ToolJson.by("", who.destination))
        }
        val said = (listOfNotNull(if (!summed && result.isFailure) app.getString(R.string.ai_compact_failed, result.exceptionOrNull()?.message.orEmpty())
            else if (full) app.getString(R.string.ai_full, a.name) else result.exceptionOrNull()?.message ?: if (c.cancelled) app.getString(R.string.ai_stopped) else null) + notes)
            .joinToString("\n")
        if (said.isNotEmpty()) lastStatus[chat] = said
        turn.pending?.second?.complete(Reply.NO)
        if (full) waiting += chat
        turns.remove(chat)
        tell(chat) {
            if (gone) it.removed(chat, lastId) else if (left.isNotEmpty()) it.changed(chat, lastId, left, null)
            it.state(chat)
        }
        if (answer && !c.cancelled) onNews?.invoke(chat, false)
        turn.then?.let { turn.then = null; it() }
    }

    /**
     * A chat made from a question already answered elsewhere (another app's one-shot answer, [AgentsProvider]): saved as
     * it is, nothing is sent. Returns the chat, or null when there is no agent or nothing to save.
     */
    fun create(ctx: Context, question: String, answer: String, agent: String? = null, model: String? = null,
               origin: AppSubject? = null): Long? {
        val app = ctx.applicationContext
        val q = question.trim()
        if (q.isEmpty() || answer.isBlank()) return null
        val a = AgentStore.find(app, agent, model) ?: return null
        val store = ChatStore.of(app)
        val id = store.create(q, a, AgentStore.on(app, a)?.model.orEmpty(), origin = origin?.toJson().orEmpty())
        store.add(id, Message(Message.USER, q), origin?.key ?: Who.USER)
        store.add(id, Message(Message.ASSISTANT, answer), Who.agent(a.id))
        tell(0) { }
        return id
    }

    /** Deletes a chat (its turn stopped first). The agent stays, and begins anew with the next message. */
    fun delete(ctx: Context, chat: Long) {
        stop(chat)
        ChatStore.of(ctx.applicationContext).delete(chat)
        lastStatus.remove(chat); waiting.remove(chat)
        tell(chat) { it.state(chat) }
    }

    fun archive(ctx: Context, chat: Long, on: Boolean) {
        ChatStore.of(ctx.applicationContext).archive(chat, on)
        tell(chat) { it.state(chat) }
    }
}
