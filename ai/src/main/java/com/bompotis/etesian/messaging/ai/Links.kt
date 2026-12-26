// SPDX-License-Identifier: AGPL-3.0-only
package com.bompotis.etesian.messaging.ai

import android.content.Context
import android.content.Intent
import android.net.Uri
import java.net.IDN

/**
 * The web addresses in messages. Who wrote one makes no difference, a person or an agent: it opens only after a question that says
 * where it leads. The app shows that question for [intent]; nothing that comes from a message goes to the browser another way.
 */
object Links {
    private const val ASK = "com.bompotis.etesian.messaging.action.ASK_LINK"
    private val WEB = Regex("^(https?)://([^/?#]*)(.*)$", setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL))
    private val PORT = Regex(":(\\d{0,5})$")

    /** Asks about [address], and opens it when the user says so. */
    fun intent(ctx: Context, address: String): Intent = Intent(ASK, Uri.parse(address)).setPackage(ctx.packageName)

    /**
     * [address] as the browser gets it, in plain ASCII, so that no letter can pass for another; null when it is none of the web.
     * What this gives is both what the question shows and what is opened.
     */
    fun whole(address: String): String? {
        // as browsers do: \ stands for /, and tabs and line breaks are not there
        val m = WEB.find(address.trim().filter { it != '\t' && it != '\n' && it != '\r' }.let { a -> a.substringBefore('?').substringBefore('#').let { it.replace('\\', '/') + a.substring(it.length) } }) ?: return null
        val (scheme, authority, rest) = m.destructured
        val user = authority.substringBeforeLast('@', "")
        val port = PORT.find(authority.substringAfterLast('@'))?.value.orEmpty()
        val host = runCatching { IDN.toASCII(authority.substringAfterLast('@').removeSuffix(port), IDN.ALLOW_UNASSIGNED) }.getOrNull()?.lowercase()
        if (host.isNullOrEmpty() || host.any { it <= ' ' || it > '~' || it in "%<>\"\\^`{|}" }) return null
        return scheme.lowercase() + "://" + (if ('@' in authority) ascii(user) + "@" else "") + host + port.takeIf { it.length > 1 }.orEmpty() + ascii(rest)
    }

    /** The site that a [whole] address leads to, whatever is written before it. */
    fun site(whole: String): String = whole.substringAfter("://").substringBefore('/').substringBefore('?').substringBefore('#').substringAfterLast('@')

    private fun ascii(s: String) = buildString {
        for (b in s.toByteArray()) { val c = b.toInt() and 0xff; if (c <= 0x20 || c > 0x7e || c.toChar() in "\"<>`") append("%%%02X".format(c)) else append(c.toChar()) }
    }
}
