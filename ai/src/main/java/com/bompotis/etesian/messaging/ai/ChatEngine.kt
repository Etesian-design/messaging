package com.bompotis.etesian.messaging.ai

import android.content.Context
import android.content.Intent
import android.os.Handler
import android.os.Looper
import android.widget.Toast
import com.bompotis.etesian.messaging.access.Access
import com.bompotis.etesian.messaging.access.AppSubject
import com.bompotis.etesian.messaging.access.Capability
import com.bompotis.etesian.messaging.access.Gate
import com.bompotis.etesian.messaging.access.Gave
import com.bompotis.etesian.messaging.access.InGroup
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

    /** [call]: what is being asked; in a group each agent's turn has its own, and [round] says who is next. */
    private class Turn(@Volatile var call: Call, val round: Round? = null) {
        /** In a group: the user pressed Stop, and the agent that is speaking. */
        @Volatile var stopped = false
        @Volatile var speaker = ""
        @Volatile var status = ""
        @Volatile var pending: Pair<Ask, CompletableFuture<Reply>>? = null
        @Volatile var asker = ""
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
    /** Told (any thread) when a turn ended with an answer, and when one waits for the user's yes. [more]: not the first since the user wrote. */
    @Volatile var onNews: ((chat: Long, asks: Boolean, more: Boolean) -> Unit)? = null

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
    /** In a group: the agent that asks it. */
    fun asker(chat: Long): String = turns[chat]?.asker.orEmpty()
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
        synchronized(rounds) { t.stopped = true; t.round?.stop() }
        t.call.cancel()
        t.pending?.second?.complete(Reply.NO)
    }

    /**
     * Sends what the user wrote, [text], to [chat] and has its agent answer; where an app is in the conversation, its rules
     * hold too. The message is saved before this returns; the answer comes on a worker. Returns the chat, or null when
     * there is nothing to send, no agent that could answer, or the chat is still answering (a group takes it all the same) or only there to be read.
     * [things]: what they give with it, to every agent there; it may be all there is.
     */
    fun send(ctx: Context, chat: Long, text: String, things: List<Thing> = emptyList()): Long? {
        val app = ctx.applicationContext
        Ai.init(app)
        val prompt = text.trim()
        if (prompt.isEmpty() && things.isEmpty()) return null
        val store = ChatStore.of(app)
        val c = store.chat(chat)?.takeIf { it.kind != Chat.EARLIER } ?: return null
        // beside people it is always said to whom ([ask])
        if (c.kind == Chat.BESIDE) return null
        if (c.kind == Chat.GROUP) return said(app, chat, prompt, things)
        if (busy(chat)) return null
        val a = AgentStore.get(app, c.agent) ?: return null
        val b = AgentStore.on(app, a) ?: return null
        val turn = Turn(Call())
        if (turns.putIfAbsent(chat, turn) != null) return null
        lastStatus.remove(chat); waiting.remove(chat)
        val said = Message(Message.USER, prompt, ToolJson.things("", things, listOf(b.subject().destination)))
        val userId = store.add(chat, said, Who.USER)
        tell(chat) { it.added(Stored(userId, chat, said, System.currentTimeMillis(), Who.USER)); it.state(chat) }
        io.execute { run(app, chat, a, b, turn, Access.origin(app, c.origin)) }
        return chat
    }

    /** Where these agents run now, as what they are given is marked with it. */
    private fun places(app: Context, agents: Collection<String>) = agents.mapNotNull { id -> AgentStore.get(app, id)?.let { AgentStore.on(app, it) }?.subject()?.destination }

    // ---- groups ----

    /** Guards every [Round], and which of the [turns] are of groups. */
    private val rounds = Any()

    /** Everybody who is or was in a group, by id, with what they are called there. Not on the main thread. */
    fun names(app: Context, chat: Long): Map<String, String> = ChatStore.of(app).members(chat).let { l ->
        val there = AgentStore.all(app).associateBy { it.id }
        Round.names(l.map { m -> m.agent to (there[m.agent]?.name ?: m.name.ifEmpty { app.getString(R.string.ai_agent_nameless) }) })
    }

    /** What the user said last in the group [chat], and what was answered; null when nothing was since it was cleared. Not on the main thread. */
    fun exchange(app: Context, chat: Long): Exchange? {
        val store = ChatStore.of(app); val from = store.newest(chat, users = true)
        if (from == 0L) return null
        return Exchange.of(store.since(chat, from), store.points(chat).lastOrNull { it.kind == Point.CLEAR }?.upto ?: 0, names(app, chat), pending(chat) != null, ::live)
    }
    /** Whether the user stopped the last turn there. */
    fun stopped(app: Context, chat: Long) = !busy(chat) && lastStatus[chat] == app.getString(R.string.ai_stopped)

    /** Who is in the group now: ids and names. Beside a conversation with people: those that may read it, this moment. */
    fun present(app: Context, chat: Long): Map<String, String> {
        val names = names(app, chat); val store = ChatStore.of(app)
        val key = store.chat(chat)?.beside.orEmpty()
        val talk = if (key.isEmpty()) null else Ai.talks?.talk(key) ?: return emptyMap()
        return store.members(chat).filter { !it.gone && (talk == null || Beside.near(app, talk, it.agent) == Gate.Near.HERE) }.associate { it.agent to names.getValue(it.agent) }
    }

    /**
     * What the user asks [agent] beside the conversation [key], and whoever else they name there with an "@". Null, and
     * nothing kept or sent, when that one may not read the conversation, or can't answer.
     */
    fun ask(ctx: Context, key: String, agent: String, text: String, things: List<Thing> = emptyList()): Long? {
        val app = ctx.applicationContext
        Ai.init(app)
        val prompt = text.trim()
        val talk = Ai.talks?.talk(key) ?: return null
        if (prompt.isEmpty() && things.isEmpty() || Beside.near(app, talk, agent) != Gate.Near.HERE || AgentStore.get(app, agent)?.let { AgentStore.on(app, it) } == null) return null
        val store = ChatStore.of(app)
        val chat = store.beside(key, make = true)
        if (store.members(chat).none { it.agent == agent && !it.gone }) store.member(chat, agent, true)
        val present = present(app, chat)
        if (agent !in present) return null
        tidy(store, chat, empty = true)
        val whom = (listOf(agent) + Round.at(prompt, present)).distinct()
        val said = Message(Message.USER, prompt, ToolJson.things(ToolJson.to(agent, talk.kind, key), things, places(app, whom)))
        val id = store.add(chat, said, Who.USER)
        lastStatus.remove(chat)
        tell(chat) { it.added(Stored(id, chat, said, System.currentTimeMillis(), Who.USER)) }
        round(app, chat) { it.wrote(whom, emptyList()) }
        return chat
    }

    /** [agent] says [h] about messages that arrived in the conversation [key], for the user alone. [extra]: [ToolJson.arrived]. Returns the message. */
    fun told(ctx: Context, key: String, agent: String, h: Hint, extra: String, at: Long = System.currentTimeMillis()): Long {
        val app = ctx.applicationContext
        val store = ChatStore.of(app)
        val chat = store.beside(key, make = true)
        if (store.members(chat).none { it.agent == agent && !it.gone }) store.member(chat, agent, true)
        val m = Message(Message.ASSISTANT, h.text, extra)
        val id = store.add(chat, m, Who.agent(agent), now = at)
        tell(chat) { it.added(Stored(id, chat, m, at, Who.agent(agent))) }
        return id
    }

    /** What [agent] wrote beside a conversation goes, and what the user wrote to it. */
    fun deleteOf(ctx: Context, chat: Long, agent: String) { ChatStore.of(ctx).deleteOf(chat, agent); AgentStore.tidy(ctx); tell(chat) { it.points(chat); it.state(chat) } }

    /** The user takes one message away there; an agent's with the steps that led to it. */
    fun deleteMessage(ctx: Context, message: Long) {
        val store = ChatStore.of(ctx)
        val m = store.message(message) ?: return
        // one that is being written is only stopped
        if (live(message) != null) return stop(m.chat)
        val turn = if (m.message.role != Message.ASSISTANT) emptyList() else store.messages(m.chat).filter { it.at == m.at && it.sender == m.sender }
        val more = turn.any { it.id != m.id && it.message.role == Message.ASSISTANT && (it.message.content.isNotEmpty() || ToolJson.hint(it.message) != null) }
        ((if (more) emptyList() else turn) + m).map { it.id }.distinct().forEach { id -> store.deleteMessage(id); tell(m.chat) { it.removed(m.chat, id) } }
        Things.sweep(ctx)
    }

    /** What the user wrote to a group: also while somebody answers there. */
    private fun said(app: Context, chat: Long, prompt: String, things: List<Thing>): Long? {
        val store = ChatStore.of(app)
        val present = present(app, chat)
        if (present.isEmpty()) return null
        tidy(store, chat, empty = true)
        val said = Message(Message.USER, prompt, ToolJson.things("", things, places(app, present.keys)))
        val id = store.add(chat, said, Who.USER)
        lastStatus.remove(chat)
        tell(chat) { it.added(Stored(id, chat, said, System.currentTimeMillis(), Who.USER)) }
        // the only one in the workspace is always meant
        val named = Round.named(prompt, present).ifEmpty { if (present.size == 1 && Workspace.of(app, chat)) present.keys.toList() else emptyList() }
        round(app, chat) { it.wrote(named, present.keys.toList()) }
        return chat
    }

    /** Changes who is next in a group ([f]), and has them speak, unless somebody does already. [first]: done before that. */
    private fun round(app: Context, chat: Long, first: ((Turn) -> Unit)? = null, f: (Round) -> Unit) {
        val store = ChatStore.of(app)
        val turn = synchronized(rounds) {
            val running = turns[chat]
            val turn = running ?: Turn(Call(), Round.fromJson(store.chat(chat)?.round ?: return)).also { turns[chat] = it }
            turn.round?.let { f(it); store.round(chat, it.toJson()) }
            if (running != null) return
            turn
        }
        tell(chat) { it.state(chat) }
        io.execute { first?.let { runCatching { it(turn) } }; speak(app, chat, turn) }
    }

    /** One after the other says what they have to say, until it is quiet, the user stops it, or it waits for them. */
    private fun speak(app: Context, chat: Long, turn: Turn) {
        val store = ChatStore.of(app)
        val round = turn.round!!
        while (true) {
            val names = names(app, chat); val present = present(app, chat)
            val next = synchronized(rounds) {
                var n = if (turn.stopped || store.chat(chat) == null) null else round.next()
                while (n != null && n.agent !in present) { round.spoke(false); n = round.next() }
                store.round(chat, round.toJson())
                if (n == null) turns.remove(chat)
                turn.call = Call(); turn.speaker = n?.agent.orEmpty()
                n
            } ?: break
            val name = present.getValue(next.agent)
            val a = AgentStore.get(app, next.agent); val b = a?.let { AgentStore.on(app, it) }
            turn.status = app.getString(R.string.ai_group_writing, name)
            tell(chat) { it.state(chat) }
            val said = if (a == null || b == null) { note(app, chat, next.agent, app.getString(R.string.ai_group_failed, name, app.getString(R.string.ai_agent_no_service)), extra = ToolJson.NO_ANSWER); null }
                else runCatching { run(app, chat, a, b, turn, null, seat = Seat(next, name, names, present)) }.getOrNull()
            synchronized(rounds) {
                round.spoke(said != null, if (said == null || turn.call.cancelled) emptyList() else Round.addressed(said, present))
                store.round(chat, round.toJson())
            }
            if (said != null && !turn.stopped) onNews?.invoke(chat, false, round.said > 1)
        }
        if (turn.stopped) lastStatus[chat] = app.getString(R.string.ai_stopped)
        val after = turn.end()
        tell(chat) { it.state(chat) }
        after.forEach { it() }
    }

    /** A line in the group for the user, about [agent]. */
    private fun note(app: Context, chat: Long, agent: String, text: String, turn: Long = 0, extra: String = "") {
        val m = Message(Message.NOTE, text, extra)
        runCatching { ChatStore.of(app).add(chat, m, Who.agent(agent), turn = turn) }.onSuccess { id -> tell(chat) { it.added(Stored(id, chat, m, System.currentTimeMillis(), Who.agent(agent))) } }
    }

    /** In a group somebody has still to speak: it waits for the user, was stopped with their last message unanswered, or the app went away in the middle. */
    class Waiting(val names: List<String>, val paused: Boolean)
    fun waiting(ctx: Context, chat: Long): Waiting? {
        if (busy(chat)) return null
        val r = Round.fromJson(ChatStore.of(ctx).chat(chat)?.round.orEmpty())
        val present = present(ctx, chat)
        val l = r.waiting.mapNotNull { present[it.agent] }
        return if (l.isEmpty()) null else Waiting(l, r.paused)
    }

    /** The app went away while somebody was answering: takes that answer away, or only one [empty] of words. */
    private fun tidy(store: ChatStore, chat: Long, empty: Boolean = false) {
        if (busy(chat) || !Round.cut(store.chat(chat)?.round.orEmpty())) return
        store.messages(chat, 20).lastOrNull { it.message.role == Message.ASSISTANT }?.takeIf { ToolJson.unfinished(it.message) && (!empty || it.message.content.isEmpty()) }
            ?.let { half -> store.deleteMessage(half.id); tell(chat) { it.removed(chat, half.id) } }
    }

    /** The user lets the group go on. An answer that was cut off in the middle is written anew. */
    fun goOn(ctx: Context, chat: Long) {
        val app = ctx.applicationContext
        Ai.init(app)
        val store = ChatStore.of(app)
        if (busy(chat)) return
        tidy(store, chat)
        lastStatus.remove(chat)
        round(app, chat) { it.goOn() }
    }

    /** A new group of the user and [agents]; in the list from now on. */
    fun group(ctx: Context, agents: List<String>): Long = ChatStore.of(ctx).let { s -> s.group(agents).also { s.begin(it); listChanged() } }

    /** The user calls the group [name]; empty: as its members are called. */
    fun rename(ctx: Context, chat: Long, name: String) { ChatStore.of(ctx).rename(chat, name); tell(chat) { it.state(chat) } }

    /** [agent] is in the group from now on: it is given what was said before, as far as it may read it. */
    fun joins(ctx: Context, chat: Long, agent: String) { ChatStore.of(ctx).member(chat, agent, true); Workspace.joined(ctx, chat, agent); tell(chat) { it.state(chat) } }

    /** [agent] is not in the group any more; what it is writing ends there. */
    fun leaves(ctx: Context, chat: Long, agent: String) {
        val store = ChatStore.of(ctx)
        store.member(chat, agent, false)
        Workspace.left(ctx, chat, agent)
        synchronized(rounds) {
            val t = turns[chat]
            val r = t?.round ?: Round.fromJson(store.chat(chat)?.round.orEmpty())
            r.without(agent)
            store.round(chat, r.toJson())
            // a question that waits ends with it
            if (t != null && t.speaker == agent) t.call else null
        }?.cancel()
        tell(chat) { it.state(chat) }
    }

    /** One agent's turn in a group: what it is called there, the names of all that are or were in it, and of those that are. */
    private class Seat(val next: Round.Turn, val name: String, val names: Map<String, String>, val present: Map<String, String>)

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

    /** What the user said of the things they gave, among what is kept in [Handed]. */
    private const val GAVE = "given"
    /** Of so many things in the workspace, the newest, an agent is given the beginning; it reads the others when it wants them. */
    private const val WHOLE = 8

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
        if (c.several) {
            if (busy(chat)) return false
            // each member's memory is its own
            round(app, chat, first = { turn ->
                val names = names(app, chat); val present = present(app, chat)
                for ((id, name) in present) {
                    if (turn.stopped) break
                    val a = AgentStore.get(app, id) ?: continue; val b = AgentStore.on(app, a) ?: continue
                    synchronized(rounds) { turn.call = Call(); if (turn.stopped) turn.call.cancel() }
                    turn.status = app.getString(R.string.ai_group_compacting, name)
                    tell(chat) { it.state(chat) }
                    run(app, chat, a, b, turn, null, compact = true, answer = false, seat = Seat(Round.Turn(id), name, names, present))
                }
            }) {}
            return true
        }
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
        val waited = waiting.remove(chat) && !messages && !c.several
        lastStatus.remove(chat)
        if (c.several) store.round(chat, "")
        store.forget(chat)
        // what an app asks this moment would go on where nobody sees it
        if (messages) { halt(chat); store.empty(chat) }
        else {
            val upto = if (waited) store.newest(chat, users = true) - 1 else store.newest(chat)
            if (upto > (store.points(chat).lastOrNull { it.kind == Point.CLEAR }?.upto ?: 0)) store.add(Point(0, chat, upto, Point.CLEAR))
        }
        // a model on the phone holds what was said in its memory
        Local.release()
        Things.sweep(app)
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
     * [answer], that is all. [seat]: it is one turn in a group, by whose [speak] the rest is done. Returns what was said.
     */
    private fun run(app: Context, chat: Long, a: Agent, service: Backend, turn: Turn, origin: AppSubject?, compact: Boolean = false, answer: Boolean = true, to: Stored? = null, seat: Seat? = null): String? {
        val store = ChatStore.of(app)
        val me = Who.agent(a.id)
        // beside a conversation with people: what it is given of it is as it stands now
        val key = if (seat == null) "" else store.chat(chat)?.beside.orEmpty()
        val talk = if (key.isEmpty()) null else Ai.talks?.talk(key) ?: return null
        val b = Ai.config(app).withKey(service).let { s -> if (seat == null) s else {
            val others = seat.present.filterKeys { it != a.id }.map { (id, n) -> n to AgentStore.get(app, id)?.purpose.orEmpty() }
            val by = seat.names[seat.next.by].orEmpty()
            s.copy(systemPrompt = if (talk == null) Memory.groupPrompt(a.purpose, seat.name, others, seat.next.must, by) else Memory.besidePrompt(a.purpose, seat.name, talk, others, seat.next.must, by, s.tools))
        } }
        val spoken = if (talk == null || !answer) emptyList() else Ai.talks!!.last(key, Talk.MESSAGES)
        // one came encrypted since the user was asked
        if (talk != null && spoken.any { it.encrypted } && Access.gate.beside(service.subject(), key) != true) { note(app, chat, a.id, app.getString(R.string.ai_beside_changed, seat!!.name)); return null }
        val quote = talk?.let { Memory.talk(it, spoken, Rooms.careful(b) * 35 / 100) }
        val c = turn.call
        val notes = CopyOnWriteArrayList<String>()
        var savedAt = 0L
        var toldAt = 0L
        /** In a group: the first message of this turn. */
        var first = 0L
        fun newReply() {
            synchronized(turn.answer) { turn.answer.setLength(0) }
            val rid = store.add(chat, Message(Message.ASSISTANT, ""), Who.agent(a.id), to?.id ?: 0, turn = first)
            if (seat != null && first == 0L) first = rid
            turn.replyId = rid
            tell(chat) { it.added(Stored(rid, chat, Message(Message.ASSISTANT, ""), System.currentTimeMillis(), Who.agent(a.id))) }
        }
        fun end() { turns.remove(chat); turn.end().forEach { it() } }
        if (answer && to == null && runCatching { newReply() }.isFailure) { if (seat == null) end(); return null } // deleted this moment
        val who = b.subject()
        val mcp = McpToolbox(if (b.tools && Access.gate.rule(who, Capability.MCP) != Rule.DENY) Ai.config(app).mcpReady() else emptyList())
        c.alsoCancel += { mcp.cancel() }
        val phone = PhoneTools(app, start = { i ->
            main.post {
                runCatching { app.startActivity(Intent(i).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }
                    .onFailure { Toast.makeText(app, app.getString(R.string.ai_tool_no_app), Toast.LENGTH_SHORT).show() }
            }
        }, messages = Ai.messages, phoneSearch = Ai.phone, outbox = Ai.outbox, by = b.label)
        // ---- what the user gave ----
        fun load() = if (to != null) emptyList() else store.gave(chat).filter { seat == null || ToolJson.to(it.message) == null || ToolJson.holders(it.message).any { h -> h.startsWith("$me@") } }
            .flatMap { m -> ToolJson.holders(m.message).let { h -> ToolJson.things(m.message).map { it to h } } }
        var all = load()
        val texts = HashMap<String, String?>()
        fun read(t: Thing) = texts.getOrPut(t.id) { Things.text(app, t) }
        // ---- the workspace: what is in it this moment, for this agent ----
        val space = seat != null && Workspace.of(app, chat)
        var mine = false
        fun here(): List<Thing> = if (mine && Workspace.of(app, chat)) Things.ready(app, Workspace.KEY) else emptyList()
        // the desktop's windows: asked for once, when the turn begins; at each call the desktop looks at which are there
        val windows by lazy { if (space && b.tools) Workspace.windows(app) else null }
        fun apps(): List<Feature> = if (mine && Workspace.of(app, chat)) Workspace.apps(app) + listOfNotNull(windows) else emptyList()
        fun items() = (here() + all.map { it.first }).distinctBy { it.id }
        val handed = Handed.fromJson(store.members(chat).firstOrNull { it.who == me }?.given.orEmpty(), who.destination)
        /** Whether it was given to this agent, here; from then on that is so, also when the message is deleted. */
        fun had(id: String): Boolean? = mapOf(GAVE to setOf(id)).let { w -> if (space && (here().any { it.id == id } || apps().any { Features.APP + it.pkg == id })) {
            // what it read there it may keep when that is taken out
            if (handed.said(w) != true) { handed.say(w, true); store.given(chat, a.id, handed.toJson()) }
            true
        } else handed.said(w) ?: run {
            // it was written while this turn was on
            if (all.none { it.first.id == id }) all = load()
            if (all.any { (t, h) -> t.id == id && who.destination in h }) true.also { handed.say(w, true); store.given(chat, a.id, handed.toJson()) } else null
        } }
        var tools = b.tools
        val careful = Rooms.careful(b)
        val box = ThingBox({ if (tools) items().filter { had(it.id) == true } else emptyList() }, ::read, Give.most(careful, true))
        val sees by lazy { items().any { it.kind == Thing.Kind.PICTURE } && Sights.ask(b, c) != false }
        /** [m] with what the user gave with it, or the picture a tool looked at. */
        fun dress(m: Message): Message {
            if (m.role == Message.TOOL) return ToolJson.used(m).keys.takeIf { ToolJson.of(m)?.first?.name == ThingBox.READ && it.size == 1 && sees }?.let { ids ->
                items().firstOrNull { it.id in ids }?.let { t -> Things.picture(app, t, Sights.size(b)) }?.let { m.copy(parts = listOf(Part(it.id, "", picture = it))) } } ?: m
            val l = ToolJson.things(m)
            return if (l.isEmpty()) m else m.copy(parts = l.map { t -> Give.part(t, read(t), Give.most(careful, tools, l.size), tools, if (sees) Things.picture(app, t, Sights.size(b)) else null) })
        }
        fun dress(l: List<Stored>) = l.map { m -> dress(m.message).let { if (it === m.message) m else m.copy(message = it) } }
        val offers = quote?.let { q -> Offers(StringBuilder(q.content).append('\n').append(store.messages(chat, 40).filter { it.message.role == Message.USER }.joinToString("\n") { it.message.content })
            .apply { all.forEach { (t, _) -> read(t)?.let { append('\n').append(it, 0, minOf(it.length, 20_000)) } } }) }
        val phoneApps = PhoneFeatures(app)
        c.alsoCancel += { phoneApps.cancel() }
        val offering = if (space && b.tools && Access.gate.rule(who, Capability.FEATURES) != Rule.DENY) FeatureBox(phoneApps, ::apps) else null
        val toolbox = Toolboxes(listOfNotNull(offers, box, phone, offering, mcp))
        fun ask(ask: Ask): Reply {
            val f = CompletableFuture<Reply>()
            c.alsoCancel += { f.complete(Reply.NO) }
            if (c.cancelled) return Reply.NO
            turn.asker = seat?.name.orEmpty()
            turn.pending = ask to f
            tell(chat) { it.state(chat) }
            onNews?.invoke(chat, true, false)
            val reply = runCatching { f.get() }.getOrDefault(Reply.NO)
            if (turn.pending?.second === f) turn.pending = null
            tell(chat) { it.state(chat) }
            return reply
        }
        val words = Access.words(app)
        val by = seat?.names?.get(seat.next.by).orEmpty()
        fun ids(what: Map<Capability, Set<String>?>) = what.mapKeys { it.key.id }
        val group = if (seat == null) null else InGroup(by, hand = { m, what ->
            handed.said(ids(what)) ?: when (ask(words.hand(seat.name, ToolJson.agent(m).orEmpty(), what.keys, b))) {
                // stopped, not refused
                Reply.NO -> { if (!c.cancelled) { handed.say(ids(what), false); store.given(chat, a.id, handed.toJson()) }; false }
                else -> { handed.say(ids(what), true); store.given(chat, a.id, handed.toJson()); true }
            }
        }, left = { m, what ->
            if (handed.tell(ids(what))) { store.given(chat, a.id, handed.toJson()); note(app, chat, a.id, app.getString(R.string.ai_group_left_out, seat.name, ToolJson.agent(m).orEmpty()), first) }
        })
        val guard = ToolGuard(Access.gate, who, origin, { Ai.messages?.kinds() ?: setOf(Capability.TEXTS) },
            ask = { q -> ask(words.ask(q, b, origin, toolbox.recipient(q.call), toolbox.describe(q.call), seat?.name.orEmpty(), by)) },
            within = { id, p -> Ai.messages?.within(id, p) == true },
            used = { caps, yes -> Access.history.add(who, a.name, caps, yes) },
            person = { toolbox.person(it) }, among = { to, p -> Ai.outbox?.within(to, p) == true }, sends = Access.sends, group = group,
            beside = key.ifEmpty { null }, there = { to -> to.conversation.isNotEmpty() && Ai.talks?.key(to.conversation) == key },
            things = Gave(::had) { l ->
                when (ask(words.give(seat?.name ?: a.name, l.values.toList(), b))) {
                    Reply.NO -> { if (!c.cancelled) { handed.say(mapOf(GAVE to l.keys), false); store.given(chat, a.id, handed.toJson()) }; false }
                    else -> { handed.say(mapOf(GAVE to l.keys), true); store.given(chat, a.id, handed.toJson()); true }
                }
            })

        // ---- room ----
        fun given() = if (to != null) Memory.Given(null, listOf(to.copy(message = Message(Message.USER, to.message.content)))) else if (seat == null) store.points(chat).let { p -> Memory.given(dress(store.remembered(chat, p)), p, answering = answer) }
            else store.points(chat).filter { it.agent.isEmpty() || it.agent == a.id }.let { p -> seat.names.mapKeys { Who.agent(it.key) }.let { n -> dress(store.remembered(chat, p)).let { l -> Memory.given(if (talk == null) Memory.group(l, me, n) else Memory.beside(l, me, n), p) } } }
        // the agent runs somewhere else than when the user put it in: they are asked whether what is there goes along
        if (space && answer) Workspace.now(app).let { s ->
            val place = who.destination; val there = Things.ready(app, Workspace.KEY).map { it.name } + (Workspace.apps(app) + listOfNotNull(windows)).map { it.title }
            mine = s.place(a.id, place) ?: if (there.isEmpty()) true.also { Workspace.said(app, a.id, place, true) }
                else (ask(words.workspace(seat.name, there, b)) != Reply.NO).also { yes -> if (yes || !c.cancelled) Workspace.said(app, a.id, place, yes) }
        }
        fun named() = if (tools && offering != null) apps() else emptyList()
        /** What is in the workspace, as it stands with the user's words: the beginning of the newest things, and of more the names. */
        fun standing(): Message? = if (!space) null else here().let { l ->
            val whole = if (tools) l.takeLast(WHOLE) else l
            Workspace.message(named(), l, l.map { t -> if (t in whole) Give.part(t, read(t), Give.most(careful, tools, whole.size), tools, if (sees) Things.picture(app, t, Sights.size(b)) else null) else Give.name(t) }, who.destination)
        }
        /** The same as it is sent. */
        fun sent() = given().all().let { l -> (quote ?: standing())?.let { Memory.with(it, l) } ?: l }
        /** Sums up what is older than about [keep] tokens. False when there is less than [least] of it; throws when no summary comes of it. */
        fun shorten(keep: Int, room: Int, least: Int = 0): Boolean {
            val g = given()
            val at = Memory.cut(g.messages, keep)
            if (at == 0 || g.messages.take(at).sumOf { Memory.tokens(it.message) } < least) return false
            val status = turn.status
            turn.status = if (seat == null) app.getString(R.string.ai_compacting) else app.getString(R.string.ai_group_compacting, seat.name); tell(chat) { it.state(chat) }
            try {
                val all = Memory.Given(g.summary, g.messages.take(at)).all()
                val may = guard.outgoing(all)
                val text = Memory.sum(may, room) { Client.chat(b.copy(systemPrompt = Memory.INSTRUCTION, tools = false), it, b.model, c) }
                if (c.cancelled) return false
                store.add(Point(0, chat, g.messages[at - 1].at, Point.COMPACT, text, ToolJson.summary(all, may, who.destination, seat != null, talk != null), agent = if (seat == null) "" else a.id))
            } finally { turn.status = if (seat == null) "" else status }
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
                val now = (if (shorter) sent() else messages).let { Memory.shorter(it) }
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
                try { if (shorten(limit / 4, room ?: careful, least)) return sent() } catch (e: AiException) { failed(e) }
            }
            return if (most != null && size > most) Memory.shorter(messages).takeIf { it != messages } else null
        }

        /** What this agent's words are marked with in a group: all that it was given for them. */
        var marks = "{}"
        /** The words of an answer in a group: without the name in front, and none when it has nothing to add. */
        fun words(text: String) = Round.clean(text, seat!!.name).let { if (!seat.next.must && Round.passes(it)) "" else it }
        val loop = ToolLoop(b, b.model, toolbox, c, object : ToolLoop.Listener {
            override fun text(piece: String) {
                // the user took the leave to ask away meanwhile
                if (to != null && origin != null && Access.gate.now(origin, Capability.START_AI) == Rule.DENY) { refused = true; c.cancel(); return }
                val now = synchronized(turn.answer) { turn.answer.append(piece); turn.answer.toString() }
                val rid = turn.replyId
                val t = System.currentTimeMillis()
                // it may turn out to be nothing
                if (seat != null && !seat.next.must && Round.mayPass(now)) return
                if (t - savedAt > 1000) { store.setContent(rid, now); savedAt = t }
                if (t - toldAt < 80) return
                toldAt = t
                tell(chat) { it.changed(chat, rid, now, null) }
            }
            override fun answered(text: String, calls: List<ToolCall>) {
                @Suppress("NAME_SHADOWING") val text = if (seat == null) text else words(text)
                val rid = turn.replyId; val extra = written(ToolJson.calls(calls))
                synchronized(turn.answer) { turn.answer.setLength(0); turn.answer.append(text) }
                if (text.isEmpty() && calls.isEmpty()) { store.deleteMessage(rid); tell(chat) { it.removed(chat, rid) }; return }
                store.setContent(rid, text); store.setExtra(rid, extra)
                tell(chat) { it.changed(chat, rid, text, extra) }
            }
            override fun written(extra: String) = if (seat == null) ToolJson.by(extra, who.destination) else ToolJson.marked(extra, marks)
            override fun running(call: ToolCall, line: String) { turn.status = "$line…"; tell(chat) { it.state(chat) } }
            override fun result(call: ToolCall, line: String, result: ToolResult): Message {
                val tm = ToolJson.result(call, result, line, who.destination)
                val tid = store.add(chat, tm, Who.agent(a.id), to?.id ?: 0, turn = first)
                turn.status = if (seat == null) "" else app.getString(R.string.ai_group_writing, seat.name)
                tell(chat) { it.added(Stored(tid, chat, tm, System.currentTimeMillis(), Who.agent(a.id))); it.state(chat) }
                return dress(tm)
            }
            override fun nextAnswer() = newReply()
            override fun toolsDropped(messages: List<Message>): List<Message> { notes += app.getString(R.string.ai_tools_dropped); tools = false; return if (items().isEmpty()) messages else sent() }
            override fun picturesDropped() { Sights.refused(b); notes += app.getString(R.string.ai_thing_not_seen) }
        }, guard, fit = ::fit, turn = { out, tools, on ->
            // what was taken out while it answers is not sent again
            val messages = if (space) Workspace.still(out, named(), here()) else out
            if (seat == null) Client.turn(b, messages, b.model, c, tools, on)
            else {
                // kept before the first word comes: also half an answer has its marks
                marks = ToolJson.given(messages, who.destination)
                store.setExtra(turn.replyId, ToolJson.given(messages, who.destination, unfinished = true))
                Client.turn(b, Memory.joined(messages), b.model, c, tools, on)
            }
        })
        var summed = !compact
        val result = runCatching {
            if (compact) {
                val done = shorten(0, Rooms.ask(b, c) ?: Rooms.careful(b))
                if (!done && !c.cancelled && !answer && seat == null) notes += app.getString(R.string.ai_compact_nothing)
                summed = true
            }
            if (answer && !c.cancelled) loop.run(sent())
        }
        runCatching { toolbox.close() }
        // without tools there is no more of it than was given
        if (answer && !tools && !c.cancelled) store.newest(chat, users = true).let { id -> store.message(id)?.message }?.takeIf { m -> to == null && ToolJson.holders(m).contains(who.destination) }?.let { m ->
            val l = ToolJson.things(m) + here()
            l.forEach { t -> read(t)?.let { s -> Give.got(s, Give.most(careful, false, l.size))?.let { n -> notes += app.getString(R.string.ai_thing_part, t.name, n, s.length) } } }
        }
        if (guard.withheld && seat == null) notes += app.getString(R.string.access_withheld)
        offering?.failures?.forEach { notes += it }
        mcp.failures.forEach { notes += app.getString(R.string.ai_mcp_failed, it) }
        // what was streamed before a failure or Stop stays; an empty answer goes
        val full = result.exceptionOrNull() is Full || (answer && !summed)
        val left = synchronized(turn.answer) { turn.answer.toString() }.let { if (seat == null) it else if (c.cancelled && !seat.next.must && Round.mayPass(it)) "" else words(it) }
        val lastId = turn.replyId
        val keep = store.message(lastId)
        var gone = false
        if (seat != null) {
            if (answer) {
                if (keep != null && left.isEmpty() && ToolJson.calls(keep.message).isEmpty()) { store.deleteMessage(lastId); gone = true }
                else if (keep != null && ToolJson.unfinished(keep.message)) { store.setContent(lastId, left); store.setExtra(lastId, marks) }
                if (c.cancelled && !gone) store.message(lastId)?.let { store.setExtra(lastId, ToolJson.stopped(it.message.extra)) }
            }
            // what it offers stands with its last words, or in a message of its own
            val h = (offers?.hint() ?: Hint()).let { it.copy(acts = it.acts + offering?.acts.orEmpty()) }.takeIf { answer && !it.silent && store.chat(chat) != null }
            if (h != null) {
                if (!gone && left.isNotEmpty()) store.setExtra(lastId, ToolJson.hint(store.message(lastId)?.message?.extra.orEmpty(), h))
                else Message(Message.ASSISTANT, "", ToolJson.hint(marks, h)).let { m -> val at = System.currentTimeMillis(); val id = store.add(chat, m, me, now = at, turn = first); tell(chat) { it.added(Stored(id, chat, m, at, me)) } }
            }
            turn.replyId = 0
            val why = if (c.cancelled) null else if (full) app.getString(R.string.ai_group_full, seat.name) else result.exceptionOrNull()?.let { e ->
                app.getString(if (answer) R.string.ai_group_failed else R.string.ai_group_not_compacted, seat.name, e.message ?: app.getString(R.string.ai_no_answer)) }
            if (why != null) note(app, chat, a.id, why, first, if (answer) ToolJson.NO_ANSWER else "")
            notes.forEach { note(app, chat, a.id, "${seat.name}: $it", first) }
            if (guard.withheld && !handed.told()) { store.given(chat, a.id, handed.toJson()) ; note(app, chat, a.id, "${seat.name}: " + app.getString(R.string.access_withheld), first) }
            tell(chat) { if (gone) it.removed(chat, lastId) else it.changed(chat, lastId, left, null); it.state(chat) }
            return left.ifEmpty { if (h == null) null else " " }
        }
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
        if (answer && to == null && !c.cancelled) onNews?.invoke(chat, false, false)
        after.forEach { it() }
        return left
    }

    /** Deletes a chat (its turn stopped first). The agent stays, and begins anew with the next message. */
    fun delete(ctx: Context, chat: Long) {
        halt(chat)
        ChatStore.of(ctx.applicationContext).delete(chat)
        Things.forget(ctx.applicationContext, Things.of(chat))
        Workspace.deleted(ctx.applicationContext, chat)
        AgentStore.tidy(ctx.applicationContext)
        lastStatus.remove(chat); waiting.remove(chat)
        tell(chat) { it.state(chat) }
    }

    fun archive(ctx: Context, chat: Long, on: Boolean) {
        ChatStore.of(ctx.applicationContext).archive(chat, on)
        tell(chat) { it.state(chat) }
    }
}
