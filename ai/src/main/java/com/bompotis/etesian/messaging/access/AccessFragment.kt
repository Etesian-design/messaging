package com.bompotis.etesian.messaging.access

import android.os.Bundle
import android.text.format.DateUtils
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.preference.ListPreference
import androidx.preference.Preference
import androidx.preference.PreferenceCategory
import androidx.preference.PreferenceFragmentCompat
import androidx.preference.PreferenceGroup
import androidx.preference.SwitchPreferenceCompat
import com.bompotis.etesian.messaging.ai.Ai
import com.bompotis.etesian.messaging.ai.Backend
import com.bompotis.etesian.messaging.ai.ChatStore
import com.bompotis.etesian.messaging.ai.CloudCompanion
import com.bompotis.etesian.messaging.ai.LocalCatalogue
import com.bompotis.etesian.messaging.ai.R

/**
 * What other apps and AI models may do with Messaging, as pages of its settings (as the assistant's are:
 * [com.bompotis.etesian.messaging.ai.AiSettingsFragment]): Etesian's apps, other developers' (with the switch that lets them in),
 * the AI models by backend, and the recent uses. One fragment per page ([page]: "access", "app:<package>",
 * "service:<backend>", "model:<backend>/<model>", "recent"); the host activity only shows it.
 */
class AccessFragment : PreferenceFragmentCompat() {
    companion object {
        private const val PAGE = "page"
        const val MAIN = "access"
        fun page(id: String) = AccessFragment().apply { arguments = Bundle().apply { putString(PAGE, id) } }
        fun service(backend: String) = page(ModelSubject.SERVICE + backend)
    }

    private val page get() = arguments?.getString(PAGE) ?: MAIN
    private val words get() = Access.words(requireContext())
    private val gate get() = Access.gate

    override fun onCreatePreferences(savedInstanceState: Bundle?, rootKey: String?) { Ai.init(requireContext()); build() }
    override fun onResume() { super.onResume(); build() }

    private fun s(id: Int, vararg a: Any): String = getString(id, *a)
    private fun open(id: String) {
        parentFragmentManager.beginTransaction().replace(this.id, page(id)).addToBackStack(id).commit()
    }

    private fun build() {
        val screen = preferenceManager.createPreferenceScreen(preferenceManager.context)
        preferenceScreen = screen
        val p = page
        activity?.title = s(R.string.access_title)
        when {
            !gate.readable() -> unreadable(screen)
            p.startsWith(AppSubject.PREFIX) -> app(screen, p.removePrefix(AppSubject.PREFIX))
            p.startsWith(ModelSubject.SERVICE) -> service(screen, p.removePrefix(ModelSubject.SERVICE))
            p.startsWith(ModelSubject.MODEL) -> p.removePrefix(ModelSubject.MODEL).let { model(screen, it.substringBefore('/'), it.substringAfter('/')) }
            p == "recent" -> recent(screen)
            else -> main(screen)
        }
    }

    // ---- rows ----

    private fun PreferenceGroup.note(text: String) = addPreference(Preference(context).apply { summary = text; isSelectable = false; isPersistent = false })
    private fun PreferenceGroup.header(text: String) = PreferenceCategory(context).apply { title = text }.also { addPreference(it) }
    private fun PreferenceGroup.row(title: String, summary: String? = null, key: String? = null, icon: android.graphics.drawable.Drawable? = null, tap: () -> Unit) =
        addPreference(Preference(context).apply {
            this.title = title; this.summary = summary; isPersistent = false; key?.let { this.key = it }
            icon?.let { this.icon = it }
            setOnPreferenceClickListener { tap(); true }
        })

    private fun saved(ok: Boolean) { if (!ok) Toast.makeText(requireContext(), R.string.access_not_saved, Toast.LENGTH_LONG).show() }

    private fun confirm(question: String, yes: String, title: String? = null, run: () -> Unit) {
        AlertDialog.Builder(requireContext()).setTitle(title).setMessage(question).setPositiveButton(yes) { _, _ -> run() }
            .setNegativeButton(android.R.string.cancel, null).show()
    }

    /**
     * One capability of [who] with its three choices. [inherited]: what holds when it has no choice of its own, offered
     * as a fourth. The summary is the choice, then what needs saying.
     */
    private fun PreferenceGroup.choice(who: Subject, name: String, c: Capability, extra: String? = null, inherited: Pair<String, Rule>? = null) {
        val given = gate.given(who, c)
        val now = given ?: inherited?.second ?: who.default(c)
        val own = Rule.entries.map { words.rule(it) to it.id }
        val all = listOfNotNull(inherited?.let { it.first to "" }) + own
        addPreference(ListPreference(context).apply {
            key = "may_${c.id}"; isPersistent = false
            title = words.capability(c); dialogTitle = title
            entries = all.map { it.first }.toTypedArray(); entryValues = all.map { it.second }.toTypedArray()
            value = if (inherited != null && given == null) "" else now.id
            val chosen = if (inherited != null && given == null) inherited.first else words.rule(now)
            summary = listOfNotNull(chosen, extra, words.note(c, now, who is ModelSubject)).joinToString("\n")
            setOnPreferenceChangeListener { _, v ->
                saved(gate.set(who, mapOf(c to (v as String).ifEmpty { null }?.let { Rule.of(it) }), name))
                view?.post { if (isAdded) build() }
                false
            }
        })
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
            key = "others"; isPersistent = false; isChecked = on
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

        val models = screen.header(s(R.string.access_models))
        val backends = Ai.config(c).backends()
        if (backends.isEmpty()) models.note(s(R.string.access_models_none))
        backends.forEach { b -> models.row(b.label, words.runs(Place.of(b)), key = "service_${b.id}") { open(ModelSubject.SERVICE + b.id) } }

        screen.header(s(R.string.access_recent)).row(s(R.string.access_recent), s(R.string.access_recent_summary), key = "recent") { open("recent") }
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
        }
        screen.removeAll(a, name)
        if (a.foreign) screen.row(s(R.string.access_forget), key = "forget") {
            confirm(s(R.string.access_forget_q, name), s(R.string.access_forget)) {
                gate.forget { key, _ -> key == a.key }; parentFragmentManager.popBackStack()
            }
        }
    }

    private fun service(screen: PreferenceGroup, id: String) {
        val c = requireContext()
        val b = Ai.config(c).backend(id) ?: run { parentFragmentManager.popBackStack(); return }
        val who = b.subject()
        activity?.title = b.label
        screen.note(words.runs(Place.of(b)) + "\n" + s(R.string.access_model_note, b.label))
        val may = screen.header(s(R.string.access_may))
        Capability.entries.filter { it.models }.forEach { may.choice(who, b.label, it) }
        // the model in use, those chats were held with, and those with choices of their own
        val prefix = ModelSubject.MODEL + id + "/"
        val own = gate.entries().filter { it.key.startsWith(prefix) && it.value.rules.isNotEmpty() }.keys.map { it.removePrefix(prefix) }
        val used = runCatching { ChatStore.of(c).chats().filter { it.backend == id }.map { it.model } }.getOrDefault(emptyList())
        val all = (listOf(b.model) + own + used).filter { it.isNotEmpty() }.distinct()
        if (all.isNotEmpty()) {
            val models = screen.header(s(R.string.access_one_model))
            all.forEach { m ->
                models.row(modelName(b, m), s(if (m in own) R.string.access_one_model_own else R.string.access_one_model_same), key = "model_$m") { open(prefix + m) }
            }
        }
        screen.removeAll(who, b.label)
    }

    private fun modelName(b: Backend, m: String) = LocalCatalogue.of(m)?.name ?: CloudCompanion.modelName(b, m)

    private fun model(screen: PreferenceGroup, id: String, model: String) {
        val b = Ai.config(requireContext()).backend(id) ?: run { parentFragmentManager.popBackStack(); return }
        val who = b.subject(model); val all = b.subject()
        val name = modelName(b, model)
        activity?.title = name
        screen.note(words.runs(Place.of(b, model)))
        val may = screen.header(s(R.string.access_may))
        Capability.entries.filter { it.models }.forEach { c ->
            val r = gate.rule(all, c)
            may.choice(who, model, c, inherited = s(R.string.access_as_service, b.label, words.rule(r)) to r)
        }
        screen.removeAll(who, name)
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
