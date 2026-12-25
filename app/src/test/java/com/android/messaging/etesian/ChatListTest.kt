// SPDX-License-Identifier: AGPL-3.0-only
package com.android.messaging.etesian

import com.android.messaging.etesian.search.SearchApi
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** How chats and texts become one list (patches/messaging/0009-chat-register.patch). */
class ChatListTest {

    @Test fun theNewestIsFirstWhereverItCameFrom() {
        // three texts as Messaging sorts them, then two chats
        assertArrayEquals(intArrayOf(3, 0, 1, 4, 2), ChatList.newestFirst(longArrayOf(900, 500, 100, 1000, 300)))
        assertArrayEquals(intArrayOf(), ChatList.newestFirst(longArrayOf()))
    }

    @Test fun rowsOfOneTimeStayInTheirOrder() {
        assertArrayEquals(intArrayOf(1, 0, 2, 3), ChatList.newestFirst(longArrayOf(5, 7, 5, 5)))
        // a conversation without a time yet stands last
        assertArrayEquals(intArrayOf(1, 0), ChatList.newestFirst(longArrayOf(0, 1)))
    }

    @Test fun aChatFillsOnlyItsOwnColumns() {
        val row = ChatRow("etesian-chat:irc:1\tbob", "Bob", "Bob", "hello", 1234, unread = true, outgoing = false, ChatKind.CHAT)
        val c = ChatList.columns(row, 32, "messaging://avatar/l", 100)
        assertEquals(32, c.size)
        assertEquals(listOf<Any?>("etesian-chat:irc:1\tbob", "Bob", "messaging://avatar/l", "hello", 1234L, 0), c.take(6))
        assertEquals(1, c[11])
        assertEquals(100, c[14])
        assertEquals(setOf(0, 1, 2, 3, 4, 5, 11, 14), c.indices.filter { c[it] != null }.toSet())
        assertEquals(1, ChatList.columns(ChatRow("x", "", "", "", 0, unread = false, outgoing = true, ChatKind.CHAT), 32, null, 1)[5])
        assertNull(ChatList.columns(row, 32, null, 1)[2])
        assertEquals(1, ChatList.columns(ChatRow("x", "", "", "", 0, unread = false, outgoing = false, ChatKind.CHAT, archived = true), 32, null, 1)[ChatList.ARCHIVED])
        // what stands written there is the columns Messaging has for a text's draft
        assertEquals(listOf<Any?>(1, "On my way"), ChatList.columns(row, 32, null, 1, "On my way").let { listOf(it[15], it[18]) })
    }

    @Test fun anIdBelongsToOneSourceAndATextsToNone() {
        val prefixes = listOf("etesian-chat:", "etesian-ai:")
        assertEquals(0, ChatList.source("etesian-chat:irc:1\tbob", prefixes))
        assertEquals(1, ChatList.source("etesian-ai:5", prefixes))
        assertEquals(-1, ChatList.source("5", prefixes))
        assertEquals(-1, ChatList.source("", prefixes))
        assertEquals(-1, ChatList.source(null, prefixes))
    }

    @Test fun eachHitSaysWhatItWasWrittenIn() {
        assertEquals(ChatKind.TEXT, SearchApi.textHit(1, 2, "Ann", "+30", "hi", 1000, 100, 0, 1).kind)
        assertEquals(ChatKind.CHAT, SearchApi.chatHit("etesian-chat:irc:1\tbob", 1, "irc:1", "bob", "Bob", "hi", 1, "in", 0).kind)
    }

    /** A conversation belongs to one kind of chat: no source's ids may look like another's. */
    @Test fun everySourceHasAPrefixOfItsOwn() {
        val all = listOf(ChatList.COMPANION, ChatList.OWN, ChatList.AI)
        all.forEachIndexed { n, p -> assertEquals(n, ChatList.source(p + "1:somebody@example.org", all)) }
        all.forEach { a -> assertEquals(listOf(a), all.filter { a.startsWith(it) || it.startsWith(a) }) }
    }
}
