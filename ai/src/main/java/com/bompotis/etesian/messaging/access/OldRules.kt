package com.bompotis.etesian.messaging.access

/**
 * The rules from before there were agents: kept for each AI service (`service:<id>`) and for single models of it
 * (`model:<id>/<model>`), a model's own over its service's. Only read to give an agent what its model had
 * ([com.bompotis.etesian.messaging.ai.Moving]).
 */
object OldRules {
    private const val SERVICE = "service:"
    private const val MODEL = "model:"

    /** The models of [service] the user decided something about, one by one. */
    fun models(all: Map<String, Entry>, service: String): List<String> =
        all.filter { it.key.startsWith("$MODEL$service/") && !empty(it.value) }.map { it.key.removePrefix("$MODEL$service/") }.filter { it.isNotEmpty() }.sorted()

    fun empty(e: Entry) = e.rules.isEmpty() && e.people.isEmpty() && e.task.isEmpty() && e.aids == Aids.NONE

    /** Whether [key] is an old rule of one of [services]. */
    fun of(key: String, services: Set<String>): Boolean = when {
        key.startsWith(SERVICE) -> key.removePrefix(SERVICE) in services
        key.startsWith(MODEL) -> key.removePrefix(MODEL).substringBefore('/') in services
        else -> false
    }

    /** What results and answers were marked with then ([com.bompotis.etesian.messaging.ai.ToolJson.by]). */
    fun destination(service: String, model: String, address: String) = "$MODEL$service/$model@$address"

    /**
     * What held for [model] of [service] at [address], as the entry of the agent [who]: a yes, and "everyone", only when
     * they were given for that address; a no and a limit in any case. New messages were a model's own to act on.
     */
    fun entry(all: Map<String, Entry>, service: String, model: String, address: String, who: AgentSubject, name: String): Entry {
        val own = all["$MODEL$service/$model"]; val whole = all[SERVICE + service]
        fun rule(e: Entry?, c: Capability) = e?.rules?.get(c)?.takeIf { e.stamp == address || it == Rule.DENY }
        fun people(e: Entry?, c: Capability) = e?.people?.get(c)?.takeIf { e.stamp == address || it.kind != People.Kind.EVERYONE }
        val caps = Capability.entries.filter { it.models }
        val rules = caps.mapNotNull { c -> (rule(own, c) ?: rule(whole, c)?.takeIf { c != Capability.NEWS || it == Rule.DENY })?.let { c to it } }.toMap()
        val whose = caps.mapNotNull { c -> (people(own, c) ?: people(whole, c))?.let { c to it } }.toMap()
        val aids = own?.aids?.takeIf { own.stamp == address }
            ?.let { a -> if (rules[Capability.NEWS] == Rule.ALLOW) a else a.copy(alone = emptyList()) } ?: Aids.NONE
        return Entry(who.stamp, name = name, rules = rules, people = whose, task = own?.task.orEmpty(), aids = aids)
    }
}
