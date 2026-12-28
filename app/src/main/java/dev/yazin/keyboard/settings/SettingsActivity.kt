package dev.yazin.keyboard.settings

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.text.InputType
import android.view.inputmethod.InputMethodManager
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.widget.Toolbar
import androidx.core.os.bundleOf
import androidx.fragment.app.FragmentTransaction
import androidx.preference.EditTextPreference
import androidx.preference.ListPreference
import androidx.preference.MultiSelectListPreference
import androidx.preference.Preference
import androidx.preference.PreferenceFragmentCompat
import androidx.preference.PreferenceScreen
import androidx.preference.SwitchPreferenceCompat
import dev.yazin.keyboard.R
import dev.yazin.keyboard.chat.ChatFiles
import dev.yazin.keyboard.chat.ChatPrivacy
import dev.yazin.keyboard.chat.ChatUnlock
import dev.yazin.keyboard.clip.ClipFile
import dev.yazin.keyboard.a11y.ScreenReader
import dev.yazin.keyboard.engine.Account
import dev.yazin.keyboard.engine.Backend
import dev.yazin.keyboard.engine.OpenRouter
import dev.yazin.keyboard.engine.Venice
import dev.yazin.keyboard.engine.llm.LlmResult
import dev.yazin.keyboard.engine.llm.Prompt
import dev.yazin.keyboard.engine.voice.Outcome
import dev.yazin.keyboard.engine.voice.PrivateHost
import dev.yazin.keyboard.engine.voice.TinyAsr
import dev.yazin.keyboard.engine.voice.TranscribeRequest
import dev.yazin.keyboard.engine.voice.Wav
import dev.yazin.keyboard.ime.KeyboardService
import dev.yazin.keyboard.llm.LlmLogFile
import dev.yazin.keyboard.style.StyleFile
import dev.yazin.keyboard.style.PicksFile
import dev.yazin.keyboard.voice.SpeechPacks
import java.net.URI
import java.util.Locale

/** Gboard-style settings: a short top-level list where each topic opens its own screen (nested in res/xml/prefs.xml). */
class SettingsActivity : AppCompatActivity(), PreferenceFragmentCompat.OnPreferenceStartScreenCallback {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_settings)
        setSupportActionBar(findViewById<Toolbar>(R.id.toolbar))
        supportActionBar?.setDisplayHomeAsUpEnabled(true)
        if (savedInstanceState == null) {
            supportFragmentManager.beginTransaction().replace(R.id.settings, SettingsFragment()).commit()
            intent.getStringExtra(EXTRA_OPEN)?.let(::open)
            if (intent.getBooleanExtra(EXTRA_SCREEN_SETUP, false)) {
                val ai = SettingsFragment().apply { arguments = bundleOf(PreferenceFragmentCompat.ARG_PREFERENCE_ROOT to "screen_ai", EXTRA_SCREEN_SETUP to true) }
                supportFragmentManager.beginTransaction().replace(R.id.settings, ai).addToBackStack("screen_ai").commit()
            }
        }
    }

    // The update check runs on the settings too (the gear in the keyboard opens them), not only on the main screen.
    override fun onResume() {
        super.onResume()
        dev.yazin.keyboard.update.UpdateCheck.onMainScreenShown(this)
    }

    override fun onPause() {
        dev.yazin.keyboard.update.UpdateCheck.onMainScreenHidden(this)
        super.onPause()
    }

    companion object {
        private const val EXTRA_SCREEN_SETUP = "screen_setup"
        private const val EXTRA_OPEN = "open"

        /** Settings opened at the screen [key] of res/xml/prefs.xml, e.g. "screen_ai". */
        fun screenIntent(context: Context, key: String): Intent = Intent(context, SettingsActivity::class.java).putExtra(EXTRA_OPEN, key)

        /** The AI screen with the screen-context steps open, from ✦'s "Turn on screen context". */
        fun screenSetupIntent(context: Context): Intent = Intent(context, SettingsActivity::class.java)
            .putExtra(EXTRA_SCREEN_SETUP, true)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK) // land here even if settings was open
    }

    override fun onPreferenceStartScreen(caller: PreferenceFragmentCompat, pref: PreferenceScreen): Boolean {
        open(pref.key)
        return true
    }

    /** Opens the screen [key] of res/xml/prefs.xml as if its row had been tapped. */
    fun open(key: String) {
        val screen = SettingsFragment().apply { arguments = bundleOf(PreferenceFragmentCompat.ARG_PREFERENCE_ROOT to key) }
        supportFragmentManager.beginTransaction().replace(R.id.settings, screen)
            .setTransition(FragmentTransaction.TRANSIT_FRAGMENT_OPEN).addToBackStack(key).commit()
    }

    override fun onSupportNavigateUp(): Boolean {
        if (!supportFragmentManager.popBackStackImmediate()) finish()
        return true
    }

    /** One fragment class for every screen; each wires up only the preferences its screen holds. */
    class SettingsFragment : PreferenceFragmentCompat() {
        /** Speech models the server offered, once the status check has answered. */
        private var serverModels: List<String>? = null
        /** Language models the AI server offered. */
        private var llmModels: List<String>? = null
        /** The screen-context steps, open until the service is on. */
        private var screenSetup: AlertDialog? = null
        private val packsListener: () -> Unit = { showPacks() }

        // Settings → Backup: Android's file picker chooses where the backup goes and which one comes back.
        private val exportBackup = registerForActivityResult(androidx.activity.result.contract.ActivityResultContracts.CreateDocument("application/json")) { uri ->
            uri ?: return@registerForActivityResult
            val ctx = context ?: return@registerForActivityResult
            val ok = runCatching { BackupFile.export(ctx, uri) }.isSuccess
            android.widget.Toast.makeText(ctx, if (ok) R.string.backup_exported else R.string.backup_export_failed, android.widget.Toast.LENGTH_LONG).show()
        }
        private val importBackup = registerForActivityResult(androidx.activity.result.contract.ActivityResultContracts.OpenDocument()) { uri ->
            uri ?: return@registerForActivityResult
            val ctx = context ?: return@registerForActivityResult
            AlertDialog.Builder(ctx).setTitle(R.string.backup_import).setMessage(R.string.backup_import_confirm)
                .setPositiveButton(R.string.backup_import) { _, _ ->
                    val result = runCatching { BackupFile.import(ctx, uri) }
                    val message = result.fold(
                        { getString(R.string.backup_imported, it.settings, it.shortcuts, it.words) },
                        { if (it is IllegalArgumentException) getString(R.string.backup_not_a_backup) else getString(R.string.backup_import_failed) },
                    )
                    android.widget.Toast.makeText(ctx, message, android.widget.Toast.LENGTH_LONG).show()
                    if (result.isSuccess) activity?.recreate() // show the imported values
                }
                .setNegativeButton(android.R.string.cancel, null).show()
        }

        override fun onCreatePreferences(savedInstanceState: Bundle?, rootKey: String?) {
            setPreferencesFromResource(R.xml.prefs, rootKey)
            findPreference<Preference>("backup_export")?.setOnPreferenceClickListener {
                exportBackup.launch("keyboard-settings-" + java.time.LocalDate.now() + ".json")
                true
            }
            findPreference<Preference>("backup_import")?.setOnPreferenceClickListener {
                importBackup.launch(arrayOf("application/json", "text/plain", "application/octet-stream"))
                true
            }
            findPreference<Preference>("languages")?.setOnPreferenceClickListener {
                startActivity(languagesIntent(requireContext()))
                true
            }
            findPreference<Preference>("screen_service")?.summaryProvider = Preference.SummaryProvider<Preference> { serviceName() }
            for (key in listOf("service_voice", "service_ai")) findPreference<Preference>(key)?.let { p ->
                p.summaryProvider = Preference.SummaryProvider<Preference> { getString(R.string.pref_service_link, serviceName()) }
                p.setOnPreferenceClickListener { (activity as? SettingsActivity)?.open("screen_service"); true }
            }
            findPreference<ListPreference>("service")?.let { p ->
                p.summaryProvider = Preference.SummaryProvider<ListPreference> { lp ->
                    getString(if (lp.value == "server") R.string.pref_service_server else R.string.pref_service_venice)
                }
                p.setOnPreferenceChangeListener { _, _ -> view?.post(::showService); true } // once the choice is saved
            }
            for (key in listOf("venice_key", "openrouter_key", "server_key")) findPreference<EditTextPreference>(key)?.let { p ->
                p.setOnBindEditTextListener { it.inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD } // setSingleLine() would unmask it
                p.setOnPreferenceChangeListener { _, _ -> view?.post(::showService); true }
            }
            findPreference<EditTextPreference>("server_key")?.summaryProvider = Preference.SummaryProvider<EditTextPreference> { ep ->
                ep.text.orEmpty().trim().takeIf { it.isNotEmpty() }?.let(::masked) ?: getString(R.string.server_key_none)
            }
            findPreference<EditTextPreference>("voice_url")?.let { p ->
                p.setOnBindEditTextListener { it.inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI; it.setSingleLine() }
                p.summaryProvider = Preference.SummaryProvider<EditTextPreference> { ep ->
                    val url = ep.text.orEmpty().trim()
                    when {
                        url.isEmpty() -> getString(R.string.pref_url_unset)
                        PrivateHost.insecure(url) -> getString(R.string.pref_voice_url_insecure, url)
                        else -> url
                    }
                }
                p.setOnPreferenceChangeListener { _, _ -> view?.post(::checkServer); true } // re-check once the new address is saved
            }
            findPreference<ListPreference>("voice_model")?.let { p ->
                showModels(p)
                p.summaryProvider = Preference.SummaryProvider<ListPreference> { lp ->
                    lp.value?.takeIf { it.isNotBlank() }?.let { if (it == TinyAsr.MODEL) Prefs(requireContext()).modelLabel(it) else it }
                        ?: serverModels?.firstOrNull()?.let { getString(R.string.pref_voice_model_auto_named, it) }
                        ?: getString(R.string.pref_voice_model_auto)
                }
            }
            findPreference<Preference>("voice_test")?.setOnPreferenceClickListener {
                testConnection()
                true
            }
            findPreference<Preference>("phone_voice_test")?.setOnPreferenceClickListener {
                testConnection(::phoneReport)
                true
            }
            findPreference<Preference>("about")?.let { p ->
                // The build number too: CI builds share a versionName, and only the code says which one is installed.
                val version = requireContext().run {
                    packageManager.getPackageInfo(packageName, 0).let { "${it.versionName} (Build ${it.longVersionCode})" }
                }
                p.summary = getString(R.string.pref_about_summary, version)
                p.setOnPreferenceClickListener {
                    AlertDialog.Builder(requireContext()).setTitle(getString(R.string.licenses_title, version)).setMessage(R.string.licenses)
                        .setPositiveButton(android.R.string.ok, null).show()
                    true
                }
            }
            findPreference<Preference>("clipboard")?.setOnPreferenceChangeListener { _, on ->
                if (on == false) clearClips() // turning it off forgets what was kept (§8.1)
                true
            }
            findPreference<ListPreference>("voice_model")?.setOnPreferenceChangeListener { _, _ -> view?.post(::showService); true }
            // The speech model, with a warning when it isn't one of Venice's private models.
            findPreference<ListPreference>("venice_voice_model")?.let { p ->
                p.summaryProvider = Preference.SummaryProvider<ListPreference> { lp ->
                    val model = lp.value.orEmpty().ifEmpty { Backend.VENICE.voiceModel }
                    val label = Prefs(requireContext()).modelLabel(model)
                    when (model) {
                        in VENICE_NOT_PRIVATE -> getString(R.string.pref_voice_model_not_private, label)
                        Backend.OPENROUTER.voiceModel -> getString(R.string.pref_voice_model_openrouter, label)
                        TinyAsr.MODEL -> getString(R.string.pref_voice_model_phone, label)
                        else -> label
                    }
                }
                p.setOnPreferenceChangeListener { _, _ -> view?.post(::showService); true } // it may need the other key
            }
            findPreference<SwitchPreferenceCompat>("clipboard_screenshots")?.setOnPreferenceChangeListener { _, on ->
                val ctx = requireContext()
                if (on == true && !dev.yazin.keyboard.clip.ScreenshotWatcher.allowed(ctx)) {
                    startActivity(
                        Intent(ctx, dev.yazin.keyboard.voice.PermissionActivity::class.java)
                            .putExtra(dev.yazin.keyboard.voice.PermissionActivity.EXTRA_PERMISSION, dev.yazin.keyboard.clip.ScreenshotWatcher.permission),
                    )
                }
                true
            }
            findPreference<Preference>("clipboard_check")?.setOnPreferenceClickListener {
                AlertDialog.Builder(requireContext()).setTitle(R.string.pref_clipboard_check)
                    .setMessage(dev.yazin.keyboard.clip.clipboardReport(requireContext()))
                    .setPositiveButton(android.R.string.ok, null).show()
                true
            }
            findPreference<Preference>("clipboard_clear")?.setOnPreferenceClickListener {
                AlertDialog.Builder(requireContext()).setMessage(R.string.pref_clipboard_clear_confirm)
                    .setPositiveButton(R.string.clip_delete) { _, _ -> clearClips() }
                    .setNegativeButton(android.R.string.cancel, null).show()
                true
            }
            findPreference<EditTextPreference>("llm_url")?.let { p ->
                p.setOnBindEditTextListener { it.inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI; it.setSingleLine() }
                p.summaryProvider = Preference.SummaryProvider<EditTextPreference> { ep ->
                    val url = ep.text.orEmpty().trim()
                    when {
                        url.isEmpty() -> getString(R.string.pref_url_unset)
                        PrivateHost.insecure(url) -> getString(R.string.pref_llm_url_insecure, url)
                        else -> url
                    }
                }
                p.setOnPreferenceChangeListener { _, _ -> view?.post(::checkLlm); true }
            }
            for (key in listOf("llm_model", "venice_llm_model")) findPreference<ListPreference>(key)?.let { p ->
                showLlmModels(p)
                p.summaryProvider = Preference.SummaryProvider<ListPreference> { lp -> lp.value?.takeIf { it.isNotBlank() } ?: llmDefault(lp) }
            }
            findPreference<Preference>("llm_test")?.setOnPreferenceClickListener {
                testLlm()
                true
            }
            findPreference<Preference>("screen_context")?.setOnPreferenceClickListener {
                if (ScreenReader.enabled) startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)) else showScreenSetup()
                true
            }
            findPreference<MultiSelectListPreference>("chat_apps")?.let { p ->
                showChatApps(p)
                p.summaryProvider = Preference.SummaryProvider<MultiSelectListPreference> { mp ->
                    val on = mp.entryValues.indices.filter { mp.entryValues[it] in mp.values }.map { mp.entries[it] }
                    getString(R.string.pref_chat_apps_summary, on.joinToString(", ").ifEmpty { getString(R.string.chat_apps_none) })
                }
            }
            findPreference<Preference>("style_import")?.setOnPreferenceClickListener {
                AlertDialog.Builder(requireContext()).setTitle(R.string.pref_style_import).setMessage(R.string.style_import_steps)
                    .setPositiveButton(android.R.string.ok, null).show()
                true
            }
            findPreference<Preference>("style_clear")?.setOnPreferenceClickListener {
                AlertDialog.Builder(requireContext()).setMessage(R.string.pref_style_clear_confirm)
                    .setPositiveButton(R.string.clip_delete) { _, _ -> clearStyle() }
                    .setNegativeButton(android.R.string.cancel, null).show()
                true
            }
            findPreference<SwitchPreferenceCompat>("lock_chats")?.let { p ->
                // Turning the lock on or off asks first too, or anyone holding the phone could just switch it off.
                p.setOnPreferenceChangeListener { _, on ->
                    // With no fingerprint left to ask for, the lock can't be opened; removing one takes the screen lock.
                    if (on == false && !ChatPrivacy.available(requireContext())) return@setOnPreferenceChangeListener true
                    ChatUnlock(requireActivity()).request(onUnlocked = { p.isChecked = on == true }, always = true)
                    false
                }
            }
            findPreference<Preference>("debug_log")?.setOnPreferenceChangeListener { _, on ->
                if (on == false) LlmLogFile.clear(requireContext()) // turning it off forgets what was kept
                true
            }
            if (savedInstanceState == null && arguments?.getBoolean(EXTRA_SCREEN_SETUP) == true && !ScreenReader.enabled) showScreenSetup()
        }

        override fun onResume() {
            super.onResume()
            activity?.title = preferenceScreen.title
            // Back from the system language screen, which may have changed what's on.
            findPreference<Preference>("languages")?.summary = enabledLanguages(requireContext())
            findPreference<Preference>("screen_context")?.summary =
                getString(if (ScreenReader.enabled) R.string.pref_screen_context_on else R.string.pref_screen_context_off)
            if (ScreenReader.enabled) screenSetup?.dismiss()
            showStyleCount()
            showChatCount()
            // Back from Compare speech models, which may have chosen another one.
            for (key in listOf("voice_model", "venice_voice_model")) findPreference<ListPreference>(key)?.let { p ->
                p.value = p.sharedPreferences?.getString(key, "")
            }
            if (findPreference<Preference>("service") != null) showService()
            if (findPreference<Preference>("screen_phone_voice") != null) {
                showPacks()
                SpeechPacks.listener = packsListener
            }
            // Back from the AI service screen, which may have changed what dictation can send.
            findPreference<Preference>("voice_hotwords")?.let { p ->
                val venice = Prefs(requireContext()).run { backend == Backend.VENICE && !phoneVoice }
                p.isEnabled = !venice
                p.summary = getString(if (venice) R.string.pref_voice_hotwords_venice else R.string.pref_voice_hotwords_summary)
            }
        }

        override fun onPause() {
            if (SpeechPacks.listener === packsListener) SpeechPacks.listener = null // the next screen may have set its own already
            super.onPause()
        }

        /**
         * TinyASR's own screen: each language to download, on its way, or to delete. On the AI service screen, the row that
         * opens it and the lists that offer TinyASR.
         */
        private fun showPacks() {
            val category = findPreference<PreferenceScreen>("screen_phone_voice") ?: return
            category.isVisible = TinyAsr.available
            if (!TinyAsr.available) return
            val ctx = requireContext()
            val installed = SpeechPacks.installed(ctx)
            category.summary = if (installed.isEmpty()) getString(R.string.phone_voice_none)
                else getString(R.string.phone_voice_some, installed.joinToString(", ") { SpeechPacks.name(it) })
            findPreference<Preference>("phone_voice_test")?.isVisible = installed.isNotEmpty()
            TinyAsr.PACKS.forEachIndexed { i, pack ->
                val key = "phone_voice_" + pack.language
                val row = category.findPreference<Preference>(key) ?: Preference(ctx).also {
                    it.key = key
                    it.isPersistent = false
                    it.order = i
                    it.isIconSpaceReserved = false
                    it.title = SpeechPacks.name(pack)
                    it.setOnPreferenceClickListener { tapped(pack); true }
                    category.addPreference(it)
                }
                val percent = SpeechPacks.percent(pack)
                val error = SpeechPacks.error(pack)
                row.summary = when {
                    percent != null -> getString(R.string.phone_voice_loading, percent)
                    pack in installed -> getString(R.string.phone_voice_installed)
                    error != null -> getString(R.string.phone_voice_failed, error)
                    else -> getString(R.string.phone_voice_missing, pack.megabytes)
                }
            }
            findPreference<ListPreference>("voice_model")?.let(::showModels)
            findPreference<ListPreference>("venice_voice_model")?.let(::showVeniceModels)
        }

        /** Downloads [pack], stops its download, or deletes it after asking. */
        private fun tapped(pack: TinyAsr.Pack) {
            val ctx = requireContext()
            if (SpeechPacks.percent(pack) != null) return SpeechPacks.cancel(pack)
            if (!SpeechPacks.installed(ctx, pack)) return SpeechPacks.download(ctx, pack)
            // Without its last language TinyASR can't dictate: say that recordings go to the service again.
            val last = Prefs(ctx).phoneVoice && SpeechPacks.installed(ctx).size == 1
            AlertDialog.Builder(ctx).setTitle(getString(R.string.phone_voice_delete, SpeechPacks.name(pack)))
                .setMessage(if (last) getString(R.string.phone_voice_delete_last, serviceName()) else getString(R.string.phone_voice_delete_message))
                .setPositiveButton(R.string.clip_delete) { _, _ ->
                    SpeechPacks.delete(ctx, pack)
                    if (last) {
                        // The lists are on the AI service screen, which reads these again when it comes back.
                        val sp = preferenceManager.sharedPreferences
                        for (key in listOf("voice_model", "venice_voice_model")) if (sp?.getString(key, "") == TinyAsr.MODEL) sp.edit().putString(key, "").apply()
                    }
                }
                .setNegativeButton(android.R.string.cancel, null).show()
        }

        /** Venice's and OpenRouter's speech models, and TinyASR once a language of it is downloaded. */
        private fun showVeniceModels(p: ListPreference) {
            val prefs = Prefs(requireContext())
            val models = resources.getStringArray(R.array.venice_voice_models).toList() + phoneModel(p)
            p.entries = models.map { prefs.modelLabel(it) + if (it in VENICE_NOT_PRIVATE) " " + getString(R.string.not_private) else "" }.toTypedArray()
            p.entryValues = models.toTypedArray()
        }

        /** TinyASR as a choice for [p]: with a language downloaded, or when it is the saved choice. */
        private fun phoneModel(p: ListPreference) =
            if (p.value == TinyAsr.MODEL || SpeechPacks.installed(requireContext()).isNotEmpty()) listOf(TinyAsr.MODEL) else emptyList()

        /** "Venice AI and OpenRouter", or "My server · mybox". */
        private fun serviceName(): String {
            val prefs = Prefs(requireContext())
            if (prefs.backend == Backend.VENICE) return getString(R.string.service_venice)
            return listOfNotNull(getString(R.string.service_server), runCatching { URI(prefs.voiceUrl).host }.getOrNull()).joinToString(" · ")
        }

        /** Shows only the rows the chosen service needs, then checks it. */
        private fun showService() {
            val prefs = Prefs(requireContext())
            val venice = prefs.backend == Backend.VENICE
            for (key in listOf("section_venice", "section_openrouter", "venice_voice_model", "venice_llm_model")) findPreference<Preference>(key)?.isVisible = venice
            for (key in listOf("section_server", "voice_model", "llm_model")) findPreference<Preference>(key)?.isVisible = !venice
            findPreference<Preference>("venice_get_key")?.isVisible = prefs.apiKey.isEmpty()
            findPreference<Preference>("openrouter_get_key")?.isVisible = prefs.openRouterKey.isEmpty()
            if (venice) checkVenice() else {
                checkServer()
                checkLlm()
            }
        }

        /** Live status for both keys: each check fills its key's row, and the test row of what uses that key. The model list needs no key. */
        private fun checkVenice() {
            val prefs = Prefs(requireContext())
            val key = prefs.apiKey
            val routerKey = prefs.openRouterKey
            val speech = prefs.voiceBackend()
            val speechModel = prefs.voiceModel
            val client = prefs.llm()
            val voice = findPreference<Preference>("voice_test")
            val llm = findPreference<Preference>("llm_test")
            fun waiting(key: String, unset: Int) = if (key.isEmpty()) getString(unset) else getString(R.string.venice_key_checking, masked(key))
            findPreference<Preference>("venice_key")?.summary = waiting(key, R.string.venice_key_unset)
            findPreference<Preference>("openrouter_key")?.summary = waiting(routerKey, R.string.openrouter_key_unset)
            listOfNotNull(voice, llm).forEach { it.summary = getString(R.string.voice_status_checking) }
            Thread {
                val venice = Venice.account(Backend.VENICE.llmUrl, key)
                val router = OpenRouter.account(Backend.OPENROUTER.voiceUrl, routerKey)
                val models = runCatching { client.models() }.getOrNull()
                activity?.runOnUiThread {
                    val now = context?.let(::Prefs) ?: return@runOnUiThread
                    if (now.backend != Backend.VENICE || now.apiKey != key || now.openRouterKey != routerKey || now.voiceModel != speechModel)
                        return@runOnUiThread // a newer check is coming
                    llmModels = models
                    findPreference<ListPreference>("venice_llm_model")?.let { showLlmModels(it); it.summaryProvider = it.summaryProvider }
                    findPreference<Preference>("venice_get_key")?.isVisible = venice !is Account.Ok
                    findPreference<Preference>("openrouter_get_key")?.isVisible = router !is Account.Ok
                    if (key.isNotEmpty()) findPreference<Preference>("venice_key")?.summary = keyStatus(key, venice, "venice.ai")
                    if (routerKey.isNotEmpty()) findPreference<Preference>("openrouter_key")?.summary = keyStatus(routerKey, router, "openrouter.ai")
                    val forVoice = if (speech == Backend.OPENROUTER) router else venice
                    voice?.summary = if (now.phoneVoice) getString(R.string.voice_status_phone)
                        else (forVoice as? Account.Failed)?.message ?: getString(R.string.voice_status_ok)
                    llm?.summary = (venice as? Account.Failed)?.message ?: getString(R.string.llm_status_ok)
                }
            }.start()
        }

        /** A checked key's row: works and the credit left, or why not. */
        private fun keyStatus(key: String, account: Account, site: String): String = when (account) {
            is Account.Failed -> getString(R.string.venice_key_failed, masked(key), account.message)
            is Account.Ok -> {
                val usd = account.usd
                when {
                    usd == null -> getString(R.string.venice_key_works, masked(key))
                    usd > 0 -> getString(R.string.venice_key_ok, masked(key), "$" + "%.2f".format(Locale.US, usd))
                    account.diem > 0 -> getString(R.string.venice_key_ok, masked(key), "%.2f DIEM".format(Locale.US, account.diem))
                    else -> getString(R.string.venice_key_no_credit, masked(key), site)
                }
            }
        }

        /** Enough of a key to tell which one is saved. */
        private fun masked(key: String) = "•••• " + key.takeLast(4)

        private fun llmDefault(p: ListPreference): String =
            if (p.key == "venice_llm_model") getString(R.string.pref_llm_model_recommended, Backend.VENICE.llmModel) else getString(R.string.pref_llm_model_auto)

        override fun onDestroyView() {
            screenSetup?.dismiss()
            super.onDestroyView()
        }

        /**
         * How to turn the service on. Its buttons leave it open, so it is still here after a trip to system settings; it
         * closes once the service is on. Sideloaded apps on Android 13+ also need "Allow restricted settings" first.
         */
        private fun showScreenSetup() {
            val ctx = requireContext()
            val restricted = Build.VERSION.SDK_INT >= 33
            val builder = AlertDialog.Builder(ctx).setTitle(R.string.screen_setup_title)
                .setMessage(if (restricted) R.string.screen_setup_steps else R.string.screen_setup_steps_old)
                .setPositiveButton(R.string.screen_setup_a11y, null) // back or a tap outside closes it
            if (restricted) builder.setNeutralButton(R.string.screen_setup_app_info, null)
            val dialog = builder.show()
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
            }
            dialog.getButton(AlertDialog.BUTTON_NEUTRAL)?.setOnClickListener {
                startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", ctx.packageName, null)))
            }
            dialog.setOnDismissListener { if (screenSetup === dialog) screenSetup = null }
            screenSetup = dialog
        }

        /** Model choices: Automatic, then the server's models, keeping a saved one the server no longer lists. */
        private fun showModels(p: ListPreference) {
            val models = (serverModels.orEmpty() + phoneModel(p) + listOfNotNull(p.value?.takeIf { it.isNotBlank() })).distinct()
            p.entries = (listOf(getString(R.string.pref_voice_model_auto)) + models.map { if (it == TinyAsr.MODEL) Prefs(requireContext()).modelLabel(it) else it }).toTypedArray()
            p.entryValues = (listOf("") + models).toTypedArray()
        }

        /** Live status on the Test connection row: /health and /v1/models only, no transcription. */
        private fun checkServer() {
            val test = findPreference<Preference>("voice_test") ?: return
            val prefs = Prefs(requireContext())
            val url = prefs.voiceUrl
            val client = prefs.whisper()
            test.summary = getString(R.string.voice_status_checking)
            Thread {
                val models = runCatching { client.run { if (health()) speechModels() else null } }.getOrNull()
                activity?.runOnUiThread {
                    if (!isAdded || url != Prefs(requireContext()).voiceUrl) return@runOnUiThread // a newer check is coming
                    serverModels = models
                    test.summary = getString(when {
                        Prefs(requireContext()).phoneVoice -> R.string.voice_status_phone
                        models == null -> R.string.voice_status_offline
                        models.isEmpty() -> R.string.voice_status_no_model
                        else -> R.string.voice_status_ok
                    })
                    findPreference<ListPreference>("voice_model")?.let { showModels(it); it.summaryProvider = it.summaryProvider } // re-setting refreshes the summary
                }
            }.start()
        }

        private fun showLlmModels(p: ListPreference) {
            val models = (llmModels.orEmpty() + listOfNotNull(p.value?.takeIf { it.isNotBlank() })).distinct()
            p.entries = (listOf(llmDefault(p)) + models).toTypedArray()
            p.entryValues = (listOf("") + models).toTypedArray()
        }

        /** Live status on the AI Test connection row: /v1/models only. */
        private fun checkLlm() {
            val test = findPreference<Preference>("llm_test") ?: return
            val prefs = Prefs(requireContext())
            val url = prefs.llmUrl
            val client = prefs.llm()
            test.summary = getString(R.string.voice_status_checking)
            Thread {
                val models = runCatching { client.models() }.getOrNull()
                activity?.runOnUiThread {
                    if (!isAdded || url != Prefs(requireContext()).llmUrl) return@runOnUiThread
                    llmModels = models
                    test.summary = getString(if (models == null) R.string.voice_status_offline else R.string.llm_status_ok)
                    findPreference<ListPreference>("llm_model")?.let { showLlmModels(it); it.summaryProvider = it.summaryProvider }
                }
            }.start()
        }

        /** Spec §5: one short completion, with its round trip and reply. */
        private fun testLlm() {
            val ctx = requireContext()
            val prefs = Prefs(ctx)
            val dialog = AlertDialog.Builder(ctx).setTitle(R.string.pref_voice_test).setMessage(R.string.voice_test_running)
                .setPositiveButton(android.R.string.ok, null).show()
            Thread {
                val t0 = System.nanoTime()
                val out = prefs.llm(LlmLogFile.record(ctx))
                    .complete(prefs.llmModel, Prompt.SYSTEM, "## Instruction\nSay hello in five words or fewer.", "Test connection")
                val ms = (System.nanoTime() - t0) / 1_000_000
                val report = when (out) {
                    is LlmResult.Text -> "Reply: “\u2068${out.text}\u2069” · $ms ms" // isolated, so Arabic doesn't reorder the line
                    is LlmResult.Failed -> out.message
                }
                activity?.runOnUiThread { if (dialog.isShowing) dialog.setMessage(report) }
            }.start()
        }

        private fun clearStyle() {
            val ctx = requireContext()
            StyleFile.get(ctx).clear()
            StyleFile.save(ctx)
            PicksFile.get(ctx).clear()
            PicksFile.save(ctx)
            Prefs(ctx).styleOwner = ""
            showStyleCount()
            val app = ctx.applicationContext
            ChatFiles.later { ChatFiles.get(app).clear() }
            showChatCount()
        }

        /** How many messages ✦ has to go on; refreshed on return, e.g. after an import from WhatsApp. */
        private fun showStyleCount() {
            val p = findPreference<Preference>("style_import") ?: return
            val n = StyleFile.get(requireContext()).size
            p.summary = resources.getQuantityString(R.plurals.style_count, n, n)
        }

        /** How many Chats Settings → Chats lists; read on the Chat thread, after any clear asked for before it. */
        private fun showChatCount() {
            val p = findPreference<Preference>("chats") ?: return
            val app = requireContext().applicationContext
            ChatFiles.later {
                val n = ChatsActivity.listed(ChatFiles.get(app).all()).size
                activity?.runOnUiThread { if (isAdded) p.summary = resources.getQuantityString(R.plurals.chats_count, n, n) }
            }
        }

        /**
         * The choices for Messaging apps (chat memory spec §8): the default list, then installed apps the keyboard has
         * learned sent messages in, and any other app already chosen, so it can be unticked.
         */
        private fun showChatApps(p: MultiSelectListPreference) {
            val ctx = requireContext()
            val defaults = resources.getStringArray(R.array.chat_apps_default).toList()
            val typedIn = StyleFile.get(ctx).samples().map { it.app }.distinct()
                .filter { it !in defaults && it != ctx.packageName && ctx.packageManager.getLaunchIntentForPackage(it) != null }
            val others = (typedIn + p.values.filter { it !in defaults }).distinct()
                .map { it to ChatsActivity.appName(ctx, it) }.sortedBy { it.second.lowercase() }
            val apps = defaults.map { it to ChatsActivity.appName(ctx, it) } + others
            p.entries = apps.map { it.second }.toTypedArray()
            p.entryValues = apps.map { it.first }.toTypedArray()
        }

        private fun clearClips() {
            val ctx = requireContext()
            ClipFile.get(ctx).clear()
            ClipFile.save(ctx)
        }

        private fun testConnection(report: (Prefs, (String) -> ByteArray) -> String = ::connectionReport) {
            val ctx = requireContext()
            val prefs = Prefs(ctx)
            val dialog = AlertDialog.Builder(ctx).setTitle(R.string.pref_voice_test).setMessage(R.string.voice_test_running)
                .setPositiveButton(android.R.string.ok, null).show()
            Thread {
                val result = report(prefs) { name -> ctx.assets.open("voice/$name").use { it.readBytes() } }
                activity?.runOnUiThread { if (dialog.isShowing) dialog.setMessage(result) }
            }.start()
        }
    }
}

/** The enabled subtypes' names, e.g. "English, العربية"; null until the keyboard is enabled. */
private fun enabledLanguages(context: Context): String? {
    val imm = context.getSystemService(InputMethodManager::class.java)
    val ime = imm.enabledInputMethodList.firstOrNull { it.id == imeId(context) } ?: return null
    return imm.getEnabledInputMethodSubtypeList(ime, true)
        .joinToString(", ") { it.getDisplayName(context, context.packageName, context.applicationInfo) }
}

/** Venice speech models that are anonymized, not private: the provider may keep what is sent. */
private val VENICE_NOT_PRIVATE = setOf("elevenlabs/scribe-v2")

/** The id Android uses for this IME, e.g. "dev.yazin.keyboard/.ime.KeyboardService". */
fun imeId(context: Context): String = ComponentName(context, KeyboardService::class.java).flattenToShortString()

/** System screen where the user enables our English/Arabic subtypes. */
fun languagesIntent(context: Context): Intent =
    Intent(Settings.ACTION_INPUT_METHOD_SUBTYPE_SETTINGS).putExtra(Settings.EXTRA_INPUT_METHOD_ID, imeId(context))

/** The same test for TinyASR: each language's bundled clip; a second of silence for German, which has none. */
private fun phoneReport(prefs: Prefs, clip: (String) -> ByteArray): String {
    val client = prefs.transcriber()
    return (listOf(prefs.modelLabel(TinyAsr.MODEL)) + TinyAsr.PACKS.map { pack ->
        val wav = if (pack.language == "de") Wav.encode(ShortArray(Wav.RATE)) else clip("test-${pack.language}.wav")
        client.preload(TinyAsr.MODEL, pack.language)
        val t0 = System.nanoTime()
        SpeechPacks.name(pack) + ": " + when (val out = client.transcribe(wav, TranscribeRequest(TinyAsr.MODEL, pack.language, "", null))) {
            is Outcome.Text -> (if (out.text.isEmpty()) "OK" else "“\u2068${out.text}\u2069”") + " · ${(System.nanoTime() - t0) / 1_000_000} ms"
            is Outcome.Retry -> out.reason
            is Outcome.Failed -> out.message
        }
    }).joinToString("\n")
}

/** Settings → Test connection (spec §7.4): /health (Venice, OpenRouter: the key), /v1/models, then both bundled clips, with round-trip times. */
private fun connectionReport(prefs: Prefs, clip: (String) -> ByteArray): String {
    if (prefs.phoneVoice) return phoneReport(prefs, clip)
    val url = prefs.voiceUrl
    val settingsModel = prefs.voiceModel
    val client = prefs.whisper()
    val lines = ArrayList<String>()
    fun ms(t0: Long) = (System.nanoTime() - t0) / 1_000_000
    try {
        var t0 = System.nanoTime()
        val to = prefs.voiceBackend()
        if (to != Backend.SERVER) {
            val router = to == Backend.OPENROUTER
            val account = if (router) OpenRouter.account(url, prefs.openRouterKey) else Venice.account(url, prefs.apiKey)
            (account as? Account.Failed)?.let { return it.message }
            lines += "${if (router) "OpenRouter" else "Venice"}: OK · ${ms(t0)} ms"
        } else {
            if (!client.health()) return "Server answered, but isn't healthy"
            lines += "Server: OK · ${ms(t0)} ms"
        }
        val models = client.speechModels()
        val model = settingsModel.ifBlank { models.firstOrNull() } ?: return (lines + "No speech model on the server").joinToString("\n")
        lines += "Model: $model" + when {
            settingsModel.isBlank() -> " (automatic)"
            // Venice lists only its private models here; Scribe is anonymized, not private, but works.
            model !in models && prefs.backend == Backend.VENICE -> " (not one of Venice's private models)"
            model !in models -> " (not on the server!)"
            else -> ""
        }
        client.preload(model)
        for ((lang, name) in listOf("en" to "English", "ar" to "Arabic")) {
            t0 = System.nanoTime()
            lines += when (val out = client.transcribe(clip("test-$lang.wav"), TranscribeRequest(model, lang, "", null))) {
                is Outcome.Text -> "$name: “\u2068${out.text}\u2069” · ${ms(t0)} ms"
                is Outcome.Retry -> "$name: failed (${out.reason})"
                is Outcome.Failed -> "$name: ${out.message}"
            }
        }
    } catch (e: Exception) {
        lines += "Couldn't reach $url (${e.javaClass.simpleName})"
    }
    return lines.joinToString("\n")
}
