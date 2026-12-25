// SPDX-License-Identifier: AGPL-3.0-only
package com.bompotis.etesian.messaging.chat

/** How an account's messages reach the phone: a connection kept all the time, or one only while the app is on screen. */
enum class Receive { ALWAYS, WHILE_OPEN }

/** An account the phone signs in to itself. [server] and [port]: only where the address does not lead there by itself. */
data class Account(
    val id: Long, val address: String, val password: String, val server: String = "", val port: Int = 0,
    val receive: Receive = Receive.ALWAYS,
    /** The name this phone has at the server; made once. */
    val resource: String = "",
    /** The server took the password without being told it: from then on it is never sent to it in any other way. */
    val proof: Boolean = false,
) {
    val domain get() = address.substringAfter('@')
}

/** Where a message of the user's own is. The order counts: it only moves on, never back, but for a message sent again. */
enum class Stage { WAITING, SENDING, SENT, DELIVERED, READ, FAILED }

enum class Way { IN, OUT, NOTE }

/** Why there is no text, or why a message was not sent. */
enum class Why {
    NONE,
    /** Encrypted, and could not be read. */
    UNREADABLE,
    /** Encrypted, but not for this phone. */
    NOT_FOR_US,
    /** The contact has no device that an encrypted message could be written for. */
    NO_DEVICE,
    /** The contact's devices are all ones the user has not said yes to. */
    NOT_TRUSTED,
    /** The server or the contact sent it back; the words are the message's note. */
    REFUSED,
}

/** A line about the chat itself, not a message. */
enum class Note { NEW_DEVICE, NEW_KEY, BEFORE_THIS_PHONE, NOT_ENCRYPTED, ENCRYPTED }

/** A conversation; [encrypted] is what the next message written in it will be. */
class Conv(
    val account: Long, val peer: String, val name: String, val encrypted: Boolean, val byUser: Boolean, val known: Boolean,
    val last: String, val lastWay: Way, val lastWhy: Why, val time: Long, val unread: Int, val lastEncrypted: Boolean,
) {
    val title get() = name.ifEmpty { peer }
}

/** One line of a conversation, by its number ([id]): the order they came in. [mid]: the id both sides know it by. */
class Msg(
    val id: Long, val peer: String, val way: Way, val mid: String, val text: String, val time: Long, val stage: Stage,
    val encrypted: Boolean, val why: Why, val note: String,
)

/** What an encrypted or plain message turned out to hold. */
sealed class Body {
    class Text(val text: String, val encrypted: Boolean) : Body()
    class None(val why: Why) : Body()
    /** Nothing for the user: the encryption's own upkeep. */
    object Upkeep : Body()
    /** From the archive, and from before this phone had keys. */
    object TooOld : Body()
}

/**
 * Something the server handed over, in the order it did. Nothing is decrypted before [open], which is called once, and
 * only for a message that is not here yet: reading an encrypted message twice is not possible.
 */
class Incoming(
    val what: What, val peer: String, val out: Boolean, val mid: String,
    /** The server's own number for it in the archive; empty where it has none. */
    val aid: String, val time: Long,
    /** The message a receipt or an error is about. */
    val about: String = "", val note: String = "", val asksReceipt: Boolean = false,
    val open: () -> Body = { Body.Upkeep },
) {
    enum class What { MESSAGE, DELIVERED, READ, ERROR, NOTHING }
}

/** The newest message known from the archive: where the next look into it begins. */
class Mark(val aid: String, val time: Long)

/** Somebody's device and its key. [level] is whether messages are written for it. */
class Device(val peer: String, val id: Int, val fingerprint: String, val level: Trust, val active: Boolean, val own: Boolean = false)

/** TRUSTED: taken as it came, the first time. VERIFIED: compared by the user. ASK: new, where the user has compared others. */
enum class Trust { TRUSTED, VERIFIED, ASK, REFUSED }

enum class Trouble { NONE, NETWORK, PASSWORD, CERTIFICATE, NOT_SECURE, NO_SERVER, OTHER }

/** Signing in did not work. */
class SignInFailed(val why: Trouble, message: String) : Exception(message)

/** The message can't be sent as it is; sending it again later without a change would not help. */
class CantSend(val why: Why, message: String = "") : Exception(message)
