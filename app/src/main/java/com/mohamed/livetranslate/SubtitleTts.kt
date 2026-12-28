package com.mohamed.livetranslate

import android.content.Context
import android.media.AudioAttributes
import android.speech.tts.TextToSpeech
import java.util.Locale

class SubtitleTts(private val context: Context) {
    private var tts: TextToSpeech? = null
    private var ready = false
    private var pendingText: String? = null
    private var pendingLocale: Locale = Locale("ar")

    init {
        tts = TextToSpeech(context.applicationContext) { status ->
            if (status == TextToSpeech.SUCCESS) {
                try {
                    tts?.setAudioAttributes(
                        AudioAttributes.Builder()
                            .setUsage(AudioAttributes.USAGE_MEDIA)
                            .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                            .build()
                    )
                } catch (_: Throwable) {
                }
                ready = true
                tts?.language = pendingLocale
                pendingText?.let { speakInternal(it) }
                pendingText = null
            }
        }
    }

    fun speak(text: String, targetCode: String) {
        if (text.isBlank()) return
        val loc = Locale.forLanguageTag(LanguageOptions.localeFor(targetCode))
        if (ready && tts != null) {
            tts?.language = loc
            speakInternal(text)
        } else {
            pendingText = text
            pendingLocale = loc
        }
    }

    private fun speakInternal(text: String) {
        try {
            tts?.speak(text.take(350), TextToSpeech.QUEUE_FLUSH, null, "lt_${System.currentTimeMillis()}")
        } catch (_: Throwable) {
        }
    }

    fun stop() {
        try {
            tts?.stop()
        } catch (_: Throwable) {
        }
    }

    fun shutdown() {
        try {
            tts?.stop()
            tts?.shutdown()
        } catch (_: Throwable) {
        }
        tts = null
    }
}
