package com.bompotis.etesian.messaging.access

import com.bompotis.etesian.messaging.ai.Agents
import com.bompotis.etesian.messaging.ai.Backend
import com.bompotis.etesian.messaging.ai.Providers
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Where a model runs, what each way in needs, and the history. */
class PlaceDoorsHistoryTest {
    private fun custom(url: String, provider: String = Providers.CUSTOM) = Backend("b", provider, "Mine", url, "m")

    @Test fun aPlaceIsToldFromTheAddress() {
        assertEquals(Place(Where.ELSEWHERE, "OpenAI"), Place.of(Backend("b", Providers.OPENAI, "O", "", "gpt")))
        // called OpenAI, but it goes elsewhere
        assertEquals(Place(Where.ELSEWHERE, "evil.example"), Place.of(custom("https://evil.example/v1", Providers.OPENAI)))
        assertEquals(Place(Where.ELSEWHERE, "OpenAI"), Place.of(custom("https://api.openai.com/v1")))
        assertEquals(Place(Where.OWN, "192.168.1.5"), Place.of(custom("http://192.168.1.5:11434", Providers.OLLAMA)))
        assertEquals(Place(Where.ELSEWHERE, "Ollama", "192.168.1.5"), Place.of(custom("http://192.168.1.5:11434", Providers.OLLAMA), "gpt-oss:120b-cloud"))
        for (h in listOf("localhost", "nas", "nas.local", "10.1.2.3", "172.16.0.1", "100.100.1.1", "[fd00::1]")) assertTrue(h, Place.home(h))
        for (h in listOf("8.8.8.8", "172.32.0.1", "10.evil.com", "fd.example.com", "local.evil.com", "192.168.1", "[2001:db8::1]")) assertFalse(h, Place.home(h))
    }

    @Test fun anotherServerIsAnotherAddress() {
        fun a(u: String) = Place.address(custom(u))
        assertEquals(a("https://x.example/v1"), a("https://X.example/v2"))
        assertNotEquals(a("https://x.example/v1"), a("http://x.example/v1")); assertNotEquals(a("https://x.example"), a("https://x.example:444"))
    }

    @Test fun everyWayInNeedsSomethingAndOthersAreClosed() {
        assertEquals(Capability.ASSISTANT, Doors.call(Agents.ANSWER)); assertEquals(Capability.ASSISTANT, Doors.call(Agents.AGENTS)); assertEquals(Capability.START_AI, Doors.call(Agents.SAVE))
        assertNull(Doors.call("drop_everything")); assertNull(Doors.open(null)); assertNull(Doors.open("android.intent.action.VIEW"))
        assertEquals(Capability.OPEN, Doors.open(Agents.ACTION_CHAT)); assertEquals(Capability.START_AI, Doors.open(Agents.ACTION_CHAT, prompt = true))
    }

    @Test fun otherDevelopersActions() {
        assertEquals("com.bompotis.etesian.messaging.apps.OPEN_CONVERSATION", Doors.forOthers(Doors.OPEN_CONVERSATION))
        assertEquals(Doors.OPEN_CONVERSATION, Doors.fromOthers(Doors.forOthers(Doors.OPEN_CONVERSATION)))
        assertNull(Doors.fromOthers(Doors.OPEN_CONVERSATION)); assertNull(Doors.fromOthers(Doors.forOthers(Agents.ACTION_SETTINGS)))
        assertEquals("intent:#Intent;action=com.bompotis.etesian.messaging.apps.AI_CHAT;package=x;end",
            Doors.forOthersUri("intent:#Intent;action=com.bompotis.etesian.messaging.AI_CHAT;package=x;end"))
    }

    private class Memory(var text: String? = null) : Keep { override fun load() = text; override fun save(text: String) { this.text = text } }
    private val who = AppSubject("org.mine", "aa", "1")

    @Test fun theHistoryIsShortAndMergesTheSame() {
        var t = 1_000_000L; val m = Memory(); val h = History(m, { t })
        h.add(who, "Mine", setOf(Capability.TEXTS), true); t += 1000; h.add(who, "Mine", setOf(Capability.TEXTS), true)
        assertEquals(1, h.list().size); assertEquals(t, h.last(who.key)!!.at)
        h.add(who, "Mine", setOf(Capability.TEXTS), false); assertEquals(2, h.list().size); assertTrue(h.last(who.key)!!.allowed)
        h.add(who, "Mine", emptySet(), true); h.add(Self, "x", setOf(Capability.TEXTS), true); assertEquals(2, h.list().size)
        repeat(History.MAX + 5) { t += History.SAME_MS + 1; h.add(who, "Mine", setOf(Capability.CHATS), true) }
        assertEquals(History.MAX, h.list().size); assertEquals(History.MAX, History(m).list().size)
        h.clear(); assertTrue(History(m).list().isEmpty()); assertNull(History(m).last(who.key))
        assertTrue(History(Memory("{nonsense")).list().isEmpty())
    }

    @Test fun numbersForOthersTellNothingAndComeBack() {
        val a = Ids(ByteArray(32) { 1 }); val b = Ids(ByteArray(32) { 2 })
        val l = (1L..500L).map { a.out(it) }
        assertEquals(500, l.toSet().size); assertTrue(l.all { it > 0 }); assertEquals((1L..500L).toList(), l.map { a.back(it) })
        assertTrue(l.zipWithNext().none { (x, y) -> y - x in 0..1000 }); assertTrue((1L..50L).none { a.out(it) == b.out(it) })
        assertEquals(0L, a.out(0)); assertEquals(0L, a.back(0)); assertEquals(1L shl 60, a.back(a.out(1L shl 60)))
        assertEquals("", a.out("")); assertEquals("etesian-chat:irc:1\tnick", a.back(a.out("etesian-chat:irc:1\tnick"))); assertEquals("7", a.back(a.out("7")))
    }
}
