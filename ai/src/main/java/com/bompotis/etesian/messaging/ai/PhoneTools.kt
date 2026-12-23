package com.bompotis.etesian.messaging.ai

import android.content.Context
import android.content.Intent
import android.net.Uri
import org.json.JSONArray
import org.json.JSONObject
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import java.util.Locale

/** A message Messaging's own search found ([MessageSearch]): where it is and a piece of its text. */
data class FoundMessage(val conversation: String, val message: String, val name: String, val address: String, val snippet: String,
                        val timestamp: Long, val incoming: Boolean, val protocol: String)

/** Messaging's own search of its messages (texts, and chats from other networks while they show), in this process. */
interface MessageSearch {
    fun search(query: String, limit: Int): List<FoundMessage>
    /** The intent that opens the conversation at the message. */
    fun open(m: FoundMessage): Intent
}

/** Something the search of the whole phone found ([PhoneSearch]): [ref] is the searcher's own name for it, to open it with. */
data class PhoneResult(val ref: String, val kind: String, val title: String, val detail: String = "", val time: Long = 0)

/**
 * A search of the whole phone (apps, contacts, notifications, settings, files, news…): Etesian Glance's, when it is
 * installed and answers ([GlancePhoneSearch], docs/search-phone-contract.md). Tests give a fake.
 */
interface PhoneSearch {
    /** Whether it is there and answers, asked before each chat's tools are offered. Never on the main thread. */
    fun available(): Boolean
    /** [kinds]: the sections to search by their plain names ([PhoneTools.KINDS]); empty for all. */
    fun search(query: String, kinds: Set<String>): List<PhoneResult>
    /** Opens a result found by [search]; false when it is gone. */
    fun open(ref: String): Boolean
}

/**
 * The phone's own tools, run by Messaging: searching its messages ([messages], when the app gives its search), searching the
 * rest of the phone ([phone], offered only when Glance is installed and answers), the date and time, and opening
 * things. Whatever leaves the chat (opening a result, a link, the dialer, a new message) asks the user first
 * ([ToolSpec.confirm]); [start] opens it on the main thread.
 */
class PhoneTools(
    private val ctx: Context,
    private val start: (Intent) -> Unit,
    private val messages: MessageSearch? = null,
    phoneSearch: PhoneSearch? = null,
    private val now: () -> ZonedDateTime = { ZonedDateTime.now() },
) : Toolbox {

    companion object {
        const val SEARCH = "search_phone"
        const val SEARCH_MESSAGES = "search_messages"
        const val DATETIME = "get_datetime"
        const val OPEN_RESULT = "open_result"
        const val OPEN_URL = "open_url"
        const val DIAL = "open_dialer"
        const val MESSAGE = "compose_message"
        const val EMAIL = "compose_email"

        /** What the model may ask the phone's search for: the sections, by a plain name (Glance's, in its contract). */
        val KINDS = listOf("apps", "shortcuts", "contacts", "messages", "notifications", "settings", "files", "news", "chats")

        private fun str(d: String) = "string" to d
    }

    /** Asked once per chat: a Glance that is not there or does not answer leaves the tool out. */
    private val phone: PhoneSearch? = phoneSearch?.takeIf { runCatching { it.available() }.getOrDefault(false) }

    /** The results found in this chat, by the ref the model was given ("r1"…), to open one when asked. */
    private val refs = LinkedHashMap<String, Any>()

    private val specs = buildList {
        if (messages != null) add(ToolSpec(SEARCH_MESSAGES, "Search the user's text messages (SMS, MMS and chats from other networks) in " +
            "Messaging: by words in the text, the contact's name or the number. Gives each message a ref to open it with $OPEN_RESULT.",
            ToolSpec.schema(mapOf("query" to str("Words to look for; a message must hold every word")), listOf("query"))))
        if (phone != null) add(ToolSpec(SEARCH, "Search the user's phone: apps, contacts, text messages, notifications, settings pages, files, news " +
            "and earlier AI chats (only what the user let Glance see). Gives each result a ref to open it with $OPEN_RESULT.",
            ToolSpec.schema(mapOf("query" to str("Words to look for"),
                "kinds" to str("Optional: comma-separated sections to search, of ${KINDS.joinToString(", ")}; all when empty")),
                listOf("query"))))
        add(ToolSpec(DATETIME, "The current date, time, weekday and time zone on the phone.", ToolSpec.schema(emptyMap())))
        if (messages != null || phone != null) add(ToolSpec(OPEN_RESULT, "Open a result found with " +
            listOfNotNull(SEARCH_MESSAGES.takeIf { messages != null }, SEARCH.takeIf { phone != null }).joinToString(" or ") +
            " on the phone. The user confirms.",
            ToolSpec.schema(mapOf("ref" to str("The result's ref, like r1")), listOf("ref")), confirm = true))
        add(ToolSpec(OPEN_URL, "Open a web address in the user's browser. The user confirms.",
            ToolSpec.schema(mapOf("url" to str("An http or https address")), listOf("url")), confirm = true))
        add(ToolSpec(DIAL, "Open the phone's dialer with a number typed in (it does not call). The user confirms.",
            ToolSpec.schema(mapOf("number" to str("The phone number")), listOf("number")), confirm = true))
        add(ToolSpec(MESSAGE, "Open a new text message, written but not sent: the user sends it. The user confirms.",
            ToolSpec.schema(mapOf("to" to str("Phone number"), "text" to str("The message")), listOf("to", "text")), confirm = true))
        add(ToolSpec(EMAIL, "Open a new email, written but not sent: the user sends it. The user confirms.",
            ToolSpec.schema(mapOf("to" to str("Email address"), "subject" to str("Subject"), "text" to str("The email's text")), listOf("to")), confirm = true))
    }

    override fun specs() = specs

    private fun title(found: Any?): String? = when (found) {
        is PhoneResult -> found.title
        is FoundMessage -> found.name.ifEmpty { found.address }
        else -> null
    }

    override fun describe(call: ToolCall): String {
        val a = call.args()
        return when (call.name) {
            SEARCH -> "Searched the phone for “${a.optString("query")}”"
            SEARCH_MESSAGES -> "Searched the messages for “${a.optString("query")}”"
            DATETIME -> "Checked the date and time"
            OPEN_RESULT -> "Open “${title(refs[a.optString("ref")]) ?: a.optString("ref")}”"
            OPEN_URL -> "Open ${a.optString("url")}"
            DIAL -> "Open the dialer with ${a.optString("number")}"
            MESSAGE -> "Write a text message to ${a.optString("to")}"
            EMAIL -> "Write an email to ${a.optString("to")}"
            else -> call.name
        }
    }

    override fun run(call: ToolCall): ToolResult {
        val a = call.args()
        // a tool that is not offered in this chat is not run either
        if (specs.none { it.name == call.name }) return ToolResult("No such tool: ${call.name}", true)
        return when (call.name) {
            SEARCH -> search(a)
            SEARCH_MESSAGES -> searchMessages(a)
            DATETIME -> now().let { t ->
                ToolResult(JSONObject().put("datetime", t.format(DateTimeFormatter.ISO_OFFSET_DATE_TIME))
                    .put("weekday", t.dayOfWeek.getDisplayName(java.time.format.TextStyle.FULL, Locale.ENGLISH))
                    .put("time_zone", t.zone.id).toString())
            }
            OPEN_RESULT -> when (val r = refs[a.optString("ref")]) {
                is FoundMessage -> { start(messages!!.open(r)); ToolResult("Opened “${title(r)}”") }
                is PhoneResult -> if (runCatching { phone!!.open(r.ref) }.getOrDefault(false)) ToolResult("Opened “${r.title}”")
                    else ToolResult("“${r.title}” could not be opened: search again", true)
                else -> ToolResult("No result ${a.optString("ref")} in this chat: search again", true)
            }
            OPEN_URL -> {
                val u = a.optString("url").trim()
                if (!u.startsWith("http://") && !u.startsWith("https://")) ToolResult("Only http and https addresses", true)
                else { start(Intent(Intent.ACTION_VIEW, Uri.parse(u))); ToolResult("Opened $u") }
            }
            DIAL -> a.optString("number").trim().takeIf { it.isNotEmpty() }?.let { n ->
                start(Intent(Intent.ACTION_DIAL, Uri.fromParts("tel", n, null))); ToolResult("The dialer shows $n; the user calls")
            } ?: ToolResult("No number", true)
            MESSAGE -> a.optString("to").trim().takeIf { it.isNotEmpty() }?.let { to ->
                start(Intent(Intent.ACTION_SENDTO, Uri.fromParts("smsto", to, null)).putExtra("sms_body", a.optString("text")))
                ToolResult("The message to $to is written; the user sends it")
            } ?: ToolResult("No number", true)
            EMAIL -> a.optString("to").trim().takeIf { it.isNotEmpty() }?.let { to ->
                start(Intent(Intent.ACTION_SENDTO, Uri.parse("mailto:")).putExtra(Intent.EXTRA_EMAIL, arrayOf(to))
                    .putExtra(Intent.EXTRA_SUBJECT, a.optString("subject")).putExtra(Intent.EXTRA_TEXT, a.optString("text")))
                ToolResult("The email to $to is written; the user sends it")
            } ?: ToolResult("No address", true)
            else -> ToolResult("No such tool: ${call.name}", true)
        }
    }

    private fun ref(found: Any): String = "r${refs.size + 1}".also { refs[it] = found }

    private fun search(a: JSONObject): ToolResult {
        val q = a.optString("query").trim()
        if (q.isEmpty()) return ToolResult("Give words to search for", true)
        val asked = a.optString("kinds").split(',').map { it.trim().lowercase() }.filter { it.isNotEmpty() }
        val kinds = asked.filter { it in KINDS }.toSet()
        if (asked.isNotEmpty() && kinds.isEmpty()) return ToolResult("Unknown kinds; use ${KINDS.joinToString(", ")}", true)
        val found = phone!!.search(q, kinds)
        if (found.isEmpty()) return ToolResult("Nothing found for “$q” (only sections the user allowed are searched)")
        val out = JSONArray()
        found.take(20).forEach { r ->
            out.put(JSONObject().put("ref", ref(r)).put("kind", r.kind).put("title", r.title).apply {
                if (r.detail.isNotEmpty()) put("detail", r.detail)
                if (r.time > 0) put("time", java.time.Instant.ofEpochMilli(r.time).toString())
            })
        }
        return ToolResult(out.toString())
    }

    private fun searchMessages(a: JSONObject): ToolResult {
        val q = a.optString("query").trim()
        if (q.length < 2) return ToolResult("Give words to search for (two letters or more)", true)
        val found = messages!!.search(q, 20)
        if (found.isEmpty()) return ToolResult("No message holds “$q”")
        val out = JSONArray()
        found.take(20).forEach { m ->
            out.put(JSONObject().put("ref", ref(m)).put("with", m.name.ifEmpty { m.address }).apply {
                if (m.address.isNotEmpty() && m.address != m.name) put("number", m.address)
                put("text", m.snippet).put("direction", if (m.incoming) "received" else "sent").put("via", m.protocol)
                if (m.timestamp > 0) put("time", java.time.Instant.ofEpochMilli(m.timestamp).toString())
            })
        }
        return ToolResult(out.toString())
    }
}
