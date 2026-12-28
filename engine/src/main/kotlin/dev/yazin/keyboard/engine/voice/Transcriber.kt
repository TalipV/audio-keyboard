package dev.yazin.keyboard.engine.voice

/** Turns a recording into text: a service ([WhisperClient]) or the phone itself ([TinyAsrClient]). Off the main thread. */
interface Transcriber {
    fun transcribe(wav: ByteArray, given: TranscribeRequest): Outcome

    /** The model to use, as [Outcome.Text] (the id): [configured], or a default. Otherwise why there is none. */
    fun model(configured: String): Outcome

    /** Gets [model] ready while the user still talks; [language] as in [TranscribeRequest]. Best effort. */
    fun preload(model: String, language: String = "")
}
