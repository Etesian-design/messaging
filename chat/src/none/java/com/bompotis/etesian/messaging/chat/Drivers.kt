// SPDX-License-Identifier: AGPL-3.0-only
package com.bompotis.etesian.messaging.chat

import android.content.Context

/** A build without the XMPP library (the ROM's: Android.bp): no account can be added, and none is shown. */
object Drivers {
    const val AVAILABLE = false
    fun of(ctx: Context, vault: Vault): (Account) -> Driver = { error("no driver in this build") }
    fun forget(ctx: Context, vault: Vault, address: String) {}
    fun valid(address: String): String? = null
}
