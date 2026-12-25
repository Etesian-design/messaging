// SPDX-License-Identifier: AGPL-3.0-only
package com.bompotis.etesian.messaging.chat

import java.io.File
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.security.KeyStore
import java.security.Security
import java.security.cert.CertificateFactory
import java.util.concurrent.CopyOnWriteArrayList
import javax.net.ssl.TrustManagerFactory
import javax.net.ssl.X509TrustManager
import kotlin.concurrent.thread
import org.bouncycastle.jce.provider.BouncyCastleProvider
import org.jivesoftware.smack.packet.Message
import org.jivesoftware.smack.packet.StandardExtensionElement
import org.jivesoftware.smack.tcp.XMPPTCPConnection
import org.jivesoftware.smack.tcp.XMPPTCPConnectionConfiguration
import org.jivesoftware.smackx.carbons.packet.CarbonExtension
import org.jivesoftware.smackx.forward.packet.Forwarded
import org.jivesoftware.smackx.omemo.OmemoManager
import org.jivesoftware.smackx.omemo.element.OmemoElement
import org.jivesoftware.smackx.omemo.element.OmemoElement_VAxolotl
import org.jivesoftware.smackx.omemo.element.OmemoHeaderElement_VAxolotl
import org.jivesoftware.smackx.omemo.element.OmemoKeyElement
import org.jivesoftware.smackx.omemo.internal.OmemoCachedDeviceList
import org.jivesoftware.smackx.omemo.internal.OmemoDevice
import org.jivesoftware.smackx.omemo.trust.OmemoFingerprint
import org.jivesoftware.smackx.omemo.trust.OmemoTrustCallback
import org.jivesoftware.smackx.omemo.trust.TrustState
import org.jivesoftware.smackx.receipts.DeliveryReceipt
import org.jivesoftware.smackx.receipts.DeliveryReceiptRequest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.assertNull
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test
import org.jxmpp.jid.impl.JidCreate

/** The whole of it against a real server: tools/prosody.sh. */
class ProsodyTest {
    companion object {
        private val dir = System.getProperty("prosody").orEmpty()
        private const val PORT = 15222
        private val keys by lazy { OmemoKeys(TestSql(OmemoKeys.MAKE), TestVault()).also { Security.addProvider(BouncyCastleProvider()); XmppDriver.setUp(it) } }
        private val ca: X509TrustManager by lazy {
            val c = File(dir, "certs/ca-good.crt").inputStream().use { CertificateFactory.getInstance("X.509").generateCertificate(it) }
            val s = KeyStore.getInstance(KeyStore.getDefaultType()).apply { load(null); setCertificateEntry("ca", c) }
            TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm()).apply { init(s) }.trustManagers.filterIsInstance<X509TrustManager>().first()
        }
        private fun jid(s: String) = JidCreate.bareFrom(s)
        private var n = 0
    }

    /** The way to the server, which can be cut. */
    private class Wire {
        private val server = ServerSocket(0, 50, InetAddress.getByName("127.0.0.1"))
        val port = server.localPort
        @Volatile var up = true
        /** Nothing gets through any more, and nobody is told. */
        @Volatile var frozen = false
        /** What the server says is thrown away. */
        @Volatile var deaf = false
        private val live = CopyOnWriteArrayList<Socket>()
        init { thread(isDaemon = true) { while (true) { val a = try { server.accept() } catch (_: Exception) { break }; if (!up) { a.close(); continue }
            val b = Socket("127.0.0.1", PORT); live += a; live += b; pump(a, b, false); pump(b, a, true) } } }
        private fun pump(x: Socket, y: Socket, back: Boolean) = thread(isDaemon = true) {
            try { val buf = ByteArray(8192); while (true) { val n = x.getInputStream().read(buf); if (n < 0) break; while (frozen && x in live) Thread.sleep(10); if (x !in live) break; if (!(deaf && back)) y.getOutputStream().write(buf, 0, n) } } catch (_: Exception) { }
            x.close(); y.close()
        }
        fun cut() { val l = live.toList(); live.clear(); l.forEach { it.close() } }
        fun close() { server.close(); cut() }
    }

    /** The app on somebody's phone. */
    private inner class Phone(user: String, domain: String = "chat.test", password: String = "pw-$user", private val db: ChatDb = ChatDb(TestSql(ChatDb.MAKE), TestVault()), private var base: Long = -1) : AccountRun.Host {
        val wire = Wire().also { wires += it }
        val address = "$user@$domain"
        val id = db.accounts().firstOrNull()?.id ?: db.save(Account(0, address, password, "127.0.0.1", 0, resource = "phone${n++}"))
        val news = CopyOnWriteArrayList<String>()
        val driver = XmppDriver(db.accounts().single().copy(port = wire.port), keys, ca)
        val run = AccountRun(db.accounts().single(), db, driver, ThreadLoop("$user-$n", { System.nanoTime() / 1_000_000 }), this, Backoff { 0.0 }).also { phones += it }
        override fun changed() {}
        override fun news(account: Account, peer: String, message: Long) { news += peer }
        override fun readElsewhere(account: Account, peer: String) {}

        /** What other tests left in the archive is not looked at. */
        fun start() = apply { run.start(true); online(); if (base < 0) base = db.convs().maxOfOrNull { c -> db.messages(id, c.peer, 1).last().id } ?: 0 }
        fun online() = until("$address online, but ${run.link} ${run.trouble}") { run.link == Link.ONLINE }
        fun write(to: String, text: String, encrypted: Boolean = true) { val m = "m${n++}-${System.nanoTime()}"; db.write(id, to, text, encrypted, m, System.currentTimeMillis()); run.flush() }
        fun lines(peer: String) = db.messages(id, peer, 500).filter { it.id > base }
        fun texts(peer: String) = lines(peer).filter { it.way != Way.NOTE }.map { it.text }
        fun has(peer: String, text: String) = until("$address has '$text' from $peer, but ${lines(peer).map { it.text + it.why }}") { text in texts(peer) }
        fun stage(peer: String, text: String, s: Stage) = until("'$text' $s, but ${lines(peer).lastOrNull()?.run { "$stage $why $note" }}") { lines(peer).any { it.text == text && it.stage == s } }
        /** The app is killed and started again. */
        fun again(): Phone { wire.close(); run.stop(); Thread.sleep(200); return Phone(address.substringBefore('@'), address.substringAfter('@'), db = db, base = base) }
        fun proof() = db.accounts().single().proof
        fun knows(peer: String) = apply { db.name(id, peer, "") }
        fun settled(f: () -> Unit = {}) { val d = java.util.concurrent.CountDownLatch(1); run.ask { f(); d.countDown() }; assertTrue(d.await(30, java.util.concurrent.TimeUnit.SECONDS)) }
    }

    /** Another app: the bare library, which also does what no honest app would. */
    private inner class Other(user: String, val device: Int = OmemoManager.randomDeviceId(), omemo: Boolean = true) {
        val address = "$user@chat.test"
        val got = CopyOnWriteArrayList<Message>()
        val read = CopyOnWriteArrayList<String>()
        val con = XMPPTCPConnection(XMPPTCPConnectionConfiguration.builder().setXmppDomain("chat.test").setUsernameAndPassword(user, "pw-$user").setResource("other${n++}")
            .setHost("127.0.0.1").setPort(PORT).setCustomX509TrustManager(ca).build())
        val manager: OmemoManager
        init {
            others += con
            con.addSyncStanzaListener({ got += it as Message }, { it is Message })
            con.connect(); con.login()
            manager = OmemoManager.getInstanceFor(con, device)
            manager.setTrustCallback(object : OmemoTrustCallback {
                override fun getTrust(d: OmemoDevice, f: OmemoFingerprint) = TrustState.trusted
                override fun setTrust(d: OmemoDevice, f: OmemoFingerprint, s: TrustState) {}
            })
            manager.addOmemoMessageListener(object : org.jivesoftware.smackx.omemo.listener.OmemoMessageListener {
                override fun onOmemoMessageReceived(stanza: org.jivesoftware.smack.packet.Stanza, m: org.jivesoftware.smackx.omemo.OmemoMessage.Received) { m.body?.let { read += it } }
                override fun onOmemoCarbonCopyReceived(d: CarbonExtension.Direction, copy: Message, w: Message, m: org.jivesoftware.smackx.omemo.OmemoMessage.Received) { m.body?.let { read += it } }
            })
            org.jivesoftware.smackx.carbons.CarbonManager.getInstanceFor(con).enableCarbons()
            if (omemo) { manager.initialize(); open() }
        }
        private fun open() {
            val p = org.jivesoftware.smackx.pubsub.PubSubManager.getInstanceFor(con, jid(address))
            for (n in listOf("eu.siacs.conversations.axolotl.devicelist", "eu.siacs.conversations.axolotl.bundles:$device")) p.getLeafNode(n).let { it.sendConfigurationForm(it.nodeConfiguration.fillableForm.apply { accessModel = org.jivesoftware.smackx.pubsub.AccessModel.open }) }
        }
        fun send(to: String, id: String = "o${n++}", f: (org.jivesoftware.smack.packet.MessageBuilder) -> Unit) {
            val b = org.jivesoftware.smack.packet.StanzaBuilder.buildMessage(id).ofType(Message.Type.chat).to(jid(to)); f(b); con.sendStanza(b.build())
        }
        fun write(to: String, text: String) {
            manager.requestDeviceListUpdateFor(jid(to))
            val b = org.jivesoftware.smack.packet.StanzaBuilder.buildMessage("o${n++}").ofType(Message.Type.chat); DeliveryReceiptRequest.addTo(b)
            con.sendStanza(manager.encrypt(jid(to), text).buildMessage(b, jid(to)))
        }
        fun receipts() = got.mapNotNull { DeliveryReceipt.from(it)?.id }
    }

    private val wires = ArrayList<Wire>(); private val phones = ArrayList<AccountRun>(); private val others = ArrayList<XMPPTCPConnection>()
    private val A = "ann@chat.test"; private val B = "bob@chat.test"; private val C = "cat@chat.test"; private val D = "dan@chat.test"; private val E = "eve@chat.test"; private val F = "fay@chat.test"
    private val H = "hal@chat.test"; private val I = "ida@chat.test"
    /** Nobody ever wrote to this one. */
    private val G = "gus@chat.test"

    private fun until(what: String, seconds: Int = 25, f: () -> Boolean) {
        val end = System.nanoTime() + seconds * 1_000_000_000L
        while (System.nanoTime() < end) { if (f()) return; Thread.sleep(20) }
        throw AssertionError("not in time: $what")
    }

    @Before fun server() { assumeTrue("no server: tools/prosody.sh", dir.isNotEmpty()); keys }
    @After fun close() { phones.forEach { it.stop() }; Thread.sleep(200); wires.forEach { it.close() }; others.forEach { it.instantShutdown() } }

    @Test fun bothWaysWithReceiptsInOrder() {
        val a = Phone("ann").start(); val b = Phone("bob").start()
        a.write(B, "hello"); b.has(A, "hello")
        assertTrue(b.lines(A).last().encrypted)
        a.stage(B, "hello", Stage.SENT)
        b.write(A, "hello yourself"); a.has(B, "hello yourself"); b.stage(A, "hello yourself", Stage.DELIVERED)
        val many = List(100) { "n$it" }
        many.forEach { a.write(B, it) }
        b.has(A, "n99"); assertEquals(many, b.texts(A).takeLast(100))
        until("all arrived") { a.lines(B).takeLast(100).all { it.stage == Stage.DELIVERED } }
        assertTrue(b.news.isNotEmpty())
    }

    @Test fun certificatesAndPasswords() {
        for (d in listOf("unknownca.test", "wrongname.test", "expired.test")) {
            val p = Phone("ann", d); p.run.start(true)
            until("$d refused, but ${p.run.link} ${p.run.trouble}") { p.run.trouble == Trouble.CERTIFICATE }
        }
        val p = Phone("ann", password = "wrong"); p.run.start(true)
        until("password refused, but ${p.run.trouble}") { p.run.trouble == Trouble.PASSWORD }
    }

    @Test fun anAccountThatSignedInWithAProofStaysWithIt() {
        val a = Phone("ann").start()
        a.settled(); a.settled(); assertTrue(a.proof())
        assertTrue(XmppDriver(Account(1, A, "pw-ann", "127.0.0.1", PORT, resource = "p", proof = true), keys, ca).run { listen(TestEvents()); connect(); close(false); true })
    }

    @Test fun aCutWhileSending() {
        val a = Phone("ann").start(); val d = Phone("dan").start()
        a.write(D, "start"); d.has(A, "start"); d.write(A, "ok"); a.has(D, "ok")
        val all = ArrayList<String>()
        repeat(4) { round ->
            repeat(8) { i -> "r$round-$i".let { all += it; a.write(D, it) }; if (i == 3) { a.wire.deaf = true }; if (i == 6) a.wire.cut() }
            a.wire.deaf = false; a.online()
        }
        d.has(A, all.last()); a.stage(D, all.last(), Stage.DELIVERED)
        assertEquals("nothing lost, doubled or out of place", all, d.texts(A).filter { it.startsWith("r") })
    }

    @Test fun killedAndStartedAgain() {
        val a = Phone("ann").start(); var e = Phone("eve").start()
        a.write(E, "one"); e.has(A, "one"); e.write(A, "two"); a.has(E, "two")
        e.run.stop(); Thread.sleep(300)
        repeat(3) { a.write(E, "away$it") }; a.stage(E, "away2", Stage.SENT)
        e = e.again().start(); e.has(A, "away2")
        assertEquals(listOf("one", "two", "away0", "away1", "away2"), e.texts(A))
        e.write(A, "back"); a.has(E, "back")
        assertTrue(e.lines(A).all { it.why == Why.NONE })
    }

    @Test fun aDeadNetworkIsFound() {
        val a = Phone("ann").start(); a.wire.frozen = true
        a.run.tick(); until("found", 40) { a.run.link != Link.ONLINE }
        a.wire.cut(); a.wire.frozen = false; a.run.network(true); a.online()
    }

    @Test fun theUsersOtherDeviceGetsAndGivesCopies() {
        val b = Phone("bob").start(); val c = Phone("cat").start(); val desk = Other("cat")
        b.settled(); c.settled()
        b.write(C, "to both"); c.has(B, "to both"); until("the computer reads it") { "to both" in desk.read }
        desk.write(B, "from the computer"); b.has(C, "from the computer"); c.has(B, "from the computer")
        assertEquals(Way.OUT, c.lines(B).last().way)
        c.write(B, "from the phone"); until("copy on the computer") { "from the phone" in desk.read }
        val seen = b.driver.let { d -> var l = emptyList<Device>(); b.settled { l = d.devices(C) }; l }
        assertTrue("both of cat's devices are listed", seen.count { it.active } >= 2)
        assertTrue(b.lines(C).any { it.way == Way.NOTE && it.text == Note.NEW_DEVICE.name } || seen.size >= 2)
    }

    @Test fun nobodyToEncryptFor() {
        Other("dan", omemo = false).manager.runCatching { purgeDeviceList() }
        val a = Phone("ann").start()
        a.write("nobody@chat.test", "hello"); a.stage("nobody@chat.test", "hello", Stage.FAILED)
        assertEquals(Why.NO_DEVICE, a.lines("nobody@chat.test").last().why)
    }

    @Test fun aContactWithoutTrustedDevicesGetsNothing() {
        val b = Phone("bob").start(); val e = Phone("eve").start(); b.settled(); e.settled()
        b.write(E, "first"); e.has(B, "first")
        b.settled { b.driver.devices(E).forEach { b.driver.trust(it, Trust.REFUSED) } }
        b.write(E, "second"); b.stage(E, "second", Stage.FAILED); assertEquals(Why.NOT_TRUSTED, b.lines(E).last().why)
        b.settled { b.driver.devices(E).forEach { b.driver.trust(it, Trust.VERIFIED) } }
        b.write(E, "third"); e.has(B, "third"); assertFalse("second" in e.texts(B))
    }

    @Test fun whatComesFromStrangersAndLiars() {
        val a = Phone("ann").start(); a.settled(); val e = Other("gus")
        // words put into bob's mouth: a copy that does not come from the user's own account
        val fake = org.jivesoftware.smack.packet.StanzaBuilder.buildMessage("f").ofType(Message.Type.chat).from(JidCreate.from("$B/x")).to(jid(A)).setBody("I am bob").build()
        e.send(A) { it.addExtension(CarbonExtension(CarbonExtension.Direction.received, Forwarded(fake))) }
        // the server's number, made up
        e.send(A) { it.setBody("numbered").addExtension(org.jivesoftware.smackx.sid.element.StanzaIdElement("made-up", A)) }
        // keys the library must not see
        fun closed(vararg k: ByteArray) = OmemoElement_VAxolotl(OmemoHeaderElement_VAxolotl(e.device, k.map { OmemoKeyElement(it, a.device(), true) }, ByteArray(12)), ByteArray(20))
        e.send(A, "huge") { it.addExtension(closed(ByteArray(100_000) { i -> if (i == 0) 0x33 else 0x7b })); DeliveryReceiptRequest.addTo(it) }
        e.send(A, "junk") { it.addExtension(closed(ByteArray(100) { i -> i.toByte() })); DeliveryReceiptRequest.addTo(it) }
        e.write(A, "a real one"); a.has(G, "a real one")
        assertEquals(listOf("numbered", "", "", "a real one"), a.texts(G))
        assertEquals(listOf(Why.UNREADABLE, Why.UNREADABLE), a.lines(G).filter { it.text.isEmpty() }.map { it.why })
        assertTrue(a.lines(B).none { it.text == "I am bob" })
        Thread.sleep(500); assertTrue("no word to a stranger", e.receipts().isEmpty())
        a.knows(G); e.write(A, "now known"); a.has(G, "now known"); until("a receipt") { e.receipts().size == 1 }
        assertEquals(Link.ONLINE, a.run.link)
        // and the same from the archive does no harm either
        val again = a.again().start(); again.settled(); assertEquals(5, again.texts(G).size)
    }

    private fun Phone.device(): Int { var d = 0; settled { d = driver.devices(null).single { it.own }.id }; return d }

    @Test fun aLostSessionIsMended() {
        val c = Phone("cat").start(); val d = Phone("dan").start(); c.settled(); d.settled()
        c.write(D, "one"); d.has(C, "one"); d.write(C, "two"); c.has(D, "two"); d.stage(C, "two", Stage.DELIVERED)
        val me = OmemoDevice(jid(D), d.device()); val them = OmemoDevice(jid(C), c.device())
        d.settled { keys.removeRawSession(me, them) }
        c.write(D, "lost"); until("said") { d.lines(C).any { it.why == Why.UNREADABLE } }
        Thread.sleep(AccountRun.REST + 2_000)
        c.write(D, "found"); d.has(C, "found")
        assertEquals("the lost one has no receipt", Stage.SENT, c.lines(D).single { it.text == "lost" }.stage)
    }

    @Test fun oneBrokenDeviceDoesNotStopTheOthers() {
        val b = Phone("bob").start(); val f = Phone("fay").start(); b.settled(); f.settled()
        // a device on fay's list that never published keys
        f.settled { val o = OmemoManager.getInstanceFor(conOf(f)); org.jivesoftware.smackx.pubsub.PubSubManager.getInstanceFor(conOf(f), jid(F))
            .getLeafNode("eu.siacs.conversations.axolotl.devicelist").publish(org.jivesoftware.smackx.pubsub.PayloadItem(org.jivesoftware.smackx.omemo.element.OmemoDeviceListElement_VAxolotl(setOf(f.driver.devices(null).single { it.own }.id, 4242)))); o.toString() }
        b.write(F, "still arrives"); f.has(B, "still arrives")
    }

    private fun conOf(p: Phone) = XmppDriver::class.java.getDeclaredField("con").apply { isAccessible = true }.get(p.driver) as XMPPTCPConnection

    @Test fun aServerWithoutAnArchive() {
        val a = Phone("ann", "noarchive.test").start(); val b = Phone("bob", "noarchive.test").start()
        a.write("bob@noarchive.test", "hi"); b.has("ann@noarchive.test", "hi")
        a.wire.cut(); a.online(); a.write("bob@noarchive.test", "again"); b.has("ann@noarchive.test", "again")
        assertEquals(listOf("hi", "again"), b.texts("ann@noarchive.test"))
    }

    @Test fun plainWhereTheUserSaysSo() {
        val b = Phone("bob").start(); val d = Phone("dan").start()
        b.write(D, "in the open", encrypted = false); d.has(B, "in the open"); assertFalse(d.lines(B).last { it.text == "in the open" }.encrypted)
        assertNull(d.lines(B).firstOrNull { it.text == "in the open" && it.encrypted })
    }

    /** Whom the user wrote to first may see that the phone is there; nobody else may. */
    @Test fun whoMaySeeThePhone() {
        val h = Phone("hal").start(); val i = Phone("ida").start(); val e = Phone("eve").start(); h.settled(); i.settled(); e.settled()
        h.settled { h.driver.greet(I) }; h.settled()
        i.settled { i.driver.greet(H) }; e.settled { e.driver.greet(H) }
        fun sees(p: Phone, who: String) = org.jivesoftware.smack.roster.Roster.getInstanceFor(conOf(p)).getEntry(jid(who))?.canSeeHisPresence() == true
        until("both see each other") { sees(i, H) }
        Thread.sleep(500); assertFalse(sees(e, H))
    }

    private class TestEvents : Driver.Events {
        override fun arrived(i: Incoming) {}
        override fun taken(mid: String) {}
        override fun lost() {}
        override fun named(peer: String, name: String) {}
        override fun keys(peer: String, note: Note, what: String) {}
        override fun proved() {}
    }
}
