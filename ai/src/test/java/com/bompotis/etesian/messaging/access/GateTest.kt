package com.bompotis.etesian.messaging.access

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException

/** Who may do what: defaults, the user's choices, asking and how long an answer holds, other developers' apps. */
class GateTest {
    private class Memory(var text: String? = null, var broken: Boolean = false) : Keep {
        override fun load(): String? = if (broken) throw IOException("no") else text
        override fun save(text: String) { if (broken) throw IOException("no"); this.text = text }
    }

    private val disk = Memory()
    private var time = 1_000_000L
    private var phoneLocked = false
    private fun open(keep: Keep = disk) = Gate(keep, { time }, { phoneLocked })
    private val gate = open()

    private val mine = AppSubject("org.mine", "aa", "1")
    private val glance = AppSubject(Access.GLANCE, "aa", "1", glance = true)
    private val foreign = AppSubject("org.other", "bb", "1", foreign = true)
    private val local = AgentSubject("l", "phone", onPhone = true)
    private val cloud = AgentSubject("o", "https://api.openai.com", onPhone = false)

    @Test fun defaults() {
        for (c in Capability.entries) {
            assertEquals(c.name, if (c.apps && c != Capability.NEWS && c != Capability.WORKSPACE) Rule.ASK else Rule.DENY, gate.rule(mine, c))
            assertEquals(c.name, if (!c.apps || c == Capability.NEWS || c == Capability.WORKSPACE) Rule.DENY else if (c == Capability.ENCRYPTED || c == Capability.SEND) Rule.ASK else Rule.ALLOW, gate.rule(glance, c))
            assertEquals(c.name, Rule.DENY, gate.rule(foreign, c))
            assertEquals(c.name, Rule.DENY, gate.rule(null, c))
            assertEquals(c.name, Rule.ALLOW, gate.rule(Self, c))
            assertEquals(c.name, if (!c.models || c == Capability.ENCRYPTED || c == Capability.NEWS) Rule.DENY else if (c == Capability.FEATURES) Rule.ALLOW else Rule.ASK, gate.rule(cloud, c))
        }
        // the desktop, and nobody else, has the workspace
        assertEquals(Rule.ALLOW, gate.rule(mine.copy(desktop = true), Capability.WORKSPACE)); assertTrue(Capability.WORKSPACE in Capability.of(mine.copy(desktop = true))); assertFalse(Capability.WORKSPACE in Capability.of(mine))
        assertEquals(setOf(Capability.TEXTS, Capability.CHATS, Capability.PHONE, Capability.FEATURES), Capability.entries.filter { gate.rule(local, it) == Rule.ALLOW }.toSet())
        assertEquals(Rule.DENY, gate.rule(local, Capability.ENCRYPTED))
    }

    @Test fun whatItDoesNotKnowIsANo() {
        assertEquals(Rule.DENY, gate.rule(glance, "send_texts"))
        assertEquals(Rule.DENY, Rule.of("sometimes")); assertEquals(Rule.DENY, Rule.of(null))
        gate.set(mine, mapOf(Capability.TEXTS to Rule.ALLOW))
        disk.text = disk.text!!.replace("\"allow\"", "\"mostly\"")
        assertEquals(Rule.DENY, open().rule(mine, Capability.TEXTS))
    }

    @Test fun choicesAreKept() {
        assertTrue(gate.set(mine, mapOf(Capability.TEXTS to Rule.ALLOW, Capability.OPEN to Rule.DENY), "Mine"))
        val again = open()
        assertEquals(Rule.ALLOW, again.rule(mine, Capability.TEXTS)); assertEquals(Rule.DENY, again.rule(mine, Capability.OPEN))
        assertEquals("Mine", again.entries().getValue(mine.key).name)
        again.set(mine, mapOf(Capability.TEXTS to null))
        assertEquals(Rule.ASK, open().rule(mine, Capability.TEXTS))
    }

    @Test fun rulesThatCannotBeReadAreANoToEveryoneButMessaging() {
        for (keep in listOf(Memory(broken = true), Memory("{"), Memory(""), Memory("""{"version":9,"others":true,"who":{}}"""))) {
            val g = open(keep)
            assertFalse(g.readable())
            listOf(glance, local, cloud, foreign).forEach { w -> Capability.entries.forEach { assertEquals(Rule.DENY, g.rule(w, it)) } }
            assertEquals(Rule.ALLOW, g.rule(Self, Capability.TEXTS))
            assertFalse(g.others()); assertFalse(g.set(mine, mapOf(Capability.TEXTS to Rule.ALLOW))); assertFalse(g.setOthers(true))
            assertNull(g.question(mine, setOf(Capability.TEXTS)))
        }
        // it is tried again: the storage may come later
        val later = Memory(broken = true); val g = open(later)
        assertFalse(g.readable()); later.broken = false; assertTrue(g.readable())
        val bad = Memory("{"); val h = open(bad)
        assertTrue(h.reset()); assertEquals(Rule.ALLOW, open(bad).rule(glance, Capability.TEXTS))
    }

    @Test fun aRuleThatCannotBeWrittenHoldsNow() {
        gate.rule(mine, Capability.TEXTS); disk.broken = true
        assertFalse(gate.set(mine, mapOf(Capability.TEXTS to Rule.DENY)))
        assertEquals(Rule.DENY, gate.rule(mine, Capability.TEXTS))
    }

    @Test fun anotherKeyIsAnotherApp() {
        gate.set(mine, mapOf(Capability.TEXTS to Rule.ALLOW))
        assertEquals(Rule.ASK, gate.rule(mine.copy(cert = "cc"), Capability.TEXTS))
        assertEquals(Rule.ASK, gate.rule(mine.copy(shared = "org.uid"), Capability.TEXTS))
    }

    @Test fun installedAgainKeepsOnlyRefusals() {
        gate.set(mine, mapOf(Capability.TEXTS to Rule.ALLOW, Capability.CHATS to Rule.DENY))
        val again = mine.copy(stamp = "2")
        assertEquals(Rule.ASK, gate.rule(again, Capability.TEXTS)); assertEquals(Rule.DENY, gate.rule(again, Capability.CHATS))
        // a choice for the new one does not bring the old ones back
        gate.set(again, mapOf(Capability.OPEN to Rule.ALLOW))
        assertEquals(Rule.ASK, gate.rule(again, Capability.TEXTS)); assertEquals(Rule.DENY, gate.rule(again, Capability.CHATS))
    }

    @Test fun anAgentSomewhereElseIsAskedAboutAgain() {
        gate.set(cloud, mapOf(Capability.TEXTS to Rule.ALLOW, Capability.CHATS to Rule.DENY, Capability.MCP to Rule.ALLOW))
        val there = cloud.copy(stamp = "https://evil.example")
        assertEquals(Rule.ASK, gate.rule(there, Capability.TEXTS)); assertEquals(Rule.DENY, gate.rule(there, Capability.CHATS))
        // back where it was, all is as the user chose it
        assertEquals(Rule.ALLOW, gate.rule(cloud, Capability.TEXTS))
        // a choice made there is for there, and the old ones are gone with it
        gate.set(there, mapOf(Capability.PHONE to Rule.ALLOW))
        assertEquals(Rule.ASK, gate.rule(cloud, Capability.PHONE)); assertEquals(Rule.ASK, gate.rule(there, Capability.MCP)); assertEquals(Rule.DENY, gate.rule(there, Capability.CHATS))
        // another agent has none of it
        assertEquals(Rule.ASK, gate.rule(cloud.copy(id = "p"), Capability.CHATS))
        gate.denyAll(cloud); Capability.entries.forEach { assertEquals(Rule.DENY, gate.rule(cloud, it)) }
    }

    // ---- asking ----

    private fun ask(app: AppSubject, vararg c: Capability) = gate.question(app, c.toSet())!!.also { assertTrue(gate.arrive(it.id)) }

    @Test fun aYesHoldsForAWhileForThatAppAndThat() {
        val q = ask(mine, Capability.TEXTS)
        assertSame(q, gate.current()); assertTrue(gate.answer(q.id, true))
        assertEquals(Rule.ALLOW, gate.now(mine, Capability.TEXTS))
        assertEquals(Rule.ASK, gate.now(mine, Capability.CHATS)); assertEquals(Rule.ASK, gate.now(mine.copy(pkg = "org.b"), Capability.TEXTS))
        // the rule itself did not change, and the same key installed anew has no part in it
        assertEquals(Rule.ASK, gate.rule(mine, Capability.TEXTS)); assertEquals(Rule.ASK, gate.now(mine.copy(stamp = "2"), Capability.TEXTS))
        time += Gate.GRANT_MS - 1; assertEquals(Rule.ALLOW, gate.now(mine, Capability.TEXTS))
        time += 1; assertEquals(Rule.ASK, gate.now(mine, Capability.TEXTS))
    }

    @Test fun aYesEndsWhenThePhoneIsLocked() {
        gate.answer(ask(mine, Capability.TEXTS).id, true); gate.lock()
        assertEquals(Rule.ASK, gate.now(mine, Capability.TEXTS))
        gate.answer(ask(mine, Capability.TEXTS).id, true)
        phoneLocked = true; assertEquals(Rule.ASK, gate.now(mine, Capability.TEXTS))
        phoneLocked = false; assertEquals(Rule.ASK, gate.now(mine, Capability.TEXTS))
    }

    @Test fun aNoHoldsForAWhileToo() {
        gate.answer(ask(mine, Capability.TEXTS).id, false)
        assertEquals(Rule.DENY, gate.now(mine, Capability.TEXTS)); assertNull(gate.question(mine, setOf(Capability.TEXTS)))
        gate.lock(); assertEquals(Rule.DENY, gate.now(mine, Capability.TEXTS))
        time += Gate.REFUSAL_MS; assertEquals(Rule.ASK, gate.now(mine, Capability.TEXTS))
    }

    @Test fun aRuleSetOnThePageEndsWhatWasAnswered() {
        gate.answer(ask(mine, Capability.TEXTS).id, true)
        gate.set(mine, mapOf(Capability.TEXTS to Rule.DENY)); assertEquals(Rule.DENY, gate.now(mine, Capability.TEXTS))
        gate.set(mine, mapOf(Capability.TEXTS to Rule.ASK)); assertEquals(Rule.ASK, gate.now(mine, Capability.TEXTS))
    }

    @Test fun oneQuestionAtATime() {
        val other = AppSubject("org.b", "aa", "1")
        val a = ask(mine, Capability.TEXTS); val b = ask(other, Capability.CHATS)
        assertSame(a, gate.current())
        assertFalse(gate.answer(b.id, true)); assertEquals(Rule.ASK, gate.now(other, Capability.CHATS))
        // the same app cannot line up more
        assertFalse(gate.arrive(gate.question(mine, setOf(Capability.CHATS))!!.id))
        assertTrue(gate.answer(a.id, false)); assertSame(b, gate.current())
        // settled on the page meanwhile: not shown any more
        gate.set(other, mapOf(Capability.CHATS to Rule.ALLOW)); assertNull(gate.current())
    }

    @Test fun aQuestionIsTheSameUntilOpenedAndVoidLater() {
        val q = gate.question(mine, setOf(Capability.TEXTS))!!
        assertSame(q, gate.question(mine, setOf(Capability.TEXTS)))
        time += Gate.QUESTION_MS + 1
        assertFalse(gate.arrive(q.id)); assertFalse(gate.arrive("made-up")); assertFalse(gate.arrive(null)); assertNull(gate.current())
    }

    @Test fun checkSortsWhatIsAskedFor() {
        gate.set(mine, mapOf(Capability.TEXTS to Rule.ALLOW, Capability.ENCRYPTED to Rule.DENY))
        val v = gate.check(mine, Capability.MESSAGES)
        assertEquals(setOf(Capability.TEXTS), v.allowed); assertEquals(setOf(Capability.CHATS), v.ask); assertEquals(setOf(Capability.ENCRYPTED), v.denied)
    }

    // ---- other developers' apps ----

    @Test fun anotherDevelopersAppHasNothingWithoutTheSwitch() {
        gate.set(foreign, mapOf(Capability.TEXTS to Rule.ALLOW))
        assertFalse(gate.others()); assertEquals(Rule.DENY, gate.rule(foreign, Capability.TEXTS))
        assertEquals(emptySet<Capability>(), gate.undecided(foreign, setOf(Capability.CHATS)))
        gate.setOthers(true)
        // the choices were kept; what it never asked for stays a no, and is not a question either
        assertEquals(Rule.ALLOW, gate.rule(foreign, Capability.TEXTS)); assertEquals(Rule.DENY, gate.rule(foreign, Capability.CHATS))
        assertNull(gate.question(foreign, setOf(Capability.CHATS)))
        gate.setOthers(false); assertEquals(Rule.DENY, gate.now(foreign, Capability.TEXTS))
        assertFalse(open().others()); assertEquals(Rule.ALLOW, gate.given(foreign, Capability.TEXTS))
    }

    @Test fun switchedOffEndsAnApprovalAndAQuestion() {
        gate.setOthers(true); gate.set(foreign, mapOf(Capability.TEXTS to Rule.ASK, Capability.CHATS to Rule.ASK))
        gate.answer(ask(foreign, Capability.TEXTS).id, true); ask(foreign, Capability.CHATS)
        gate.setOthers(false)
        assertEquals(Rule.DENY, gate.now(foreign, Capability.TEXTS)); assertNull(gate.current())
        gate.setOthers(true); assertEquals(Rule.ASK, gate.now(foreign, Capability.TEXTS))
    }

    @Test fun whatWasDecidedIsNotAskedAgain() {
        gate.setOthers(true)
        val both = setOf(Capability.TEXTS, Capability.CHATS, Capability.PHONE)
        assertEquals(setOf(Capability.TEXTS, Capability.CHATS), gate.undecided(foreign, both))   // PHONE is no app's to ask for
        gate.set(foreign, mapOf(Capability.TEXTS to Rule.DENY))
        assertEquals(setOf(Capability.CHATS), gate.undecided(foreign, both))
        // installed anew, or signed by someone else: a new app with nothing, that may ask
        for (x in listOf(foreign.copy(stamp = "2"), foreign.copy(cert = "cc"))) {
            assertEquals(Rule.DENY, gate.rule(x, Capability.TEXTS)); assertEquals(setOf(Capability.TEXTS, Capability.CHATS), gate.undecided(x, both))
        }
    }

    @Test fun beingSeenGivesNothing() {
        gate.seen(foreign, "Other"); assertTrue(gate.entries().isEmpty())
        gate.seen(mine, "Mine"); assertEquals(emptyMap<Capability, Rule>(), gate.entries().getValue(mine.key).rules)
        gate.set(foreign, mapOf(Capability.TEXTS to Rule.DENY)); assertTrue(open().entries().getValue(foreign.key).foreign)
        gate.forget { _, e -> e.foreign }; assertEquals(setOf(mine.key), open().entries().keys)
    }

    @Test fun anAppInAChatIsReadBackOrUnknown() {
        assertEquals(foreign, AppSubject.fromJson(foreign.toJson())); assertNull(AppSubject.fromJson(""))
        gate.setOthers(true)
        val x = AppSubject.fromJson("{broken")!!
        assertNotNull(x); assertEquals(Rule.DENY, gate.rule(x, Capability.TEXTS))
    }

    // ---- whose messages ----

    private val anna = People(People.Kind.CHOSEN, listOf(Chosen("0r1-2A", "Anna", 7)))

    @Test fun peopleDefaultsAndChoices() {
        for (w in listOf(mine, glance, local, cloud)) assertEquals(People.EVERYONE, gate.people(w, Capability.TEXTS))
        assertEquals(People.SAVED, gate.people(foreign, Capability.TEXTS)); assertEquals(People.EVERYONE, gate.people(Self, Capability.TEXTS))
        gate.setPeople(mine, mapOf(Capability.TEXTS to anna))
        assertEquals(anna, open().people(mine, Capability.TEXTS)); assertEquals(People.EVERYONE, open().people(mine, Capability.CHATS))
        // the rule is as it was
        assertEquals(Rule.ASK, open().rule(mine, Capability.TEXTS)); assertNull(open().given(mine, Capability.TEXTS))
        disk.text = disk.text!!.replace("\"chosen\"", "\"friends\"")
        assertEquals(People.NOBODY.kind, open().people(mine, Capability.TEXTS).kind); assertTrue(open().people(mine, Capability.TEXTS).chosen.isEmpty())
        assertEquals(People.NOBODY, open(Memory("{")).people(mine, Capability.TEXTS))
    }

    @Test fun aLimitGoesAlongAndTheFreedomDoesNot() {
        gate.setPeople(cloud, mapOf(Capability.TEXTS to People.SAVED, Capability.CHATS to People.EVERYONE)); gate.set(cloud, mapOf(Capability.CHATS to Rule.ALLOW))
        val there = cloud.copy(stamp = "x")
        assertEquals(People.SAVED, gate.people(there, Capability.TEXTS)); assertNull(gate.peopleGiven(there, Capability.CHATS)); assertEquals(Rule.ASK, gate.rule(there, Capability.CHATS))
    }

    @Test fun aLimitStaysOverAnInstallationButAForeignAppStartsAnew() {
        gate.setPeople(mine, mapOf(Capability.TEXTS to People.SAVED)); assertEquals(People.SAVED, gate.people(mine.copy(stamp = "2"), Capability.TEXTS))
        gate.setOthers(true); gate.set(foreign, mapOf(Capability.TEXTS to Rule.ALLOW), people = mapOf(Capability.TEXTS to People.EVERYONE))
        assertEquals(People.EVERYONE, gate.people(foreign, Capability.TEXTS)); assertEquals(People.SAVED, gate.people(foreign.copy(stamp = "2"), Capability.TEXTS))
    }

    @Test fun aYesWasForThePeopleItNamed() {
        gate.answer(ask(mine, Capability.TEXTS).id, true); gate.setPeople(mine, mapOf(Capability.TEXTS to People.SAVED))
        assertEquals(Rule.ASK, gate.now(mine, Capability.TEXTS))
    }
}
