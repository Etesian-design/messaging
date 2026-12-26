package com.bompotis.etesian.messaging.access

import com.bompotis.etesian.messaging.ai.Agents
import com.bompotis.etesian.messaging.ai.Desktop

/** Which capability each way into Messaging needs, for other apps. A way that is not here is closed. */
object Doors {
    const val OPEN_CONVERSATION = "com.bompotis.etesian.messaging.OPEN_CONVERSATION"
    /** The screens for other developers' apps: the same actions with this in them, on a component that is off with the switch. */
    private const val OWN = "com.bompotis.etesian.messaging."
    private const val APPS = OWN + "apps."

    /** The agents API's calls. `cancel` needs none: it only stops a request of the caller's own. */
    fun call(method: String): Capability? = when (method) {
        Agents.ENABLED, Agents.AGENTS, Agents.ANSWER -> Capability.ASSISTANT
        Agents.ASK, Agents.SAVE -> Capability.START_AI
        else -> null
    }

    /** The screens other apps can open. [prompt]: the AI chat is opened to send something at once, as a new chat. */
    fun open(action: String?, prompt: Boolean = false): Capability? = when (action) {
        OPEN_CONVERSATION, Agents.ACTION_SETTINGS -> Capability.OPEN
        Desktop.ACTION_OPEN -> Capability.WORKSPACE
        Agents.ACTION_CHAT -> if (prompt) Capability.START_AI else Capability.OPEN
        else -> null
    }

    /** The action another developer's app uses for [action]. */
    fun forOthers(action: String) = APPS + action.removePrefix(OWN)
    /** The screen meant by [action] as another developer's app gives it; the assistant's settings are not for them. */
    fun fromOthers(action: String?): String? =
        action?.takeIf { it.startsWith(APPS) }?.let { OWN + it.removePrefix(APPS) }?.takeIf { it == OPEN_CONVERSATION || it == Agents.ACTION_CHAT }

    /** An intent URI Messaging made for its own apps, for another developer's. */
    fun forOthersUri(open: String) = open.replaceFirst(";action=$OWN", ";action=$APPS")
}
