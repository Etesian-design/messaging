// SPDX-License-Identifier: AGPL-3.0-only
package com.bompotis.etesian.messaging.chat

import java.util.Date
import java.util.SortedSet
import java.util.TreeMap
import java.util.TreeSet
import java.util.concurrent.ConcurrentHashMap
import org.jivesoftware.smackx.omemo.internal.OmemoCachedDeviceList
import org.jivesoftware.smackx.omemo.internal.OmemoDevice
import org.jivesoftware.smackx.omemo.signal.SignalOmemoStore
import org.jivesoftware.smackx.omemo.trust.OmemoFingerprint
import org.jivesoftware.smackx.omemo.trust.TrustState
import org.jxmpp.jid.BareJid
import org.whispersystems.libsignal.IdentityKey
import org.whispersystems.libsignal.IdentityKeyPair
import org.whispersystems.libsignal.state.PreKeyRecord
import org.whispersystems.libsignal.state.SessionRecord
import org.whispersystems.libsignal.state.SignedPreKeyRecord

/**
 * Where the encryption's keys are kept: a file of their own, apart from the messages. Private keys and sessions are
 * closed with [vault] (the phone's Keystore). No cryptography here: it stores what the library gives it.
 *
 * It also keeps which devices the user trusts, and tells of a contact's new device or changed key ([told]).
 */
class OmemoKeys(private val sql: Sql, private val vault: Vault) : SignalOmemoStore() {
    companion object {
        val MAKE = listOf(
            // own: the phone's own address and device; who and id: whose, and which; kind: what
            "CREATE TABLE key(own TEXT NOT NULL, kind TEXT NOT NULL, who TEXT NOT NULL, id INTEGER NOT NULL, value BLOB NOT NULL, PRIMARY KEY(own, kind, who, id))",
            "CREATE TABLE trust(own TEXT NOT NULL, who TEXT NOT NULL, id INTEGER NOT NULL, fingerprint TEXT NOT NULL, level TEXT NOT NULL, PRIMARY KEY(own, who, id, fingerprint))",
        )
        private const val IDENTITY = "identity"
        private const val PREKEY = "prekey"
        private const val SIGNED = "signed"
        private const val SESSION = "session"
        private const val THEIRS = "theirs"
        private const val DEVICES = "devices"
        private const val COUNTER = "counter"
        private const val RECEIVED = "received"
        private const val PUBLISHED = "published"
        private const val RENEWED = "renewed"
        private const val DEVICE = "device"
        /** Older signed keys that are kept, for messages still on their way. */
        const val SIGNED_KEPT = 4
        private val SECRET = setOf(IDENTITY, PREKEY, SIGNED, SESSION)
    }

    /** By the account's address, who is told of a contact's keys: the contact, what happened, the device's number. */
    val told = ConcurrentHashMap<String, (String, Note, String) -> Unit>()
    private fun news(own: OmemoDevice, who: BareJid, n: Note, what: Int) { told[own.jid.toString()]?.invoke(who.toString(), n, what.toString()) }
    /** Devices no message can be written for now: left out of the lists while one is encrypted on this thread. */
    val without = ThreadLocal<Set<OmemoDevice>>()

    private fun key(d: OmemoDevice) = d.jid.toString() + ":" + d.deviceId
    private fun put(own: OmemoDevice, kind: String, who: Any, id: Int, value: ByteArray) {
        sql.run("INSERT OR REPLACE INTO key(own, kind, who, id, value) VALUES(?,?,?,?,?)", key(own), kind, who.toString(), id, if (kind in SECRET) vault.close(value) else value)
    }
    private fun get(own: OmemoDevice, kind: String, who: Any, id: Int): ByteArray? =
        sql.rows("SELECT value FROM key WHERE own=? AND kind=? AND who=? AND id=?", key(own), kind, who.toString(), id) { it.blob(0) }.firstOrNull()?.let { opened(kind, it) }
    private fun opened(kind: String, v: ByteArray): ByteArray? = if (kind in SECRET) vault.open(v) else v
    private fun all(own: OmemoDevice, kind: String, who: Any): Map<Int, ByteArray> =
        sql.rows("SELECT id, value FROM key WHERE own=? AND kind=? AND who=?", key(own), kind, who.toString()) { it.int(0) to opened(kind, it.blob(1)!!) }
            .mapNotNull { (id, v) -> v?.let { id to it } }.toMap()
    private fun del(own: OmemoDevice, kind: String, who: Any, id: Int) { sql.run("DELETE FROM key WHERE own=? AND kind=? AND who=? AND id=?", key(own), kind, who.toString(), id) }
    private fun putText(own: OmemoDevice, kind: String, who: Any, id: Int, v: String) = put(own, kind, who, id, v.toByteArray())
    private fun getText(own: OmemoDevice, kind: String, who: Any, id: Int) = get(own, kind, who, id)?.toString(Charsets.UTF_8)
    private fun getDate(own: OmemoDevice, kind: String, who: Any, id: Int) = getText(own, kind, who, id)?.toLongOrNull()?.let(::Date)

    // ---- the phone's own device ----

    /**
     * The phone's device number at this account, and when it was made. A new one is made when there is none, or when its
     * private key can't be opened any more: contacts then see a new device, never a changed key.
     */
    fun ownDevice(address: String, random: () -> Int, now: Long): Pair<Int, Long> = sql.together {
        val kept = sql.rows("SELECT id, value FROM key WHERE own=? AND kind=?", address, DEVICE) { it.int(0) to it.blob(1)!!.toString(Charsets.UTF_8).toLong() }.firstOrNull()
        val lost = kept != null && sql.rows("SELECT value FROM key WHERE own=? AND kind=?", "$address:${kept.first}", IDENTITY) { it.blob(0)!! }.any { vault.open(it) == null }
        if (kept != null && !lost) return@together kept
        if (kept != null) { sql.run("DELETE FROM key WHERE own=? OR own=?", address, "$address:${kept.first}"); sql.run("DELETE FROM trust WHERE own=?", "$address:${kept.first}") }
        val id = random()
        sql.run("INSERT INTO key(own, kind, who, id, value) VALUES(?,?,'',?,?)", address, DEVICE, id, now.toString().toByteArray())
        id to now
    }

    /** The account is gone from the phone: so are its keys. */
    fun forget(address: String) = sql.together {
        sql.run("DELETE FROM key WHERE own=? OR substr(own, 1, ?)=?", address, address.length + 1, "$address:")
        sql.run("DELETE FROM trust WHERE substr(own, 1, ?)=?", address.length + 1, "$address:")
    }

    override fun localDeviceIdsOf(localUser: BareJid): SortedSet<Int> =
        TreeSet(sql.rows("SELECT id FROM key WHERE own=? AND kind=?", localUser.toString(), DEVICE) { it.int(0) })

    override fun loadOmemoIdentityKeyPair(own: OmemoDevice): IdentityKeyPair? = keyUtil().identityKeyPairFromBytes(get(own, IDENTITY, "", 0))
    override fun storeOmemoIdentityKeyPair(own: OmemoDevice, pair: IdentityKeyPair) = put(own, IDENTITY, "", 0, keyUtil().identityKeyPairToBytes(pair))
    override fun removeOmemoIdentityKeyPair(own: OmemoDevice) = del(own, IDENTITY, "", 0)

    override fun loadOmemoPreKey(own: OmemoDevice, id: Int): PreKeyRecord? = keyUtil().preKeyFromBytes(get(own, PREKEY, "", id))
    override fun storeOmemoPreKey(own: OmemoDevice, id: Int, k: PreKeyRecord) = put(own, PREKEY, "", id, keyUtil().preKeyToBytes(k))
    override fun storeOmemoPreKeys(own: OmemoDevice, keys: Map<Int, PreKeyRecord>) = sql.together { keys.forEach { (id, k) -> storeOmemoPreKey(own, id, k) } }
    override fun removeOmemoPreKey(own: OmemoDevice, id: Int) = del(own, PREKEY, "", id)
    override fun loadOmemoPreKeys(own: OmemoDevice): TreeMap<Int, PreKeyRecord> = TreeMap(all(own, PREKEY, "").mapValues { keyUtil().preKeyFromBytes(it.value) })
    /** How many one-time keys are left, without opening them. */
    fun preKeys(own: OmemoDevice): Int = sql.rows("SELECT COUNT(*) FROM key WHERE own=? AND kind=?", key(own), PREKEY) { it.int(0) }.first()

    override fun loadOmemoSignedPreKey(own: OmemoDevice, id: Int): SignedPreKeyRecord? = keyUtil().signedPreKeyFromBytes(get(own, SIGNED, "", id))
    override fun loadOmemoSignedPreKeys(own: OmemoDevice): TreeMap<Int, SignedPreKeyRecord> = TreeMap(all(own, SIGNED, "").mapValues { keyUtil().signedPreKeyFromBytes(it.value) })
    /** The library means to remove the oldest itself, but looks for them under the wrong numbers: it is done here. */
    override fun storeOmemoSignedPreKey(own: OmemoDevice, id: Int, k: SignedPreKeyRecord) {
        put(own, SIGNED, "", id, keyUtil().signedPreKeyToBytes(k))
        sql.run("DELETE FROM key WHERE own=? AND kind=? AND id<=?", key(own), SIGNED, id - SIGNED_KEPT)
    }
    override fun removeOmemoSignedPreKey(own: OmemoDevice, id: Int) = del(own, SIGNED, "", id)
    override fun setDateOfLastSignedPreKeyRenewal(own: OmemoDevice, d: Date) = putText(own, RENEWED, "", 0, d.time.toString())
    override fun getDateOfLastSignedPreKeyRenewal(own: OmemoDevice): Date? = getDate(own, RENEWED, "", 0)

    // ---- the others' devices ----

    override fun loadOmemoIdentityKey(own: OmemoDevice, d: OmemoDevice): IdentityKey? = keyUtil().identityKeyFromBytes(get(own, THEIRS, d.jid, d.deviceId))
    override fun storeOmemoIdentityKey(own: OmemoDevice, d: OmemoDevice, k: IdentityKey) {
        val before = loadOmemoIdentityKey(own, d)
        if (before == k) return
        put(own, THEIRS, d.jid, d.deviceId, keyUtil().identityKeyToBytes(k))
        level(own, d, keyUtil().getFingerprintOfIdentityKey(k))
        if (before != null) news(own, d.jid, Note.NEW_KEY, d.deviceId)
    }
    override fun removeOmemoIdentityKey(own: OmemoDevice, d: OmemoDevice) = del(own, THEIRS, d.jid, d.deviceId)

    override fun storeOmemoMessageCounter(own: OmemoDevice, d: OmemoDevice, n: Int) = putText(own, COUNTER, d.jid, d.deviceId, n.toString())
    override fun loadOmemoMessageCounter(own: OmemoDevice, d: OmemoDevice): Int = getText(own, COUNTER, d.jid, d.deviceId)?.toIntOrNull() ?: 0
    override fun setDateOfLastReceivedMessage(own: OmemoDevice, d: OmemoDevice, date: Date) = putText(own, RECEIVED, d.jid, d.deviceId, date.time.toString())
    override fun getDateOfLastReceivedMessage(own: OmemoDevice, d: OmemoDevice): Date? = getDate(own, RECEIVED, d.jid, d.deviceId)
    override fun setDateOfLastDeviceIdPublication(own: OmemoDevice, d: OmemoDevice, date: Date) = putText(own, PUBLISHED, d.jid, d.deviceId, date.time.toString())
    override fun getDateOfLastDeviceIdPublication(own: OmemoDevice, d: OmemoDevice): Date? = getDate(own, PUBLISHED, d.jid, d.deviceId)

    override fun loadRawSession(own: OmemoDevice, d: OmemoDevice): SessionRecord? = keyUtil().rawSessionFromBytes(get(own, SESSION, d.jid, d.deviceId))
    override fun loadAllRawSessionsOf(own: OmemoDevice, who: BareJid): Map<Int, SessionRecord> = all(own, SESSION, who).mapValues { keyUtil().rawSessionFromBytes(it.value) }
    override fun storeRawSession(own: OmemoDevice, d: OmemoDevice, s: SessionRecord) = put(own, SESSION, d.jid, d.deviceId, keyUtil().rawSessionToBytes(s))
    override fun removeRawSession(own: OmemoDevice, d: OmemoDevice) = del(own, SESSION, d.jid, d.deviceId)
    override fun removeAllRawSessionsOf(own: OmemoDevice, who: BareJid) { sql.run("DELETE FROM key WHERE own=? AND kind=? AND who=?", key(own), SESSION, who.toString()) }
    override fun containsRawSession(own: OmemoDevice, d: OmemoDevice): Boolean =
        sql.rows("SELECT 1 FROM key WHERE own=? AND kind=? AND who=? AND id=?", key(own), SESSION, d.jid.toString(), d.deviceId) { 1 }.isNotEmpty()

    private fun ids(s: String) = s.split(',').mapNotNull { it.toIntOrNull() }.toSet()
    override fun loadCachedDeviceList(own: OmemoDevice, who: BareJid): OmemoCachedDeviceList {
        val (active, gone) = getText(own, DEVICES, who, 0)?.split('|')?.let { ids(it[0]) to ids(it.getOrElse(1) { "" }) } ?: return OmemoCachedDeviceList()
        val left = without.get()?.filter { it.jid == who }?.map { it.deviceId }.orEmpty().toSet()
        return OmemoCachedDeviceList(active - left, gone)
    }
    override fun storeCachedDeviceList(own: OmemoDevice, who: BareJid, l: OmemoCachedDeviceList) {
        val before = getText(own, DEVICES, who, 0)?.split('|')?.flatMap { ids(it) }?.toSet()
        putText(own, DEVICES, who, 0, l.activeDevices.joinToString(",") + "|" + l.inactiveDevices.joinToString(","))
        // the first list ever seen is no news; a device added to it later is
        if (!before.isNullOrEmpty() && who != own.jid) (l.activeDevices - before).sorted().forEach { news(own, who, Note.NEW_DEVICE, it) }
    }

    override fun purgeOwnDeviceKeys(own: OmemoDevice) { sql.run("DELETE FROM key WHERE own=?", key(own)) }

    // ---- trust ----

    /**
     * Whether messages are written for a device's key. The first time it is seen it is taken as it is (trust on first
     * use), unless the user has compared a key of this contact: then a new one waits for the user's word.
     */
    fun level(own: OmemoDevice, d: OmemoDevice, f: OmemoFingerprint): Trust = sql.together {
        val kept = sql.rows("SELECT level FROM trust WHERE own=? AND who=? AND id=? AND fingerprint=?", key(own), d.jid.toString(), d.deviceId, f.toString()) { it.text(0) }.firstOrNull()
        kept?.let { k -> Trust.entries.firstOrNull { it.name == k } } ?: run {
            val compared = sql.rows("SELECT 1 FROM trust WHERE own=? AND who=? AND level=?", key(own), d.jid.toString(), Trust.VERIFIED.name) { 1 }.isNotEmpty()
            (if (compared) Trust.ASK else Trust.TRUSTED).also { level(own, d, f, it) }
        }
    }
    fun level(own: OmemoDevice, d: OmemoDevice, f: OmemoFingerprint, l: Trust) {
        sql.run("INSERT OR REPLACE INTO trust(own, who, id, fingerprint, level) VALUES(?,?,?,?,?)", key(own), d.jid.toString(), d.deviceId, f.toString(), l.name)
    }
    /** For the library: written for, or left out. It is never asked to decide in the middle of a message. */
    fun state(own: OmemoDevice, d: OmemoDevice, f: OmemoFingerprint): TrustState =
        if (level(own, d, f) in setOf(Trust.TRUSTED, Trust.VERIFIED)) TrustState.trusted else TrustState.untrusted
}
