package com.bompotis.etesian.messaging.ai

import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.text.InputType
import android.util.TypedValue
import android.view.Gravity
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.RadioButton
import android.widget.ScrollView
import android.widget.TextView
import androidx.activity.OnBackPressedCallback
import androidx.fragment.app.Fragment
import com.bompotis.etesian.messaging.access.Access
import com.bompotis.etesian.messaging.access.Place
import java.util.concurrent.Executors

/**
 * Making an agent, one question at a time: which AI, connecting to it (signing in where the service has that, else its
 * key, tried at once), which model, and what the agent is for. Nothing is kept of a service that did not answer, and the
 * agent is made at the end only. Everything else about it is on its own page ([AiSettingsFragment]).
 */
class AgentWizard : Fragment() {
    companion object {
        private const val SERVICE = "service"
        private const val AGENT = "agent"
        /** For an agent on a [service] that is there; without one it is asked for. [agent] false: only a service is set up. */
        fun of(service: String? = null, agent: Boolean = true) = AgentWizard().apply { arguments = Bundle().apply { putString(SERVICE, service); putBoolean(AGENT, agent) } }
        /** Longer lists get a field to search them. */
        private const val MANY = 12
    }

    private enum class Step { WHICH, OTHERS, CONNECT, MODEL, WHO }

    private val io = Executors.newSingleThreadExecutor()
    private val main = Handler(Looper.getMainLooper())
    private var step = Step.WHICH
    private var provider = ""
    private var service: String? = null
    private var model = ""
    private var purpose = 0
    private var error = ""
    private var busy = false
    private var models: List<Requests.Model>? = null
    private lateinit var root: LinearLayout
    private var next: Button? = null

    private val agent get() = arguments?.getBoolean(AGENT, true) != false
    private val ctx get() = requireContext()
    private val own get() = Ai.config(ctx) as? OwnAiConfig
    private val back = object : OnBackPressedCallback(false) { override fun handleOnBackPressed() = goBack() }
    private val signedIn: () -> Unit = { main.post { if (view != null) signIn() } }

    override fun onCreate(old: Bundle?) {
        super.onCreate(old)
        Ai.init(ctx)
        service = arguments?.getString(SERVICE)
        if (old != null) {
            step = Step.valueOf(old.getString("step")!!); provider = old.getString("provider")!!; service = old.getString("service"); model = old.getString("model")!!; purpose = old.getInt("purpose")
        } else if (service != null) step = Step.MODEL
        requireActivity().onBackPressedDispatcher.addCallback(this, back)
    }

    override fun onSaveInstanceState(out: Bundle) {
        super.onSaveInstanceState(out)
        out.putString("step", step.name); out.putString("provider", provider); out.putString("service", service); out.putString("model", model); out.putInt("purpose", purpose)
    }

    override fun onCreateView(i: LayoutInflater, parent: ViewGroup?, old: Bundle?): View =
        LinearLayout(ctx).apply { orientation = LinearLayout.VERTICAL }.also { root = it }

    override fun onViewCreated(v: View, old: Bundle?) { super.onViewCreated(v, old); show() }
    override fun onStart() { super.onStart(); SignIn.listen(signedIn); signIn() }
    override fun onStop() { super.onStop(); SignIn.unlisten(signedIn) }
    override fun onDestroy() { super.onDestroy(); main.removeCallbacksAndMessages(null); io.shutdown(); if (activity?.isFinishing == true) SignIn.cancel() }

    private fun s(id: Int, vararg a: Any): String = getString(id, *a)
    private fun go(to: Step) { step = to; error = ""; busy = false; show() }

    private fun goBack() {
        if (SignIn.state is SignIn.State.Waiting) SignIn.cancel()
        go(when (step) {
            Step.OTHERS -> Step.WHICH
            Step.CONNECT -> if (provider in first()) Step.WHICH else Step.OTHERS
            Step.WHO -> Step.MODEL
            else -> { service = null; Step.WHICH }
        })
    }

    // ---- the pieces of a page ----

    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()
    private fun colour(attr: Int) = ctx.obtainStyledAttributes(intArrayOf(attr)).let { a -> a.getColorStateList(0).also { a.recycle() } }

    private class Page(val body: LinearLayout, val foot: LinearLayout)

    private fun page(title: String, text: String?): Page {
        root.removeAllViews(); next = null
        val body = LinearLayout(ctx).apply { orientation = LinearLayout.VERTICAL; setPadding(0, dp(12), 0, dp(12)) }
        val foot = LinearLayout(ctx).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(16), dp(8), dp(16), dp(16)) }
        root.addView(ScrollView(ctx).apply { addView(body); isFillViewport = true }, LinearLayout.LayoutParams(-1, 0, 1f))
        root.addView(foot, LinearLayout.LayoutParams(-1, -2))
        body.words(title, 24f, android.R.attr.textColorPrimary).apply { if (android.os.Build.VERSION.SDK_INT >= 28) isAccessibilityHeading = true }
        text?.let { body.words(it, 16f, android.R.attr.textColorSecondary) }
        return Page(body, foot)
    }

    private fun LinearLayout.words(t: String, size: Float, attr: Int) = TextView(context).apply {
        text = t; setTextSize(TypedValue.COMPLEX_UNIT_SP, size); colour(attr)?.let { setTextColor(it) }; setPadding(dp(16), dp(6), dp(16), dp(6))
    }.also { addView(it) }

    private fun LinearLayout.wrong() {
        if (error.isEmpty()) return
        words(error, 16f, android.R.attr.textColorPrimary).apply { setTextColor(ctx.getColor(R.color.ai_wizard_wrong)); accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE }
    }

    /** A thing to choose: with a [ticked] mark in lists where one stays chosen, else a tap goes on. */
    private fun LinearLayout.choice(title: String, about: String?, ticked: Boolean? = null, logo: Int = 0, tap: () -> Unit) = LinearLayout(context).apply {
        orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL; minimumHeight = dp(64); setPadding(dp(16), dp(10), dp(16), dp(10))
        TypedValue().let { context.theme.resolveAttribute(android.R.attr.selectableItemBackground, it, true); setBackgroundResource(it.resourceId) }
        if (ticked != null) addView(RadioButton(context).apply { isChecked = ticked; isClickable = false; isFocusable = false; importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO }, LinearLayout.LayoutParams(-2, -2).apply { marginEnd = dp(8) })
        // the service's sign, white on a black tile as the pictures of people are
        if (logo != 0) addView(android.widget.ImageView(context).apply {
            setImageResource(logo); setColorFilter(android.graphics.Color.WHITE); setPadding(dp(9), dp(9), dp(9), dp(9))
            background = ButtonFace(0xFF1E1E21.toInt(), resources.displayMetrics.density); importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        }, LinearLayout.LayoutParams(dp(44), dp(44)).apply { marginEnd = dp(14) })
        addView(LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            addView(TextView(context).apply { typeface = android.graphics.Typeface.DEFAULT_BOLD; text = title; setTextSize(TypedValue.COMPLEX_UNIT_SP, 20f); colour(android.R.attr.textColorPrimary)?.let { setTextColor(it) } })
            if (!about.isNullOrEmpty()) addView(TextView(context).apply { text = about; setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f); colour(android.R.attr.textColorSecondary)?.let { setTextColor(it) } })
        }, LinearLayout.LayoutParams(0, -2, 1f))
        if (ticked == null) addView(android.widget.ImageView(context).apply { setImageResource(R.drawable.ai_wizard_go); imageTintList = colour(android.R.attr.textColorSecondary) }, LinearLayout.LayoutParams(-2, -2).apply { marginStart = dp(8) })
        if (ticked != null) { isSelected = ticked; stateDescription = if (ticked) s(R.string.ai_wizard_chosen) else null }
        setOnClickListener { tap() }
    }.also { addView(it, LinearLayout.LayoutParams(-1, -2)) }

    private fun LinearLayout.field(hint: String, value: String = "", type: Int = InputType.TYPE_CLASS_TEXT, secret: Boolean = false, changed: (String) -> Unit = {}) = EditText(context).apply {
        this.hint = hint; setText(value); inputType = type; if (secret) importantForAutofill = View.IMPORTANT_FOR_AUTOFILL_NO
        if (type and InputType.TYPE_TEXT_FLAG_MULTI_LINE != 0) { minLines = 2; gravity = Gravity.TOP }
        addTextChangedListener(object : android.text.TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
            override fun onTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
            override fun afterTextChanged(e: android.text.Editable) = changed(e.toString())
        })
    }.also { addView(it, LinearLayout.LayoutParams(-1, -2).apply { setMargins(dp(16), dp(8), dp(16), dp(8)) }) }

    /** [main]: the one that goes on, in the accent; the others are light. */
    private fun LinearLayout.button(text: String, main: Boolean = false, tap: () -> Unit) = Button(context).apply {
        this.text = text; isAllCaps = false; setTextSize(TypedValue.COMPLEX_UNIT_SP, 17f); typeface = android.graphics.Typeface.DEFAULT_BOLD
        setTextColor(if (main) android.graphics.Color.WHITE else 0xFF282828.toInt()); stateListAnimator = null
        background = ButtonFace(if (main) ButtonFace.ACCENT else 0xFFF0F0F1.toInt(), resources.displayMetrics.density)
        minHeight = dp(50); minimumHeight = dp(50); setPadding(dp(24), dp(8), dp(24), dp(8))
        setOnClickListener { tap() }
    }.also { b -> (if (parent is ScrollView) dp(16) else 0).let { m -> addView(b, LinearLayout.LayoutParams(-1, -2).apply { setMargins(m, dp(8), m, 0) }) } }

    private fun LinearLayout.waiting(text: String) = LinearLayout(context).apply {
        gravity = Gravity.CENTER_VERTICAL; setPadding(dp(16), dp(12), dp(16), dp(12))
        addView(ProgressBar(context), LinearLayout.LayoutParams(dp(28), dp(28)).apply { marginEnd = dp(12) })
        addView(TextView(context).apply { this.text = text; setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f); accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE }, LinearLayout.LayoutParams(0, -2, 1f))
    }.also { addView(it) }

    private fun show() {
        back.isEnabled = step != Step.WHICH && !(step == Step.MODEL && arguments?.getString(SERVICE) != null)
        activity?.title = s(if (agent) R.string.ai_agent_new else R.string.ai_add)
        when (step) {
            Step.WHICH -> which()
            Step.OTHERS -> others()
            Step.CONNECT -> connect()
            Step.MODEL -> model()
            Step.WHO -> who()
        }
    }

    // ---- which AI ----

    /** What most people look for, said in their words; the rest is one tap further. */
    private fun first() = listOfNotNull(Providers.CHATGPT, Providers.ANTHROPIC, Providers.OPENROUTER, Providers.ON_DEVICE.takeIf { Local.available() }, Providers.CLOUD_COMPANION.takeIf { companion() })
    private fun companion() = runCatching { ctx.packageManager.getPackageInfo("com.bompotis.etesian.companion", 0); true }.getOrDefault(false)

    private fun name(p: String) = when (p) { Providers.ANTHROPIC -> "Claude"; Providers.OPENAI -> s(R.string.ai_wizard_openai_key); else -> Providers.of(p).name }
    private fun logo(p: String) = when (p) {
        Providers.CHATGPT, Providers.OPENAI -> R.drawable.ai_logo_openai
        Providers.ANTHROPIC -> R.drawable.ai_logo_claude
        Providers.OPENROUTER -> R.drawable.ai_logo_openrouter
        Providers.OLLAMA -> R.drawable.ai_logo_ollama
        Providers.OPEN_WEBUI -> R.drawable.ai_logo_openwebui
        Providers.NOUS -> R.drawable.ai_logo_nousresearch
        Providers.ON_DEVICE -> R.drawable.ai_wizard_phone
        Providers.CLOUD_COMPANION -> R.drawable.ai_wizard_cloud
        else -> R.drawable.ai_wizard_more
    }
    private fun about(p: String) = when (p) {
        Providers.CHATGPT -> s(R.string.ai_wizard_chatgpt)
        Providers.ANTHROPIC -> s(R.string.ai_wizard_claude)
        Providers.OPENROUTER -> s(R.string.ai_wizard_openrouter)
        Providers.ON_DEVICE -> s(R.string.ai_wizard_phone)
        Providers.CLOUD_COMPANION -> s(R.string.ai_wizard_companion)
        else -> Providers.of(p).notes
    }

    private fun which() {
        val p = page(s(R.string.ai_wizard_which), s(R.string.ai_wizard_which_text))
        val there = if (agent) Ai.config(ctx).backends() else emptyList()
        there.forEach { b -> p.body.choice(b.label, s(R.string.ai_wizard_ready) + " · " + Access.words(ctx).runs(Place.of(b)), logo = logo(b.provider)) { service = b.id; model = b.model; models = null; go(Step.MODEL) } }
        if (own == null) return
        first().filter { f -> there.none { it.provider == f } }.forEach { f -> p.body.choice(name(f), about(f), logo = logo(f)) { pick(f) } }
        p.body.choice(s(R.string.ai_wizard_other), s(R.string.ai_wizard_other_text), logo = R.drawable.ai_wizard_more) { go(Step.OTHERS) }
    }

    private fun others() {
        val p = page(s(R.string.ai_wizard_other), null)
        // a second account of one that is there already is made here too
        Providers.all.filter { (it.style != ApiStyle.ON_DEVICE) && (it.id !in first() || Ai.config(ctx).backends().any { b -> b.provider == it.id }) }.forEach { f -> p.body.choice(name(f.id), about(f.id), logo = logo(f.id)) { pick(f.id) } }
    }

    private fun pick(p: String) {
        provider = p; service = null; model = ""; models = null
        if (p == Providers.ON_DEVICE) {
            val b = own?.let { o -> o.backends().firstOrNull { it.provider == p } ?: keep(o, Backend(Ai.newId(), p, Providers.of(p).name, "", "", tools = false), "") } ?: return
            service = b.id
            return go(if (agent) Step.MODEL else return done(b.id))
        }
        SignIn.seen()
        go(Step.CONNECT)
    }

    /** A service only: no agent comes of it by itself. */
    private fun keep(o: OwnAiConfig, b: Backend, key: String): Backend { ChatStore.of(ctx).service(b.id); o.save(b, key); return b }

    // ---- connecting ----

    private fun connect() = when {
        SignIn.offered(provider) -> signInPage()
        provider == Providers.CLOUD_COMPANION -> companionPage()
        else -> keyPage()
    }

    private fun signInPage() {
        val p = page(name(provider), s(if (provider == Providers.CHATGPT) R.string.ai_wizard_chatgpt_text else R.string.ai_wizard_openrouter_text))
        p.body.wrong()
        val st = SignIn.state
        if (st is SignIn.State.Waiting) {
            p.body.waiting(s(R.string.ai_signin_waiting))
            p.foot.button(s(R.string.ai_wizard_again)) { browse(st.url) }
        } else p.foot.button(s(R.string.ai_wizard_signin, name(provider)), true) {
            error = ""
            SignIn.begin(ctx, provider)
            (SignIn.state as? SignIn.State.Waiting)?.let { browse(it.url) }
        }
    }

    /** Follows the sign-in, which may have ended while the browser was in front. */
    private fun signIn() {
        if (step != Step.CONNECT || !SignIn.offered(provider)) return
        when (val st = SignIn.state) {
            is SignIn.State.Done -> { SignIn.seen(); connected(st.service) }
            is SignIn.State.Failed -> { SignIn.seen(); error = st.why; show() }
            else -> show()
        }
    }

    private fun browse(url: String) {
        try { startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)).addCategory(Intent.CATEGORY_BROWSABLE)) }
        catch (e: android.content.ActivityNotFoundException) { SignIn.cancel(); error = s(R.string.ai_wizard_no_browser); show() }
    }

    /** Where a key is made, for the services that have such a page. */
    private fun keys(p: String) = when (p) {
        Providers.ANTHROPIC -> "https://platform.claude.com/settings/keys"
        Providers.OPENAI -> "https://platform.openai.com/api-keys"
        Providers.NOUS -> "https://portal.nousresearch.com"
        else -> null
    }

    private fun keyPage(text: String? = null) {
        val preset = Providers.of(provider)
        val site = keys(provider)
        val p = page(name(provider), text ?: if (provider == Providers.ANTHROPIC) s(R.string.ai_wizard_claude_text) else if (site != null) s(R.string.ai_wizard_key_text) else preset.notes)
        var url: EditText? = null; var key: EditText? = null
        if (preset.ownServer) url = p.body.field(s(R.string.ai_url) + ", " + s(R.string.ai_wizard_like, preset.defaultUrl), type = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI)
        if (site != null) p.body.button(s(R.string.ai_wizard_key_open)) { browse(site) }
        if (preset.auth != Auth.NONE) {
            key = p.body.field(s(if (preset.keyRequired) R.string.ai_key else R.string.ai_wizard_key_optional), type = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD, secret = true)
            p.body.button(s(R.string.ai_wizard_paste)) {
                val clip = ctx.getSystemService(ClipboardManager::class.java).primaryClip?.takeIf { it.itemCount > 0 }?.getItemAt(0)?.coerceToText(ctx)?.toString()?.trim().orEmpty()
                if (clip.isNotEmpty()) key.setText(clip)
            }
        }
        p.body.wrong()
        if (busy) p.body.waiting(s(R.string.ai_testing))
        next = p.foot.button(s(R.string.ai_wizard_next), true) {
            val a = url?.text?.toString()?.trim().orEmpty(); val k = key?.text?.toString()?.trim().orEmpty()
            when {
                preset.ownServer && a.isEmpty() -> url?.error = s(R.string.ai_wizard_needed)
                preset.keyRequired && k.isEmpty() -> key?.error = s(R.string.ai_wizard_needed)
                else -> tryOut(Backend(Ai.newId(), provider, name(provider).takeIf { provider != Providers.OPENAI } ?: preset.name, if (preset.ownServer) a else preset.defaultUrl, "", key = k), p, listOfNotNull(url, key))
            }
        }
    }

    /** Asks the service for its models, which costs nothing and shows whether address and key are good; only then it is kept. */
    private fun tryOut(b: Backend, p: Page, fields: List<View>) {
        next?.isEnabled = false; fields.forEach { it.isEnabled = false }
        val wait = p.body.waiting(s(R.string.ai_testing))
        io.execute {
            val r = runCatching { Client.models(b) }
            main.post {
                if (view == null || step != Step.CONNECT) return@post
                r.onSuccess { ms -> own?.let { keep(it, b, b.key); connected(b.id, ms) } }.onFailure { e ->
                    // the page stays as it is, with what was typed
                    p.body.removeView(wait); next?.isEnabled = true; fields.forEach { it.isEnabled = true }
                    p.body.findViewWithTag<View>("wrong")?.let { p.body.removeView(it) }
                    error = if ((e as? AiException)?.code in 401..403) s(R.string.ai_wizard_refused) else e.message ?: s(R.string.ai_signin_failed)
                    p.body.wrong(); p.body.getChildAt(p.body.childCount - 1).tag = "wrong"
                    error = ""
                }
            }
        }
    }

    private fun companionPage() {
        val bridge = CloudCompanion.bridge ?: return keyPage(s(R.string.ai_cc_manual))
        if (error.isNotEmpty()) { val e = error; error = ""; return keyPage(e + "\n\n" + s(R.string.ai_cc_manual)) }
        page(name(provider), null).body.waiting(s(R.string.ai_cc_asking))
        bridge.ai(ctx) { ai, err ->
            if (view == null || step != Step.CONNECT || provider != Providers.CLOUD_COMPANION) return@ai
            if (err != null || ai == null || !ai.configured) { error = err ?: s(R.string.ai_cc_off); return@ai show() }
            val b = CloudCompanion.apply(Backend(Ai.newId(), provider, Providers.of(provider).name, "", ""), ai)
            // an older one names a server that wants a key of its own
            if (b.provider == Providers.OPEN_WEBUI) { provider = b.provider; return@ai keyPage(s(R.string.ai_cc_found, ai.url)) }
            own?.let { keep(it, b, "") }; connected(b.id)
        }
    }

    private fun connected(id: String, ms: List<Requests.Model>? = null) {
        service = id; model = ""; models = ms
        if (agent) go(Step.MODEL) else done(id)
    }

    /** Only a service was wanted: its page. */
    private fun done(id: String) {
        val fm = parentFragmentManager; val at = this.id
        fm.popBackStack(); fm.beginTransaction().replace(at, AiSettingsFragment.page("ai_backend:$id")).addToBackStack("ai_backend").commit()
    }

    // ---- which model ----

    private fun model() {
        val b = Ai.config(ctx).backend(service) ?: run { service = null; return go(Step.WHICH) }
        if (b.preset.style == ApiStyle.ON_DEVICE) return phoneModel()
        val p = page(s(R.string.ai_wizard_model), null)
        p.body.wrong()
        val ms = models
        if (ms == null) {
            if (error.isNotEmpty()) {
                p.foot.button(s(R.string.ai_wizard_retry), true) { error = ""; show() }
                if (b.provider == Providers.CHATGPT && own != null) p.foot.button(s(R.string.ai_wizard_signin, b.label)) { provider = b.provider; error = ""; SignIn.begin(ctx, provider, b.id); go(Step.CONNECT); (SignIn.state as? SignIn.State.Waiting)?.let { browse(it.url) } }
                return
            }
            p.body.waiting(s(R.string.ai_loading_models))
            val config = Ai.config(ctx)
            io.execute {
                val r = runCatching { Client.models(config.withKey(b)) }
                main.post {
                    if (view == null || step != Step.MODEL || service != b.id) return@post
                    r.onSuccess { models = it }.onFailure { error = it.message.orEmpty() }
                    show()
                }
            }
            return
        }
        val typed: (String) -> Unit = { model = it.trim(); next?.isEnabled = model.isNotEmpty() }
        if (ms.isEmpty()) p.body.field(s(R.string.ai_no_models), model, changed = typed)
        else {
            val first = ms.size <= MANY || b.provider == Providers.CHATGPT
            p.body.words(s(if (first) R.string.ai_wizard_model_text else R.string.ai_wizard_model_many), 16f, android.R.attr.textColorSecondary)
            if (ms.none { it.id == model }) model = if (first) ms[0].id else ""
            val list = LinearLayout(ctx).apply { orientation = LinearLayout.VERTICAL }
            val rows = LinkedHashMap<String, View>()
            fun fill(q: String) {
                list.removeAllViews(); rows.clear()
                fun label(m: Requests.Model) = if (m.name == m.id) CloudCompanion.modelName(b, m.id) else m.name
                val found = ms.filter { q.isBlank() || label(it).contains(q.trim(), true) || it.id.contains(q.trim(), true) }
                found.take(60).forEach { m -> rows[m.id] = list.choice(label(m), null, m.id == model) {
                    val old = rows[model]; model = m.id; listOfNotNull(old, rows[model]).forEach { v -> tick(v, v === rows[model]) }; next?.isEnabled = true } }
                if (found.size > 60) list.words(s(R.string.ai_wizard_more, found.size - 60), 14f, android.R.attr.textColorSecondary)
            }
            if (ms.size > MANY) p.body.field(s(R.string.ai_wizard_search), changed = ::fill)
            p.body.addView(list); fill("")
        }
        next = p.foot.button(s(R.string.ai_wizard_next), true) { go(Step.WHO) }.apply { isEnabled = model.isNotEmpty() }
    }

    private fun tick(row: View, on: Boolean) { ((row as ViewGroup).getChildAt(0) as RadioButton).isChecked = on; row.isSelected = on; row.stateDescription = if (on) s(R.string.ai_wizard_chosen) else null }

    private fun phoneModel() {
        val store = ModelStore(ctx); val all = LocalCatalogue.all
        val p = page(s(R.string.ai_wizard_model), s(R.string.ai_wizard_phone_text))
        val files = store.installed().map { it.name }.filter { LocalCatalogue.of(it) == null }
        if (model.isEmpty()) model = all.firstOrNull { store.has(it.file) }?.file ?: files.firstOrNull() ?: all.first().file
        fun row(file: String, title: String, about: String) = p.body.choice(title, about, file == model) { model = file; error = ""; show() }
        all.forEach { m -> row(m.file, m.name, listOf(if (store.has(m.file)) s(R.string.ai_local_on_phone) else s(R.string.ai_local_size, ModelStore.mb(m.bytes)), m.notes).joinToString(" · ")) }
        files.forEach { row(it, it, s(R.string.ai_local_on_phone)) }
        p.body.wrong()
        val m = LocalCatalogue.of(model)
        val get = m != null && !store.has(m.file) && ModelJob.status[m.id].let { it == null || it.error != null }
        next = p.foot.button(if (get) s(R.string.ai_local_download, ModelStore.mb(m!!.bytes)) else s(R.string.ai_wizard_next), true) {
            if (get) {
                error = if (!store.room(m!!.bytes)) s(R.string.ai_local_no_room, ModelStore.mb(m.bytes)) else if (!ModelJob.start(ctx, m)) s(R.string.ai_local_refused) else ""
                if (error.isNotEmpty()) return@button show()
            }
            go(Step.WHO)
        }
    }

    // ---- who it is ----

    private fun who() {
        val b = Ai.config(ctx).backend(service) ?: return go(Step.WHICH)
        val p = page(s(R.string.ai_wizard_who), null)
        val taken = AgentStore.all(ctx).map { it.name }
        fun free(n: String) = generateSequence(1) { it + 1 }.map { if (it == 1) n else "$n $it" }.first { it !in taken }
        val names = resources.getStringArray(R.array.ai_wizard_names); val texts = resources.getStringArray(R.array.ai_wizard_purposes); val words = resources.getStringArray(R.array.ai_wizard_for)
        val offered = names.indices.map { free(names[it].ifEmpty { b.label }) }
        p.body.words(s(R.string.ai_label), 14f, android.R.attr.textColorSecondary)
        val name = p.body.field(s(R.string.ai_label), offered[purpose], InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_CAP_WORDS)
        p.body.words(s(R.string.ai_purpose), 14f, android.R.attr.textColorSecondary)
        val rows = ArrayList<View>()
        lateinit var text: EditText
        words.forEachIndexed { i, w -> rows += p.body.choice(w, null, i == purpose) {
            // a name of the user's own stays
            if (name.text.toString() in offered) name.setText(offered[i])
            purpose = i; rows.forEachIndexed { n, v -> tick(v, n == i) }; text.setText(texts[i])
        } }
        text = p.body.field(s(R.string.ai_wizard_purpose_hint), texts[purpose], InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_CAP_SENTENCES or InputType.TYPE_TEXT_FLAG_MULTI_LINE)
        p.body.words(s(R.string.ai_wizard_sees) + " " + Access.words(ctx).runs(Place.of(b.copy(model = model))) + ".", 14f, android.R.attr.textColorSecondary)
        next = p.foot.button(s(R.string.ai_wizard_done), true) {
            val n = name.text.toString().trim().take(60)
            if (n.isEmpty()) { name.error = s(R.string.ai_wizard_needed); return@button }
            next?.isEnabled = false
            val app = ctx.applicationContext
            val a = Agent(Ai.newId(), n, b.id, model, purpose = text.text.toString().trim(), tools = LocalCatalogue.of(model)?.tools ?: b.tools, created = System.currentTimeMillis())
            io.execute {
                AgentStore.save(app, a)
                val chat = ChatStore.of(app).conversation(a.id)
                main.post { activity?.let { act -> Ai.host?.let { act.startActivity(it.chat(act, chat)) }; act.finish() } }
            }
        }
    }
}
