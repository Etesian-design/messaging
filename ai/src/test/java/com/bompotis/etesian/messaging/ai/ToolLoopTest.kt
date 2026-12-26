package com.bompotis.etesian.messaging.ai

import com.bompotis.etesian.messaging.access.Decision
import com.bompotis.etesian.messaging.access.Guard
import com.bompotis.etesian.messaging.access.Scope
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** The tool loop with a scripted model and fake tools. */
class ToolLoopTest {
    private val b = Backend("b", Providers.OPENAI, "O", "", "gpt")
    private val log = ArrayList<String>()

    private inner class Box : Toolbox {
        override fun specs() = listOf(ToolSpec("look", "Look", ToolSpec.schema(emptyMap())), ToolSpec("open", "Open", ToolSpec.schema(emptyMap()), confirm = true))
        override fun run(call: ToolCall, scope: Scope): ToolResult { log += "ran ${call.name}"; return ToolResult("${call.name} done") }
        override fun describe(call: ToolCall) = "line ${call.name}"
    }

    /** Asks before a tool that confirms. */
    private inner class G(val yes: Boolean = true) : Guard {
        override fun offers(spec: ToolSpec) = true
        override fun check(call: ToolCall, spec: ToolSpec): Decision {
            if (!spec.confirm) return Decision.Go(Scope.NONE)
            log += "ask ${call.name}"
            return if (yes) Decision.Go(Scope.NONE) else Decision.No(ToolResult("The user did not allow this", true))
        }
        override fun outgoing(messages: List<Message>) = messages
    }

    private inner class L : ToolLoop.Listener {
        override fun text(piece: String) { log += "text $piece" }
        override fun answered(text: String, calls: List<ToolCall>) { log += "answered $text ${calls.map { it.name }}" }
        override fun result(call: ToolCall, line: String, result: ToolResult): Message { log += "result ${call.name} ${result.isError}"; return ToolJson.result(call, result, line) }
        override fun nextAnswer() { log += "next" }
        override fun toolsDropped(messages: List<Message>): List<Message> { log += "dropped"; return messages }
        override fun picturesDropped() { log += "unseen" }
    }

    @Test fun callsRunAndResultsGoBack() {
        val seen = ArrayList<List<Message>>()
        val script = ArrayDeque(listOf(Reply("", listOf(ToolCall("1", "look", "{}"), ToolCall("2", "open", "{}"))), Reply("All done")))
        ToolLoop(b, "gpt", Box(), Call(), L(), G()) { ms, tools, onText ->
            seen += ms.toList(); assertEquals(2, tools.size)
            script.removeFirst().also { r -> if (r.text.isNotEmpty()) onText(r.text) }
        }.run(listOf(Message(Message.USER, "go")))
        assertEquals(listOf("answered  [look, open]", "ran look", "result look false", "ask open", "ran open", "result open false",
            "next", "text All done", "answered All done []"), log)
        val second = seen[1]
        assertEquals(listOf(Message.USER, Message.ASSISTANT, Message.TOOL, Message.TOOL), second.map { it.role })
        assertEquals("look done", second[2].content)
    }

    @Test fun deniedToolIsNotRun() {
        val script = ArrayDeque(listOf(Reply("", listOf(ToolCall("2", "open", "{}"))), Reply("ok")))
        var results: List<Message> = emptyList()
        ToolLoop(b, "gpt", Box(), Call(), L(), G(yes = false)) { ms, _, _ -> results = ms; script.removeFirst() }.run(listOf(Message(Message.USER, "go")))
        assertTrue("ran open" !in log)
        assertTrue(ToolJson.of(results.last())!!.second)
        assertEquals("The user did not allow this", results.last().content)
    }

    @Test fun roundCapStopsALoopingModel() {
        var turns = 0
        ToolLoop(b, "gpt", Box(), Call(), L(), G()) { _, _, _ -> turns++; Reply("", listOf(ToolCall("$turns", "look", "{}"))) }
            .run(listOf(Message(Message.USER, "go")))
        assertEquals(ToolLoop.MAX_ROUNDS, turns)
        assertEquals(ToolLoop.MAX_ROUNDS - 1, log.count { it == "ran look" })
    }

    @Test fun serverRefusingToolsIsAskedAgainWithout() {
        val offered = ArrayList<Int>()
        ToolLoop(b, "gpt", Box(), Call(), L(), G()) { _, tools, _ ->
            offered += tools.size
            if (tools.isNotEmpty()) throw AiException("bad", 400, "registry.ollama.ai/library/x does not support tools")
            Reply("plain")
        }.run(listOf(Message(Message.USER, "go")))
        assertEquals(listOf(2, 0), offered)
        assertTrue("dropped" in log)
    }

    @Test fun otherErrorsAreNotRetried() {
        var n = 0
        val e = runCatching { ToolLoop(b, "gpt", Box(), Call(), L(), G()) { _, _, _ -> n++; throw AiException("no", 401, "bad key") }.run(listOf(Message(Message.USER, "go"))) }
        assertTrue(e.exceptionOrNull() is AiException); assertEquals(1, n)
    }

    @Test fun backendWithoutToolsOffersNone() {
        ToolLoop(b.copy(tools = false), "gpt", Box(), Call(), L(), G()) { _, tools, _ -> assertTrue(tools.isEmpty()); Reply("x") }.run(listOf(Message(Message.USER, "go")))
    }

    @Test fun cancelledStopsBeforeRunningTools() {
        val c = Call()
        ToolLoop(b, "gpt", Box(), c, L(), G()) { _, _, _ -> c.cancel(); Reply("", listOf(ToolCall("1", "look", "{}"))) }.run(listOf(Message(Message.USER, "go")))
        assertTrue("ran look" !in log)
    }

    @Test fun aToolTheGuardDoesNotOfferIsNeitherOfferedNorRun() {
        val script = ArrayDeque(listOf(Reply("", listOf(ToolCall("1", "open", "{}"))), Reply("ok")))
        val g = object : Guard by G() { override fun offers(spec: ToolSpec) = spec.name != "open" }
        ToolLoop(b, "gpt", Box(), Call(), L(), g) { _, tools, _ -> assertEquals(listOf("look"), tools.map { it.name }); script.removeFirst() }
            .run(listOf(Message(Message.USER, "go")))
        assertTrue("ran open" !in log)
    }

    @Test fun theModelGetsTheChatAsTheGuardLeavesIt() {
        val g = object : Guard by G() { override fun outgoing(messages: List<Message>) = messages.map { it.copy(content = "x") } }
        ToolLoop(b, "gpt", Box(), Call(), L(), g) { ms, _, _ -> assertEquals(listOf("x"), ms.map { it.content }); Reply("ok") }
            .run(listOf(Message(Message.USER, "secret")))
    }

    // ---- too long ----

    private val long = AiException("The server did not accept the request", 400, "maximum context length is 10 tokens: 4 in the messages, 8 in the functions")

    @Test fun tooLongIsMadeShorterAndAskedOnceMore() {
        val sent = ArrayList<List<String>>()
        ToolLoop(b, "gpt", Box(), Call(), L(), G(), fit = { m, _, e -> if (e == null) null else m.takeLast(1) }) { ms, tools, _ ->
            assertTrue(tools.isNotEmpty()); sent += ms.map { it.content }; if (ms.size > 1) throw long; Reply("ok")
        }.run(listOf(Message(Message.USER, "old"), Message(Message.ASSISTANT, "x"), Message(Message.USER, "new")))
        assertEquals(listOf(listOf("old", "x", "new"), listOf("new")), sent)
    }

    @Test fun stillTooLongOrNothingShorterIsAnError() {
        var n = 0
        fun run(fit: (List<Message>, List<ToolSpec>, AiException?) -> List<Message>?) = runCatching {
            ToolLoop(b, "gpt", Box(), Call(), L(), G(), fit = fit) { _, _, _ -> n++; throw long }.run(listOf(Message(Message.USER, "new")))
        }.exceptionOrNull()
        assertEquals(long, run { _, _, _ -> null }); assertEquals(1, n)
        assertEquals(long, run { m, _, e -> m.takeIf { e != null } }); assertEquals(3, n)
    }

    @Test fun whatIsShorterBeforehandIsWhatIsSent() {
        ToolLoop(b, "gpt", Box(), Call(), L(), G(), fit = { m, _, _ -> m.drop(1) }) { ms, _, _ -> assertEquals(1, ms.size); Reply("ok") }
            .run(listOf(Message(Message.USER, "old"), Message(Message.USER, "new")))
    }
}
