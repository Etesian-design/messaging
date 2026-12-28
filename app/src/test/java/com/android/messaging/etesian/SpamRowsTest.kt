/*
 * SPDX-FileCopyrightText: 2026 Etesian
 * SPDX-License-Identifier: Apache-2.0
 */
package com.android.messaging.etesian

import org.junit.Assert.assertEquals
import org.junit.Test

/** Which conversations the list and Spam ask for. Whether they are archived is no part of it. */
class SpamRowsTest {
    @Test fun nothingMarkedIsNothingInSpamAndEverythingInTheList() {
        assertEquals("(0)", SpamRows.where(emptyList(), emptyList(), true))
        assertEquals("(NOT (0))", SpamRows.where(emptyList(), emptyList(), false))
    }

    @Test fun aSenderOrAConversationOnItsOwn() {
        assertEquals("(IFNULL(participant_normalized_destination,'') IN ('+306900000001'))", SpamRows.where(listOf("+306900000001"), emptyList(), true))
        assertEquals("(NOT (_id IN ('7')))", SpamRows.where(emptyList(), listOf("7"), false))
        assertEquals("(IFNULL(c.participant_normalized_destination,'') IN ('WIN') OR c._id IN ('7','9'))",
            SpamRows.where(listOf("WIN"), listOf("7", "9"), true, "c."))
    }

    @Test fun aSenderCanCallThemselvesAnything() =
        assertEquals("(IFNULL(participant_normalized_destination,'') IN ('Joe''s') OR _id IN ())",
            SpamRows.where(listOf("Joe's"), listOf("1) OR (1=1"), true))
}
