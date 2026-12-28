// SPDX-License-Identifier: AGPL-3.0-only
package com.bompotis.etesian.messaging.spam

import com.bompotis.etesian.messaging.ai.Links
import java.text.Normalizer

/**
 * Whether the words of a text from a stranger are those of a scam. Rules, not a model: each says why, and they were written so that
 * what a bank, a courier or a shop really sends stays out. One sign alone never hides a text. English and Greek so far; a text in
 * another language is hidden only for where its link leads, or because it is like one the user marked.
 */
object SpamText {
    /** Why it is taken for spam. */
    enum class Why { SITE, LINK, WORDS, FAMILY, LIKE_MARKED }

    /** What the texts of a scam are about. */
    private enum class About(vararg words: String) {
        PARCEL("parcel", "package", "delivery", "shipment", "courier", "customs", "redeliver\\p{L}*", "δεμα\\p{L}*", "αποστολη\\p{L}*", "παραδοσ\\p{L}*", "τελωνει\\p{L}*", "κουριερ"),
        MONEY("bank\\p{L}*", "account", "card", "paypal", "refund", "tax", "hmrc", "irs", "invoice", "λογαριασμ\\p{L}*", "καρτα\\p{L}*", "τραπεζ\\p{L}*", "επιστροφη φορου", "ααδε", "εφορια\\p{L}*", "φορο\\p{L}*", "επιδομα\\p{L}*", "gov ?gr"),
        TROUBLE("suspend\\p{L}*", "locked", "blocked", "restricted", "on hold", "unpaid", "overdue", "unusual", "unauthori[sz]ed", "expire\\p{L}*", "fail\\p{L}*", "final notice", "penalt\\p{L}*", "fine", "toll\\p{L}*", "αναστολ\\p{L}*", "ανασταλ\\p{L}*", "μπλοκ\\p{L}*", "κλειδω\\p{L}*", "δεσμευ\\p{L}*", "απετυχ\\p{L}*", "αποτυχ\\p{L}*", "εκκρεμ\\p{L}*", "ληξει", "ληγει", "προστιμ\\p{L}*", "διοδι\\p{L}*", "υποπτ\\p{L}*", "κρατει\\p{L}*"),
        DEMAND("verify", "confirm", "update your", "pay (?:a|the|now|your)\\p{L}*", "click", "tap (?:here|the|below)", "act now", "within \\d+ ?h\\p{L}*", "immediately", "avoid", "claim", "επιβεβαι\\p{L}*", "επαληθευ\\p{L}*", "ενημερωσ\\p{L}* τα στοιχεια", "πληρωσ\\p{L}*", "πατηστε", "κλικ", "αμεσα", "εντος \\d+ ?ωρ\\p{L}*", "διεκδικ\\p{L}*"),
        PRIZE("you(?:'ve| have)? (?:been selected|won)", "winner", "prizes?", "(?:been|are) awarded", "you won", "guaranteed (?:cash|award|gift)", "gift ?card", "lottery", "reward", "κερδισ\\p{L}*", "νικητ\\p{L}*", "κληρωσ\\p{L}*", "δωροκαρτ\\p{L}*", "λοταρι\\p{L}*"),
        GAMBLING("casino", "free ?spins?", "betting", "jackpot", "slots?", "καζινο", "φρουτακια", "στοιχημ\\p{L}*", "δωρεαν περιστροφ\\p{L}*"),
        RICHES("crypto\\p{L}*", "bitcoin", "btc", "usdt", "invest\\p{L}*", "guaranteed (?:profit|return)s?", "trading", "επενδυ\\p{L}*", "κρυπτο\\p{L}*", "εγγυημεν\\p{L}* κερδ\\p{L}*"),
        LOAN("loans?", "pre-?approved", "credit offer", "δανει\\p{L}*"),
        JOB("part[- ]time", "work from home", "earn (?:up to )?[$£€]?\\d+", "daily (?:pay|salary|income)", "remote job", "εργασια απο το σπιτι", "κερδιστε \\d+", "ημερησι\\p{L}* (?:αμοιβη|εισοδημα)");
        val any = Regex("(?<![\\p{L}\\p{N}])(?:" + words.joinToString("|") + ")(?![\\p{L}\\p{N}])")
    }

    private val LINK = Regex("(?i)\\b(?:https?://[^\\s<>\"]+|(?:[a-z0-9-]{1,63}\\.){1,8}[a-z]{2,24}(?:/[^\\s<>\"]*)?)")
    /** Longer than any text of a scam; the rest is not looked at. */
    private const val MOST = 2000
    private val CODE = Regex("(?<!\\d)\\d{4,8}(?!\\d)")
    private val CODE_WORDS = Regex("\\b(?:code|otp|one[- ]time|passcode|password|pin|2fa|tan)\\b|κωδικ\\p{L}*|συνθηματικ\\p{L}*")
    private val CHAT = Regex("\\b(?:whats ?app|telegram|viber|wa\\.me|t\\.me)\\b")
    private val TO_ANSWER = Regex("\\b(?:call|ring|text|txt|sms|send|reply)\\b.{0,60}?\\d{4,}|(?<!\\p{L})(?:καλεσ\\p{L}*|στειλ\\p{L}*).{0,60}?\\d{4,}")
    private val PARENT = Regex("\\b(?:mum|mom|mommy|dad|daddy)\\b|(?<!\\p{L})(?:μαμα|μανα|μπαμπα|πατερα)(?!\\p{L})")
    private val NEW_NUMBER = Regex("new (?:phone |mobile )?number|(?:lost|broke\\p{L}*|dropped|smashed) my (?:phone|mobile)|my phone (?:broke|is broken|fell)|(?:νεο|καινουρ\\p{L}*|αλλαξα)\\W+(?:\\p{L}+\\W+){0,2}(?:αριθμο\\p{L}*|νουμερο|κινητο)|(?:χαλασε|εσπασε|εχασα)\\W+(?:\\p{L}+\\W+){0,2}(?:κινητο|τηλεφωνο)")

    /** Those that hide where a link leads. */
    private val SHORT = setOf("bit.ly", "tinyurl.com", "cutt.ly", "t.ly", "is.gd", "v.gd", "goo.su", "rb.gy", "shorturl.at", "tiny.cc", "ow.ly", "s.id", "rebrand.ly", "u.to", "clck.ru", "qr.ae", "t.co", "lnk.ink", "urlz.fr", "shorter.me", "n9.cl")
    /** The endings that such sites are mostly bought under, as they cost next to nothing. */
    private val CHEAP = setOf("top", "xyz", "icu", "click", "cfd", "sbs", "cyou", "vip", "buzz", "rest", "quest", "monster", "bond", "lol", "win", "loan", "work", "live", "support", "help", "world", "today", "cam", "beauty", "hair", "skin", "mom", "autos", "boats", "homes", "yachts", "gdn", "bid", "ltd", "wiki", "pics", "ink", "life", "store", "shop", "online", "site", "info", "cc", "tk", "ml", "ga", "cf", "gq", "su", "ru", "cn", "pw", "ws")
    private val FILES = setOf("pdf", "jpg", "png", "txt", "doc", "docx", "apk", "zip", "html", "htm", "mp4", "mp3")

    /** Lower case, without accents, and with the signs that only look like letters put back. */
    fun plain(text: String): String = Normalizer.normalize(text, Normalizer.Form.NFKD).filter { Character.getType(it) != Character.NON_SPACING_MARK.toInt() && it != '\u200b' && it != '\u200c' && it != '\u200d' && it != '\ufeff' }
        .lowercase().replace('ς', 'σ').replace('’', '\'')

    /** The patterns are written with the same letters as [plain] gives. */
    private fun has(r: Regex, plain: String) = r.containsMatchIn(plain)

    /** The sites that the text links to. */
    fun sites(text: String): List<String> = LINK.findAll(text.take(MOST)).map { it.value.trimEnd('.', ',', ')', '!', ';', ':') }
        .filter { l -> l.startsWith("http", true) || l.substringBefore('/').substringAfterLast('.').lowercase().let { it !in FILES && it.length >= 2 } }
        .mapNotNull { l -> Links.whole(if (l.startsWith("http", true)) l else "http://$l")?.let { Links.site(it) to Links.suspect(it).isNotEmpty() } }
        .map { it.first.substringBefore(':') }.filter { it.isNotEmpty() }.distinct().toList()

    private fun odd(text: String): Boolean = LINK.findAll(text).any { m ->
        val whole = Links.whole(m.value.let { if (it.startsWith("http", true)) it else "http://$it" }) ?: return@any false
        val site = Links.site(whole).substringBefore(':').removePrefix("www.")
        site in SHORT || site.substringAfterLast('.') in CHEAP || Links.suspect(whole).isNotEmpty()
    }

    /** A real phone number, as a person's: not a name, and not one of the short ones of services. */
    fun number(sender: String): Boolean = sender.count { it.isDigit() } >= 9 && sender.none { it.isLetter() }

    /** [listed]: a site of the text is on a list of harmful ones. null: nothing says that it is spam. */
    fun judge(sender: String, whole: String, listed: Boolean): Why? {
        if (listed) return Why.SITE
        val text = whole.take(MOST)
        val t = plain(text)
        // the signs of a site are not the words of the text
        val said = plain(LINK.replace(text, " "))
        val links = sites(text)
        val number = number(sender)
        val about = About.entries.filter { has(it.any, said) }
        if (number && has(PARENT, said) && has(NEW_NUMBER, said)) return Why.FAMILY
        if (links.isEmpty()) {
            // a way to be written back to stands in for the link
            // so does a number to call, for a prize
            if (number && About.PRIZE in about && has(TO_ANSWER, said)) return Why.WORDS
            return if (number && has(CHAT, t) && about.any { it == About.JOB || it == About.RICHES || it == About.GAMBLING || it == About.LOAN }) Why.WORDS else null
        }
        val odd = odd(text)
        // a code to sign in with is wanted, whatever stands around it
        if (!odd && has(CODE_WORDS, said) && CODE.containsMatchIn(said)) return null
        if (odd && (about.size >= 2 || number && about.isNotEmpty())) return Why.LINK
        if (number && About.DEMAND in about && about.size >= 3) return Why.WORDS
        if (number && (About.GAMBLING in about || About.PRIZE in about && about.size >= 2)) return Why.WORDS
        return null
    }

    // ---- like one that the user marked ----

    private val WORD = Regex("[\\p{L}]{3,}")
    /** The words of a text, as numbers from which it can't be read again; names, amounts and links differ from one copy to the next and are left out. */
    fun print(text: String): Set<Int> = WORD.findAll(plain(LINK.replace(text.take(MOST), " "))).map { it.value.hashCode() }.toSet()

    /** The same text sent again, also from another number and with small changes. Short ones say too little. */
    fun alike(a: Set<Int>, b: Set<Int>): Boolean = minOf(a.size, b.size) >= 6 && a.count { it in b } >= 0.7 * a.union(b).size

    // ---- whether a text is kept away ----

    /** What is known of who sent a text. [marked]: the user put them in Spam; [held]: this code did, for that reason. */
    class Sender(val address: String, val marked: Boolean = false, val held: Why? = null, val fine: Boolean = false, val on: Boolean = true)

    /**
     * Why the [text] of [from] goes to Spam; null: it arrives as any other. What costs time is asked only when it is needed:
     * [known] whether the user knows them (a contact, or someone they have written to), [earlier] whether there are earlier texts
     * from them, [listed] whether a site is on a list of harmful ones, [alike] whether it is like one that the user marked.
     */
    fun hold(from: Sender, text: String, known: () -> Boolean, earlier: () -> Boolean, listed: (List<String>) -> Boolean, alike: (Set<Int>) -> Boolean): Why? {
        if (from.fine) return null
        if (from.marked) return Why.LIKE_MARKED
        // anyone can write under a name such as a bank's: its real texts come out again, and so does a code from anyone
        from.held?.let { why -> return if (judge(from.address, text, false) == null && (!number(from.address) || code(text))) null else why }
        if (!from.on || known()) return null
        // for the same reason a scam under a name never takes the real texts under it away
        if (!number(from.address) && earlier()) return null
        judge(from.address, text, false)?.let { return it }
        if (alike(print(text))) return Why.LIKE_MARKED
        return if (sites(text).let { it.isNotEmpty() && listed(it) }) Why.SITE else null
    }

    /** Whether it gives a code to sign in or to pay with. */
    fun code(text: String): Boolean = plain(text).let { has(CODE_WORDS, it) && CODE.containsMatchIn(it) }
}
