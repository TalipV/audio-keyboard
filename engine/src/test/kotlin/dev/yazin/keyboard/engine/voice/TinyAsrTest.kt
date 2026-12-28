package dev.yazin.keyboard.engine.voice

import com.sun.net.httpserver.HttpServer
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.net.InetSocketAddress
import java.security.MessageDigest
import java.util.zip.GZIPOutputStream
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class TinyAsrTest {
    @get:Rule val tmp = TemporaryFolder()

    private val content = ByteArray(300_000) { (it % 251).toByte() }
    private val file = ModelFile("m.tzf", content.size.toLong(), sha(content))

    private fun sha(b: ByteArray) = MessageDigest.getInstance("SHA-256").digest(b).joinToString("") { "%02x".format(it) }
    private fun gz(b: ByteArray) = ByteArrayOutputStream().also { o -> GZIPOutputStream(o).use { it.write(b) } }.toByteArray()

    private fun serving(body: ByteArray, code: Int = 200, block: (String) -> Unit) {
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/m.tzf.gz") { ex -> ex.sendResponseHeaders(code, body.size.toLong()); ex.responseBody.use { it.write(body) } }
        server.start()
        try { block("http://127.0.0.1:${server.address.port}") } finally { server.stop(0) }
    }

    @Test fun aDownloadIsUnpackedAndReportsItsProgress() = serving(gz(content)) { url ->
        var last = 0L
        assertTrue(TinyAsr.fetch(tmp.root, file, url, { false }) { last = it })
        assertArrayEquals(content, File(tmp.root, "m.tzf").readBytes())
        assertEquals(file.bytes, last)
        assertEquals(listOf("m.tzf"), tmp.root.list()!!.toList())
    }

    @Test fun aBrokenOrCancelledDownloadLeavesNothing() {
        val wrong = content.copyOf().also { it[7] = 99 }
        for (body in listOf(gz(wrong), gz(content + 1), gz(content).copyOf(200), gz(content.copyOf(1_000))))
            serving(body) { url ->
                assertThrows(IOException::class.java) { TinyAsr.fetch(tmp.root, file, url, { false }) {} }
                assertEquals(0, tmp.root.list()!!.size)
            }
        serving(ByteArray(0), 404) { url -> assertThrows(IOException::class.java) { TinyAsr.fetch(tmp.root, file, url, { false }) {} } }
        serving(gz(content)) { url -> assertFalse(TinyAsr.fetch(tmp.root, file, url, { true }) {}) }
        assertEquals(0, tmp.root.list()!!.size)
    }

    @Test fun wordsBecomeText() {
        assertEquals("Hallo zusammen, wie geht's?", TinyAsr.text("[{\"text\":\"Hallo\",\"start\":0.1,\"end\":0.4},{\"text\":\"zusammen,\"}]\n[{\"text\":\"wie\"},{\"text\":\"geht\"},{\"text\":\"'s?\",\"join\":true}]\n"))
        assertEquals("", TinyAsr.text(""))
        assertEquals("", TinyAsr.text("[]\n"))
    }

    @Test fun aLanguageWithoutItsPackSaysWhatToDo() {
        val out = TinyAsrClient(tmp.root).transcribe(Wav.encode(ShortArray(1_600)), TranscribeRequest(TinyAsr.MODEL, "ar,de", "", null))
        assertEquals(Outcome.Failed(TinyAsrClient.missing("ar")), out) // and nothing is sent anywhere instead
    }

    @Test fun deletingTheLastPackDeletesWhatTheyShare() {
        val (de, en) = TinyAsr.PACKS
        val vad = File(tmp.root, TinyAsr.VAD.name)
        for (name in listOf(vad.name, de.model.name, en.model.name)) File(tmp.root, name).writeText("x")
        TinyAsr.delete(tmp.root, de)
        assertTrue(vad.exists())
        TinyAsr.delete(tmp.root, en)
        assertEquals(0, tmp.root.list()!!.size)
    }

    /** The real library and packs: `tools/build_tinyasr.sh host`, then -Ptinyasr (Linux; downloads about 100 MB). */
    @Test fun recognizesTheClipsWithTheRealPacks() {
        assumeTrue("run with -Ptinyasr", System.getProperty("tinyasr") == "true")
        assertTrue("libtinyasr_jni.so doesn't load", TinyAsr.available)
        val client = TinyAsrClient(tmp.root)
        for (pack in TinyAsr.PACKS) {
            assertTrue(TinyAsr.download(tmp.root, pack))
            assertTrue(TinyAsr.installed(tmp.root, pack))
        }
        fun say(wav: ByteArray, language: String, hints: String?): String {
            val t0 = System.nanoTime()
            val out = client.transcribe(wav, TranscribeRequest(TinyAsr.MODEL, language, "", hints))
            println("tinyasr $language hints=$hints: $out in ${(System.nanoTime() - t0) / 1_000_000} ms")
            return (out as Outcome.Text).text
        }
        val clips = File(System.getProperty("voiceClips"))
        for (hints in listOf(null, "Yazin, Alhumaidi, Qdrant, يزن, الحميدي")) {
            assertTrue(say(File(clips, "test-en.wav").readBytes(), "en", hints).lowercase().contains("testing"))
            assertTrue(say(File(clips, "test-ar.wav").readBytes(), "ar", hints).contains("مرحبا"))
        }
        say(File(clips, "test-en.wav").readBytes(), "de", null) // no German clip: it only has to run
        assertEquals("", say(Wav.encode(ShortArray(32_000)), "de", null)) // silence
        TinyAsr.delete(tmp.root, TinyAsr.PACKS[0])
        assertTrue(client.transcribe(Wav.encode(ShortArray(1_600)), TranscribeRequest(TinyAsr.MODEL, "de", "", null)) is Outcome.Failed)
    }
}
