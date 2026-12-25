// SPDX-License-Identifier: AGPL-3.0-only
package com.android.messaging.etesian

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** What the user has begun to write in a conversation stays when something else sends a message there. */
class DraftStaysTest {
    private val root = generateSequence(File("").absoluteFile) { it.parentFile }.first { File(it, "upstream.lock").exists() }
    private val src = File(root, "work/messaging/src/com/android/messaging")

    /** insertNewMessage clears the draft, as is right for what was sent from the conversation itself. */
    @Test fun nothingOfEtesiansSendsTheWayThatClearsIt() {
        val all = File(src, "etesian").walk().filter { it.extension == "kt" }.toList(); assertTrue(all.size > 10)
        assertEquals(emptyList<String>(), all.filter { "insertNewMessage(" in it.readText() }.map { it.name })
        assertEquals(setOf("CompanionSms.kt", "Outgoing.kt"), all.filter { Regex("InsertNewMessageAction\\.insert(BesideDraft|Written)\\(").containsMatchIn(it.readText()) }.map { it.name }.toSet())
    }

    @Test fun theDraftIsClearedOnlyWhereItWasSent() {
        val t = File(src, "datamodel/action/InsertNewMessageAction.java").readText()
        val clears = Regex("(\\S.*)\\n\\s*BugleDatabaseOperations\\.updateDraftMessageData\\(").findAll(t).map { it.groupValues[1] }.toList()
        assertEquals(listOf("if (!keepDraft) {", "if (!keepDraft) {"), clears)
        for (f in listOf("insertBesideDraft", "insertWritten"))
            assertTrue(f, "KEY_KEEP_DRAFT, true" in t.substringAfter("static void $f(").substringBefore("action.start()"))
    }
}
