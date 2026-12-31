// SPDX-License-Identifier: AGPL-3.0-only
package com.android.messaging.etesian.search

import com.android.messaging.etesian.ChatKind
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** The search API's own logic (patches/messaging/0005-search-api.patch, docs/search-api.md). */
class SearchApiTest {

    @Test fun aQueryIsItsWordsAndTooShortIsNothing() {
        assertEquals(listOf("dinner", "at", "8"), SearchApi.words("  dinner  at\t8 "))
        assertEquals(emptyList<String>(), SearchApi.words("a"))
        assertEquals(emptyList<String>(), SearchApi.words("   "))
        assertEquals(emptyList<String>(), SearchApi.words(null))
        assertEquals(8, SearchApi.words((1..20).joinToString(" ") { "w$it" }).size)
        assertEquals(64, SearchApi.words("x".repeat(500)).single().length)
    }

    @Test fun limitAndSinceAreNumbersWithinBounds() {
        assertEquals(20, SearchApi.limit(null)); assertEquals(20, SearchApi.limit("1; DROP TABLE messages"))
        assertEquals(1, SearchApi.limit("0")); assertEquals(1, SearchApi.limit("-5")); assertEquals(100, SearchApi.limit("100000"))
        assertEquals(7, SearchApi.limit("7"))
        assertEquals(0L, SearchApi.since(null)); assertEquals(0L, SearchApi.since("-1")); assertEquals(0L, SearchApi.since("0 OR 1=1"))
        assertEquals(1700000000000L, SearchApi.since("1700000000000"))
    }

    @Test fun likeWildcardsInAWordAreLetters() {
        assertEquals("%100\\%%", SearchApi.like("100%"))
        assertEquals("%a\\_b%", SearchApi.like("a_b"))
        assertEquals("%c:\\\\dir%", SearchApi.like("c:\\dir"))
        assertEquals("%o'brien%", SearchApi.like("o'brien"))
    }

    @Test fun whatTheCallerTypedIsNeverInTheSql() {
        val evil = listOf("x' OR '1'='1", "%\"; DROP TABLE messages;--")
        for (q in listOf(SearchApi.textSearch(evil, 5, 10), SearchApi.chatSearch(evil, 5000, 10))) {
            assertFalse(q.sql, q.sql.contains("DROP") || q.sql.contains("1'='1"))
            // one time, then each word once for each of the three columns it may be in
            assertEquals(1 + 2 * 3, q.args.size)
            assertEquals(q.args.size, q.sql.count { it == '?' })
            assertEquals("%x' OR '1'='1%", q.args[1])
            assertEquals("%\\%\"; DROP TABLE messages;--%", q.args[4])
            assertEquals(2 * 3, Regex("LIKE \\? ESCAPE '\\\\'").findAll(q.sql).count())
        }
    }

    @Test fun textSearchReadsTextPartsOfSentAndReceivedMessagesNewestFirst() {
        val q = SearchApi.textSearch(listOf("dinner"), 1234, 5)
        assertTrue(q.sql, q.sql.contains("p.content_type='text/plain'") && q.sql.contains("m.message_status<>3"))
        assertTrue(q.sql, q.sql.contains("(p.text LIKE ? ESCAPE '\\' OR c.name LIKE ? ESCAPE '\\' OR c.participant_normalized_destination LIKE ? ESCAPE '\\')"))
        assertTrue(q.sql, q.sql.endsWith(" ORDER BY m.received_timestamp DESC LIMIT 5"))
        assertArrayEquals(arrayOf("1234", "%dinner%", "%dinner%", "%dinner%"), q.args)
        assertTrue(SearchApi.textSearch(listOf("ab"), 0, 100000).sql.endsWith(" LIMIT 100"))
    }

    @Test fun chatsKeepSecondsSoSinceIsGivenInSeconds() {
        val q = SearchApi.chatSearch(listOf("dinner"), 1700000000999, 5)
        assertEquals("1700000000", q.args[0])
        assertTrue(q.sql, q.sql.endsWith(" ORDER BY m.ts DESC LIMIT 5"))
        assertEquals(1700000000000L, SearchApi.chatHit("etesian-chat:irc:1\t#room", 9, "irc:1", "#room", "Room", "hi", 1700000000, "in", 0).timestamp)
    }

    @Test fun aTextIsInOrOutSmsOrMmsAndUnreadOnlyWhenReceived() {
        val got = SearchApi.textHit(42, 7, "Maria", "+306900000000", "Dinner at 8?", 1000, 100, 0, 0)
        assertEquals(SearchApi.Hit("7", "42", "Maria", "+306900000000", "Dinner at 8?", 1000, true, "sms", 1), got)
        val sent = SearchApi.textHit(43, 7, null, null, null, 2000, 1, 1, 0)
        assertEquals(SearchApi.Hit("7", "43", "", "", "", 2000, false, "mms", 0), sent)
        assertEquals(0, SearchApi.textHit(44, 7, "Maria", "", "x", 1, 100, 0, 1).unread)
        assertEquals("mms", SearchApi.textProtocol(2)); assertEquals("sms", SearchApi.textProtocol(-1))
    }

    @Test fun aChatIsNamedByItsNetwork() {
        val m = SearchApi.chatHit("etesian-chat:signal:acc\t+3069", 12, "signal:acc", "+3069", "", "see you", 50, "out", 3)
        assertEquals(SearchApi.Hit("etesian-chat:signal:acc\t+3069", "12", "+3069", "+3069", "see you", 50000, false, "signal", 0, ChatKind.CHAT), m)
        // a conversation (no message): the count of unread messages as it is
        assertEquals(3, SearchApi.chatHit("c", null, "irc:1", "#r", "Room", "last", 50, "in", 3).unread)
        assertEquals(1, SearchApi.chatHit("c", 5, "irc:1", "#r", "Room", "last", 50, "in", 3).unread)
    }

    @Test fun bothKindsTogetherNewestFirstWithinTheLimit() {
        fun h(t: Long) = SearchApi.Hit("c", "$t", "n", "a", "x", t, true, "sms", 0)
        assertEquals(listOf(9L, 7L, 5L), SearchApi.merge(listOf(h(9), h(5), h(1)), listOf(h(7), h(3)), 3).map { it.timestamp })
    }

    @Test fun aRowIsTheContractsColumns() {
        val h = SearchApi.Hit("7", "42", "Maria", "+306900000000", "Dinner\nat 8?", 1000, true, "sms", 1)
        val row = SearchApi.searchRow(0, h, listOf("dinner"), "com.bompotis.etesian.messaging", smsApp = true)
        assertEquals(SearchApi.SEARCH_COLUMNS.size, row.size)
        assertArrayEquals(arrayOf<Any?>(0L, "7", "42", "Maria", "+306900000000", "Dinner at 8?", 1000L, "in", "sms", 1, "copy,share,delete",
            "intent:#Intent;action=com.bompotis.etesian.messaging.OPEN_CONVERSATION;package=com.bompotis.etesian.messaging;" +
                "S.conversation_id=7;S.message_id=42;end"), row)
        val conv = SearchApi.conversationRow(3, h.copy(message = "", unread = 4), "com.android.messaging")
        assertEquals(SearchApi.CONVERSATION_COLUMNS.size, conv.size)
        assertArrayEquals(arrayOf<Any?>(3L, "7", "Maria", "+306900000000", "Dinner at 8?", 1000L, "in", "sms", 4,
            "intent:#Intent;action=com.bompotis.etesian.messaging.OPEN_CONVERSATION;package=com.android.messaging;S.conversation_id=7;end"), conv)
    }

    @Test fun onlyATextCanBeActedOnAndDeletedOnlyByTheSmsApp() {
        val h = SearchApi.Hit("7", "42", "Maria", "+306900000000", "x", 1, true, "sms", 1)
        assertEquals("copy,share,delete", SearchApi.can(h, true))
        assertEquals("copy,share", SearchApi.can(h, false))
        assertEquals("", SearchApi.can(h.copy(kind = ChatKind.CHAT), true))
        assertEquals("", SearchApi.can(h.copy(message = ""), true))
    }

    @Test fun aChatsIdSurvivesTheIntentUri() {
        val uri = SearchApi.openUri("p", "etesian-chat:irc:1\t#room é;x", "12")
        assertTrue(uri, uri.contains("S.conversation_id=etesian-chat%3Airc%3A1%09%23room%20%C3%A9%3Bx;S.message_id=12;end"))
        assertEquals("a-b_c.d~e!f*g'(h)", SearchApi.encode("a-b_c.d~e!f*g'(h)"))
    }

    @Test fun aLongTextIsCutAroundTheWordFound() {
        assertEquals("short text", SearchApi.snippet(" short\n text ", listOf("text")))
        val long = "start " + "filler ".repeat(60) + "the keyword is here " + "tail ".repeat(60)
        val s = SearchApi.snippet(long, listOf("KEYWORD"))
        assertTrue(s, s.length <= 140 && s.contains("keyword") && s.startsWith("…") && s.endsWith("…"))
        val early = SearchApi.snippet("keyword " + "tail ".repeat(60), listOf("keyword"))
        assertTrue(early, early.length <= 140 && early.startsWith("keyword") && early.endsWith("…"))
        val end = SearchApi.snippet("filler ".repeat(60) + "keyword", listOf("keyword"))
        assertTrue(end, end.length <= 140 && end.endsWith("keyword") && end.startsWith("…"))
        // no word in the text (the name matched): its start
        assertTrue(SearchApi.snippet("abc ".repeat(100), listOf("zzz")).startsWith("abc abc"))
    }

    @Test fun aLimitToSomeConversationsIsPartOfTheQuery() {
        val t = SearchApi.textSearch(listOf("ab"), 0, 5, setOf(7L, 9L))
        assertTrue(t.sql, t.sql.contains(" AND m.conversation_id IN (7,9) AND (") && t.sql.endsWith(" LIMIT 5"))
        assertTrue(SearchApi.textSearch(listOf("ab"), 0, 5, emptySet()).sql.contains(" IN () ")); assertTrue(" IN " !in SearchApi.textSearch(listOf("ab"), 0, 5).sql)
        assertTrue(SearchApi.recentTexts(5, setOf(7L)).sql.contains(" AND c._id IN (7) ORDER BY"))
        // a chat's id holds what the other side is called: it stays a string
        val c = SearchApi.chatSearch(listOf("ab"), 0, 5, listOf("irc:1\tO'Brien') OR 1=1 --"))
        assertTrue(c.sql, c.sql.contains(" IN ('irc:1\tO''Brien'') OR 1=1 --')"))
        assertTrue(SearchApi.recentChats(Int.MAX_VALUE).sql.endsWith("ORDER BY ts DESC")); assertTrue(SearchApi.recentChats(500).sql.endsWith("LIMIT 100"))
    }
}
