package com.bompotis.etesian.messaging.access

import android.content.Context
import com.bompotis.etesian.messaging.ai.Backend
import com.bompotis.etesian.messaging.ai.ChatEngine
import com.bompotis.etesian.messaging.ai.CloudCompanion
import com.bompotis.etesian.messaging.ai.LocalCatalogue
import com.bompotis.etesian.messaging.ai.R

/** The rules, questions and history in words, the same everywhere. */
class AccessWords(private val ctx: Context) {
    private fun s(id: Int, vararg a: Any): String = ctx.getString(id, *a)

    fun rule(r: Rule) = s(when (r) { Rule.ALLOW -> R.string.access_allow; Rule.ASK -> R.string.access_ask; Rule.DENY -> R.string.access_deny })

    /** "Search your texts". */
    fun capability(c: Capability) = s(when (c) {
        Capability.TEXTS -> R.string.access_texts
        Capability.CHATS -> R.string.access_chats
        Capability.ENCRYPTED -> R.string.access_encrypted
        Capability.SEND -> R.string.access_send
        Capability.NEWS -> R.string.access_new_messages
        Capability.CONVERSATIONS -> R.string.access_conversations
        Capability.OPEN -> R.string.access_open
        Capability.ASSISTANT -> R.string.access_assistant
        Capability.START_AI -> R.string.access_start_ai
        Capability.AI_CHATS -> R.string.access_ai_chats
        Capability.WORKSPACE -> R.string.access_workspace
        Capability.PHONE -> R.string.access_phone
        Capability.FEATURES -> R.string.access_features
        Capability.MCP -> R.string.access_mcp
        Capability.LEAVE -> R.string.access_leave
    })

    /** What needs saying beside the name; null when the name says it all. */
    fun note(c: Capability, r: Rule, model: Boolean): String? = when {
        c == Capability.SEND && r == Rule.ASK -> s(R.string.access_send_ask_note)
        c == Capability.SEND && r == Rule.ALLOW -> s(if (model) R.string.access_send_allow_note else R.string.access_send_allow_app)
        c == Capability.NEWS && r == Rule.ALLOW -> s(R.string.access_new_messages_note)
        c == Capability.CONVERSATIONS -> s(R.string.access_conversations_note)
        c == Capability.WORKSPACE -> s(R.string.access_workspace_note)
        c == Capability.PHONE -> s(R.string.access_phone_note)
        c == Capability.FEATURES -> s(R.string.access_features_note)
        c == Capability.MCP && r == Rule.ASK -> s(R.string.access_mcp_ask_note)
        c == Capability.MCP && r == Rule.ALLOW -> s(R.string.access_mcp_allow_note)
        c == Capability.LEAVE -> s(R.string.access_leave_note)
        c == Capability.ENCRYPTED && model -> s(R.string.access_encrypted_note)
        else -> null
    }

    fun list(caps: Set<Capability>, between: String = "\n") = Capability.entries.filter { it in caps }.map { capability(it) }
        .mapIndexed { n, w -> if (n == 0 || between == "\n") w else w.replaceFirstChar { it.lowercase() } }.joinToString(between)

    /** The same for a question, with whose messages: "Search your texts (saved contacts)". */
    fun listWhose(caps: Set<Capability>, whose: (Capability) -> List<People>) = Capability.entries.filter { it in caps }.joinToString("\n") { c ->
        if (c !in Capability.MESSAGES) capability(c)
        else s(R.string.access_from, capability(c), whose(c).ifEmpty { listOf(People.EVERYONE) }.joinToString(s(R.string.access_and)) { p ->
            who(p).let { if (p.kind == People.Kind.CHOSEN && p.chosen.isNotEmpty()) it else it.replaceFirstChar { c -> c.lowercase() } }
        })
    }

    fun people(k: People.Kind) = s(when (k) {
        People.Kind.EVERYONE -> R.string.access_everyone
        People.Kind.SAVED -> R.string.access_saved
        People.Kind.UNKNOWN -> R.string.access_unknown
        People.Kind.CHOSEN -> R.string.access_chosen
    })

    /** "Saved contacts", or the names of those chosen. */
    fun who(p: People) = when {
        p.kind != People.Kind.CHOSEN -> people(p.kind)
        p.chosen.isEmpty() -> s(R.string.access_nobody)
        p.chosen.size <= 3 -> p.chosen.joinToString(", ") { it.name }
        else -> ctx.resources.getQuantityString(R.plurals.access_names_and_others, p.chosen.size - 2,
            p.chosen.take(2).joinToString(", ") { it.name }, p.chosen.size - 2)
    }

    /** What needs saying beside the choice of people for [who]; null when nothing does. */
    fun peopleNote(who: Subject, c: Capability, p: People): String? = when {
        p.kind == People.Kind.EVERYONE -> null
        c == Capability.SEND -> if (ContactCards.readable(ctx)) null else s(R.string.access_no_contacts_send)
        !ContactCards.readable(ctx) -> s(R.string.access_no_contacts)
        // not said of an app that has every text, or each new message, from Android
        c == Capability.TEXTS && p.kind == People.Kind.SAVED -> s(R.string.access_saved_codes).takeIf { (who as? AppSubject)?.let { around(it.pkg) } == null }
        c != Capability.TEXTS && p.kind != People.Kind.UNKNOWN -> s(R.string.access_saved_chats)
        c != Capability.TEXTS -> s(R.string.access_unknown_chats)
        else -> null
    }

    /** An app by the name it shows on this phone. Apps that share a user id share the access: that is said. */
    fun app(a: AppSubject): String {
        val pm = ctx.packageManager
        val name = runCatching { pm.getApplicationInfo(a.pkg, 0).loadLabel(pm).toString() }.getOrNull()
            ?.replace(Regex("\\s+"), " ")?.trim()?.take(60)?.ifEmpty { null } ?: a.pkg
        if (a.shared.isEmpty()) return name
        val others = runCatching { pm.getPackagesForUid(pm.getApplicationInfo(a.pkg, 0).uid)!!.size - 1 }.getOrDefault(0)
        return if (others > 0) ctx.resources.getQuantityString(R.plurals.access_app_and_others, others, name, others) else name
    }

    /** What an agent runs on: "gpt-5 · OpenAI", or what is missing. [service]: [Backend] as it is set up, without the agent. */
    fun model(service: Backend?, model: String): String {
        if (service == null) return s(R.string.ai_agent_no_service)
        val name = LocalCatalogue.of(model)?.name ?: CloudCompanion.modelName(service, model)
        return if (name.isEmpty()) s(R.string.ai_agent_no_model) + " · " + service.label else name + " · " + service.label
    }

    /** What Android itself gives [pkg] of the texts, past the choices made here: told beside them. Null when nothing. */
    fun around(pkg: String): String? = listOfNotNull(
        s(R.string.access_android_sms).takeIf { Access.readsSms(ctx, pkg) },
        s(R.string.access_android_notifications).takeIf { Access.readsNotifications(ctx, pkg) }).joinToString("\n").ifEmpty { null }

    // ---- where an agent's model runs ----

    fun runs(p: Place): String = when {
        p.where == Where.PHONE -> s(R.string.access_runs_phone)
        p.where == Where.OWN -> s(R.string.access_runs_own, p.name)
        p.through.isNotEmpty() -> s(R.string.access_runs_through, p.name, p.through)
        else -> s(R.string.access_runs_at, p.name)
    }

    fun sent(p: Place): String = when {
        p.where == Where.PHONE -> s(R.string.access_sent_phone)
        p.where == Where.OWN -> s(R.string.access_sent_own, p.name)
        p.through.isNotEmpty() -> s(R.string.access_sent_through, p.name, p.through)
        else -> s(R.string.access_sent_to, p.name)
    }

    /** Where messages go that the user gives an agent once. */
    fun given(p: Place): String = when {
        p.where == Where.PHONE -> s(R.string.access_given_phone)
        p.where == Where.OWN -> s(R.string.access_given_own, p.name)
        p.through.isNotEmpty() -> s(R.string.access_given_through, p.name, p.through)
        else -> s(R.string.access_given_to, p.name)
    }

    /** What acting on new messages means for [p]: where each goes, and that it may cost. */
    fun arrives(p: Place): String = when {
        p.where == Where.PHONE -> s(R.string.access_news_phone)
        p.where == Where.OWN -> s(R.string.access_news_own, p.name)
        p.through.isNotEmpty() -> s(R.string.access_news_through, p.name, p.through)
        else -> s(R.string.access_news_to, p.name)
    }

    // ---- questions ----

    /** The row an app shows to lead to the question. */
    fun row(q: Question): String = s(R.string.access_row, app(q.app), list(q.caps, ", ").replaceFirstChar { it.lowercase() })

    /** Whether an agent of a group, called [name], may have what [other] wrote after it had read [caps]. */
    fun hand(name: String, other: String, caps: Set<Capability>, b: Backend) = ChatEngine.Ask(s(R.string.access_q_hand, name, other),
        listOf(s(R.string.access_q_hand_read, other, list(caps, ", ")), name + ": " + runs(Place.of(b)), s(R.string.access_q_hand_for)).joinToString("\n"), false)

    /** Whether an agent called [name] may have what the user gave before it was there, or ran where it does: [files], by name, and what was made from them. */
    fun give(name: String, files: List<String>, b: Backend) = ChatEngine.Ask(ctx.resources.getQuantityString(R.plurals.access_q_give, files.size, name, files.size),
        listOf(names(files), name + ": " + runs(Place.of(b)), s(R.string.access_q_give_for)).joinToString("\n"), false)

    /** Whether an agent called [name], which runs somewhere else than when the user put it in, may have what is in the workspace: [there], by name. */
    fun workspace(name: String, there: List<String>, b: Backend) = ChatEngine.Ask(s(R.string.access_q_workspace, name),
        listOf(names(there), s(R.string.access_q_workspace_moved, name), name + ": " + runs(Place.of(b)), s(R.string.access_q_workspace_for)).joinToString("\n"), false)

    /** "“a.pdf”, “b.jpg” and 3 more". */
    fun names(all: List<String>): String = all.asReversed().distinct().let { files -> files.take(3).joinToString(", ") { "“$it”" }.let { if (files.size <= 3) it else ctx.resources.getQuantityString(R.plurals.access_and_more, files.size - 3, it, files.size - 3) } }

    /**
     * The question in a chat before a tool runs. [recipient]: who else is sent what the call is given; [line]: what it does.
     * In a group, [name]: the agent that wants it, and [by]: the one that asked it to.
     */
    fun ask(q: ToolQuestion, b: Backend, origin: AppSubject?, recipient: String?, line: String, name: String = "", by: String = ""): ChatEngine.Ask {
        val who = listOfNotNull(if (name.isEmpty()) null else if (by.isEmpty()) name else s(R.string.access_q_asked_by, name, by),
            (q.after - by).takeIf { it.isNotEmpty() }?.let { s(R.string.access_q_after, it.joinToString(", ")) },
            q.files.takeIf { it.isNotEmpty() }?.let { s(R.string.access_q_read, names(it)) },
            q.apps.takeIf { it.isNotEmpty() }?.let { s(R.string.access_q_read_app, it.joinToString(", ")) })
        if (q.to != null) return ChatEngine.Ask(s(R.string.access_q_send, q.to.name), (who + address(q.to) + cautions(q.cautions) +
            listOfNotNull(origin?.let { s(R.string.access_q_started, app(it)) })).joinToString("\n"), false, Sending.text(q.call.args().optString("text")))
        val search = q.spec.capability == Capability.TEXTS || q.spec.capability == Capability.PHONE
        val title = when {
            search -> s(R.string.access_q_search, q.call.args().optString("query").take(200))
            recipient != null -> s(R.string.access_q_mcp, q.spec.name.substringAfter("__"), recipient)
            else -> s(R.string.access_q_do, line.take(500))
        }
        val detail = who + listOfNotNull(
            listWhose(q.caps) { q.whose[it].orEmpty() }.takeIf { search },
            sent(Place.of(b)).takeIf { search },
            recipient?.let { s(R.string.access_q_mcp_sent, q.call.arguments.ifBlank { "{}" }.take(600)) },
            origin?.let { s(R.string.access_q_started, app(it)) })
        return ChatEngine.Ask(title, detail.joinToString("\n"), q.always)
    }

    /** "+30 210 123 · SMS", and whether it goes encrypted. */
    fun address(to: Recipient) = listOfNotNull(to.address, to.network, s(R.string.access_q_send_encrypted).takeIf { to.kind == Capability.ENCRYPTED }).joinToString(" · ")

    /** Why a message is asked about, for what the rule does not say. */
    fun cautions(c: Set<Caution>, app: Boolean = false) = c.sorted().map { s(when (it) {
        Caution.COSTS -> R.string.access_send_costs
        Caution.SHORT -> R.string.access_send_short
        Caution.ABROAD -> R.string.access_send_abroad
        Caution.COUNTRY -> R.string.access_send_country
        Caution.GUESSED -> R.string.access_send_guessed
        Caution.SEVERAL -> R.string.access_send_several
        Caution.READ -> if (app) R.string.access_send_read_app else R.string.access_send_read
        Caution.OUTSIDE -> R.string.access_send_outside
        Caution.MANY -> R.string.access_send_many
    }) }

    // ---- another developer's app that asks ----

    /** What the user should know before letting it in: only what applies to what it asks for. */
    fun warnings(caps: Set<Capability>): List<String> {
        val reads = caps.any { it in Capability.MESSAGES || it == Capability.CONVERSATIONS || it == Capability.AI_CHATS }
        return listOfNotNull(
            s(R.string.access_warn_codes).takeIf { Capability.TEXTS in caps },
            s(R.string.access_warn_read).takeIf { reads && Capability.TEXTS !in caps },
            s(R.string.access_warn_sent).takeIf { reads },
            s(R.string.access_warn_send).takeIf { Capability.SEND in caps },
            s(R.string.access_warn_news).takeIf { Capability.NEWS in caps },
            s(R.string.access_warn_cost).takeIf { Capability.ASSISTANT in caps || Capability.START_AI in caps },
            s(R.string.access_warn_encrypted).takeIf { Capability.ENCRYPTED in caps })
    }
}
