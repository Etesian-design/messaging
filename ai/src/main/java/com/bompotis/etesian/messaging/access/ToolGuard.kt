package com.bompotis.etesian.messaging.access

import com.bompotis.etesian.messaging.ai.Features
import com.bompotis.etesian.messaging.ai.Give
import com.bompotis.etesian.messaging.ai.Message
import com.bompotis.etesian.messaging.ai.Offers
import com.bompotis.etesian.messaging.ai.Part
import com.bompotis.etesian.messaging.ai.PhoneTools
import com.bompotis.etesian.messaging.ai.Stored
import com.bompotis.etesian.messaging.ai.ThingBox
import com.bompotis.etesian.messaging.ai.ToolCall
import com.bompotis.etesian.messaging.ai.ToolJson
import com.bompotis.etesian.messaging.ai.ToolResult
import com.bompotis.etesian.messaging.ai.ToolSpec
import org.json.JSONObject

/** What the user is asked in a chat before a tool runs: the call, and which capabilities it needs their yes for. */
data class ToolQuestion(val call: ToolCall, val spec: ToolSpec, val caps: Set<Capability>,
                        /** For each kind of message in [caps], whose are read; none: everyone's. */
                        val whose: Map<Capability, List<People>>,
                        /** A yes can hold for this agent from now on: only for searches, and when it is the agent's own rule that asks. */
                        val always: Boolean,
                        /** Whom a message goes to, and why this one is asked about beside the rule; null when none is sent. */
                        val to: Recipient? = null, val cautions: Set<Caution> = emptySet(),
                        /** The other agents of a group whose words the one who wants it was given. */
                        val after: Set<String> = emptySet(),
                        /** What the user gave ([com.bompotis.etesian.messaging.ai.Thing]) that it has read of, by name. */
                        val files: List<String> = emptyList(),
                        /** The apps it has read something of, by name ([com.bompotis.etesian.messaging.ai.FeatureBox]). */
                        val apps: List<String> = emptyList())

/** The user's answer to a [ToolQuestion]. [ALWAYS]: yes, and from now on without asking for this agent. */
enum class Reply { NO, YES, ALWAYS }

/** What a call may do: run and read [Go.scope], or not run at all ([No.result] is what the model is told). */
sealed interface Decision {
    data class Go(val scope: Scope) : Decision
    data class No(val result: ToolResult) : Decision
}

/** What stands between a model and the tools ([com.bompotis.etesian.messaging.ai.ToolLoop] asks it at every step). */
interface Guard {
    /** Whether the model is told of the tool at all. */
    fun offers(spec: ToolSpec): Boolean
    /** Before a call runs; blocks while the user is asked. */
    fun check(call: ToolCall, spec: ToolSpec): Decision
    /** The chat as this model may see it: called before each request. */
    fun outgoing(messages: List<Message>): List<Message>
}

/**
 * A turn of an agent in a group. [by]: the agent that wanted it, by name; empty when the user did. [hand]: whether what
 * another agent wrote ([Message], as [ToolJson.quoted]) may be given to this one, although it was made from these kinds of
 * messages, or with a tool of an MCP server, which this one has to ask for. [left]: told what was left out as not allowed.
 */
class InGroup(val by: String, val hand: (Message, Map<Capability, Set<String>?>) -> Boolean, val left: (Message, Map<Capability, Set<String>?>) -> Unit)

/**
 * What the user gave in the conversation ([com.bompotis.etesian.messaging.ai.Thing], by id). [had]: whether this agent, where it runs
 * now, was given it or let have it; null: nobody said. [ask]: puts that to the user, for all of them at once (ids and names).
 */
class Gave(val had: (String) -> Boolean?, val ask: (Map<String, String>) -> Boolean)

/**
 * The rules in one turn of a chat: the [agent]'s, and when an app started the chat the stricter of the app's and the
 * agent's (of the people, only those both may read), so that no app gets at messages through the assistant that it may
 * not search itself. Rules are read at
 * every step: a change holds at once.
 *
 * In a [group] what other agents wrote is given on as a tool's result is: only what this agent may read itself. After it,
 * and in a turn that one of them wanted, everything that acts or sends is asked about, whatever the rule: a text that made
 * one agent do something must not make another do more. Messages to people are asked about in any case. So it is once it
 * has read what the user gave ([Gave]), or something of an app ([com.bompotis.etesian.messaging.ai.FeatureBox]).
 */
class ToolGuard(
    private val gate: Gate,
    private val agent: AgentSubject,
    /** The app that started the chat; null when the user did. */
    private val app: AppSubject?,
    /** The kinds of messages there are on this phone ([Capability.MESSAGES]): nobody is asked about kinds there are none of. */
    private val kinds: () -> Set<Capability>,
    /** Puts the question to the user and waits for the answer. */
    private val ask: (ToolQuestion) -> Reply,
    /** Whether everyone in a conversation is among each of the people ([com.bompotis.etesian.messaging.ai.MessageSearch.within]). */
    private val within: (String, List<People>) -> Boolean = { _, _ -> false },
    /** Told of each use, and of each one the user or a rule refused. */
    private val used: (Set<Capability>, Boolean) -> Unit = { _, _ -> },
    /** Whom a call that sends a message writes to; null: nobody can be written to here. */
    private val person: (ToolCall) -> Whom? = { null },
    /** Whether somebody is among each of the people ([Outbox.within]). */
    private val among: (Recipient, List<People>) -> Boolean = { _, _ -> false },
    private val sends: Sends? = null,
    /** The conversation this answers, when a message there began it. */
    private val answering: String? = null,
    private val group: InGroup? = null,
    /**
     * The conversation with people the agent is beside, where the user let it read ([Gate.beside]): what is only from
     * there it may have, whatever the rule for that kind. These people wrote it, so all that acts is asked about.
     */
    private val beside: String? = null,
    /** Whether that is whom a message would go to: there the user writes, and the agent only offers a reply. */
    private val there: (Recipient) -> Boolean = { false },
    /** Null: there is nothing the user gave. */
    private val things: Gave? = null,
) : Guard {
    /** Messages or the phone were searched in this chat, so what a model gives an MCP tool may hold some of it. */
    private var read = false
    /**
     * What a model writes to somebody may come from these, or be what they told it to: messages were read in this chat,
     * or something else that is not the user's own ([ToolJson.outside]). They are found again in the kept chat at each turn.
     */
    private var messages = false
    private var outside = false
    /** The other agents whose words this one was given. */
    private val others = LinkedHashSet<String>()
    /** What the user gave that this one has read of, and the apps, by id: names. */
    private val files = LinkedHashMap<String, String>()
    private val gave get() = files.filterKeys { !Features.isApp(it) }.values.toList()
    private val apps get() = files.filterKeys { Features.isApp(it) }.values.toList()
    /** What it writes may be somebody else's doing: whatever acts is asked about, also where the rule is to allow. */
    private val strict get() = beside != null || files.isNotEmpty() || group != null && (group.by.isNotEmpty() || others.isNotEmpty())
    /** Something found earlier was left out of what this model was sent. */
    @Volatile var withheld = false
        private set

    fun rule(c: Capability): Rule =
        if (app != null && c.apps) gate.rule(agent, c) and gate.now(app, c) else gate.rule(agent, c)

    /** Whose messages of the kind [c]: they must be among each of these; none: everyone's. */
    private fun whose(c: Capability): List<People> =
        listOfNotNull(gate.people(agent, c), app?.let { gate.people(it, c) }).filter { it.kind != People.Kind.EVERYONE }.distinct()
    private fun scope(s: Set<Capability>) = Scope(s, s.filter { it in Capability.MESSAGES }.associateWith { whose(it) }.filterValues { it.isNotEmpty() })

    override fun offers(spec: ToolSpec): Boolean = spec.free || when (val c = spec.capability) {
        null -> false
        Capability.TEXTS -> kinds().any { rule(it) != Rule.DENY }
        else -> rule(c) != Rule.DENY
    }

    override fun check(call: ToolCall, spec: ToolSpec): Decision {
        if (spec.name == ThingBox.READ) { read = true; outside = true }
        if (spec.free) return Decision.Go(Scope.NONE)
        if (spec.capability == Capability.SEND) return send(call, spec)
        var yes = emptySet<Capability>()
        while (true) {
            // read again after each answer: the rules may have changed while the user was asked
            val n = need(call, spec) ?: return refuse(spec, "Not allowed: the user's settings in Messaging do not let this model do that")
            val open = n.ask - yes
            if (open.isEmpty()) {
                if (n.scope.any { it in Capability.MESSAGES || it == Capability.PHONE || it == Capability.FEATURES }) read = true
                if (n.scope.any { it in Capability.MESSAGES }) messages = true
                if (n.scope.any { it !in Capability.MESSAGES && it != Capability.LEAVE }) outside = true
                used(n.scope, true)
                return Decision.Go(scope(n.scope))
            }
            when (ask(ToolQuestion(call, spec, open, scope(open).whose, after = others.toSet(), files = gave, apps = apps, always = spec.capability in SEARCHES && beside == null && group?.by.isNullOrEmpty() && open.all { gate.rule(agent, it) == Rule.ASK } &&
                (app == null || open.none { it.apps && gate.now(app, it) != Rule.ALLOW })))) {
                Reply.NO -> return refuse(spec, "The user did not allow this")
                Reply.YES -> yes = yes + open
                Reply.ALWAYS -> { gate.set(agent, open.associateWith { Rule.ALLOW }); yes = yes + open }
            }
        }
    }

    /**
     * One message to one person. It is asked about unless the rule is to allow and nothing speaks against it
     * ([Sending.cautions], [Sends.free]); a yes is for this message alone. Whom it goes to is found once: who was shown is written to.
     */
    private fun send(call: ToolCall, spec: ToolSpec): Decision {
        val to = when (val w = person(call)) { is Whom.One -> w.to; is Whom.None -> return Decision.No(ToolResult(w.why, true, own = true)); null -> return refuse(spec, "Nothing can be sent here") }
        if (beside != null && there(to)) return Decision.No(ToolResult("Only the user writes in this conversation. Offer the reply with ${Offers.REPLIES} instead", true, own = true))
        val text = Sending.text(call.args().optString("text"))
        if (text.isEmpty()) return Decision.No(ToolResult("The message is empty", true, own = true))
        if (text.length > Sending.MAX_TEXT) return Decision.No(ToolResult("The message is too long: ${Sending.MAX_TEXT} characters at most", true, own = true))
        var yes = false
        while (true) {
            val rule = rule(Capability.SEND)
            if (rule == Rule.DENY || !among(to, whose(Capability.SEND)))
                return refuse(spec, "Not allowed: the user's settings in Messaging do not let this model write to them")
            // nobody chose what an app's chat may send
            val why = Sending.cautions(to, messages, answering, outside)
            val free = !yes && rule == Rule.ALLOW && app == null && group == null && why.isEmpty()
            val go = if (yes) { sends?.add(to.conversation); true } else free && sends?.free(to.conversation) == true
            if (go) { used(setOf(Capability.SEND), true); return Decision.Go(Scope(setOf(Capability.SEND), to = to)) }
            val q = ToolQuestion(call, spec, setOf(Capability.SEND), emptyMap(), always = false, to = to, cautions = if (free) setOf(Caution.MANY) else why, after = others.toSet(), files = gave, apps = apps)
            if (ask(q) == Reply.NO) return refuse(spec, "The user did not allow this message")
            yes = true
        }
    }

    private fun refuse(spec: ToolSpec, why: String): Decision {
        spec.capability?.let { used(setOf(it), false) }
        return Decision.No(ToolResult(why, true, own = true))
    }

    private class Need(val scope: Set<Capability>, val ask: Set<Capability>)

    /** What the call reads or does, and what of it has to be asked; null when it is not allowed. */
    private fun need(call: ToolCall, spec: ToolSpec): Need? {
        val c = spec.capability ?: return null
        fun asks(s: Set<Capability>) = s.filter { rule(it) == Rule.ASK }.toSet()
        return when (c) {
            // one search over every kind of message: the kinds that are not allowed are left out
            Capability.TEXTS -> kinds().filter { rule(it) != Rule.DENY }.toSet().takeIf { it.isNotEmpty() }?.let { Need(it, asks(it)) }
            Capability.PHONE -> {
                if (rule(c) == Rule.DENY) return null
                // a notification holds a message's words: it is there only for who may have every message there is
                val wanted = PhoneTools.kinds(call)
                val messages = kinds() + Capability.TEXTS
                val with = PhoneTools.NOTIFICATIONS in wanted && messages.none { rule(it) == Rule.DENY || whose(it).isNotEmpty() }
                if (!with && wanted == setOf(PhoneTools.NOTIFICATIONS)) return null
                val scope = setOf(c) + if (with) messages else emptySet()
                Need(scope, asks(scope))
            }
            // it reads or prepares, and gives nothing on: what was read before is no reason to ask
            Capability.FEATURES -> if (rule(c) == Rule.DENY) null else Need(setOf(c), asks(setOf(c)))
            Capability.MCP -> when (rule(c)) {
                Rule.DENY -> null
                Rule.ALLOW -> Need(setOf(c), if (strict) setOf(c) else emptySet())
                // a tool that only reads runs by itself, until messages were read: then what it is given may hold some
                Rule.ASK -> Need(setOf(c), if (spec.confirm || read || strict) setOf(c) else emptySet())
            }
            else -> if (rule(c) == Rule.DENY) null else Need(setOf(c), if (strict) setOf(c) else asks(setOf(c)))
        }
    }

    /** Whether [m] has of the kind [c] nothing but what stands in the conversation the agent is beside. */
    private fun here(m: Message, c: Capability) = beside != null && c in Capability.MESSAGES && (c != Capability.ENCRYPTED || gate.beside(agent, beside) == true) && ToolJson.from(m, c).let { !it.isNullOrEmpty() && it.all { f -> f == beside } }

    /**
     * What was found for another agent or place, or is not allowed any longer, is left out, and so is what others wrote
     * after they had read it. The model's own words stay: it has them already. A summary of its own stays as long as
     * all that went into it is allowed; one that was written elsewhere only where all that there was then is. What another
     * agent of the group wrote is left out where this one may not read what it was made from; the user is asked where
     * they want to be. So it is with what the user gave before this agent was there, or ran where it does, and with
     * what was made from it: the user is asked once for all of that.
     */
    override fun outgoing(messages: List<Message>): List<Message> {
        var left = false
        val given = LinkedHashMap<String, String>().apply { messages.forEach { putAll(ToolJson.used(it)) } }
        val open = given.filterKeys { things?.had(it) == null }
        val yes = open.isNotEmpty() && things?.ask(open) == true
        val not = given.keys.filter { id -> if (id in open) !yes else things?.had(id) != true }.toSet()
        given.forEach { (id, name) -> if (id !in not) { files[id] = name; read = true; outside = true } }
        fun may(m: Message, kinds: Set<Capability>, own: Boolean) =
            kinds.all { r -> here(m, r) || (rule(r) == Rule.ALLOW || (rule(r) == Rule.ASK && own)) && among(m, r, whose(r), within) }
        return messages.map { one ->
            val used = ToolJson.used(one).keys
            val m = if (one.parts.isEmpty() || used.none { it in not }) one else { left = true; one.copy(parts = one.parts.map { if (it.id in not) Part("", Give.LEFT_OUT) else it }) }
            val lacks = ToolJson.things(one).isEmpty() && used.any { it in not }
            val found = ToolJson.reads(m)
            if (found.any { it in Capability.MESSAGES }) this.messages = true
            val name = if (group == null) null else ToolJson.agent(m)
            if (name != null) {
                val what = found.associateWith { ToolJson.from(m, it) }
                val no = found.any { !here(m, it) && (rule(it) == Rule.DENY || !among(m, it, whose(it), within)) }
                // what a tool of an MCP server gave another agent at this one's own place, that place has already
                val ask = what.filterKeys { !here(m, it) && rule(it) == Rule.ASK && (it != Capability.MCP || !agent.there(ToolJson.by(m))) }
                if (no) group!!.left(m, what)
                if (no || lacks || ask.isNotEmpty() && !group!!.hand(m, ask)) { left = true; return@map ToolJson.quotedNothing(m, JSONObject().put("agent", name).put("text", LEFT_OUT_OTHER).toString()) }
                others += name
            }
            if (group != null && ToolJson.isSummary(m)) others += ToolJson.agents(m)
            if (ToolJson.outside(m)) outside = true
            if (found.isNotEmpty()) read = true
            val own = agent.has(ToolJson.by(m))
            when {
                m.role == Message.TOOL -> if (lacks) { left = true; m.copy(content = LEFT_OUT, parts = emptyList()) } else if (may(m, found, own)) m else { left = true; withheld = true; m.copy(content = LEFT_OUT, parts = emptyList()) }
                ToolJson.isSummary(m) -> if (lacks) { left = true; m.copy(content = LEFT_OUT) } else if (may(m, if (own) ToolJson.inside(m) else found, own)) m else { left = true; withheld = true; m.copy(content = LEFT_OUT) }
                m.role == Message.ASSISTANT && left && !own ->
                    Message(m.role, if (m.content.isEmpty()) "" else LEFT_OUT, ToolJson.calls(ToolJson.calls(m).map { it.copy(arguments = "{}") }))
                else -> m
            }
        }
    }

    companion object {
        /** What stands where something was left out, for the model. */
        const val LEFT_OUT = "(Left out: it came from messages this model may not read)"
        const val LEFT_OUT_OTHER = "(Left out: this agent wrote it after reading what you may not read)"
        /** Whether what a tool message holds of the kind [c] is only of [people]; in doubt it is not. */
        fun among(m: Message, c: Capability, people: List<People>, within: (String, List<People>) -> Boolean): Boolean = among(ToolJson.from(m, c), c, people, within)
        /** [from]: its conversations; null when that is not known. */
        fun among(from: Set<String>?, c: Capability, people: List<People>, within: (String, List<People>) -> Boolean): Boolean =
            c !in Capability.MESSAGES || people.all { it.kind == People.Kind.EVERYONE } || from?.all { within(it, people) } == true

        private val SEARCHES = setOf(Capability.TEXTS, Capability.PHONE)
    }
}

/**
 * What an app that searches the AI chats may see of them: an answer can hold the messages it was made from, so a hit
 * in a chat after messages were read there is given only to an app that may search those messages itself, of all the
 * people they are from. What stands beside a conversation with people was made from its messages, the user's questions as
 * well ([ToolJson.marks]); what an MCP server gave does not count, as in any chat. What the user gave the agents is for
 * them alone: from there on an app finds nothing, until the agents forgot it ([cleared]: up to which messages they did).
 */
class Readback(private val gate: Gate, private val app: Subject, private val within: (String, List<People>) -> Boolean, private val cleared: (Long) -> List<Long> = { emptyList() }, private val chat: (Long) -> List<Stored>) {
    private val chats = HashMap<Long, List<Stored>>()
    private val gave = HashMap<Long, List<Long>>()

    /** Whether [message] of [chat] may be shown to the app. */
    fun may(chat: Long, message: Long): Boolean {
        if (app === Self) return true
        val all by lazy { this.chat(chat) }
        val since = cleared(chat).filter { it < message }.maxOrNull() ?: 0
        if (gave.getOrPut(chat) { all.filter { ToolJson.used(it.message).isNotEmpty() }.map { it.id } }.any { it in since + 1..message }) return false
        val reads = chats.getOrPut(chat) { all.filter { kinds(it.message).isNotEmpty() } }.filter { it.id <= message }
        return reads.flatMap { kinds(it.message).keys }.toSet().all { c ->
            // what Glance found, Glance has
            if (c == Capability.PHONE) (app as? AppSubject)?.glance == true else gate.now(app, c) == Rule.ALLOW &&
                listOf(gate.people(app, c)).let { p -> reads.all { m -> kinds(m.message).let { k -> c !in k || ToolGuard.among(k[c], c, p, within) } } }
        }
    }

    private fun kinds(m: Message): Map<Capability, Set<String>?> = if (ToolJson.marked(m)) ToolJson.marks(m) - Capability.MCP else ToolJson.reads(m).associateWith { ToolJson.from(m, it) }
}
