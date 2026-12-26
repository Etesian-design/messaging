// SPDX-License-Identifier: AGPL-3.0-only
package com.bompotis.etesian.messaging.ai

import android.content.Context
import android.content.Intent
import android.net.Uri
import java.lang.Character.UnicodeScript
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

    /**
     * What makes an address look like a trap: it begins with the [name] of another site; letters of another alphabet that look like
     * Latin ones; a number and no name; a number of the user's own network.
     */
    data class Reason(val why: Why, val name: String = "")
    enum class Why { PRETENDS, LETTERS, NUMBER, HOME }

    /** What looks wrong with a [whole] address, from the address alone: nothing is asked of any service. None does not mean that it is safe. */
    fun suspect(whole: String): List<Reason> {
        val out = ArrayList<Reason>()
        val authority = AUTHORITY.find(whole)?.groupValues?.get(1).orEmpty()
        val user = authority.substringBeforeLast('@', "")
        val host = authority.substringAfterLast('@').replace(PORT, "").removeSuffix(".").lowercase()
        if (user.isNotEmpty()) out += Reason(Why.PRETENDS, user.split(CUT)[0].ifEmpty { user }.take(80))
        if (host.startsWith("[")) return out + Reason(if (NEAR.containsMatchIn(host)) Why.HOME else Why.NUMBER)
        number(host)?.let { return out + Reason(if (own(it)) Why.HOME else Why.NUMBER) }
        val labels = host.split('.')
        if (user.isEmpty()) {
            // "www.bank.com.login.example": the end of a name in the middle of another
            fun co(i: Int) = labels[i] == "co" && labels.getOrNull(i + 1)?.length == 2 && i < labels.size - 3
            val i = labels.indices.firstOrNull { it > 0 && (co(it) || labels[it] in ENDS && it < labels.size - 2) }
            if (i != null) out += Reason(Why.PRETENDS, labels.take(if (co(i)) i + 2 else i + 1).joinToString(".").take(80))
        }
        val atHome = HOME.matches(labels.last())
        if (labels.any { it.startsWith("xn--") && passesForAnother(IDN.toUnicode(it, IDN.ALLOW_UNASSIGNED), atHome) }) out += Reason(Why.LETTERS)
        return out
    }

    private val AUTHORITY = Regex("^https?://([^/?#]*)")
    private val CUT = Regex("[:@]|%2f|%5c|%40", RegexOption.IGNORE_CASE)
    private val NEAR = Regex("^\\[(::1\\]|f[cd][\\da-f]{2}:|fe[89ab][\\da-f]:)")
    private val ENDS = setOf("com", "org", "net", "gov", "edu")
    /** where words of these alphabets are at home, a word that happens to have only such letters is a word */
    private val HOME = Regex("xn--.*|gr|cy|bg|ua")
    /** letters of other alphabets that nobody tells from Latin ones */
    private const val ALIKE = "асԁеһіјӏорԛѕԝхуѵαικνορυω"
    private val ALPHABETS = setOf(UnicodeScript.LATIN, UnicodeScript.CYRILLIC, UnicodeScript.GREEK, UnicodeScript.ARMENIAN, UnicodeScript.CHEROKEE)

    private fun passesForAnother(label: String, atHome: Boolean): Boolean {
        val letters = label.codePoints().toArray().filter { Character.isLetter(it) }
        val found = letters.map { UnicodeScript.of(it) }.filter { it in ALPHABETS }.toSet()
        return found.size > 1 || !atHome && found.isNotEmpty() && UnicodeScript.LATIN !in found && letters.all { it < 0x10000 && it.toChar() in ALIKE }
    }

    /** The four parts of a number that stands for an address, in any of the ways that browsers read one; null when [host] is a name. */
    private fun number(host: String): List<Int>? {
        val parts = host.split('.')
        if (parts.size > 4 || !Regex("\\d+|0x[\\da-f]*").matches(parts.last())) return null
        val v = parts.map { p ->
            when {
                p == "0x" -> 0L
                p.startsWith("0x") -> p.drop(2).toLongOrNull(16)
                p.length > 1 && p.startsWith("0") -> p.toLongOrNull(8)
                else -> p.toLongOrNull()
            }?.takeIf { it >= 0 } ?: return null
        }
        if (v.dropLast(1).any { it > 255 } || v.last() >= 1L shl (8 * (5 - v.size))) return null
        return v.dropLast(1).map { it.toInt() } + (4 - v.size downTo 0).map { (v.last() shr (8 * it) and 255).toInt() }
    }
    private fun own(n: List<Int>) = n[0].let { a -> a == 10 || a == 127 || a == 192 && n[1] == 168 || a == 172 && n[1] in 16..31 || a == 169 && n[1] == 254 || a == 100 && n[1] in 64..127 }

    private fun ascii(s: String) = buildString {
        for (b in s.toByteArray()) { val c = b.toInt() and 0xff; if (c <= 0x20 || c > 0x7e || c.toChar() in "\"<>`") append("%%%02X".format(c)) else append(c.toChar()) }
    }
}
