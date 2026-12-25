// SPDX-License-Identifier: AGPL-3.0-only
package com.bompotis.etesian.messaging.chat

/**
 * One account's connection, whatever its protocol. Every function is called on the account's own thread and may wait
 * for the server; one that can't reach it throws an IOException. What comes by itself is told to [Events], from any
 * thread.
 */
interface Driver {
    interface Events {
        /** In the order the server sent them. */
        fun arrived(i: Incoming)
        /** The server has the message. */
        fun taken(mid: String)
        /** The connection ended by itself. */
        fun lost()
        fun named(peer: String, name: String)
        /** Something about the contact's keys the user should know. */
        fun keys(peer: String, note: Note, what: String)
        /** The server took the password without being told it. */
        fun proved()
    }

    fun listen(events: Events)

    /** Connects and signs in; true when what was open before goes on, with nothing lost in between. */
    fun connect(): Boolean
    /** After a [connect] that began anew: what has to be asked for again, and the keys. */
    fun ready()
    /** What the archive has after [from] (the latest, when null), oldest first, in pieces; false where there is no archive. */
    fun history(from: Mark?, each: (List<Incoming>) -> Unit): Boolean
    /** Hands over a message; throws [CantSend] when it can't go as it is. */
    fun send(m: Msg)
    fun confirm(i: Incoming)
    /** Nothing more is waiting: time for the encryption's own upkeep. [known]: whom the phone may answer unasked. */
    fun rest(known: (String) -> Boolean)
    /** Whether the connection stands, as far as is known without asking. */
    val up: Boolean
    /** Whether the server still answers. */
    fun check(): Boolean
    fun active(on: Boolean)
    /** Ends the connection; [keep]: so that the next one can go on where it stopped. */
    fun close(keep: Boolean)

    /** Whether the contact has a device to encrypt for; null when it can't be known now. */
    fun encrypts(peer: String): Boolean?
    /** A chat with somebody new begins. */
    fun greet(peer: String)

    /** The devices of a contact, or the account's own (null); from what is kept here. */
    fun devices(peer: String?): List<Device>
    fun trust(d: Device, level: Trust)
    /** Takes every other device off the account's list; those still in use put themselves back. */
    fun forgetOthers()
}
