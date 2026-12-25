// SPDX-License-Identifier: AGPL-3.0-only
package com.bompotis.etesian.messaging.chat

import java.util.concurrent.ScheduledThreadPoolExecutor
import java.util.concurrent.TimeUnit

/** One thread that does things one after the other; the tests have one with a clock of its own. */
interface Loop {
    /** A clock that only runs on, for pauses. */
    fun now(): Long
    /** The time of day, for messages. */
    fun date(): Long
    fun post(r: () -> Unit)
    /** Later, unless the function it gives is called before. */
    fun later(ms: Long, r: () -> Unit): () -> Unit
}

/** The pauses between tries to connect: longer each time, up to ten minutes, and never quite the same for two phones. */
class Backoff(private val random: () -> Double = Math::random) {
    private val steps = longArrayOf(2, 5, 15, 30, 60, 120, 300, 600)
    private var at = 0
    fun next(): Long = (steps[at] * 1000 * (0.8 + 0.4 * random())).toLong().also { if (at < steps.size - 1) at++ }
    fun reset() { at = 0 }
}

/** The real one. [hold] keeps the phone awake from the moment something is to be done until it is. */
class ThreadLoop(name: String, private val clock: () -> Long, private val hold: (Boolean) -> Unit = {}) : Loop {
    private val x = ScheduledThreadPoolExecutor(1) { r -> Thread(r, name).apply { isDaemon = true } }.apply { removeOnCancelPolicy = true; setKeepAliveTime(1, TimeUnit.MINUTES); allowCoreThreadTimeOut(true) }
    override fun now() = clock()
    override fun date() = System.currentTimeMillis()
    override fun post(r: () -> Unit) { hold(true); x.execute { done(r) } }
    override fun later(ms: Long, r: () -> Unit): () -> Unit { val f = x.schedule({ hold(true); done(r) }, ms, TimeUnit.MILLISECONDS); return { f.cancel(false) } }
    private fun done(r: () -> Unit) { try { r() } finally { hold(false) } }
}
