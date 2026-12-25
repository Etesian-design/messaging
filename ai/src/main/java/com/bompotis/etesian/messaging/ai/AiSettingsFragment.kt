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
import com.bompotis.etesian.messaging.access.Place
import java.util.concurrent.Executors

/**
 * The assistant's settings, as pages of Messaging's settings (preference screens, as its other pages are): the backends
 * (add one from the presets, its name, address, key, model, system prompt, tools, test, default, remove), Cloud
 * Companion's own page part, the models run on the phone ("On this phone": download, add a file, try), and the MCP servers. The pages and what each row does are Etesian Glance's
 * (SettingsActivity: ai, aiAdd, aiBackend, cloudCompanion, aiMcp); only the rows' looks are Messaging's. Shown
 * read-only when Etesian Settings manages the AI settings ([EtesianAiConfig]).
 *
 * One fragment per page ([page]: "ai", "ai_add", "ai_backend:<id>", "ai_mcp:<id>"); the host activity only shows it.
 */
class AiSettingsFragment : PreferenceFragmentCompat() {
    companion object {
        private const val PAGE = "page"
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

    override fun onResume() { super.onResume(); ModelJob.listen(modelsChanged); build() }

    override fun onPause() { super.onPause(); ModelJob.unlisten(modelsChanged) }

    override fun onDestroy() { super.onDestroy(); main.removeCallbacksAndMessages(null); io.shutdown() }

    /** A model's download started, moved on, ended or failed: an on-device backend's page shows it. */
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
            p == "ai_add" -> aiAdd(screen)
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
            p == "ai_add" -> s(R.string.ai_add)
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

    private fun PreferenceGroup.row(title: String, summary: String? = null, key: String? = null, tap: (() -> Unit)?) = addPreference(Preference(context).apply {
        this.title = title; this.summary = summary; isPersistent = false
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
                                      secret: Boolean = false, lines: Boolean = false, kept: String? = null, set: (String) -> Unit) =
        addPreference(EditTextPreference(context).apply {
            this.key = key; title = label; dialogTitle = label; isPersistent = false; isEnabled = enabled
            text = if (secret) "" else value
            summary = if (secret) kept else value.ifEmpty { hint }
            setOnBindEditTextListener { e ->
                e.hint = hint
                e.inputType = when {
                    secret -> InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
                    lines -> InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE or InputType.TYPE_TEXT_FLAG_CAP_SENTENCES
                    else -> InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI
                }
                e.setSelection(e.text.length)
            }
            setOnPreferenceChangeListener { _, v -> set((v as String).trim()); main.post { if (isAdded) build() }; false }
        })

    private fun confirm(question: String, yes: String, run: () -> Unit) {
        AlertDialog.Builder(requireContext()).setMessage(question).setPositiveButton(yes) { _, _ -> run() }
            .setNegativeButton(android.R.string.cancel, null).show()
    }

    // ---- pages ----

    private fun ai(screen: PreferenceGroup) {
        val config = Ai.config(requireContext())
        val own = config as? OwnAiConfig
        screen.note(s(if (own == null) R.string.ai_managed else R.string.ai_note))
        val backends = screen.header(s(R.string.ai_backends))
        val all = config.backends()
        if (all.isEmpty()) backends.note(s(R.string.ai_no_backends))
        val def = config.default()?.id
        all.forEach { b ->
            val model = LocalCatalogue.of(b.model)?.name ?: b.model
            val sum = listOfNotNull(Providers.of(b.provider).name, model.ifEmpty { null }, s(R.string.ai_default).takeIf { b.id == def }).joinToString(" · ")
            backends.row(b.label, sum, key = "backend_${b.id}") { open("ai_backend:${b.id}") }
        }
        if (own != null) backends.row(s(R.string.ai_add), s(R.string.ai_add_summary), key = "ai_add") { open("ai_add") }
        val mcp = screen.header(s(R.string.ai_mcp))
        val servers = config.mcpServers()
        mcp.note(s(if (servers.isEmpty()) R.string.ai_mcp_none else R.string.ai_mcp_note))
        servers.forEach { m -> mcp.row(m.label, if (m.enabled) m.url else s(R.string.ai_mcp_off) + " · " + m.url) { open("ai_mcp:${m.id}") } }
        if (own != null) mcp.row(s(R.string.ai_mcp_add), s(R.string.ai_mcp_add_summary), key = "ai_mcp_add") {
            val m = McpServer(Ai.newId(), s(R.string.ai_mcp_new), "")
            own.saveMcp(m); open("ai_mcp:${m.id}")
        }
    }

    /** Every preset Messaging can run: picking one sets up a backend with its defaults and opens it. */
    private fun aiAdd(screen: PreferenceGroup) {
        val own = Ai.config(requireContext()) as? OwnAiConfig ?: return
        Providers.all.forEach { p ->
            val local = p.style == ApiStyle.ON_DEVICE
            // a build without the runtime (the ROM's, until it carries LiteRT-LM) says so instead of offering it
            if (local && !Local.available()) { screen.row(p.name, s(R.string.ai_local_unavailable), tap = null); return@forEach }
            screen.row(p.name, p.notes, key = "preset_${p.id}") {
                val b = Backend(Ai.newId(), p.id, p.name, if (p.ownServer || local) "" else p.defaultUrl, "", tools = !local)
                own.save(b)
                if (own.backends().size == 1) own.setDefault(b.id)
                parentFragmentManager.popBackStack()
                open("ai_backend:${b.id}")
            }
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
        screen.field("label", s(R.string.ai_label), b.label, enabled = own != null) { v -> if (v.isNotEmpty()) edit { it.copy(label = v) } }
        // a server of the user's own starts empty: the preset's address is only an example (a hint)
        val paired = CloudCompanion.viaBridge(b)
        if (paired) screen.row(s(R.string.ai_url), s(R.string.ai_cc_via_pairing), tap = null)
        else screen.field("url", s(R.string.ai_url), b.baseUrl, hint = p.defaultUrl, enabled = own != null) { v -> edit { it.copy(baseUrl = v) } }
        if (p.auth != Auth.NONE && own != null && !paired) {
            screen.field("key", s(R.string.ai_key), "", secret = true, kept = if (own.key(id).isNotEmpty()) s(R.string.ai_key_kept) else null) { v ->
                if (v.isNotBlank()) own.save(own.backend(id)!!, v)
            }
        }
        screen.field("model", s(R.string.ai_model), b.model, hint = s(R.string.ai_model_none), enabled = own != null) { v -> edit { it.copy(model = v) } }
        screen.row(s(R.string.ai_load_models), key = "load_models") {
            toast(s(R.string.ai_loading_models))
            val withKey = config.withKey(config.backend(id) ?: return@row)
            io.execute {
                val r = runCatching { Client.models(withKey) }
                main.post {
                    if (!isAdded) return@post
                    r.onFailure { toast(it.message.orEmpty()) }.onSuccess { ms ->
                        if (ms.isEmpty()) { toast(s(R.string.ai_no_models)); return@onSuccess }
                        val shown = ms.map { if (it.name == it.id) CloudCompanion.modelName(withKey, it.id) else it.name }
                        AlertDialog.Builder(requireContext()).setTitle(R.string.ai_model)
                            .setSingleChoiceItems(shown.toTypedArray(), ms.indexOfFirst { it.id == config.backend(id)?.model }) { d, i ->
                                d.dismiss(); if (own != null) { edit { it.copy(model = ms[i].id) }; build() }
                            }.show()
                    }
                }
            }
        }
        screen.field("system_prompt", s(R.string.ai_system_prompt), b.systemPrompt, enabled = own != null, lines = true) { v -> edit { it.copy(systemPrompt = v) } }
        screen.switch(s(R.string.ai_use_tools), s(R.string.ai_use_tools_summary), b.tools, enabled = own != null) { on -> edit { it.copy(tools = on) } }
        access(screen, b)
        screen.row(s(R.string.ai_test), key = "test") {
            toast(s(R.string.ai_testing))
            val withKey = config.withKey(config.backend(id) ?: return@row)
            io.execute {
                val r = runCatching { Client.test(withKey) }
                main.post { toast(r.fold({ s(R.string.ai_test_ok, it) }, { it.message.orEmpty() })) }
            }
        }
        if (own == null) return
        if (config.default()?.id == id) screen.row(s(R.string.ai_is_default), tap = null)
        else screen.row(s(R.string.ai_make_default), key = "make_default") { own.setDefault(id); build() }
        screen.row(s(R.string.ai_remove), key = "remove") {
            confirm(s(R.string.ai_remove_q), s(R.string.ai_delete)) { own.remove(id); back() }
        }
    }

    /** What this backend's models may do with the messages and the phone: the rules' own page. */
    private fun access(screen: PreferenceGroup, b: Backend) = screen.row(s(R.string.access_backend_row), Access.words(requireContext()).runs(Place.of(b)), key = "access") {
        parentFragmentManager.beginTransaction().replace(this.id, AccessFragment.service(b.id)).addToBackStack("access").commit()
    }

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
     * An "On this phone" backend: the models to download (the catalogue) with each one's state, the files the user
     * added, adding a file, Wi-Fi only, and trying the chosen model. Model files stay in Messaging's own storage.
     */
    private fun localBackend(screen: PreferenceGroup, b: Backend, own: OwnAiConfig?, edit: ((Backend) -> Backend) -> Unit) {
        val c = requireContext()
        val store = ModelStore(c)
        screen.field("label", s(R.string.ai_label), b.label, enabled = own != null) { v -> if (v.isNotEmpty()) edit { it.copy(label = v) } }
        val models = screen.header(s(R.string.ai_local_models))
        if (!Local.available()) models.note(s(R.string.ai_local_unavailable))
        progressLine().takeIf { it.isNotEmpty() }?.let { models.note(it) }
        fun use(file: String) {
            // a catalogue model says whether it can call tools; a picked file is left as the user set it
            edit { old -> old.copy(model = file, tools = LocalCatalogue.of(file)?.tools ?: old.tools) }; build()
        }
        fun delete(file: String) = confirm(s(R.string.ai_local_delete_q), s(R.string.ai_delete)) {
            if (b.model == file) { Local.release(); edit { it.copy(model = "") } }
            store.delete(file); build()
        }
        LocalCatalogue.all.forEach { m ->
            val have = store.has(m.file)
            val st = ModelJob.status[m.id]
            val state = when {
                b.model == m.file && have -> s(R.string.ai_local_in_use)
                have -> s(R.string.ai_local_on_phone)
                st != null && st.error == null -> s(R.string.ai_local_downloading)
                else -> s(R.string.ai_local_size, ModelStore.mb(m.bytes))
            }
            models.row(m.name, listOf(state, m.licence, m.notes).joinToString(" · "), key = "model_${m.id}") {
                if (own == null) return@row
                menu(m.name, when {
                    have -> listOfNotNull((s(R.string.ai_local_use) to { use(m.file) }).takeIf { b.model != m.file }, s(R.string.ai_delete) to { delete(m.file) })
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
            models.row(f.name, listOf(s(if (b.model == f.name) R.string.ai_local_in_use else R.string.ai_local_on_phone),
                s(R.string.ai_local_size, ModelStore.mb(f.length()))).joinToString(" · "), key = "file_${f.name}") {
                if (own == null) return@row
                menu(f.name, listOfNotNull((s(R.string.ai_local_use) to { use(f.name) }).takeIf { b.model != f.name }, s(R.string.ai_delete) to { delete(f.name) }))
            }
        }
        if (own != null) models.row(s(R.string.ai_local_add_file), s(R.string.ai_local_add_file_summary), key = "add_file") {
            importFor = b.id; pickModel.launch(arrayOf("*/*"))
        }
        screen.switch(s(R.string.ai_local_wifi), s(R.string.ai_local_wifi_summary), ModelJob.wifiOnly(c), enabled = own != null) { on -> ModelJob.setWifiOnly(c, on) }
        screen.field("system_prompt", s(R.string.ai_system_prompt), b.systemPrompt, enabled = own != null, lines = true) { v -> edit { it.copy(systemPrompt = v) } }
        screen.switch(s(R.string.ai_use_tools), s(R.string.ai_local_tools_summary), b.tools, enabled = own != null) { on -> edit { it.copy(tools = on) } }
        access(screen, b)
        screen.row(s(R.string.ai_local_try), key = "local_try") {
            val now = Ai.config(c).backend(b.id) ?: return@row
            if (now.model.isEmpty()) { toast(s(R.string.ai_local_choose)); return@row }
            toast(s(R.string.ai_local_trying))
            val prompt = s(R.string.ai_local_try_prompt)
            io.execute {
                val r = runCatching { Client.chat(now, listOf(Message(Message.USER, prompt))) }
                main.post { if (isAdded) toast(r.fold({ s(R.string.ai_local_try_ok, it.trim().take(120)) }, { it.message.orEmpty() })) }
            }
        }
        if (own == null) return
        if (Ai.config(c).default()?.id == b.id) screen.row(s(R.string.ai_is_default), tap = null)
        else screen.row(s(R.string.ai_make_default), key = "make_default") { own.setDefault(b.id); build() }
        screen.row(s(R.string.ai_remove), key = "remove") {
            confirm(s(R.string.ai_remove_q), s(R.string.ai_delete)) { own.remove(b.id); back() }
        }
    }

    /** The backend a file is being picked for: kept over the picker (the page may be made again meanwhile). */
    private var importFor: String? = null

    /** A model file the user picked: copied into Messaging's storage, then used by the backend it was picked for. */
    private val pickModel = registerForActivityResult(androidx.activity.result.contract.ActivityResultContracts.OpenDocument()) { uri ->
        val id = importFor ?: page.substringAfter(':', "")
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
                    (Ai.config(ctx) as? OwnAiConfig)?.let { own -> own.backend(id)?.let { own.save(it.copy(model = file)) } }
                    Toast.makeText(ctx, String.format(copied, file), Toast.LENGTH_SHORT).show()
                    if (isAdded) build()
                }
            }
        }, "messaging-model-import").start()
    }

    /**
     * A Cloud Companion backend: a phone paired with it (through the Companion app) asks where its AI models are and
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
