// SPDX-License-Identifier: AGPL-3.0-only
package com.bompotis.etesian.messaging.chat

import android.annotation.SuppressLint
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.text.InputType
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.preference.EditTextPreference
import androidx.preference.Preference
import androidx.preference.PreferenceCategory
import androidx.preference.PreferenceFragmentCompat
import androidx.preference.PreferenceGroup
import androidx.preference.SwitchPreferenceCompat

/**
 * The accounts' pages, as pages of Messaging's settings: the list, adding one, one account (its connection, how it
 * receives, its keys), and a contact's devices. One fragment a page ([page]: "accounts", "add", "account:<id>",
 * "keys:<id>:<address>"); the activity around it only shows it.
 */
class AccountsFragment : PreferenceFragmentCompat() {
    companion object {
        private const val PAGE = "page"
        const val ACCOUNTS = "accounts"
        fun page(id: String) = AccountsFragment().apply { arguments = Bundle().apply { putString(PAGE, id) } }
        fun keys(account: Long, peer: String) = "keys:$account:$peer"
    }

    /** What a page shows, read before it is built. */
    private class Seen(val accounts: List<Account>, val runs: Map<Long, AccountRun>, val devices: List<Device>?, val name: String)

    private val main = Handler(Looper.getMainLooper())
    private val page get() = arguments?.getString(PAGE) ?: ACCOUNTS
    private val account get() = page.split(':').getOrNull(1)?.toLongOrNull() ?: 0L
    private val peer get() = page.split(':', limit = 3).getOrNull(2).orEmpty()
    /** What is typed on the page that adds an account. */
    private val typed = Bundle()
    private var devices: List<Device>? = null
    private var online = false
    private val changed = Runnable { load() }

    override fun onCreatePreferences(savedInstanceState: Bundle?, rootKey: String?) {
        savedInstanceState?.getBundle("typed")?.let { typed.putAll(it) }
        preferenceScreen = preferenceManager.createPreferenceScreen(preferenceManager.context)
        title("")
    }
    override fun onSaveInstanceState(out: Bundle) { super.onSaveInstanceState(out); out.putBundle("typed", Bundle(typed).apply { remove("password") }) }
    override fun onResume() { super.onResume(); Chat.listen(changed); load(); readDevices() }
    override fun onPause() { super.onPause(); Chat.unlisten(changed) }

    private fun s(id: Int, vararg a: Any): String = getString(id, *a)
    private fun toast(id: Int) { context?.let { Toast.makeText(it, id, Toast.LENGTH_SHORT).show() } }
    private fun open(id: String) { parentFragmentManager.beginTransaction().replace(this.id, page(id)).addToBackStack(id).commit() }
    private fun back() { if (parentFragmentManager.backStackEntryCount > 0) parentFragmentManager.popBackStack() else activity?.finish() }
    private fun work(f: (Engine) -> Unit) = Chat.io.execute { f(Chat.engine()) }
    private fun shown(f: () -> Unit) = main.post { if (isAdded && isResumed) f() }

    private fun load() = work { e ->
        val seen = Seen(e.db.accounts(), e.all().associateBy { it.account.id }, devices, if (peer.isEmpty()) "" else e.db.conv(account, peer)?.title ?: peer)
        shown {
            // the keys are there once the account was online
            val on = seen.runs[account]?.link == Link.ONLINE
            if (on && !online) readDevices()
            online = on
            build(seen)
        }
    }

    /** The account's thread knows the keys; it may be waiting for a server, so the page does not wait for it. */
    private fun readDevices() {
        if (account == 0L) return
        val who = peer.ifEmpty { null }
        work { e -> e.run(account)?.ask { d -> val l = d.devices(who); main.post { devices = l; if (isResumed) load() } } }
    }
    private fun trust(d: Device, level: Trust) = work { e -> e.run(account)?.ask { it.trust(d, level); readDevices() } }

    // ---- rows ----

    private fun PreferenceGroup.note(text: String) = addPreference(Preference(context).apply { summary = text; isSelectable = false; isPersistent = false })
    private fun PreferenceGroup.header(text: String): PreferenceCategory = PreferenceCategory(context).apply { title = text }.also { addPreference(it) }
    private fun PreferenceGroup.row(title: String, summary: String? = null, key: String? = null, tap: (() -> Unit)?) = addPreference(Preference(context).apply {
        this.title = title; this.summary = summary; isPersistent = false
        key?.let { this.key = it }
        if (tap == null) isSelectable = false else setOnPreferenceClickListener { tap(); true }
    })
    private fun PreferenceGroup.field(key: String, label: String, value: String, hint: String, type: Int = InputType.TYPE_TEXT_VARIATION_URI, secret: Boolean = false, set: (String) -> Unit) =
        addPreference(EditTextPreference(context).apply {
            this.key = key; title = label; dialogTitle = label; isPersistent = false
            text = if (secret) "" else value
            summary = if (secret) hint else value.ifEmpty { hint }
            setOnBindEditTextListener { e ->
                if (!secret) e.hint = hint
                e.inputType = if (type == InputType.TYPE_CLASS_NUMBER) type else InputType.TYPE_CLASS_TEXT or if (secret) InputType.TYPE_TEXT_VARIATION_PASSWORD else type
                e.setSelection(e.text.length)
            }
            // a password may begin or end with a space: it is taken as it is
            setOnPreferenceChangeListener { _, v -> set((v as String).let { if (secret) it else it.trim() }); false }
        })

    private fun confirm(question: String, yes: String, run: () -> Unit) {
        AlertDialog.Builder(requireContext()).setMessage(question).setPositiveButton(yes) { _, _ -> run() }.setNegativeButton(android.R.string.cancel, null).show()
    }

    // ---- pages ----

    private fun title(name: String) {
        activity?.title = when {
            page == "add" -> s(R.string.chat_add)
            page.startsWith("keys:") -> s(R.string.chat_keys)
            page.startsWith("account:") -> name.ifEmpty { s(R.string.chat_accounts) }
            else -> s(R.string.chat_accounts)
        }
    }

    private fun build(seen: Seen) {
        val screen = preferenceManager.createPreferenceScreen(preferenceManager.context)
        val a = seen.accounts.firstOrNull { it.id == account }
        // filled first and shown then: the page keeps its place when something on it changes
        when {
            page == "add" -> add(screen, seen)
            page.startsWith("keys:") -> keys(screen, seen)
            page.startsWith("account:") -> if (a == null) { back(); return } else account(screen, a, seen)
            else -> accounts(screen, seen)
        }
        val place = listView?.layoutManager?.onSaveInstanceState()
        preferenceScreen = screen
        listView?.layoutManager?.onRestoreInstanceState(place)
        title(a?.address.orEmpty())
    }

    private fun accounts(screen: PreferenceGroup, seen: Seen) {
        screen.note(s(R.string.chat_accounts_note))
        seen.accounts.forEach { a -> screen.row(a.address, ChatService.state(requireContext(), seen.runs[a.id]), key = "account_${a.id}") { open("account:${a.id}") } }
        screen.row(s(R.string.chat_add), s(R.string.chat_add_summary), key = "chat_add") { open("add") }
        screen.note(s(R.string.chat_encryption_note))
    }

    private fun PreferenceGroup.where(server: String, port: String, set: (String, String) -> Unit) {
        field("server", s(R.string.chat_server), server, s(R.string.chat_server_hint)) { set(it, port) }
        field("port", s(R.string.chat_port), port, s(R.string.chat_port_hint), InputType.TYPE_CLASS_NUMBER) { set(server, it) }
    }
    private fun port(s: String) = s.toIntOrNull()?.takeIf { it in 1..65535 } ?: 0

    private fun add(screen: PreferenceGroup, seen: Seen) {
        fun put(k: String, v: String) { typed.putString(k, v); load() }
        fun got(k: String) = typed.getString(k).orEmpty()
        screen.field("address", s(R.string.chat_address), got("address"), s(R.string.chat_address_hint), InputType.TYPE_TEXT_VARIATION_EMAIL_ADDRESS) { put("address", it) }
        screen.field("password", s(R.string.chat_password), "", s(if (got("password").isEmpty()) R.string.chat_password_none else R.string.chat_password_kept), secret = true) { put("password", it) }
        screen.row(s(R.string.chat_sign_in), key = "sign_in") {
            val address = Drivers.valid(got("address"))
            when {
                address == null -> toast(R.string.chat_bad_address)
                got("password").isEmpty() -> toast(R.string.chat_need_password)
                seen.accounts.any { it.address == address } -> toast(R.string.chat_twice)
                else -> work { e ->
                    val id = e.save(Account(0, address, got("password"), got("server"), port(got("port")), resource = "etesian-" + java.util.UUID.randomUUID().toString().take(8)))
                    shown { typed.clear(); back(); open("account:$id") }
                }
            }
        }
        screen.header(s(R.string.chat_where)).where(got("server"), got("port")) { h, p -> typed.putString("server", h); put("port", p) }
        screen.note(s(R.string.chat_encryption_note))
    }

    @SuppressLint("BatteryLife") // a messaging app that keeps its own connection is what this is for; the user asks for it
    private fun account(screen: PreferenceGroup, a: Account, seen: Seen) {
        val c = requireContext()
        fun save(n: Account) = work { it.save(n) }
        screen.row(s(R.string.chat_state), ChatService.state(c, seen.runs[a.id]), key = "state", tap = null)
        screen.field("password", s(R.string.chat_password), "", s(R.string.chat_password_kept), secret = true) { if (it.isNotEmpty()) save(a.copy(password = it)) }

        val receive = screen.header(s(R.string.chat_receive))
        val stays = a.receive == Receive.ALWAYS
        receive.addPreference(SwitchPreferenceCompat(receive.context).apply {
            key = "stay"; title = s(R.string.chat_stay); summary = s(if (stays) R.string.chat_stay_on else R.string.chat_stay_off); isPersistent = false; isChecked = stays
            setOnPreferenceChangeListener { _, v -> save(a.copy(receive = if (v as Boolean) Receive.ALWAYS else Receive.WHILE_OPEN)); true }
        })
        if (stays && !Chat.exempt(c)) receive.row(s(R.string.chat_battery), s(R.string.chat_battery_summary), key = "battery") {
            runCatching { startActivity(Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, Uri.parse("package:" + c.packageName))) }
        }

        val enc = screen.header(s(R.string.chat_encryption))
        enc.note(s(R.string.chat_encryption_note))
        val all = seen.devices.orEmpty()
        all.firstOrNull { it.own }?.let { enc.row(s(R.string.chat_this_phone), Words.fingerprint(it.fingerprint), key = "own_key", tap = null) }
        val others = screen.header(s(R.string.chat_other_devices))
        all.filter { !it.own && it.active }.ifEmpty { others.note(s(R.string.chat_no_other_devices)); null }?.let { l ->
            l.forEach { others.device(it) }
            others.row(s(R.string.chat_forget_others), s(R.string.chat_forget_others_summary)) {
                confirm(s(R.string.chat_forget_others_q), s(R.string.chat_forget_others)) { work { e -> e.run(a.id)?.ask { it.forgetOthers(); readDevices() } } }
            }
        }

        screen.header(s(R.string.chat_where)).where(a.server, if (a.port == 0) "" else a.port.toString()) { h, p -> save(a.copy(server = h, port = port(p))) }
        screen.row(s(R.string.chat_remove), key = "remove") { confirm(s(R.string.chat_remove_q, a.address), s(R.string.chat_remove)) { work { Chat.remove(a) } } }
    }

    private fun PreferenceGroup.device(d: Device) {
        val state = s(when (d.level) { Trust.VERIFIED -> R.string.chat_verified; Trust.TRUSTED -> R.string.chat_trusted; Trust.ASK -> R.string.chat_ask; Trust.REFUSED -> R.string.chat_blocked })
        row(s(R.string.chat_device, d.id), Words.fingerprint(d.fingerprint) + "\n" + state + if (d.active) "" else " · " + s(R.string.chat_inactive), key = "device_${d.id}") {
            val ways = listOf(R.string.chat_set_verified to Trust.VERIFIED, R.string.chat_set_trusted to Trust.TRUSTED, R.string.chat_set_blocked to Trust.REFUSED).filter { it.second != d.level }
            AlertDialog.Builder(requireContext()).setTitle(s(R.string.chat_device, d.id)).setItems(ways.map { s(it.first) }.toTypedArray()) { _, i -> trust(d, ways[i].second) }
                .setNegativeButton(android.R.string.cancel, null).show()
        }
    }

    private fun keys(screen: PreferenceGroup, seen: Seen) {
        screen.note(s(R.string.chat_keys_note, seen.name))
        val list = seen.devices ?: return
        if (list.isEmpty()) screen.note(s(R.string.chat_keys_none))
        list.sortedByDescending { it.active }.forEach { screen.device(it) }
        screen.note(s(R.string.chat_encryption_note))
    }
}
