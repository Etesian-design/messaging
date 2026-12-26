package com.bompotis.etesian.messaging.ai

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException
import java.io.PipedInputStream
import java.io.PipedOutputStream
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

/** One-shot answers for other apps: the text streams through a pipe as it comes; cancel, a reader that left, a failure. */
class AnswersTest {
    private val b = Backend("b1", Providers.CUSTOM, "Mine", "http://x/v1", "m", key = "k")
    private val pool = Executors.newCachedThreadPool()

    /** A pipe as the provider's: bytes one way; how it ended. */
    private class Pipe : AnswerSink {
        val input = PipedInputStream(64 * 1024)
        private val out = PipedOutputStream(input)
        val ended = CountDownLatch(1)
        @Volatile var failure: String? = null
        @Volatile var closed = false
        override fun write(bytes: ByteArray) { out.write(bytes); out.flush() }
        override fun close() { closed = true; runCatching { out.close() }; ended.countDown() }
        override fun fail(message: String) { failure = message; runCatching { out.close() }; ended.countDown() }
        fun read(n: Int): String { val buf = ByteArray(n); var got = 0; while (got < n) { val r = input.read(buf, got, n - got); if (r < 0) break; got += r }; return String(buf, 0, got, Charsets.UTF_8) }
    }

    /** A model that says what the test feeds it, piece by piece, until told to end. */
    private class Model {
        val pieces = LinkedBlockingQueue<String>()
        @Volatile var call: Call? = null
        @Volatile var asked: List<Message>? = null
        @Volatile var model: String? = null
        val ask: (Backend, List<Message>, String, Call, (String) -> Unit) -> Unit = { _, messages, m, c, onText ->
            call = c; asked = messages; model = m
            while (!c.cancelled) {
                val p = pieces.poll(20, TimeUnit.MILLISECONDS) ?: continue
                if (p == "<end>") break
                if (p == "<fail>") throw AiException("The API key was refused: check it in Settings")
                onText(p)
            }
        }
    }

    @Test fun theAnswerStreamsAsItComes() {
        val model = Model(); val pipe = Pipe()
        val answers = Answers(pool, model.ask)
        val id = answers.prepare(b, "m2", "What is 2+2?")
        // nothing is asked until the stream is opened
        Thread.sleep(50); assertEquals(null, model.call); assertEquals(0, answers.active())
        assertTrue(answers.open(id, pipe))
        // each piece is readable before the next is written: a stream, not the whole answer at the end
        model.pieces += "Four"
        assertEquals("Four", pipe.read(4))
        assertEquals(1, answers.active())
        model.pieces += ", as ever — τέσσερα."
        model.pieces += "<end>"
        assertEquals(", as ever — τέσσερα.", pipe.input.readBytes().toString(Charsets.UTF_8))
        assertTrue(pipe.ended.await(2, TimeUnit.SECONDS))
        assertTrue(pipe.closed); assertNull(pipe.failure)
        assertEquals(listOf(Message(Message.USER, "What is 2+2?")), model.asked); assertEquals("m2", model.model)
        assertEquals(0, answers.active())
        assertFalse(answers.cancel(id))   // it ended already
    }

    /** What is written down of a request, in the order it happens. */
    private class Notes : Kept {
        val said = java.util.Collections.synchronizedList(ArrayList<String>())
        override fun text(piece: String) { said += piece }
        override fun over(failure: String?, stopped: Boolean) { said += "over:$failure:$stopped" }
    }

    @Test fun aRequestIsWrittenDownWhenItIsAskedAndItsAnswerAsItComes() {
        val model = Model(); val pipe = Pipe(); val notes = Notes(); var made = 0
        val answers = Answers(pool, model.ask)
        val id = answers.prepare(b, "m", "News?", keep = { made++; notes })
        Thread.sleep(50); assertEquals(0, made)   // never opened: never asked, so nothing to write down
        assertTrue(answers.open(id, pipe))
        model.pieces += "Two "; model.pieces += "stories"; model.pieces += "<end>"
        assertTrue(pipe.ended.await(2, TimeUnit.SECONDS))
        assertEquals(1, made); assertEquals(listOf("Two ", "stories", "over:null:false"), notes.said)
    }

    @Test fun aFailureAStopAndARefusalAreWrittenDownToo() {
        val answers = { m: Model -> Answers(pool, m.ask) }
        Model().let { m -> val p = Pipe(); val n = Notes(); val a = answers(m); a.open(a.prepare(b, "m", "q", keep = { n }), p)
            m.pieces += "<fail>"; assertTrue(p.ended.await(2, TimeUnit.SECONDS)); assertEquals(listOf("over:The API key was refused: check it in Settings:false"), n.said) }
        Model().let { m -> val p = Pipe(); val n = Notes(); val a = answers(m); val id = a.prepare(b, "m", "q", keep = { n }); a.open(id, p)
            m.pieces += "One"; p.read(3); a.cancel(id); assertTrue(p.ended.await(2, TimeUnit.SECONDS)); assertEquals(listOf("One", "over:null:true"), n.said) }
        // not allowed any longer: what came after that is in neither place
        Model().let { m -> val p = Pipe(); val n = Notes(); val a = answers(m); var may = true; a.open(a.prepare(b, "m", "q", keep = { n }), p) { may }
            m.pieces += "One"; p.read(3); may = false; m.pieces += "Two"; assertTrue(p.ended.await(2, TimeUnit.SECONDS))
            assertEquals(Answers.NOT_ALLOWED, p.failure); assertEquals(listOf("One", "over:${Answers.NOT_ALLOWED}:true"), n.said) }
    }

    @Test fun stoppedByAnotherThanItsAppIsAFailure() {
        val model = Model(); val pipe = Pipe(); val notes = Notes()
        val answers = Answers(pool, model.ask)
        answers.open(answers.prepare(b, "m", "q", keep = { notes }), pipe)
        model.pieces += "Half"; assertEquals("Half", pipe.read(4))
        model.call!!.cancel()   // the user deleted the conversation
        assertTrue(pipe.ended.await(2, TimeUnit.SECONDS)); assertEquals(Answers.STOPPED, pipe.failure); assertFalse(pipe.closed)
        assertEquals("over:${Answers.STOPPED}:true", notes.said.last())
    }

    @Test fun whatCannotBeWrittenDownIsNotAsked() {
        val model = Model(); val pipe = Pipe()
        val answers = Answers(pool, model.ask)
        assertTrue(answers.open(answers.prepare(b, "m", "q", keep = { throw IllegalStateException("The disk is full") }), pipe))
        assertTrue(pipe.ended.await(2, TimeUnit.SECONDS))
        assertEquals("The disk is full", pipe.failure); assertNull(model.call); assertEquals(0, answers.active())
    }

    @Test fun severalRequestsAreAnsweredAtOnce() {
        val answers = { m: Model -> Answers(pool, m.ask) }
        val one = Model(); val two = Model(); val p1 = Pipe(); val p2 = Pipe(); val n1 = Notes(); val n2 = Notes()
        val a = answers(one); val c = answers(two)
        a.open(a.prepare(b, "m", "1", keep = { n1 }), p1); c.open(c.prepare(b, "m", "2", keep = { n2 }), p2)
        two.pieces += "zwei"; two.pieces += "<end>"; assertTrue(p2.ended.await(2, TimeUnit.SECONDS))
        one.pieces += "eins"; one.pieces += "<end>"; assertTrue(p1.ended.await(2, TimeUnit.SECONDS))
        assertEquals(listOf("eins", "over:null:false"), n1.said); assertEquals(listOf("zwei", "over:null:false"), n2.said)
    }

    @Test fun aTitleIsOneShortLine() {
        assertEquals("Summarise 8 stories", Agents.title("  Summarise\n8 \u0000 stories ")); assertEquals("", Agents.title(null))
        assertEquals(Agents.MAX_TITLE, Agents.title("x".repeat(500)).length)
    }

    @Test fun cancelEndsTheStreamWithWhatCame() {
        val model = Model(); val pipe = Pipe()
        val answers = Answers(pool, model.ask)
        val id = answers.prepare(b, "m", "Tell me a long story"); assertTrue(answers.open(id, pipe))
        model.pieces += "Once"
        assertEquals("Once", pipe.read(4))
        assertTrue(answers.cancel(id))
        assertTrue(pipe.ended.await(2, TimeUnit.SECONDS))
        assertTrue(model.call!!.cancelled)
        // nothing more comes, and it is an end, not a failure
        model.pieces += " upon a time"
        assertEquals("", pipe.input.readBytes().toString(Charsets.UTF_8))
        assertTrue(pipe.closed); assertNull(pipe.failure)
        assertEquals(0, answers.active())
        assertFalse(answers.cancel(id)); assertFalse(answers.cancel("no-such")); assertFalse(answers.cancel(null))
    }

    @Test fun aReaderThatLeftStopsTheRequest() {
        val model = Model()
        val ended = CountDownLatch(1)
        val gone = object : AnswerSink {
            override fun write(bytes: ByteArray) = throw IOException("EPIPE")
            override fun close() { ended.countDown() }
            override fun fail(message: String) { throw AssertionError("a reader that left is no failure: $message") }
        }
        val answers = Answers(pool, model.ask)
        assertTrue(answers.open(answers.prepare(b, "m", "hi"), gone))
        model.pieces += "Hel"
        assertTrue(ended.await(2, TimeUnit.SECONDS))
        assertTrue(model.call!!.cancelled)
    }

    @Test fun aFailureIsToldInWordsAfterWhatCame() {
        val model = Model(); val pipe = Pipe()
        val answers = Answers(pool, model.ask)
        assertTrue(answers.open(answers.prepare(b, "m", "hi"), pipe))
        model.pieces += "Hel"; model.pieces += "<fail>"
        assertEquals("Hel", pipe.input.readBytes().toString(Charsets.UTF_8))
        assertTrue(pipe.ended.await(2, TimeUnit.SECONDS))
        assertEquals("The API key was refused: check it in Settings", pipe.failure); assertFalse(pipe.closed)
        assertEquals(0, answers.active())
    }

    @Test fun aRequestIsOpenedOnceAndNotForever() {
        val model = Model(); var clock = 1_000L
        val answers = Answers(pool, model.ask) { clock }
        val untouched = object : AnswerSink {
            override fun write(bytes: ByteArray) = throw AssertionError("not opened")
            override fun close() = throw AssertionError("not opened")
            override fun fail(message: String) = throw AssertionError("not opened")
        }
        assertFalse(answers.open("no-such-id", untouched)); assertFalse(answers.open(null, untouched))
        // opened once: a second reader gets nothing
        val id = answers.prepare(b, "m", "hi"); val pipe = Pipe()
        assertTrue(answers.open(id, pipe)); assertFalse(answers.open(id, untouched))
        model.pieces += "<end>"; assertTrue(pipe.ended.await(2, TimeUnit.SECONDS))
        assertFalse(answers.open(id, untouched))
        // cancelled before it was opened: dropped, nothing is ever asked
        val dropped = answers.prepare(b, "m", "never")
        assertTrue(answers.cancel(dropped)); assertFalse(answers.open(dropped, untouched)); assertFalse(answers.cancel(dropped))
        // one that waited too long is forgotten
        val old = answers.prepare(b, "m", "late")
        clock += Answers.PENDING_MS + 1
        assertFalse(answers.open(old, untouched))
        assertEquals(0, answers.active())
    }

    @Test fun answersRunSideBySide() {
        val one = Model(); val two = Model()
        var n = 0
        val answers = Answers(pool, ask = { b, m, model, c, onText -> (if (synchronized(this) { n++ } == 0) one else two).ask(b, m, model, c, onText) })
        val p1 = Pipe(); val p2 = Pipe()
        val id1 = answers.prepare(b, "m", "first"); assertTrue(answers.open(id1, p1))
        while (one.call == null) Thread.sleep(5)
        val id2 = answers.prepare(b, "m", "second"); assertTrue(answers.open(id2, p2))
        while (two.call == null) Thread.sleep(5)
        assertTrue(id1 != id2); assertEquals(2, answers.active())
        two.pieces += "B"; assertEquals("B", p2.read(1))
        assertTrue(answers.cancel(id1))
        assertTrue(p1.ended.await(2, TimeUnit.SECONDS))
        assertFalse(two.call!!.cancelled)
        two.pieces += "<end>"; assertTrue(p2.ended.await(2, TimeUnit.SECONDS))
    }

    @Test fun aRequestIsItsAppsOwn() {
        val model = Model(); val answers = Answers(pool, model.ask)
        val id = answers.prepare(b, "m", "mine", "app:a@1#1")
        val other = Pipe()
        assertFalse(answers.open(id, other, "app:b@1#1")); assertFalse(answers.cancel(id, "app:b@1#1"))
        val pipe = Pipe()
        assertTrue(answers.open(id, pipe, "app:a@1#1")); assertFalse(answers.cancel(id, "app:b@1#1"))
        assertTrue(answers.cancel(id, "app:a@1#1")); assertTrue(pipe.ended.await(5, TimeUnit.SECONDS))
    }

    @Test fun anAnswerUnderWayEndsWhenItIsNoLongerAllowed() {
        val model = Model(); val answers = Answers(pool, model.ask); val pipe = Pipe()
        val may = java.util.concurrent.atomic.AtomicBoolean(true)
        assertTrue(answers.open(answers.prepare(b, "m", "hi", "a"), pipe, "a") { may.get() })
        model.pieces += "One"; assertEquals("One", pipe.read(3))
        may.set(false); model.pieces += "Two"
        assertTrue(pipe.ended.await(5, TimeUnit.SECONDS))
        assertEquals(Answers.NOT_ALLOWED, pipe.failure); assertEquals("", pipe.read(3)); assertTrue(model.call!!.cancelled)
    }
}

/** The agents API's parts that need no phone. */
class AgentsTest {
    @Test fun openIntentNamesTheChatAndTheMessage() {
        assertEquals("intent:#Intent;action=com.bompotis.etesian.messaging.AI_CHAT;package=com.bompotis.etesian.messaging;l.chat=7;l.message=42;end",
            Agents.openUri("com.bompotis.etesian.messaging", 7, 42))
        assertEquals("intent:#Intent;action=com.bompotis.etesian.messaging.AI_CHAT;package=com.android.messaging;l.chat=7;end",
            Agents.openUri("com.android.messaging", 7))
    }

    @Test fun aSearchRowHasEveryColumn() {
        val h = Hit(Chat(7, "Dinner ideas", "b1", "m", 10, 2000), 42, "…a quick pasta…")
        val row = Agents.searchRow(0, h, "Open WebUI", "com.android.messaging")
        assertEquals(Agents.SEARCH_COLUMNS.size, row.size)
        assertEquals(listOf<Any?>(0L, 7L, 42L, "Dinner ideas", "…a quick pasta…", 2000L, "Open WebUI"), row.toList().dropLast(1))
        assertTrue((row.last() as String).contains("l.chat=7;l.message=42;"))
    }

    @Test fun anAnswersStreamIsNamedByItsRequest() {
        assertEquals("content://com.android.messaging.agents/answers/abc-1", Agents.answerUri("com.android.messaging.agents", "abc-1"))
    }

    @Test fun limits() {
        assertEquals(8, Agents.limit(null)); assertEquals(8, Agents.limit("x")); assertEquals(1, Agents.limit("0")); assertEquals(50, Agents.limit("900"))
    }
}
