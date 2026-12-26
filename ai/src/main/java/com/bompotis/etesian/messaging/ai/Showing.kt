package com.bompotis.etesian.messaging.ai

import android.os.IBinder

/**
 * Whether the desktop has the newest answer of the workspace on the screen now: then that is where the user reads it, as in an open conversation, and
 * there is no notification of it. The desktop says so each time it asks for the answer, and says when it stops. It ends also when the
 * desktop asks without saying so, and with the desktop's process.
 */
class Showing(private val started: () -> Unit) {
    /** Who shows it, and a way to hear that they are gone. */
    interface Life {
        val who: Any
        /** [gone] is called when it ends; false: it has ended already. */
        fun watch(gone: () -> Unit): Boolean
    }

    private var life: Any? = null
    private var hidden = 0L

    val on: Boolean get() = synchronized(this) { life != null }

    /** The answer was asked for, to be shown by [by] [since] then, or (null) without a word on that. */
    fun asked(by: Life?, since: Long) {
        if (by == null) { synchronized(this) { life = null }; return }
        synchronized(this) {
            // it was still on its way when the desktop stopped
            if (since <= hidden || life == by.who) return
            life = by.who
        }
        if (by.watch { synchronized(this) { if (life == by.who) life = null } }) started() else synchronized(this) { life = null }
    }

    /** Not any more, since [at]. Times are the phone's since it was started. */
    fun hidden(at: Long) = synchronized(this) { hidden = maxOf(hidden, at); life = null }

    class Process(private val b: IBinder) : Life {
        override val who get() = b
        override fun watch(gone: () -> Unit) = runCatching { b.linkToDeath({ gone() }, 0) }.isSuccess
    }
}
