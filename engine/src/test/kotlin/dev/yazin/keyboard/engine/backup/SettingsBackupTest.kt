package dev.yazin.keyboard.engine.backup

import dev.yazin.keyboard.engine.text.Shortcut
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SettingsBackupTest {
    private val prefs = mapOf(
        "glide" to false,
        "haptics" to "2",
        "clipboard_lifetime" to "86400000",
        "chat_apps" to setOf("com.whatsapp", "org.telegram.messenger"),
        "venice_voice_model" to "openai/whisper-large-v3",
        "some_int" to 7,
        "some_long" to 1_700_000_000_000L,
        "some_float" to 1.1f,
        "venice_key" to "sk-secret",
        "server_key" to "also-secret",
        "openrouter_key" to "sk-or-secret",
    )
    private val backup = SettingsBackup.Backup(
        prefs,
        listOf(Shortcut("mfg", "Mit freundlichen Grüßen"), Shortcut("sig", "Talip\nTel. \"0170\"\t123"), Shortcut("السلام", "السلام عليكم")),
        mapOf("de" to listOf("Fiqh", "Schafiit"), "ar" to listOf("الشافعي")),
        "0.14.0",
    )

    @Test fun everythingButTheKeysSurvivesARoundTrip() {
        val back = SettingsBackup.read(SettingsBackup.write(backup))
        assertEquals(prefs - SettingsBackup.SECRET, back.prefs)
        assertEquals(backup.shortcuts, back.shortcuts)
        assertEquals(backup.dictionary, back.dictionary)
        assertEquals("0.14.0", back.app)
        // Types are kept, not just values.
        assertTrue(back.prefs["some_int"] is Int && back.prefs["some_long"] is Long && back.prefs["some_float"] is Float)
    }

    @Test fun apiKeysNeverReachTheFile() {
        val text = SettingsBackup.write(backup)
        assertFalse(text.contains("sk-secret") || text.contains("also-secret") || text.contains("sk-or-secret") || text.contains("venice_key"))
    }

    @Test fun keysSmuggledIntoAFileAreIgnored() {
        val text = SettingsBackup.write(backup.copy(prefs = mapOf("glide" to true)))
            .replace("\"settings\": {", "\"settings\": {\n    \"venice_key\": {\"type\": \"string\", \"value\": \"injected\"},")
        assertEquals(mapOf("glide" to true), SettingsBackup.read(text).prefs)
    }

    @Test fun otherFilesAreRefused() {
        for (bad in listOf("", "{}", "hello", """{"format": "something-else", "version": 1}""", """{"format": "audio-keyboard-settings", "version": 99}""")) {
            try {
                SettingsBackup.read(bad)
                throw AssertionError("accepted: $bad")
            } catch (_: IllegalArgumentException) {
            }
        }
    }
}
