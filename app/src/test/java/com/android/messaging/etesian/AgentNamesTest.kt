// SPDX-License-Identifier: AGPL-3.0-only
package com.android.messaging.etesian

import java.text.Collator
import java.util.Locale
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** How "To:" finds agents among the contacts (AgentPicks). */
class AgentNamesTest {
    private val order = Collator.getInstance(Locale.ENGLISH).apply { strength = Collator.PRIMARY }

    @Test fun eachWordTypedBeginsAWordOfTheName() {
        assertTrue(AgentNames.matches("News Helper", "ne")); assertTrue(AgentNames.matches("News Helper", "HELP")); assertTrue(AgentNames.matches("News Helper", "he ne"))
        assertFalse(AgentNames.matches("News Helper", "ews")); assertFalse(AgentNames.matches("News Helper", "news bob"))
        assertFalse(AgentNames.matches("News Helper", "")); assertFalse(AgentNames.matches("News Helper", " ,"))
        assertTrue(AgentNames.matches("Οδηγός 2", "οδ"))
        assertFalse(AgentNames.matches("Alex", "+3069"))
    }

    @Test fun anAgentStandsByTheAlphabetAfterAContactOfItsName() {
        val l = listOf("Alex", "Alex", "Bob", "Zoe")
        assertEquals(2, AgentNames.place(l, "alex", order))
        assertEquals(2, AgentNames.place(l, "Anna", order))
        assertEquals(0, AgentNames.place(l, "Aaron", order))
        assertEquals(4, AgentNames.place(l, "Zoe", order))
        assertEquals(0, AgentNames.place(emptyList(), "Alex", order))
    }
}
