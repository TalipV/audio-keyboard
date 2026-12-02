package dev.yazin.keyboard.settings

import android.content.Context
import android.net.Uri
import androidx.preference.PreferenceManager
import dev.yazin.keyboard.engine.backup.SettingsBackup
import dev.yazin.keyboard.ime.HistoryStore
import dev.yazin.keyboard.keyboard.Lang
import dev.yazin.keyboard.text.ShortcutFile

/** Settings → Backup: writes and reads [SettingsBackup] files the owner picks (Android's file picker). */
object BackupFile {
    /** What an import changed, for the toast. */
    data class Imported(val settings: Int, val shortcuts: Int, val words: Int)

    fun export(context: Context, uri: Uri) {
        val sp = PreferenceManager.getDefaultSharedPreferences(context)
        val prefs = sp.all.filterValues { it != null }.mapValues { it.value!! }
        val backup = SettingsBackup.Backup(
            prefs = prefs,
            shortcuts = ShortcutFile.get(context).all(),
            dictionary = Lang.values().associate { it.code to HistoryStore.get(context, it).userWords() },
            app = context.packageManager.getPackageInfo(context.packageName, 0).versionName.orEmpty(),
        )
        val out = context.contentResolver.openOutputStream(uri, "wt") ?: throw java.io.IOException("can't write there")
        out.bufferedWriter().use { it.write(SettingsBackup.write(backup)) }
    }

    /**
     * Reads the file first (a wrong or damaged one changes nothing), then: settings in it replace the current ones (the
     * API keys are never touched), shortcuts and dictionary words are added to what is here.
     */
    fun import(context: Context, uri: Uri): Imported {
        val text = context.contentResolver.openInputStream(uri)?.bufferedReader()?.use { it.readText() }
            ?: throw java.io.IOException("can't read the file")
        val backup = SettingsBackup.read(text)
        val e = PreferenceManager.getDefaultSharedPreferences(context).edit()
        for ((k, v) in backup.prefs) {
            @Suppress("UNCHECKED_CAST")
            when (v) {
                is Boolean -> e.putBoolean(k, v)
                is Int -> e.putInt(k, v)
                is Long -> e.putLong(k, v)
                is Float -> e.putFloat(k, v)
                is String -> e.putString(k, v)
                is Set<*> -> e.putStringSet(k, v as Set<String>)
            }
        }
        e.apply()
        val shortcuts = ShortcutFile.get(context)
        val added = backup.shortcuts.count { shortcuts.put(it.trigger, it.text) }
        ShortcutFile.save(context)
        var words = 0
        for ((code, list) in backup.dictionary) {
            val lang = Lang.values().firstOrNull { it.code == code } ?: continue
            val history = HistoryStore.get(context, lang)
            for (w in list) if (w.isNotBlank() && ' ' !in w) {
                history.add(w)
                words++
            }
        }
        HistoryStore.save(context)
        return Imported(backup.prefs.size, added, words)
    }
}
