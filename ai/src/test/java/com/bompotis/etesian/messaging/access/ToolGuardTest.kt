package com.bompotis.etesian.messaging.access

import com.bompotis.etesian.messaging.ai.Message
import com.bompotis.etesian.messaging.ai.PhoneTools
import com.bompotis.etesian.messaging.ai.Stored
import com.bompotis.etesian.messaging.ai.ToolCall
import com.bompotis.etesian.messaging.ai.ToolJson
import com.bompotis.etesian.messaging.ai.ToolResult
import com.bompotis.etesian.messaging.ai.ToolSpec
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** What stands between a model and the tools, and what an app may read back of a chat. */
class ToolGuardTest {
    private val gate = Gate(object : Keep { var t: String? = null; override fun load() = t; override fun save(text: String) { t = text } }, { 5L })
    private val cloud = ModelSubject("o", "gpt", "https://api.openai.com", false)
    private val local = ModelSubject("l", "gemma", "phone", true)
    private val app = AppSubject("org.mine", "aa", "1")
    private var kinds = setOf(Capability.TEXTS)
    private val asked = ArrayList<ToolQuestion>()
    private val uses = ArrayList<Pair<Set<Capability>, Boolean>>()
    private var reply = Reply.YES
    private var scope = Scope.NONE
    /** Who is among whom: "conversation" to the kinds of people it is of. */
    private val of = HashMap<String, Set<People.Kind>>()
    private val within = { id: String, p: List<People> -> p.all { it.kind == People.Kind.EVERYONE || it.kind in of[id].orEmpty() } }

    private fun guard(m: ModelSubject = cloud, by: AppSubject? = null, answer: (ToolQuestion) -> Reply = { reply }) =
        ToolGuard(gate, m, by, { kinds }, { q -> asked += q; answer(q) }, within, { c, y -> uses += c to y })
    private fun spec(name: String, c: Capability?, confirm: Boolean = false, free: Boolean = false) =
        ToolSpec(name, "", ToolSpec.schema(emptyMap()), c, confirm, free)
    private val search = spec(PhoneTools.SEARCH_MESSAGES, Capability.TEXTS)
    private val phone = spec(PhoneTools.SEARCH, Capability.PHONE)
    private val reads = spec("s__read", Capability.MCP)
    private val writes = spec("s__write", Capability.MCP, confirm = true)
    private fun call(s: ToolSpec, args: String = "{}") = ToolCall("1", s.name, args)
    private fun ToolGuard.go(s: ToolSpec, args: String = "{}") = (check(call(s, args), s) as? Decision.Go)?.scope?.also { scope = it }?.caps

    @Test fun aSearchAsksFirstAndTheAnswerIsForOneSearch() {
        val g = guard()
        assertEquals(setOf(Capability.TEXTS), g.go(search)); assertEquals(1, asked.size); assertTrue(asked[0].always)
        g.go(search); assertEquals(2, asked.size)
        reply = Reply.NO; assertEquals(null, g.go(search)); assertEquals(setOf(Capability.TEXTS) to false, uses.last())
    }

    @Test fun alwaysHoldsFromThenOnForThisModelOnly() {
        reply = Reply.ALWAYS; val g = guard()
        g.go(search); g.go(search); assertEquals(1, asked.size)
        assertEquals(Rule.ALLOW, gate.rule(cloud, Capability.TEXTS)); assertEquals(Rule.ASK, gate.rule(cloud.copy(model = "x"), Capability.TEXTS))
    }

    @Test fun onThePhoneNothingIsAsked() {
        assertEquals(setOf(Capability.TEXTS), guard(local).go(search)); assertTrue(asked.isEmpty())
    }

    @Test fun kindsThatAreNotAllowedAreLeftOut() {
        kinds = Capability.MESSAGES
        assertEquals(setOf(Capability.TEXTS, Capability.CHATS), guard().go(search))
        assertEquals(setOf(Capability.TEXTS, Capability.CHATS), asked.single().caps)
        gate.set(cloud, mapOf(Capability.TEXTS to Rule.DENY, Capability.CHATS to Rule.DENY))
        assertFalse(guard().offers(search)); assertEquals(null, guard().go(search)); assertEquals(1, asked.size)
    }

    @Test fun aRuleChangedWhileAskingCounts() {
        val g = guard(answer = { gate.set(cloud, mapOf(Capability.TEXTS to Rule.DENY)); Reply.YES })
        assertEquals(null, g.go(search))
    }

    @Test fun aToolThatNamesNothingIsNotRun() {
        val s = spec("new", null)
        assertFalse(guard().offers(s)); assertEquals(null, guard().go(s)); assertTrue(guard().offers(spec("time", null, free = true)))
    }

    @Test fun anAppGetsNoMoreThroughTheAssistantThanItself() {
        gate.set(app, mapOf(Capability.TEXTS to Rule.DENY))
        assertFalse(guard(local, app).offers(search)); assertEquals(null, guard(local, app).go(search))
        gate.set(app, mapOf(Capability.TEXTS to Rule.ASK))
        guard(local, app).go(search); assertEquals(1, asked.size)
        // it is the app's rule that asks: a yes to the model for good would not be the answer
        assertFalse(asked.single().always)
        gate.set(app, mapOf(Capability.TEXTS to Rule.ALLOW))
        assertEquals(setOf(Capability.TEXTS), guard(local, app).go(search)); assertEquals(1, asked.size)
        gate.set(local, mapOf(Capability.TEXTS to Rule.DENY)); assertEquals(null, guard(local, app).go(search))
    }

    @Test fun anotherDevelopersChatStopsWithTheSwitch() {
        val f = AppSubject("org.f", "bb", "1", foreign = true)
        gate.setOthers(true); gate.set(f, mapOf(Capability.TEXTS to Rule.ALLOW))
        val g = guard(local, f); assertTrue(g.offers(search))
        gate.setOthers(false); assertEquals(null, g.go(search))
    }

    @Test fun aServersReadingToolAsksOnceMessagesWereRead() {
        val g = guard()
        g.go(reads); assertTrue(asked.isEmpty()); g.go(writes); assertEquals(1, asked.size); assertFalse(asked[0].always)
        g.go(search); asked.clear(); g.go(reads); assertEquals(1, asked.size)
        // read in an earlier turn of the chat
        asked.clear(); val later = guard(); later.outgoing(listOf(found(Capability.TEXTS, cloud))); later.go(reads); assertEquals(1, asked.size)
        gate.set(cloud, mapOf(Capability.MCP to Rule.ALLOW)); asked.clear(); later.go(writes); assertTrue(asked.isEmpty())
        gate.set(cloud, mapOf(Capability.MCP to Rule.DENY)); assertEquals(null, later.go(reads)); assertFalse(later.offers(reads))
    }

    @Test fun notificationsNeedEveryKindOfMessage() {
        kinds = Capability.MESSAGES   // encrypted ones are a no by default
        assertEquals(setOf(Capability.PHONE), guard(local).go(phone))
        assertEquals(null, guard(local).go(phone, """{"kinds":"notifications"}"""))
        kinds = setOf(Capability.TEXTS)
        assertEquals(setOf(Capability.PHONE, Capability.TEXTS), guard(local).go(phone))
        gate.set(cloud, mapOf(Capability.PHONE to Rule.ALLOW))
        guard().go(phone); assertEquals(setOf(Capability.TEXTS), asked.single().caps)
        asked.clear(); guard().go(phone, """{"kinds":"contacts"}"""); assertTrue(asked.isEmpty())
    }

    private fun found(c: Capability, by: ModelSubject) = ToolJson.result(ToolCall("1", PhoneTools.SEARCH_MESSAGES, "{}"), ToolResult("the PIN is 1234", reads = setOf(c)), by = by.destination)
    private fun said(text: String, by: ModelSubject) = Message(Message.ASSISTANT, text, ToolJson.by("", by.destination))

    @Test fun whatOneModelFoundIsNotSentToAnother() {
        val chat = listOf(Message(Message.USER, "pin?"), said("I look", local), found(Capability.TEXTS, local), said("It is 1234", local), Message(Message.USER, "thanks"))
        val g = guard()
        val out = g.outgoing(chat)
        assertFalse(out.any { "1234" in it.content }); assertTrue(g.withheld)
        assertEquals(listOf("pin?", "I look", ToolGuard.LEFT_OUT, ToolGuard.LEFT_OUT, "thanks"), out.map { it.content })
        val same = guard(local); assertEquals(chat, same.outgoing(chat)); assertFalse(same.withheld)
        // another address of the same backend is another place
        val there = listOf(found(Capability.TEXTS, cloud), said("It is 1234", cloud)); assertEquals(there, guard().outgoing(there))
        assertFalse(guard(cloud.copy(address = "http://x")).outgoing(there).any { "1234" in it.content })
        // allowed for good: it may have what was found before
        gate.set(cloud, mapOf(Capability.TEXTS to Rule.ALLOW)); assertEquals(chat, guard().outgoing(chat))
        gate.set(local, mapOf(Capability.TEXTS to Rule.DENY)); assertFalse(guard(local).outgoing(chat)[2].content.contains("1234"))
    }

    @Test fun chatsFromBeforeThereWereRulesAreToldByTheTool() {
        val old = Message(Message.TOOL, "PIN 1234", """{"tool_call_id":"1","name":"search_messages","arguments":"{}","is_error":false}""")
        assertFalse(guard().outgoing(listOf(old))[0].content.contains("1234"))
        assertEquals(ToolGuard.LEFT_OUT, guard().outgoing(listOf(Message(Message.TOOL, "PIN 1234", "?")))[0].content)
    }

    @Test fun anAppReadsBackOnlyWhatItMaySearch() {
        var n = 0L
        val chat = listOf(Message(Message.USER, "q"), found(Capability.TEXTS, local), said("It is 1234", local)).map { Stored(++n, 1, it, 0) }
        fun may(a: Subject, m: Long) = Readback(gate, a, within) { chat }.may(1, m)
        assertTrue(may(app, 1)); assertFalse(may(app, 2)); assertFalse(may(app, 3)); assertTrue(may(Self, 3))
        gate.set(app, mapOf(Capability.TEXTS to Rule.ALLOW)); assertTrue(may(app, 3))
        val glance = AppSubject(Access.GLANCE, "aa", "1", glance = true)
        val fromPhone = listOf(Stored(1, 1, found(Capability.PHONE, local), 0))
        assertTrue(Readback(gate, glance, within) { fromPhone }.may(1, 1)); assertFalse(Readback(gate, app, within) { fromPhone }.may(1, 1))
    }

    // ---- whose messages ----

    private fun of(conversation: String, by: ModelSubject = local) = ToolJson.result(ToolCall("1", PhoneTools.SEARCH_MESSAGES, "{}"),
        ToolResult("the PIN is 1234", reads = setOf(Capability.TEXTS), from = mapOf(Capability.TEXTS to setOf(conversation))), by = by.destination)

    @Test fun aSearchIsOfThePeopleBothMayRead() {
        gate.setPeople(local, mapOf(Capability.TEXTS to People.SAVED))
        guard(local).go(search); assertEquals(mapOf(Capability.TEXTS to listOf(People.SAVED)), scope.whose)
        val anna = People(People.Kind.CHOSEN, listOf(Chosen("k", "Anna", 1)))
        gate.set(app, mapOf(Capability.TEXTS to Rule.ALLOW), people = mapOf(Capability.TEXTS to anna))
        guard(local, app).go(search); assertEquals(mapOf(Capability.TEXTS to listOf(People.SAVED, anna)), scope.whose)
        // the question says so too
        gate.setPeople(cloud, mapOf(Capability.TEXTS to People.UNKNOWN))
        guard().go(search); assertEquals(mapOf(Capability.TEXTS to listOf(People.UNKNOWN)), asked.single().whose)
        // another developer's app: saved contacts until the user chose otherwise
        val f = AppSubject("org.f", "bb", "1", foreign = true)
        gate.setOthers(true); gate.set(f, mapOf(Capability.TEXTS to Rule.ALLOW)); gate.setPeople(local, mapOf(Capability.TEXTS to null))
        guard(local, f).go(search); assertEquals(mapOf(Capability.TEXTS to listOf(People.SAVED)), scope.whose)
    }

    @Test fun notificationsAreOfEveryone() {
        gate.setPeople(local, mapOf(Capability.TEXTS to People.SAVED))
        assertEquals(setOf(Capability.PHONE), guard(local).go(phone))
    }

    @Test fun whatWasFoundOfSomeoneLeftOutSinceIsNotSentAgain() {
        of["7"] = setOf(People.Kind.SAVED)
        val chat = listOf(of("7"), of("8"), found(Capability.TEXTS, local))
        assertEquals(chat, guard(local).outgoing(chat))
        gate.setPeople(local, mapOf(Capability.TEXTS to People.SAVED))
        // 7 is of a contact; 8 is not; of the last it is not known
        assertEquals(listOf(chat[0].content, ToolGuard.LEFT_OUT, ToolGuard.LEFT_OUT), guard(local).outgoing(chat).map { it.content })
        of["7"] = emptySet()   // the contact was deleted
        assertEquals(ToolGuard.LEFT_OUT, guard(local).outgoing(chat)[0].content)
    }

    @Test fun anAppReadsBackOnlyOfItsPeople() {
        of["7"] = setOf(People.Kind.SAVED)
        gate.set(app, mapOf(Capability.TEXTS to Rule.ALLOW), people = mapOf(Capability.TEXTS to People.SAVED))
        val chat = listOf(Stored(1, 1, of("7"), 0), Stored(2, 1, said("1234", local), 0), Stored(3, 1, of("8"), 0), Stored(4, 1, said("more", local), 0))
        val r = Readback(gate, app, within) { chat }
        assertEquals(listOf(true, true, false, false), (1L..4L).map { r.may(1, it) })
    }
}
