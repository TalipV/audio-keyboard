package dev.yazin.keyboard.engine.voice

import java.io.File
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest
import java.util.concurrent.Callable
import java.util.concurrent.ExecutionException
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.ScheduledThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.zip.GZIPInputStream

/** One file TinyASR needs, as stored ([bytes], [sha256]); downloaded gzipped. */
data class ModelFile(val name: String, val bytes: Long, val sha256: String)

/**
 * TinyASR, Telegram's speech recognition that runs on the phone: nothing is sent, no key, works offline. Each language
 * has its own [Pack], downloaded only when the user asks for it.
 */
object TinyAsr {
    /** The speech model's id in the settings, whatever the language. */
    const val MODEL = "tinyasr"

    /** The library's commit (tools/build_tinyasr.sh): its models fit it, and can't change under the checksums. */
    private const val COMMIT = "39021c5372df3d311c9968583c60331e03ab097b"
    const val SOURCE = "https://raw.githubusercontent.com/dkaraush/tinyasr/$COMMIT/models"

    /** What recognizes [language]; [megabytes] is the download. */
    data class Pack(val language: String, val model: ModelFile, val megabytes: Int)

    /** Tells speech from silence; every language needs it. */
    val VAD = ModelFile("silero_vad.onnx", 2_204_103, "f6f4407b41e05e277e7f5cfd9b9ae957b1dfe763c6076a934734c0b448e09b31")

    /** The keyboard's languages. The files name all they know: the German one also has French, the English one Russian and Ukrainian. */
    val PACKS = listOf(
        Pack("de", ModelFile("fr-de.tzf", 37_013_290, "18d414e8063fc51930fde88790432d1072043f8a23962c494371471d3cdbb4dc"), 34),
        Pack("en", ModelFile("en-ru-uk.tzf", 38_257_705, "78ab8bfdf294829dcc804ec9403283bb9ce4e69483ea59812c49ea5934b7ee69"), 35),
        Pack("ar", ModelFile("ar.tzf", 47_732_701, "9d7104277ee5cb5e6e2b66ad135ea1eea841ea43b1eb4108227e1ad47bcfaf41"), 33),
    )

    /** Whether this build and phone have the library (arm64 only). */
    val available: Boolean by lazy {
        try {
            System.loadLibrary("tinyasr_jni")
            true
        } catch (_: UnsatisfiedLinkError) {
            false
        }
    }

    fun pack(language: String): Pack? = PACKS.firstOrNull { it.language == language }

    fun installed(dir: File, pack: Pack): Boolean = complete(dir, pack.model) && complete(dir, VAD)

    private fun complete(dir: File, file: ModelFile) = File(dir, file.name).length() == file.bytes

    /** Removes [pack], and what the packs share once none is left. */
    fun delete(dir: File, pack: Pack) {
        TinyAsrClient.release()
        File(dir, pack.model.name).delete()
        if (PACKS.none { File(dir, it.model.name).exists() }) File(dir, VAD.name).delete()
    }

    /**
     * Downloads what [pack] still lacks into [dir], reporting the share done (0–100). False when [cancelled]. A file gets
     * its name only once complete and its checksum right, so a broken download is never used.
     */
    fun download(dir: File, pack: Pack, cancelled: () -> Boolean = { false }, progress: (Int) -> Unit = {}): Boolean {
        val total = pack.model.bytes + VAD.bytes
        return fetch(dir, VAD, SOURCE, cancelled) { progress((it * 100 / total).toInt()) } &&
            fetch(dir, pack.model, SOURCE, cancelled) { progress(((VAD.bytes + it) * 100 / total).toInt()) }
    }

    internal fun fetch(dir: File, file: ModelFile, source: String, cancelled: () -> Boolean, progress: (Long) -> Unit): Boolean {
        if (complete(dir, file)) return true
        dir.mkdirs()
        val part = File(dir, file.name + ".part")
        val c = URL("$source/${file.name}.gz").openConnection() as HttpURLConnection
        try {
            c.connectTimeout = 15_000
            c.readTimeout = 30_000
            c.setRequestProperty("Accept-Encoding", "identity") // the file is a .gz itself; Android would unpack it too
            if (c.responseCode != 200) throw IOException("HTTP ${c.responseCode}")
            val sha = MessageDigest.getInstance("SHA-256")
            var done = 0L
            GZIPInputStream(c.inputStream, 1 shl 16).use { from ->
                part.outputStream().use { to ->
                    val buffer = ByteArray(1 shl 16)
                    while (true) {
                        if (cancelled()) return false
                        val n = from.read(buffer)
                        if (n < 0) break
                        done += n
                        if (done > file.bytes) break // not the file we want
                        sha.update(buffer, 0, n)
                        to.write(buffer, 0, n)
                        progress(done)
                    }
                }
            }
            if (sha.digest().joinToString("") { "%02x".format(it) } != file.sha256) throw IOException("damaged download")
            if (!part.renameTo(File(dir, file.name))) throw IOException("can't save the file")
            return true
        } finally {
            c.disconnect()
            part.delete()
        }
    }

    /** The text in the library's reply: per line a JSON array of words, `join` for one written without a space before it. */
    internal fun text(reply: String): String = buildString {
        for (line in reply.lineSequence().filter { it.isNotBlank() })
            for (word in (Json.parse(line) as? List<*>).orEmpty().filterIsInstance<Map<*, *>>()) {
                if (isNotEmpty() && word["join"] != true) append(' ')
                append(word["text"] as? String ?: "")
            }
    }.trim()
}

/** native/tinyasr_jni.c. Strings go as UTF-8 bytes. Each throws an IOException with the library's reason. */
internal object TinyAsrNative {
    @JvmStatic external fun load(model: ByteArray, vad: ByteArray): Long
    @JvmStatic external fun transcribe(models: Long, language: ByteArray, pcm: ShortArray, hints: ByteArray): ByteArray
    @JvmStatic external fun free(models: Long)
}

/** Dictation on the phone, with the packs in [dir]. */
class TinyAsrClient(private val dir: File) : Transcriber {
    override fun transcribe(wav: ByteArray, given: TranscribeRequest): Outcome {
        val language = given.language.substringBefore(',') // it takes exactly one: the likeliest
        val pack = installed(language) ?: return Outcome.Failed(missing(language))
        // Hints in the other script can't be spelled by the model.
        val hints = given.hotwords.orEmpty().split(',').map { it.trim() }.filter { it.isNotEmpty() && arabic(it) == (language == "ar") }.joinToString(", ")
        return try {
            val reply = work { TinyAsrNative.transcribe(models(pack), language.toByteArray(), Wav.decode(wav), hints.toByteArray()) }
            Outcome.Text(TinyAsr.text(String(reply, Charsets.UTF_8)))
        } catch (e: IOException) {
            Outcome.Failed("TinyASR: ${e.message}")
        } catch (_: IllegalArgumentException) {
            Outcome.Failed("TinyASR: unreadable recording or reply")
        }
    }

    override fun model(configured: String): Outcome = Outcome.Text(TinyAsr.MODEL)

    override fun preload(model: String, language: String) {
        val pack = installed(language.substringBefore(',')) ?: return
        try {
            work { models(pack) }
        } catch (_: IOException) { // transcribe says why
        }
    }

    private fun installed(language: String) = TinyAsr.pack(language)?.takeIf { TinyAsr.available && TinyAsr.installed(dir, it) }

    private fun models(pack: TinyAsr.Pack): Long {
        val file = File(dir, pack.model.name)
        loaded?.let { (which, models) -> if (which == file) return models }
        unload()
        return TinyAsrNative.load(file.path.toByteArray(), File(dir, TinyAsr.VAD.name).path.toByteArray()).also { loaded = file to it }
    }

    companion object {
        /** A model takes 40–50 MB of memory, so it goes when dictation has been quiet for this long. */
        private const val KEEP_SECONDS = 60L

        /** Every call runs here, one at a time: the library pins its thread to the fast cores, and models aren't freed under a call. */
        private val worker = ScheduledThreadPoolExecutor(1) { Thread(it, "tinyasr").apply { isDaemon = true } }
            .apply { removeOnCancelPolicy = true }
        /** The model in memory; only touched on [worker]. */
        private var loaded: Pair<File, Long>? = null
        private var release: ScheduledFuture<*>? = null

        fun missing(language: String) = "TinyASR isn't downloaded for “$language”: Settings → AI service → TinyASR language packages"

        private fun <T> work(block: () -> T): T = try {
            worker.submit(Callable {
                release?.cancel(false)
                try {
                    block()
                } finally {
                    release = worker.schedule(::unload, KEEP_SECONDS, TimeUnit.SECONDS)
                }
            }).get()
        } catch (e: ExecutionException) {
            throw e.cause ?: e
        }

        private fun unload() {
            loaded?.let { TinyAsrNative.free(it.second) }
            loaded = null
        }

        /** Lets go of the model in memory, once a running recognition is done. */
        internal fun release() {
            worker.execute(::unload)
        }

        private fun arabic(s: String) = s.any { Character.UnicodeScript.of(it.code) == Character.UnicodeScript.ARABIC }
    }
}
