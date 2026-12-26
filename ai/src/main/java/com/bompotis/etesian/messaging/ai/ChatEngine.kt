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
        private val after = ArrayDeque<() -> Unit>()
        private var over = false
        /** [f] is run when the turn is over; false when it is already. */
        @Synchronized fun then(f: () -> Unit): Boolean { if (!over) after += f; return !over }
        /** To be run once the turn is no longer among [turns]. */
        @Synchronized fun end(): List<() -> Unit> { over = true; return after.toList() }
    }

    /** The answer to a request of an app's, which has nothing to do with the turns: any number of them can be written at once. */
    private class Asked(val chat: Long, val call: Call) { val text = StringBuilder() }

    /** The model has no room left, and the user does not want older parts summed up by themselves. */
    private class Full(why: String) : AiException(why)

    private val main = Handler(Looper.getMainLooper())
    private val io = Executors.newCachedThreadPool()
    private val turns = ConcurrentHashMap<Long, Turn>()
    /** By the answer's message. */
    private val asked = ConcurrentHashMap<Long, Asked>()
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
    fun working() = asked.isNotEmpty() || turns.values.any { it.pending?.second?.isDone != false }
    /** Whether an answer is being written there, to the user or an app, that does not wait for the user. */
    fun writing(chat: Long) = asked.values.any { it.chat == chat } || turns[chat]?.let { it.pending?.second?.isDone != false } == true
    /** Whether the last message was not answered because the model has no room for more: [compact] or [clear] goes on with it. */
    fun full(chat: Long) = chat in waiting
    fun status(chat: Long): String = turns[chat]?.status?.takeIf { it.isNotEmpty() } ?: lastStatus[chat].orEmpty()
    /** The question a tool waits for; null when none waits. */
    fun pending(chat: Long): Ask? = turns[chat]?.pending?.takeIf { !it.second.isDone }?.first
    /** The text of an answer still being written (the store has it only every second or so). */
    fun live(id: Long): String? = turns.values.firstOrNull { it.replyId == id }?.let { t -> synchronized(t.answer) { t.answer.toString() } }
        ?: asked[id]?.let { a -> synchronized(a.text) { a.text.toString() } }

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
     * Sends what the user wrote, [text], to [chat] and has its agent answer; where an app is in the conversation, its rules
     * hold too. The message is saved before this returns; the answer comes on a worker. Returns the chat, or null when
     * there is nothing to send, no agent that could answer, or the chat is still answering or only there to be read.
     */
    fun send(ctx: Context, chat: Long, text: String): Long? {
        val app = ctx.applicationContext
        Ai.init(app)
        val prompt = text.trim()
        if (prompt.isEmpty() || busy(chat)) return null
        val store = ChatStore.of(app)
        val c = store.chat(chat)?.takeIf { it.kind != Chat.EARLIER } ?: return null
        val a = AgentStore.get(app, c.agent) ?: return null
        val b = AgentStore.on(app, a) ?: return null
        val turn = Turn(Call())
        if (turns.putIfAbsent(chat, turn) != null) return null
        lastStatus.remove(chat); waiting.remove(chat)
        val said = Message(Message.USER, prompt)
        val userId = store.add(chat, said, Who.USER)
        tell(chat) { it.added(Stored(userId, chat, said, System.currentTimeMillis(), Who.USER)); it.state(chat) }
        io.execute { run(app, chat, a, b, turn, Access.origin(app, c.origin)) }
        return chat
    }

    // ---- what apps ask ----

    /** The conversation of the agent [a] with the app [by], and the user. */
    fun conversation(ctx: Context, a: Agent, by: AppSubject): Long {
        AppFaces.keep(ctx, by)
        return ChatStore.of(ctx).conversation(a.id, by, Access.words(ctx).app(by))
    }

    /**
     * [text] is asked now by the app [by], through [call]: it stands in their conversation from here on, with [title] for
     * a few words of it and the answer as it is written. It tells nobody: what an app does is no news to the user.
     */
    internal fun asked(app: Context, a: Agent, b: Backend, by: AppSubject, text: String, title: String, call: Call): Kept = Asking(app, a, b, by, text, title, call)

    private class Asking(private val app: Context, a: Agent, b: Backend, by: AppSubject, text: String, title: String, call: Call) : Kept {
        private val store = ChatStore.of(app)
        private val place = b.subject().destination
        val chat = conversation(app, a, by)
        val extra = ToolJson.asked(Access.words(app).app(by), title)
        private val ids = store.ask(chat, Message(Message.USER, text, extra), by.key, Message(Message.ASSISTANT, ""), a.id)
        val request get() = ids.first
        val reply get() = ids.second
        private val now = Asked(chat, call).also { asked[ids.second] = it }
        private var savedAt = 0L
        private var toldAt = 0L
        init { tell(chat) { it.state(chat) } }

        /** From here on a turn of the conversation's writes it ([run]). */
        fun begins(turn: Turn) { turn.replyId = reply; asked.remove(reply) }

        override fun text(piece: String) {
            val all = synchronized(now.text) { now.text.append(piece); now.text.toString() }
            val t = System.currentTimeMillis()
            if (t - savedAt > 1000) { store.setContent(reply, all); savedAt = t }
            if (t - toldAt > 80) { toldAt = t; tell(chat) { it.changed(chat, reply, all, null) } }
        }

        override fun over(failure: String?, stopped: Boolean) {
            val all = synchronized(now.text) { now.text.toString() }
            try {
                if (all.isEmpty()) store.deleteMessage(reply) else { store.setContent(reply, all); store.setExtra(reply, ToolJson.by("", place)) }
                val why = failure ?: if (stopped) app.getString(R.string.ai_stopped) else if (all.isEmpty()) app.getString(R.string.ai_no_answer) else null
                if (why != null) store.setExtra(request, ToolJson.failed(extra, why))
            } finally { asked.remove(reply) }
            tell(chat) { it.state(chat) }
        }
    }

    /**
     * What the app [by] asks an agent ([agent], [model]: see [AgentStore.find]) for the user to read in their conversation:
     * the app gets no answer. As with every request of an app's the model is given nothing else. [tools]: the conversation
     * is open in front of the user, so the agent may use its tools, as far as the rules of both let it; it answers when
     * nothing else goes on there. Returns the conversation and the message, or null when there is nothing to ask or
     * nobody who could answer.
     */
    fun ask(ctx: Context, by: AppSubject, text: String, title: String = "", agent: String? = null, model: String? = null, tools: Boolean = false): Pair<Long, Long>? {
        val app = ctx.applicationContext
        Ai.init(app)
        val prompt = text.trim()
        if (prompt.isEmpty() || prompt.length > Agents.MAX_TEXT) return null
        val a = AgentStore.find(app, agent, model) ?: return null
        val b = AgentStore.on(app, a) ?: return null
        val call = Call()
        // deleted this moment
        val k = runCatching { Asking(app, a, b, by, prompt, title, call) }.getOrNull() ?: return null
        if (tools && b.tools) {
            val turn = Turn(call)
            fun begin() {
                val running = turns.putIfAbsent(k.chat, turn)
                if (running != null) { if (!running.then(::begin)) begin(); return }
                k.begins(turn)
                lastStatus.remove(k.chat)
                tell(k.chat) { it.state(k.chat) }
                io.execute { run(app, k.chat, a, b, turn, by, to = Stored(k.request, k.chat, Message(Message.USER, prompt, k.extra), 0, by.key)) }
            }
            begin()
        } else io.execute {
            var failure: String? = null
            try { Client.chat(Ai.config(app).withKey(b), listOf(Message(Message.USER, prompt)), b.model, call) {
                if (Access.gate.now(by, Capability.START_AI) == Rule.DENY) { failure = Answers.NOT_ALLOWED; call.cancel() } else k.text(it)
            } }
            catch (e: Exception) { if (!call.cancelled) failure = e.message ?: app.getString(R.string.ai_no_answer) }
            k.over(failure, call.cancelled)
        }
        onWork?.invoke(k.chat)
        return k.chat to k.request
    }

    /** Told when an answer is begun that no screen and no other app waits for: the app has to stay awake for it. */
    @Volatile var onWork: ((chat: Long) -> Unit)? = null

    /**
     * Keeps a [question] and its [answer], which [by] has already, in their conversation: nothing is sent. What stands
     * there as it is, is not written again. Returns the conversation and the message; null when there is no agent or nothing to keep.
     */
    fun keep(ctx: Context, by: AppSubject, question: String, answer: String, title: String = "", agent: String? = null, model: String? = null): Pair<Long, Long>? {
        val app = ctx.applicationContext
        val q = question.trim(); val said = answer.trim()
        if (q.isEmpty() || said.isEmpty() || q.length > Agents.MAX_TEXT) return null
        val a = AgentStore.find(app, agent, model) ?: return null
        val store = ChatStore.of(app)
        val chat = conversation(app, a, by)
        val last = store.messages(chat, 20)
        val there = last.filter { it.answers > 0 && it.message.content.trim() == said }.map { it.answers }
        last.lastOrNull { it.id in there && it.message.content == q }?.let { return chat to it.id }
        val name = Access.words(app).app(by)
        val id = store.ask(chat, Message(Message.USER, q, ToolJson.asked(name, title)), by.key, Message(Message.ASSISTANT, said, ToolJson.keptBy(name)), a.id).first
        tell(chat) { it.state(chat) }
        return chat to id
    }

    /** Whatever is written there stops. */
    fun halt(chat: Long) { asked.values.filter { it.chat == chat }.forEach { it.call.cancel() }; stop(chat) }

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
            if (running.then { clear(app, chat, messages) }) { stop(chat); return }
            // it ends this moment
            return clear(app, chat, messages)
        }
        val store = ChatStore.of(app)
        val c = store.chat(chat)?.takeIf { it.kind != Chat.EARLIER } ?: return
        val waited = waiting.remove(chat) && !messages
        lastStatus.remove(chat)
        // what an app asks this moment would go on where nobody sees it
        if (messages) { halt(chat); store.empty(chat) }
        else {
            val upto = if (waited) store.newest(chat, users = true) - 1 else store.newest(chat)
            if (upto > (store.points(chat).lastOrNull { it.kind == Point.CLEAR }?.upto ?: 0)) store.add(Point(0, chat, upto, Point.CLEAR))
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

    /**
     * One turn: the agent answers what stands last, or, by itself and with nothing said before, [to], which the app
     * [origin] asked; that answer's message is there already. [compact]: the older part is summed up first, or, without
     * [answer], that is all.
     */
    private fun run(app: Context, chat: Long, a: Agent, service: Backend, turn: Turn, origin: AppSubject?, compact: Boolean = false, answer: Boolean = true, to: Stored? = null) {
        val store = ChatStore.of(app)
        val b = Ai.config(app).withKey(service)
        val c = turn.call
        val notes = CopyOnWriteArrayList<String>()
        var savedAt = 0L
        var toldAt = 0L
        fun newReply() {
            synchronized(turn.answer) { turn.answer.setLength(0) }
            val rid = store.add(chat, Message(Message.ASSISTANT, ""), Who.agent(a.id), to?.id ?: 0)
            turn.replyId = rid
            tell(chat) { it.added(Stored(rid, chat, Message(Message.ASSISTANT, ""), System.currentTimeMillis(), Who.agent(a.id))) }
        }
        fun end() { turns.remove(chat); turn.end().forEach { it() } }
        if (answer && to == null && runCatching { newReply() }.isFailure) return end() // deleted this moment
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
        fun given() = if (to != null) Memory.Given(null, listOf(to.copy(message = Message(Message.USER, to.message.content)))) else store.points(chat).let { p -> Memory.given(store.remembered(chat, p), p, answering = answer) }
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
        var refused = false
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
                // the user took the leave to ask away meanwhile
                if (to != null && origin != null && Access.gate.now(origin, Capability.START_AI) == Rule.DENY) { refused = true; c.cancel(); return }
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
                val tid = store.add(chat, tm, Who.agent(a.id), to?.id ?: 0)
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
        val keep = store.message(lastId)
        var gone = false
        if (keep != null && left.isEmpty() && keep.message.extra.isEmpty() && keep.message.content.isEmpty()) { store.deleteMessage(lastId); gone = true }
        else if (keep != null && left.isNotEmpty()) {
            if (keep.message.content.isEmpty()) store.setContent(lastId, left)
            if (keep.message.extra.isEmpty()) store.setExtra(lastId, ToolJson.by("", who.destination))
        }
        if (to != null) {
            // it stands below what the app asked, for good
            val why = if (refused) Answers.NOT_ALLOWED else if (c.cancelled) app.getString(R.string.ai_stopped) else result.exceptionOrNull()?.message
                ?: app.getString(R.string.ai_no_answer).takeIf { left.isEmpty() }
            if (why != null) store.setExtra(to.id, ToolJson.failed(to.message.extra, why))
        }
        val said = if (to != null) notes.joinToString("\n") else (listOfNotNull(if (!summed && result.isFailure) app.getString(R.string.ai_compact_failed, result.exceptionOrNull()?.message.orEmpty())
            else if (full) app.getString(R.string.ai_full, a.name) else result.exceptionOrNull()?.message ?: if (c.cancelled) app.getString(R.string.ai_stopped) else null) + notes)
            .joinToString("\n")
        if (said.isNotEmpty()) lastStatus[chat] = said
        turn.pending?.second?.complete(Reply.NO)
        if (full) waiting += chat
        turns.remove(chat)
        val after = turn.end()
        tell(chat) {
            if (gone) it.removed(chat, lastId) else if (left.isNotEmpty()) it.changed(chat, lastId, left, null)
            it.state(chat)
        }
        if (answer && to == null && !c.cancelled) onNews?.invoke(chat, false)
        after.forEach { it() }
    }

    /** Deletes a chat (its turn stopped first). The agent stays, and begins anew with the next message. */
    fun delete(ctx: Context, chat: Long) {
        halt(chat)
        ChatStore.of(ctx.applicationContext).delete(chat)
        lastStatus.remove(chat); waiting.remove(chat)
        tell(chat) { it.state(chat) }
    }

    fun archive(ctx: Context, chat: Long, on: Boolean) {
        ChatStore.of(ctx.applicationContext).archive(chat, on)
        tell(chat) { it.state(chat) }
    }
}
