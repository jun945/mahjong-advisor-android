package com.mahjongadvisor.app.tts

import android.content.Context
import android.media.AudioAttributes
import android.os.Bundle
import android.speech.tts.TextToSpeech
import java.util.Locale

/**
 * Native Android Chinese TTS announcer with Android 11+ compatibility,
 * media-stream AudioAttributes (audible alongside game sound), and duplicate suppression.
 */
class VoiceAnnouncer(
    context: Context,
    private val onStatusChanged: ((ready: Boolean, message: String) -> Unit)? = null
) : TextToSpeech.OnInitListener {

    private var tts: TextToSpeech? = TextToSpeech(context.applicationContext, this)
    @Volatile
    var ready: Boolean = false
        private set

    @Volatile
    var statusMessage: String = "语音引擎初始化中..."
        private set

    @Volatile
    var enabled: Boolean = true

    @Volatile
    var speechRate: Float = 1.22f

    @Volatile
    private var lastSpokenPhrase: String = ""

    @Volatile
    private var pendingSpeak: String? = null

    override fun onInit(status: Int) {
        if (status != TextToSpeech.SUCCESS) {
            ready = false
            statusMessage = "TTS初始化失败，请在系统设置检查文字转语音引擎"
            onStatusChanged?.invoke(false, statusMessage)
            return
        }
        val engine = tts ?: return
        engine.setAudioAttributes(
            AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_MEDIA)
                .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                .build()
        )
        val locales = listOf(Locale.SIMPLIFIED_CHINESE, Locale.CHINA, Locale.CHINESE, Locale.getDefault())
        var ok = false
        for (loc in locales) {
            val res = engine.setLanguage(loc)
            if (res != TextToSpeech.LANG_MISSING_DATA && res != TextToSpeech.LANG_NOT_SUPPORTED) {
                ok = true
                break
            }
        }
        ready = true
        statusMessage = if (ok) "中文语音已就绪" else "已连接系统语音（建议开启中文语音包）"
        engine.setSpeechRate(speechRate)
        onStatusChanged?.invoke(true, statusMessage)

        val queued = pendingSpeak
        pendingSpeak = null
        if (!queued.isNullOrBlank() && enabled) {
            speak(queued, force = true)
        }
    }

    fun speak(text: String, force: Boolean = false) {
        if (!enabled || text.isBlank()) return
        if (!ready) {
            pendingSpeak = text
            return
        }
        if (!force && text == lastSpokenPhrase) return
        lastSpokenPhrase = text
        val engine = tts ?: return
        engine.setSpeechRate(speechRate)
        val params = Bundle().apply {
            putFloat(TextToSpeech.Engine.KEY_PARAM_VOLUME, 1.0f)
        }
        engine.speak(text, TextToSpeech.QUEUE_FLUSH, params, "mj_${System.currentTimeMillis()}")
    }

    fun replay() {
        if (lastSpokenPhrase.isNotBlank()) speak(lastSpokenPhrase, force = true)
    }

    fun resetDedup() {
        lastSpokenPhrase = ""
    }

    fun stopSpeaking() {
        pendingSpeak = null
        tts?.stop()
    }

    fun shutdown() {
        ready = false
        pendingSpeak = null
        tts?.stop()
        tts?.shutdown()
        tts = null
    }
}
