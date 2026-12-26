package com.bompotis.etesian.messaging.ai

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class PlacingTest {
    /** Messages as their times, lines as minus their number (from 1). */
    private fun show(times: List<Long>, vararg lines: Long): List<Long> {
        val p = Placing.of(times.size, lines) { times[it] }
        lines.indices.forEach { assertEquals(it, p.line(p.placeOfLine(it))) }
        times.indices.forEach { assertEquals(it, p.message(p.placeOfMessage(it))); assertEquals(-1, p.line(p.placeOfMessage(it))) }
        return (0 until p.size).map { at -> p.line(at).let { if (it >= 0) -it - 1L else times[p.message(at)] } }
    }

    @Test fun byTimeAfterWhatWasThere() {
        assertEquals(listOf(10L, 20L, -1L, 30L, -2L, -3L), show(listOf(10, 20, 30), 25, 31, 32))
        assertEquals(listOf(-1L, 10L, 20L, -2L), show(listOf(10, 20), 5, 20)); assertEquals(listOf(-1L, -2L), show(emptyList(), 1, 2)); assertEquals(listOf(1L, 2L), show(listOf(1, 2)))
    }

    @Test fun theirOwnOrderStays() = assertEquals(listOf(10L, -1L, -2L, 20L, 30L), show(listOf(10, 20, 30), 25, 15))

    @Test fun manyMessagesAreHardlyLookedAt() {
        var asked = 0
        val p = Placing.of(5000, longArrayOf(1_000L, 49_995L, 50_000L)) { asked++; it * 10L }
        assertEquals(listOf(101, 5001, 5002), listOf(0, 1, 2).map { p.placeOfLine(it) }); assertTrue("$asked", asked < 40); assertEquals(5003, p.size)
    }

    @Test fun olderMessagesMoveNothing() {
        // the same line and the message after it, with a thousand older ones loaded
        val few = Placing.of(10, longArrayOf(1005)) { 1000L + it }; val more = Placing.of(1010, longArrayOf(1005)) { it.toLong() }
        assertEquals(few.placeOfLine(0) + 1000, more.placeOfLine(0)); assertEquals(few.placeOfMessage(9) + 1000, more.placeOfMessage(1009))
    }
}
