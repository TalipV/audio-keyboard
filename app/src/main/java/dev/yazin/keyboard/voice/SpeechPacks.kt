package dev.yazin.keyboard.voice

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.widget.Toast
import dev.yazin.keyboard.R
import dev.yazin.keyboard.engine.voice.TinyAsr
import java.io.File
import java.io.IOException
import java.util.Locale
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

/**
 * TinyASR's downloaded languages (Settings → AI service → TinyASR language packages). A download goes on when the page is left; if
 * Android ends the app meanwhile, it starts over at the next tap. Main thread.
 */
object SpeechPacks {
    private class Download { val cancelled = AtomicBoolean(); var percent = 0 }

    private val main = Handler(Looper.getMainLooper())
    private val queue = Executors.newSingleThreadExecutor { Thread(it, "speech-packs") } // one after another
    private val running = HashMap<String, Download>()
    private val errors = HashMap<String, String>()

    /** Called after every change, while the settings page shows. */
    var listener: (() -> Unit)? = null

    fun dir(context: Context) = File(context.noBackupFilesDir, "tinyasr")
    fun installed(context: Context, pack: TinyAsr.Pack) = TinyAsr.available && TinyAsr.installed(dir(context), pack)
    fun installed(context: Context): List<TinyAsr.Pack> = TinyAsr.PACKS.filter { installed(context, it) }

    /** The share downloaded, or null when [pack] isn't being downloaded. */
    fun percent(pack: TinyAsr.Pack): Int? = running[pack.language]?.percent
    fun error(pack: TinyAsr.Pack): String? = errors[pack.language]

    fun name(pack: TinyAsr.Pack): String = Locale.forLanguageTag(pack.language).displayLanguage

    fun download(context: Context, pack: TinyAsr.Pack) {
        if (pack.language in running) return
        val app = context.applicationContext
        val mine = Download()
        running[pack.language] = mine
        errors.remove(pack.language)
        listener?.invoke()
        queue.execute {
            var shown = 0
            val result = try {
                Result.success(TinyAsr.download(dir(app), pack, mine.cancelled::get) { percent ->
                    if (percent != shown) {
                        shown = percent
                        main.post { mine.percent = percent; listener?.invoke() }
                    }
                })
            } catch (e: IOException) {
                Result.failure(e)
            }
            main.post {
                if (running[pack.language] === mine) running.remove(pack.language)
                result.onFailure { errors[pack.language] = it.message ?: it.javaClass.simpleName }
                if (result.getOrDefault(false)) Toast.makeText(app, app.getString(R.string.phone_voice_ready, name(pack)), Toast.LENGTH_LONG).show()
                listener?.invoke()
            }
        }
    }

    fun cancel(pack: TinyAsr.Pack) {
        running.remove(pack.language)?.cancelled?.set(true)
        listener?.invoke()
    }

    fun delete(context: Context, pack: TinyAsr.Pack) {
        TinyAsr.delete(dir(context), pack)
        listener?.invoke()
    }
}
