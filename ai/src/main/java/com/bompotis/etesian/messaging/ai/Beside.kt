package com.bompotis.etesian.messaging.ai

import android.content.Context
import com.bompotis.etesian.messaging.access.Access
import com.bompotis.etesian.messaging.access.Capability
import com.bompotis.etesian.messaging.access.Gate
import com.bompotis.etesian.messaging.access.People
import com.bompotis.etesian.messaging.access.Rule
import com.bompotis.etesian.messaging.access.subject

/**
 * The agents beside a conversation with people ([Talk]): who is there, and the user's yes to it. An agent is there when
 * the user added it (it may read the conversation: [Gate.beside]), or because it acts on new messages of the one the
 * conversation is with; that is looked up in the agent's list of people each time, so both pages show the same. What
 * is said there is in the chat [ChatStore.beside]. Never on the main thread.
 */
object Beside {
    /** [asks]: it is there for new messages alone, and has to be let read the conversation before it can be asked. [news]: it acts on new messages here. */
    class Member(val agent: Agent, val name: String, val near: Gate.Near, val news: Boolean) { val asks get() = near != Gate.Near.HERE }

    /** Whether the agent can be asked there; NOT_THIS_KIND for one without a service as well. */
    fun near(ctx: Context, talk: Talk, agent: String): Gate.Near {
        val who = AgentStore.get(ctx, agent)?.let { AgentStore.on(ctx, it) }?.subject() ?: return Gate.Near.NOT_THIS_KIND
        return if (talk.closed) Gate.Near.NOT_THESE_PEOPLE else Access.gate.near(who, talk.key, talk.kind) { p -> Ai.talks?.within(talk.key, p) == true }
    }

    /** Whether [b]'s agent acts on new messages of the one [talk] is with. */
    fun news(talk: Talk, b: Backend): Boolean = talk.person != null && !talk.closed && b.subject().let { who ->
        Access.gate.rule(who, Capability.NEWS) == Rule.ALLOW && Access.gate.people(who, Capability.NEWS).let { p -> p.kind == People.Kind.CHOSEN && p.chosen.isNotEmpty() && Ai.talks?.within(talk.key, listOf(p)) == true }
    }

    fun members(ctx: Context, talk: Talk): List<Member> {
        if (talk.closed) return emptyList()
        val store = ChatStore.of(ctx)
        val chat = store.beside(talk.key)
        val there = if (chat == 0L) emptySet() else store.members(chat).filter { !it.gone }.map { it.agent }.toSet()
        val all = AgentStore.all(ctx).mapNotNull { a ->
            val b = AgentStore.on(ctx, a)
            val yes = b != null && Access.gate.beside(b.subject(), talk.key) != null
            val news = b != null && news(talk, b)
            if (yes || news || a.id in there && b == null) Triple(a, near(ctx, talk, a.id), news) else null
        }
        val names = (if (chat == 0L) emptyMap() else ChatEngine.names(ctx, chat)).let { known -> Round.names(all.map { it.first.id to it.first.name }) + known }
        return all.map { (a, near, news) -> Member(a, names.getValue(a.id), near, news) }
    }

    /** The user let [agent] read the conversation, [encrypted] or not, from now on. False when that could not be kept. */
    fun join(ctx: Context, key: String, agent: String, encrypted: Boolean): Boolean {
        val b = AgentStore.get(ctx, agent)?.let { AgentStore.on(ctx, it) } ?: return false
        if (!Access.gate.setBeside(b.subject(), key, encrypted, b.label)) return false
        ChatEngine.joins(ctx, ChatStore.of(ctx).beside(key, make = true), agent)
        return true
    }

    /** [agent] is not there any more, for new messages of this person neither. [words]: what it and the user wrote to each other goes as well. */
    fun leave(ctx: Context, talk: Talk, agent: String, words: Boolean) {
        val b = AgentStore.get(ctx, agent)?.let { AgentStore.on(ctx, it) }
        if (b != null) {
            Access.gate.setBeside(b.subject(), talk.key, null)
            if (news(talk, b)) setNews(talk, b, false)
        }
        left(ctx)
        val store = ChatStore.of(ctx)
        val chat = store.beside(talk.key).takeIf { it > 0 } ?: return
        ChatEngine.leaves(ctx, chat, agent)
        if (words) ChatEngine.deleteOf(ctx, chat, agent)
    }

    /** An agent left: what stands unsent where no agent can be asked any more goes. */
    internal fun left(ctx: Context) {
        val all = AgentStore.all(ctx).map { AgentStore.on(ctx, it) }
        Things.forget(ctx) { key -> all.none { it == null || Access.gate.beside(it.subject(), key) != null } }
    }

    /** Whether [b]'s agent acts on new messages of the one [talk] is with, wherever they write. */
    fun setNews(talk: Talk, b: Backend, on: Boolean): Boolean {
        val who = b.subject(); val gate = Access.gate
        if (on) return talk.person?.let { gate.setNews(who, it, true, b.label) } == true
        // the contact may have been chosen before it was joined with another: all that are this person go
        return gate.people(who, Capability.NEWS).chosen.filter { c -> c.key == talk.person?.key || Ai.talks?.within(talk.key, listOf(People(People.Kind.CHOSEN, listOf(c)))) == true }
            .all { gate.setNews(who, it, false, b.label) }
    }

    /** The conversations that [gone] names were deleted: what was said beside them goes with them, and the yes of the user. */
    fun forget(ctx: Context, gone: (String) -> Boolean) {
        ChatStore.of(ctx).besides().filterKeys(gone).values.forEach { ChatEngine.delete(ctx, it) }
        Things.forget(ctx, gone)
        Access.gate.forgetBeside(gone)
    }
}
