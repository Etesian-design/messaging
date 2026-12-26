// SPDX-License-Identifier: AGPL-3.0-only
package com.android.messaging.etesian

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** What the user writes to people where there is no text field is looked at before it is sent, as Send does: it may be for an agent. */
class NoTextFieldTest {
    private val root = generateSequence(File("").absoluteFile) { it.parentFile }.first { File(it, "upstream.lock").exists() }
    private val src = File(root, "work/messaging/src/com/android/messaging")

    @Test fun everyWayToSendATextIsKnown() {
        val all = src.walk().filter { it.extension == "kt" || it.extension == "java" }
        assertEquals(setOf("NoConfirmationSmsSendService.java", "ConversationData.java", "CompanionSms.kt", "Outgoing.kt"),
            all.filter { Regex("InsertNewMessageAction\\s*\\.\\s*insert\\w+\\(").containsMatchIn(it.readText()) }.map { it.name }.toSet())
    }

    @Test fun itIsLookedAtFirst() {
        File(src, "datamodel/NoConfirmationSmsSendService.java").readText().substringAfter("onHandleIntent(final").let { t ->
            for (f in listOf("Held.outside(", "Held.reply(")) assertTrue(f, t.indexOf(f) in 1 until t.indexOf("InsertNewMessageAction.insert"))
        }
        File(src, "etesian/CompanionSms.kt").readText().let { t ->
            for (f in listOf("queued", "sendNow")) t.substringAfter("private fun $f(").let { b -> assertTrue(f, b.indexOf("Held.mayGo(") in 1 until b.indexOf(" send(")) }
        }
        File(root, "chat/src/main/java/com/bompotis/etesian/messaging/chat/ChatService.kt").readText().substringAfter("REPLY ->").let { t ->
            assertTrue(t.indexOf("ChatNotifier.held(") in 1 until t.indexOf(".write("))
        }
    }
}
