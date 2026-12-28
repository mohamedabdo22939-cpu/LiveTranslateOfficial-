package com.mohamed.livetranslate

import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer

class SpeechTranscriber(
    private val context: Context,
    private val listener: Listener
) {
    interface Listener {
        fun onPartial(text: String)
        fun onFinal(text: String)
        fun onStatus(status: String)
        fun onFatal(message: String)
    }

    private val mainHandler = Handler(Looper.getMainLooper())
    private var recognizer: SpeechRecognizer? = null
    private var running = false
    private var localeTag: String = "en-US"
    private var hardErrors = 0

    private val startRunnable = Runnable { createAndStartCycle() }

    fun start(locale: String) {
        localeTag = locale
        running = true
        hardErrors = 0
        mainHandler.removeCallbacks(startRunnable)
        mainHandler.post(startRunnable)
    }

    fun stop() {
        running = false
        mainHandler.removeCallbacks(startRunnable)
        mainHandler.post {
            destroyCurrentRecognizer()
        }
    }

    private val restartRunnable = Runnable { createAndStartCycle() }

    private fun scheduleRestart(delayMs: Long) {
        mainHandler.removeCallbacks(restartRunnable)
        if (!running) return
        mainHandler.postDelayed(restartRunnable, delayMs)
    }

    private fun destroyCurrentRecognizer() {
        val current = recognizer
        recognizer = null
        if (current != null) {
            try {
                current.cancel()
            } catch (_: Throwable) {
            }
            try {
                current.destroy()
            } catch (_: Throwable) {
            }
        }
    }

    private fun createAndStartCycle() {
        if (!running) return
        destroyCurrentRecognizer()

        if (!SpeechRecognizer.isRecognitionAvailable(context)) {
            running = false
            listener.onFatal("خدمة التعرف الصوتي غير متاحة على هذا الهاتف. تأكد من تثبيت تطبيق Google وتفعيل «إدخال الصوت» من الإعدادات.")
            return
        }

        val rec = try {
            SpeechRecognizer.createSpeechRecognizer(context)
        } catch (e: Exception) {
            running = false
            listener.onFatal("تعذّر تشغيل محرك التعرف الصوتي: ${e.message ?: "خطأ غير معروف"}")
            return
        }
        recognizer = rec

        rec.setRecognitionListener(object : RecognitionListener {
            override fun onReadyForSpeech(params: Bundle?) {
                hardErrors = 0
                if (running) listener.onStatus("يستمع…")
            }

            override fun onBeginningOfSpeech() {
                if (running) listener.onStatus("يستمع…")
            }

            override fun onRmsChanged(rmsdB: Float) {}
            override fun onBufferReceived(buffer: ByteArray?) {}

            override fun onEndOfSpeech() {
                // Keep waiting for onResults; watchdog restarts only if onResults never arrives.
                mainHandler.removeCallbacks(restartRunnable)
                scheduleRestart(2600)
            }

            override fun onError(errorCode: Int) {
                if (!running) {
                    destroyCurrentRecognizer()
                    return
                }
                destroyCurrentRecognizer()
                when (errorCode) {
                    SpeechRecognizer.ERROR_NO_MATCH,
                    SpeechRecognizer.ERROR_SPEECH_TIMEOUT -> {
                        if (running) listener.onStatus("يستمع…")
                        scheduleRestart(200)
                    }
                    SpeechRecognizer.ERROR_NETWORK,
                    SpeechRecognizer.ERROR_NETWORK_TIMEOUT -> {
                        listener.onStatus("إعادة الاتصال بالشبكة…")
                        scheduleRestart(1300)
                    }
                    SpeechRecognizer.ERROR_AUDIO -> {
                        listener.onStatus("جاري تهيئة الصوت…")
                        scheduleRestart(800)
                    }
                    SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS -> {
                        running = false
                        listener.onFatal("صلاحية الميكروفون غير ممنوحة. افتح التطبيق واسمح بالميكروفون.")
                    }
                    11 -> { // ERROR_NOT_ALLOWED on Android 12+
                        hardErrors++
                        if (hardErrors >= 4) {
                            running = false
                            listener.onFatal("الميكروفون مقفول من إعدادات الخصوصية بالهاتف (إيقاف الوصول للميكروفون) أو مقيّد في الخلفية. افتح الإعدادات وفعّل الميكروفون.")
                        } else {
                            listener.onStatus("بانتظار تفعيل الميكروفون…")
                            scheduleRestart(2000)
                        }
                    }
                    else -> {
                        // ERROR_CLIENT (5), ERROR_RECOGNIZER_BUSY (8), etc.
                        hardErrors++
                        if (hardErrors >= 8) {
                            running = false
                            listener.onFatal("توقف التعرف الصوتي عدة مرات متتالية. اضغط الزر العائم لإعادة المحاولة.")
                        } else {
                            listener.onStatus("يستأنف الاستماع…")
                            scheduleRestart(650)
                        }
                    }
                }
            }

            override fun onResults(results: Bundle?) {
                if (!running) return
                val matches = results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                val text = matches?.firstOrNull { it.isNotBlank() }?.trim().orEmpty()
                hardErrors = 0
                if (text.isNotEmpty()) {
                    listener.onFinal(text)
                }
                scheduleRestart(180)
            }

            override fun onPartialResults(partialResults: Bundle?) {
                if (!running) return
                val matches = partialResults?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                val text = matches?.firstOrNull { it.isNotBlank() }?.trim().orEmpty()
                if (text.isNotEmpty()) {
                    listener.onPartial(text)
                }
            }

            override fun onEvent(eventType: Int, params: Bundle?) {}
        })

        val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
            putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
            putExtra(RecognizerIntent.EXTRA_LANGUAGE, localeTag)
            putExtra(RecognizerIntent.EXTRA_LANGUAGE_PREFERENCE, localeTag)
            putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
            putExtra(RecognizerIntent.EXTRA_CALLING_PACKAGE, context.packageName)
            putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_COMPLETE_SILENCE_LENGTH_MILLIS, 1100L)
            putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_POSSIBLY_COMPLETE_SILENCE_LENGTH_MILLIS, 900L)
            putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_MINIMUM_LENGTH_MILLIS, 1200L)
        }

        try {
            mainHandler.removeCallbacks(restartRunnable)
            rec.startListening(intent)
        } catch (e: Exception) {
            listener.onStatus("محاولة إعادة الاستماع…")
            scheduleRestart(700)
        }
    }
}
