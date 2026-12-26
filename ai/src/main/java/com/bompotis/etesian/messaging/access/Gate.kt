package com.bompotis.etesian.messaging.access

import java.util.UUID

/** Where a text is kept: null when nothing was kept yet. Throws when it cannot be read or written. */
interface Keep {
    fun load(): String?
    fun save(text: String)
}

/** What an app may do now with the capabilities it needs: some allowed, some the user has to be asked about, some not. */
data class Verdict(val allowed: Set<Capability>, val ask: Set<Capability>, val denied: Set<Capability>)

/** A question for the user about an app: may it use [caps]? [then]: what goes on once the answer is yes. */
class Question(val id: String, val app: AppSubject, val caps: Set<Capability>, val then: Any?) {
    internal var askedAt = 0L
}

/**
 * The one place that says yes or no: subject × capability → [Rule]. Every way into Messaging asks here, each time, so a
 * changed rule holds at once.
 *
 * A capability it does not know, a subject it cannot tell, and rules it cannot read are all a no; only Messaging
 * itself ([Self]) is always let through. Another developer's app has nothing it did not ask for ([undecided]) and
 * nothing at all while the user does not let such apps in ([others]).
 *
 * An app that has to ask gets a [Question]; the user's yes holds for that app and that capability for [GRANT_MS] or
 * until the phone is locked, a no for [REFUSAL_MS]; but for a message to send, both are for that message alone ([Letter]). Both are in memory only: a new process asks again.
 */
class Gate(
    private val keep: Keep,
    /** Milliseconds that only go forward (not the wall clock). */
    private val now: () -> Long,
    /** Whether the phone is locked: nothing the user said yes to for a while holds then. */
    private val locked: () -> Boolean = { false },
) {
    companion object {
        const val GRANT_MS = 5 * 60_000L
        const val REFUSAL_MS = 10 * 60_000L
        /** A question nobody opened within this time is void: an app cannot save one up for later. */
        const val QUESTION_MS = 2 * 60_000L
    }

    private var rules: Rules? = null
    private val granted = HashMap<Pair<String, Capability>, Long>()
    private val refused = HashMap<Pair<String, Capability>, Long>()
    /** Questions handed out and not opened yet, and those on the screen: the first is shown, the others wait. */
    private val asked = LinkedHashMap<String, Question>()
    private val line = ArrayList<Question>()

    /** The rules; null when they cannot be read (tried again each time: the storage may not be there yet). */
    private fun rules(): Rules? {
        if (rules == null) rules = runCatching { keep.load()?.let { Rules.parse(it) } ?: Rules() }.getOrNull()
        return rules
    }

    /** Whether the rules can be read. While they cannot, everything is a no. */
    @Synchronized fun readable(): Boolean = rules() != null

    /** Everything back to how it was before the user decided anything: the way out when the rules cannot be read. */
    @Synchronized fun reset(): Boolean {
        granted.clear(); refused.clear()
        return write(Rules())
    }

    /** The new rules hold from now on, also when they could not be written (then false: they are gone with the process). */
    private fun write(r: Rules): Boolean { rules = r; return runCatching { keep.save(r.toJson()) }.isSuccess }

    // ---- the rules ----

    fun rule(who: Subject?, capability: String): Rule = Capability.of(capability)?.let { rule(who, it) } ?: Rule.DENY

    /** The rule now. Where there is nobody to ask ([Capability.NEWS]), asking is a no. */
    fun rule(who: Subject?, c: Capability): Rule = kept(who, c).let { if (c == Capability.NEWS && it == Rule.ASK) Rule.DENY else it }

    @Synchronized private fun kept(who: Subject?, c: Capability): Rule = when (who) {
        null -> Rule.DENY
        Self -> Rule.ALLOW
        is AppSubject -> rules()?.let { r ->
            when {
                !c.apps -> Rule.DENY
                who.foreign && !r.others -> Rule.DENY
                else -> own(r, who, c) ?: who.default(c)
            }
        } ?: Rule.DENY
        is AgentSubject -> if (!c.models) Rule.DENY else rules()?.let { own(it, who, c) ?: who.default(c) } ?: Rule.DENY
    }

    /** The rule kept for [who]. One given to another installation or place (its stamp) counts only when it [stays]. */
    private fun own(r: Rules, who: Subject, c: Capability): Rule? {
        val e = r.who[who.key] ?: return null
        return e.rules[c]?.takeIf { e.stamp == who.stamp || stays(who, it) }
    }

    /** What was refused stays refused; another developer's app is forgotten whole: it has nothing until it asks again. */
    private fun stays(who: Subject, r: Rule) = r == Rule.DENY && (who as? AppSubject)?.foreign != true

    /** The rule the user gave [who] itself for [c]; null while the default holds. */
    @Synchronized fun given(who: Subject, c: Capability): Rule? = rules()?.let { own(it, who, c) }

    /** Whose messages [who] gets of the kind [c]. */
    @Synchronized fun people(who: Subject, c: Capability): People = if (who === Self) People.EVERYONE else peopleGiven(who, c) ?: who.people(c)

    /** What the user chose for [who]; null while the default holds. */
    @Synchronized fun peopleGiven(who: Subject, c: Capability): People? {
        val e = (rules() ?: return People.NOBODY).who[who.key] ?: return null
        return e.people[c]?.takeIf { e.stamp == who.stamp || stays(who, it) }
    }

    /** A limit stays for another installation or place, as a refusal does. */
    private fun stays(who: Subject, p: People) = p.kind != People.Kind.EVERYONE && (who as? AppSubject)?.foreign != true

    /** Sets whose messages [who] gets of the kinds in [changes]; null takes the choice away. False when it could not be written. */
    fun setPeople(who: Subject, changes: Map<Capability, People?>, name: String = ""): Boolean = set(who, emptyMap(), name, changes)

    /** Sets [who]'s rules (and [people]); null takes one away (the default holds again). False when it could not be written. */
    @Synchronized fun set(who: Subject, changes: Map<Capability, Rule?>, name: String = "", people: Map<Capability, People?> = emptyMap()): Boolean {
        val r = rules() ?: return false
        val e = r.who[who.key]
        val left = e?.rules.orEmpty().filter { e?.stamp == who.stamp || stays(who, it.value) }.toMutableMap()
        val whose = e?.people.orEmpty().filter { e?.stamp == who.stamp || stays(who, it.value) }.toMutableMap()
        changes.forEach { (c, rule) -> if (rule == null) left.remove(c) else left[c] = rule }
        people.forEach { (c, p) -> if (p == null) whose.remove(c) else whose[c] = p }
        // what was answered was about the choice before
        (changes.keys + people.keys).forEach { c -> slot(who, c).let { granted.remove(it); refused.remove(it) } }
        val pkg = (who as? AppSubject)?.pkg ?: e?.pkg.orEmpty()
        return write(r.copy(who = r.who + (who.key to Entry(who.stamp, pkg, name.ifEmpty { e?.name.orEmpty() }, left,
            (who as? AppSubject)?.foreign == true, whose,
            // an app that was installed anew says again where it is told
            e?.task?.takeIf { who is AgentSubject || e.stamp == who.stamp }.orEmpty(),
            // what was given to it at another place, and to answer people it no longer hears of, is gone
            e?.aids?.takeIf { e.stamp == who.stamp }?.let { a -> a.copy(alone = if (left[Capability.NEWS] != Rule.ALLOW) emptyList()
                else a.alone.filter { it in whose[Capability.NEWS]?.chosen.orEmpty() }) } ?: Aids.NONE,
            e?.beside?.takeIf { e.stamp == who.stamp }.orEmpty()))))
    }

    /** "Remove all access": a no to everything [who] could be allowed. */
    @Synchronized fun denyAll(who: Subject, name: String = ""): Boolean {
        val r = rules() ?: return false
        rules = r.copy(who = r.who.mapValues { (k, e) -> if (k == who.key) e.copy(aids = Aids.NONE, beside = emptyMap()) else e })
        return set(who, Capability.entries.filter { if (who is AgentSubject) it.models else it.apps }.associateWith { Rule.DENY }, name)
    }

    // ---- new messages ----

    /** What the agent does with new messages, in the user's words; an app's component that is told of them. */
    @Synchronized fun task(who: Subject): String = rules()?.who?.get(who.key)?.task.orEmpty()
    @Synchronized fun setTask(who: Subject, task: String, name: String = ""): Boolean {
        val r = rules() ?: return false
        // an app has a place among the rules once it was decided about
        val e = r.who[who.key] ?: if (who is AgentSubject) Entry(who.stamp, name = name) else return false
        return write(r.copy(who = r.who + (who.key to e.copy(task = task))))
    }

    /** What [who] may use when a message arrives; nothing for an agent at another place than the one it was given for. */
    @Synchronized fun aids(who: AgentSubject): Aids = rules()?.who?.get(who.key)?.takeIf { it.stamp == who.stamp }?.aids ?: Aids.NONE

    /** False when it could not be written, or while [who] does not act on new messages. */
    @Synchronized fun setAids(who: AgentSubject, change: (Aids) -> Aids): Boolean {
        val r = rules() ?: return false
        val e = r.who[who.key]?.takeIf { rule(who, Capability.NEWS) == Rule.ALLOW && it.stamp == who.stamp } ?: return false
        return write(r.copy(who = r.who + (who.key to e.copy(aids = change(e.aids)))))
    }

    /** Lets [who] answer [to] by itself, or not any longer. No other agent does then: two would answer the same person. */
    @Synchronized fun setAlone(who: AgentSubject, to: Chosen, on: Boolean): Boolean {
        val r = rules() ?: return false
        if (on) rules = r.copy(who = r.who.mapValues { (k, e) -> if (k != who.key && k.startsWith(AgentSubject.PREFIX)) e.copy(aids = e.aids.copy(alone = e.aids.alone.filter { it.key != to.key })) else e })
        return setAids(who) { a -> a.copy(alone = a.alone.filter { it.key != to.key } + if (on) listOf(to) else emptyList()) }
    }

    /** Lets [who] act on new messages, or not any longer. */
    fun setNews(who: AgentSubject, on: Boolean, name: String = ""): Boolean = set(who, mapOf(Capability.NEWS to if (on) Rule.ALLOW else null), name)

    /**
     * The same for one contact, [of], as it is set beside a conversation with them. When it was off altogether it is on
     * for this one alone, whoever was chosen before. The last one gone, it is off.
     */
    @Synchronized fun setNews(who: AgentSubject, of: Chosen, on: Boolean, name: String = ""): Boolean {
        val was = if (rule(who, Capability.NEWS) == Rule.ALLOW) people(who, Capability.NEWS).chosen.filter { it.key != of.key } else emptyList()
        val now = if (on) was + of else was
        return set(who, mapOf(Capability.NEWS to if (now.isEmpty()) null else Rule.ALLOW), name, mapOf(Capability.NEWS to People(People.Kind.CHOSEN, now)))
    }

    /** The agents that act on new messages, by their subjects' keys, in the order they came. */
    @Synchronized fun news(): List<String> = rules()?.who?.entries?.filter { it.key.startsWith(AgentSubject.PREFIX) && it.value.rules[Capability.NEWS] == Rule.ALLOW }?.map { it.key }.orEmpty()

    // ---- beside a conversation with people ----

    /**
     * Whether the user let [who] read the conversation [key], where it runs now, and whether they said so knowing that it
     * is encrypted; null when they did not.
     */
    @Synchronized fun beside(who: AgentSubject, key: String): Boolean? = rules()?.who?.get(who.key)?.takeIf { it.stamp == who.stamp }?.beside?.get(key)

    /** [encrypted]: what [beside] says from now on; null takes it away. */
    @Synchronized fun setBeside(who: AgentSubject, key: String, encrypted: Boolean?, name: String = ""): Boolean {
        if (rules() == null) return false
        // what was given to it at another place goes first
        if (entries()[who.key]?.stamp != who.stamp && !set(who, emptyMap(), name)) return false
        val r = rules()!!
        val e = r.who.getValue(who.key)
        return write(r.copy(who = r.who + (who.key to e.copy(beside = if (encrypted == null) e.beside - key else e.beside + (key to encrypted)))))
    }

    /** The conversations [gone] names are not there any more. */
    @Synchronized fun forgetBeside(gone: (String) -> Boolean) {
        val r = rules() ?: return
        if (r.who.values.any { e -> e.beside.keys.any(gone) }) write(r.copy(who = r.who.mapValues { (_, e) -> e.copy(beside = e.beside.filterKeys { !gone(it) }) }))
    }

    /** Whether an agent can be beside a conversation: it [HERE] is; it [MAY], once the user says so; or what they said before is a no. */
    enum class Near { HERE, MAY, NOT_THIS_KIND, NOT_THESE_PEOPLE }

    /**
     * [kind]: of its messages, ENCRYPTED when any of the last is; [within]: whether everyone in it is among some people. "Don't
     * allow" goes before a yes for the conversation. For encrypted ones that is what holds until the user decides, and
     * here they decide: so only a no they said themselves counts.
     */
    fun near(who: AgentSubject, key: String, kind: Capability, within: (List<People>) -> Boolean): Near = when {
        (if (kind == Capability.ENCRYPTED) given(who, kind) else rule(who, kind)) == Rule.DENY || !readable() -> Near.NOT_THIS_KIND
        !within(listOf(people(who, kind))) -> Near.NOT_THESE_PEOPLE
        beside(who, key).let { it == true || it == false && kind != Capability.ENCRYPTED } -> Near.HERE
        else -> Near.MAY
    }

    /** Changes who has what as a whole ([com.bompotis.etesian.messaging.ai.Moving]). False, and nothing changed, when it could not be written. */
    @Synchronized fun move(change: (Map<String, Entry>) -> Map<String, Entry>): Boolean {
        val r = rules() ?: return false
        val n = r.copy(who = change(r.who))
        if (n != r && runCatching { keep.save(n.toJson()) }.isFailure) return false
        rules = n
        return true
    }

    /** Forgets what is kept about those [gone] names (an app that was removed, an agent that was deleted). */
    @Synchronized fun forget(gone: (String, Entry) -> Boolean) {
        val r = rules() ?: return
        val left = r.who.filterNot { gone(it.key, it.value) }
        if (left.size != r.who.size) write(r.copy(who = left))
    }

    /** What is kept, by subject key. */
    @Synchronized fun entries(): Map<String, Entry> = rules()?.who.orEmpty()

    /** Whether other developers' apps are let in at all. While not, what the user chose for them is kept and has no effect. */
    @Synchronized fun others(): Boolean = rules()?.others == true
    /** False when it could not be written. */
    @Synchronized fun setOthers(on: Boolean): Boolean {
        val r = rules() ?: return false
        granted.clear()
        return write(r.copy(others = on))
    }

    /**
     * What another developer's app asks for and the user has not decided yet. What was decided, a no as well, is not
     * asked again: the user changes it on the page.
     */
    @Synchronized fun undecided(app: AppSubject, caps: Set<Capability>): Set<Capability> =
        if (!others()) emptySet() else caps.filter { it.apps && given(app, it) == null }.toSet()

    /** An app was here: it is listed from now on, also when it holds nothing. Another developer's only once it was asked about. */
    @Synchronized fun seen(app: AppSubject, name: String) {
        if (app.foreign) return
        val r = rules() ?: return
        val e = r.who[app.key]
        if (e == null || e.name != name || e.stamp != app.stamp) set(app, emptyMap(), name)
    }

    // ---- apps: now, and asking ----

    private fun slot(who: Subject, c: Capability) = (who.key + "#" + who.stamp) to c

    /** The rule as it is this moment for an app: a yes or no the user gave a short while ago counts. */
    @Synchronized fun now(who: Subject?, c: Capability): Rule {
        val r = rule(who, c)
        if (r != Rule.ASK || who !is AppSubject) return r
        if (locked()) granted.clear()
        val t = now(); val k = slot(who, c)
        return when {
            (granted[k] ?: 0L) > t -> Rule.ALLOW
            (refused[k] ?: 0L) > t -> Rule.DENY
            else -> Rule.ASK
        }
    }

    /** What [who] may do of [caps] this moment. */
    @Synchronized fun check(who: Subject?, caps: Collection<Capability>): Verdict {
        val by = caps.groupBy { now(who, it) }
        fun of(r: Rule) = by[r].orEmpty().toSet()
        return Verdict(of(Rule.ALLOW), of(Rule.ASK), of(Rule.DENY))
    }

    /** The phone was locked, or its screen went off: nothing allowed for a while holds any longer. */
    @Synchronized fun lock() = granted.clear()

    /** Whether there is something to ask: for a message to send also where the rule is to allow ([AppSending] knows why). */
    private fun asks(app: AppSubject, c: Capability) = now(app, c).let { it == Rule.ASK || (c == Capability.SEND && it == Rule.ALLOW) }

    /** Whether the question [id] can still be answered. */
    @Synchronized fun waits(id: String): Boolean = line.any { it.id == id } || asked[id]?.let { now() - it.askedAt <= QUESTION_MS } == true

    /**
     * The question to put to the user about [caps]. An app that keeps asking for the same (Glance at each keystroke)
     * gets the same question. Null when there is nothing to ask.
     */
    @Synchronized fun question(app: AppSubject, caps: Set<Capability>, then: Any? = null): Question? {
        val open = caps.filter { asks(app, it) }.toSet()
        if (open.isEmpty()) return null
        val t = now()
        asked.values.removeIf { t - it.askedAt > QUESTION_MS }
        val q = asked.values.firstOrNull { it.app.key == app.key && it.app.stamp == app.stamp && it.caps == open && it.then == then }
            // of the messages an app wants sent the last one is asked about
            ?: Question(UUID.randomUUID().toString(), app, open, then).also {
                if (then is Letter) asked.values.removeIf { o -> o.app.key == app.key && o.then is Letter }
                asked[it.id] = it
            }
        q.askedAt = t
        return q
    }

    /** The question [id] came to the screen: it is shown when it is the only one, else it waits. False when it is void. */
    @Synchronized fun arrive(id: String?): Boolean {
        if (line.any { it.id == id }) return true
        val q = asked.remove(id ?: return false) ?: return false
        if (now() - q.askedAt > QUESTION_MS) return false
        // one app has one question on the screen, whatever else it asks for meanwhile
        if (line.any { it.app.key == q.app.key }) return false
        line += q
        return true
    }

    /** The question to show now; those settled in the meantime (a rule was set, the same was answered) are passed over. */
    @Synchronized fun current(): Question? {
        while (line.isNotEmpty()) {
            val q = line.first()
            if (q.caps.any { asks(q.app, it) }) return q
            line.removeAt(0)
        }
        return null
    }

    /** The user's answer to [id], for as long as it holds. False (nothing changed) when it is not the question shown. */
    @Synchronized fun answer(id: String, yes: Boolean): Boolean {
        val q = line.firstOrNull()?.takeIf { it.id == id } ?: return false
        line.removeAt(0)
        val until = now() + if (yes) GRANT_MS else REFUSAL_MS
        q.caps.filter { it != Capability.SEND }.forEach { c -> (if (yes) granted else refused)[slot(q.app, c)] = until }
        return true
    }
}
