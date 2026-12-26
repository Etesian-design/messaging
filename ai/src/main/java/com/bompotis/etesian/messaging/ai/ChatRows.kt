package com.bompotis.etesian.messaging.ai

import com.bompotis.etesian.messaging.access.Capability

/** A chat's messages as a screen shows them; needs no phone (tests use it). */
object ChatRows {
    val MESSAGE_COLUMNS = arrayOf("_id", "kind", "text", "detail", "error", "created", "html")

    /**
     * The message from which on a chat may hold what was read in end-to-end encrypted chats: the first tool step that
     * searched them ([ToolJson.reads]); null when none did. [messages]: at least its tool steps.
     */
    fun encryptedFrom(messages: List<Stored>): Long? = messages.firstOrNull { Capability.ENCRYPTED in ToolJson.reads(it.message) }?.id

    /** A tool step's arguments and result, as the chat shows them when the step is opened. */
    fun detail(args: String, result: String): String = "Given\n" + pretty(args) + "\n\nGave back\n" + pretty(result).take(4000)

    /**
     * A message as the chat shows it ([MESSAGE_COLUMNS]; an answer also as simple HTML: [Markdown.html]): the user's and
     * the model's words (the text still being written when [live]), a tool step as its line with what it was given and
     * gave back; an answer that only called tools is left out (its steps follow it). What an app asked is its title, with
     * the whole of it as the detail, or, without a title, just what it is; the error says that there was no answer. A note
     * is Messaging's own word to the user.
     */
    fun row(st: Stored, live: String?): Array<Any?>? {
        val m = st.message
        // beside a conversation with people an agent may only offer something
        if (m.content.isEmpty() && live == null && ToolJson.hint(m) != null) return arrayOf(st.id, "assistant", "", "", 0, st.created, "")
        val tool = ToolJson.of(m)
        return when {
            tool != null -> arrayOf(st.id, "tool", ToolJson.line(m).ifEmpty { tool.first.name }, detail(tool.first.arguments, m.content),
                if (tool.second) 1 else 0, st.created, "")
            ToolJson.app(m) != null -> ToolJson.title(m).let { t ->
                arrayOf(st.id, "app", t.ifEmpty { m.content }, if (t.isEmpty()) "" else m.content, if (ToolJson.failed(m) == null) 0 else 1, st.created, "")
            }
            m.role == Message.NOTE -> arrayOf(st.id, "note", m.content, "", 0, st.created, "")
            m.role == Message.USER -> arrayOf(st.id, "user", m.content, "", 0, st.created, "")
            m.role == Message.ASSISTANT -> {
                val text = live ?: m.content
                if (text.isEmpty() && ToolJson.calls(m).isNotEmpty()) null else arrayOf(st.id, "assistant", text, "", 0, st.created, Markdown.html(text))
            }
            else -> null
        }
    }

    private fun pretty(s: String): String = runCatching {
        val t = s.trim()
        when { t.startsWith("{") -> org.json.JSONObject(t).toString(2); t.startsWith("[") -> org.json.JSONArray(t).toString(2); else -> s }
    }.getOrDefault(s)
}
