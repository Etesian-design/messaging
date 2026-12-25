package com.bompotis.etesian.messaging.access

import org.json.JSONArray
import org.json.JSONObject

/** Why a message is asked about although the rule for it is to allow: none of these can be switched off. */
enum class Caution {
    /** The number costs more than others. */
    COSTS,
    /** A short number: a service, which may cost or begin something. */
    SHORT,
    /** A number of another country, not written with before. */
    ABROAD,
    /** The number's country can't be told. */
    COUNTRY,
    /** Found by a name that fits others too, or that has more than one number. */
    GUESSED,
    /** Not sure to be one person: others may read it as well. */
    SEVERAL,
    /** Messages were read in the chat, so what the model writes may come from them, or be what one of them told it to. */
    READ,
    /** The same for what else was read there that is not the user's own: a web page or a mail an MCP server gave, the phone. */
    OUTSIDE,
    /** Several were sent a short while ago. */
    MANY,
}

/**
 * Whom a message goes to, as Messaging found them: what the user is shown is what is sent to. [conversation]: its id in
 * Messaging, empty when there is none yet; [address]: the number or address; [network]: "SMS", "XMPP"; [kind]: which
 * kind of message it will be ([Capability.MESSAGES]).
 */
data class Recipient(val conversation: String, val name: String, val address: String, val network: String, val kind: Capability,
                     val cautions: Set<Caution> = emptySet())

/** Whom something names: one person, or nobody that can be written to, and [None.why] in words for the model or app. */
sealed interface Whom {
    data class One(val to: Recipient) : Whom
    data class None(val why: String) : Whom
}

/**
 * Messaging's own way of sending, in this process. Emergency numbers, group conversations and an encrypted chat whose
 * encryption is off are nobody ([Whom.None]) here, whatever the rules say. Never on the main thread.
 */
interface Outbox {
    /** Who is in the conversation [id]. */
    fun conversation(id: String): Whom
    /** Who a number, a chat's address or a contact's name is. */
    fun person(words: String): Whom
    /** Whether [to] is among each of [people] now. */
    fun within(to: Recipient, people: List<People>): Boolean
    /**
     * Sends [text] to [to], as if the user had written it, and marks it, for the user alone, as written by [by] (empty:
     * the assistant). Null when it is on its way, else why not.
     */
    fun send(to: Recipient, text: String, by: String = ""): String?
}

/** When a message may go without a question: the fixed rules, beside the user's. */
object Sending {
    const val MAX_TEXT = 4000
    /** This many in [SHORT_WHILE] go without a question, from all models and apps together. */
    const val FEW = 3
    const val SHORT_WHILE = 10 * 60_000L

    private val HIDDEN = Regex("[\\u0000-\\u0008\\u000B-\\u001F\\u007F-\\u009F\\u200B\\u200E\\u200F\\u202A-\\u202E\\u2060-\\u2069\\uFEFF]")
    private val GAPS = Regex("\\n[\\s]*\\n[\\s]*\\n")

    /** The text as it is shown and sent: nothing in it that does not show, turns the words around, or pushes some off the screen. */
    fun text(s: String): String = s.replace("\r\n", "\n").replace(HIDDEN, "").replace(GAPS, "\n\n").trim()

    /**
     * What has to be asked about, whatever the rule. [read]: messages were read before it was written; [answering]: the
     * conversation it answers, whose person may be written to all the same; [outside]: something else that is not the
     * user's own was read, which is asked about whoever it goes to.
     */
    fun cautions(to: Recipient, read: Boolean, answering: String?, outside: Boolean = false): Set<Caution> = to.cautions +
        listOfNotNull(Caution.READ.takeIf { read && (answering == null || to.conversation != answering) }, Caution.OUTSIDE.takeIf { outside })
}

/** The messages sent for models and apps lately, by conversation: kept, so that a new process does not begin at nothing. */
class Sends(private val keep: Keep, private val now: () -> Long = System::currentTimeMillis, private val later: (() -> Unit) -> Unit = { it() }) {
    private var list: ArrayList<Pair<String, Long>>? = null

    private fun list(): ArrayList<Pair<String, Long>> {
        val l = list ?: ArrayList<Pair<String, Long>>().also { l ->
            runCatching { keep.load()?.let { s -> JSONArray(s).let { a -> for (i in 0 until a.length()) a.getJSONObject(i).let { l += it.getString("to") to it.getLong("at") } } } }
            list = l
        }
        // a clock that was set back must not keep one for ever
        val t = now()
        l.removeAll { it.second > t || t - it.second > DAY }
        return l
    }

    @Synchronized fun count(ms: Long, conversation: String? = null): Int {
        val since = now() - ms
        return list().count { it.second > since && (conversation == null || it.first == conversation) }
    }

    @Synchronized fun add(conversation: String) {
        val l = list()
        l += conversation to now()
        val s = JSONArray(l.map { JSONObject().put("to", it.first).put("at", it.second) }).toString()
        later { runCatching { keep.save(s) } }
    }

    /** One more without a question: counted at once, so that two at a time are two. False when there were enough. */
    @Synchronized fun free(conversation: String): Boolean {
        if (count(Sending.SHORT_WHILE) >= Sending.FEW) return false
        add(conversation)
        return true
    }

    companion object { const val DAY = 24 * 3600_000L }
}
