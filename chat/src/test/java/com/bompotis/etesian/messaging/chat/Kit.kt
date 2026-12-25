// SPDX-License-Identifier: AGPL-3.0-only
package com.bompotis.etesian.messaging.chat

import java.io.IOException
import java.sql.DriverManager
import java.sql.PreparedStatement

/** SQLite in memory, for the module's own queries. */
class TestSql(make: List<String>) : Sql {
    private val c = DriverManager.getConnection("jdbc:sqlite::memory:")
    private var deep = 0
    init { make.forEach { q -> c.createStatement().use { it.execute(q) } } }

    private fun <T> with(sql: String, args: Array<out Any?>, f: (PreparedStatement) -> T): T = c.prepareStatement(sql).use { p ->
        args.forEachIndexed { i, a -> p.setObject(i + 1, if (a is Boolean) (if (a) 1 else 0) else a) }
        f(p)
    }
    @Synchronized override fun run(sql: String, vararg args: Any?) = with(sql, args) { it.executeUpdate() }
    @Synchronized override fun insert(sql: String, vararg args: Any?): Long {
        with(sql, args) { it.executeUpdate() }
        return rows("SELECT last_insert_rowid()") { it.long(0) }.first()
    }
    @Synchronized override fun <T> rows(sql: String, vararg args: Any?, row: (Row) -> T): List<T> = with(sql, args) { p ->
        p.executeQuery().use { r ->
            val one = object : Row {
                override fun long(i: Int) = r.getLong(i + 1)
                override fun text(i: Int) = r.getString(i + 1).orEmpty()
                override fun blob(i: Int): ByteArray? = r.getBytes(i + 1)
            }
            buildList { while (r.next()) add(row(one)) }
        }
    }
    @Synchronized override fun <T> together(block: () -> T): T {
        if (deep == 0) c.autoCommit = false
        deep++
        try {
            return block().also { if (deep == 1) c.commit() }
        } catch (e: Throwable) {
            if (deep == 1) c.rollback()
            throw e
        } finally {
            if (--deep == 0) c.autoCommit = true
        }
    }
}

/** Turns the bytes round: enough to see that something was closed. [lost]: the phone's key is gone. */
class TestVault : Vault {
    var lost = false
    override fun close(plain: ByteArray) = plain.reversedArray()
    override fun open(closed: ByteArray) = if (lost) null else closed.reversedArray()
}

/** A thread and a clock that only move when the test says so. */
class TestLoop : Loop {
    private class Job(val at: Long, val n: Int, val r: () -> Unit)
    private val jobs = ArrayList<Job>()
    private var n = 0
    private var time = 1_000_000L
    override fun now() = time
    override fun date() = time
    override fun post(r: () -> Unit) { jobs += Job(time, n++, r) }
    override fun later(ms: Long, r: () -> Unit): () -> Unit { val j = Job(time + ms, n++, r); jobs += j; return { jobs -= j } }
    /** Everything that is due in the next [ms]. */
    fun run(ms: Long = 0) {
        val end = time + ms
        while (true) {
            val j = jobs.filter { it.at <= end }.minWithOrNull(compareBy({ it.at }, { it.n })) ?: break
            jobs -= j; time = maxOf(time, j.at); j.r()
        }
        time = end
    }
}

/** A server that does what the test says. */
class TestDriver(private val loop: Loop) : Driver {
    lateinit var events: Driver.Events
    /** What the next tries to connect do; when none is left they work. */
    val tries = ArrayDeque<() -> Boolean>()
    var works = true
    val connects = ArrayList<Long>()
    var archive: List<Incoming>? = null
    var asked = ArrayList<Mark?>()
    val sent = ArrayList<Msg>()
    var refuse: ((Msg) -> Unit)? = null
    val confirmed = ArrayList<String>()
    val closed = ArrayList<Boolean>()
    var answers = true
    var can: Boolean? = true
    var pageBreak = -1
    override var up = false

    override fun listen(events: Driver.Events) { this.events = events }
    override fun connect(): Boolean {
        connects += loop.now()
        if (!works) throw IOException("unreachable")
        return (tries.removeFirstOrNull()?.invoke() ?: false).also { up = true }
    }
    override fun ready() {}
    override fun history(from: Mark?, each: (List<Incoming>) -> Unit): Boolean {
        asked += from
        val a = archive ?: return false
        a.drop(from?.let { f -> a.indexOfFirst { it.aid == f.aid } + 1 } ?: 0).chunked(2).forEachIndexed { n, p ->
            if (n == pageBreak) { pageBreak = -1; throw IOException("cut in the archive") }
            each(p)
        }
        return true
    }
    override fun send(m: Msg) { refuse?.invoke(m); sent += m }
    override fun confirm(i: Incoming) { confirmed += i.mid }
    override fun rest(known: (String) -> Boolean) {}
    override fun check() = answers
    override fun active(on: Boolean) {}
    override fun close(keep: Boolean) { closed += keep; up = false }
    override fun encrypts(peer: String) = can
    override fun greet(peer: String) {}
    override fun devices(peer: String?) = emptyList<Device>()
    override fun trust(d: Device, level: Trust) {}
    override fun forgetOthers() {}

    fun cut() { up = false; events.lost() }
}

const val ANN = "ann@example.org"

fun text(t: String, mid: String, aid: String = "", out: Boolean = false, time: Long = 5, peer: String = ANN, asks: Boolean = true) =
    Incoming(Incoming.What.MESSAGE, peer, out, mid, aid, time, asksReceipt = asks) { Body.Text(t, true) }
