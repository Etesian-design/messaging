package com.bompotis.etesian.messaging.ai

import com.bompotis.etesian.messaging.access.Place
import com.bompotis.etesian.messaging.access.Where
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/** How many tokens a model holds: what its service says, else a careful guess. Asked for only once a conversation needs it. */
object Rooms {
    private const val WAIT_MS = 8_000L
    /** By place and model; 0: it was asked and does not say. */
    private val known = ConcurrentHashMap<String, Int>()
    private val timer by lazy { Executors.newSingleThreadScheduledExecutor { r -> Thread(r, "messaging-rooms").apply { isDaemon = true } } }

    /** What every model of this kind of service holds, or nearly every one, as people set them up. */
    fun careful(b: Backend): Int = when {
        // some model files say it in their name: "…_ekv1280.litertlm"
        b.preset.style == ApiStyle.ON_DEVICE -> Regex("ekv(\\d{3,6})").find(b.model)?.groupValues?.get(1)?.toInt() ?: 4096
        b.provider == Providers.OLLAMA -> 4096
        Place.of(b).where == Where.OWN -> 8192
        else -> 32_000
    }

    internal fun later(ms: Long, f: () -> Unit) = timer.schedule(f, ms, TimeUnit.MILLISECONDS)

    /** What the service says; null when it does not, or cannot be asked now. */
    fun ask(b: Backend, call: Call, get: (Backend, Request, Call) -> String = Client.Http::get): Int? {
        val key = Place.address(b) + "/" + b.model
        known[key]?.let { return it.takeIf { n -> n > 0 } }
        val r = Requests.room(b) ?: return null
        val c = Call()
        val stop: () -> Unit = { c.cancel() }
        call.alsoCancel += stop
        val late = timer.schedule(stop, WAIT_MS, TimeUnit.MILLISECONDS)
        try {
            val said = Requests.parseRoom(get(b, r, c), b.model)
            // Ollama loads a model again with another room when its owner says so, and tells only of loaded ones
            if (!call.cancelled && b.provider != Providers.OLLAMA) known[key] = said ?: 0
            return said
        } catch (e: AiException) { return null } finally { late.cancel(false); call.alsoCancel -= stop }
    }

    internal fun forget() = known.clear()
}
