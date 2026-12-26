package com.bompotis.etesian.messaging.ai

import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.text.InputType
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.preference.EditTextPreference
import androidx.preference.Preference
import androidx.preference.PreferenceCategory
import androidx.preference.PreferenceFragmentCompat
import androidx.preference.PreferenceGroup
import androidx.preference.SwitchPreferenceCompat
import com.bompotis.etesian.messaging.access.Access
import com.bompotis.etesian.messaging.access.AccessFragment
import com.bompotis.etesian.messaging.access.AppSubject
import com.bompotis.etesian.messaging.access.Capability
import com.bompotis.etesian.messaging.access.Gate
import com.bompotis.etesian.messaging.access.Place
import com.bompotis.etesian.messaging.access.Rule
import com.bompotis.etesian.messaging.access.subject
import java.util.concurrent.Executors

/**
 * The agents' settings, as pages of Messaging's settings (preference screens, as its other pages are): each agent (its
 * picture, name, what it is for, the service and model it runs on, its memory, what it may do, its earlier chats), the
 * AI services they run on (address, key, test; Cloud Companion's own page part; the models on the phone), and the MCP
 * servers. The services are shown read-only when Etesian Settings manages them ([EtesianAiConfig]).
 *
 * One fragment per page ([page]: "ai", "ai_new", "ai_agent:<id>", "ai_earlier:<agent>", "ai_group:<chat>" (a conversation of an app, an
 * agent and the user, or a group of agents) and "ai_group_earlier:<chat>", "ai_beside:<conversation>" (the agents
 * beside one with people, by [Talk.key]), "ai_add" and "ai_add:agent" (an
 * agent with it), "ai_backend:<id>", "ai_mcp:<id>"); the host activity only shows it.
 */
class AiSettingsFragment : PreferenceFragmentCompat() {
    companion object {
        private const val PAGE = "page"
        const val MAIN = "ai"
        const val NEW = "ai_new"
        fun agent(id: String) = "ai_agent:$id"
        fun group(chat: Long) = "ai_group:$chat"
        fun beside(key: String) = "ai_beside:$key"
        fun page(id: String) = AiSettingsFragment().apply { arguments = Bundle().apply { putString(PAGE, id) } }

        /** What Cloud Companion last said, by backend: shown on its page. */
        private val ccNotes = HashMap<String, String>()
    }

    private val io = Executors.newSingleThreadExecutor()
    private val main = Handler(Looper.getMainLooper())
    private val page get() = arguments?.getString(PAGE) ?: "ai"

    override fun onCreatePreferences(savedInstanceState: Bundle?, rootKey: String?) {
        Ai.init(requireContext())
        build()
    }

    override fun onResume() {
        super.onResume(); ModelJob.listen(modelsChanged)
        // a tap there lets an agent read: no other app's window lies over it
        if (page.startsWith("ai_beside:")) activity?.window?.setHideOverlayWindows(true)
        build()
    }

    override fun onPause() { if (page.startsWith("ai_beside:")) activity?.window?.setHideOverlayWindows(false); super.onPause(); ModelJob.unlisten(modelsChanged) }

    override fun onDestroy() { super.onDestroy(); main.removeCallbacksAndMessages(null); io.shutdown() }

    /** A model's download started, moved on, ended or failed: the page of the service on the phone shows it. */
    private val modelsChanged: () -> Unit = {
        main.post { if (isAdded && isResumed && Ai.config(requireContext()).backend(page.substringAfter(':', ""))?.preset?.style == ApiStyle.ON_DEVICE) build() }
    }

    private fun s(id: Int, vararg a: Any): String = getString(id, *a)
    private fun toast(t: String) { context?.let { Toast.makeText(it, t, Toast.LENGTH_SHORT).show() } }
    private fun open(id: String) {
        parentFragmentManager.beginTransaction().replace(this.id, page(id)).addToBackStack(id).commit()
    }
    private fun back() { parentFragmentManager.popBackStack() }

    /** The page again, as it is now. */
    private fun build() {
        val c = preferenceManager.context
        val screen = preferenceManager.createPreferenceScreen(c)
        preferenceScreen = screen
        val p = page
        when {
            p == NEW -> newAgent(screen)
            p.startsWith("ai_agent:") -> agent(screen, p.substringAfter(':'))
            p.startsWith("ai_earlier:") -> earlier(screen, ChatStore.of(requireContext()).earlier(p.substringAfter(':')))
            p.startsWith("ai_group:") -> group(screen)
            p.startsWith("ai_group_earlier:") -> earlier(screen, chat()?.let { ChatStore.of(requireContext()).earlier(it) }.orEmpty())
            p.startsWith("ai_beside:") -> beside(screen, p.substringAfter(':'))
            p.startsWith("ai_add") -> aiAdd(screen, agent = p.endsWith(":agent"))
            p.startsWith("ai_backend:") -> aiBackend(screen, p.substringAfter(':'))
            p.startsWith("ai_mcp:") -> aiMcp(screen, p.substringAfter(':'))
            else -> ai(screen)
        }
        activity?.title = title()
    }

    private fun title(): String {
        val config = Ai.config(requireContext())
        val p = page
        return when {
            p == NEW -> s(R.string.ai_agent_new)
            p.startsWith("ai_agent:") -> AgentStore.get(requireContext(), p.substringAfter(':'))?.name ?: s(R.string.ai_assistants)
            p.startsWith("ai_earlier:") || p.startsWith("ai_group_earlier:") -> s(R.string.ai_earlier)
            p.startsWith("ai_group:") -> chat()?.let { if (it.kind == Chat.GROUP) it.title.ifEmpty { ChatEngine.present(requireContext(), it.id).values.joinToString(", ").ifEmpty { s(R.string.ai_assistants) } } else it.name(AgentStore.get(requireContext(), it.agent)?.name.orEmpty()) } ?: s(R.string.ai_conversation)
            p.startsWith("ai_beside:") -> talk?.name ?: s(R.string.ai_beside)
            p.startsWith("ai_add") -> s(R.string.ai_add)
            p.startsWith("ai_backend:") -> config.backend(p.substringAfter(':'))?.label ?: s(R.string.ai_assistants)
            p.startsWith("ai_mcp:") -> config.mcpServers().firstOrNull { it.id == p.substringAfter(':') }?.label ?: s(R.string.ai_mcp)
            else -> s(R.string.ai_assistants)
        }
    }

    // ---- rows ----

    private fun PreferenceGroup.note(text: String) = addPreference(Preference(context).apply {
        summary = text; isSelectable = false; isPersistent = false
    })

    private fun PreferenceGroup.header(text: String): PreferenceCategory =
        PreferenceCategory(context).apply { title = text }.also { addPreference(it) }

    private fun PreferenceGroup.row(title: String, summary: String? = null, key: String? = null, icon: android.graphics.drawable.Drawable? = null,
                                    tap: (() -> Unit)?) = addPreference(Preference(context).apply {
        this.title = title; this.summary = summary; isPersistent = false; isSingleLineTitle = false
        icon?.let { this.icon = it }
        key?.let { this.key = it }
        if (tap == null) isSelectable = false else setOnPreferenceClickListener { tap(); true }
    })

    private fun PreferenceGroup.switch(title: String, summary: String?, on: Boolean, enabled: Boolean, changed: (Boolean) -> Unit) =
        addPreference(SwitchPreferenceCompat(context).apply {
            this.title = title; this.summary = summary; isPersistent = false
            isChecked = on; isEnabled = enabled
            setOnPreferenceChangeListener { _, v -> changed(v as Boolean); true }
        })

    /** A text setting: its value under its name; tapped, a dialog to type it. [secret]: never shown, only replaced. */
    private fun PreferenceGroup.field(key: String, label: String, value: String, hint: String = "", enabled: Boolean = true,
                                      secret: Boolean = false, lines: Boolean = false, words: Boolean = false, kept: String? = null, set: (String) -> Unit) =
        addPreference(EditTextPreference(context).apply {
            this.key = key; title = label; dialogTitle = label; isPersistent = false; isEnabled = enabled
            text = if (secret) "" else value
            summary = if (secret) kept else value.ifEmpty { hint }
            setOnBindEditTextListener { e ->
                e.hint = hint
                e.inputType = when {
                    secret -> InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
                    lines -> InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE or InputType.TYPE_TEXT_FLAG_CAP_SENTENCES
                    words -> InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_CAP_WORDS
                    else -> InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI
                }
                e.setSelection(e.text.length)
            }
            setOnPreferenceChangeListener { _, v -> set((v as String).trim()); main.post { if (isAdded) build() }; false }
        })

    private fun confirm(question: String, yes: String, title: String? = null, run: () -> Unit) {
        AlertDialog.Builder(requireContext()).setTitle(title).setMessage(question).setPositiveButton(yes) { _, _ -> run() }
            .setNegativeButton(android.R.string.cancel, null).show()
    }

    // ---- pages ----

    private fun ai(screen: PreferenceGroup) {
        val c = requireContext()
        val config = Ai.config(c)
        val own = config as? OwnAiConfig
        val words = Access.words(c)
        val all = AgentStore.all(c)
        // what was chosen for them cannot be read, so nothing is brought over yet either
        if (!Access.gate.readable()) screen.row(s(R.string.access_title), s(R.string.access_unreadable), key = "access") { access(AccessFragment.page(AccessFragment.MAIN)) }
        screen.note(s(R.string.ai_note))
        val agents = screen.header(s(R.string.ai_assistants))
        val main = AgentStore.main(c)?.id
        all.forEach { a ->
            agents.row(a.name, listOfNotNull(words.model(config.backend(a.service), AgentStore.on(c, a)?.model.orEmpty()), s(R.string.ai_default).takeIf { a.id == main && all.size > 1 }).joinToString(" · "),
                key = "agent_${a.id}", icon = Ai.host?.tile(c, a)) { open(agent(a.id)) }
        }
        val services = config.backends()
        if (own != null || services.isNotEmpty()) agents.row(s(R.string.ai_agent_new), s(R.string.ai_agent_new_summary), key = "agent_new") { open(NEW) }
        workspace(screen)
        val group = screen.header(s(R.string.ai_backends))
        group.note(s(if (own == null) R.string.ai_managed else if (services.isEmpty()) R.string.ai_no_backends else R.string.ai_services_note))
        services.forEach { b -> group.row(b.label, listOf(b.preset.name, words.runs(Place.of(b))).joinToString(" · "), key = "backend_${b.id}") { open("ai_backend:${b.id}") } }
        if (own != null) group.row(s(R.string.ai_add), s(R.string.ai_add_summary), key = "ai_add") { open("ai_add") }
        val mcp = screen.header(s(R.string.ai_mcp))
        val servers = config.mcpServers()
        mcp.note(s(if (servers.isEmpty()) R.string.ai_mcp_none else R.string.ai_mcp_note))
        servers.forEach { m -> mcp.row(m.label, if (m.enabled) m.url else s(R.string.ai_mcp_off) + " · " + m.url) { open("ai_mcp:${m.id}") } }
        if (own != null) mcp.row(s(R.string.ai_mcp_add), s(R.string.ai_mcp_add_summary), key = "ai_mcp_add") {
            val m = McpServer(Ai.newId(), s(R.string.ai_mcp_new), "")
            own.saveMcp(m); open("ai_mcp:${m.id}")
        }
    }

    /** The workspace of the desktop: it fills that, so here it is only turned on and off, and opened. */
    private fun workspace(screen: PreferenceGroup) {
        val c = requireContext()
        val on = Workspace.on(c); val can = on || Workspace.can(c)
        val space = screen.header(s(R.string.ai_workspace))
        space.addPreference(SwitchPreferenceCompat(space.context).apply {
            key = "workspace"; title = s(R.string.ai_workspace); isPersistent = false; isSingleLineTitle = false; isChecked = on; isEnabled = can
            summary = listOfNotNull(s(R.string.ai_workspace_note), s(R.string.ai_workspace_no_agent).takeIf { !can }).joinToString("\n")
            fun turn(yes: Boolean) = io.execute { val ok = Workspace.turn(c.applicationContext, yes); main.post { if (isAdded) { if (!ok) toast(s(R.string.ai_workspace_no_agent)); build() } } }
            setOnPreferenceChangeListener { _, v -> if (v as Boolean) turn(true) else confirm(s(R.string.ai_workspace_off_text), s(R.string.ai_workspace_off), s(R.string.ai_workspace_off_q)) { turn(false) }; false }
        })
        if (on) space.row(s(R.string.ai_workspace_open), key = "workspace_open") { io.execute { val chat = Workspace.chat(c.applicationContext); main.post { if (isAdded && chat > 0) Ai.host?.let { startActivity(it.chat(c, chat)) } } } }
    }

    /** A new agent runs on a service that is there, or on a new one. */
    private fun newAgent(screen: PreferenceGroup) {
        val c = requireContext()
        val config = Ai.config(c)
        screen.note(s(R.string.ai_agent_new_note))
        val services = config.backends()
        services.forEach { b -> screen.row(b.label, Access.words(c).runs(Place.of(b)), key = "with_${b.id}") { make(b) } }
        if (config is OwnAiConfig) screen.row(s(if (services.isEmpty()) R.string.ai_add else R.string.ai_add_other), s(R.string.ai_add_summary), key = "ai_add") { open("ai_add:agent") }
    }

    /** An agent on [b], named after it, and its page. */
    private fun make(b: Backend, then: () -> Unit = {}) {
        val c = requireContext()
        val names = AgentStore.all(c).map { it.name }
        val name = generateSequence(1) { it + 1 }.map { if (it == 1) b.label else "${b.label} $it" }.first { it !in names }
        val a = Agent(Ai.newId(), name, b.id, b.model, tools = b.tools, created = System.currentTimeMillis())
        AgentStore.save(c, a)
        back()
        open(agent(a.id))
        then()
    }

    /** Every preset Messaging can run: picking one sets up a service with its defaults and opens it ([agent]: over the page of a new agent on it). */
    private fun aiAdd(screen: PreferenceGroup, agent: Boolean) {
        val own = Ai.config(requireContext()) as? OwnAiConfig ?: return
        Providers.all.forEach { p ->
            val local = p.style == ApiStyle.ON_DEVICE
            // a build without the runtime (the ROM's, until it carries LiteRT-LM) says so instead of offering it
            if (local && !Local.available()) { screen.row(p.name, s(R.string.ai_local_unavailable), tap = null); return@forEach }
            screen.row(p.name, p.notes, key = "preset_${p.id}") {
                val b = Backend(Ai.newId(), p.id, p.name, if (p.ownServer || local) "" else p.defaultUrl, "", tools = !local)
                // only a service: no agent comes of it by itself
                ChatStore.of(requireContext()).service(b.id)
                own.save(b)
                back()
                if (agent) make(b) { open("ai_backend:${b.id}") } else open("ai_backend:${b.id}")
            }
        }
    }

    /** What an agent is: the page People & options leads to from its conversation. */
    private fun agent(screen: PreferenceGroup, id: String) {
        val c = requireContext()
        val config = Ai.config(c)
        val a = AgentStore.get(c, id) ?: run { screen.note(s(R.string.ai_agent_gone)); return }
        fun edit(f: (Agent) -> Agent) { AgentStore.get(c, id)?.let { AgentStore.save(c, f(it)) } }
        screen.row(s(R.string.ai_agent_photo), s(if (a.photo.isEmpty()) R.string.ai_agent_photo_none else R.string.ai_agent_photo_own), key = "photo", icon = Ai.host?.tile(c, a)) {
            val choose = s(R.string.ai_agent_photo_choose) to { pickPhoto.launch(androidx.activity.result.PickVisualMediaRequest(androidx.activity.result.contract.ActivityResultContracts.PickVisualMedia.ImageOnly)) }
            if (a.photo.isEmpty()) choose.second() else menu(s(R.string.ai_agent_photo), listOf(choose, s(R.string.ai_agent_photo_remove) to { edit { it.copy(photo = "") }; build() }))
        }
        screen.field("name", s(R.string.ai_label), a.name, words = true) { v -> if (v.isNotEmpty()) edit { it.copy(name = v.take(60)) } }
        screen.field("purpose", s(R.string.ai_purpose), a.purpose, hint = s(R.string.ai_purpose_none), lines = true) { v -> edit { it.copy(purpose = v) } }

        val runs = screen.header(s(R.string.ai_runs))
        val services = config.backends()
        val service = config.backend(a.service)
        runs.addPreference(androidx.preference.ListPreference(runs.context).apply {
            key = "service"; isPersistent = false; isSingleLineTitle = false; title = s(R.string.ai_service); dialogTitle = title
            entries = services.map { it.label }.toTypedArray(); entryValues = services.map { it.id }.toTypedArray()
            value = a.service
            summary = service?.let { it.label + " · " + Access.words(c).runs(Place.of(a.on(it))) } ?: s(R.string.ai_agent_no_service_note)
            isEnabled = services.isNotEmpty()
            setOnPreferenceChangeListener { _, v -> config.backend(v as String)?.takeIf { it.id != a.service }?.let { b -> move(a, b, b.model) }; false }
        })
        if (service != null) {
            val b = a.on(service)
            fun model(m: String) { if (m != a.model) move(a, service, m) }
            if (service.preset.style != ApiStyle.ON_DEVICE)
                runs.field("model", s(R.string.ai_model), b.model, hint = s(R.string.ai_model_none)) { model(it) }
            runs.row(s(if (service.preset.style == ApiStyle.ON_DEVICE) R.string.ai_model else R.string.ai_load_models),
                if (service.preset.style == ApiStyle.ON_DEVICE) LocalCatalogue.of(b.model)?.name ?: b.model.ifEmpty { s(R.string.ai_model_none) } else null, key = "load_models") { models(service, b.model, ::model) }
            runs.switch(s(R.string.ai_use_tools), s(if (service.preset.style == ApiStyle.ON_DEVICE) R.string.ai_local_tools_summary else R.string.ai_use_tools_summary), a.tools, enabled = true) { on -> edit { it.copy(tools = on) } }
            runs.row(s(R.string.ai_service_open), key = "service_open") { open("ai_backend:${service.id}") }
        }

        val memory = screen.header(s(R.string.ai_memory))
        memory.switch(s(R.string.ai_compact_auto), s(R.string.ai_compact_auto_summary), a.compact, enabled = true) { on -> edit { it.copy(compact = on) } }

        screen.header(s(R.string.access_may)).row(s(R.string.access_backend_row), s(R.string.access_backend_row_summary), key = "access") { access(AccessFragment.agent(id)) }

        val more = screen.header(s(R.string.ai_conversation))
        more.row(s(R.string.ai_conversation_open), key = "conversation") { Ai.host?.let { startActivity(it.chat(c, ChatStore.of(c).conversation(id))) } }
        val others = AgentStore.all(c).filter { it.id != id }
        // this conversation stays as it is
        if (others.isNotEmpty()) more.row(s(R.string.ai_agents_add), s(R.string.ai_agents_add_summary, a.name), key = "add") {
            choose(others) { ids -> Ai.host?.let { startActivity(it.chat(c, ChatEngine.group(c, listOf(id) + ids))) } }
        }
        notifies(more, ChatStore.of(c).with(id, groups = false).firstOrNull { ChatStore.of(c).chat(it)?.kind == Chat.AGENT } ?: 0) { ChatStore.of(c).conversation(id) }
        val earlier = ChatStore.of(c).earlier(id).size
        if (earlier > 0) more.row(s(R.string.ai_earlier), resources.getQuantityString(R.plurals.ai_earlier_n, earlier, earlier), key = "earlier") { open("ai_earlier:$id") }
        if (AgentStore.main(c)?.id == id) more.row(s(R.string.ai_is_default), s(R.string.ai_default_summary), tap = null)
        else more.row(s(R.string.ai_make_default), s(R.string.ai_default_summary), key = "make_default") { AgentStore.setMain(c, id); build() }
        more.row(s(R.string.ai_agent_delete), key = "remove") {
            confirm(s(R.string.ai_agent_delete_q_text), s(R.string.ai_delete), s(R.string.ai_agent_delete_q, a.name)) {
                AgentStore.remove(c, id)
                if (parentFragmentManager.backStackEntryCount > 0) back() else activity?.finish()
            }
        }
    }

    /** [a] on [service] with [model] from now on; asked about first when that is somewhere else than it was. */
    private fun move(a: Agent, service: Backend, model: String) {
        val c = requireContext()
        val new = a.copy(service = service.id, model = model)
        val old = AgentStore.on(c, a)
        fun go() { AgentStore.save(c, new); if (isAdded) build() }
        if (old == null || !AgentStore.moves(old, new.on(service))) return go()
        confirm(Access.words(c).runs(Place.of(new.on(service))) + ".\n\n" + s(R.string.ai_moves_text), s(R.string.ai_moves_yes), s(R.string.ai_moves, a.name)) { go() }
    }

    /** The models [b] offers, to choose one. */
    private fun models(b: Backend, now: String, chosen: (String) -> Unit) {
        toast(s(R.string.ai_loading_models))
        val withKey = Ai.config(requireContext()).withKey(b)
        io.execute {
            val r = runCatching { Client.models(withKey) }
            main.post {
                if (!isAdded) return@post
                r.onFailure { toast(it.message.orEmpty()) }.onSuccess { ms ->
                    if (ms.isEmpty()) { toast(s(if (b.preset.style == ApiStyle.ON_DEVICE) R.string.ai_local_none else R.string.ai_no_models)); return@onSuccess }
                    val shown = ms.map { if (it.name == it.id) CloudCompanion.modelName(withKey, it.id) else it.name }
                    AlertDialog.Builder(requireContext()).setTitle(R.string.ai_model)
                        .setSingleChoiceItems(shown.toTypedArray(), ms.indexOfFirst { it.id == now }) { d, i -> d.dismiss(); chosen(ms[i].id) }.show()
                }
            }
        }
    }

    private val pickPhoto = registerForActivityResult(androidx.activity.result.contract.ActivityResultContracts.PickVisualMedia()) { uri ->
        val c = context?.applicationContext
        val a = c?.let { AgentStore.get(it, page.substringAfter(':')) }
        if (uri == null || a == null) return@registerForActivityResult
        val bad = s(R.string.ai_agent_photo_bad)
        Thread({
            val ok = AgentStore.setPhoto(c, a, uri)
            main.post { if (!ok) Toast.makeText(c, bad, Toast.LENGTH_SHORT).show() else if (isAdded) build() }
        }, "messaging-agent-photo").start()
    }

    private fun chat() = page.substringAfter(':').toLongOrNull()?.let { ChatStore.of(requireContext()).chat(it) }

    /** Who is in a conversation that an app has with an agent: each with the page of its own. */
    private fun group(screen: PreferenceGroup) {
        val c = requireContext()
        val chat = chat() ?: return
        if (chat.kind == Chat.GROUP) return agents(screen, chat)
        val app = AppSubject.fromJson(chat.origin)
        val there = app?.let { Access.app(c, it.pkg) }
        screen.note(s(R.string.ai_group_note, chat.app))
        screen.row(chat.app, s(if (there == null) R.string.ai_group_app_gone else R.string.ai_group_app), key = "app", icon = Ai.host?.app(c, chat),
            tap = there?.let { t -> { access(AccessFragment.page(AppSubject.PREFIX + t.pkg)) } })
        val a = AgentStore.get(c, chat.agent) ?: return
        screen.row(a.name, s(R.string.ai_group_agent), key = "agent", icon = Ai.host?.tile(c, a)) { open(agent(a.id)) }
        val earlier = ChatStore.of(c).earlier(chat).size
        if (earlier > 0) screen.row(s(R.string.ai_earlier), resources.getQuantityString(R.plurals.ai_group_earlier, earlier, earlier, chat.app), key = "earlier") { open("ai_group_earlier:${chat.id}") }
    }

    /** A group of agents: what it is called, and who is in it. */
    private fun agents(screen: PreferenceGroup, chat: Chat) {
        val c = requireContext()
        val present = ChatEngine.present(c, chat.id)
        screen.note(s(R.string.ai_agents_note, Round.MOST))
        screen.field("name", s(R.string.ai_label), chat.title, hint = present.values.joinToString(", "), words = true) { v -> ChatEngine.rename(c, chat.id, v.take(100)) }
        notifies(screen, chat.id)
        val here = screen.header(s(R.string.ai_agents_here))
        present.forEach { (id, name) ->
            val a = AgentStore.get(c, id) ?: return@forEach
            here.row(name, a.purpose.trim().substringBefore('\n').ifEmpty { null }, key = "agent_$id", icon = Ai.host?.tile(c, a.copy(name = name))) {
                menu(name, listOf(s(R.string.ai_agents_page) to { open(agent(id)) }, s(R.string.ai_agents_remove) to { ChatEngine.leaves(c, chat.id, id); build() }))
            }
        }
        val others = AgentStore.all(c).filter { it.id !in present }
        if (others.isNotEmpty()) here.row(s(R.string.ai_agents_add), key = "add") { choose(others) { ids -> ids.forEach { ChatEngine.joins(c, chat.id, it) }; build() } }
    }

    // ---- beside a conversation with people ----

    /** The conversation the page is about and who is beside it, as last read. */
    private var talk: Talk? = null
    private class Here(val members: List<Beside.Member>, val others: List<Agent>, val said: Boolean)
    private var here: Here? = null
    private var reading = false

    /** Read in the background, then shown: Messaging's database is not for the main thread. [again]: once more after a change. */
    private fun read(key: String) {
        if (reading) return
        reading = true
        val app = requireContext().applicationContext
        io.execute {
            val t = Ai.talks?.talk(key)
            val m = t?.let { Beside.members(app, it) }.orEmpty()
            val now = Here(m, AgentStore.all(app).filter { a -> m.none { it.agent.id == a.id } }, ChatStore.of(app).let { s -> s.beside(key).let { it > 0 && s.newest(it) > 0 } })
            main.post { reading = false; if (isAdded) { talk = t; here = now; shown = true; build(); shown = false } }
        }
    }
    /** [build] shows what was just read, and does not read again. */
    private var shown = false

    private fun beside(screen: PreferenceGroup, key: String) {
        if (!shown) read(key)
        val c = requireContext()
        val t = talk ?: return; val h = here ?: return
        val app = c.applicationContext
        /** Changes something away from the screen, and shows it. */
        fun then(run: () -> Unit) { io.execute { run(); main.post { if (isAdded) build() } } }
        if (t.closed) screen.note(s(R.string.ai_beside_closed))
        else {
            screen.note(s(R.string.ai_beside_note) + if (h.members.size > 1) " " + s(R.string.ai_beside_note_several) else "")
            if (h.others.isNotEmpty()) screen.row(s(R.string.ai_agents_add), key = "add") {
                menu(s(R.string.ai_agents_add), h.others.map { a -> a.name to { BesideAsk.join(requireActivity(), key, a.id) { if (isAdded) build() } } })
            } else if (h.members.isEmpty()) screen.row(s(R.string.ai_agent_new), s(R.string.access_agents_none), key = "agent_new") { open(NEW) }
        }
        h.members.forEach { m ->
            val b = AgentStore.on(c, m.agent)
            val g = screen.header(m.name)
            g.row(m.name, if (b == null) s(R.string.ai_agent_no_service_note) else s(if (!m.asks) R.string.ai_beside_reads else if (m.near != Gate.Near.MAY) R.string.ai_beside_not_let else if (m.news) R.string.ai_beside_asks else R.string.ai_beside_encrypted), key = "agent_${m.agent.id}", icon = Ai.host?.tile(c, m.agent.copy(name = m.name))) { open(agent(m.agent.id)) }
            if (b != null) {
                val who = b.subject(); val words = Access.words(c)
                if (m.asks) g.row(s(R.string.ai_beside_let), key = "let_${m.agent.id}") { BesideAsk.join(requireActivity(), key, m.agent.id) { if (isAdded) build() } }
                val p = t.person
                g.addPreference(SwitchPreferenceCompat(g.context).apply {
                    this.key = "news_${m.agent.id}"; isPersistent = false; isSingleLineTitle = false; title = s(R.string.access_news_title); isChecked = m.news
                    isEnabled = p != null || m.news
                    summary = if (p == null) s(R.string.ai_beside_news_contact) else s(R.string.access_news_note)
                    setOnPreferenceChangeListener { _, v ->
                        fun set() = then {
                            if (v == true && Access.gate.task(who).isBlank()) Access.gate.setTask(who, app.getString(R.string.access_news_task_first), b.label)
                            Beside.setNews(t, b, v == true)
                        }
                        if (v == true) confirm(s(R.string.ai_beside_news_q_text, p!!.name) + " " + words.given(Place.of(b)), s(R.string.access_others_turn_on), s(R.string.access_news_q, m.name)) { set() } else set()
                        false
                    }
                })
                if (m.news && p != null) {
                    g.field("task_${m.agent.id}", s(R.string.access_news_task), Access.gate.task(who), hint = s(R.string.access_news_task_none), lines = true) { v -> Access.gate.setTask(who, v, b.label) }
                    g.row(s(R.string.access_aids), s(R.string.ai_beside_aids), key = "aids_${m.agent.id}") { access(AccessFragment.agent(m.agent.id)) }
                    if (Access.gate.rule(who, Capability.SEND) != Rule.DENY) g.addPreference(SwitchPreferenceCompat(g.context).apply {
                        this.key = "alone_${m.agent.id}"; isPersistent = false; isSingleLineTitle = false; title = s(R.string.access_alone_to, p.name); summary = s(R.string.access_alone_note)
                        isChecked = Access.gate.aids(who).alone.any { it.key == p.key }
                        setOnPreferenceChangeListener { _, v ->
                            fun set() = then { Access.gate.setAlone(who, p, v == true) }
                            if (v == true) confirm(s(R.string.access_alone_q_text, p.name), s(R.string.access_others_turn_on), s(R.string.access_alone_q, p.name)) { set() } else set()
                            false
                        }
                    })
                }
            }
            g.row(s(R.string.ai_beside_remove), key = "remove_${m.agent.id}") {
                also(s(R.string.ai_beside_remove_q, m.name), if (m.news && t.person != null) s(R.string.ai_beside_remove_news, t.person.name) else s(R.string.ai_beside_remove_text), s(R.string.ai_beside_remove_also), s(R.string.access_remove)) { words -> then { Beside.leave(app, t, m.agent.id, words) } }
            }
        }
        if (!h.said) return
        val more = screen.header(s(R.string.ai_memory))
        if (h.members.any { !it.asks }) more.row(s(R.string.ai_beside_compact), s(R.string.ai_beside_compact_summary), key = "compact") { io.execute { ChatEngine.compact(app, ChatStore.of(app).beside(key)) }; toast(s(R.string.ai_compacting)) }
        more.row(s(R.string.ai_beside_clear), s(R.string.ai_beside_clear_summary), key = "clear") {
            also(s(R.string.ai_beside_clear_q), s(R.string.ai_beside_clear_text), s(R.string.ai_beside_clear_also), s(R.string.ai_beside_clear)) { words -> then { ChatEngine.clear(app, ChatStore.of(app).beside(key), words) } }
        }
    }

    /** A question with one more thing to tick. */
    private fun also(title: String, text: String, more: String, yes: String, run: (Boolean) -> Unit) {
        val b = AlertDialog.Builder(requireContext())
        val tick = android.widget.CheckBox(b.context).apply { this.text = more }
        val side = (20 * resources.displayMetrics.density).toInt()
        b.setTitle(title).setMessage(text).setView(android.widget.FrameLayout(b.context).apply { setPadding(side, side / 2, side, 0); addView(tick) })
            .setPositiveButton(yes) { _, _ -> run(tick.isChecked) }.setNegativeButton(android.R.string.cancel, null).show()
            // the question's own colour, not the page's
            .findViewById<android.widget.TextView>(android.R.id.message)?.let { tick.setTextColor(it.textColors) }
    }

    /** Whether the conversation makes notifications; [chat] 0: it has not begun yet. */
    private fun notifies(screen: PreferenceGroup, chat: Long, begin: () -> Long = { chat }) {
        val store = ChatStore.of(requireContext())
        screen.switch(s(R.string.ai_notify), null, store.chat(chat)?.muted != true, enabled = true) { on -> store.mute(begin(), !on) }
    }

    /** Some of [all], by their ids. */
    private fun choose(all: List<Agent>, chosen: (List<String>) -> Unit) {
        val on = BooleanArray(all.size)
        AlertDialog.Builder(requireContext()).setTitle(R.string.ai_agents_add).setMultiChoiceItems(all.map { it.name }.toTypedArray(), on) { _, i, yes -> on[i] = yes }
            .setPositiveButton(R.string.ai_agents_add_yes) { _, _ -> all.filterIndexed { i, _ -> on[i] }.map { it.id }.let { if (it.isNotEmpty()) chosen(it) } }
            .setNegativeButton(android.R.string.cancel, null).show()
    }

    /** The chats from before there was one conversation: read, not written in. */
    private fun earlier(screen: PreferenceGroup, chats: List<Chat>) {
        val c = requireContext()
        screen.note(s(R.string.ai_earlier_note))
        chats.forEach { ch ->
            screen.row(ch.title.ifEmpty { s(R.string.ai_conversation) }, android.text.format.DateUtils.formatDateTime(c, ch.updated, android.text.format.DateUtils.FORMAT_SHOW_DATE or android.text.format.DateUtils.FORMAT_SHOW_YEAR or android.text.format.DateUtils.FORMAT_SHOW_TIME),
                key = "chat_${ch.id}") { Ai.host?.let { startActivity(it.chat(c, ch.id)) } }
        }
    }

    private fun aiBackend(screen: PreferenceGroup, id: String) {
        val config = Ai.config(requireContext())
        val own = config as? OwnAiConfig
        val b = config.backend(id) ?: return
        val p = b.preset
        fun edit(f: (Backend) -> Backend) { own?.backend(id)?.let { own.save(f(it)) } }
        screen.note(p.name + (if (p.notes.isEmpty()) "" else " · " + p.notes))
        if (p.style == ApiStyle.ON_DEVICE) { localBackend(screen, b, own, ::edit); return }
        if (p.id == Providers.CLOUD_COMPANION) cloudCompanion(screen, b, own)
        screen.field("label", s(R.string.ai_label), b.label, enabled = own != null, words = true) { v -> if (v.isNotEmpty()) edit { it.copy(label = v) } }
        // a server of the user's own starts empty: the preset's address is only an example (a hint)
        val paired = CloudCompanion.viaBridge(b)
        if (paired) screen.row(s(R.string.ai_url), s(R.string.ai_cc_via_pairing), tap = null)
        else screen.field("url", s(R.string.ai_url), b.baseUrl, hint = p.defaultUrl, enabled = own != null) { v -> edit { it.copy(baseUrl = v) } }
        if (p.auth != Auth.NONE && own != null && !paired) {
            screen.field("key", s(R.string.ai_key), "", secret = true, kept = if (own.key(id).isNotEmpty()) s(R.string.ai_key_kept) else null) { v ->
                if (v.isNotBlank()) own.save(own.backend(id)!!, v)
            }
        }
        screen.row(s(R.string.ai_test), key = "test") {
            toast(s(R.string.ai_testing))
            val withKey = config.withKey(config.backend(id) ?: return@row)
            io.execute {
                val r = runCatching { Client.test(withKey) }
                main.post { toast(r.fold({ s(R.string.ai_test_ok, it) }, { it.message.orEmpty() })) }
            }
        }
        usedBy(screen, b, own)
    }

    /** The agents on [b], one more, and taking the service away. */
    private fun usedBy(screen: PreferenceGroup, b: Backend, own: OwnAiConfig?) {
        val c = requireContext()
        val all = AgentStore.all(c).filter { it.service == b.id }
        val group = screen.header(s(R.string.ai_assistants))
        all.forEach { a -> group.row(a.name, Access.words(c).model(b, a.on(b).model), key = "agent_${a.id}", icon = Ai.host?.tile(c, a)) { open(agent(a.id)) } }
        group.row(s(R.string.ai_agent_new), key = "agent_new") { make(b) }
        if (own != null) screen.row(s(R.string.ai_remove), key = "remove") {
            confirm(s(R.string.ai_remove_q) + (if (all.isEmpty()) "" else "\n\n" + s(R.string.ai_remove_used, all.joinToString(", ") { it.name })), s(R.string.ai_delete)) { own.remove(b.id); AgentStore.touched(); back() }
        }
    }

    private fun access(page: AccessFragment) { parentFragmentManager.beginTransaction().replace(this.id, page).addToBackStack("access").commit() }

    private fun menu(title: String, items: List<Pair<String, () -> Unit>>) {
        if (items.isEmpty()) return
        AlertDialog.Builder(requireContext()).setTitle(title).setItems(items.map { it.first }.toTypedArray()) { _, i -> items[i].second() }.show()
    }

    private fun progressLine(): String = ModelJob.status.entries.joinToString("\n") { (mid, st) ->
        val name = LocalCatalogue.all.firstOrNull { it.id == mid }?.name ?: mid
        when {
            st.error != null -> s(R.string.ai_local_failed, name, st.error)
            st.waiting -> s(if (ModelJob.wifiOnly(requireContext())) R.string.ai_local_waiting_wifi else R.string.ai_local_waiting, name)
            else -> s(R.string.ai_local_progress, name, if (st.total > 0) (st.done * 100 / st.total).toInt() else 0,
                ModelStore.mb(st.done), ModelStore.mb(st.total))
        }
    }

    /**
     * The service "On this phone": the models to download (the catalogue) with each one's state, the files the user
     * added, adding a file, Wi-Fi only, and trying a model. Which one an agent uses is chosen for the agent. Model files stay in Messaging's own storage.
     */
    private fun localBackend(screen: PreferenceGroup, b: Backend, own: OwnAiConfig?, edit: ((Backend) -> Backend) -> Unit) {
        val c = requireContext()
        val store = ModelStore(c)
        screen.field("label", s(R.string.ai_label), b.label, enabled = own != null, words = true) { v -> if (v.isNotEmpty()) edit { it.copy(label = v) } }
        val agents = AgentStore.all(c).filter { it.service == b.id }
        val models = screen.header(s(R.string.ai_local_models))
        if (!Local.available()) models.note(s(R.string.ai_local_unavailable))
        progressLine().takeIf { it.isNotEmpty() }?.let { models.note(it) }
        fun use(a: Agent, file: String) {
            // a catalogue model says whether it can call tools; a picked file is left as the user set it
            AgentStore.save(c, a.copy(model = file, tools = LocalCatalogue.of(file)?.tools ?: a.tools)); build()
        }
        fun users(file: String) = agents.filter { it.on(b).model == file }
        fun delete(file: String) = confirm(s(R.string.ai_local_delete_q), s(R.string.ai_delete)) {
            Local.release(); users(file).forEach { AgentStore.save(c, it.copy(model = "")) }
            if (b.model == file) edit { it.copy(model = "") }
            store.delete(file); build()
        }
        fun there(file: String): List<Pair<String, () -> Unit>> =
            agents.filter { it.on(b).model != file }.map { a -> s(R.string.ai_local_use, a.name) to { use(a, file) } } +
                listOf(s(R.string.ai_local_try) to { tryModel(b.copy(model = file)) }, s(R.string.ai_delete) to { delete(file) })
        fun state(file: String) = users(file).let { u -> if (u.isEmpty()) s(R.string.ai_local_on_phone) else s(R.string.ai_local_in_use, u.joinToString(", ") { it.name }) }
        LocalCatalogue.all.forEach { m ->
            val have = store.has(m.file)
            val st = ModelJob.status[m.id]
            val state = when {
                have -> state(m.file)
                st != null && st.error == null -> s(R.string.ai_local_downloading)
                else -> s(R.string.ai_local_size, ModelStore.mb(m.bytes))
            }
            models.row(m.name, listOf(state, m.licence, m.notes).joinToString(" · "), key = "model_${m.id}") {
                if (own == null) return@row
                menu(m.name, when {
                    have -> there(m.file)
                    st != null && st.error == null -> listOf(s(R.string.ai_local_stop) to { ModelJob.cancel(c, m) })
                    else -> listOf(s(R.string.ai_local_download, ModelStore.mb(m.bytes)) to {
                        when {
                            !store.room(m.bytes) -> toast(s(R.string.ai_local_no_room, ModelStore.mb(m.bytes)))
                            !ModelJob.start(c, m) -> toast(s(R.string.ai_local_refused))
                        }
                    })
                })
            }
        }
        // files the user added themselves
        store.installed().filter { LocalCatalogue.of(it.name) == null }.forEach { f ->
            models.row(f.name, listOf(state(f.name),
                s(R.string.ai_local_size, ModelStore.mb(f.length()))).joinToString(" · "), key = "file_${f.name}") {
                if (own == null) return@row
                menu(f.name, there(f.name))
            }
        }
        if (own != null) models.row(s(R.string.ai_local_add_file), s(R.string.ai_local_add_file_summary), key = "add_file") {
            pickModel.launch(arrayOf("*/*"))
        }
        screen.switch(s(R.string.ai_local_wifi), s(R.string.ai_local_wifi_summary), ModelJob.wifiOnly(c), enabled = own != null) { on -> ModelJob.setWifiOnly(c, on) }
        usedBy(screen, b, own)
    }

    private fun tryModel(b: Backend) {
        toast(s(R.string.ai_local_trying))
        val prompt = s(R.string.ai_local_try_prompt)
        io.execute {
            val r = runCatching { Client.chat(b, listOf(Message(Message.USER, prompt))) }
            main.post { if (isAdded) toast(r.fold({ s(R.string.ai_local_try_ok, it.trim().take(120)) }, { it.message.orEmpty() })) }
        }
    }

    /** A model file the user picked: copied into Messaging's storage, for any agent to use. */
    private val pickModel = registerForActivityResult(androidx.activity.result.contract.ActivityResultContracts.OpenDocument()) { uri ->
        if (uri == null) return@registerForActivityResult
        val ctx = requireContext().applicationContext
        var name = "model.litertlm"; var size = -1L
        ctx.contentResolver.query(uri, arrayOf(android.provider.OpenableColumns.DISPLAY_NAME, android.provider.OpenableColumns.SIZE), null, null, null)?.use { cur ->
            if (cur.moveToFirst()) { name = cur.getString(0) ?: name; size = if (cur.isNull(1)) -1 else cur.getLong(1) }
        }
        toast(s(R.string.ai_local_copying, name))
        val copied = getString(R.string.ai_local_copied)
        Thread({
            val r = runCatching { ModelStore(ctx).import(name, size, ctx.contentResolver.openInputStream(uri)!!) }
            main.post {
                r.onFailure { Toast.makeText(ctx, it.message.orEmpty(), Toast.LENGTH_SHORT).show() }.onSuccess { file ->
                    Toast.makeText(ctx, String.format(copied, file), Toast.LENGTH_SHORT).show()
                    if (isAdded) build()
                }
            }
        }, "messaging-model-import").start()
    }

    /**
     * A Cloud Companion service: a phone paired with it (through the Companion app) asks where its AI models are and
     * fills the address in, once by itself when there is none yet; without the Companion app the address is typed.
     */
    private fun cloudCompanion(screen: PreferenceGroup, b: Backend, own: OwnAiConfig?) {
        val c = requireContext()
        val bridge = CloudCompanion.bridge
        val group = screen.header(s(R.string.ai_cc))
        if (bridge == null) { group.note(s(R.string.ai_cc_manual)); return }
        ccNotes[b.id]?.let { group.note(it) }
        if (own == null) return
        fun ask() {
            ccNotes[b.id] = s(R.string.ai_cc_asking); build()
            bridge.ai(c) { ai, err ->
                if (!isAdded) return@ai
                ccNotes[b.id] = when {
                    err != null -> err
                    ai == null || !ai.configured -> s(R.string.ai_cc_off)
                    ai.gateway != null -> {
                        own.backend(b.id)?.let { own.save(CloudCompanion.apply(it, ai)) }
                        s(R.string.ai_cc_found_gateway, ai.gateway.providers.values.joinToString(", ").ifEmpty { "—" })
                    }
                    else -> {
                        own.backend(b.id)?.let { own.save(CloudCompanion.apply(it, ai)) }
                        s(if (ai.ollama) R.string.ai_cc_found_ollama else R.string.ai_cc_found, ai.url) +
                            (if (ai.reachable) "" else " " + s(R.string.ai_cc_unreachable))
                    }
                }
                build()
            }
        }
        group.row(s(R.string.ai_cc_find), s(R.string.ai_cc_find_summary), key = "cc_find") { ask() }
        // a new one: ask straight away
        if (b.baseUrl.isEmpty() && b.id !in ccNotes) main.post { if (isAdded) ask() }
    }

    /** One MCP server: its name, address, token, whether its tools are offered; List its tools tests it. */
    private fun aiMcp(screen: PreferenceGroup, id: String) {
        val config = Ai.config(requireContext())
        val own = config as? OwnAiConfig
        val m = config.mcpServers().firstOrNull { it.id == id } ?: return
        fun edit(f: (McpServer) -> McpServer) { own?.mcpServer(id)?.let { own.saveMcp(f(it)) } }
        screen.field("label", s(R.string.ai_label), m.label, enabled = own != null) { v -> if (v.isNotEmpty()) edit { it.copy(label = v) } }
        screen.field("url", s(R.string.ai_mcp_url), m.url, hint = "https://example.org/mcp", enabled = own != null) { v -> edit { it.copy(url = v) } }
        if (own != null) {
            screen.field("token", s(R.string.ai_mcp_token), "", secret = true, kept = if (own.mcpToken(id).isNotEmpty()) s(R.string.ai_mcp_token_kept) else null) { v ->
                if (v.isNotBlank()) own.saveMcp(own.mcpServer(id)!!, v)
            }
        }
        screen.switch(s(R.string.ai_mcp_on), null, m.enabled, enabled = own != null) { on -> edit { it.copy(enabled = on) } }
        screen.row(s(R.string.ai_mcp_test), key = "mcp_test") {
            toast(s(R.string.ai_testing))
            val now = config.mcpServers().firstOrNull { it.id == id }?.copy(token = config.mcpToken(id)) ?: return@row
            io.execute {
                val client = Mcp(now)
                val r = runCatching { client.initialize(); client.tools().also { client.close() } }
                main.post { toast(r.fold({ t -> s(R.string.ai_mcp_test_ok, t.size, t.joinToString(", ") { it.name }.take(200)) }, { it.message.orEmpty() })) }
            }
        }
        if (own == null) return
        screen.row(s(R.string.ai_mcp_remove), key = "mcp_remove") {
            confirm(s(R.string.ai_mcp_remove_q), s(R.string.ai_delete)) { own.removeMcp(id); back() }
        }
    }
}
