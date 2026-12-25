// SPDX-License-Identifier: AGPL-3.0-only
package com.bompotis.etesian.messaging.chat

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ChatDbTest {
    private val sql = TestSql(ChatDb.MAKE)
    private val db = ChatDb(sql, TestVault())
    private val me = db.save(Account(0, "me@example.org", "secret", resource = "r"))

    private fun come(i: Incoming, t: String = "hi") = db.add(me, i, t, true, Why.NONE)
    private fun texts() = db.messages(me, ANN, 100).map { it.text }
    private fun stage() = db.messages(me, ANN, 100).last().stage

    @Test fun aPasswordIsNotReadableInTheFile() {
        assertEquals("secret", db.accounts().single().password)
        assertEquals("terces", sql.rows("SELECT password FROM account") { String(it.blob(0)!!) }.single())
    }

    @Test fun anAccountIsChangedAndRemovedWithItsMessages() {
        val a = db.accounts().single()
        db.save(a.copy(password = "new", receive = Receive.WHILE_OPEN))
        assertEquals(Receive.WHILE_OPEN, db.accounts().single().receive)
        assertEquals("new", db.accounts().single().password)
        come(text("hi", "1"))
        db.remove(me)
        assertTrue(db.accounts().isEmpty() && db.convs().isEmpty() && db.messages(me, ANN, 9).isEmpty())
    }

    @Test fun linesStandInTheOrderTheyCameWhateverTheirTimes() {
        come(text("", "1", time = 50), "first"); come(text("", "2", time = 10), "second"); come(text("", "3", time = 50), "third")
        assertEquals(listOf("first", "second", "third"), texts())
        assertEquals(listOf("second", "third"), db.messages(me, ANN, 2).map { it.text })
    }

    @Test fun theArchivesCopyOfALiveMessageIsNotKeptTwice() {
        come(text("", "m1"))
        assertTrue(db.has(me, text("", "m1", "a1")))
        // the copy learned its number from it
        assertTrue(db.has(me, text("", "", "a1")))
        assertFalse(db.has(me, text("", "m1", "a1", peer = "bob@example.org")))
    }

    @Test fun twoMessagesWithOneIdAreTwoWhereTheArchiveSaysSo() {
        come(text("", "1", "a1"))
        assertFalse(db.has(me, text("", "1", "a2")))
        assertFalse(db.has(me, text("", "1", "a2", out = true)))
    }

    @Test fun aMessageFoundInTheArchiveWasSent() {
        db.write(me, ANN, "hello", true, "m1", 5)
        db.stage(db.waiting(me).single().id, Stage.SENDING)
        assertTrue(db.has(me, text("hello", "m1", "a1", out = true)))
        assertEquals(Stage.SENT, stage())
        db.sendAgain(me)
        assertTrue(db.waiting(me).isEmpty())
    }

    @Test fun aStageOnlyMovesOn() {
        db.write(me, ANN, "hello", true, "m1", 5)
        assertTrue(db.moved(me, ANN, "m1", Stage.DELIVERED))
        assertFalse(db.moved(me, null, "m1", Stage.SENT))
        assertFalse("somebody else's receipt", db.moved(me, "bob@example.org", "m1", Stage.READ))
        assertTrue(db.read(me, ANN, "m1"))
        assertFalse(db.moved(me, ANN, "m1", Stage.DELIVERED))
        assertEquals(Stage.READ, stage())
    }

    @Test fun readCountsForWhatArrivedBeforeIt() {
        listOf("m1", "m2", "m3").forEach { db.write(me, ANN, it, true, it, 5) }
        db.moved(me, ANN, "m1", Stage.DELIVERED); db.moved(me, ANN, "m3", Stage.DELIVERED)
        db.read(me, ANN, "m2"); db.read(me, ANN, "m3")
        assertEquals(listOf(Stage.READ, Stage.WAITING, Stage.READ), db.messages(me, ANN, 9).map { it.stage })
    }

    @Test fun aRefusedMessageIsSentAgainAsTheChatIsSetNow() {
        val id = db.write(me, ANN, "hello", true, "m1", 5)
        db.stage(id, Stage.FAILED, Why.NO_DEVICE)
        assertFalse(db.moved(me, ANN, "m1", Stage.SENT))
        db.encrypted(me, ANN, false, true)
        assertTrue(db.retry(id))
        assertFalse(db.waiting(me).single().encrypted)
    }

    @Test fun unreadIsCountedAndForgotten() {
        come(text("", "1")); come(text("", "2"))
        assertEquals(2, db.convs().single().unread)
        assertEquals(2, db.unread(me, ANN, 9).size)
        assertTrue(db.seen(me, ANN)); assertFalse(db.seen(me, ANN))
        assertEquals(0, db.convs().single().unread)
        come(text("", "3")); come(text("", "4"))
        assertTrue("read elsewhere up to 3", db.seen(me, ANN, "3"))
        assertEquals(1, db.convs().single().unread)
        assertFalse("never back", db.seen(me, ANN, "1"))
    }

    @Test fun anAnswerFromAnotherDeviceReadsTheChat() {
        come(text("", "1")); come(text("", "2", out = true), "from the computer")
        assertEquals(0, db.convs().single().unread)
        assertTrue(db.known(me, ANN))
    }

    @Test fun aStrangerIsNotKnownUntilWrittenTo() {
        come(text("", "1"))
        assertFalse(db.known(me, ANN))
        db.write(me, ANN, "who are you", true, "m", 6)
        assertTrue(db.known(me, ANN))
    }

    @Test fun notesAreNoMessages() {
        db.note(me, ANN, Note.NEW_DEVICE, "7", 5)
        assertTrue(db.convs().isEmpty())
        come(text("", "1"), "hi"); db.note(me, ANN, Note.NEW_KEY, "7", 6)
        assertEquals("hi", db.convs().single().last)
        assertEquals(1, db.convs().single().unread)
        assertTrue(db.search(listOf("NEW"), 0, 9).isEmpty())
    }

    @Test fun theSearchTakesWordsAsTheyAre() {
        come(text("", "1", time = 10), "100% sure_thing"); come(text("", "2", time = 20), "100 sure things")
        assertEquals(listOf("100% sure_thing"), db.search(listOf("100%"), 0, 9).map { it.text })
        assertEquals(listOf("100% sure_thing"), db.search(listOf("sure_"), 0, 9).map { it.text })
        assertEquals(listOf("100 sure things", "100% sure_thing"), db.search(listOf("sure", "ann"), 0, 9).map { it.text })
        assertEquals(1, db.search(listOf("sure"), 15, 9).size)
        db.add(me, text("", "3"), "", true, Why.UNREADABLE)
        assertEquals("what can't be read can't be found", 2, db.search(listOf("ann"), 0, 9).size)
    }

    @Test fun theSearchLeavesOutBeforeItCounts() {
        fun Incoming.from(p: String) = Incoming(what, p, out, mid, aid, time)
        db.add(me, text("", "1", time = 10).from("o'hara@b.example"), "dinner", false, Why.NONE)
        db.add(me, text("", "2", time = 20), "dinner", true, Why.NONE); db.add(me, text("", "3", time = 30).from("c@b.example"), "dinner", true, Why.NONE)
        fun found(limit: Int, encrypted: Boolean?, vararg only: String) =
            db.search(listOf("dinner"), 0, limit, encrypted, only.map { me to it }.takeIf { it.isNotEmpty() }).map { it.peer }
        assertEquals(listOf("o'hara@b.example"), found(1, false)); assertEquals(listOf("c@b.example", ANN), found(9, true))
        assertEquals(listOf("o'hara@b.example"), found(1, null, "o'hara@b.example")); assertEquals(listOf(ANN), found(1, true, ANN, "o'hara@b.example"))
        assertTrue(db.search(listOf("dinner"), 0, 9, null, emptyList()).isEmpty())
        assertTrue(db.search(listOf("dinner"), 0, 9, null, listOf(me + 1 to ANN)).isEmpty())
        assertEquals(setOf(true, false), db.encryption()); assertEquals(setOf(true), db.encryption(me, ANN)); assertEquals(setOf<Boolean>(), db.encryption(me, "nobody@b.example"))
    }

    @Test fun aDeletedChatIsGoneButTheContactStaysKnown() {
        db.write(me, ANN, "a", true, "m", 5); db.encrypted(me, ANN, false, true)
        db.delete(me, ANN)
        assertTrue(db.convs().isEmpty())
        assertTrue(db.known(me, ANN) && db.conv(me, ANN)!!.byUser)
    }
}
