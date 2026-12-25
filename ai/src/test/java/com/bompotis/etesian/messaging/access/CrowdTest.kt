package com.bompotis.etesian.messaging.access

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Who counts as a saved contact, an unknown sender, or one of the chosen, with contacts that change underneath. */
class CrowdTest {
    private class Book : Contacts {
        var there = true
        /** Contact id to number, email or "network:address". */
        val cards = HashMap<Long, MutableSet<String>>()
        val keys = HashMap<String, Long>()
        override fun readable() = there
        private fun ids(f: (String) -> Boolean) = if (there) cards.filterValues { it.any(f) }.keys.toSet() else null
        override fun byNumber(number: String) = if (!there) null else cards.flatMap { (id, l) ->
            l.filter { ':' !in it && '@' !in it && it.takeLast(7) == number.takeLast(7) }.map { id to it } }
        override fun byEmail(address: String) = ids { it == address }
        override fun byChat(protocol: String, address: String) = ids { it == "$protocol:$address" }
        override fun chosen(c: Chosen) = keys[c.key]
    }

    private val book = Book().apply { cards[1] = mutableSetOf("+306900000001", "xmpp:anna@home.example"); cards[2] = mutableSetOf("+306900000002"); keys["anna"] = 1 }
    private val chosen = People(People.Kind.CHOSEN, listOf(Chosen("anna", "Anna", 1)))
    private fun texts(p: People, vararg a: String) = Crowd(book).let { c -> c.within(listOf(p), a.map { c.text(it) }) }
    private fun chat(p: People, protocol: String, a: String) = Crowd(book).let { c -> c.within(listOf(p), listOf(c.chat(protocol, a))) }

    @Test fun savedUnknownAndChosen() {
        assertTrue(texts(People.SAVED, "+306900000001")); assertFalse(texts(People.SAVED, "+306900000009"))
        assertFalse(texts(People.UNKNOWN, "+306900000001")); assertTrue(texts(People.UNKNOWN, "+306900000009"))
        assertTrue(texts(chosen, "+306900000001")); assertFalse(texts(chosen, "+306900000002")); assertFalse(texts(People.NOBODY, "+306900000001"))
        assertTrue(texts(People.EVERYONE, "whoever"))
    }

    @Test fun aGroupCountsWhenEveryoneInItDoes() {
        assertTrue(texts(People.SAVED, "+306900000001", "+306900000002")); assertFalse(texts(People.SAVED, "+306900000001", "+306900000009"))
        assertFalse(texts(People.UNKNOWN, "+306900000001", "+306900000009")); assertFalse(texts(chosen, "+306900000001", "+306900000002"))
        assertFalse(texts(People.SAVED)); assertFalse(texts(People.UNKNOWN))   // nobody known in it
    }

    @Test fun namesAndShortNumbersAreUnknown() {
        book.cards[3] = mutableSetOf("BANK", "69001")
        assertFalse(texts(People.SAVED, "BANK")); assertTrue(texts(People.UNKNOWN, "BANK"))
        assertFalse(texts(People.SAVED, "00001")); assertTrue(texts(People.UNKNOWN, "00001"))
        // saved just so by the user: "most", not "all"
        assertTrue(texts(People.SAVED, "69001"))
    }

    @Test fun aChatKnownToBeWithOnePersonIsFromAnUnknownOne() {
        fun own(p: People, a: String) = Crowd(book).let { c -> c.within(listOf(p), listOf(c.chat("xmpp", a, person = true))) }
        assertTrue(own(People.SAVED, "Anna@home.example")); assertFalse(own(People.UNKNOWN, "anna@home.example"))
        assertTrue(own(People.UNKNOWN, "eve@home.example")); assertFalse(own(People.SAVED, "eve@home.example"))
        assertFalse(chat(People.UNKNOWN, "xmpp", "eve@home.example"))   // may be a room
    }

    @Test fun contactsAreAsTheyAreNow() {
        book.cards.remove(1L); assertFalse(texts(People.SAVED, "+306900000001")); assertFalse(texts(chosen, "+306900000001"))
        book.cards[1] = mutableSetOf("+306900000005"); assertFalse(texts(chosen, "+306900000001")); assertTrue(texts(chosen, "+306900000005"))
        // joined with another: the key leads to the one they are now
        book.keys["anna"] = 2; assertTrue(texts(chosen, "+306900000002"))
        book.keys.clear(); assertFalse(texts(chosen, "+306900000002"))
    }

    @Test fun withoutContactsNothingIsGiven() {
        book.there = false
        for (p in listOf(People.SAVED, People.UNKNOWN, chosen)) { assertFalse(texts(p, "+306900000001")); assertFalse(texts(p, "BANK")); assertFalse(chat(p, "irc", "nick")) }
        assertTrue(texts(People.EVERYONE, "+306900000001"))
    }

    @Test fun aChatCountsByAnAddressInTheContact() {
        assertTrue(chat(People.SAVED, "xmpp", "Anna@home.example/phone")); assertTrue(chat(chosen, "xmpp", "xmpp:anna@home.example"))
        // the same address of another network, and a name, say nothing
        assertFalse(chat(People.SAVED, "matrix", "anna@home.example")); assertFalse(chat(People.SAVED, "irc", "Anna"))
        assertTrue(chat(People.SAVED, "signal", "+306900000001")); assertTrue(chat(People.UNKNOWN, "signal", "+306900000009"))
        // an id made of digits is no phone number
        assertFalse(chat(People.SAVED, "telegram", "306900000001")); assertTrue(chat(People.UNKNOWN, "telegram", "306900000001"))
        // it may be a room: who is in it is not known, so it is neither
        for ((p, a) in listOf("xmpp" to "room@muc.example", "matrix" to "!abc:example", "irc" to "#etesian", "telegram" to "-100123", "nctalk" to "x7f"))
            for (w in listOf(People.SAVED, People.UNKNOWN, chosen)) assertFalse("$p $a", chat(w, p, a))
    }

    @Test fun severalLimitsAllHold() {
        val c = Crowd(book)
        fun both(a: String, vararg p: People) = c.within(p.toList(), listOf(c.text(a)))
        assertTrue(both("+306900000001", People.SAVED, chosen)); assertFalse(both("+306900000002", People.SAVED, chosen)); assertFalse(both("+306900000001", People.UNKNOWN, chosen))
    }

    @Test fun aLookupKeysParts() {
        assertEquals(listOf("0r1-2A4B", "3789i77..com"), ContactCards.parts("0r1-2A4B.3789i77..com")); assertEquals(listOf("0r1-2A"), ContactCards.parts("0r1-2A"))
        assertNull(Crowd(book).chat("nctalk", "token"))
    }
}
