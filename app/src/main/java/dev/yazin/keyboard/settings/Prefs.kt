package dev.yazin.keyboard.settings

import android.content.Context
import androidx.preference.PreferenceManager
import dev.yazin.keyboard.R
import dev.yazin.keyboard.engine.Backend
import dev.yazin.keyboard.engine.clip.ClipStore
import dev.yazin.keyboard.engine.llm.LlmCall
import dev.yazin.keyboard.engine.llm.LlmClient
import dev.yazin.keyboard.engine.voice.TinyAsr
import dev.yazin.keyboard.engine.voice.TinyAsrClient
import dev.yazin.keyboard.engine.voice.Transcriber
import dev.yazin.keyboard.engine.voice.WhisperClient
import dev.yazin.keyboard.voice.SpeechPacks

/** Typed reads of the settings screen's values. Defaults must match res/xml/prefs.xml. */
class Prefs(private val context: Context) {
    private val sp = PreferenceManager.getDefaultSharedPreferences(context)

    init {
        if (!sp.contains(MIGRATED)) keepOldDefaults(context)
    }

    /**
     * The features that learn from what you write, read your chats or keep AI requests are off for a new install, so
     * nothing goes to an AI service until you turn it on; so is the fingerprint lock. An install from before these were
     * settings keeps them on, as it had them.
     */
    private fun keepOldDefaults(context: Context) {
        val used = sp.all.isNotEmpty() || context.noBackupFilesDir.list().orEmpty().isNotEmpty()
        val e = sp.edit()
        if (used) for (key in OLD_DEFAULT_ON) if (!sp.contains(key)) e.putBoolean(key, true)
        e.putBoolean(MIGRATED, true).apply()
    }

    val numberRow: Boolean get() = sp.getBoolean("number_row", true)
    val easternDigits: Boolean get() = sp.getBoolean("eastern_digits", false)
    val glide: Boolean get() = sp.getBoolean("glide", true)
    val underlineWord: Boolean get() = sp.getBoolean("underline_word", false)
    val spaceSwipe: Boolean get() = sp.getBoolean("space_swipe", true)
    val spaceCursor: Boolean get() = sp.getBoolean("space_cursor", true)
    val emojiKey: Boolean get() = sp.getBoolean("emoji_key", true)
    val passwordKeyAlways: Boolean get() = sp.getBoolean("password_key_always", true)
    val autoCaps: Boolean get() = sp.getBoolean("auto_caps", true)
    val doubleSpacePeriod: Boolean get() = sp.getBoolean("double_space_period", true)
    val keyPreview: Boolean get() = sp.getBoolean("key_preview", true)
    val longPressMs: Long get() = sp.getString("long_press_ms", "300")!!.toLong()
    val heightScale: Float get() = sp.getString("height", "1.0")!!.toFloat()
    val haptics: Int get() = sp.getString("haptics", "1")!!.toInt()
    val sound: Boolean get() = sp.getBoolean("sound", false)
    val autocorrect: Boolean get() = sp.getBoolean("autocorrect", true)
    val suggestions: Boolean get() = sp.getBoolean("suggestions", true)
    val nextWord: Boolean get() = sp.getBoolean("next_word", true)
    val clipboard: Boolean get() = sp.getBoolean("clipboard", true)
    val voiceReturnToKeys: Boolean get() = sp.getBoolean("voice_return_keys", true)
    val clipboardImages: Boolean get() = sp.getBoolean("clipboard_images", true)
    val clipboardSensitiveLinks: Boolean get() = sp.getBoolean("clipboard_sensitive_links", true)
    val clipboardScreenshots: Boolean get() = sp.getBoolean("clipboard_screenshots", false)
    /** How long unpinned clips stay, in ms ("forever": until the count limits push them out). */
    val clipLifetimeMs: Long get() = sp.getString("clipboard_lifetime", "3600000")!!.let {
        if (it == "forever") ClipStore.FOREVER else it.toLongOrNull() ?: ClipStore.LIFETIME_MS
    }

    /** Where dictation and ✦ go (Settings → AI service). */
    val backend: Backend get() = if (sp.getString("service", "venice") == "server") Backend.SERVER else Backend.VENICE
    private val venice get() = backend == Backend.VENICE
    /** The key for [backend]'s requests; "" sends none. */
    val apiKey: String get() = sp.getString(if (venice) "venice_key" else "server_key", "")!!.trim()

    /** The key for the speech model in OpenRouter; both keys are kept, and the model decides which one is used. */
    val openRouterKey: String get() = sp.getString("openrouter_key", "")!!.trim()

    /** Where recordings for [model] go: OpenRouter for its one model, otherwise the chosen service. */
    fun voiceBackend(model: String = voiceModel): Backend =
        if (venice && model == Backend.OPENROUTER.voiceModel) Backend.OPENROUTER else backend
    val voiceUrl: String get() = if (venice) voiceBackend().voiceUrl else sp.getString("voice_url", "")!!.trim()
    /**
     * Venice: the speech model chosen in Settings, Whisper when none is or the choice is no longer offered (NVIDIA's
     * Parakeet was removed); a server: its model, blank for the server's own.
     */
    val voiceModel: String get() =
        if (venice) sp.getString("venice_voice_model", "")!!.trim()
            .takeIf { it == TinyAsr.MODEL || it in context.resources.getStringArray(R.array.venice_voice_models) } ?: Backend.VENICE.voiceModel
        else sp.getString("voice_model", "")!!.trim()
    /** Dictation is recognized on this phone, whatever the service; ✦ still uses the service. */
    val phoneVoice: Boolean get() = voiceModel == TinyAsr.MODEL
    val voiceSilenceMs: Int get() = sp.getString("voice_silence", "2000")!!.toInt()
    /** Dictation names the keyboard's current language; off, the model guesses among the enabled ones. */
    val voiceKeyboardLanguage: Boolean get() = sp.getBoolean("voice_keyboard_language", true)
    val voiceHotwords: Boolean get() = sp.getBoolean("voice_hotwords", true)
    val llmUrl: String get() = if (venice) Backend.VENICE.llmUrl else sp.getString("llm_url", "")!!.trim()
    /** Empty means the server's own model (llama-server serves the one it loaded), or Venice's recommended one. */
    val llmModel: String get() = sp.getString(if (venice) "venice_llm_model" else "llm_model", "")!!.trim()

    /** A client for the service that has the speech model [model]; [latinWord] tells it which words are English or German. */
    fun whisper(model: String = voiceModel, latinWord: (String) -> Boolean = { false }): WhisperClient {
        val to = voiceBackend(model)
        return WhisperClient(to.voiceUrl.ifEmpty { voiceUrl }, if (to == Backend.OPENROUTER) openRouterKey else apiKey, to, latinWord)
    }

    /** What recognizes speech with [model]: this phone, or a service. */
    fun transcriber(model: String = voiceModel, latinWord: (String) -> Boolean = { false }): Transcriber =
        if (model == TinyAsr.MODEL) TinyAsrClient(SpeechPacks.dir(context)) else whisper(model, latinWord)

    /** [model] with where it runs, for lists: "fal-ai/wizper · Venice". */
    fun modelLabel(model: String): String = when {
        model == TinyAsr.MODEL -> "TinyASR · " + context.getString(R.string.source_phone)
        voiceBackend(model) == Backend.OPENROUTER -> "$model · OpenRouter"
        venice -> "$model · Venice"
        else -> "$model · " + context.getString(R.string.service_server)
    }

    fun llm(log: ((LlmCall) -> Unit)? = null) = LlmClient(llmUrl, apiKey, backend, log = log)
    /** ✦ in the toolbar, beside the mic. */
    val aiButton: Boolean get() = sp.getBoolean("ai_button", true)
    /** Learn from sent messages and send samples with ✦ (writing-style spec §4). */
    val style: Boolean get() = sp.getBoolean("style", false)
    /** Read the visible chat when the keyboard opens and hides in a messaging app (chat memory spec §4.2). */
    val chatsRemember: Boolean get() = sp.getBoolean("chats_remember", false)

    /** Waiting replies: prefetch drafts when the keyboard opens in a remembered Chat (waiting-replies spec §6). */
    val repliesWaiting: Boolean get() = sp.getBoolean("replies_waiting", false)
    /** Keep the last AI requests and replies on this phone (Settings → AI writing → Debug log). */
    val debugLog: Boolean get() = sp.getBoolean("debug_log", false)
    /** Ask for a fingerprint or the screen lock before showing what is kept about a Chat (Settings → AI writing). */
    val lockChats: Boolean get() = sp.getBoolean("lock_chats", false)
    /** The messaging apps whose chats are remembered (chat memory spec §3). */
    val chatApps: Set<String> get() = sp.getStringSet("chat_apps", DEFAULT_CHAT_APPS)!!
    /** The sender name that is the user in WhatsApp exports; "" until the first import asks. */
    var styleOwner: String
        get() = sp.getString("style_owner", "")!!
        set(value) = sp.edit().putString("style_owner", value).apply()

    companion object {
        private const val MIGRATED = "privacy_defaults_v1"
        private val OLD_DEFAULT_ON = listOf("style", "chats_remember", "replies_waiting", "debug_log", "lock_chats")
        /** The same set as `@array/chat_apps_default`, prefs.xml's default (PrefsDefaultsTest). */
        val DEFAULT_CHAT_APPS = setOf(
            "com.whatsapp", "com.whatsapp.w4b", "com.google.android.apps.messaging", "org.telegram.messenger",
            "org.thoughtcrime.securesms", "com.instagram.android", "com.Slack",
        )
    }
}
