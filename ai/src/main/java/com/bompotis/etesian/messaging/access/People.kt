package com.bompotis.etesian.messaging.access

import org.json.JSONArray
import org.json.JSONObject

/**
 * Whose messages an app or a model gets, for one kind of message ([Capability.MESSAGES]). Kept beside its [Rule]. A
 * conversation counts only when everyone in it does ([Crowd]).
 */
data class People(val kind: Kind, val chosen: List<Chosen> = emptyList()) {
    enum class Kind(val id: String) {
        EVERYONE("everyone"),
        /** Who is in the phone's contacts. */
        SAVED("saved"),
        /** Who is not. */
        UNKNOWN("unknown"),
        /** The contacts in [People.chosen]. */
        CHOSEN("chosen");

        companion object { fun of(id: String?): Kind? = entries.firstOrNull { it.id == id } }
    }

    fun toJson(): JSONObject = JSONObject().put("who", kind.id).put("contacts", JSONArray(chosen.map {
        JSONObject().put("key", it.key).put("name", it.name).put("book", it.book) }))

    companion object {
        val EVERYONE = People(Kind.EVERYONE)
        val SAVED = People(Kind.SAVED)
        val UNKNOWN = People(Kind.UNKNOWN)
        /** Also what a word this version does not know means. */
        val NOBODY = People(Kind.CHOSEN)

        fun fromJson(o: JSONObject): People {
            val kind = Kind.of(o.getString("who")) ?: return NOBODY
            val a = o.getJSONArray("contacts")
            return People(kind, (0 until a.length()).map { i -> a.getJSONObject(i).let { Chosen(it.getString("key"), it.getString("name"), it.getLong("book")) } })
        }
    }
}

/**
 * A contact the user picked: its lookup [key], which stays when the contact is changed, joined or synced; its [name]
 * then; and when the phone's contacts were made ([book]), as ids start over in new ones.
 */
data class Chosen(val key: String, val name: String, val book: Long)

/**
 * What a model may read of the messages: the kinds, and for each whose ([People] that must all agree; none: everyone).
 * [to]: the one it may send this one message to.
 */
data class Scope(val caps: Set<Capability> = emptySet(), val whose: Map<Capability, List<People>> = emptyMap(), val to: Recipient? = null) {
    /** Whether a kind is read from everyone. */
    fun everyone(c: Capability) = whose[c].orEmpty().all { it.kind == People.Kind.EVERYONE }
    companion object { val NONE = Scope() }
}

/** What the phone's contacts say now. A null from any of them: it cannot be told. */
interface Contacts {
    fun readable(): Boolean
    /** The contacts with this number, matched as Messaging does, each with the number it has there. */
    fun byNumber(number: String): List<Pair<Long, String>>?
    fun byEmail(address: String): Set<Long>?
    /** The contacts that hold this address of a chat network. */
    fun byChat(protocol: String, address: String): Set<Long>?
    /** The contact the user picked, as it is now; null when it is gone or not sure to be the same. */
    fun chosen(c: Chosen): Long?
}

/** Tells whether the people of a conversation are among [People], by the phone's contacts as they are. In doubt they are not. */
class Crowd(private val contacts: Contacts) {
    /**
     * Someone who writes texts: the contacts they are. None: unknown. A sender with a name in place of a number can
     * call itself anything, so it is unknown; a short number is a contact only when saved just so.
     */
    fun text(address: String): Set<Long>? {
        if ('@' in address) return contacts.byEmail(address)
        val digits = digits(address)
        if (digits.isEmpty() || address.any { it.isLetter() }) return emptySet()
        val found = contacts.byNumber(address) ?: return null
        return found.filter { digits.length >= SHORT || digits(it.second) == digits }.map { it.first }.toSet()
    }

    /**
     * The other side of a chat on [protocol]: a contact only by an address, or a number, that is in it; never by the
     * name it shows. Null when the address may be a room's, unless it is known to be one [person]'s: who is in it is not known.
     */
    fun chat(protocol: String, address: String, person: Boolean = false): Set<Long>? {
        val by = contacts.byChat(protocol, bare(protocol, address)) ?: return null
        if (by.isNotEmpty()) return by
        if (NUMBER.matches(address)) return contacts.byNumber(address)?.map { it.first }?.toSet()
        return if (person || onePerson(protocol, address)) emptySet() else null
    }

    /** [who]: everyone in the conversation but the user, as [text] and [chat] tell them; null when that is not known. */
    fun within(people: List<People>, who: List<Set<Long>?>?): Boolean {
        val limits = people.filter { it.kind != People.Kind.EVERYONE }
        if (limits.isEmpty()) return true
        if (who.isNullOrEmpty() || who.any { it == null } || !contacts.readable()) return false
        return limits.all { p ->
            when (p.kind) {
                People.Kind.EVERYONE -> true
                People.Kind.SAVED -> who.all { it!!.isNotEmpty() }
                People.Kind.UNKNOWN -> who.all { it!!.isEmpty() }
                People.Kind.CHOSEN -> ids(p).let { ids -> who.all { w -> w!!.any { it in ids } } }
            }
        }
    }

    private val known = HashMap<People, Set<Long>>()
    private fun ids(p: People) = known.getOrPut(p) { p.chosen.mapNotNull { contacts.chosen(it) }.toSet() }

    companion object {
        /** Fewer digits than any person's number has. */
        private const val SHORT = 7
        private val NUMBER = Regex("\\+\\d{7,15}")
        fun digits(s: String) = s.filter { it.isDigit() }

        /** The address as a contact would have it: no xmpp:, no device after the slash. */
        fun bare(protocol: String, address: String): String {
            val a = address.trim().lowercase()
            return if (protocol == "xmpp" || protocol == "jabber") a.removePrefix("xmpp:").substringBefore('/') else a
        }

        /** Whether an address is one person's by its form alone. */
        fun onePerson(protocol: String, address: String): Boolean = when (protocol) {
            "matrix" -> address.startsWith("@")
            "irc" -> address.isNotEmpty() && address[0] !in "#&!+"
            "telegram" -> address.isNotEmpty() && address.all { it.isDigit() }
            "sip" -> true
            else -> false
        }
    }
}
