package com.bompotis.etesian.messaging.ai

/**
 * The newest exchange of a group, for where there is no room for the conversation: the user's last words, [asked], and what each agent
 * [answers] to them, in the order they spoke. [given]: what the user gave with these words, by name. [more]: there are more answers than these.
 */
data class Exchange(val asked: String, val askedMore: Boolean, val given: List<String>, val answers: List<Answer>, val more: Boolean) {
    /** How an answer stands: it is being written, waits for the user's yes or no, was stopped, came to nothing, or is all there. */
    enum class State(val id: String) { WRITING("writing"), ASKS("asks"), STOPPED("stopped"), FAILED("failed"), DONE("done") }

    /** What [agent], called [name] there, says. [more]: [text] is only the beginning. [problem]: why it failed, for the user. */
    data class Answer(val agent: String, val name: String, val text: String, val more: Boolean, val state: State, val problem: String, val buttons: List<Button>)

    /** What it prepared. [id]: the message it stands with, and which of its own it is. */
    data class Button(val id: String, val act: Act.Open)

    fun button(id: String): Act.Open? = answers.flatMap { it.buttons }.firstOrNull { it.id == id }?.act

    companion object {
        const val ASKED = 1000
        const val TEXT = 4000
        const val ANSWERS = 12

        /**
         * From the [messages] that begin with the newest of the user's; null when there is none, or it was said before the conversation was
         * cleared, up to [cleared]. [names]: of the agents; [live]: the text of an answer that is being written; [asks]: it waits for the user.
         */
        fun of(messages: List<Stored>, cleared: Long, names: Map<String, String>, asks: Boolean, live: (Long) -> String?): Exchange? {
            val said = messages.lastOrNull { it.message.role == Message.USER && it.sender == Who.USER } ?: return null
            if (said.id <= cleared) return null
            // whoever was speaking when the user wrote this did not answer it
            val all = messages.filter { it.at > said.id }.groupBy { it.at }.toSortedMap().values.mapNotNull { turn ->
                val agent = turn.firstNotNullOfOrNull { Who.agentOf(it.sender) } ?: return@mapNotNull null
                val name = names[agent].orEmpty()
                val words = turn.filter { it.message.role == Message.ASSISTANT }
                val now = words.any { live(it.id) != null }
                val text = words.map { st -> live(st.id)?.let { t -> if (Round.mayPass(t)) "" else Round.clean(t, name) } ?: st.message.content }
                    .joinToString("\n\n") { Markdown.plain(it).trim() }.trim().replace(Regex("\n{3,}"), "\n\n")
                val problem = turn.lastOrNull { ToolJson.noAnswer(it.message) }?.message?.content.orEmpty()
                val state = if (now) (if (asks) State.ASKS else State.WRITING) else if (problem.isNotEmpty()) State.FAILED
                    else if (words.any { ToolJson.stopped(it.message) || ToolJson.unfinished(it.message) }) State.STOPPED else State.DONE
                val buttons = words.flatMap { st -> ToolJson.hint(st.message)?.acts.orEmpty().mapIndexedNotNull { i, a -> (a as? Act.Open)?.let { Button("${st.id}.$i", it) } } }
                // it had nothing to add, or only Messaging had something to say
                if (text.isEmpty() && buttons.isEmpty() && state == State.DONE) null
                else Answer(agent, name, Give.first(text, TEXT), text.length > TEXT, state, problem, buttons)
            }
            val asked = said.message.content
            return Exchange(Give.first(asked, ASKED), asked.length > ASKED, ToolJson.things(said.message).map { it.name }, all.takeLast(ANSWERS), all.size > ANSWERS)
        }
    }
}
