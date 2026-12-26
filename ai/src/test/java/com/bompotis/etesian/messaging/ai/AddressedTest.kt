package com.bompotis.etesian.messaging.ai

import com.bompotis.etesian.messaging.ai.Addressed.For
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** A text for an agent never goes to a person, and what is in doubt goes to nobody. */
class AddressedTest {
    private val here = Addressed(listOf("News editor", "News", "Åsa", "Max 2"), elsewhere = listOf("Travel helper"))

    @Test fun whatThePeopleGet() {
        for (t in listOf("", "Hi", "mail me at max@example.org", "ask @News about it", "Hi @News editor, are you there", "@anna are you coming?", "@", "＠").dropLast(2)) assertEquals(t, For.PEOPLE, here.whose(t))
        // without agents an "@" is just that
        assertEquals(For.PEOPLE, Addressed(emptyList()).whose("@")); assertEquals(For.PEOPLE, Addressed(emptyList()).whose("@News editor hi"))
    }

    @Test fun aNameAtTheBeginningIsTheAgents() {
        for (t in listOf("@News editor what is this", "@news EDITOR, what", "  \n@News: what", "@ News what", "＠News what", "@News", "@Max 2?", "\u200f@News what", "\u200b\u2068@News\u2069 what", "@A\u030asa what", "@News\nwhat", "\u00a0@News what"))
            assertEquals(t, For.AGENT, here.whose(t))
    }

    @Test fun whatCouldBeOneIsInDoubt() {
        for (t in listOf("@", "@Ne", "@News-editor".replace("News-", "New "), "@Nwes editor hi", "@Newseditor hi", "@Max hi", "@Max2 hi", "@ås", "@Travel helper hi", "@travel, hi", "@Travle helper", "@ ... "))
            assertEquals(t, For.DOUBT, here.whose(t))
    }

    /** Reply in a notification, an answer to a call: nobody can be asked there. */
    @Test fun whereThereIsNoTextFieldInDoubtNothingGoes() {
        for (t in listOf("@News editor what is this", "\u200f@news: what", "@Nws editor hi", "@Ne", "@", "@Travel helper hi")) assertEquals(t, false, Addressed.mayGo(t) { here })
        for (t in listOf("@anna are you coming?", "Ask @News editor too", "On my way")) assertEquals(t, true, Addressed.mayGo(t) { here })
        // who is there can't be looked up: what begins with "@" stays, all else goes and nothing is looked up for it
        for (e in listOf(IllegalStateException(), NoClassDefFoundError())) { assertEquals(false, Addressed.mayGo("@anna hi") { throw e }); assertEquals(true, Addressed.mayGo("Can't talk now") { throw e }) }
        // an agent only elsewhere, or none at all
        assertEquals(false, Addressed.mayGo("@Travel helper hi") { Addressed(emptyList(), listOf("Travel helper")) }); assertEquals(true, Addressed.mayGo("@Travel helper hi") { Addressed(emptyList()) })
    }

    @Test fun theLongestNameAndWhatIsLeft() {
        fun to(t: String, over: Boolean = false) = here.to(t, over)?.let { it.name to it.text }
        assertEquals("News editor" to "what, is it?", to("@News editor, what, is it?")); assertEquals("News" to "what", to("@news what"))
        // while it can still become the longer one, or another word
        assertNull(to("@News")); assertNull(to("@News ")); assertNull(to("@News e")); assertNull(to("@Newsroom")); assertNull(to("@News editor")); assertNull(to("News what"))
        assertEquals("News editor" to "", to("@News editor ")); assertEquals("News" to "", to("@News", over = true)); assertNull(to("@Travel helper hi"))
    }

    @Test fun whatIsOfferedWhileTyping() {
        assertEquals(listOf("Åsa", "Max 2", "News", "News editor").sortedBy { it.lowercase() }, here.offers("@")); assertEquals(listOf("News", "News editor"), here.offers(" @ne")); assertEquals(listOf("News editor"), here.offers("@News e"))
        assertEquals(emptyList<String>(), here.offers("Hi @ne")); assertEquals(emptyList<String>(), here.offers("")); assertEquals(emptyList<String>(), here.offers("@News editor hi"))
    }
}
