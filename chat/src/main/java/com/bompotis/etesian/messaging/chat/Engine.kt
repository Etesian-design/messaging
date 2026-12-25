// SPDX-License-Identifier: AGPL-3.0-only
package com.bompotis.etesian.messaging.chat

import java.util.UUID

/** All the accounts together; what the app's screens, notifications and service work with. Needs no Android. */
class Engine(
    val db: ChatDb, private val driver: (Account) -> Driver, private val loop: (Account) -> Loop, private val host: AccountRun.Host,
    private val now: () -> Long = System::currentTimeMillis,
) {
    private val runs = LinkedHashMap<Long, AccountRun>()
    private var network = true
    private var visible = false

    @Synchronized fun run(account: Long): AccountRun? = runs[account]
    @Synchronized fun all(): List<AccountRun> = runs.values.toList()

    /** The accounts as they are stored now: what is new begins, what was changed begins again, what is gone ends. */
    @Synchronized fun load() {
        val accounts = db.accounts()
        runs.keys.toList().filter { id -> accounts.none { it.id == id && same(it, runs[id]!!.account) } }.forEach { runs.remove(it)?.stop() }
        accounts.filter { it.id !in runs }.forEach { a -> runs[a.id] = AccountRun(a, db, driver(a), loop(a), host); follow(runs[a.id]!!) }
        host.changed()
    }

    private fun same(a: Account, b: Account) = a.copy(proof = false) == b.copy(proof = false)

    private fun follow(r: AccountRun) {
        if (r.account.receive == Receive.ALWAYS || visible) { r.start(network); r.active(visible) } else r.stop()
    }

    /** The app came on screen, or went. */
    @Synchronized fun visible(on: Boolean) { if (visible != on) { visible = on; runs.values.forEach(::follow) } }
    @Synchronized fun network(up: Boolean) { network = up; runs.values.forEach { it.network(up) } }
    fun tick() = all().forEach { it.tick() }

    fun save(a: Account): Long = db.save(a).also { load() }
    fun remove(account: Long) { db.remove(account); load() }

    // ---- a conversation; none of this on the main thread ----

    /** [encrypted]: as the conversation is when null; [kept] hears its number and id before anybody sees it. */
    fun write(account: Long, peer: String, text: String, encrypted: Boolean? = null, kept: (Long, String) -> Unit = { _, _ -> }) {
        val mid = UUID.randomUUID().toString()
        kept(db.write(account, peer, text, encrypted ?: db.conv(account, peer)?.encrypted ?: true, mid, now()), mid)
        host.changed()
        run(account)?.flush()
    }

    /** Somebody to write to: the conversation is there, and whether it can be encrypted is asked. */
    fun begin(account: Long, peer: String) {
        db.begin(account, peer)
        val r = run(account) ?: return
        if (!db.known(account, peer)) r.ask { it.greet(peer) }
        r.settle(peer)
    }

    fun opened(account: Long, peer: String) { run(account)?.settle(peer); seen(account, peer) }
    fun seen(account: Long, peer: String) { if (db.seen(account, peer)) host.changed() }
    fun retry(account: Long, id: Long) { if (db.retry(id)) { host.changed(); run(account)?.flush() } }
    fun drop(id: Long) { db.drop(id); host.changed() }
    fun encrypted(account: Long, peer: String, on: Boolean) { db.encrypted(account, peer, on, true); host.changed() }
    fun delete(account: Long, peer: String) { db.delete(account, peer); host.changed() }
}
