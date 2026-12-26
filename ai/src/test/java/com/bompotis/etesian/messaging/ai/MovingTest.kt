package com.bompotis.etesian.messaging.ai

import com.bompotis.etesian.messaging.access.AgentSubject
import com.bompotis.etesian.messaging.access.Aids
import com.bompotis.etesian.messaging.access.AppSubject
import com.bompotis.etesian.messaging.access.Capability
import com.bompotis.etesian.messaging.access.Chosen
import com.bompotis.etesian.messaging.access.Entry
import com.bompotis.etesian.messaging.access.Gate
import com.bompotis.etesian.messaging.access.Keep
import com.bompotis.etesian.messaging.access.People
import com.bompotis.etesian.messaging.access.Rule
import com.bompotis.etesian.messaging.access.Rules
import com.bompotis.etesian.messaging.access.subject
import java.io.IOException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** What was there before agents becomes agents, once, with what it was allowed and nothing more. */
class MovingTest {
    private class Disk(var text: String? = null, var broken: Boolean = false, var writes: Int = 0) : Keep {
        override fun load() = text
        override fun save(text: String) { if (broken) throw IOException("full"); this.text = text; writes++ }
    }

    private class Store(val loose: MutableMap<Long, Pair<String, String>> = LinkedHashMap()) : Moving.Book {
        val agents = ArrayList<Agent>(); val services = HashSet<String>(); val chats = HashMap<Long, String>(); var main: String? = null
        var fails = false
        override fun moved() = services.toSet()
        override fun agents() = agents.toList()
        override fun loose() = loose.map { Moving.Loose(it.key, it.value.first, it.value.second) }
        override fun move(agents: List<Agent>, services: Set<String>, chats: Map<Long, String>, main: String?) {
            if (fails) throw IOException("stopped")
            this.agents.removeAll { a -> agents.any { it.id == a.id } }; this.agents += agents
            this.services += services; this.chats += chats; loose.keys -= chats.keys
            if (this.main == null) this.main = main
        }
    }

    private val open = Backend("o", "openai", "OpenAI", "https://api.openai.com/v1", "gpt", "Be brief", tools = false)
    private val home = Backend("h", "ollama", "Home", "http://192.168.1.9:11434", "qwen")
    private val phone = Backend("p", "on_device", "On this phone", "", "gemma.litertlm")
    private val cc = Backend("c", "cloud_companion", "Cloud Companion", "companion:/phe/ai/v1", "nous/Hermes")
    private val all = listOf(open, home, phone, cc)
    private val at = "https://api.openai.com"
    private val anna = Chosen("0r1", "Anna", 7)
    private val glance = AppSubject("org.glance", "aa", "1", glance = true)

    private val disk = Disk()
    private val store = Store()
    private var time = 1L
    private fun gate() = Gate(disk, { 5L })
    private fun run(services: List<Backend> = all, default: String? = "h", gate: Gate = gate()) = Moving(gate, store) { time++ }.run(services, default, "Assistant") { _, m -> m }
    private fun rules(vararg e: Pair<String, Entry>) { disk.text = Rules(e.toMap()).toJson() }
    private fun rule(id: String, c: Capability): Rule = store.agents.first { it.id == id }.let { a -> gate().rule(a.on(all.first { it.id == a.service }).subject(), c) }
    private fun agent(id: String) = store.agents.first { it.id == id }

    @Test fun eachServiceBecomesAnAgent() {
        assertTrue(run())
        assertEquals(listOf("o", "h", "p", "c"), store.agents.map { it.id })
        assertEquals(Agent("o", "OpenAI", "o", "gpt", "Be brief", tools = false, created = 1), agent("o"))
        assertEquals("h", store.main)
        // from the released version, which knew no rules: what holds without a choice
        assertEquals(null, disk.text)
        assertEquals(Rule.ASK, rule("o", Capability.TEXTS)); assertEquals(Rule.ALLOW, rule("p", Capability.TEXTS)); assertEquals(Rule.DENY, rule("p", Capability.ENCRYPTED))
    }

    @Test fun aModelWithRulesOfItsOwnBecomesOneToo() {
        rules("service:o" to Entry(at, rules = mapOf(Capability.TEXTS to Rule.DENY, Capability.MCP to Rule.ALLOW), people = mapOf(Capability.CHATS to People.SAVED)),
            "model:o/gpt" to Entry(at, rules = mapOf(Capability.TEXTS to Rule.ALLOW)),
            "model:o/mini" to Entry(at, rules = mapOf(Capability.CHATS to Rule.ALLOW)),
            "model:o/task" to Entry(at, task = "Sum up"),
            // seen once, nothing decided
            "model:o/none" to Entry(at, name = "none"),
            glance.key to Entry("1", rules = mapOf(Capability.TEXTS to Rule.DENY)))
        assertTrue(run())
        val mini = Moving.id("o", "mini")
        assertEquals(setOf("o", mini, Moving.id("o", "task"), "h", "p", "c"), store.agents.map { it.id }.toSet())
        // the model in use over its service, as it was
        assertEquals(Rule.ALLOW, rule("o", Capability.TEXTS)); assertEquals(Rule.ALLOW, rule("o", Capability.MCP)); assertEquals(Rule.ASK, rule("o", Capability.CHATS))
        assertEquals(Rule.DENY, rule(mini, Capability.TEXTS)); assertEquals(Rule.ALLOW, rule(mini, Capability.CHATS))
        val s = agent(mini).on(open).subject()
        assertEquals(People.SAVED, gate().people(s, Capability.CHATS)); assertEquals("mini", agent(mini).model); assertEquals("Be brief", agent(mini).purpose)
        assertEquals("Sum up", gate().task(agent(Moving.id("o", "task")).on(open).subject()))
        // nothing of before is left, and nothing of others' was touched
        assertEquals(setOf(glance.key, "agent:o", "agent:$mini", "agent:" + Moving.id("o", "task")), gate().entries().keys)
        assertEquals(Rule.DENY, gate().rule(glance, Capability.TEXTS))
    }

    /** The same answer for every kind of old rule, for every model that gets an agent, as the old lookup gave. */
    @Test fun nobodyGetsMoreThanBefore() {
        val places = listOf(at, "https://elsewhere.example")
        val some = listOf(null, Rule.ALLOW, Rule.ASK, Rule.DENY)
        for (own in some) for (whole in some) for (ownAt in places) for (wholeAt in places) for (c in Capability.entries.filter { it.models }) {
            val old = mapOf("service:o" to Entry(wholeAt, rules = listOfNotNull(whole?.let { c to it }).toMap()),
                "model:o/gpt" to Entry(ownAt, rules = listOfNotNull(own?.let { c to it }).toMap()))
            disk.text = Rules(old).toJson(); store.agents.clear(); store.services.clear()
            run(listOf(open))
            fun kept(r: Rule?, stamp: String) = r?.takeIf { stamp == at || it == Rule.DENY }
            val before = kept(own, ownAt) ?: kept(whole, wholeAt) ?: AgentSubject("o", at, false).default(c)
            val expected = if (c == Capability.NEWS && kept(own, ownAt) != Rule.ALLOW) Rule.DENY else before
            assertEquals("$c own $own at $ownAt, service $whole at $wholeAt", expected, rule("o", c))
        }
    }

    @Test fun whatActsOnNewMessagesGoesOnAsTheAgent() {
        val people = mapOf(Capability.NEWS to People(People.Kind.CHOSEN, listOf(anna)))
        rules("model:h/llama" to Entry("http://192.168.1.9:11434", rules = mapOf(Capability.NEWS to Rule.ALLOW), people = people, task = "Say it short", aids = Aids(lookUp = true, alone = listOf(anna))),
            // at another address nothing was done, and nothing is
            "model:o/gpt" to Entry("https://old.example", rules = mapOf(Capability.NEWS to Rule.ALLOW), people = people, task = "x", aids = Aids(calendar = true, alone = listOf(anna))))
        run()
        val id = Moving.id("h", "llama")
        assertEquals(listOf("agent:$id"), gate().news())
        val who = agent(id).on(home).subject()
        assertEquals(Rule.ALLOW, gate().rule(who, Capability.NEWS)); assertEquals("Say it short", gate().task(who)); assertEquals(Aids(lookUp = true, alone = listOf(anna)), gate().aids(who))
        assertEquals(People(People.Kind.CHOSEN, listOf(anna)), gate().people(who, Capability.NEWS))
        assertEquals(Rule.DENY, rule("o", Capability.NEWS)); assertEquals(Aids.NONE, gate().aids(open.copy(agent = "o").subject()))
    }

    @Test fun behindAGatewayThePlaceIsWhoAnswers() {
        rules("service:c" to Entry("companion:", rules = mapOf(Capability.TEXTS to Rule.ALLOW, Capability.CHATS to Rule.DENY)))
        run()
        assertEquals(Rule.ALLOW, rule("c", Capability.TEXTS))
        val other = agent("c").copy(model = "openai/gpt").on(cc).subject()
        assertEquals(Rule.ASK, gate().rule(other, Capability.TEXTS)); assertEquals(Rule.DENY, gate().rule(other, Capability.CHATS))
    }

    @Test fun oldChatsGetTheAgentTheyWereHeldWith() {
        rules("model:o/mini" to Entry(at, rules = mapOf(Capability.CHATS to Rule.DENY)))
        store.loose += mapOf(1L to ("o" to "gpt"), 2L to ("o" to "mini"), 3L to ("o" to "gone-model"), 4L to ("removed" to "x"))
        run()
        assertEquals(mapOf(1L to "o", 2L to Moving.id("o", "mini"), 3L to "o", 4L to "h"), store.chats)
    }

    @Test fun chatsWithoutAnyServiceLeftAreStillSomebodys() {
        store.loose += mapOf(7L to ("removed" to "x"), 8L to ("removed" to "y"), 9L to ("other" to ""))
        run(emptyList(), null)
        assertEquals(listOf("Assistant"), store.agents.map { it.name }); assertEquals(setOf(7L, 8L, 9L), store.chats.keys); assertEquals(1, store.chats.values.toSet().size)
    }

    @Test fun twiceIsOnce() {
        rules("service:o" to Entry(at, rules = mapOf(Capability.TEXTS to Rule.ALLOW)), "model:o/mini" to Entry(at, rules = mapOf(Capability.TEXTS to Rule.DENY)))
        run()
        val agents = store.agents.toList(); val text = disk.text; val writes = disk.writes
        assertTrue(run()); assertEquals(agents, store.agents.toList()); assertEquals(text, disk.text); assertEquals(writes, disk.writes)
        // the user's own choices since then are not touched, nor is an agent they deleted made again
        gate().set(agent("o").on(open).subject(), mapOf(Capability.TEXTS to Rule.DENY)); store.agents.removeAll { it.id == "h" }
        run(); assertEquals(Rule.DENY, rule("o", Capability.TEXTS)); assertTrue(store.agents.none { it.id == "h" })
    }

    /** Stopped after each of its steps, and run again by a new process. */
    @Test fun stoppedHalfWayTheRestIsDoneLater() {
        val old = arrayOf("service:o" to Entry(at, rules = mapOf(Capability.TEXTS to Rule.DENY)), "model:o/mini" to Entry(at, rules = mapOf(Capability.TEXTS to Rule.ALLOW)))
        rules(*old); store.loose += 1L to ("o" to "mini"); run()
        val agents = store.agents.map { it.copy(created = 0) }; val text = gate().entries()

        // the rules are written, the agents are not
        val again = Store(mutableMapOf(1L to ("o" to "mini"))).also { it.fails = true }
        rules(*old)
        assertTrue(runCatching { Moving(gate(), again) { 1 }.run(all, "h", "Assistant") { _, m -> m } }.isFailure)
        assertTrue(again.agents.isEmpty()); assertTrue(gate().entries().keys.containsAll(listOf("service:o", "model:o/mini", "agent:o")))
        again.fails = false
        assertTrue(Moving(gate(), again) { 1 }.run(all, "h", "Assistant") { _, m -> m })
        assertEquals(agents, again.agents.map { it.copy(created = 0) }); assertEquals(text, gate().entries()); assertEquals(store.chats, again.chats)

        // the agents are there, the old rules still stand: they go, and what the user chose since then stays
        disk.text = Rules(gate().entries() + old.toMap()).toJson()
        assertTrue(Moving(gate(), again) { 1 }.run(all, "h", "Assistant") { _, m -> m }); assertEquals(text, gate().entries())
    }

    @Test fun whileTheRulesCannotBeReadOrWrittenNothingIsMoved() {
        disk.text = "{"
        assertFalse(run()); assertTrue(store.agents.isEmpty() && store.services.isEmpty())
        rules("service:o" to Entry(at, rules = mapOf(Capability.TEXTS to Rule.DENY))); disk.broken = true
        val g = gate(); assertFalse(run(gate = g)); assertTrue(store.agents.isEmpty()); assertEquals(setOf("service:o"), g.entries().keys)
        disk.broken = false; assertTrue(run()); assertEquals(Rule.DENY, rule("o", Capability.TEXTS))
    }

    @Test fun aServiceThatComesLaterIsMovedAndOneThatIsOnlyAServiceIsNot() {
        run(listOf(open)); store.services += "h"
        run(listOf(open, home, phone)); assertEquals(listOf("o", "p"), store.agents.map { it.id }); assertEquals("o", store.main)
    }
}
