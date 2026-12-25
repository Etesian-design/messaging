// SPDX-License-Identifier: AGPL-3.0-only
package com.android.messaging.etesian.widget

import com.android.messaging.etesian.ChatKind
import com.android.messaging.etesian.ChatThread
import com.android.messaging.etesian.ChatThread.Line
import com.android.messaging.etesian.ChatThread.Side
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.Instant
import java.time.ZoneId

/** What may stand in a widget, and what fits in it (patches/messaging/0014-widgets.patch). */
class WidgetRulesTest {
    private fun row(id: String, time: Long, unread: Boolean = false) = WidgetRow(id, id, "", null, Words.TEXT, "", time, unread)

    @Test fun encryptedTextIsLeftOutUntilItIsTurnedOn() {
        val r = row("a", 1, unread = true)
        val out = WidgetRules.row(r, ChatKind.ENCRYPTED, "secret", Choice())
        assertEquals(Words.ENCRYPTED, out.words)
        assertFalse("secret" in out.toString())
        assertTrue(out.unread) // that there is something new still shows
        assertEquals("secret", WidgetRules.row(r, ChatKind.ENCRYPTED, "secret", Choice(encrypted = true)).text)
        for (k in listOf(ChatKind.TEXT, ChatKind.CHAT)) assertEquals("hello", WidgetRules.row(r, k, "hello", Choice()).text)
    }

    @Test fun aReplyPreparedInAnEncryptedChatIsLeftOutAsItsMessagesAre() {
        val draft = row("a", 1, unread = true).copy(state = WidgetRow.State.DRAFT)
        assertEquals(Words.ENCRYPTED to "", WidgetRules.row(draft, ChatKind.ENCRYPTED, "On my way", Choice()).let { it.words to it.text })
        assertEquals(draft.copy(text = "On my way"), WidgetRules.row(draft, ChatKind.CHAT, "On my way", Choice()))
    }

    @Test fun hiddenTextIsLeftOutOfEveryKind() {
        for (k in ChatKind.entries) for (e in listOf(true, false)) {
            val out = WidgetRules.row(row("a", 1), k, "secret", Choice(hide = true, encrypted = e))
            assertEquals(Words.HIDDEN, out.words)
            assertFalse("secret" in out.toString())
        }
    }

    @Test fun theNewestOfEveryKindTogether() {
        val rows = listOf(row("text", 5), row("old", 1), row("chat", 9), row("ai", 7))
        assertEquals(listOf("chat", "ai", "text"), WidgetRules.latest(rows, 3).map { it.id })
        assertEquals(WidgetRules.ROWS, WidgetRules.latest((1..100).map { row("$it", it.toLong()) }).size)
    }

    @Test fun aConversationsMessagesWithoutItsNotes() {
        val lines = listOf(Line(1, Side.IN, "one", 1, "Ann"), Line(2, Side.NOTE, "a new device", 2), Line(3, Side.OUT, "two", 3, failed = true))
        val out = WidgetRules.lines(lines, Choice())
        assertEquals(listOf("one", "two"), out.map { it.text })
        assertEquals(listOf(false, true), out.map { it.mine })
        assertEquals("Ann", out[0].sender)
        assertTrue(out[1].failed)
        assertEquals(listOf("two"), WidgetRules.lines(lines, Choice(), 1).map { it.text })
    }

    @Test fun ofMessagesNotToBeSeenOnlyTheNewestSaysThatItIsThere() {
        val lines = (1L..5L).map { Line(it, Side.IN, "secret $it", it, encrypted = true) }
        val out = WidgetRules.lines(lines, Choice()).single()
        assertEquals(Words.ENCRYPTED, out.words)
        assertEquals("", out.text)
        assertEquals(5L, out.time)
        assertEquals(5, WidgetRules.lines(lines, Choice(encrypted = true)).size)
        assertEquals(Words.HIDDEN, WidgetRules.lines(lines, Choice(hide = true, encrypted = true)).single().words)
        assertTrue(WidgetRules.lines(emptyList(), Choice()).isEmpty())
    }

    /** Encryption was turned on or off in between: each message by itself. */
    @Test fun messagesOfBothKindsInOneConversation() {
        val lines = listOf(Line(1, Side.IN, "secret", 1, encrypted = true), Line(2, Side.IN, "plain", 2), Line(3, Side.IN, "secret", 3, encrypted = true))
        assertEquals(listOf("plain" to Words.TEXT, "" to Words.ENCRYPTED), WidgetRules.lines(lines, Choice()).map { it.text to it.words })
        assertEquals(listOf("plain"), WidgetRules.lines(lines.take(2), Choice()).map { it.text })
    }

    @Test fun whoWroteAMessageIsSaidAsInTheConversation() {
        val l = listOf(ChatThread.Line(1, ChatThread.Side.OUT, "On my way", 1, by = "By the assistant"), ChatThread.Line(2, ChatThread.Side.OUT, "Me again", 2))
        assertEquals(listOf("By the assistant", ""), WidgetRules.lines(l, Choice()).map { it.by })
        assertEquals("By the assistant", WidgetRules.lines(l.take(1), Choice(hide = true)).single().by)
    }

    @Test fun aSmallWidgetHasTheWordsFirst() {
        val low = WidgetRules.fit(110f, 56f)
        assertEquals(WidgetRules.Fit(title = false, picture = 0, time = false, label = false, strip = false), low)
        assertEquals(WidgetRules.Fit(title = true, picture = 48, time = true, label = true, strip = true), WidgetRules.fit(1200f, 600f))
        // more room never takes something away
        val widths = listOf(110f, 160f, 200f, 260f, 300f, 700f); val heights = listOf(56f, 80f, 96f, 150f, 400f)
        fun parts(w: Float, h: Float) = WidgetRules.fit(w, h).run { listOf(title, time, label, strip).map { if (it) 1 else 0 } + picture }
        for (h in heights) widths.zipWithNext { a, b -> assertTrue(parts(a, h).zip(parts(b, h)).all { (x, y) -> x <= y }) }
        for (w in widths) heights.zipWithNext { a, b -> assertTrue(parts(w, a).zip(parts(w, b)).all { (x, y) -> x <= y }) }
    }

    @Test fun theDayEndsAtMidnightWhereThePhoneIs() {
        val athens = ZoneId.of("Europe/Athens")
        fun at(s: String) = Instant.parse(s).toEpochMilli()
        assertEquals(at("2026-12-25T22:00:00Z"), WidgetRules.nextDay(at("2026-12-25T18:26:00Z"), athens))
        assertEquals(at("2026-12-26T22:00:00Z"), WidgetRules.nextDay(at("2026-12-25T22:00:00Z"), athens))
        // the day summer time begins has 23 hours
        assertEquals(at("2026-03-29T21:00:00Z"), WidgetRules.nextDay(at("2026-03-28T22:00:00Z"), athens))
    }
}
