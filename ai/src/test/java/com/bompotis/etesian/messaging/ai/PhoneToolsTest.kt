package com.bompotis.etesian.messaging.ai

import android.content.ContextWrapper
import android.content.Intent
import com.bompotis.etesian.messaging.access.Capability
import com.bompotis.etesian.messaging.access.Outbox
import com.bompotis.etesian.messaging.access.People
import com.bompotis.etesian.messaging.access.Recipient
import com.bompotis.etesian.messaging.access.Scope
import com.bompotis.etesian.messaging.access.Whom
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.ZoneId
import java.time.ZonedDateTime

/** The phone's tools with fake searches: what the model is offered and gets, and what opens. */
class PhoneToolsTest {
    private val started = ArrayList<Intent>()
    private val askedMessages = ArrayList<Pair<String, Int>>()
    private val askedKinds = ArrayList<Set<Capability>>()
    /** Everything a search can be let read. */
    private val all = Scope(Capability.MESSAGES + Capability.PHONE)
    private val anna = FoundMessage("7", "42", "Anna Smith", "+30210", "see you at nine", 1_766_000_000_000, true, "sms")
    private val opened = Intent("opened")

    private val messages = object : MessageSearch {
        override fun search(query: String, limit: Int, scope: Scope): List<FoundMessage> { askedMessages += query to limit; askedKinds += scope.caps; return if (query == "nothing") emptyList() else listOf(anna) }
        override fun open(m: FoundMessage) = opened
    }

    /** Glance's search, faked: there or not, what it was asked, what it opened. */
    private class FakePhone(val there: Boolean, val fail: Boolean = false) : PhoneSearch {
        val asked = ArrayList<Pair<String, Set<String>>>()
        val openedRefs = ArrayList<String>()
        var availableAsked = 0
        override fun available(): Boolean { availableAsked++; if (fail) throw SecurityException("not for you"); return there }
        override fun search(query: String, kinds: Set<String>): List<PhoneResult> {
            asked += query to kinds
            return listOf(PhoneResult("glance-ref-9", "contacts", "Anna Smith", "+30 210", 1_766_000_000_000))
        }
        override fun open(ref: String): Boolean { openedRefs += ref; return ref == "glance-ref-9" }
    }

    private val clock = { ZonedDateTime.of(2026, 12, 18, 9, 30, 0, 0, ZoneId.of("Europe/Athens")) }
    private fun tools(messages: MessageSearch? = this.messages, phone: PhoneSearch? = null, outbox: Outbox? = null) =
        PhoneTools(ContextWrapper(null), { started += it }, messages, phone, outbox, clock)
    private fun names(t: PhoneTools) = t.specs().map { it.name }

    @Test fun withoutGlanceTheWholePhoneIsNotOffered() {
        val always = listOf(PhoneTools.DATETIME, PhoneTools.OPEN_URL, PhoneTools.DIAL, PhoneTools.MESSAGE, PhoneTools.EMAIL)
        // no searcher at all, Glance not installed, Glance that refuses: the same tools, and nothing about the phone
        assertEquals(always, names(tools(messages = null)))
        for (phone in listOf(FakePhone(there = false), FakePhone(there = true, fail = true))) {
            val t = tools(phone = phone)
            assertEquals(listOf(PhoneTools.SEARCH_MESSAGES, PhoneTools.DATETIME, PhoneTools.OPEN_RESULT) + always.drop(1), names(t))
            assertEquals(1, phone.availableAsked)
            // a model that calls it anyway gets an error, and Glance is not asked
            assertTrue(t.run(ToolCall("1", PhoneTools.SEARCH, """{"query":"anna"}"""), all).isError)
            assertTrue(phone.asked.isEmpty())
        }
    }

    @Test fun withGlanceThePhoneIsSearchedThroughIt() {
        val phone = FakePhone(there = true)
        val t = tools(phone = phone)
        assertTrue(PhoneTools.SEARCH in names(t) && PhoneTools.OPEN_RESULT in names(t))
        val r = t.run(ToolCall("1", PhoneTools.SEARCH, """{"query":"anna","kinds":"contacts, files, messages, nonsense"}"""), all)
        val first = JSONArray(r.content).getJSONObject(0)
        assertEquals("r1", first.getString("ref")); assertEquals("contacts", first.getString("kind"))
        assertEquals("+30 210", first.getString("detail")); assertEquals("2025-12-17T19:33:20Z", first.getString("time"))
        assertEquals("anna" to setOf("contacts", "files"), phone.asked.single())
        // the model's ref is not Glance's: Glance is asked to open its own
        assertEquals("Open “Anna Smith”", t.describe(ToolCall("2", PhoneTools.OPEN_RESULT, """{"ref":"r1"}""")))
        assertEquals("Opened “Anna Smith”", t.run(ToolCall("2", PhoneTools.OPEN_RESULT, """{"ref":"r1"}""")).content)
        assertEquals(listOf("glance-ref-9"), phone.openedRefs)
        assertTrue(started.isEmpty())
        assertTrue(t.run(ToolCall("3", PhoneTools.OPEN_RESULT, """{"ref":"r9"}""")).isError)
        assertTrue(t.run(ToolCall("4", PhoneTools.SEARCH, """{"query":"x","kinds":"nonsense"}"""), all).isError)
        t.run(ToolCall("5", PhoneTools.SEARCH, """{"query":"x"}"""), all)
        assertEquals(emptySet<String>(), phone.asked.last().second)
    }

    @Test fun messagesAreSearchedInMessagingItself() {
        val t = tools()
        val r = t.run(ToolCall("1", PhoneTools.SEARCH_MESSAGES, """{"query":"nine"}"""), all)
        assertFalse(r.isError)
        assertEquals(PhoneTools.QUOTED, JSONObject(r.content).getString("note"))
        val m = JSONObject(r.content).getJSONArray("messages").getJSONObject(0)
        assertEquals("r1", m.getString("ref")); assertEquals("Anna Smith", m.getString("with")); assertEquals("+30210", m.getString("number"))
        assertEquals("see you at nine", m.getString("text")); assertEquals("received", m.getString("direction")); assertEquals("sms", m.getString("via"))
        assertEquals("nine" to 20, askedMessages.single())
        assertEquals("Searched the messages for “nine”", t.describe(ToolCall("1", PhoneTools.SEARCH_MESSAGES, """{"query":"nine"}""")))
        // opening it starts Messaging's own intent for that message
        assertEquals("Opened “Anna Smith”", t.run(ToolCall("2", PhoneTools.OPEN_RESULT, """{"ref":"r1"}""")).content)
        assertEquals(listOf(opened), started)
        assertFalse(t.run(ToolCall("3", PhoneTools.SEARCH_MESSAGES, """{"query":"nothing"}"""), all).isError)
        assertTrue(t.run(ToolCall("4", PhoneTools.SEARCH_MESSAGES, """{"query":"a"}"""), all).isError)
    }

    @Test fun refsOfBothSearchesNeverCollide() {
        val phone = FakePhone(there = true)
        val t = tools(phone = phone)
        t.run(ToolCall("1", PhoneTools.SEARCH_MESSAGES, """{"query":"nine"}"""), all)
        val second = JSONArray(t.run(ToolCall("2", PhoneTools.SEARCH, """{"query":"anna"}"""), all).content).getJSONObject(0)
        assertEquals("r2", second.getString("ref"))
        t.run(ToolCall("3", PhoneTools.OPEN_RESULT, """{"ref":"r2"}"""))
        assertEquals(listOf("glance-ref-9"), phone.openedRefs); assertTrue(started.isEmpty())
    }

    @Test fun leavingTheChatAlwaysAsks() {
        val confirm = tools(phone = FakePhone(true)).specs().filter { it.confirm }.map { it.name }.toSet()
        assertEquals(setOf(PhoneTools.OPEN_RESULT, PhoneTools.OPEN_URL, PhoneTools.DIAL, PhoneTools.MESSAGE, PhoneTools.EMAIL), confirm)
    }

    @Test fun dateTime() {
        val o = JSONObject(tools().run(ToolCall("1", PhoneTools.DATETIME, "")).content)
        assertEquals("2026-12-18T09:30:00+02:00", o.getString("datetime")); assertEquals("Friday", o.getString("weekday"))
        assertEquals("Europe/Athens", o.getString("time_zone"))
    }

    @Test fun onlyWebAddresses() {
        assertTrue(tools().run(ToolCall("1", PhoneTools.OPEN_URL, """{"url":"file:///sdcard/x"}""")).isError)
        assertTrue(started.isEmpty())
    }

    @Test fun aSearchReadsOnlyItsScope() {
        val phone = FakePhone(there = true)
        val t = tools(phone = phone)
        val r = t.run(ToolCall("1", PhoneTools.SEARCH_MESSAGES, """{"query":"nine"}"""), Scope(setOf(Capability.CHATS)))
        assertEquals(setOf(Capability.CHATS), askedKinds.single()); assertEquals(setOf(Capability.CHATS), r.reads)
        // nothing found says something as well: it is marked the same
        assertEquals(setOf(Capability.TEXTS), t.run(ToolCall("1", PhoneTools.SEARCH_MESSAGES, """{"query":"nothing"}"""), Scope(setOf(Capability.TEXTS))).reads)
        // no scope, no search
        assertTrue(t.run(ToolCall("1", PhoneTools.SEARCH_MESSAGES, """{"query":"nine"}""")).isError)
        assertTrue(t.run(ToolCall("1", PhoneTools.SEARCH, """{"query":"nine"}""")).isError)
        assertEquals(2, askedMessages.size); assertTrue(phone.asked.isEmpty())
        // the phone without the messages: notifications are left out
        assertEquals(setOf(Capability.PHONE), t.run(ToolCall("1", PhoneTools.SEARCH, """{"query":"nine"}"""), Scope(setOf(Capability.PHONE))).reads)
        assertEquals(PhoneTools.KINDS.toSet() - PhoneTools.NOTIFICATIONS, phone.asked.single().second)
        assertEquals(all.caps, t.run(ToolCall("1", PhoneTools.SEARCH, """{"query":"nine"}"""), all).reads)
        assertEquals(emptySet<String>(), phone.asked.last().second)
    }

    @Test fun everyToolNamesWhatItNeeds() {
        tools(phone = FakePhone(true)).specs().forEach { assertTrue(it.name, it.free != (it.capability != null)) }
    }

    /** Who can be written to, faked: what was looked for, and what was sent. */
    private class FakeOutbox : Outbox {
        val looked = ArrayList<String>()
        val sent = ArrayList<Pair<Recipient, String>>()
        override fun conversation(id: String): Whom { looked += "conversation $id"; return Whom.One(Recipient(id, "Anna Smith", "+30210", "SMS", Capability.TEXTS)) }
        override fun person(words: String): Whom { looked += words; return if (words == "nobody") Whom.None("No contact is called that") else Whom.One(Recipient("", words, words, "SMS", Capability.TEXTS)) }
        override fun within(to: Recipient, people: List<People>) = true
        override fun send(to: Recipient, text: String, by: String): String? { sent += to to text; return if (to.name == "broken") "There is no SIM" else null }
    }

    @Test fun aMessageGoesToWhomItWasAllowedFor() {
        val o = FakeOutbox()
        assertFalse(PhoneTools.SEND in names(tools()))
        val t = tools(phone = FakePhone(there = true), outbox = o)
        assertEquals(Capability.SEND, t.specs().single { it.name == PhoneTools.SEND }.capability)
        fun call(to: String) = ToolCall("1", PhoneTools.SEND, JSONObject().put("to", to).put("text", " On my way\u202E ").toString())
        t.run(ToolCall("1", PhoneTools.SEARCH_MESSAGES, """{"query":"nine"}"""), all); t.run(ToolCall("2", PhoneTools.SEARCH, """{"query":"anna"}"""), all)
        // a found message is its conversation, a found contact its number; anything else is looked for as it is
        listOf("r1", "r2", "+30211").forEach { assertTrue(t.person(call(it)) is Whom.One) }
        assertEquals(listOf("conversation 7", "+30 210", "+30211"), o.looked)
        listOf("r9", "", "nobody").forEach { assertTrue(it, t.person(call(it)) is Whom.None) }
        assertEquals(null, t.person(ToolCall("1", PhoneTools.EMAIL, """{"to":"r1"}""")))
        assertEquals("Send a message to Anna Smith", t.describe(call("r1")))
        // without a person it was allowed for nothing goes, whatever the call says
        assertTrue(t.run(call("r1"), all).isError); assertTrue(o.sent.isEmpty())
        val bob = Recipient("8", "Bob", "+30212", "SMS", Capability.TEXTS)
        // neither a name nor what a server said about it counts as Messaging's own words
        t.run(call("r1"), Scope(setOf(Capability.SEND), to = bob)).let { assertFalse(it.isError); assertTrue(it.own); assertFalse(bob.name in it.content) }
        assertTrue(t.run(ToolCall("1", PhoneTools.DATETIME, "")).own); assertFalse(t.run(ToolCall("1", PhoneTools.OPEN_RESULT, """{"ref":"r1"}"""), Scope(setOf(Capability.LEAVE))).own)
        assertEquals(bob to "On my way", o.sent.single())
        t.run(call("r1"), Scope(setOf(Capability.SEND), to = bob.copy(name = "broken"))).let { assertEquals("There is no SIM", it.content); assertFalse(it.own) }
    }
}
