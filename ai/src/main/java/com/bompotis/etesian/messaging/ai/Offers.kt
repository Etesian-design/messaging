package com.bompotis.etesian.messaging.ai

import com.bompotis.etesian.messaging.access.Scope
import com.bompotis.etesian.messaging.access.Sending
import java.time.ZoneId
import org.json.JSONArray
import org.json.JSONObject

/**
 * What an agent can offer the user beside its words: replies to choose from, an event, a place, a number, a link. They are
 * buttons ([Hint]): nothing happens before the user taps one, and then they see what it is. [read]: what it was given; a
 * number or an address must stand there to be offered, or it could be anybody's.
 */
class Offers(private val read: StringBuilder, private val zone: () -> ZoneId = { ZoneId.systemDefault() }) : Toolbox {
    companion object {
        const val REPLIES = "suggest_replies"
        const val EVENT = "suggest_event"
        const val PLACE = "suggest_place"
        const val NUMBER = "suggest_number"
        const val LINK = "suggest_link"

        private fun str(d: String) = "string" to d
        private fun tool(name: String, what: String, props: Map<String, Pair<String, String>>, required: List<String>) =
            ToolSpec(name, what, ToolSpec.schema(props, required), free = true)

        /** The property "replies" of a tool. */
        fun ToolSpec.withReplies(): ToolSpec = apply {
            schema.getJSONObject("properties").put("replies", JSONObject().put("type", "array").put("items", JSONObject().put("type", "string"))
                .put("description", "Up to ${Hint.REPLIES} short replies the user could send, each complete and different, in the language of the message"))
        }

        /** Everything but replies. */
        val THINGS = listOf(
            tool(EVENT, "Offer the user an event to put into their calendar. They see it filled in and save it themselves.", mapOf("title" to str("Its title"),
                "start" to str("When it starts, as 2027-01-31T20:00, or 2027-01-31 for a whole day"), "end" to str("When it ends, the same way; may be left out"),
                "place" to str("Where; may be left out")), listOf("title", "start")),
            tool(PLACE, "Offer the user to see an address or a place on the map.", mapOf("address" to str("The address, or the place's name and town")), listOf("address")),
            tool(NUMBER, "Offer the user to call a number that stands in the message.", mapOf("number" to str("The number, as it is written there")), listOf("number")),
            tool(LINK, "Offer the user to open a web address that stands in the message or was found.", mapOf("url" to str("The address, exactly as it is written there")), listOf("url")))
        private val REPLY = tool(REPLIES, "Offer the user replies to the people in the conversation. The user chooses one, can change it, and sends it.", emptyMap(), listOf("replies")).withReplies()

        /** The replies a call gives, as they would be sent. */
        fun replies(a: JSONObject): List<String> = a.optJSONArray("replies").let { r -> if (r != null) (0 until r.length()).map { r.optString(it) } else listOf(a.optString("replies")) }
            .map { Sending.text(it) }.filter { it.isNotEmpty() && it.length <= Hint.MAX_REPLY }.distinct().take(Hint.REPLIES)

        private fun JSONObject.line(name: String) = Sending.text(optString(name)).replace('\n', ' ')
        private fun digits(s: String) = s.filter { it.isDigit() }
        private val NUMBERS = Regex("[+0-9 ()./-]{3,}")
        /** As a whole, not the beginning of a longer address. */
        fun stands(url: String, where: CharSequence) = Regex("(?<![A-Za-z0-9.@-])" + Regex.escape(url) + "(?![A-Za-z0-9/?#=&%_~-]|\\.[A-Za-z0-9])").containsMatchIn(where)
    }

    private val acts = ArrayList<Act>()
    private var replies = emptyList<String>()

    /** All of it so far, without words; nothing in it: [Hint.silent]. */
    fun hint() = Hint("", replies, acts.toList())

    override fun specs() = listOf(REPLY) + THINGS

    override fun run(call: ToolCall, scope: Scope): ToolResult {
        val a = call.args()
        return when (call.name) {
            REPLIES -> replies(a).let { r -> if (r.isEmpty()) ToolResult("There is no text", true, own = true) else { replies = r; ToolResult("The user is offered them", own = true) } }
            EVENT -> offer(Hint.event(a, zone()), "Give a title, and the start as 2027-01-31T20:00")
            PLACE -> offer(a.line("address").takeIf { it.isNotEmpty() && it.length <= 200 }?.let { Act.Place(it) }, "Give the address")
            NUMBER -> offer(a.line("number").takeIf { n -> NUMBERS.matches(n) && n.length <= 25 && digits(n).let { d -> d.length > 2 && NUMBERS.findAll(read).any { d in digits(it.value) } } }?.let { Act.Number(it) },
                "That number is not in the message")
            LINK -> offer(a.line("url").takeIf { u -> u.length in 10..500 && Regex("https?://\\S+", RegexOption.IGNORE_CASE).matches(u) && stands(u, read) }?.let { Act.Link(it) },
                "That address is not in the message, nor was it found")
            else -> ToolResult("No such tool: ${call.name}", true, own = true)
        }
    }

    private fun offer(what: Act?, not: String): ToolResult = when {
        what == null -> ToolResult(not, true, own = true)
        what !in acts && acts.size >= Hint.ACTS -> ToolResult("That is enough of them", true, own = true)
        else -> { if (what !in acts) acts += what; ToolResult("The user is offered it", own = true) }
    }

    override fun describe(call: ToolCall) = when (call.name) { REPLIES -> "Suggested replies"; EVENT -> "Offered an event"; PLACE -> "Offered a place"; NUMBER -> "Offered a number"; LINK -> "Offered a link"; else -> call.name }
}
