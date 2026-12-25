package com.bompotis.etesian.messaging.access

import com.bompotis.etesian.messaging.ai.ApiStyle
import com.bompotis.etesian.messaging.ai.Backend
import com.bompotis.etesian.messaging.ai.CloudCompanion
import com.bompotis.etesian.messaging.ai.Providers
import com.bompotis.etesian.messaging.ai.Requests

/** Where a model runs: on the phone, on a server of the user's own (at home), or anywhere else. */
enum class Where { PHONE, OWN, ELSEWHERE }

/**
 * Where a model runs and so where what it is given goes. [name]: the company or the server's address; empty for the
 * phone. [through]: the user's own server that hands it on, when there is one.
 */
data class Place(val where: Where, val name: String, val through: String = "") {
    companion object {
        /** Told from the address requests go to, not from what the backend is called. */
        fun of(b: Backend, model: String = b.model): Place {
            if (b.preset.style == ApiStyle.ON_DEVICE) return Place(Where.PHONE, "")
            val host = host(b)
            if (b.provider == Providers.CLOUD_COMPANION) {
                // its gateway names the service before the model: "nous/Hermes-4-70B"
                val at = if (CloudCompanion.viaBridge(b)) "Cloud Companion" else host
                val service = if ('/' in model) model.substringBefore('/') else ""
                if (service.isNotEmpty() && service != Providers.OLLAMA) return Place(Where.ELSEWHERE, CloudCompanion.providers[service] ?: service, at)
                if (CloudCompanion.viaBridge(b)) return Place(Where.OWN, at)
            }
            if (home(host)) {
                // Ollama's own models of this name run at Ollama
                if (model.endsWith("-cloud") || model.endsWith(":cloud")) return Place(Where.ELSEWHERE, "Ollama", host)
                return Place(Where.OWN, host)
            }
            val company = Providers.all.firstOrNull { !it.ownServer && it.defaultUrl.isNotEmpty() && host(it.defaultUrl) == host }
            return Place(Where.ELSEWHERE, company?.name ?: host)
        }

        /** What makes one address another for the rules: scheme, server and port. */
        fun address(b: Backend): String = when {
            b.preset.style == ApiStyle.ON_DEVICE -> "phone"
            CloudCompanion.viaBridge(b) -> CloudCompanion.SCHEME
            else -> runCatching { java.net.URI(Requests.base(b)).let { "${it.scheme}://${it.authority}".lowercase() } }.getOrDefault(Requests.base(b))
        }

        /**
         * What makes one place another for an agent's rules: the address, and behind a server of the user's own that hands
         * on to others (Cloud Companion's gateway, Ollama's cloud) also to whom.
         */
        fun stamp(b: Backend): String {
            val to = if (b.provider == Providers.CLOUD_COMPANION && '/' in b.model) b.model.substringBefore('/') else ""
            val cloud = if (b.preset.style != ApiStyle.ON_DEVICE && (b.model.endsWith("-cloud") || b.model.endsWith(":cloud"))) "cloud" else ""
            return address(b) + listOf(to, cloud).filter { it.isNotEmpty() }.joinToString("") { "#$it" }
        }

        private fun host(b: Backend) = if (CloudCompanion.viaBridge(b)) "" else host(Requests.base(b))
        fun host(url: String): String = runCatching { java.net.URI(url.trim()).host }.getOrNull()?.lowercase()?.trimEnd('.') ?: url

        /** Whether [host] is on the user's own network: a private address, or a name only such a network has. */
        fun home(host: String): Boolean {
            val h = host.removePrefix("[").removeSuffix("]")
            if (h == "localhost" || (h.isNotEmpty() && '.' !in h && ':' !in h)) return true
            if (listOf(".local", ".lan", ".home", ".internal", ".home.arpa", ".localdomain", ".ts.net").any { h.endsWith(it) }) return true
            if (':' in h) return h == "::1" || h.startsWith("fe80:") || h.startsWith("fc") || h.startsWith("fd")
            val p = h.split('.').map { it.toIntOrNull() ?: return false }
            if (p.size != 4) return false
            return p[0] == 10 || p[0] == 127 || (p[0] == 192 && p[1] == 168) || (p[0] == 172 && p[1] in 16..31) ||
                (p[0] == 169 && p[1] == 254) || (p[0] == 100 && p[1] in 64..127)
        }
    }
}

/** The agent a request made from this is of, as the gate knows it. */
fun Backend.subject(): AgentSubject = AgentSubject(agent.ifEmpty { id }, Place.stamp(this), preset.style == ApiStyle.ON_DEVICE,
    OldRules.destination(id, model, Place.address(this)))
