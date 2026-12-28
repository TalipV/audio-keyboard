package dev.yazin.keyboard.engine.backup

import dev.yazin.keyboard.engine.text.Shortcut
import dev.yazin.keyboard.engine.voice.Json

/**
 * A backup of the keyboard's settings as one JSON file, to move them to another phone or keep them safe: every setting
 * except the API keys ([SECRET]), the text shortcuts and the personal dictionary's words per language.
 * Not in it: what the keyboard keeps about the owner's typing and chats (learned history, chat memory, writing samples,
 * clipboard), which is data, not settings.
 */
object SettingsBackup {
    const val FORMAT = "audio-keyboard-settings"
    const val VERSION = 1

    /** Never written to or read from a backup. */
    val SECRET = setOf("venice_key", "openrouter_key", "server_key")

    data class Backup(
        /** Settings by key: Boolean, String, Int, Long, Float or Set<String>, as Android's SharedPreferences hold them. */
        val prefs: Map<String, Any>,
        val shortcuts: List<Shortcut>,
        /** The personal dictionary's words, by language code ("de", "en", "ar"). */
        val dictionary: Map<String, List<String>>,
        /** The app version that wrote it, for the record. */
        val app: String = "",
    )

    fun write(b: Backup): String = buildString {
        append("{\n")
        append("  \"format\": ").append(Json.quote(FORMAT)).append(",\n")
        append("  \"version\": ").append(VERSION).append(",\n")
        append("  \"app\": ").append(Json.quote(b.app)).append(",\n")
        append("  \"settings\": {")
        b.prefs.filterKeys { it !in SECRET }.toSortedMap().entries.forEachIndexed { i, (k, v) ->
            if (i > 0) append(',')
            append("\n    ").append(Json.quote(k)).append(": ").append(typed(v))
        }
        append("\n  },\n")
        append("  \"shortcuts\": [")
        b.shortcuts.forEachIndexed { i, s ->
            if (i > 0) append(',')
            append("\n    {\"shortcut\": ").append(Json.quote(s.trigger)).append(", \"text\": ").append(Json.quote(s.text)).append('}')
        }
        append("\n  ],\n")
        append("  \"dictionary\": {")
        b.dictionary.toSortedMap().entries.forEachIndexed { i, (lang, words) ->
            if (i > 0) append(',')
            append("\n    ").append(Json.quote(lang)).append(": [").append(words.joinToString(", ") { Json.quote(it) }).append(']')
        }
        append("\n  }\n}\n")
    }

    /** A backup [write] made. Throws [IllegalArgumentException] for anything else (another file, a damaged one). */
    fun read(text: String): Backup {
        val root = Json.parse(text) as? Map<*, *> ?: throw IllegalArgumentException("not a settings backup")
        require(root["format"] == FORMAT) { "not a settings backup" }
        val version = (root["version"] as? Double)?.toInt() ?: 0
        require(version in 1..VERSION) { "made by a newer version of the keyboard" }
        val prefs = LinkedHashMap<String, Any>()
        (root["settings"] as? Map<*, *>)?.forEach { (k, v) ->
            val key = k as? String ?: return@forEach
            if (key in SECRET) return@forEach
            untyped(v)?.let { prefs[key] = it }
        }
        val shortcuts = (root["shortcuts"] as? List<*>).orEmpty().mapNotNull { e ->
            val m = e as? Map<*, *> ?: return@mapNotNull null
            val t = m["shortcut"] as? String ?: return@mapNotNull null
            val x = m["text"] as? String ?: return@mapNotNull null
            Shortcut(t, x)
        }
        val dictionary = (root["dictionary"] as? Map<*, *>).orEmpty().mapNotNull { (k, v) ->
            val lang = k as? String ?: return@mapNotNull null
            lang to (v as? List<*>).orEmpty().filterIsInstance<String>()
        }.toMap()
        return Backup(prefs, shortcuts, dictionary, root["app"] as? String ?: "")
    }

    /** A setting with its type, since JSON numbers don't say Int, Long or Float. */
    private fun typed(v: Any): String {
        val (type, value) = when (v) {
            is Boolean -> "boolean" to v.toString()
            is Int -> "int" to v.toString()
            is Long -> "long" to v.toString()
            is Float -> "float" to v.toString()
            is String -> "string" to Json.quote(v)
            is Set<*> -> "stringSet" to v.filterIsInstance<String>().sorted().joinToString(", ", "[", "]") { Json.quote(it) }
            else -> "string" to Json.quote(v.toString())
        }
        return "{\"type\": \"$type\", \"value\": $value}"
    }

    private fun untyped(v: Any?): Any? {
        val m = v as? Map<*, *> ?: return null
        val value = m["value"]
        return when (m["type"]) {
            "boolean" -> value as? Boolean
            "int" -> (value as? Double)?.toInt()
            "long" -> (value as? Double)?.toLong()
            "float" -> (value as? Double)?.toFloat()
            "string" -> value as? String
            "stringSet" -> (value as? List<*>)?.filterIsInstance<String>()?.toSet()
            else -> null
        }
    }
}
