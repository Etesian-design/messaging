package com.bompotis.etesian.messaging.ai

import com.bompotis.etesian.messaging.access.Place
import java.util.concurrent.ConcurrentHashMap

/** Whether a model sees pictures: what its service says, or what came of the first one. */
object Sights {
    private const val WAIT_MS = 8_000
    /** What goes through the Companion app in one piece has to stay below what Android hands from app to app. */
    private const val BRIDGE_PICTURE = 110_000
    /** By place and model. */
    private val known = ConcurrentHashMap<String, Boolean>()
    /** Those that were asked and do not say, and when. */
    private val silent = ConcurrentHashMap<String, Long>()

    private fun key(b: Backend) = Place.address(b) + "/" + b.model

    /** Null: nobody knows before one is sent. Not on the main thread. */
    fun ask(b: Backend, call: Call = Call(), get: (Backend, Request, Call) -> String = Client.Http::get): Boolean? {
        // the models that run on the phone are given text alone
        if (b.preset.style == ApiStyle.ON_DEVICE) return false
        val key = key(b)
        known[key]?.let { return it }
        if (System.currentTimeMillis() - (silent[key] ?: 0) < 600_000) return null
        val r = Requests.sight(b) ?: return null
        val c = Call(); val stop: () -> Unit = { c.cancel() }
        call.alsoCancel += stop
        val late = Rooms.later(WAIT_MS.toLong(), stop)
        try {
            val said = Requests.parseSight(get(b, r, c), b.model)
            if (!c.cancelled) { if (said == null) silent[key] = System.currentTimeMillis() else known[key] = said }
            return said
        } catch (e: AiException) { return null } finally { late.cancel(false); call.alsoCancel -= stop }
    }

    /** It refused one. */
    fun refused(b: Backend) { known[key(b)] = false }

    /** How many pictures go with one request there, and how large each may be, in bytes. */
    fun most(b: Backend) = if (CloudCompanion.viaBridge(b)) 2 else Give.PICTURES
    fun size(b: Backend) = if (CloudCompanion.viaBridge(b)) BRIDGE_PICTURE else Int.MAX_VALUE

    internal fun forget() { known.clear(); silent.clear() }
}
