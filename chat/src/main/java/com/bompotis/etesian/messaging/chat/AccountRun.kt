// SPDX-License-Identifier: AGPL-3.0-only
package com.bompotis.etesian.messaging.chat

import java.io.IOException

enum class Link { OFF, NO_NETWORK, CONNECTING, ONLINE, WAITING }

/**
 * One account at work: connects, stays connected, takes what comes and sends what waits. Everything happens on the
 * account's own thread ([loop]), one thing after the other: so messages keep the order the server gave them, and the
 * encryption is never used from two sides at once.
 *
 * No message is lost or doubled: after a connection that began anew the archive is asked for what is missing first;
 * then what was handed over before and is not in the archive is sent again under the same id.
 */
class AccountRun(
    val account: Account, private val db: ChatDb, val driver: Driver, private val loop: Loop, private val host: Host,
    private val backoff: Backoff = Backoff(),
) : Driver.Events {
    interface Host {
        /** Something the screens show is another now. */
        fun changed()
        /** A message to tell the user about. */
        fun news(account: Account, peer: String, message: Long)
        /** The user has read the conversation on another device. */
        fun readElsewhere(account: Account, peer: String)
    }

    companion object {
        /** A connection that held this long was a good one: the next pause is the shortest again. */
        const val STEADY = 60_000L
        /** Two tries are never closer than this, whatever the network does. */
        const val APART = 2_000L
        const val REST = 1_500L
    }

    @Volatile var link = Link.OFF; private set
    @Volatile var trouble = Trouble.NONE; private set

    private var wanted = false
    private var network = true
    private var online = false
    private var since = 0L
    private var tried = -APART
    private var due = 0L
    private var timer: (() -> Unit)? = null
    private var resting: (() -> Unit)? = null
    private var active = true
    /** Nothing is missing between the archive's mark and what comes now: only then may what comes move the mark. */
    private var whole = false

    init { driver.listen(this) }

    // ---- what the app says ----

    fun start(up: Boolean) = loop.post { wanted = true; network = up; if (!online) attempt() }

    /** Ends for good, or until [start]. */
    fun stop() = loop.post {
        wanted = false
        cancel(); resting?.invoke(); resting = null
        runCatching { driver.close(false) }
        online = false
        show(Link.OFF, Trouble.NONE)
    }

    /** The phone has another network now, or none. */
    fun network(up: Boolean) = loop.post {
        network = up
        if (!wanted) return@post
        if (!up) { cancel(); if (!online) show(Link.NO_NETWORK, Trouble.NONE); return@post }
        // what was open went through the network before: nothing tells that it is dead, so it is not waited for
        if (online) { online = false; runCatching { driver.close(true) } }
        attempt()
    }

    /** The phone woke up for a moment: is the connection still there, or is a try due? */
    fun tick() = loop.post {
        if (!wanted) return@post
        if (online) { if (!alive()) down() } else if (network && loop.now() >= due) attempt()
    }

    /** Whether the app is on screen: the server may hold back what is not urgent while it is not. */
    fun active(on: Boolean) = loop.post { active = on; if (online) guarded { driver.active(on) } }

    /** Something was written. */
    fun flush() = loop.post { if (online) send() }

    /** Something about the account that needs the server, or the keys kept here. */
    fun ask(f: (Driver) -> Unit) = loop.post { runCatching { f(driver) } }

    /** Settles whether a conversation begins encrypted. It never takes encryption off one that had it. */
    fun settle(peer: String) = loop.post {
        val c = db.conv(account.id, peer) ?: return@post
        if (!online || c.byUser) return@post
        val can = runCatching { driver.encrypts(peer) }.getOrNull() ?: return@post
        if (can && !c.encrypted) {
            db.encrypted(account.id, peer, true, false); db.note(account.id, peer, Note.ENCRYPTED, "", loop.date()); host.changed()
        } else if (!can && c.encrypted && !db.everEncrypted(account.id, peer)) {
            db.encrypted(account.id, peer, false, false); db.note(account.id, peer, Note.NOT_ENCRYPTED, "", loop.date()); host.changed()
        }
    }

    // ---- connecting ----

    private fun show(l: Link, t: Trouble) { if (link != l || trouble != t) { link = l; trouble = t; host.changed() } }
    private fun cancel() { timer?.invoke(); timer = null }

    private fun attempt() {
        cancel()
        if (!wanted || online) return
        if (!network) { show(Link.NO_NETWORK, Trouble.NONE); return }
        val wait = tried + APART - loop.now()
        if (wait > 0) { again(wait); return }
        tried = loop.now()
        show(Link.CONNECTING, trouble)
        try {
            val on = driver.connect()
            if (!on) { whole = false; driver.ready(); catchUp(); whole = true; db.sendAgain(account.id) }
            online = true; since = loop.now()
            show(Link.ONLINE, Trouble.NONE)
            if (!active) driver.active(false)
            send()
            rest()
        } catch (e: SignInFailed) {
            online = false
            runCatching { driver.close(false) }
            show(Link.WAITING, e.why)
            // a wrong password stays wrong until the user changes it: asking again and again gets accounts locked
            if (e.why == Trouble.PASSWORD) return
            again(backoff.next())
        } catch (e: Exception) {
            online = false
            runCatching { driver.close(true) }
            show(Link.WAITING, Trouble.NETWORK)
            again(backoff.next())
        }
    }

    private fun again(ms: Long) { cancel(); due = loop.now() + ms; timer = loop.later(ms) { timer = null; attempt() } }

    private fun down() {
        if (!online) return
        online = false
        if (loop.now() - since >= STEADY) backoff.reset()
        runCatching { driver.close(true) }
        if (!wanted) return
        show(if (network) Link.WAITING else Link.NO_NETWORK, Trouble.NONE)
        if (network) again(backoff.next())
    }

    private fun alive() = runCatching { driver.check() }.getOrDefault(false)

    private fun guarded(f: () -> Unit) { try { f() } catch (e: Exception) { if (e !is CantSend) down() } }

    /** Not when a new connection stands already: the news is then of the one before it. */
    override fun lost() = loop.post { if (!driver.up) down() }

    // ---- what comes ----

    private fun catchUp() {
        val first = !db.synced(account.id)
        val had = driver.history(if (first) null else db.mark(account.id)) { page -> page.forEach { take(it, first, true) }; if (page.isNotEmpty()) host.changed() }
        if (had || first) db.synced(account.id, loop.date())
    }

    override fun arrived(i: Incoming) = loop.post { take(i, old = false, archived = false); host.changed(); rest() }

    /** [old]: from before the account was on this phone: kept, but no news to anybody. */
    private fun take(i: Incoming, old: Boolean, archived: Boolean) {
        // whatever is wrong with one message must not hold up the others, nor come back with every connection
        runCatching {
            when (i.what) {
                Incoming.What.MESSAGE -> if (!db.has(account.id, i)) message(i, old)
                Incoming.What.DELIVERED -> db.moved(account.id, i.peer, i.about, Stage.DELIVERED)
                Incoming.What.READ -> if (i.out) { if (db.seen(account.id, i.peer, i.about)) host.readElsewhere(account, i.peer) } else db.read(account.id, i.peer, i.about)
                Incoming.What.ERROR -> db.refused(account.id, i.peer, i.about, i.note)
                Incoming.What.NOTHING -> {}
            }
        }
        if (i.aid.isNotEmpty() && (archived || whole)) db.mark(account.id, Mark(i.aid, i.time))
    }

    private fun message(i: Incoming, old: Boolean) {
        val body = try { i.open() } catch (e: Throwable) { Body.None(Why.UNREADABLE) }
        var id = 0L
        when (body) {
            is Body.Text -> {
                id = db.add(account.id, i, body.text, body.encrypted, Why.NONE)
                // a receipt says "read by this person's phone": only for what could be read, and not to strangers
                if (!i.out && !old && i.asksReceipt && db.known(account.id, i.peer)) runCatching { driver.confirm(i) }
            }
            is Body.None -> id = db.add(account.id, i, "", true, body.why)
            Body.TooOld -> { if (!db.hasNote(account.id, i.peer, Note.BEFORE_THIS_PHONE)) db.note(account.id, i.peer, Note.BEFORE_THIS_PHONE, "", i.time); return }
            Body.Upkeep -> return
        }
        if (old) { if (!i.out) db.seen(account.id, i.peer) } else if (i.out) host.readElsewhere(account, i.peer) else host.news(account, i.peer, id)
    }

    private fun rest() {
        resting?.invoke()
        resting = loop.later(REST) { resting = null; if (online) guarded { driver.rest { db.known(account.id, it) } } }
    }

    // ---- what goes ----

    private fun send() {
        for (m in db.waiting(account.id)) {
            if (!online) return
            db.stage(m.id, Stage.SENDING)
            try {
                driver.send(m)
            } catch (e: CantSend) {
                db.stage(m.id, Stage.FAILED, e.why, e.message.orEmpty())
            } catch (e: IOException) {
                db.stage(m.id, Stage.WAITING)
                down()
            } catch (e: Exception) {
                db.stage(m.id, Stage.FAILED, Why.REFUSED, e.message.orEmpty())
            }
            host.changed()
        }
    }

    override fun taken(mid: String) = loop.post { if (db.moved(account.id, null, mid, Stage.SENT)) host.changed() }
    override fun named(peer: String, name: String) = loop.post { if (db.name(account.id, peer, name)) host.changed() }
    override fun keys(peer: String, note: Note, what: String) = loop.post { db.note(account.id, peer, note, what, loop.date()); host.changed() }
    override fun proved() = loop.post { db.proved(account.id) }
}
