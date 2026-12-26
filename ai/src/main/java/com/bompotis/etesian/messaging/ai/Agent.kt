package com.bompotis.etesian.messaging.ai

import com.bompotis.etesian.messaging.access.OldRules
import com.bompotis.etesian.messaging.access.AgentSubject
import com.bompotis.etesian.messaging.access.Entry
import com.bompotis.etesian.messaging.access.Gate
import com.bompotis.etesian.messaging.access.Place
import com.bompotis.etesian.messaging.access.subject
import java.security.MessageDigest

/**
 * An agent: a member of conversations as a contact is, that is a model. [purpose]: what it is for, in the user's words;
 * the model is given it with every request. [service]: the AI service ([Backend]) it runs on, which has the address and
 * the key; several agents can use one. An empty [model] is the service's own. [photo]: a file in files/agents/, empty
 * for the letter tile. [compact]: older parts of its conversation are summed up for it by themselves ([Memory]).
 * What it may do is kept with the rules, under its [id] ([AgentSubject]).
 */
data class Agent(val id: String, val name: String, val service: String, val model: String = "", val purpose: String = "",
                 val photo: String = "", val tools: Boolean = true, val compact: Boolean = true, val created: Long = 0) {
    /** The service [s] as this agent uses it: what every request is made from. */
    fun on(s: Backend): Backend = s.copy(label = name, model = model.ifEmpty { s.model }, systemPrompt = purpose, tools = tools, agent = id)
}

/** Who is in a conversation, and who wrote a message: the user, an agent or an app, as the store keeps them. */
object Who {
    const val USER = "user"
    fun agent(id: String) = AgentSubject.PREFIX + id
    /** The agent's id; null when it is somebody else. */
    fun agentOf(who: String): String? = if (who.startsWith(AgentSubject.PREFIX)) who.removePrefix(AgentSubject.PREFIX) else null
}

/**
 * Moves what was there before agents over to them: each AI service becomes an agent with the service's id, so that what
 * other apps remember stays good, and so does each other model of it that had rules of its own. They start with exactly
 * what the model could do until then ([OldRules]). Chats held before get the agent they were held with.
 *
 * The rules are written first and in one piece, then the agents and chats in one piece, then the old rules go. Stopped
 * anywhere, the next run does the rest with the same result: no agent is there before its refusals are. While the
 * rules cannot be read or written nothing is moved.
 */
class Moving(private val gate: Gate, private val book: Book, private val now: () -> Long = { System.currentTimeMillis() }) {
    /** A chat nobody has been found for yet, and what it was held with. */
    data class Loose(val chat: Long, val service: String, val model: String)

    /** Where agents and chats are kept ([ChatStore]). */
    interface Book {
        /** The services that have been seen to: they became agents, or were set up as services only. */
        fun moved(): Set<String>
        fun agents(): List<Agent>
        fun loose(): List<Loose>
        /** All of it or nothing. [main]: the agent apps and quick questions get, when there is none yet. */
        fun move(agents: List<Agent>, services: Set<String>, chats: Map<Long, String>, main: String?)
    }

    companion object {
        /** The same for the same model of the same service, however often it is asked. */
        fun id(service: String, model: String): String = service + "-" +
            MessageDigest.getInstance("SHA-256").digest("$service/$model".toByteArray()).take(4).joinToString("") { "%02x".format(it) }
    }

    /** False while the rules cannot be read or written. [nameless]: what an agent is called whose service is gone. */
    fun run(services: List<Backend>, default: String?, nameless: String, modelName: (Backend, String) -> String): Boolean {
        val moved = book.moved()
        val new = services.filter { it.id !in moved }
        val loose = book.loose()
        if (new.isEmpty() && loose.isEmpty()) return tidy(moved)
        if (!gate.readable()) return false
        val rules = gate.entries()
        val made = ArrayList<Pair<Agent, Entry>>()
        for (s in new) {
            val old = Place.address(s)
            fun make(id: String, name: String, model: String) {
                val a = Agent(id, name, s.id, model, s.systemPrompt, tools = s.tools, created = now())
                made += a to OldRules.entry(rules, s.id, model, old, a.on(s).subject(), name)
            }
            make(s.id, s.label.ifBlank { s.preset.name }, s.model)
            for (m in OldRules.models(rules, s.id)) if (m != s.model) make(id(s.id, m), modelName(s, m), m)
        }
        val given = made.associate { (a, e) -> AgentSubject.PREFIX + a.id to e }.filterValues { !OldRules.empty(it) }
        if (given.isNotEmpty() && !gate.move { it + given }) return false
        val there = book.agents()
        val agents = made.map { it.first }.toMutableList()
        // one that was removed in between is not made again by what it left behind
        fun find(c: Loose): String {
            val all = there + agents
            return (all.firstOrNull { it.service == c.service && it.model == c.model } ?: all.firstOrNull { it.id == c.service }
                ?: all.firstOrNull { it.service == c.service } ?: all.firstOrNull { it.id == default } ?: all.firstOrNull()
                ?: Agent(newId(c.service), nameless, "", created = now()).also { agents += it }).id
        }
        val chats = loose.associate { it.chat to find(it) }
        book.move(agents, new.map { it.id }.toSet(), chats, agents.firstOrNull { it.id == default }?.id ?: agents.firstOrNull()?.id)
        return tidy(moved + new.map { it.id })
    }

    private fun newId(service: String) = service.ifEmpty { Ai.newId() }

    /** The old rules of services that were seen to: nothing looks at them any more. */
    private fun tidy(moved: Set<String>): Boolean {
        if (gate.entries().keys.none { OldRules.of(it, moved) }) return true
        return gate.move { r -> r.filterKeys { !OldRules.of(it, moved) } }
    }
}
