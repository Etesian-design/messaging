package com.bompotis.etesian.messaging.ai

/**
 * Whom a text is for that is written in a conversation with people where agents of the user's are as well: the people, or
 * one of the agents. A text for an agent must never go to a person, so both text fields ask here, while the user types and
 * again at Send, and what is in doubt goes to nobody. [names]: what the agents there are called; [elsewhere]: the user's
 * other agents, to whom nothing can be written there. Needs no phone.
 */
class Addressed(names: Collection<String>, elsewhere: Collection<String> = emptyList()) {
    private val names = clean(names)
    private val elsewhere = clean(elsewhere)

    companion object {
        /** Letters with an accent can be written in two ways that look the same. */
        private fun same(s: CharSequence) = java.text.Normalizer.normalize(s, java.text.Normalizer.Form.NFC)
        private fun clean(l: Collection<String>) = l.map { same(it).trim() }.filter { it.isNotEmpty() }.sortedByDescending { it.length }
        /** Whether [text] begins as one for an agent does. */
        fun begins(text: CharSequence) = rest(text) != null
        /**
         * Whether a text written where nobody can be asked, such as Reply in a notification, may go to the people. [who]: the
         * names there and elsewhere, looked up only for one that begins with "@"; when they can't be, it is in doubt.
         */
        fun mayGo(text: CharSequence, who: () -> Addressed): Boolean = !begins(text) || runCatching { who().whose(text) == For.PEOPLE }.getOrDefault(false)
        /** Spaces, and what nobody sees, such as the marks for the direction of the writing. */
        private fun unseen(c: Char) = c.isWhitespace() || c == '\u00a0' || c.category == CharCategory.FORMAT || c.category == CharCategory.CONTROL
        /** What follows the "@" at the beginning; null without one. */
        private fun rest(text: CharSequence): String? = same(text).dropWhile(::unseen).takeIf { it.startsWith('@') || it.startsWith('＠') }?.drop(1)?.dropWhile(::unseen)
        private fun String.starts(s: String) = startsWith(s, ignoreCase = true)
        private fun words(s: String) = s.split(Regex("[^\\p{L}\\p{N}]+")).filter { it.isNotEmpty() }
    }

    /** The names that a text beginning like this can become: those to offer while the user types. [text]: up to the cursor. */
    fun offers(text: CharSequence): List<String> {
        val r = rest(text) ?: return emptyList()
        return names.filter { it.starts(r) }.sortedBy { it.lowercase() }
    }

    /** [name]: the agent spoken to; [text]: what is left. */
    class To(val name: String, val text: String)

    /**
     * The agent whose whole name stands at the beginning, "@News editor, …", with what comes after it. Null while it can still
     * become a longer name, or another word. [over]: nothing more is typed.
     */
    fun to(text: CharSequence, over: Boolean = false): To? {
        val r = rest(text) ?: return null
        if (!over && names.any { it.length >= r.length && it.starts(r) }) return null
        val name = names.firstOrNull { r.starts(it) && (r.length == it.length || !r[it.length].isLetterOrDigit()) } ?: return null
        return To(name, r.substring(name.length).trimStart(' ', '\u00a0', ',', ':', '\n'))
    }

    /** What the field for the people says at Send. */
    enum class For { PEOPLE, AGENT, DOUBT }

    /**
     * Whether [text] is for the people. One that begins with "@" and a name of an agent there is for that one; one that could
     * have become that (the beginning of a name, its first word, a slip in it), or names one that is not there, is in doubt. An "@" further on is
     * the people's.
     */
    fun whose(text: CharSequence): For {
        val r = rest(text) ?: return For.PEOPLE
        if (to(text, over = true) != null) return For.AGENT
        val all = names + elsewhere
        val typed = words(r).firstOrNull() ?: return if (all.isEmpty()) For.PEOPLE else For.DOUBT
        return if (all.any { n -> n.starts(r) || r.starts(n) || words(n).firstOrNull()?.let { near(it.lowercase(), typed.lowercase()) } == true }) For.DOUBT else For.PEOPLE
    }

    /** The same word, but for a letter too many, too few, wrong or in the other's place; short ones only just so. */
    private fun near(a: String, b: String): Boolean {
        if (a == b) return true
        if (minOf(a.length, b.length) < 3 || kotlin.math.abs(a.length - b.length) > 1) return false
        val from = a.commonPrefixWith(b).length
        val x = a.substring(from); val y = b.substring(from)
        if (x.length == y.length) return x.drop(1) == y.drop(1) || x.length > 1 && x[0] == y[1] && x[1] == y[0] && x.drop(2) == y.drop(2)
        return if (x.length > y.length) x.drop(1) == y else x == y.drop(1)
    }
}
