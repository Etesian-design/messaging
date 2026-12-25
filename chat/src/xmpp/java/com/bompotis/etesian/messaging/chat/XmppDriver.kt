// SPDX-License-Identifier: AGPL-3.0-only
package com.bompotis.etesian.messaging.chat

import java.io.IOException
import java.security.cert.CertificateException
import java.util.Date
import java.util.concurrent.ConcurrentHashMap
import javax.net.ssl.SSLException
import javax.net.ssl.X509TrustManager
import org.jivesoftware.smack.ConnectionConfiguration
import org.jivesoftware.smack.ConnectionListener
import org.jivesoftware.smack.SmackConfiguration
import org.jivesoftware.smack.SmackException
import org.jivesoftware.smack.XMPPException
import org.jivesoftware.smack.packet.Message
import org.jivesoftware.smack.packet.MessageBuilder
import org.jivesoftware.smack.packet.Presence
import org.jivesoftware.smack.packet.Stanza
import org.jivesoftware.smack.packet.StanzaBuilder
import org.jivesoftware.smack.packet.StanzaError
import org.jivesoftware.smack.roster.AbstractRosterListener
import org.jivesoftware.smack.roster.Roster
import org.jivesoftware.smack.roster.SubscribeListener
import org.jivesoftware.smack.sasl.SASLErrorException
import org.jivesoftware.smack.tcp.XMPPTCPConnection
import org.jivesoftware.smack.tcp.XMPPTCPConnectionConfiguration
import org.jivesoftware.smackx.carbons.CarbonManager
import org.jivesoftware.smackx.carbons.packet.CarbonExtension
import org.jivesoftware.smackx.chat_markers.element.ChatMarkersElements
import org.jivesoftware.smackx.csi.ClientStateIndicationManager
import org.jivesoftware.smackx.delay.packet.DelayInformation
import org.jivesoftware.smackx.disco.ServiceDiscoveryManager
import org.jivesoftware.smackx.disco.packet.DiscoverInfo
import org.jivesoftware.smackx.forward.packet.Forwarded
import org.jivesoftware.smackx.mam.MamManager
import org.jivesoftware.smackx.mam.element.MamElements
import org.jivesoftware.smackx.omemo.OmemoConfiguration
import org.jivesoftware.smackx.omemo.OmemoManager
import org.jivesoftware.smackx.omemo.element.OmemoElement
import org.jivesoftware.smackx.omemo.element.OmemoKeyElement
import org.jivesoftware.smackx.omemo.exceptions.NoRawSessionException
import org.jivesoftware.smackx.omemo.internal.OmemoDevice
import org.jivesoftware.smackx.omemo.signal.SignalOmemoService
import org.jivesoftware.smackx.omemo.trust.OmemoFingerprint
import org.jivesoftware.smackx.omemo.trust.OmemoTrustCallback
import org.jivesoftware.smackx.omemo.trust.TrustState
import org.jivesoftware.smackx.omemo.util.OmemoConstants
import org.jivesoftware.smackx.ping.PingManager
import org.jivesoftware.smackx.pubsub.AccessModel
import org.jivesoftware.smackx.pubsub.EventElement
import org.jivesoftware.smackx.pubsub.PubSubManager
import org.jivesoftware.smackx.receipts.DeliveryReceipt
import org.jivesoftware.smackx.receipts.DeliveryReceiptRequest
import org.jivesoftware.smackx.sid.element.OriginIdElement
import org.jivesoftware.smackx.sid.element.StanzaIdElement
import org.jxmpp.jid.BareJid
import org.jxmpp.jid.impl.JidCreate

/**
 * XMPP, with OMEMO encryption, over the Smack library.
 *
 * The library would decrypt on several threads at once, in no order, and would only write to its log what it could not
 * read. So messages are taken from it before it looks at them ([Connection]) and handed on in the server's order; they
 * are opened one at a time on the account's thread ([open]).
 */
class XmppDriver(private val account: Account, private val keys: OmemoKeys, private val trusted: X509TrustManager? = null) : Driver {
    companion object {
        private const val PAGE = 100
        /** From the archive of an account new to the phone: this many messages, or this long ago. */
        private const val FIRST = 300
        private const val FIRST_DAYS = 60L
        private const val REPLY = 20_000L
        private const val HOUR = 3_600_000L
        /** A contact's device list is asked for again after this long; contacts tell of changes themselves. */
        private const val LIST_GOOD = 10 * 60_000L
        /**
         * A message key is about 200 bytes. The library reads it with an old protobuf runtime that runs out of stack or
         * memory on made-up input, before it checks who wrote it: longer ones are never given to it.
         */
        const val KEY_MAX = 512
        const val KEYS_FOR_US_MAX = 4
        internal fun sane(ours: List<OmemoKeyElement>) = ours.size <= KEYS_FOR_US_MAX && ours.none { it.data.size > KEY_MAX }
        private val LISTS = OmemoConstants.PEP_NODE_DEVICE_LIST

        /** Once per process, before the first connection. */
        @Synchronized fun setUp(keys: OmemoKeys) {
            if (SignalOmemoService.isServiceRegistered()) return
            // ours to say: the module is offered under the AGPL, which goes with the GPL of the encryption's code
            SignalOmemoService.acknowledgeLicense()
            SignalOmemoService.setup()
            (SignalOmemoService.getInstance() as SignalOmemoService).setOmemoStoreBackend(keys)
            // a new signed key every week
            OmemoConfiguration.setRenewOldSignedPreKeys(true)
            // the user's other devices stay on the list however long they are silent: removed, they would miss messages without a word
            OmemoConfiguration.setDeleteStaleDevices(false)
            // and contacts who only read go on getting messages
            OmemoConfiguration.setIgnoreReadOnlyDevices(false)
            PingManager.setDefaultPingInterval(-1)
            ServiceDiscoveryManager.setDefaultIdentity(DiscoverInfo.Identity("client", "Etesian Messaging", "phone"))
            SmackConfiguration.setDefaultReplyTimeout(REPLY.toInt())
        }
    }

    private lateinit var events: Driver.Events
    private var con: Connection? = null
    private var omemo: OmemoManager? = null
    private var device = 0
    private var made = 0L
    private val self: BareJid = JidCreate.bareFrom(account.address)
    private val me get() = OmemoDevice(self, device)
    /** Whether the server's own numbers on messages can be believed: it says that it takes away made-up ones. */
    @Volatile private var numbers = false
    private val listed = ConcurrentHashMap<BareJid, Long>()
    /** Devices that wait for a first answer, that a session is to be made anew with, and when that was last done. */
    private val owed = LinkedHashSet<OmemoDevice>()
    private val broken = LinkedHashSet<OmemoDevice>()
    private val mended = HashMap<OmemoDevice, Long>()

    override fun listen(events: Driver.Events) { this.events = events; keys.told[account.address] = events::keys }

    // ---- the connection ----

    /** The library's connection, but messages come here and nowhere else. */
    private inner class Connection(c: XMPPTCPConnectionConfiguration) : XMPPTCPConnection(c) {
        override fun invokeStanzaCollectorsAndNotifyRecvListeners(packet: Stanza) {
            if (packet is Message && !libraryOwn(packet)) { runCatching { came(packet) }; return }
            super.invokeStanzaCollectorsAndNotifyRecvListeners(packet)
        }
    }

    /** What the library asked for itself: pages of the archive, and news of key lists. Only from where they may come. */
    private fun libraryOwn(m: Message): Boolean =
        (MamElements.MamResultExtension.from(m) != null && fromSelf(m)) || (EventElement.from(m) != null && m.type != Message.Type.error)

    private fun fromSelf(m: Message) = m.from == null || (m.from.asBareJid() == self && m.from.resourceOrNull == null)

    private fun make(): Connection {
        val b = XMPPTCPConnectionConfiguration.builder()
            .setXmppDomain(self.domain.toString()).setUsernameAndPassword(self.localpartOrNull?.toString() ?: throw SignInFailed(Trouble.OTHER, "no user in the address"), account.password)
            .setResource(account.resource.ifEmpty { "etesian" })
            // never a word, nor the password, before the connection is encrypted and the server's certificate is checked
            .setSecurityMode(ConnectionConfiguration.SecurityMode.required)
        // the library heeds a port only beside a server
        if (account.server.isNotEmpty() || account.port > 0) b.setHost(account.server.ifEmpty { account.domain })
        if (account.port > 0) b.setPort(account.port)
        if (trusted != null) b.setCustomX509TrustManager(trusted)
        if (account.proof) b.addEnabledSaslMechanism("SCRAM-SHA-1")
        val c = Connection(b.build())
        c.replyTimeout = REPLY
        // what was not taken by the server is sent again from the database, after a look into the archive
        c.addStanzaDroppedListener { }
        c.addStanzaAcknowledgedListener { s -> if (s is Message) s.stanzaId?.let { events.taken(it) } }
        c.addConnectionListener(object : ConnectionListener { override fun connectionClosedOnError(e: Exception) = events.lost() })
        Roster.getInstanceFor(c).apply {
            subscriptionMode = Roster.SubscriptionMode.manual
            addRosterListener(object : AbstractRosterListener() {
                override fun entriesAdded(a: Collection<org.jxmpp.jid.Jid>) = names(this@apply, a)
                override fun entriesUpdated(a: Collection<org.jxmpp.jid.Jid>) = names(this@apply, a)
            })
            // whom the user wrote to first may see that the phone is there; anybody else's wish stays with the server
            addSubscribeListener { from, _ -> getEntry(from.asBareJid())?.takeIf { it.isSubscriptionPending || it.canSeeHisPresence() }?.let { SubscribeListener.SubscribeAnswer.Approve } }
        }
        val (id, since) = keys.ownDevice(account.address, OmemoManager::randomDeviceId, System.currentTimeMillis())
        device = id; made = since
        omemo = OmemoManager.getInstanceFor(c, id).apply {
            setTrustCallback(object : OmemoTrustCallback {
                override fun getTrust(d: OmemoDevice, f: OmemoFingerprint): TrustState = keys.state(me, d, f)
                override fun setTrust(d: OmemoDevice, f: OmemoFingerprint, s: TrustState) = keys.level(me, d, f, if (s == TrustState.trusted) Trust.TRUSTED else Trust.REFUSED)
            })
        }
        return c
    }

    private fun names(r: Roster, a: Collection<org.jxmpp.jid.Jid>) = a.forEach { j -> r.getEntry(j.asBareJid())?.let { events.named(j.asBareJid().toString(), it.name.orEmpty()) } }

    override fun connect(): Boolean {
        val c = con ?: make().also { con = it }
        try {
            if (c.isConnected || c.isDisconnectedButSmResumptionPossible) c.instantShutdown()
            c.connect()
            if (!c.isSecureConnection) throw SignInFailed(Trouble.NOT_SECURE, "no TLS")
            c.login()
        } catch (e: Exception) {
            throw told(e)
        }
        if (!account.proof && c.usedSaslMechansism?.startsWith("SCRAM") == true) events.proved()
        return c.streamWasResumed()
    }

    /** The library's many errors as the few the user can do something about. */
    private fun told(e: Exception): Exception {
        val all = generateSequence<Throwable>(e) { it.cause }.take(8).toList()
        fun has(t: (Throwable) -> Boolean) = all.any(t)
        return when {
            e is SignInFailed -> e
            e is SASLErrorException && e.saslFailure.saslError.toString().replace('_', '-') in setOf("not-authorized", "account-disabled", "credentials-expired", "malformed-request") ->
                SignInFailed(Trouble.PASSWORD, e.message.orEmpty())
            has { it is SmackException.SmackSaslException } -> SignInFailed(if (account.proof) Trouble.NOT_SECURE else Trouble.OTHER, e.message.orEmpty())
            has { it is SmackException.SecurityRequiredException || it is SmackException.SecurityNotPossibleException } -> SignInFailed(Trouble.NOT_SECURE, e.message.orEmpty())
            has { it is CertificateException || it is javax.net.ssl.SSLPeerUnverifiedException || it is javax.net.ssl.SSLHandshakeException } ->
                SignInFailed(Trouble.CERTIFICATE, e.message.orEmpty())
            e is SmackException.EndpointConnectionException && e.connectionExceptions.isEmpty() -> SignInFailed(Trouble.NO_SERVER, e.message.orEmpty())
            all.any { it is java.net.UnknownHostException } -> SignInFailed(Trouble.NO_SERVER, e.message.orEmpty())
            else -> gone(e)
        }
    }

    private fun gone(e: Exception): IOException {
        if (e is InterruptedException) Thread.currentThread().interrupt()
        return if (e is IOException && e !is SSLException) e else IOException(e.toString(), e)
    }

    /** For everything asked of the server: what is about the connection becomes an IOException. */
    private inline fun <T> net(f: () -> T): T = try { f() } catch (e: CantSend) { throw e } catch (e: Exception) { throw gone(e) }

    override fun ready() = net {
        val c = con!!
        val disco = ServiceDiscoveryManager.getInstanceFor(c)
        numbers = runCatching { disco.supportsFeature(self, "urn:xmpp:sid:0") }.getOrDefault(false)
        val carbons = CarbonManager.getInstanceFor(c)
        if (runCatching { carbons.isSupportedByServer }.getOrDefault(false)) carbons.enableCarbons()
        listed.clear()
        // a server without a place for keys still carries plain messages
        try { publish() } catch (e: XMPPException.XMPPErrorException) { } catch (e: org.jivesoftware.smackx.pubsub.PubSubException) { }
    }

    /** The phone's keys, where everybody may fetch them: somebody who is no contact yet could not write encrypted otherwise. */
    private fun publish() {
        val o = omemo!!
        o.initialize()
        val p = PubSubManager.getInstanceFor(con!!, self)
        for (n in listOf(LISTS, me.bundleNodeName)) runCatching {
            val node = p.getLeafNode(n)
            val now = node.nodeConfiguration
            if (now.accessModel != AccessModel.open) node.sendConfigurationForm(now.fillableForm.apply { accessModel = AccessModel.open })
        }
    }

    override val up get() = con?.let { it.isConnected && it.isAuthenticated && !it.isDisconnectedButSmResumptionPossible } == true
    override fun check() = up && runCatching { PingManager.getInstanceFor(con!!).pingMyServer(false, 10_000) }.getOrDefault(false)
    override fun active(on: Boolean) = net { con?.takeIf { up && ClientStateIndicationManager.isSupported(it) }?.let { if (on) ClientStateIndicationManager.active(it) else ClientStateIndicationManager.inactive(it) }; Unit }
    override fun close(keep: Boolean) { con?.let { if (keep) it.instantShutdown() else if (up) it.disconnect() else it.instantShutdown() } }

    // ---- what comes ----

    /** On the library's reading thread, in the server's order. */
    private fun came(m: Message) {
        val copy = CarbonExtension.from(m)
        when {
            // a copy counts only from the user's own account: anybody else could put words into a contact's mouth
            copy != null -> if (fromSelf(m)) copy.forwarded.let { f -> incoming(f.forwardedStanza, f.delayInformation?.stamp, "")?.let(events::arrived) }
            MamElements.MamResultExtension.from(m) != null -> {}
            else -> incoming(m, DelayInformation.from(m)?.stamp, number(m))?.let(events::arrived)
        }
    }

    private fun number(m: Message): String =
        if (!numbers) "" else m.extensions.filterIsInstance<StanzaIdElement>().firstOrNull { it.by == self.toString() }?.id.orEmpty()

    private fun incoming(m: Message, stamp: Date?, aid: String): Incoming? {
        val from = m.from?.asBareJid() ?: self
        val out = from == self && m.type != Message.Type.error
        val peer = ((if (out) m.to?.asBareJid() else from) ?: self).toString()
        val now = System.currentTimeMillis()
        val time = stamp?.time?.coerceAtMost(now) ?: now
        val mid = m.stanzaId ?: OriginIdElement.getOriginId(m)?.id.orEmpty()
        fun about(what: Incoming.What, id: String, note: String = "") = Incoming(what, peer, out, mid, aid, time, about = id, note = note)
        if (m.type == Message.Type.error) return about(Incoming.What.ERROR, mid, m.error?.let { it.descriptiveText ?: it.condition?.toString() }.orEmpty())
        if (m.type != Message.Type.chat && m.type != Message.Type.normal) return if (aid.isEmpty()) null else about(Incoming.What.NOTHING, "")
        ChatMarkersElements.DisplayedExtension.from(m)?.let { return about(Incoming.What.READ, it.id) }
        DeliveryReceipt.from(m)?.let { return about(Incoming.What.DELIVERED, it.id) }
        ChatMarkersElements.ReceivedExtension.from(m)?.let { return about(Incoming.What.DELIVERED, it.id) }
        val closed = m.getExtensionElement(OmemoElement.NAME_ENCRYPTED, OmemoConstants.OMEMO_NAMESPACE_V_AXOLOTL) as? OmemoElement
        val text = m.body
        if (closed == null && text.isNullOrEmpty()) return if (aid.isEmpty()) null else about(Incoming.What.NOTHING, "")
        return Incoming(Incoming.What.MESSAGE, peer, out, mid, aid, time, asksReceipt = DeliveryReceiptRequest.from(m) != null && mid.isNotEmpty()) {
            if (closed == null) Body.Text(text, false) else open(from, closed, time)
        }
    }

    /** Decrypts, once. What goes wrong is said, never thrown. */
    private fun open(from: BareJid, e: OmemoElement, time: Long): Body {
        val ours = e.header.keys.filter { it.id == device }
        if (ours.isEmpty()) return if (time < made) Body.TooOld else if (e.isMessageElement) Body.None(Why.NOT_FOR_US) else Body.Upkeep
        val sender = OmemoDevice(from, e.header.sid)
        if (!sane(ours)) return Body.None(Why.UNREADABLE)
        return try {
            val r = omemo!!.decrypt(from, e)
            if (ours.any { it.isPreKey }) owed += sender
            r.body?.let { Body.Text(it, true) } ?: Body.Upkeep
        } catch (x: NoRawSessionException) {
            broken += sender
            if (e.isMessageElement) Body.None(Why.UNREADABLE) else Body.Upkeep
        } catch (x: Exception) {
            if (e.isMessageElement) Body.None(Why.UNREADABLE) else Body.Upkeep
        }
    }

    override fun confirm(i: Incoming) = net {
        con!!.sendStanza(con!!.stanzaFactory.buildMessageStanza().to(JidCreate.bareFrom(i.peer)).ofType(Message.Type.chat).addExtension(DeliveryReceipt(i.mid)).build())
    }

    override fun rest(known: (String) -> Boolean) = net {
        val o = omemo!!
        val now = System.currentTimeMillis()
        // an answer tells that the phone is there: strangers get none
        fun ours(d: OmemoDevice) = d.jid == self || known(d.jid.toString())
        broken.toList().also { broken.clear() }.filter { ours(it) && now - (mended[it] ?: 0) > HOUR }.forEach { d ->
            mended[d] = now
            quietly { o.rebuildSessionWith(d); o.sendRatchetUpdateMessage(d); owed -= d }
        }
        owed.toList().filter(::ours).forEach { d -> owed -= d; quietly { o.sendRatchetUpdateMessage(d) } }
        if (keys.preKeys(me) < OmemoConstants.PRE_KEY_COUNT_PER_BUNDLE) quietly { publish() }
    }

    /** One device's trouble is nobody else's; only a connection that is gone is told. */
    private fun quietly(f: () -> Unit) {
        try { f() } catch (e: SmackException.NotConnectedException) { throw e } catch (e: InterruptedException) { throw e } catch (e: Exception) { }
    }

    override fun history(from: Mark?, each: (List<Incoming>) -> Unit): Boolean = net {
        val m = MamManager.getInstanceFor(con!!)
        if (!m.isSupported) return@net false
        if (from == null) {
            val oldest = System.currentTimeMillis() - FIRST_DAYS * 24 * HOUR
            val pages = ArrayDeque<List<Incoming>>()
            val q = m.queryArchive(MamManager.MamQueryArgs.builder().setResultPageSizeTo(PAGE).queryLastPage().build())
            while (true) {
                val page = page(q)
                pages.addFirst(page.filter { it.time >= oldest })
                if (q.isComplete || q.page.forwarded.isEmpty() || pages.sumOf { it.size } >= FIRST || page.any { it.time < oldest }) break
                q.pagePrevious(PAGE)
            }
            pages.forEach(each)
            return@net true
        }
        fun ask(byNumber: Boolean) {
            val a = MamManager.MamQueryArgs.builder().setResultPageSizeTo(PAGE)
            if (byNumber) a.afterUid(from.aid) else a.limitResultsSince(Date(from.time - 10 * 60_000))
            val q = m.queryArchive(a.build())
            while (true) {
                each(page(q))
                if (q.isComplete || q.page.forwarded.isEmpty()) break
                q.pageNext(PAGE)
            }
        }
        try {
            ask(from.aid.isNotEmpty())
        } catch (e: XMPPException.XMPPErrorException) {
            // the archive has thrown that message away: by the time, then
            if (from.aid.isEmpty() || e.stanzaError.condition != StanzaError.Condition.item_not_found) throw e
            ask(false)
        }
        true
    }

    private fun page(q: MamManager.MamQuery): List<Incoming> = q.page.mamResultExtensions.mapNotNull { r ->
        val f: Forwarded<Message> = r.forwarded
        runCatching { incoming(f.forwardedStanza, f.delayInformation?.stamp, r.id) }.getOrNull()
    }

    // ---- what goes ----

    override fun send(m: Msg) = net {
        val c = con!!
        val to = JidCreate.bareFrom(m.peer)
        val b: MessageBuilder = StanzaBuilder.buildMessage(m.mid).ofType(Message.Type.chat).to(to)
        b.addExtension(OriginIdElement(m.mid))
        b.addExtension(ChatMarkersElements.MarkableExtension.INSTANCE)
        DeliveryReceiptRequest.addTo(b)
        val s = if (m.encrypted) encrypted(m.text, to, b) else b.setBody(m.text).build()
        c.sendStanza(s)
        if (!c.isSmEnabled) events.taken(m.mid)
    }

    /**
     * Encrypts for every device of the contact and of the user that can be written for. Refuses when none of the
     * contact's is among them: the library would hand out a message that nobody can read.
     */
    private fun encrypted(text: String, to: BareJid, b: MessageBuilder): Message {
        val o = omemo!!
        refresh(to); refresh(self)
        val devices = (o.getDevicesOf(to) + o.getDevicesOf(self)).filter { it != me }
        // one device whose keys can't be had would stop the whole message in the library: such are left out
        val out = devices.filter { d -> !keys.containsRawSession(me, d) && !reachable(d) }.toSet()
        val sent = try {
            keys.without.set(out)
            o.encrypt(to, text)
        } catch (e: org.jivesoftware.smackx.omemo.exceptions.UndecidedOmemoIdentityException) {
            throw CantSend(Why.NO_DEVICE)
        } catch (e: org.jivesoftware.smackx.omemo.exceptions.CryptoFailedException) {
            throw CantSend(Why.NO_DEVICE, e.message.orEmpty())
        } finally {
            keys.without.remove()
        }
        val theirs = sent.intendedDevices.filter { it.jid == to && it != me }
        if (theirs.none { it !in sent.skippedDevices })
            throw CantSend(if (theirs.any { sent.skippedDevices[it] is org.jivesoftware.smackx.omemo.exceptions.UntrustedOmemoIdentityException }) Why.NOT_TRUSTED else Why.NO_DEVICE)
        return sent.buildMessage(b, to)
    }

    private fun reachable(d: OmemoDevice): Boolean = try { omemo!!.getFingerprint(d) != null } catch (e: SmackException.NotConnectedException) { throw e } catch (e: InterruptedException) { throw e } catch (e: Exception) { false }

    /** The library only ever uses the list it has: without asking first it would have none for somebody new. */
    private fun refresh(who: BareJid) {
        val now = System.currentTimeMillis()
        if (now - (listed[who] ?: 0) < LIST_GOOD) return
        try { omemo!!.requestDeviceListUpdateFor(who); listed[who] = now }
        catch (e: XMPPException.XMPPErrorException) { }
        catch (e: org.jivesoftware.smackx.pubsub.PubSubException) { }
        catch (e: SmackException.NoResponseException) { }
    }

    override fun encrypts(peer: String): Boolean? = net {
        val who = JidCreate.bareFrom(peer)
        try { omemo!!.contactSupportsOmemo(who).also { listed[who] = System.currentTimeMillis() } }
        catch (e: XMPPException.XMPPErrorException) { if (e.stanzaError.condition == StanzaError.Condition.item_not_found) false else null }
        catch (e: org.jivesoftware.smackx.pubsub.PubSubException) { null }
        catch (e: SmackException.NoResponseException) { null }
    }

    override fun greet(peer: String) = net {
        val who = JidCreate.bareFrom(peer)
        val r = Roster.getInstanceFor(con!!)
        if (who != self && up && r.getEntry(who)?.canSeeHisPresence() != true) quietly { r.createItemAndRequestSubscription(who, null, null) }
    }

    // ---- keys ----

    override fun devices(peer: String?): List<Device> {
        val who = peer?.let { JidCreate.bareFrom(it) } ?: self
        if (con == null) con = make()
        val list = keys.loadCachedDeviceList(me, who)
        val others = (list.activeDevices + list.inactiveDevices).filter { who != self || it != device }.sorted().mapNotNull { id ->
            val d = OmemoDevice(who, id)
            val f = runCatching { keys.getFingerprint(me, d) }.getOrNull() ?: if (up && list.isActive(id)) runCatching { omemo!!.getFingerprint(d) }.getOrNull() else null
            f?.let { Device(who.toString(), id, it.toString(), keys.level(me, d, it), list.isActive(id)) }
        }
        val mine = if (peer != null) null else runCatching { keys.getFingerprint(me) }.getOrNull()?.let { Device(who.toString(), device, it.toString(), Trust.VERIFIED, true, own = true) }
        return listOfNotNull(mine) + others
    }

    override fun trust(d: Device, level: Trust) = keys.level(me, OmemoDevice(JidCreate.bareFrom(d.peer), d.id), OmemoFingerprint(d.fingerprint), level)
    override fun forgetOthers() = net { omemo!!.purgeDeviceList() }
}
