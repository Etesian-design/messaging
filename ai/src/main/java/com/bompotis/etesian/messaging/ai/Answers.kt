package com.bompotis.etesian.messaging.ai

import java.io.IOException
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executor

/**
 * Where a one-shot answer's text goes as it comes: UTF-8 bytes, then exactly one of [close] (the answer is complete,
 * or was cancelled) or [fail] (it could not be made; the message is for the user). [write] throws when the reader is
 * gone. [AgentsProvider] gives a pipe to another app; tests give their own.
 */
interface AnswerSink {
    @Throws(IOException::class) fun write(bytes: ByteArray)
    fun close()
    fun fail(message: String)
}

/** Where a request and its answer are kept while it is written ([ChatEngine.asked]). */
interface Kept {
    fun text(piece: String)
    /** The answer is over: [failure] says why there is none, or not all of it. */
    fun over(failure: String?, stopped: Boolean)
}

/**
 * One-shot answers for other apps ([AgentsProvider]): a question in, the answer's text streamed out, no tools. Each stands
 * alone: the model gets nothing but the question. A request is first made ([prepare], which gives its id), then its
 * stream is opened ([open]) and the model is asked; [cancel] stops it by id, and a reader that goes away (its end of the
 * pipe closed) stops it too, at the next piece. A request never opened is forgotten after [PENDING_MS].
 */
class Answers(
    private val executor: Executor,
    /** The model's answer, streamed: [Client.chat]; tests give a fake. */
    private val ask: (Backend, List<Message>, String, Call, (String) -> Unit) -> Unit =
        { b, messages, model, call, onText -> Client.chat(b, messages, model, call, onText) },
    private val now: () -> Long = { System.currentTimeMillis() },
) {
    companion object {
        /** How long a request waits for its stream to be opened. */
        const val PENDING_MS = 60_000L
        const val NOT_ALLOWED = "Not allowed any longer in Messaging"
        /** The user deleted the conversation it stood in: what came so far must not pass for the answer. */
        const val STOPPED = "Stopped in Messaging"
    }

    private class Pending(val b: Backend, val model: String, val text: String, val at: Long, val owner: String, val keep: ((Call) -> Kept)?)
    private class Running(val call: Call, val owner: String) { @Volatile var left = false }

    private val pending = ConcurrentHashMap<String, Pending>()
    private val running = ConcurrentHashMap<String, Running>()

    /** How many are being answered now. */
    fun active() = running.size

    /**
     * A request to answer [text] with [b] (its key in it) and [model]: its id. Nothing is sent until its stream is
     * opened. Only [owner], the app that asked, may open or cancel it. [keep]: writes down that it is asked now; what
     * cannot be written down is not asked. Null: it is not kept.
     */
    fun prepare(b: Backend, model: String, text: String, owner: String = "", keep: ((Call) -> Kept)? = null): String {
        val t = now()
        pending.entries.removeIf { t - it.value.at > PENDING_MS }
        val id = UUID.randomUUID().toString()
        pending[id] = Pending(b, model, text, t, owner, keep)
        return id
    }

    /**
     * Starts answering request [id], its text to [sink] from a worker. False (and [sink] is left alone) when there is
     * no such request of [owner]'s waiting: an id never given, one opened already (a request is answered once), cancelled
     * or too old. [may] is asked before each piece: once it says no, the answer stops there and fails.
     */
    fun open(id: String?, sink: AnswerSink, owner: String = "", may: () -> Boolean = { true }): Boolean {
        val p = pending[id ?: return false]?.takeIf { it.owner == owner } ?: return false
        if (!pending.remove(id, p)) return false
        if (now() - p.at > PENDING_MS) return false
        val call = Call()
        val r = Running(call, owner).also { running[id] = it }
        executor.execute {
            var failure: String? = null
            var kept: Kept? = null
            try {
                kept = p.keep?.invoke(call)
                ask(p.b, listOf(Message(Message.USER, p.text)), p.model, call) { piece ->
                    if (!call.cancelled && !may()) { failure = NOT_ALLOWED; call.cancel() }
                    if (!call.cancelled) kept?.text(piece)
                    if (!call.cancelled) try { sink.write(piece.toByteArray(Charsets.UTF_8)) } catch (e: IOException) { r.left = true; call.cancel() }
                }
            } catch (e: Exception) {
                if (!call.cancelled) failure = e.message ?: "The answer could not be made"
            }
            if (call.cancelled && !r.left && failure == null) failure = STOPPED
            // gone before the reader is told: once the stream ends, the request is over
            running.remove(id)
            runCatching { kept?.over(failure, call.cancelled) }
            failure?.let { sink.fail(it) } ?: sink.close()
        }
        return true
    }

    /**
     * Stops the answer [id]: its stream ends with what came so far; one not opened yet is dropped. False when there is
     * none of [owner]'s (it ended already).
     */
    fun cancel(id: String?, owner: String = ""): Boolean {
        val p = pending[id ?: return false]
        if (p != null) return p.owner == owner && pending.remove(id, p)
        val r = running[id]?.takeIf { it.owner == owner } ?: return false
        r.left = true
        r.call.cancel()
        return true
    }
}
