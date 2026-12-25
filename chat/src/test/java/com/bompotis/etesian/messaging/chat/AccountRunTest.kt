// SPDX-License-Identifier: AGPL-3.0-only
package com.bompotis.etesian.messaging.chat

import java.io.IOException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AccountRunTest {
    private val db = ChatDb(TestSql(ChatDb.MAKE), TestVault())
    private val me = db.save(Account(0, "me@example.org", "secret"))
    private val loop = TestLoop()
    private val server = TestDriver(loop)
    private val news = ArrayList<String>()
    private val elsewhere = ArrayList<String>()
    private val run = AccountRun(db.accounts().single(), db, server, loop, object : AccountRun.Host {
        override fun changed() {}
        override fun news(account: Account, peer: String, message: Long) { news += peer; assertEquals(message, db.messages(me, peer, 1).single().id) }
        override fun readElsewhere(account: Account, peer: String) { elsewhere += peer }
    }, Backoff { 0.5 })

    private fun lines() = db.messages(me, ANN, 100)
    private fun write(t: String, mid: String = t) { db.write(me, ANN, t, true, mid, loop.now()); run.flush(); loop.run() }
    private fun begin() { run.start(true); loop.run(5_000) }

    @Test fun thePausesGrowAndEndAtTenMinutes() {
        val b = Backoff { 0.5 }
        assertEquals(listOf(2L, 5, 15, 30, 60, 120, 300, 600, 600), List(9) { b.next() / 1000 })
        b.reset(); assertEquals(2000L, b.next())
        assertTrue(List(200) { Backoff().next() }.all { it in 1600..2400 })
    }

    @Test fun aServerThatIsGoneIsNotStormed() {
        server.works = false
        run.start(true); loop.run(24 * 3_600_000)
        assertTrue("${server.connects.size} tries in a day", server.connects.size in 100..160)
        assertEquals(Trouble.NETWORK, run.trouble)
        server.works = true; loop.run(600_000)
        assertEquals(Link.ONLINE, run.link)
    }

    @Test fun aServerThatTakesAndDropsIsNotStormed() {
        // each connection works, and is cut a second later
        run.start(true)
        repeat(3600) { loop.run(1000); if (server.up) server.cut() }
        assertTrue("${server.connects.size} in an hour", server.connects.size < 20)
    }

    @Test fun aGoodConnectionMakesTheNextPauseShort() {
        begin(); loop.run(AccountRun.STEADY)
        repeat(3) { val n = server.connects.size; server.cut(); loop.run(2_100); assertEquals(n + 1, server.connects.size); loop.run(AccountRun.STEADY) }
    }

    @Test fun aNetworkThatComesAndGoesDoesNotTryFasterThanTheRest() {
        server.works = false; run.start(true)
        repeat(100) { run.network(false); run.network(true); loop.run(100) }
        assertTrue("${server.connects.size}", server.connects.size <= 6)
    }

    @Test fun aWrongPasswordIsTriedOnce() {
        server.tries += { throw SignInFailed(Trouble.PASSWORD, "") }
        run.start(true); loop.run(24 * 3_600_000)
        assertEquals(1, server.connects.size)
        assertEquals(Trouble.PASSWORD, run.trouble)
    }

    @Test fun aBadCertificateIsTriedAgainSlowly() {
        repeat(3) { server.tries += { throw SignInFailed(Trouble.CERTIFICATE, "") } }
        run.start(true); loop.run()
        assertEquals(Trouble.CERTIFICATE, run.trouble)
        loop.run(60_000)
        assertEquals(Link.ONLINE, run.link)
    }

    @Test fun withoutANetworkNothingIsTried() {
        run.start(false); loop.run(600_000)
        assertEquals(0, server.connects.size); assertEquals(Link.NO_NETWORK, run.link)
        run.network(true); loop.run()
        assertEquals(Link.ONLINE, run.link)
    }

    @Test fun aNewNetworkIsNotWaitedFor() {
        begin(); run.network(true); loop.run()
        assertEquals(listOf(true), server.closed)
        assertEquals(2, server.connects.size)
    }

    @Test fun aDeadConnectionIsFoundWhenThePhoneWakes() {
        begin(); server.answers = false; run.tick(); loop.run()
        assertEquals(Link.WAITING, run.link)
        loop.run(3_000); assertEquals(Link.ONLINE, run.link)
    }

    @Test fun newsOfAnOldConnectionDoNotEndTheNewOne() {
        begin(); server.events.lost(); loop.run()
        assertEquals(Link.ONLINE, run.link)
    }

    @Test fun stoppedIsStopped() {
        begin(); run.stop(); server.events.lost(); run.tick(); run.network(true); loop.run(3_600_000)
        assertEquals(1, server.connects.size); assertEquals(Link.OFF, run.link)
        assertEquals(false, server.closed.last())
    }

    @Test fun whatIsWrittenWithoutAConnectionWaitsInItsOrder() {
        listOf("1", "2", "3").forEach { write(it) }
        assertTrue(server.sent.isEmpty())
        begin()
        assertEquals(listOf("1", "2", "3"), server.sent.map { it.text })
        assertTrue("not sent before the server says so", lines().all { it.stage == Stage.SENDING })
        server.events.taken("1"); loop.run()
        assertEquals(Stage.SENT, lines().first().stage)
    }

    @Test fun aCutWhileSendingLosesNothingAndDoublesNothing() {
        server.archive = emptyList()
        begin(); write("1"); write("2")
        // the server had taken the first; the word of it was lost with the connection
        server.archive = listOf(text("1", "1", "a1", out = true))
        server.cut(); loop.run(10_000)
        assertEquals(listOf("1", "2", "2"), server.sent.map { it.mid })
        assertEquals(listOf(Stage.SENT, Stage.SENDING), lines().map { it.stage })
    }

    @Test fun aConnectionThatGoesOnSendsNothingTwice() {
        begin(); write("1")
        server.tries += { true }
        server.cut(); loop.run(10_000)
        assertEquals(1, server.sent.size); assertEquals(1, server.asked.size)
        server.events.taken("1"); loop.run(); assertEquals(Stage.SENT, lines().single().stage)
    }

    @Test fun aConnectionThatBreaksOnSendingKeepsTheMessage() {
        begin(); server.refuse = { server.refuse = null; throw IOException() }
        write("1"); assertEquals(Stage.WAITING, lines().single().stage)
        loop.run(10_000); assertEquals(Stage.SENDING, lines().single().stage)
    }

    @Test fun whatNobodyCouldReadIsNotSent() {
        begin(); server.refuse = { throw CantSend(Why.NO_DEVICE) }
        write("1")
        assertEquals(Stage.FAILED, lines().single().stage); assertEquals(Why.NO_DEVICE, lines().single().why)
        assertTrue("it stays encrypted", lines().single().encrypted)
        loop.run(3_600_000); assertEquals("and is not tried again by itself", Stage.FAILED, lines().single().stage)
        server.refuse = null; db.retry(lines().single().id); run.flush(); loop.run()
        assertTrue(server.sent.single().encrypted)
    }

    @Test fun theFirstLookIntoTheArchiveIsNoNews() {
        server.archive = listOf(text("a", "1", "a1"), text("b", "2", "a2"), text("c", "3", "a3"))
        begin()
        assertEquals(listOf("a", "b", "c"), lines().map { it.text })
        assertTrue(news.isEmpty() && server.confirmed.isEmpty()); assertEquals(0, db.convs().single().unread)
        server.archive = server.archive!! + text("d", "4", "a4")
        server.cut(); loop.run(10_000)
        assertEquals("a3", server.asked.last()!!.aid)
        assertEquals(listOf(ANN), news); assertEquals(1, db.convs().single().unread)
    }

    @Test fun nothingIsMissedWhenTheArchiveIsCutShort() {
        server.archive = emptyList(); begin()
        val all = List(6) { text("t$it", "m$it", "a$it") }
        server.archive = all; server.pageBreak = 1
        // the newest comes live as well, on the connection that breaks while the archive is read
        server.tries += { server.events.arrived(all[5]); false }
        server.cut(); loop.run(60_000)
        assertEquals(all.map { it.mid }.toSet(), lines().map { it.mid }.toSet())
        assertEquals(6, lines().size)
    }

    @Test fun aMessageIsOpenedOnce() {
        begin(); var n = 0
        fun m(aid: String) = Incoming(Incoming.What.MESSAGE, ANN, false, "m", aid, 5) { n++; Body.Text("t", true) }
        server.events.arrived(m("")); server.events.arrived(m("a1")); server.events.arrived(m("a1")); loop.run()
        assertEquals(1, n); assertEquals(1, lines().size)
    }

    @Test fun aReceiptIsForWhatWasReadByAKnownPerson() {
        begin()
        server.events.arrived(text("from a stranger", "1")); loop.run()
        assertTrue(server.confirmed.isEmpty())
        db.name(me, ANN, "Ann")
        server.events.arrived(text("x", "2")); server.events.arrived(text("x", "3", asks = false)); server.events.arrived(text("x", "4", out = true))
        for (w in listOf(Why.UNREADABLE, Why.NOT_FOR_US)) server.events.arrived(Incoming(Incoming.What.MESSAGE, ANN, false, "u$w", "", 5, asksReceipt = true) { Body.None(w) })
        loop.run()
        assertEquals(listOf("2"), server.confirmed)
        assertEquals("and is shown all the same", listOf(Why.UNREADABLE, Why.NOT_FOR_US), lines().takeLast(2).map { it.why })
    }

    @Test fun aMessageThatBlowsUpTheReaderIsAnUnreadableOne() {
        begin()
        server.events.arrived(Incoming(Incoming.What.MESSAGE, ANN, false, "1", "", 5) { throw StackOverflowError() })
        server.events.arrived(text("after it", "2")); loop.run()
        assertEquals(listOf(Why.UNREADABLE, Why.NONE), lines().map { it.why })
        assertEquals(Link.ONLINE, run.link)
    }

    @Test fun messagesFromBeforeThisPhoneAreOneLine() {
        server.archive = List(5) { Incoming(Incoming.What.MESSAGE, ANN, false, "$it", "a$it", 5) { Body.TooOld } } + text("new", "n", "an")
        begin()
        assertEquals(listOf(Way.NOTE, Way.IN), lines().map { it.way })
    }

    @Test fun receiptsAndAnswersOfTheServerMoveTheMessage() {
        begin(); write("1"); write("2")
        fun about(w: Incoming.What, id: String, out: Boolean = false) { server.events.arrived(Incoming(w, ANN, out, "", "", 5, about = id, note = "no such user")); loop.run() }
        about(Incoming.What.DELIVERED, "1"); assertEquals(Stage.DELIVERED, lines()[0].stage)
        about(Incoming.What.READ, "1"); assertEquals(Stage.READ, lines()[0].stage)
        about(Incoming.What.ERROR, "2"); assertEquals(Stage.FAILED, lines()[1].stage); assertEquals("no such user", lines()[1].note)
        server.events.arrived(text("x", "3")); loop.run()
        about(Incoming.What.READ, "3", out = true); assertEquals(listOf(ANN), elsewhere); assertEquals(0, db.convs().single().unread)
    }

    // ---- whether a chat is encrypted ----

    private fun settled(can: Boolean?) { server.can = can; run.settle(ANN); loop.run() }

    @Test fun aChatIsEncryptedUnlessTheContactCertainlyCant() {
        begin(); db.begin(me, ANN)
        settled(null); assertTrue(db.conv(me, ANN)!!.encrypted)
        settled(false); assertFalse(db.conv(me, ANN)!!.encrypted); assertTrue(db.hasNote(me, ANN, Note.NOT_ENCRYPTED))
        settled(true); assertTrue(db.conv(me, ANN)!!.encrypted)
    }

    @Test fun encryptionIsNeverTakenOffAChatThatHadIt() {
        begin(); server.events.arrived(text("secret", "1")); loop.run()
        settled(false); assertTrue(db.conv(me, ANN)!!.encrypted)
    }

    @Test fun theUsersChoiceStays() {
        begin(); db.encrypted(me, ANN, false, true)
        settled(true); assertFalse(db.conv(me, ANN)!!.encrypted)
        db.encrypted(me, ANN, true, true)
        settled(false); assertTrue(db.conv(me, ANN)!!.encrypted)
    }
}
