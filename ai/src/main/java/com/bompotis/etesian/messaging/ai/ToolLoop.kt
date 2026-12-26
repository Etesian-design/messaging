package com.bompotis.etesian.messaging.ai

import com.bompotis.etesian.messaging.access.Decision
import com.bompotis.etesian.messaging.access.Guard

/**
 * One request of the user's, answered with tools: the model answers; when it calls tools, each runs (once the [guard]
 * lets it: the user's rules, and their yes where a rule says to ask) and the results go back, until it answers without calling any,
 * [MAX_ROUNDS] go by, or [call] is cancelled.
 *
 * A server that refuses the tools (a 400 that names them: an old Ollama, a model without tool support) is asked
 * again once without them; [Listener.toolsDropped] says so. So it is with pictures.
 */
class ToolLoop(
    private val b: Backend,
    private val model: String,
    private val toolbox: Toolbox,
    private val call: Call,
    private val listener: Listener,
    private val guard: Guard,
    /**
     * Asked before each request for messages that take less room, and once more when the server refused them as too long
     * ([Memory.tooLong]); null: they stay as they are.
     */
    private val fit: (List<Message>, List<ToolSpec>, AiException?) -> List<Message>? = { _, _, _ -> null },
    /** The model, one answer at a time: [Client.turn]; tests give a fake. */
    private val turn: (List<Message>, List<ToolSpec>, (String) -> Unit) -> Reply =
        { messages, tools, onText -> Client.turn(b, messages, model, call, tools, onText) },
) {
    companion object {
        const val MAX_ROUNDS = 8
        private val STOPPED = Decision.No(ToolResult("Stopped by the user", true, own = true))

        /** A 400 about tools: the server or model cannot take them. */
        fun refusesTools(e: AiException) = e.code == 400 && Regex("tool|function", RegexOption.IGNORE_CASE).containsMatchIn(e.detail + " " + e.message)
    }

    interface Listener {
        /** A piece of the answer being written. */
        fun text(piece: String)
        /** The answer is complete: its text and the tools it called (none: the request is answered). */
        fun answered(text: String, calls: List<ToolCall>)
        /** An answer's extra, with who wrote it. */
        fun written(extra: String): String = extra
        /** A tool is running ([line] says what it does). */
        fun running(call: ToolCall, line: String) {}
        /** A tool's result; returns it as the message that goes back to the model. */
        fun result(call: ToolCall, line: String, result: ToolResult): Message
        /** Another answer starts (after tool results). */
        fun nextAnswer() {}
        /** The server refused the tools: answered without them, from what this gives instead of [messages]. */
        fun toolsDropped(messages: List<Message>): List<Message> = messages
        /** The server, or the model, refused the pictures: answered without them, now and in what follows. */
        fun picturesDropped() {}
    }

    /** Runs the request; [history] ends with the user's message. Throws [AiException] as [Client.turn] does. */
    fun run(history: List<Message>) {
        var messages = history.toMutableList()
        var specs = if (b.tools) toolbox.specs().filter { guard.offers(it) } else emptyList()
        var round = 0
        while (!call.cancelled) {
            // the tools stay offered (Anthropic wants them while the history holds tool calls); the last round's calls are not run
            val last = round == MAX_ROUNDS - 1
            fit(messages, specs, null)?.let { messages = it.toMutableList() }
            if (call.cancelled) return
            // before every request: what the rules no longer let this model have is taken out of the chat it is sent
            fun ask(): Reply {
                while (true) {
                    val chat = guard.outgoing(messages)
                    try { return turn(chat, specs, listener::text) } catch (e: AiException) {
                        // "too long" may speak of the tools as well
                        if (Memory.tooLong(e)) throw e
                        if (!call.cancelled && chat.any { m -> m.parts.any { it.picture != null } } && Give.refusesPictures(e)) { messages = Give.unseen(messages).toMutableList(); listener.picturesDropped() }
                        else if (specs.isNotEmpty() && refusesTools(e)) { specs = emptyList(); messages = listener.toolsDropped(messages).toMutableList() }
                        else throw e
                    }
                }
            }
            val reply = try { ask() } catch (e: AiException) {
                if (call.cancelled || !Memory.tooLong(e)) throw e
                messages = (fit(messages, specs, e) ?: throw e).toMutableList()
                if (call.cancelled) return
                ask()
            }
            val calls = if (call.cancelled || last) emptyList() else reply.calls
            listener.answered(reply.text, calls)
            if (calls.isEmpty()) return
            messages += Message(Message.ASSISTANT, reply.text, listener.written(ToolJson.calls(calls)))
            for (c in calls) {
                val spec = specs.firstOrNull { it.name == c.name }
                val line = toolbox.describe(c)
                val decision = when {
                    call.cancelled -> STOPPED
                    spec == null -> Decision.No(ToolResult("No such tool: ${c.name}", true, own = true))
                    else -> guard.check(c, spec)
                }
                val result = when {
                    decision is Decision.No -> decision.result
                    call.cancelled -> STOPPED.result
                    else -> {
                        listener.running(c, line)
                        runCatching { toolbox.run(c, (decision as Decision.Go).scope) }.getOrElse { ToolResult(it.message ?: "The tool failed", true) }
                    }
                }
                messages += listener.result(c, line, result)
            }
            if (call.cancelled) return
            round++
            listener.nextAnswer()
        }
    }
}
