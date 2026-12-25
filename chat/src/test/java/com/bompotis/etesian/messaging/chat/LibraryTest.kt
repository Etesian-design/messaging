// SPDX-License-Identifier: AGPL-3.0-only
package com.bompotis.etesian.messaging.chat

import java.io.ByteArrayOutputStream
import org.jivesoftware.smackx.omemo.element.OmemoKeyElement
import org.jivesoftware.smackx.omemo.internal.OmemoCachedDeviceList
import org.jivesoftware.smackx.omemo.internal.OmemoDevice
import org.jivesoftware.smackx.omemo.signal.SignalOmemoKeyUtil
import org.jivesoftware.smackx.omemo.trust.TrustState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.jxmpp.jid.impl.JidCreate
import org.whispersystems.libsignal.SessionBuilder
import org.whispersystems.libsignal.SessionCipher
import org.whispersystems.libsignal.SignalProtocolAddress
import org.whispersystems.libsignal.protocol.PreKeySignalMessage
import org.whispersystems.libsignal.protocol.SignalMessage
import org.whispersystems.libsignal.state.PreKeyBundle
import org.whispersystems.libsignal.state.impl.InMemorySignalProtocolStore
import org.whispersystems.libsignal.util.KeyHelper

/** The encryption's library with what this build puts beside it, and the store its keys are kept in. */
class LibraryTest {
    private val util = SignalOmemoKeyUtil()

    /** Fails as soon as another library brings a protobuf runtime it does not run with. */
    @Test fun theLibraryRunsWithTheProtobufOfThisBuild() {
        fun store() = InMemorySignalProtocolStore(KeyHelper.generateIdentityKeyPair(), KeyHelper.generateRegistrationId(false))
        val ann = store(); val bob = store()
        val one = KeyHelper.generatePreKeys(1, 1).single(); val signed = KeyHelper.generateSignedPreKey(bob.identityKeyPair, 1)
        bob.storePreKey(one.id, one); bob.storeSignedPreKey(signed.id, signed)
        val toBob = SignalProtocolAddress("bob", 1); val toAnn = SignalProtocolAddress("ann", 1)
        SessionBuilder(ann, toBob).process(PreKeyBundle(1, 1, one.id, one.keyPair.publicKey, signed.id, signed.keyPair.publicKey, signed.signature, bob.identityKeyPair.publicKey))
        val key = ByteArray(32) { it.toByte() }
        val first = SessionCipher(ann, toBob).encrypt(key).serialize()
        assertEquals(key.toList(), SessionCipher(bob, toAnn).decrypt(PreKeySignalMessage(first)).toList())
        val back = SessionCipher(bob, toAnn).encrypt(key).serialize()
        assertEquals(key.toList(), SessionCipher(ann, toBob).decrypt(SignalMessage(back)).toList())
        assertTrue("real keys are far below the limit: ${first.size}, ${back.size}", maxOf(first.size, back.size) * 2 < XmppDriver.KEY_MAX)
    }

    /** Groups in groups, which the old protobuf runtime follows without a limit. */
    private fun nested(size: Int) = ByteArrayOutputStream().apply { write(0x33); repeat(size - 1) { write(0x7b) } }.toByteArray()

    @Test fun aMadeUpKeyIsRefusedBeforeTheLibrarySeesIt() {
        fun parse(b: ByteArray): Throwable? = runCatching { PreKeySignalMessage(b) }.exceptionOrNull()
        assertTrue("the hole is there: " + parse(nested(1_000_000)), parse(nested(1_000_000)) is StackOverflowError)
        assertFalse(XmppDriver.sane(listOf(OmemoKeyElement(nested(XmppDriver.KEY_MAX + 1), 7))))
        assertFalse(XmppDriver.sane(List(5) { OmemoKeyElement(ByteArray(10), 7) }))
        assertTrue(XmppDriver.sane(listOf(OmemoKeyElement(nested(XmppDriver.KEY_MAX), 7))))
        assertTrue("what passes is only a broken message", parse(nested(XmppDriver.KEY_MAX)) is Exception)
    }

    // ---- the store ----

    private val sql = TestSql(OmemoKeys.MAKE)
    private val vault = TestVault()
    private val keys = OmemoKeys(sql, vault)
    private val self = JidCreate.bareFrom("me@example.org")
    private val ann = JidCreate.bareFrom(ANN)
    private val me = OmemoDevice(self, 5)
    private val heard = ArrayList<String>().also { h -> keys.told["me@example.org"] = { p, n, w -> h += "$p $n $w" } }

    private fun list(vararg active: Int) = keys.storeCachedDeviceList(me, ann, OmemoCachedDeviceList(active.toSet(), emptySet()))

    @Test fun keysComeBackAsTheyWereAndLieClosed() {
        val pair = util.generateOmemoIdentityKeyPair(); keys.storeOmemoIdentityKeyPair(me, pair)
        assertEquals(pair.publicKey, keys.loadOmemoIdentityKeyPair(me)!!.publicKey)
        assertFalse(sql.rows("SELECT value FROM key WHERE kind='identity'") { it.blob(0)!!.toList() }.single() == pair.serialize().toList())
        keys.storeOmemoPreKeys(me, util.generateOmemoPreKeys(1, 5)); keys.removeOmemoPreKey(me, 3)
        assertEquals(listOf(1, 2, 4, 5), keys.loadOmemoPreKeys(me).keys.toList()); assertEquals(4, keys.preKeys(me))
        assertNull(keys.loadOmemoPreKey(me, 3)); assertNull(keys.loadOmemoSignedPreKey(me, 9)); assertNull(keys.loadRawSession(me, OmemoDevice(ann, 1)))
    }

    @Test fun oldSignedKeysAreThrownAway() {
        val pair = util.generateOmemoIdentityKeyPair()
        (1..9).forEach { keys.storeOmemoSignedPreKey(me, it, util.generateOmemoSignedPreKey(pair, it)) }
        assertEquals(listOf(6, 7, 8, 9), keys.loadOmemoSignedPreKeys(me).keys.toList())
    }

    @Test fun aPhoneWhoseKeysCantBeOpenedIsANewDevice() {
        var n = 5
        assertEquals(5 to 10L, keys.ownDevice("me@example.org", { n++ }, 10))
        keys.storeOmemoIdentityKeyPair(me, util.generateOmemoIdentityKeyPair())
        assertEquals("kept", 5 to 10L, keys.ownDevice("me@example.org", { n++ }, 20))
        assertEquals(setOf(5), keys.localDeviceIdsOf(self))
        vault.lost = true
        assertEquals(6 to 30L, keys.ownDevice("me@example.org", { n++ }, 30))
        assertEquals("nothing of the old one is left", 0, sql.rows("SELECT COUNT(*) FROM key WHERE own LIKE '%:5'") { it.int(0) }.single())
    }

    @Test fun anAccountsKeysGoWithItAndNobodyElses() {
        keys.ownDevice("me@example.org", { 5 }, 1); keys.storeOmemoPreKeys(me, util.generateOmemoPreKeys(1, 2))
        val other = OmemoDevice(JidCreate.bareFrom("me@example.org.uk"), 5); keys.storeOmemoPreKeys(other, util.generateOmemoPreKeys(1, 2))
        keys.forget("me@example.org")
        assertEquals(0, keys.preKeys(me)); assertEquals(2, keys.preKeys(other))
    }

    @Test fun aNewDeviceIsSaidOnce() {
        list(1); assertTrue("the first list is no news", heard.isEmpty())
        list(1, 2); list(1, 2); keys.storeCachedDeviceList(me, ann, OmemoCachedDeviceList(setOf(1), setOf(2))); list(1, 2)
        keys.storeCachedDeviceList(me, self, OmemoCachedDeviceList(setOf(5), emptySet())); keys.storeCachedDeviceList(me, self, OmemoCachedDeviceList(setOf(5, 6), emptySet()))
        assertEquals("and the user's own devices are on the account's page", listOf("$ANN NEW_DEVICE 2"), heard)
    }

    @Test fun theFirstKeyIsTakenAndAChangedOneIsSaid() {
        val d = OmemoDevice(ann, 1)
        fun key() = util.generateOmemoIdentityKeyPair().publicKey
        val k = key(); keys.storeOmemoIdentityKey(me, d, k); keys.storeOmemoIdentityKey(me, d, k)
        assertEquals(TrustState.trusted, keys.state(me, d, keys.getFingerprint(me, d))); assertTrue(heard.isEmpty())
        keys.level(me, d, keys.getFingerprint(me, d), Trust.VERIFIED)
        keys.storeOmemoIdentityKey(me, d, key())
        assertEquals(listOf("$ANN NEW_KEY 1"), heard)
        assertEquals("compared before: the new key waits for the user", TrustState.untrusted, keys.state(me, d, keys.getFingerprint(me, d)))
        assertEquals(Trust.ASK, keys.level(me, d, keys.getFingerprint(me, d)))
        val b = OmemoDevice(JidCreate.bareFrom("bob@example.org"), 1); keys.storeOmemoIdentityKey(me, b, key())
        assertEquals("another contact is not concerned", Trust.TRUSTED, keys.level(me, b, keys.getFingerprint(me, b)))
    }

    @Test fun devicesLeftOutAreOnlyLeftOutWhileEncrypting() {
        list(1, 2)
        keys.without.set(setOf(OmemoDevice(ann, 2)))
        assertEquals(setOf(1), keys.loadCachedDeviceList(me, ann).activeDevices)
        keys.without.remove()
        assertEquals(setOf(1, 2), keys.loadCachedDeviceList(me, ann).activeDevices)
        assertNotNull(keys.loadCachedDeviceList(me, JidCreate.bareFrom("nobody@example.org")))
    }
}
