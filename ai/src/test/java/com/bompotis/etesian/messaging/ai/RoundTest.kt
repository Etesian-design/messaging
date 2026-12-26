package com.bompotis.etesian.messaging.ai

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Who speaks in a group, whom a text names, and what an agent may be given of another's. */
class RoundTest {
    private val all = listOf("a", "b", "c")
    private val names = mapOf("a" to "Travel helper", "b" to "News", "c" to "News editor")

    /** Everybody who speaks until it is quiet or waits, [says] whom each names (null: nothing to add). */
    private fun Round.run(says: (String) -> List<String>? = { emptyList() }): String {
        val out = StringBuilder()
        while (true) { val n = next() ?: return out.toString(); out.append(n.agent); says(n.agent).let { spoke(it != null, it.orEmpty()) } }
    }

    @Test fun everybodyIsAskedInTurnOrThoseWhoAreNamed() {
        assertEquals("abc", Round().apply { wrote(emptyList(), all) }.run())
        val r = Round().apply { wrote(listOf("c", "a"), all) }
        assertTrue(r.waiting.all { it.must && it.by.isEmpty() }); assertEquals("ca", r.run()); assertTrue(r.over); assertEquals("", r.toJson())
    }

    @Test fun whoIsNamedByAnAgentIsNextAndItIsQuietWhenNobodyIs() {
        var once = true
        val r = Round().apply { wrote(emptyList(), all) }
        assertEquals("acb", r.run { if (it == "a" && once) listOf("c", "a").also { once = false } else emptyList() })
        val s = Round().apply { wrote(listOf("a"), all) }
        s.next(); s.spoke(true, listOf("b")); assertEquals(Round.Turn("b", "a"), s.next()); s.spoke(true); assertNull(s.next()); assertTrue(s.over)
    }

    @Test fun twoThatNameEachOtherForEverWaitForTheUser() {
        val other = mapOf("a" to listOf("b"), "b" to listOf("a"))
        val r = Round().apply { wrote(listOf("a"), all) }
        assertEquals("ababab", r.run { other[it] }); assertTrue(r.paused)
        assertNull(r.next()); r.goOn(); assertEquals("ababab", r.run { other[it] }); assertTrue(r.paused)
        // what is kept is the same, and does not go on by itself
        val kept = Round.fromJson(r.toJson()); assertTrue(kept.paused); assertNull(kept.next())
        // the user's word comes first and counts anew
        kept.wrote(listOf("c"), all); assertEquals("cababa", kept.run { other[it].orEmpty() })
    }

    @Test fun eightWhoHaveMuchToSayAndEightWhoHaveNothing() {
        val eight = (1..8).map { "$it" }
        val r = Round().apply { wrote(emptyList(), eight) }
        assertEquals("123456", r.run()); assertTrue(r.paused); r.goOn(); assertEquals("78", r.run()); assertTrue(r.over)
        assertEquals("12345678", Round().apply { wrote(emptyList(), eight) }.run { null })
    }

    @Test fun whatTheUserWritesMeanwhileComesFirst() {
        val r = Round().apply { wrote(listOf("a"), all) }
        r.next(); r.wrote(listOf("c"), all); r.spoke(true, listOf("b"))
        assertEquals(listOf("c" to "", "b" to "a"), r.waiting.map { it.agent to it.by }); assertEquals(1, r.said)
        // three times quickly: those named in that order, and nobody twice
        val q = Round().apply { wrote(emptyList(), all) }
        q.next(); q.wrote(listOf("c"), all); q.wrote(listOf("b"), all); q.wrote(listOf("c"), all); q.spoke(true)
        assertEquals("cb", q.run())
        // to nobody: everybody sees it, also who was just speaking
        val e = Round().apply { wrote(emptyList(), all) }
        e.next(); e.wrote(emptyList(), all); e.wrote(emptyList(), all); e.spoke(true); assertEquals("abc", e.run())
    }

    @Test fun stopEndsItAllButWhatNobodyHasSeen() {
        val r = Round().apply { wrote(emptyList(), all) }
        r.next(); r.stop(); r.spoke(true); assertTrue(r.over)
        val w = Round().apply { wrote(listOf("a"), all) }
        w.next(); w.wrote(listOf("b"), all); w.stop(); w.spoke(true, emptyList()); assertEquals("b", w.run())
    }

    @Test fun whoLeavesIsNotAsked() {
        val r = Round().apply { wrote(emptyList(), all) }
        r.next(); r.without("b"); r.spoke(false); assertEquals("c", r.run())
    }

    @Test fun switchedOffInTheMiddleOfAnAnswer() {
        val r = Round().apply { wrote(emptyList(), all) }
        assertFalse(Round.cut(r.toJson())); r.next()
        val s = r.toJson(); assertTrue(Round.cut(s))
        val twice = Round(listOf(Round.Turn("a"), Round.Turn("b"))); twice.next(); twice.wrote(listOf("a"), listOf("a", "b"))
        assertEquals(listOf(Round.Turn("a", must = true), Round.Turn("b")), Round.fromJson(twice.toJson()).waiting)
        val kept = Round.fromJson(s); assertNull(kept.next()); kept.goOn(); assertEquals("abc", kept.run())
        assertTrue(Round.fromJson("").over); assertTrue(Round.fromJson("{").over); assertFalse(Round.cut(""))
    }

    @Test fun whomTheUserNames() {
        fun n(t: String) = Round.named(t, names).joinToString("")
        assertEquals("a", n("Travel helper, where to?")); assertEquals("", n("where to, travel HELPER?")); assertEquals("a", n("where to, @travel HELPER?")); assertEquals("ca", n("@News editor and @travel helper: go"))
        assertEquals("c", n("News editor")); assertEquals("b", n("News?")); assertEquals("", n("any news?")); assertEquals("b", n("Hi.\nnews: what is new?")); assertEquals("", n("today in the news, rain")); assertEquals("", n("newspaper, renews")); assertEquals("", n("travel, helper"))
        assertEquals("cb", n("News editor, then News, then News editor"))
        // a word that happens to be a name as well
        fun cook(t: String) = Round.named(t, mapOf("x" to "Cook")).joinToString("")
        assertEquals("", cook("What should I cook tonight?")); assertEquals("x", cook("What should I make, Cook?")); assertEquals("x", cook("cook, what now?")); assertEquals("x", cook("ask @cook"))
        assertEquals("x", Round.named("frag @Müller!", mapOf("x" to "MÜLLER")).joinToString(""))
        assertEquals("x", Round.named("C++ help", mapOf("x" to "C++")).joinToString(""))
        assertEquals("", Round.named("hello", mapOf("x" to "")).joinToString(""))
    }

    @Test fun whomAnAgentSpeaksTo() {
        fun n(t: String) = Round.addressed(t, names).joinToString("")
        assertEquals("c", n("I am not sure. @News editor, is that so?")); assertEquals("c", n("Sure.\nNews editor: is that so?")); assertEquals("a", n("**Travel helper**, look"))
        // speaking of somebody asks nobody
        assertEquals("", n("As News editor said, it rains")); assertEquals("", n("News editor is right")); assertEquals("", n("mail me@news.example"))
        assertEquals("ca", n("@News editor @Travel helper"))
    }

    @Test fun twoOfOneName() {
        val n = Round.names(listOf("x" to "Home server", "y" to "home server", "z" to "Home server 2", "w" to "Home server"))
        assertEquals(listOf("Home server", "home server 3", "Home server 2", "Home server 4"), n.values.toList())
        assertEquals("y", Round.named("home server 3, hi", n).joinToString("")); assertEquals("x", Round.named("Home server 2027", n).joinToString(""))
    }

    @Test fun nothingToAdd() {
        assertTrue(listOf("NOTHING TO ADD", " **Nothing to add.**", "", "(I have nothing to add)", "NOTHING_TO_ADD").all { Round.passes(it) })
        assertFalse(Round.passes("Nothing to add but this")); assertFalse(Round.passes("Nothing"))
        assertTrue(listOf("", "N", "NOTHING", "nothing to", "I ha").all { Round.mayPass(it) }); assertFalse(Round.mayPass("Now")); assertFalse(Round.mayPass("Nothing to add but"))
    }

    @Test fun itsOwnNameInFrontGoesAndAnothersStays() {
        assertEquals("Hi", Round.clean("Travel helper: Hi", "Travel helper")); assertEquals("Hi", Round.clean("**travel helper:** Hi", "Travel helper"))
        assertEquals("News: Hi", Round.clean("News: Hi", "Travel helper")); assertEquals("Travel helper here", Round.clean("Travel helper here", "Travel helper"))
    }

    @Test fun aYesHoldsForTheSameMessagesAtTheSamePlace() {
        val h = Handed("a@x")
        val one = mapOf("texts" to setOf("1")); val two = mapOf("texts" to setOf("1", "2"))
        assertNull(h.said(one)); h.say(one, true); assertEquals(true, h.said(one)); assertNull(h.said(two)); assertNull(h.said(mapOf("texts" to null))); assertNull(h.said(mapOf("chats" to setOf("1"))))
        h.say(mapOf("chats" to null), false); assertEquals(false, h.said(mapOf("chats" to setOf("7"))))
        assertTrue(h.tell(one)); assertFalse(h.tell(one)); assertTrue(h.tell(two))
        val k = Handed.fromJson(h.toJson(), "a@x"); assertEquals(true, k.said(one)); assertEquals(false, k.said(mapOf("chats" to null))); assertFalse(k.tell(two))
        assertNull(Handed.fromJson(h.toJson(), "a@y").said(one)); assertNull(Handed.fromJson("", "a@x").said(one))
    }
}
