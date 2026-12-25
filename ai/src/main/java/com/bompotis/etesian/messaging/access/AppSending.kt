package com.bompotis.etesian.messaging.access

import java.util.UUID

/** A message an app wants sent, as the user is shown it: exactly this goes to exactly them, once. */
data class Letter(val to: Recipient, val text: String, val cautions: Set<Caution>)

/**
 * Messages other apps send in the user's name, by the same rules as a model's ([ToolGuard]). An app that may send
 * without asking still asks for what [Sending.cautions] names, after several in a short while, and whenever it may read
 * messages of any kind, but for an answer to a conversation it was just told of.
 *
 * An app names a number, a chat's address or a conversation, never a name: who is in the user's contacts, and what
 * chats there are, is not told by what cannot be sent to.
 */
class AppSending(
    private val gate: Gate, private val outbox: () -> Outbox?, private val sends: Sends,
    /** The app's name, for the mark on what it sent. */
    private val name: (AppSubject) -> String,
    /** Whether Android lets the app read messages past Messaging. */
    private val around: (AppSubject) -> Boolean = { false },
    /** Whether the app was told a short while ago of a new message in the conversation. */
    private val answering: (AppSubject, String) -> Boolean = { _, _ -> false },
    private val used: (AppSubject, Boolean) -> Unit = { _, _ -> },
) {
    enum class State(val id: String) { WAITING("waiting"), SENT("sent"), DENIED("denied"), FAILED("failed") }

    /** What became of it. [why]: for a person, when it failed; [question]: to be answered by the user first. */
    class Answer(val state: State, val why: String = "", val question: Question? = null)

    private class Kept(val app: String, var state: State, var why: String = "", var asked: Boolean = true)
    private val kept = LinkedHashMap<String, Kept>()

    companion object {
        private const val MOST = 100
        /** In a day, to one conversation, without a question: as many as a model that answers by itself. */
        private const val SENT_HERE = com.bompotis.etesian.messaging.ai.Arrivals.SENT_HERE
        private val NUMBER = Regex("[+\\d\\s()./-]{2,40}")
        private const val NOBODY = "Nobody can be written to there"
        private val READS = Capability.MESSAGES + Capability.CONVERSATIONS + Capability.AI_CHATS + Capability.START_AI
    }

    private fun failed(why: String) = Answer(State.FAILED, why)
    private fun denied(app: AppSubject): Answer { used(app, false); return Answer(State.DENIED) }

    private fun whom(o: Outbox, conversation: String, to: String): Whom = when {
        conversation.isNotEmpty() -> o.conversation(conversation).let { if (it is Whom.None) Whom.None(NOBODY) else it }
        '@' in to -> o.person(to).let { if (it is Whom.None) Whom.None(NOBODY) else it }
        NUMBER.matches(to) && to.any { it.isDigit() } -> o.person(to)
        else -> Whom.None("Give a phone number or a chat's address")
    }

    private fun may(app: AppSubject, o: Outbox, to: Recipient) =
        gate.rule(app, Capability.SEND) != Rule.DENY && o.within(to, listOf(gate.people(app, Capability.SEND)))

    /** Never on the main thread. */
    fun send(app: AppSubject, conversation: String, to: String, words: String): Answer {
        // an app that may not send learns nothing from trying
        if (gate.rule(app, Capability.SEND) == Rule.DENY) return denied(app)
        val o = outbox() ?: return failed(NOBODY)
        val text = Sending.text(words)
        if (text.isEmpty()) return failed("The message is empty")
        if (text.length > Sending.MAX_TEXT) return failed("The message is too long: ${Sending.MAX_TEXT} characters at most")
        val whom = when (val w = whom(o, conversation, to.trim())) { is Whom.One -> w.to; is Whom.None -> return failed(w.why) }
        if (!may(app, o, whom)) return denied(app)
        val reads = READS.any { gate.rule(app, it) != Rule.DENY } || around(app)
        val why = Sending.cautions(whom, reads, whom.conversation.takeIf { it.isNotEmpty() && answering(app, it) })
        val free = gate.rule(app, Capability.SEND) == Rule.ALLOW && why.isEmpty()
        if (free && sends.count(Sends.DAY, whom.conversation) < SENT_HERE && sends.free(whom.conversation)) return go(app, o, Letter(whom, text, why))
        val q = gate.question(app, setOf(Capability.SEND), Letter(whom, text, if (free) setOf(Caution.MANY) else why)) ?: return denied(app)
        synchronized(kept) {
            kept[q.id] = Kept(app.key, State.WAITING)
            while (kept.size > MOST) kept.remove(kept.keys.first())
        }
        return Answer(State.WAITING, question = q)
    }

    private fun go(app: AppSubject, o: Outbox, l: Letter): Answer {
        used(app, true)
        return o.send(l.to, l.text, name(app))?.let { failed(it) } ?: Answer(State.SENT)
    }

    /** The user's answer to [q], already taken from the screen. With a yes the message goes now. Never on the main thread. */
    fun answered(q: Question, yes: Boolean) {
        val l = q.then as? Letter ?: return
        val o = outbox()
        val a = when {
            // the rules may have changed while it was asked
            !yes || o == null || !may(q.app, o, l.to) -> denied(q.app)
            else -> { sends.add(l.to.conversation); go(q.app, o, l) }
        }
        synchronized(kept) { kept[q.id]?.let { it.state = a.state; it.why = a.why; it.asked = false } }
    }

    /** The question's answer came, and is being acted on: it is not void. */
    fun taken(q: Question) = synchronized(kept) { kept[q.id]?.asked = false }

    /** What became of the message [id], for the app that wanted it sent; null for any other. */
    fun state(app: AppSubject, id: String): Answer? = synchronized(kept) {
        val k = kept[id]?.takeIf { it.app == app.key } ?: return null
        // the question was never opened, or gave way to a newer one
        if (k.state == State.WAITING && k.asked && !gate.waits(id)) k.state = State.DENIED
        Answer(k.state, k.why)
    }
}

/**
 * Apps that are told when a message arrives ([Capability.NEWS]): of whose, the user says. What it says goes along only
 * where the app may search that person's messages of that kind now; else it learns that there is one, and when.
 */
class Listeners(private val gate: Gate, private val now: () -> Long, private val within: (String, List<People>) -> Boolean) {
    class Listener(val app: AppSubject, val component: String, val words: Boolean)

    /** What was told of last, by app and conversation. */
    private val told = HashMap<Pair<String, String>, Long>()

    companion object {
        /** An answer to what is older is none. */
        const val ANSWER_MS = 60 * 60_000L
    }

    fun any(): Boolean = gate.entries().any { (k, e) -> k.startsWith(AppSubject.PREFIX) && e.task.isNotEmpty() && e.rules[Capability.NEWS] == Rule.ALLOW }

    /** Those to be told of a message of the kind [kind] in [conversation], which [installed] finds by their package. */
    fun of(conversation: String, kind: Capability, installed: (String) -> AppSubject?): List<Listener> =
        gate.entries().filter { (k, e) -> k.startsWith(AppSubject.PREFIX) && e.task.isNotEmpty() }.mapNotNull { (k, e) ->
            val a = installed(e.pkg)?.takeIf { it.key == k } ?: return@mapNotNull null
            if (gate.rule(a, Capability.NEWS) != Rule.ALLOW || !within(conversation, listOf(gate.people(a, Capability.NEWS)))) return@mapNotNull null
            synchronized(told) { told.values.removeIf { now() - it > ANSWER_MS }; told[a.key to conversation] = now() }
            Listener(a, e.task, gate.now(a, kind) == Rule.ALLOW && within(conversation, listOf(gate.people(a, kind))))
        }

    fun answering(app: AppSubject, conversation: String): Boolean = synchronized(told) { told[app.key to conversation]?.let { now() - it <= ANSWER_MS } == true }
}
