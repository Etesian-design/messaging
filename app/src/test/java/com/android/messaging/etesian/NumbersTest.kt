// SPDX-License-Identifier: AGPL-3.0-only
package com.android.messaging.etesian

import com.android.messaging.etesian.send.Numbers
import com.bompotis.etesian.messaging.access.Caution
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** Which numbers a message goes to without a question, only with one, and never. */
class NumbersTest {
    private fun of(words: String, country: String? = "gr", known: Boolean = false) = (Numbers.check(words, country, known) as Numbers.Fine).let { it.number to it.cautions }

    @Test fun aNumberOfTheCountryIsFine() {
        assertEquals("6912345678" to emptySet<Caution>(), of("691 234 5678"))
        assertEquals("+306912345678" to emptySet<Caution>(), of(" +30 (691) 234-5678 "))
        assertEquals("2101234567" to emptySet<Caution>(), of("210 1234567", "GR"))
    }

    @Test fun emergencyNumbersAreNeverWrittenTo() {
        for (n in listOf("112", "911", "999", "100", "166", "1-1-2", "+112", " 9 1 1 ", "\u0661\u0661\u0662")) for (c in listOf("gr", "us", null, ""))
            assertEquals("$n in $c", Numbers.Emergency, Numbers.check(n, c, true))
        assertEquals(Numbers.Emergency, Numbers.check("6912345678", "gr", true) { it == "6912345678" })
        assertEquals(Numbers.Emergency, Numbers.check("6912345678", "gr", true) { throw IllegalStateException("no phone") })
    }

    @Test fun whatMayCostExtraIsAskedAbout() {
        assertEquals(setOf(Caution.COSTS), of("901 234 5678", known = true).second)
        assertEquals(setOf(Caution.COSTS), of("+1 900 234 5678", "us").second)
        assertEquals(setOf(Caution.COSTS), of("+881 6 1234 5678").second)
        assertEquals(setOf(Caution.SHORT), of("54321", known = true).second)
    }

    @Test fun otherCountries() {
        assertEquals(setOf(Caution.ABROAD), of("+44 7400 123456").second); assertEquals(emptySet<Caution>(), of("+44 7400 123456", known = true).second)
        assertEquals(setOf(Caution.ABROAD), of("+30 691 234 5678", null).second)
        for ((n, c) in listOf("6912345678" to null, "+999 123 456 789" to "gr", "123456789012" to "gr", "+30 1" + "2345678" to "gr"))
            assertEquals(n, setOf(Caution.COUNTRY), of(n, c, known = true).second)
    }

    @Test fun whatIsNoNumberIsNobody() {
        for (n in listOf("", "Bank", "1-800-FLOWERS", "6912345678;ext=1", "6912345678,1", "*123#", "6912345678 2101234567 1", "+", "7"))
            assertTrue(n, Numbers.check(n, "gr", true) === Numbers.None)
    }
}
