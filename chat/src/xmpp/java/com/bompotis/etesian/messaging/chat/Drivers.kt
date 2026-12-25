// SPDX-License-Identifier: AGPL-3.0-only
package com.bompotis.etesian.messaging.chat

import android.content.Context
import javax.net.ssl.HttpsURLConnection
import org.jivesoftware.smack.SmackConfiguration
import org.jivesoftware.smack.android.AndroidSmackInitializer
import org.jxmpp.jid.impl.JidCreate

/** The protocols this build speaks: XMPP. */
object Drivers {
    const val AVAILABLE = true
    @Volatile private var keys: OmemoKeys? = null

    private fun keys(ctx: Context, vault: Vault): OmemoKeys = keys ?: synchronized(this) {
        keys ?: OmemoKeys(AndroidSql(ctx, "etesian_chat_keys.db", OmemoKeys.MAKE), vault).also { k ->
            // Android's own check of the server's name: the library's would also take a name the certificate only has as its title
            AndroidSmackInitializer.initialize(ctx)
            SmackConfiguration.getVersion()
            SmackConfiguration.setDefaultHostnameVerifier(HttpsURLConnection.getDefaultHostnameVerifier())
            XmppDriver.setUp(k)
            keys = k
        }
    }

    /** Never on the main thread. */
    fun of(ctx: Context, vault: Vault): (Account) -> Driver = { XmppDriver(it, keys(ctx, vault)) }

    fun forget(ctx: Context, vault: Vault, address: String) = keys(ctx, vault).forget(address)

    /** The address as it is written everywhere, or null when it is none. */
    fun valid(address: String): String? = runCatching { JidCreate.entityBareFrom(address.trim().removePrefix("xmpp:")).toString() }.getOrNull()
}
