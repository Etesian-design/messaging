// SPDX-License-Identifier: AGPL-3.0-only
package com.bompotis.etesian.messaging.chat

/** Closes and opens what must not lie readable in a file: a password, a private key. */
interface Vault {
    fun close(plain: ByteArray): ByteArray
    /** Null when it can't be opened any more. */
    fun open(closed: ByteArray): ByteArray?
}

/** The accounts, their conversations and messages. */
class ChatDb(private val sql: Sql, private val vault: Vault) {
    companion object {
        val MAKE = listOf(
            "CREATE TABLE account(id INTEGER PRIMARY KEY AUTOINCREMENT, address TEXT NOT NULL, password BLOB, server TEXT NOT NULL, " +
                "port INTEGER NOT NULL, receive TEXT NOT NULL, resource TEXT NOT NULL, proof INTEGER NOT NULL DEFAULT 0, " +
                "aid TEXT NOT NULL DEFAULT '', aid_time INTEGER NOT NULL DEFAULT 0, synced INTEGER NOT NULL DEFAULT 0)",
            // encrypted: what the next message will be; by_user: 1 when the user chose it; seen: the newest message looked at
            "CREATE TABLE conv(account INTEGER NOT NULL, peer TEXT NOT NULL, name TEXT NOT NULL DEFAULT '', encrypted INTEGER NOT NULL DEFAULT 1, " +
                "by_user INTEGER NOT NULL DEFAULT 0, known INTEGER NOT NULL DEFAULT 0, seen INTEGER NOT NULL DEFAULT 0, PRIMARY KEY(account, peer))",
            "CREATE TABLE msg(id INTEGER PRIMARY KEY AUTOINCREMENT, account INTEGER NOT NULL, peer TEXT NOT NULL, way TEXT NOT NULL, " +
                "mid TEXT NOT NULL, aid TEXT NOT NULL DEFAULT '', body TEXT NOT NULL, time INTEGER NOT NULL, stage INTEGER NOT NULL, " +
                "encrypted INTEGER NOT NULL, why TEXT NOT NULL DEFAULT 'NONE', note TEXT NOT NULL DEFAULT '')",
            "CREATE INDEX msg_conv ON msg(account, peer, id)",
            "CREATE INDEX msg_aid ON msg(account, aid)",
            "CREATE INDEX msg_mid ON msg(account, peer, mid)",
        )
        private const val MSG = "id, peer, way, mid, body, time, stage, encrypted, why, note"
        private inline fun <reified T : Enum<T>> of(s: String, other: T): T = enumValues<T>().firstOrNull { it.name == s } ?: other
        private val STAGES = Stage.entries
        /** A word as a LIKE pattern that holds it anywhere: its own %, _ and \ are letters. */
        private fun like(w: String) = "%" + w.replace("\\", "\\\\").replace("%", "\\%").replace("_", "\\_") + "%"
    }

    // ---- accounts ----

    fun accounts(): List<Account> = sql.rows("SELECT id, address, password, server, port, receive, resource, proof FROM account ORDER BY id") { r ->
        Account(r.long(0), r.text(1), r.blob(2)?.let { vault.open(it) }?.toString(Charsets.UTF_8).orEmpty(), r.text(3), r.int(4),
            of(r.text(5), Receive.ALWAYS), r.text(6), r.int(7) != 0)
    }

    /** Adds the account (id 0) or changes it; its id. */
    fun save(a: Account): Long {
        val p = vault.close(a.password.toByteArray(Charsets.UTF_8))
        if (a.id == 0L) return sql.insert("INSERT INTO account(address, password, server, port, receive, resource, proof) VALUES(?,?,?,?,?,?,?)",
            a.address, p, a.server, a.port, a.receive.name, a.resource, a.proof)
        sql.run("UPDATE account SET password=?, server=?, port=?, receive=?, proof=? WHERE id=?", p, a.server, a.port, a.receive.name, a.proof, a.id)
        return a.id
    }

    fun proved(account: Long) = sql.run("UPDATE account SET proof=1 WHERE id=?", account)

    fun remove(account: Long) = sql.together {
        sql.run("DELETE FROM msg WHERE account=?", account)
        sql.run("DELETE FROM conv WHERE account=?", account)
        sql.run("DELETE FROM account WHERE id=?", account)
    }

    /** Whether the archive was looked into before, and up to where. */
    fun synced(account: Long): Boolean = sql.rows("SELECT synced FROM account WHERE id=?", account) { it.int(0) != 0 }.firstOrNull() == true
    fun mark(account: Long): Mark? = sql.rows("SELECT aid, aid_time FROM account WHERE id=?", account) { Mark(it.text(0), it.long(1)) }.firstOrNull()?.takeIf { it.time > 0 }
    fun mark(account: Long, m: Mark) { sql.run("UPDATE account SET aid=?, aid_time=MAX(aid_time, ?) WHERE id=?", m.aid, m.time, account) }
    fun synced(account: Long, now: Long) { sql.run("UPDATE account SET synced=1, aid_time=MAX(aid_time, ?) WHERE id=? AND synced=0", now, account) }

    // ---- conversations ----

    private fun <T> convs(where: String, vararg args: Any?, row: (Row) -> T): List<T> = sql.rows(
        "SELECT c.account, c.peer, c.name, c.encrypted, c.by_user, c.known, IFNULL(m.body, ''), IFNULL(m.way, 'NOTE'), IFNULL(m.why, 'NONE'), IFNULL(m.time, 0), " +
            "(SELECT COUNT(*) FROM msg u WHERE u.account=c.account AND u.peer=c.peer AND u.way='IN' AND u.id>c.seen), IFNULL(m.encrypted, 0) " +
            "FROM conv c LEFT JOIN msg m ON m.id=(SELECT MAX(l.id) FROM msg l WHERE l.account=c.account AND l.peer=c.peer AND l.way<>'NOTE') " + where,
        *args, row = row)

    private fun conv(r: Row) = Conv(r.long(0), r.text(1), r.text(2), r.int(3) != 0, r.int(4) != 0, r.int(5) != 0, r.text(6),
        of(r.text(7), Way.NOTE), of(r.text(8), Why.NONE), r.long(9), r.int(10), r.int(11) != 0)

    /** The conversations with a message in them, newest first. */
    fun convs(): List<Conv> = convs("WHERE m.id IS NOT NULL ORDER BY m.time DESC, m.id DESC") { conv(it) }
    fun conv(account: Long, peer: String): Conv? = convs("WHERE c.account=? AND c.peer=?", account, peer) { conv(it) }.firstOrNull()

    fun begin(account: Long, peer: String) { sql.run("INSERT OR IGNORE INTO conv(account, peer) VALUES(?,?)", account, peer) }
    fun name(account: Long, peer: String, name: String): Boolean {
        begin(account, peer)
        return sql.run("UPDATE conv SET name=?, known=1 WHERE account=? AND peer=? AND (name<>? OR known=0)", name, account, peer, name) > 0
    }
    /** Somebody the user wrote to, or has among the contacts. */
    fun known(account: Long, peer: String): Boolean =
        sql.rows("SELECT known FROM conv WHERE account=? AND peer=?", account, peer) { it.int(0) != 0 }.firstOrNull() == true

    fun encrypted(account: Long, peer: String, on: Boolean, byUser: Boolean) {
        begin(account, peer)
        sql.run("UPDATE conv SET encrypted=?, by_user=? WHERE account=? AND peer=?", on, byUser, account, peer)
    }
    /** Whether anything in the conversation is, or was meant to be, encrypted. */
    fun everEncrypted(account: Long, peer: String): Boolean =
        sql.rows("SELECT 1 FROM msg WHERE account=? AND peer=? AND encrypted=1 AND way<>'NOTE' LIMIT 1", account, peer) { 1 }.isNotEmpty()

    /** The user has looked at all there is; false when there was nothing new. */
    fun seen(account: Long, peer: String): Boolean =
        sql.run("UPDATE conv SET seen=(SELECT IFNULL(MAX(id), 0) FROM msg WHERE account=?1 AND peer=?2) WHERE account=?1 AND peer=?2 " +
            "AND EXISTS(SELECT 1 FROM msg u WHERE u.account=?1 AND u.peer=?2 AND u.way='IN' AND u.id>conv.seen)", account, peer) > 0
    /** Looked at on another of the user's devices, up to the message [mid]. */
    fun seen(account: Long, peer: String, mid: String): Boolean =
        sql.run("UPDATE conv SET seen=(SELECT MAX(id) FROM msg WHERE account=?1 AND peer=?2 AND mid=?3) WHERE account=?1 AND peer=?2 " +
            "AND seen<IFNULL((SELECT MAX(id) FROM msg WHERE account=?1 AND peer=?2 AND mid=?3), 0)", account, peer, mid) > 0

    fun delete(account: Long, peer: String) = sql.together {
        sql.run("DELETE FROM msg WHERE account=? AND peer=?", account, peer)
        sql.run("UPDATE conv SET seen=0 WHERE account=? AND peer=?", account, peer)
    }

    // ---- messages ----

    private fun msg(r: Row) = Msg(r.long(0), r.text(1), of(r.text(2), Way.NOTE), r.text(3), r.text(4), r.long(5),
        STAGES.getOrElse(r.int(6)) { Stage.SENT }, r.int(7) != 0, of(r.text(8), Why.NONE), r.text(9))

    /** The newest [limit] lines, oldest first. */
    fun messages(account: Long, peer: String, limit: Int): List<Msg> =
        sql.rows("SELECT $MSG FROM msg WHERE account=? AND peer=? ORDER BY id DESC LIMIT ${limit.coerceAtLeast(1)}", account, peer) { msg(it) }.asReversed()
    fun message(id: Long): Msg? = sql.rows("SELECT $MSG FROM msg WHERE id=?", id) { msg(it) }.firstOrNull()
    /** What has come in and was not looked at, oldest first. */
    fun unread(account: Long, peer: String, limit: Int): List<Msg> = sql.rows("SELECT $MSG FROM msg WHERE account=?1 AND peer=?2 AND way='IN' AND " +
        "id>(SELECT seen FROM conv WHERE account=?1 AND peer=?2) ORDER BY id DESC LIMIT ${limit.coerceAtLeast(1)}", account, peer) { msg(it) }.asReversed()

    /** Keeps what the user wrote, to be sent when it can be. */
    fun write(account: Long, peer: String, text: String, encrypted: Boolean, mid: String, now: Long): Long = sql.together {
        begin(account, peer)
        sql.run("UPDATE conv SET known=1 WHERE account=? AND peer=?", account, peer)
        add(account, peer, Way.OUT, mid, "", text, now, Stage.WAITING, encrypted, Why.NONE, "")
    }

    private fun add(account: Long, peer: String, way: Way, mid: String, aid: String, text: String, time: Long, stage: Stage, encrypted: Boolean, why: Why, note: String) =
        sql.insert("INSERT INTO msg(account, peer, way, mid, aid, body, time, stage, encrypted, why, note) VALUES(?,?,?,?,?,?,?,?,?,?,?)",
            account, peer, way.name, mid, aid, text, time, stage.ordinal, encrypted, why.name, note)

    /**
     * Whether the message is here already: by the archive's number, or by its own id where one of the two copies has no
     * such number (one came live, or was written here). The copy here then learns the number, and that it was sent.
     */
    fun has(account: Long, i: Incoming): Boolean = sql.together {
        val way = (if (i.out) Way.OUT else Way.IN).name
        if (i.aid.isNotEmpty() && sql.rows("SELECT 1 FROM msg WHERE account=? AND aid=? AND peer=?", account, i.aid, i.peer) { 1 }.isNotEmpty()) return@together true
        if (i.mid.isEmpty()) return@together false
        val same = sql.rows("SELECT id FROM msg WHERE account=? AND peer=? AND mid=? AND way=? AND (aid='' OR ?='') ORDER BY id DESC LIMIT 1",
            account, i.peer, i.mid, way, i.aid) { it.long(0) }.firstOrNull() ?: return@together false
        if (i.aid.isNotEmpty()) sql.run("UPDATE msg SET aid=? WHERE id=?", i.aid, same)
        if (i.out) sql.run("UPDATE msg SET stage=? WHERE id=? AND (stage<? OR stage=?)", Stage.SENT.ordinal, same, Stage.SENT.ordinal, Stage.FAILED.ordinal)
        true
    }

    /** Keeps a message that came, or a copy of one the user wrote on another device; its number. */
    fun add(account: Long, i: Incoming, text: String, encrypted: Boolean, why: Why): Long = sql.together {
        begin(account, i.peer)
        if (i.out) sql.run("UPDATE conv SET known=1 WHERE account=? AND peer=?", account, i.peer)
        val id = add(account, i.peer, if (i.out) Way.OUT else Way.IN, i.mid, i.aid, text, i.time, Stage.SENT, encrypted, why, "")
        // written on another device: what stands above it was read there
        if (i.out) sql.run("UPDATE conv SET seen=? WHERE account=? AND peer=? AND seen<?", id, account, i.peer, id)
        id
    }

    fun note(account: Long, peer: String, n: Note, what: String, now: Long) {
        begin(account, peer)
        add(account, peer, Way.NOTE, "", "", n.name, now, Stage.SENT, false, Why.NONE, what)
    }
    fun hasNote(account: Long, peer: String, n: Note): Boolean =
        sql.rows("SELECT 1 FROM msg WHERE account=? AND peer=? AND way='NOTE' AND body=? LIMIT 1", account, peer, n.name) { 1 }.isNotEmpty()

    /** What waits to be sent, oldest first. */
    fun waiting(account: Long): List<Msg> = sql.rows("SELECT $MSG FROM msg WHERE account=? AND way='OUT' AND stage=? ORDER BY id", account, Stage.WAITING.ordinal) { msg(it) }
    /** Handed over on a connection that is gone, and not in the archive: to be sent again, under the same id. */
    fun sendAgain(account: Long) = sql.run("UPDATE msg SET stage=? WHERE account=? AND way='OUT' AND stage=?", Stage.WAITING.ordinal, account, Stage.SENDING.ordinal)
    fun stage(id: Long, s: Stage, why: Why = Why.NONE, note: String = "") {
        sql.run("UPDATE msg SET stage=?, why=?, note=? WHERE id=?", s.ordinal, why.name, note, id)
    }
    /** Moves the message [mid] on to [s]; never back. A failed one stays so unless the other side has it. */
    fun moved(account: Long, peer: String?, mid: String, s: Stage): Boolean = mid.isNotEmpty() && sql.run(
        "UPDATE msg SET stage=?1, why='NONE', note='' WHERE account=?2 AND way='OUT' AND mid=?3 AND (?4='' OR peer=?4) AND (stage<?1 OR (stage=?5 AND ?1>=?6))",
        s.ordinal, account, mid, peer.orEmpty(), Stage.FAILED.ordinal, Stage.DELIVERED.ordinal) > 0
    /** Read: and so is everything of the user's before it that arrived. */
    fun read(account: Long, peer: String, mid: String): Boolean = mid.isNotEmpty() && sql.run(
        "UPDATE msg SET stage=?1 WHERE account=?2 AND peer=?3 AND way='OUT' AND stage IN (?4, ?5) AND id<=(SELECT MAX(id) FROM msg WHERE account=?2 AND peer=?3 AND way='OUT' AND mid=?6)",
        Stage.READ.ordinal, account, peer, Stage.SENT.ordinal, Stage.DELIVERED.ordinal, mid) > 0
    fun refused(account: Long, peer: String, mid: String, words: String): Boolean = mid.isNotEmpty() && sql.run(
        "UPDATE msg SET stage=?, why=?, note=? WHERE account=? AND peer=? AND way='OUT' AND mid=? AND stage<?",
        Stage.FAILED.ordinal, Why.REFUSED.name, words, account, peer, mid, Stage.DELIVERED.ordinal) > 0
    /** Sent again by the user, as the conversation is set now. */
    fun retry(id: Long): Boolean = sql.run("UPDATE msg SET stage=?, why='NONE', note='', encrypted=(SELECT c.encrypted FROM conv c WHERE c.account=msg.account AND c.peer=msg.peer) " +
        "WHERE id=? AND way='OUT' AND stage=?", Stage.WAITING.ordinal, id, Stage.FAILED.ordinal) > 0
    fun drop(id: Long) = sql.run("DELETE FROM msg WHERE id=?", id)

    /** Whether the readable messages were encrypted: true, false, or both. Null for [account]: in every conversation. */
    fun encryption(account: Long? = null, peer: String = ""): Set<Boolean> = sql.rows(
        "SELECT DISTINCT encrypted<>0 FROM msg WHERE way<>'NOTE'" + if (account == null) "" else " AND account=? AND peer=?",
        *(if (account == null) emptyArray() else arrayOf<Any?>(account, peer))) { it.int(0) != 0 }.toSet()

    // ---- the search ----

    class Found(val account: Long, val peer: String, val id: Long, val name: String, val text: String, val time: Long, val out: Boolean, val encrypted: Boolean, val unread: Int)

    /**
     * Messages that hold every one of [words] in their text, the contact's name or address; newest first. [encrypted]:
     * only those that were, or were not; [only]: in these conversations (account and contact). The limit counts these alone.
     */
    fun search(words: List<String>, since: Long, limit: Int, encrypted: Boolean? = null, only: Collection<Pair<Long, String>>? = null): List<Found> {
        if (words.isEmpty() || only?.isEmpty() == true) return emptyList()
        val each = words.joinToString("") { " AND (m.body LIKE ? ESCAPE '\\' OR c.name LIKE ? ESCAPE '\\' OR c.peer LIKE ? ESCAPE '\\')" }
        val args = listOf<Any?>(since) + words.flatMap { w -> List(3) { like(w) } }
        return sql.rows("SELECT m.account, m.peer, m.id, c.name, m.body, m.time, m.way='OUT', m.encrypted, (m.way='IN' AND m.id>c.seen) FROM msg m " +
            "JOIN conv c ON c.account=m.account AND c.peer=m.peer WHERE m.time>=? AND m.way<>'NOTE' AND m.why IN ('NONE', 'NO_DEVICE', 'NOT_TRUSTED', 'REFUSED')$each" +
            (if (encrypted == null) "" else " AND m.encrypted=${if (encrypted) 1 else 0}") +
            // written out, as a statement takes only so many arguments
            (if (only == null) " " else only.joinToString(",", " AND (m.account, m.peer) IN (VALUES ", ") ") { (a, p) -> "($a,'${p.replace("'", "''")}')" }) +
            "ORDER BY m.time DESC, m.id DESC LIMIT ${limit.coerceIn(1, 100)}", *args.toTypedArray()) { r ->
            Found(r.long(0), r.text(1), r.long(2), r.text(3).ifEmpty { r.text(1) }, r.text(4), r.long(5), r.int(6) != 0, r.int(7) != 0, r.int(8))
        }
    }
}
