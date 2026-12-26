package com.bompotis.etesian.messaging.ai

import com.bompotis.etesian.messaging.access.Capability
import com.bompotis.etesian.messaging.access.Chosen
import com.bompotis.etesian.messaging.access.People

/**
 * A conversation with people, for the agents the user has beside it ([Chat.BESIDE]): they are there for the user alone.
 * [key]: what it is known by here, which stays when Messaging's own database is made anew. [kind]: of its messages;
 * ENCRYPTED when any of the last [MESSAGES] is. [person]: the contact it is with, when it is with one alone. [closed]:
 * no agent can be beside it (somebody blocked, an emergency or a short number), whoever asks.
 */
data class Talk(val key: String, val name: String, val network: String, val kind: Capability, val person: Chosen? = null, val closed: Boolean = false) {
    companion object {
        /** As many of the last messages an agent is given with a question. */
        const val MESSAGES = 30
    }
}

/** One message of it: [who] wrote it, empty for the user. A picture is only said to be one. */
class Spoken(val who: String, val text: String, val time: Long, val encrypted: Boolean = false)

/** Messaging's conversations with people, as they are now. Never on the main thread. */
interface Talks {
    /** What the conversation with this id in Messaging is known by; null when there is none. */
    fun key(conversation: String): String?
    /** Null when it is not there any more. */
    fun talk(key: String): Talk?
    /** Its last [n] messages, oldest first. */
    fun last(key: String, n: Int): List<Spoken>
    /** Whether everyone in it is among each of [people]. */
    fun within(key: String, people: List<People>): Boolean
}
