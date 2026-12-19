package com.lectorocr.app

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import java.util.Locale

/**
 * Envoltura sobre el TextToSpeech nativo del sistema.
 * - Divide el texto en trozos (el motor limita la longitud de cada petición).
 * - Pausa/continuar a nivel de trozo (TextToSpeech no tiene pausa real).
 */
class TtsController(
    context: Context,
    private val onState: (State) -> Unit,
    private val onMessage: (String) -> Unit
) {
    enum class State { IDLE, SPEAKING, PAUSED }

    private val main = Handler(Looper.getMainLooper())
    private var tts: TextToSpeech? = null
    private var ready = false
    private var chunks: List<String> = emptyList()
    private var index = 0
    private var locale: Locale = Locale.forLanguageTag("es-CO")
    private var rate = 1.0f
    private var pendingText: String? = null

    var state: State = State.IDLE
        private set(value) {
            field = value
            onState(value)
        }

    init {
        tts = TextToSpeech(context.applicationContext) { status -> main.post { onInit(status) } }
    }

    private fun onInit(status: Int) {
        if (status != TextToSpeech.SUCCESS) {
            onMessage("No se pudo iniciar el motor de voz (TextToSpeech). Revisa Ajustes > Salida de texto a voz.")
            return
        }
        ready = true
        tts?.setOnUtteranceProgressListener(listener)
        tts?.setSpeechRate(rate)
        applyLocale()
        pendingText?.let { pendingText = null; speak(it) }
    }

    private fun applyLocale() {
        val r = tts?.setLanguage(locale)
        if (r == TextToSpeech.LANG_MISSING_DATA || r == TextToSpeech.LANG_NOT_SUPPORTED) {
            onMessage("El idioma ${locale.displayLanguage} no está disponible en el motor de voz. Instálalo en Ajustes > Salida de texto a voz.")
        }
    }

    fun setLocale(newLocale: Locale) {
        locale = newLocale
        if (ready) applyLocale()
    }

    fun setRate(newRate: Float) {
        rate = newRate
        tts?.setSpeechRate(newRate) // se aplica desde el siguiente trozo
    }

    fun speak(text: String) {
        if (!ready) {
            pendingText = text
            return
        }
        tts?.stop()
        val max = minOf(500, TextToSpeech.getMaxSpeechInputLength() - 1)
        chunks = TextChunker.split(text, max)
        index = 0
        if (chunks.isEmpty()) return
        state = State.SPEAKING
        speakCurrent()
    }

    private fun speakCurrent() {
        val result = tts?.speak(chunks[index], TextToSpeech.QUEUE_FLUSH, null, "c$index")
        if (result == TextToSpeech.ERROR) {
            onMessage("Error al reproducir la voz.")
            state = State.IDLE
        }
    }

    fun pause() {
        if (state == State.SPEAKING) {
            state = State.PAUSED
            tts?.stop()
        }
    }

    fun resume() {
        if (state == State.PAUSED) {
            state = State.SPEAKING
            speakCurrent()
        }
    }

    fun stop() {
        tts?.stop()
        chunks = emptyList()
        index = 0
        pendingText = null
        if (state != State.IDLE) state = State.IDLE
    }

    fun shutdown() {
        tts?.stop()
        tts?.shutdown()
        tts = null
    }

    private fun advance(utteranceId: String?) {
        if (state != State.SPEAKING || chunks.isEmpty() || utteranceId != "c$index") return
        index++
        if (index >= chunks.size) {
            chunks = emptyList()
            index = 0
            state = State.IDLE
        } else {
            speakCurrent()
        }
    }

    private fun fail() {
        if (state == State.SPEAKING) {
            onMessage("El motor de voz reportó un error.")
            state = State.IDLE
        }
    }

    private val listener = object : UtteranceProgressListener() {
        override fun onStart(utteranceId: String?) {}
        override fun onDone(utteranceId: String?) { main.post { advance(utteranceId) } }
        @Suppress("OVERRIDE_DEPRECATION")
        override fun onError(utteranceId: String?) { main.post { fail() } }
        override fun onError(utteranceId: String?, errorCode: Int) { main.post { fail() } }
    }
}

object TextChunker {
    private val splitter = Regex("(?<=[.!?…:;])\\s+|\\n+")

    fun split(text: String, max: Int): List<String> {
        val out = mutableListOf<String>()
        val cur = StringBuilder()
        fun flush() {
            if (cur.isNotEmpty()) {
                out.add(cur.toString())
                cur.clear()
            }
        }
        for (raw in text.replace("\r", "").split(splitter)) {
            var piece = raw.trim()
            if (piece.isEmpty()) continue
            while (piece.length > max) {
                var cut = piece.lastIndexOf(' ', max)
                if (cut <= 0) cut = max
                flush()
                out.add(piece.substring(0, cut).trim())
                piece = piece.substring(cut).trim()
            }
            if (piece.isEmpty()) continue
            if (cur.length + piece.length + 1 > max) flush()
            if (cur.isNotEmpty()) cur.append(' ')
            cur.append(piece)
        }
        flush()
        return out
    }
}
