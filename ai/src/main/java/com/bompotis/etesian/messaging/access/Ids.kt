package com.bompotis.etesian.messaging.access

import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

/**
 * Numbers in place of Messaging's own for other developers' apps. Messages and chats are counted up as they come, so
 * from the gaps an app could tell how many it was not given. Each number has one other here, always the same while the
 * [key] is, that says nothing without it. Zero and less, which name nothing, stay.
 */
class Ids(key: ByteArray) {
    private val mac = SecretKeySpec(key, "HmacSHA256")

    private fun mix(round: Int, half: Long): Long = Mac.getInstance("HmacSHA256").run {
        init(mac)
        doFinal(ByteArray(5) { i -> if (i == 0) round.toByte() else (half shr (8 * (i - 1))).toByte() })
    }.let { b -> (0..3).fold(0L) { v, i -> (v shl 8) or (b[i].toLong() and 0xff) } and HALF }

    fun out(id: Long): Long {
        if (id <= 0) return id
        var l = (id shr BITS) and HALF; var r = id and HALF
        for (n in 0 until ROUNDS) { val x = l xor mix(n, r); l = r; r = x }
        return (l shl BITS) or r
    }

    fun back(id: Long): Long {
        if (id <= 0) return id
        var l = (id shr BITS) and HALF; var r = id and HALF
        for (n in ROUNDS - 1 downTo 0) { val x = r xor mix(n, l); r = l; l = x }
        return (l shl BITS) or r
    }

    /** The same for an id kept as text; one that is no number (a chat's address) stays. */
    fun out(id: String) = id.toLongOrNull()?.let { out(it).toString() } ?: id
    fun back(id: String) = id.toLongOrNull()?.let { back(it).toString() } ?: id

    private companion object { const val BITS = 31; const val HALF = 0x7fffffffL; const val ROUNDS = 6 }
}
