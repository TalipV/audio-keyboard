package dev.yazin.keyboard.settings

import android.Manifest
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Bundle
import android.os.PersistableBundle
import android.view.Menu
import android.view.MenuItem
import android.view.View
import android.view.inputmethod.InputMethodManager
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.CheckBox
import android.widget.ListView
import android.widget.SimpleAdapter
import android.widget.Spinner
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.widget.Toolbar
import androidx.preference.PreferenceManager
import dev.yazin.keyboard.R
import dev.yazin.keyboard.engine.Backend
import dev.yazin.keyboard.engine.voice.Outcome
import dev.yazin.keyboard.engine.voice.TinyAsr
import dev.yazin.keyboard.engine.voice.TranscribeRequest
import dev.yazin.keyboard.engine.voice.Wav
import dev.yazin.keyboard.engine.voice.dictationPieces
import dev.yazin.keyboard.ime.TextEngine
import dev.yazin.keyboard.keyboard.Lang
import dev.yazin.keyboard.voice.AudioSource
import dev.yazin.keyboard.voice.DebugAudio
import dev.yazin.keyboard.voice.MicSource
import dev.yazin.keyboard.voice.PermissionActivity
import dev.yazin.keyboard.voice.SpeechPacks
import java.util.Locale

/**
 * Settings → AI service → Compare speech models: one recording, transcribed by every speech model, with the time each
 * took. The recording stays in memory only. Rows run one after another, so they don't slow each other down.
 */
class CompareActivity : AppCompatActivity() {
    /** One way to transcribe the recording: [parts] one after another, as [language] (codes, comma-separated). */
    private class Row(val model: String, val how: String, val parts: List<ByteArray>, val language: String) {
        val times = ArrayList<Long>()
        var text: String? = null
        val ms get() = times.sorted().getOrNull(times.size / 2)
    }

    private lateinit var prefs: Prefs
    private lateinit var engine: TextEngine
    private lateinit var record: Button
    private lateinit var again: Button
    private lateinit var languages: List<Lang>
    private var source: AudioSource? = null
    private var pcm = ShortArray(0)
    private var rows = emptyList<Row>()
    /** Counts recordings and leaving the page: an older run stops at its next row. */
    @Volatile private var run = 0

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_compare)
        setSupportActionBar(findViewById<Toolbar>(R.id.toolbar))
        supportActionBar?.setDisplayHomeAsUpEnabled(true)
        prefs = Prefs(this)
        engine = TextEngine(this)
        val list = findViewById<ListView>(R.id.results)
        list.addHeaderView(layoutInflater.inflate(R.layout.compare_header, list, false), null, false)
        list.setOnItemClickListener { _, _, pos, _ -> rows.getOrNull(pos - 1)?.let(::show) }
        languages = enabledLanguages()
        findViewById<Spinner>(R.id.language).adapter =
            ArrayAdapter(this, android.R.layout.simple_spinner_dropdown_item, languages.map(::name))
        findViewById<View>(R.id.language_row).visibility = if (languages.size > 1) View.VISIBLE else View.GONE
        findViewById<View>(R.id.scribe).visibility = if (prefs.backend == Backend.VENICE) View.VISIBLE else View.GONE
        record = findViewById<Button>(R.id.record).apply { setOnClickListener { if (source == null) start() else source?.stop() } }
        again = findViewById<Button>(R.id.again).apply { setOnClickListener { measure() } }
        refresh()
    }

    override fun onStop() {
        source?.let { run++; it.stop() } // left while recording: nothing is sent
        super.onStop()
    }

    override fun onDestroy() {
        run++
        engine.close()
        super.onDestroy()
    }

    override fun onSupportNavigateUp(): Boolean {
        finish()
        return true
    }

    override fun onCreateOptionsMenu(menu: Menu): Boolean {
        menu.add(0, 1, 0, R.string.compare_copy)
        return true
    }

    override fun onPrepareOptionsMenu(menu: Menu): Boolean {
        menu.findItem(1).isEnabled = rows.any { it.text != null }
        return super.onPrepareOptionsMenu(menu)
    }

    override fun onOptionsItemSelected(item: MenuItem): Boolean {
        if (item.itemId != 1) return super.onOptionsItemSelected(item)
        val clip = ClipData.newPlainText(getString(R.string.compare_title), rows.joinToString("\n\n") { "${head(it)}\n${it.text.orEmpty()}" })
        // What was said may be private: keep it out of the keyboard's own clipboard history.
        clip.description.extras = PersistableBundle().apply { putBoolean("android.content.extra.IS_SENSITIVE", true) }
        getSystemService(ClipboardManager::class.java).setPrimaryClip(clip)
        toast(getString(R.string.compare_copied))
        return true
    }

    /** The keyboard's languages, the current one first, as dictation sends them. */
    private fun enabledLanguages(): List<Lang> {
        val imm = getSystemService(InputMethodManager::class.java)
        val me = imm.enabledInputMethodList.firstOrNull { it.id == imeId(this) } ?: return Lang.values().toList()
        val enabled = imm.getEnabledInputMethodSubtypeList(me, true).map { Lang.of(it.languageTag.ifEmpty { it.locale }) }.distinct()
        val now = imm.currentInputMethodSubtype?.let { Lang.of(it.languageTag.ifEmpty { it.locale }) }
        return enabled.sortedByDescending { it == now }.ifEmpty { Lang.values().toList() }
    }

    private fun name(lang: Lang) = Locale.forLanguageTag(lang.code).displayLanguage

    private fun start() {
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            startActivity(Intent(this, PermissionActivity::class.java))
            return
        }
        val mine = ++run // a comparison still running is over
        val frames = ArrayList<ShortArray>() // mic thread until onEnd
        val src = DebugAudio.source(this) ?: MicSource()
        val started = src.start(
            onFrame = { frame ->
                frames += frame
                if (frames.size % FRAMES_PER_SECOND == 0) {
                    val seconds = frames.size / FRAMES_PER_SECOND
                    runOnUiThread { if (source === src) record.text = getString(R.string.compare_stop, seconds) }
                    if (seconds >= MAX_SECONDS) src.stop()
                }
            },
            onEnd = { error ->
                val all = ShortArray(frames.sumOf { it.size })
                var at = 0
                for (f in frames) { f.copyInto(all, at); at += f.size }
                runOnUiThread { recorded(mine, all, error) }
            },
        )
        if (!started) return toast(getString(R.string.compare_no_mic))
        source = src
        rows = emptyList()
        record.text = getString(R.string.compare_stop, 0)
        again.isEnabled = false
        refresh()
    }

    private fun recorded(mine: Int, all: ShortArray, error: Boolean) {
        source = null
        record.setText(R.string.compare_record)
        if (run != mine) return
        if (error) return toast(getString(R.string.compare_no_mic))
        pcm = all
        compare()
    }

    /** Lists the rows for the new recording, then measures them. */
    private fun compare() {
        val mine = ++run
        val spoken = languages[findViewById<Spinner>(R.id.language).selectedItemPosition.coerceAtLeast(0)]
        val scribe = findViewById<CheckBox>(R.id.scribe).isChecked
        val all = languages.joinToString(",") { it.code }
        val venice = prefs.backend == Backend.VENICE
        Thread({
            val pieces = dictationPieces(pcm).map { Wav.encode(it) }
            val service = if (venice) resources.getStringArray(R.array.venice_voice_models).filter { scribe || it != SCRIBE }
                else runCatching { prefs.whisper().speechModels() }.getOrDefault(emptyList())
            val phone = SpeechPacks.installed(this).map { it.language }
            val models = if (spoken.code in phone) service + TinyAsr.MODEL else service
            val whole = listOf(Wav.encode(pcm))
            val now = prefs.voiceModel.ifBlank { service.firstOrNull().orEmpty() }
            val list = if (pieces.isEmpty() || models.isEmpty()) emptyList() else buildList {
                if (prefs.voiceKeyboardLanguage || languages.size == 1)
                    add(Row(now, getString(R.string.compare_as_now_named, pieces.size, name(languages.first())), pieces, languages.first().code))
                else add(Row(now, getString(R.string.compare_as_now, pieces.size), pieces, all))
                for (m in models) {
                    if (languages.size > 1 && m != TinyAsr.MODEL) add(Row(m, getString(R.string.compare_auto), whole, all))
                    add(Row(m, getString(R.string.compare_named, name(spoken)), whole, spoken.code))
                }
            }
            runOnUiThread {
                if (run != mine) return@runOnUiThread
                rows = list
                refresh()
                if (list.isNotEmpty()) measure()
                else toast(getString(if (pieces.isEmpty()) R.string.compare_no_speech else R.string.compare_no_models))
            }
        }, "compare").start()
    }

    /** Sends every row once more; its time is the median of all rounds. */
    private fun measure() {
        val mine = ++run
        val todo = rows
        again.isEnabled = false
        Thread({
            for (row in todo) {
                if (run != mine) return@Thread
                val client = prefs.transcriber(row.model) { word -> Lang.values().any { !it.rtl && engine.isWord(it, word) } }
                client.preload(row.model, row.language)
                var ms = 0L
                var failed: String? = null
                val said = ArrayList<String>()
                for (part in row.parts) {
                    val t0 = System.nanoTime()
                    when (val out = client.transcribe(part, TranscribeRequest(row.model, row.language, "", null))) {
                        is Outcome.Text -> if (out.text.isNotBlank()) said += out.text
                        is Outcome.Retry -> failed = out.reason
                        is Outcome.Failed -> failed = out.message
                    }
                    ms = (System.nanoTime() - t0) / 1_000_000 // the last part's: the others are typed while you speak
                    if (failed != null) break
                }
                runOnUiThread {
                    if (run != mine) return@runOnUiThread
                    if (failed == null) row.times += ms
                    row.text = failed?.let { "⚠ $it" } ?: said.joinToString(" ").ifEmpty { getString(R.string.compare_nothing) }
                    refresh()
                }
            }
            runOnUiThread {
                if (run != mine) return@runOnUiThread
                rows = todo.sortedBy { it.ms ?: Long.MAX_VALUE } // fastest first, failures last
                again.isEnabled = true
                refresh()
            }
        }, "compare").start()
    }

    private fun head(row: Row) = listOfNotNull(row.ms?.let { "%.1f s".format(Locale.getDefault(), it / 1000.0) }, prefs.modelLabel(row.model), row.how).joinToString(" · ")

    private fun refresh() {
        val list = findViewById<ListView>(R.id.results)
        val items = rows.map { mapOf("head" to head(it), "text" to (it.text ?: getString(R.string.compare_waiting))) }
        val position = list.onSaveInstanceState()
        list.adapter = SimpleAdapter(this, items, android.R.layout.simple_list_item_2, arrayOf("text", "head"), intArrayOf(android.R.id.text1, android.R.id.text2))
        list.onRestoreInstanceState(position)
        invalidateOptionsMenu()
    }

    private fun show(row: Row) {
        AlertDialog.Builder(this).setTitle(prefs.modelLabel(row.model)).setMessage("${head(row)}\n\n${row.text ?: getString(R.string.compare_waiting)}")
            .setPositiveButton(R.string.compare_use) { _, _ ->
                val key = if (prefs.backend == Backend.VENICE) "venice_voice_model" else "voice_model"
                PreferenceManager.getDefaultSharedPreferences(this).edit().putString(key, row.model).apply()
                toast(getString(R.string.compare_used, prefs.modelLabel(row.model)))
            }
            .setNegativeButton(android.R.string.cancel, null).show()
    }

    private fun toast(text: String) = Toast.makeText(this, text, Toast.LENGTH_LONG).show()

    private companion object {
        const val FRAMES_PER_SECOND = 50 // 20 ms each
        const val MAX_SECONDS = 60
        const val SCRIBE = "elevenlabs/scribe-v2"
    }
}
