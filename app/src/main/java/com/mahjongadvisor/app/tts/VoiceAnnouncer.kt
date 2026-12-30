package com.mahjongadvisor.app.tts

import android.content.Context
import android.speech.tts.TextToSpeech
import java.util.Locale

/**
 * Native Android Chinese TTS announcer with duplicate suppression and quiet-tenpai support.
 */
class VoiceAnnouncer(context: Context) : TextToSpeech.OnInitListener {

    private var tts: TextToSpeech? = TextToSpeech(context.applicationContext, this)
    @Volatile
    private var ready = false

    @Volatile
    var enabled: Boolean = true

    @Volatile
    var speechRate: Float = 1.22f

    @Volatile
    private var lastSpokenPhrase: String = ""

    override fun onInit(status: Int) {
        if (status == TextToSpeech.SUCCESS) {
            val res = tts?.setLanguage(Locale.SIMPLIFIED_CHINESE)
            ready = res != TextToSpeech.LANG_MISSING_DATA && res != TextToSpeech.LANG_NOT_SUPPORTED
            if (!ready) {
                tts?.setLanguage(Locale.CHINESE)
                ready = true
            }
            tts?.setSpeechRate(speechRate)
        }
    }

    fun speak(text: String, force: Boolean = false) {
        if (!enabled || !ready || text.isBlank()) return
        if (!force && text == lastSpokenPhrase) return
        lastSpokenPhrase = text
        tts?.setSpeechRate(speechRate)
        tts?.speak(text, TextToSpeech.QUEUE_FLUSH, null, "mj_${System.currentTimeMillis()}")
    }

    fun replay() {
        if (lastSpokenPhrase.isNotBlank()) speak(lastSpokenPhrase, force = true)
    }

    fun resetDedup() {
        lastSpokenPhrase = ""
    }

    fun stopSpeaking() {
        tts?.stop()
    }

    fun shutdown() {
        ready = false
        tts?.stop()
        tts?.shutdown()
        tts = null
    }
}
