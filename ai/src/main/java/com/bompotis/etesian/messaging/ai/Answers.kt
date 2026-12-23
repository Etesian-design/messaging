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

/**
 * One-shot answers for other apps ([AgentsProvider]): a question in, the answer's text streamed out, no tools, nothing
 * saved. A request is first made ([prepare], which gives its id), then its stream is opened ([open]) and the model is
 * asked; [cancel] stops it by id, and a reader that goes away (its end of the pipe closed) stops it too, at the next
 * piece. A request never opened is forgotten after [PENDING_MS].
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
    }

    private class Pending(val b: Backend, val model: String, val text: String, val at: Long)

    private val pending = ConcurrentHashMap<String, Pending>()
    private val running = ConcurrentHashMap<String, Call>()

    /** How many are being answered now. */
    fun active() = running.size

    /** A request to answer [text] with [b] (its key in it) and [model]: its id. Nothing is sent until its stream is opened. */
    fun prepare(b: Backend, model: String, text: String): String {
        val t = now()
        pending.entries.removeIf { t - it.value.at > PENDING_MS }
        val id = UUID.randomUUID().toString()
        pending[id] = Pending(b, model, text, t)
        return id
    }

    /**
     * Starts answering request [id], its text to [sink] from a worker. False (and [sink] is left alone) when there is
     * no such request waiting: an id never given, one opened already (a request is answered once), cancelled or too old.
     */
    fun open(id: String?, sink: AnswerSink): Boolean {
        val p = pending.remove(id ?: return false) ?: return false
        if (now() - p.at > PENDING_MS) return false
        val call = Call()
        running[id] = call
        executor.execute {
            var failure: String? = null
            try {
                ask(p.b, listOf(Message(Message.USER, p.text)), p.model, call) { piece ->
                    if (!call.cancelled) try { sink.write(piece.toByteArray(Charsets.UTF_8)) } catch (e: IOException) { call.cancel() }
                }
            } catch (e: Exception) {
                if (!call.cancelled) failure = e.message ?: "The answer could not be made"
            }
            // gone before the reader is told: once the stream ends, the request is over
            running.remove(id)
            failure?.let { sink.fail(it) } ?: sink.close()
        }
        return true
    }

    /**
     * Stops the answer [id]: its stream ends with what came so far; one not opened yet is dropped. False when there is
     * none (it ended already).
     */
    fun cancel(id: String?): Boolean {
        if (pending.remove(id ?: return false) != null) return true
        val call = running[id] ?: return false
        call.cancel()
        return true
    }
}
