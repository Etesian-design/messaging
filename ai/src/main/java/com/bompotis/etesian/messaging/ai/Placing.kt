package com.bompotis.etesian.messaging.ai

/**
 * Where lines of the user's own stand among the messages of a conversation, by time: each after the messages that were
 * there when it was written, and always in their own order, also after the clock was set back. [before]: how many
 * messages stand before each line. Needs no phone.
 */
class Placing private constructor(val messages: Int, private val before: IntArray) {
    companion object {
        val NONE = Placing(0, IntArray(0))

        /** [time]: of the message [Int], oldest first; asked for few of them, from the end on. [lines]: the lines' times, in their order. */
        fun of(messages: Int, lines: LongArray, time: (Int) -> Long): Placing {
            val before = IntArray(lines.size)
            var end = messages
            for (i in lines.indices.reversed()) {
                // the last message not newer than the line: in steps that double, then between the last two
                var high = end; var step = 1; var low = high - 1
                while (low >= 0 && time(low) > lines[i]) { high = low; low -= step; step *= 2 }
                low = maxOf(low, -1)
                while (high - low > 1) { val m = (high + low) / 2; if (time(m) > lines[i]) high = m else low = m }
                end = high
                before[i] = end
            }
            return Placing(messages, before)
        }
    }

    val lines get() = before.size
    val size get() = messages + before.size

    /** The line at the place [at]; -1 where a message is. */
    fun line(at: Int): Int {
        var low = 0; var high = before.size - 1
        while (low <= high) { val m = (low + high) / 2; val p = before[m] + m; if (p == at) return m else if (p < at) low = m + 1 else high = m - 1 }
        return -1
    }

    /** The message at the place [at], where no line is. */
    fun message(at: Int): Int {
        var low = 0; var high = before.size
        while (low < high) { val m = (low + high) / 2; if (before[m] + m < at) low = m + 1 else high = m }
        return at - low
    }

    fun placeOfLine(line: Int) = before[line] + line
    fun placeOfMessage(message: Int): Int {
        var low = 0; var high = before.size
        while (low < high) { val m = (low + high) / 2; if (before[m] <= message) low = m + 1 else high = m }
        return message + low
    }

    override fun equals(other: Any?) = other is Placing && other.messages == messages && other.before.contentEquals(before)
    override fun hashCode() = messages * 31 + before.contentHashCode()
}
