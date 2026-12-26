package com.bompotis.etesian.messaging.access

import android.app.Activity
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.text.format.DateUtils
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.preference.ListPreference
import androidx.preference.Preference
import androidx.preference.PreferenceCategory
import androidx.preference.PreferenceFragmentCompat
import androidx.preference.PreferenceGroup
import androidx.preference.SwitchPreferenceCompat
import com.bompotis.etesian.messaging.ai.AgentStore
import com.bompotis.etesian.messaging.ai.Ai
import com.bompotis.etesian.messaging.ai.Backend
import com.bompotis.etesian.messaging.ai.Mcp
import com.bompotis.etesian.messaging.ai.PhoneAgenda
import com.bompotis.etesian.messaging.ai.R
import java.util.concurrent.Executors

/**
 * What other apps and the user's agents may do with Messaging, as pages of its settings (as the assistant's are:
 * [com.bompotis.etesian.messaging.ai.AiSettingsFragment]): Etesian's apps, other developers' (with the switch that lets them in),
 * the agents, and the recent uses. One fragment per page ([page]: "access", "app:<package>",
 * "agent:<id>", "chosen:<capability>:<one of these>" for its chosen contacts,
 * "tools:<an agent>" for the tools it may use when a message arrives, "recent");
 * the host activity only shows it.
 */
class AccessFragment : PreferenceFragmentCompat() {
    companion object {
        private const val PAGE = "page"
        const val MAIN = "access"
        private const val CHOSEN = "chosen:"
        private const val TOOLS = "tools:"
        fun page(id: String) = AccessFragment().apply { arguments = Bundle().apply { putString(PAGE, id) } }
        private val io = Executors.newSingleThreadExecutor()
        fun agent(id: String) = page(AgentSubject.PREFIX + id)
    }

    private val page get() = arguments?.getString(PAGE) ?: MAIN
    private val words get() = Access.words(requireContext())
    private val gate get() = Access.gate

    override fun onCreatePreferences(savedInstanceState: Bundle?, rootKey: String?) { Ai.init(requireContext()); build() }
    /** While it shows, no other app's window lies over it: a tap here gives access. */
    override fun onResume() { super.onResume(); activity?.window?.setHideOverlayWindows(true); build() }
    override fun onPause() { activity?.window?.setHideOverlayWindows(false); super.onPause() }

    private fun s(id: Int, vararg a: Any): String = getString(id, *a)
    private fun open(id: String) {
        parentFragmentManager.beginTransaction().replace(this.id, page(id)).addToBackStack(id).commit()
    }

    /** Where the page was scrolled to when another one was opened over it. */
    private var left: android.os.Parcelable? = null
    override fun onDestroyView() { left = listView.layoutManager?.onSaveInstanceState(); super.onDestroyView() }

    private fun build() {
        // the page stays where it was scrolled to
        val at = if (view == null) null else left ?: listView.layoutManager?.onSaveInstanceState()
        left = null
        val screen = preferenceManager.createPreferenceScreen(preferenceManager.context)
        preferenceScreen = screen
        val p = page
        activity?.title = s(R.string.access_title)
        when {
            !gate.readable() -> unreadable(screen)
            p.startsWith(AppSubject.PREFIX) -> app(screen, p.removePrefix(AppSubject.PREFIX))
            p.startsWith(AgentSubject.PREFIX) -> agent(screen, p.removePrefix(AgentSubject.PREFIX))
            p.startsWith(CHOSEN) -> p.removePrefix(CHOSEN).let { chosen(screen, Capability.of(it.substringBefore(':')), it.substringAfter(':')) }
            p.startsWith(TOOLS) -> tools(screen, p.removePrefix(TOOLS))
            p == "recent" -> recent(screen)
            else -> main(screen)
        }
        if (at != null) listView.post { if (view != null) listView.layoutManager?.onRestoreInstanceState(at) }
    }

    // ---- rows ----

    private fun PreferenceGroup.note(text: String) = addPreference(Preference(context).apply { summary = text; isSelectable = false; isPersistent = false })
    private fun PreferenceGroup.header(text: String) = PreferenceCategory(context).apply { title = text }.also { addPreference(it) }
    private fun PreferenceGroup.row(title: String, summary: String? = null, key: String? = null, icon: android.graphics.drawable.Drawable? = null, tap: () -> Unit) =
        addPreference(Preference(context).apply {
            this.title = title; this.summary = summary; isPersistent = false; isSingleLineTitle = false; key?.let { this.key = it }
            icon?.let { this.icon = it }
            setOnPreferenceClickListener { tap(); true }
        })

    private fun saved(ok: Boolean) { if (!ok) Toast.makeText(requireContext(), R.string.access_not_saved, Toast.LENGTH_LONG).show() }

    private fun confirm(question: String, yes: String, title: String? = null, run: () -> Unit) {
        AlertDialog.Builder(requireContext()).setTitle(title).setMessage(question).setPositiveButton(yes) { _, _ -> run() }
            .setNegativeButton(android.R.string.cancel, null).show()
    }

    /** One capability of [who] with its three choices. The summary is the choice, then what needs saying. */
    private fun PreferenceGroup.choice(who: Subject, name: String, c: Capability, extra: String? = null) {
        val given = gate.given(who, c)
        val now = given ?: who.default(c)
        val all = Rule.entries.filter { it != Rule.ASK || c != Capability.NEWS }.map { words.rule(it) to it.id }
        addPreference(ListPreference(context).apply {
            key = "may_${c.id}"; isPersistent = false; isSingleLineTitle = false
            title = words.capability(c); dialogTitle = title
            entries = all.map { it.first }.toTypedArray(); entryValues = all.map { it.second }.toTypedArray()
            value = now.id
            // taken away from an agent, not merely never given: what it wrote before stays
            val taken = now == Rule.DENY && who is AgentSubject && (c in Capability.MESSAGES || c == Capability.PHONE) && given != null
            summary = listOfNotNull(words.rule(now), extra, s(R.string.access_deny_note).takeIf { taken }, words.note(c, now, who is AgentSubject)).joinToString("\n")
            setOnPreferenceChangeListener { _, v ->
                saved(gate.set(who, mapOf(c to Rule.of(v as String)), name))
                view?.post { if (isAdded) build() }
                false
            }
        })
    }

    /**
     * Whose messages of the kind [c], beside its rule; not where nothing of that kind is given anyway. "Chosen contacts"
     * opens the list of them.
     */
    private fun PreferenceGroup.whose(who: Subject, name: String, c: Capability) {
        val named = c in Capability.MESSAGES && who is AppSubject && listOf(Capability.CONVERSATIONS, Capability.OPEN).any { gate.rule(who, it) != Rule.DENY }
        if (gate.rule(who, c) == Rule.DENY && !named) return
        val given = gate.peopleGiven(who, c)
        val now = gate.people(who, c)
        val all = People.Kind.entries.map { words.people(it) to it.id }
        addPreference(ListPreference(context).apply {
            key = "whose_${c.id}"; isPersistent = false; isSingleLineTitle = false
            title = s(when (c) { Capability.TEXTS -> R.string.access_whose_texts; Capability.CHATS -> R.string.access_whose_chats; Capability.SEND -> R.string.access_send_whom; Capability.NEWS -> R.string.access_whose_new; else -> R.string.access_whose_encrypted })
            dialogTitle = title
            entries = all.map { it.first }.toTypedArray(); entryValues = all.map { it.second }.toTypedArray()
            value = now.kind.id
            summary = listOfNotNull(words.who(now), words.peopleNote(who, c, now)).joinToString("\n")
            setOnPreferenceChangeListener { _, v ->
                val kind = People.Kind.of(v as String)
                saved(gate.setPeople(who, mapOf(c to kind?.let { People(it, if (it == People.Kind.CHOSEN) now.chosen else emptyList()) }), name))
                if (kind == People.Kind.CHOSEN) open(CHOSEN + c.id + ":" + page) else view?.post { if (isAdded) build() }
                false
            }
        })
        if (given?.kind == People.Kind.CHOSEN) row(s(R.string.access_chosen), words.who(given), key = "chosen_${c.id}") { open(CHOSEN + c.id + ":" + page) }
    }

    /** The contacts chosen for [c] on the page [of]: one more from the phone's own contacts list, or one less. */
    private fun chosen(screen: PreferenceGroup, c: Capability?, of: String) {
        val ctx = requireContext()
        val (who, name) = subject(of) ?: run { parentFragmentManager.popBackStack(); return }
        c ?: return
        activity?.title = s(R.string.access_chosen)
        val now = gate.peopleGiven(who, c)?.takeIf { it.kind == People.Kind.CHOSEN } ?: People.NOBODY
        screen.note(name + "\n" + words.capability(c) + "\n" + s(when (c) { Capability.SEND -> R.string.access_send_people; Capability.NEWS -> if (who is AgentSubject) R.string.access_news_people else R.string.access_groups; else -> R.string.access_groups }))
        if (!ContactCards.readable(ctx)) screen.note(s(R.string.access_no_contacts))
        screen.row(s(R.string.access_add_contact), key = "add") {
            runCatching { pick.launch(ContactCards.picker()) }.onFailure { Toast.makeText(ctx, R.string.access_no_picker, Toast.LENGTH_SHORT).show() }
        }
        now.chosen.forEach { p ->
            val row = Preference(screen.context).apply {
                title = p.name; summary = s(R.string.access_remove_contact); isPersistent = false; key = "contact_${p.key}"
                setOnPreferenceClickListener { saved(gate.setPeople(who, mapOf(c to now.copy(chosen = now.chosen - p)), name)); build(); true }
            }
            screen.addPreference(row)
            away { if (ContactCards.find(ctx, p) == null) say { row.summary = s(R.string.access_contact_gone) } }
        }
    }

    private val pick = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { r ->
        val uri = r.data?.data?.takeIf { r.resultCode == Activity.RESULT_OK } ?: return@registerForActivityResult
        val ctx = requireContext().applicationContext
        val c = Capability.of(page.removePrefix(CHOSEN).substringBefore(':')) ?: return@registerForActivityResult
        val (who, name) = subject(page.removePrefix(CHOSEN).substringAfter(':')) ?: return@registerForActivityResult
        away {
            val p = ContactCards.read(ctx, uri)
            say {
                if (p == null) return@say
                val now = gate.peopleGiven(who, c)?.takeIf { it.kind == People.Kind.CHOSEN } ?: People.NOBODY
                saved(gate.setPeople(who, mapOf(c to now.copy(chosen = now.chosen.filter { it.key != p.key } + p)), name)); build()
            }
        }
    }

    private fun away(run: () -> Unit) { io.execute(run) }
    private fun say(run: () -> Unit) { Handler(Looper.getMainLooper()).post { if (isAdded) run() } }

    /** The service of the agent [page] is about, as the agent uses it; null when one of them is gone. */
    private fun agent(page: String): com.bompotis.etesian.messaging.ai.Backend? = requireContext().let { c ->
        AgentStore.get(c, page.removePrefix(AgentSubject.PREFIX))?.let { AgentStore.on(c, it) }
    }

    /** Who a page is about, and their name; null when they are gone. */
    private fun subject(page: String): Pair<Subject, String>? {
        val c = requireContext()
        return when {
            page.startsWith(AppSubject.PREFIX) -> Access.app(c, page.removePrefix(AppSubject.PREFIX))?.let { it to words.app(it) }
            page.startsWith(AgentSubject.PREFIX) -> agent(page)?.let { it.subject() to it.label }
            else -> null
        }
    }

    private fun PreferenceGroup.removeAll(who: Subject, name: String) = row(s(R.string.access_remove_all), key = "remove_all") {
        confirm(s(R.string.access_remove_all_q, name), s(R.string.access_remove)) { saved(gate.denyAll(who, name)); build() }
    }

    private fun ago(at: Long): String = DateUtils.getRelativeDateTimeString(requireContext(), at, DateUtils.MINUTE_IN_MILLIS,
        2 * DateUtils.DAY_IN_MILLIS, DateUtils.FORMAT_ABBREV_ALL).toString()

    private fun last(who: Subject): String = Access.history.last(who.key)?.let {
        s(R.string.access_last, ago(it.at), words.list(it.what, ", ").replaceFirstChar { c -> c.lowercase() })
    } ?: s(R.string.access_never)

    // ---- pages ----

    private fun unreadable(screen: PreferenceGroup) {
        screen.note(s(R.string.access_unreadable))
        screen.row(s(R.string.access_start_over), key = "start_over") {
            confirm(s(R.string.access_start_over_q), s(R.string.access_start_over)) {
                saved(gate.reset()); Access.doors(requireContext()); build()
            }
        }
    }

    private fun main(screen: PreferenceGroup) {
        val c = requireContext()
        val pm = c.packageManager
        screen.note(s(R.string.access_note))
        fun PreferenceGroup.apps(l: List<AppSubject>) = l.forEach { a ->
            row(words.app(a), last(a), key = "app_${a.pkg}", icon = runCatching { pm.getApplicationIcon(a.pkg) }.getOrNull()) { open(AppSubject.PREFIX + a.pkg) }
        }
        val (foreign, ours) = Access.apps(c).partition { it.foreign }
        val apps = screen.header(s(R.string.access_apps))
        if (ours.isEmpty()) apps.note(s(R.string.access_apps_none))
        apps.apps(ours)

        val on = gate.others()
        val others = screen.header(s(R.string.access_others))
        others.addPreference(SwitchPreferenceCompat(others.context).apply {
            key = "others"; isPersistent = false; isSingleLineTitle = false; isChecked = on
            title = s(R.string.access_others_switch)
            summary = s(if (on) R.string.access_others_on else if (foreign.isEmpty()) R.string.access_others_off else R.string.access_others_kept)
            setOnPreferenceChangeListener { _, v ->
                fun set(yes: Boolean) { saved(Access.setOthers(c, yes)); view?.post { if (isAdded) build() } }
                if (v == true) confirm(s(R.string.access_others_q_text), s(R.string.access_others_turn_on), s(R.string.access_others_q)) { set(true) }
                else set(false)
                false
            }
        })
        others.apps(foreign)

        val agents = screen.header(s(R.string.access_agents))
        val all = AgentStore.all(c)
        if (all.isEmpty()) agents.note(s(R.string.access_agents_none))
        all.forEach { a ->
            agents.row(a.name, AgentStore.on(c, a)?.let { words.runs(Place.of(it)) } ?: s(R.string.ai_agent_no_service), key = "agent_${a.id}", icon = Ai.host?.tile(c, a)) { open(AgentSubject.PREFIX + a.id) }
        }

        screen.row(s(R.string.access_recent), s(R.string.access_recent_summary), key = "recent") { open("recent") }
    }

    private fun app(screen: PreferenceGroup, pkg: String) {
        val c = requireContext()
        val a = Access.app(c, pkg) ?: run { parentFragmentManager.popBackStack(); return }
        val name = words.app(a)
        activity?.title = name
        screen.addPreference(Preference(screen.context).apply {
            title = name; isSelectable = false; isPersistent = false
            icon = runCatching { c.packageManager.getApplicationIcon(pkg) }.getOrNull()
            summary = listOfNotNull(pkg, s(R.string.access_not_etesian).takeIf { a.foreign }, last(a)).joinToString("\n")
        })
        if (a.foreign && !gate.others()) screen.note(s(R.string.access_others_app_off))
        val may = screen.header(s(R.string.access_may))
        Capability.entries.filter { it.apps }.forEach { cap ->
            may.choice(a, name, cap, extra = listOfNotNull(
                s(R.string.access_not_asked).takeIf { a.foreign && gate.given(a, cap) == null },
                if (cap == Capability.TEXTS) words.around(pkg) else null).joinToString("\n").ifEmpty { null })
            // where the choice does not stop the app, the way to what does
            if (cap == Capability.TEXTS && Access.readsSms(c, pkg)) may.row(s(R.string.access_android_settings),
                s(R.string.access_android_settings_summary), key = "android_app") { startActivity(Access.androidSettings(pkg)) }
            if (cap == Capability.TEXTS && Access.readsNotifications(c, pkg)) may.row(s(R.string.access_android_listeners),
                s(R.string.access_android_listeners_summary), key = "android_listeners") { startActivity(Access.listenerSettings()) }
            if (cap in Capability.PEOPLE) may.whose(a, name, cap)
        }
        may.note(s(R.string.access_groups))
        screen.removeAll(a, name)
        if (a.foreign) screen.row(s(R.string.access_forget), key = "forget") {
            confirm(s(R.string.access_forget_q, name), s(R.string.access_forget)) {
                gate.forget { key, _ -> key == a.key }; parentFragmentManager.popBackStack()
            }
        }
    }

    private fun agent(screen: PreferenceGroup, id: String) {
        val b = agent(AgentSubject.PREFIX + id) ?: run {
            AgentStore.get(requireContext(), id)?.let { activity?.title = it.name; screen.note(s(R.string.ai_agent_no_service_note)) } ?: parentFragmentManager.popBackStack()
            return
        }
        val who = b.subject()
        activity?.title = b.label
        screen.note(words.runs(Place.of(b)) + "\n" + s(R.string.access_place_note))
        val may = screen.header(s(R.string.access_may))
        Capability.entries.filter { it.models && it != Capability.NEWS }.forEach { may.choice(who, b.label, it); if (it in Capability.PEOPLE) may.whose(who, b.label, it) }
        may.note(s(R.string.access_groups))
        news(screen, b, who, b.label)
        screen.removeAll(who, b.label)
    }

    private fun PreferenceGroup.switch(key: String, title: String, summary: String?, on: Boolean, change: (Boolean) -> Unit) =
        addPreference(SwitchPreferenceCompat(context).apply {
            this.key = key; isPersistent = false; isSingleLineTitle = false; isChecked = on; this.title = title; this.summary = summary
            setOnPreferenceChangeListener { _, v -> change(v as Boolean); false }
        })

    private fun again() { view?.post { if (isAdded) build() } }

    /**
     * "When a message arrives": off until the user turns it on, names the people and says what is to be done. What it does
     * with a message comes first, then what it may use for that, and answering by itself last.
     */
    private fun news(screen: PreferenceGroup, b: com.bompotis.etesian.messaging.ai.Backend, who: AgentSubject, name: String) {
        val c = requireContext()
        val on = gate.rule(who, Capability.NEWS) == Rule.ALLOW
        val g = screen.header(s(R.string.access_news_title))
        val goes = words.arrives(Place.of(b))
        g.switch("news", s(R.string.access_news), s(R.string.access_news_note) + "\n" + goes, on) { yes ->
            fun set() {
                if (yes && gate.task(who).isBlank()) gate.setTask(who, s(R.string.access_news_task_first), name)
                saved(gate.setNews(who, yes, name)); again()
            }
            if (yes) confirm(goes + "\n\n" + s(R.string.access_news_q_text), s(R.string.access_others_turn_on), s(R.string.access_news_q, name)) { set() } else set()
        }
        if (!on) return
        val people = gate.people(who, Capability.NEWS)
        g.row(s(R.string.access_news_whom), words.who(people), key = "chosen_${Capability.NEWS.id}") { open(CHOSEN + Capability.NEWS.id + ":" + page) }
        g.addPreference(androidx.preference.EditTextPreference(g.context).apply {
            key = "task"; isPersistent = false; title = s(R.string.access_news_task); dialogTitle = title
            text = gate.task(who); summary = gate.task(who).ifEmpty { s(R.string.access_news_task_none) }
            setOnBindEditTextListener { e ->
                e.inputType = android.text.InputType.TYPE_CLASS_TEXT or android.text.InputType.TYPE_TEXT_FLAG_MULTI_LINE or android.text.InputType.TYPE_TEXT_FLAG_CAP_SENTENCES
                e.setSelection(e.text.length)
            }
            setOnPreferenceChangeListener { _, v -> saved(gate.setTask(who, (v as String).trim(), name)); again(); false }
        })
        g.note(listOfNotNull(s(R.string.access_news_no_texts).takeIf { gate.rule(who, Capability.TEXTS) == Rule.DENY },
            s(R.string.access_news_no_chats).takeIf { gate.rule(who, Capability.CHATS) == Rule.DENY },
            s(R.string.access_news_no_encrypted).takeIf { gate.rule(who, Capability.ENCRYPTED) != Rule.ALLOW },
            s(R.string.access_news_limits)).joinToString("\n"))

        val aids = gate.aids(who)
        fun set(change: (Aids) -> Aids) { saved(gate.setAids(who, change)); again() }
        val use = screen.header(s(R.string.access_aids))
        use.switch("aid_look_up", s(R.string.access_aid_look_up), s(R.string.access_aid_look_up_note), aids.lookUp) { yes -> set { it.copy(lookUp = yes) } }
        val mcp = Ai.config(c).mcpServers().any { it.enabled }
        if (mcp) use.row(s(R.string.access_aid_tools), when {
            gate.rule(who, Capability.MCP) == Rule.DENY -> s(R.string.access_aid_tools_denied)
            aids.tools.isEmpty() -> s(R.string.access_aid_tools_none)
            else -> aids.tools.joinToString(", ") { it.tool }
        }, key = "aid_tools") { open(TOOLS + page) }
        val readable = PhoneAgenda.readable(c)
        use.switch("aid_calendar", s(R.string.access_aid_calendar), s(if (aids.calendar && !readable) R.string.access_aid_calendar_denied else R.string.access_aid_calendar_note), aids.calendar && readable) { yes ->
            if (yes && !readable) { asking = who; calendar.launch(android.Manifest.permission.READ_CALENDAR) } else set { it.copy(calendar = yes) }
        }
        use.note(s(R.string.access_aids_note))

        val alone = screen.header(s(R.string.access_alone))
        alone.note(s(if (gate.rule(who, Capability.SEND) == Rule.DENY) R.string.access_alone_denied else if (people.chosen.isEmpty()) R.string.access_alone_nobody else R.string.access_alone_note))
        if (gate.rule(who, Capability.SEND) != Rule.DENY) people.chosen.forEach { p ->
            alone.switch("alone_${p.key}", s(R.string.access_alone_to, p.name), null, p in aids.alone) { yes ->
                if (yes) confirm(s(R.string.access_alone_q_text, p.name), s(R.string.access_others_turn_on), s(R.string.access_alone_q, p.name)) { saved(gate.setAlone(who, p, true)); again() }
                else { saved(gate.setAlone(who, p, false)); again() }
            }
        }
    }

    /** The agent whose calendar switch waits for Android's question. */
    private var asking: AgentSubject? = null
    private val calendar = registerForActivityResult(ActivityResultContracts.RequestPermission()) { yes ->
        val who = asking ?: (subject(page)?.first as? AgentSubject)
        asking = null
        if (who != null && yes) saved(gate.setAids(who) { it.copy(calendar = true) })
        else if (!yes) Toast.makeText(requireContext(), R.string.access_aid_calendar_no, Toast.LENGTH_LONG).show()
        again()
    }

    /** The tools of the user's MCP servers that only read, for the agent on the page [of] to use when a message arrives. */
    private fun tools(screen: PreferenceGroup, of: String) {
        val (who, _) = subject(of) ?: run { parentFragmentManager.popBackStack(); return }
        who as? AgentSubject ?: return
        activity?.title = s(R.string.access_aid_tools)
        screen.note(s(R.string.access_aid_tools_note))
        val wait = Preference(screen.context).apply { summary = s(R.string.access_aid_tools_loading); isSelectable = false; isPersistent = false }
        screen.addPreference(wait)
        val servers = Ai.config(requireContext()).mcpReady()
        away {
            val all = servers.map { m -> m to runCatching { Mcp(m).run { initialize(); tools().also { close() } } } }
            say {
                if (preferenceScreen !== screen) return@say
                screen.removePreference(wait)
                all.forEach { (m, r) ->
                    val g = screen.header(m.label)
                    val l = r.getOrDefault(emptyList()).filter { it.readOnly }
                    if (l.isEmpty()) g.note(r.exceptionOrNull()?.message ?: s(R.string.access_aid_tools_empty))
                    l.forEach { t ->
                        val tick = Tick(m.id, m.url, t.name)
                        g.addPreference(SwitchPreferenceCompat(g.context).apply {
                            key = "tool_${m.id}_${t.name}"; isPersistent = false; isSingleLineTitle = false; title = t.name; summary = t.description.take(200)
                            isChecked = tick in gate.aids(who).tools
                            setOnPreferenceChangeListener { _, v -> gate.setAids(who) { it.copy(tools = if (v == true) it.tools + tick else it.tools - tick) }.also(::saved) }
                        })
                    }
                }
            }
        }
    }

    private fun recent(screen: PreferenceGroup) {
        activity?.title = s(R.string.access_recent)
        val l = Access.history.list()
        if (l.isEmpty()) { screen.note(s(R.string.access_recent_none)); return }
        screen.row(s(R.string.access_clear), key = "clear") { Access.history.clear(); build() }
        l.forEach { u ->
            val what = words.list(u.what, ", ")
            screen.addPreference(Preference(screen.context).apply {
                title = u.name; isSelectable = false; isPersistent = false
                summary = (if (u.allowed) what else s(R.string.access_recent_refused, what.replaceFirstChar { it.lowercase() })) + "\n" + ago(u.at)
            })
        }
    }
}
