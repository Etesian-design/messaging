package com.bompotis.etesian.messaging.ai

import android.app.Activity
import androidx.appcompat.app.AlertDialog
import com.bompotis.etesian.messaging.access.Access
import com.bompotis.etesian.messaging.access.Capability
import com.bompotis.etesian.messaging.access.Gate
import com.bompotis.etesian.messaging.access.Place
import com.bompotis.etesian.messaging.access.subject
import kotlin.concurrent.thread

/** The one question before an agent may read a conversation with people ([Beside]), wherever the user adds it. */
object BesideAsk {
    /**
     * Asks whether [agent] may read the conversation [key]: where it goes, and that nobody else sees it. [then] runs on the
     * main thread once it is there. Where the user said "Don't allow" before, that is said, with the way to change it.
     */
    fun join(a: Activity, key: String, agent: String, then: () -> Unit) {
        val app = a.applicationContext
        thread(name = "beside-ask") {
            val talk = Ai.talks?.talk(key) ?: return@thread
            val b = AgentStore.get(app, agent)?.let { AgentStore.on(app, it) }
            val near = Beside.near(app, talk, agent)
            fun show(make: AlertDialog.Builder.() -> Unit) = a.runOnUiThread {
                // no other app's window lies over it
                if (!a.isFinishing && !a.isDestroyed) AlertDialog.Builder(a).apply(make).create().also { it.window?.setHideOverlayWindows(true) }.show()
            }
            if (b == null || talk.closed) return@thread show { setMessage(if (talk.closed) R.string.ai_beside_closed else R.string.ai_agent_no_service_note); setPositiveButton(android.R.string.ok, null) }
            val name = b.label; val words = Access.words(app)
            when (near) {
                Gate.Near.HERE -> { if (Beside.join(app, key, agent, talk.kind == Capability.ENCRYPTED)) a.runOnUiThread(then) }
                Gate.Near.MAY -> show {
                    setTitle(app.getString(R.string.ai_beside_q, name))
                    setMessage(listOfNotNull(app.getString(R.string.ai_beside_q_encrypted, name).takeIf { talk.kind == Capability.ENCRYPTED },
                        app.getString(R.string.ai_beside_q_reads, name, Talk.MESSAGES) + " " + words.given(Place.of(b)), app.getString(R.string.ai_beside_q_only_you, name)).joinToString("\n\n"))
                    setPositiveButton(R.string.ai_agents_add_yes) { _, _ -> thread(name = "beside-join") {
                        // what the user was shown is what they said yes to
                        val now = AgentStore.get(app, agent)?.let { AgentStore.on(app, it) }?.subject()
                        if (now == b.subject() && Beside.join(app, key, agent, talk.kind == Capability.ENCRYPTED)) a.runOnUiThread { if (!a.isDestroyed) then() }
                    } }
                    setNegativeButton(android.R.string.cancel, null)
                }
                else -> show {
                    setTitle(app.getString(R.string.ai_beside_no, name))
                    setMessage(if (near == Gate.Near.NOT_THIS_KIND) app.getString(R.string.ai_beside_no_kind, words.capability(talk.kind)) else app.getString(R.string.ai_beside_no_people, words.who(Access.gate.people(b.subject(), talk.kind)).replaceFirstChar { it.lowercase() }))
                    setPositiveButton(R.string.access_backend_row) { _, _ -> Ai.host?.let { a.startActivity(it.access(a, agent)) } }
                    setNegativeButton(android.R.string.cancel, null)
                }
            }
        }
    }
}
