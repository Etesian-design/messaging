package com.bompotis.etesian.messaging.access

import com.bompotis.etesian.messaging.access.AppSending.State
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Messages other apps send, and what they are told of new ones. */
class AppSendingTest {
    private class Memory : Keep { var t: String? = null; override fun load() = t; override fun save(text: String) { t = text } }
    private var time = 1_000_000_000L
    private val gate = Gate(Memory(), { time }).also { it.setOthers(true) }
    private val app = AppSubject("org.other", "bb", "1", foreign = true)
    private val other = AppSubject("org.more", "cc", "1", foreign = true)
    private val anna = Recipient("7", "Anna", "+30210", "SMS", Capability.TEXTS)
    private val bank = Recipient("9", "Bank", "+30900", "SMS", Capability.TEXTS)
    private var people: Map<String, Whom> = mapOf("+30210" to Whom.One(anna), "+30900" to Whom.One(bank), "7" to Whom.One(anna), "112" to Whom.None("Never to an emergency number"))
    private val sent = ArrayList<Triple<String, String, String>>()
    private var looked = 0
    private fun among(id: String, p: List<People>) = p.all { it.kind == People.Kind.EVERYONE || id == "7" }
    private val outbox = object : Outbox {
        override fun conversation(id: String) = people[id] ?: Whom.None("There is no such conversation")
        override fun person(words: String): Whom { looked++; return people[words] ?: Whom.None("There is no chat with that address") }
        override fun within(to: Recipient, people: List<People>) = among(to.conversation, people)
        override fun send(to: Recipient, text: String, by: String): String? { sent += Triple(to.address, text, by); return null }
    }
    private val listeners = Listeners(gate, { time }, ::among)
    private val sending = AppSending(gate, { outbox }, Sends(Memory(), { time }), { "Other" }, answering = listeners::answering)
    private fun send(to: String = "+30210", text: String = "Hello", a: AppSubject = app) = sending.send(a, "", to, text)
    private fun rules(vararg r: Pair<Capability, Rule>, a: AppSubject = app) = gate.set(a, mapOf(*r))
    private fun answer(q: Question, yes: Boolean) { assertTrue(gate.arrive(q.id)); assertEquals(q, gate.current()); assertTrue(gate.answer(q.id, yes)); sending.taken(q); sending.answered(q, yes) }

    @Test fun nothingUntilItIsLetAndNothingIsLearnt() {
        assertEquals(State.DENIED, send().state); assertEquals(State.DENIED, send("112").state); assertEquals(0, looked)
        // Etesian's own apps ask as well
        assertEquals(State.WAITING, sending.send(AppSubject("org.mine", "aa", "1"), "", "+30210", "Hello").state)
    }

    @Test fun aYesSendsThatMessageOnce() {
        rules(Capability.SEND to Rule.ASK); val a = send(); val q = a.question!!
        assertEquals(State.WAITING, sending.state(app, q.id)!!.state); assertNull(sending.state(other, q.id)); assertTrue(sent.isEmpty())
        answer(q, true); assertEquals(listOf(Triple("+30210", "Hello", "Other")), sent); assertEquals(State.SENT, sending.state(app, q.id)!!.state)
        // the next one is another question, the same words as well
        val again = send().question!!; assertTrue(again.id != q.id); assertEquals(1, sent.size)
        answer(again, false); assertEquals(State.DENIED, sending.state(app, again.id)!!.state); assertEquals(1, sent.size); assertNotNull(send().question)
    }

    @Test fun onlyTheLastOneIsAskedAboutAndNotForLong() {
        rules(Capability.SEND to Rule.ASK); val one = send(text = "one").question!!; val two = send(text = "two").question!!
        assertFalse(gate.arrive(one.id)); assertEquals(State.DENIED, sending.state(app, one.id)!!.state)
        time += Gate.QUESTION_MS + 1; assertFalse(gate.arrive(two.id)); assertEquals(State.DENIED, sending.state(app, two.id)!!.state)
    }

    @Test fun aRuleChangedWhileAskingCounts() {
        rules(Capability.SEND to Rule.ASK); val q = send().question!!; gate.arrive(q.id); gate.answer(q.id, true)
        rules(Capability.SEND to Rule.DENY); sending.answered(q, true); assertTrue(sent.isEmpty()); assertEquals(State.DENIED, sending.state(app, q.id)!!.state)
    }

    @Test fun allowedItGoesByItselfButNotForAnAppThatReads() {
        rules(Capability.SEND to Rule.ALLOW); gate.setPeople(app, mapOf(Capability.SEND to People.EVERYONE)); assertEquals(State.SENT, send().state)
        rules(Capability.TEXTS to Rule.ASK); assertEquals(setOf(Caution.READ), (send().question!!.then as Letter).cautions)
        rules(Capability.TEXTS to Rule.DENY); people = mapOf("+30210" to Whom.One(anna.copy(cautions = setOf(Caution.COSTS)))); assertEquals(State.WAITING, send().state)
        assertEquals(1, sent.size)
    }

    @Test fun severalInAShortTimeAsk() {
        rules(Capability.SEND to Rule.ALLOW); repeat(Sending.FEW) { assertEquals(State.SENT, send().state) }
        assertEquals(setOf(Caution.MANY), (send().question!!.then as Letter).cautions)
        repeat(20) { time += Sending.SHORT_WHILE + 1; send() }; assertEquals(5, sent.size)
    }

    @Test fun onlyThePeopleChosenAndNoNamesAreTried() {
        rules(Capability.SEND to Rule.ALLOW); assertEquals(State.DENIED, send("+30900").state)
        looked = 0; for (n in listOf("Anna", "Bob Stone", "", "+", "Anna 7")) assertEquals(State.FAILED, send(n).state); assertEquals(0, looked)
        assertEquals("Nobody can be written to there", send("somebody@example.org").why); assertEquals("Nobody can be written to there", sending.send(app, "55", "", "Hi").why)
        assertEquals("Never to an emergency number", send("112").why); assertTrue(sent.isEmpty())
        assertEquals(State.SENT, sending.send(app, "7", "", "Hi").state)
    }

    // ---- being told ----

    private fun told(id: String = "7", kind: Capability = Capability.TEXTS) = listeners.of(id, kind) { p -> listOf(app, other).firstOrNull { it.pkg == p } }

    @Test fun toldOnlyWhenAllowedAndWithoutWordsUnlessItMayReadThem() {
        gate.setTask(app, "org.other/.R"); assertFalse(listeners.any())
        rules(Capability.SEND to Rule.ASK); gate.setTask(app, "org.other/.R"); assertTrue(told().isEmpty())
        rules(Capability.NEWS to Rule.ASK); assertTrue(told().isEmpty())
        rules(Capability.NEWS to Rule.ALLOW); assertTrue(listeners.any())
        assertEquals(listOf("org.other/.R" to false), told().map { it.component to it.words }); assertTrue(told("9").isEmpty())
        // there is nobody to ask for the words
        rules(Capability.TEXTS to Rule.ASK); assertFalse(told().single().words)
        rules(Capability.TEXTS to Rule.ALLOW); assertTrue(told().single().words); assertFalse(told(kind = Capability.ENCRYPTED).single().words)
        gate.setPeople(app, mapOf(Capability.NEWS to People.EVERYONE)); assertFalse(told("9").single().words)
        gate.setOthers(false); assertTrue(told().isEmpty())
    }

    @Test fun whatItAnswersGoesByItselfForAWhile() {
        rules(Capability.SEND to Rule.ALLOW, Capability.NEWS to Rule.ALLOW, Capability.TEXTS to Rule.ALLOW); gate.setTask(app, "org.other/.R")
        gate.setPeople(app, mapOf(Capability.SEND to People.EVERYONE))
        assertEquals(State.WAITING, send().state); told(); assertEquals(State.SENT, send().state); assertEquals(State.WAITING, send("+30900").state)
        time += Listeners.ANSWER_MS + 1; assertEquals(State.WAITING, send().state)
    }

    @Test fun installedAnewItSaysAgainWhere() {
        rules(Capability.NEWS to Rule.ALLOW); gate.setTask(app, "org.other/.R")
        val anew = app.copy(stamp = "2"); gate.set(anew, mapOf(Capability.NEWS to Rule.ALLOW)); assertEquals("", gate.task(anew))
    }
}
