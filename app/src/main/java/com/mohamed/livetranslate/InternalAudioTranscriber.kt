package com.mohamed.livetranslate

import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioPlaybackCaptureConfiguration
import android.media.AudioRecord
import android.media.projection.MediaProjection
import android.os.Handler
import android.os.Looper
import android.util.Base64
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.TimeUnit
import kotlin.math.sqrt

class InternalAudioTranscriber(
    private val listener: Listener
) {
    interface Listener {
        fun onTranscript(text: String)
        fun onStatus(status: String)
        fun onFatal(message: String)
        fun onAudioLevel(rms: Double)
    }

    companion object {
        const val SAMPLE_RATE = 16000
    }

    private val mainHandler = Handler(Looper.getMainLooper())
    private var running = false
    private var audioRecord: AudioRecord? = null
    private var captureThread: Thread? = null
    private var transcribeThread: Thread? = null
    private val queue = ArrayBlockingQueue<ByteArray>(3)
    private var consecutiveFatal = 0

    fun start(projection: MediaProjection, apiKey: String, languageCode: String) {
        stop()
        running = true
        queue.clear()

        val config = AudioPlaybackCaptureConfiguration.Builder(projection)
            .addMatchingUsage(AudioAttributes.USAGE_MEDIA)
            .addMatchingUsage(AudioAttributes.USAGE_GAME)
            .addMatchingUsage(AudioAttributes.USAGE_UNKNOWN)
            .build()

        val minBuf = AudioRecord.getMinBufferSize(
            SAMPLE_RATE,
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT
        ).coerceAtLeast(8192)

        val record = try {
            AudioRecord.Builder()
                .setAudioFormat(
                    AudioFormat.Builder()
                        .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                        .setSampleRate(SAMPLE_RATE)
                        .setChannelMask(AudioFormat.CHANNEL_IN_MONO)
                        .build()
                )
                .setBufferSizeInBytes(minBuf * 2)
                .setAudioPlaybackCaptureConfig(config)
                .build()
        } catch (e: Throwable) {
            running = false
            listener.onFatal("تعذّر إنشاء مسجّل الصوت الداخلي: ${e.message ?: ""}. جرّب وضع الميكروفون.")
            return
        }

        if (record.state != AudioRecord.STATE_INITIALIZED) {
            try {
                record.release()
            } catch (_: Throwable) {
            }
            running = false
            listener.onFatal("هاتفك لا يدعم التقاط الصوت الداخلي بهذه الطريقة — استخدم وضع الميكروفون وشغّل صوت الفيديو عبر السماعة.")
            return
        }

        audioRecord = record
        try {
            record.startRecording()
        } catch (e: Throwable) {
            running = false
            try {
                record.release()
            } catch (_: Throwable) {
            }
            listener.onFatal("لم يتم السماح بالتقاط صوت التطبيق (${e.message ?: "رفض النظام"}) — جرّب وضع الميكروفون.")
            return
        }

        listener.onStatus("يستمع لصوت الفيديو الداخلي…")

        captureThread = Thread {
            val shorts = ShortArray(1024)
            val bytes = ByteArray(1024 * 2)
            val chunk = ByteArrayOutputStream()
            var chunkMs = 0
            var speechMs = 0
            var silenceMs = 0
            var noiseFloor = 200.0

            while (running) {
                val read = try {
                    record.read(shorts, 0, shorts.size)
                } catch (_: Throwable) {
                    -1
                }
                if (read <= 0) {
                    if (!running) break
                    Thread.sleep(40)
                    continue
                }

                var sumSquares = 0.0
                for (i in 0 until read) {
                    val v = shorts[i].toInt()
                    bytes[i * 2] = (v and 0xFF).toByte()
                    bytes[i * 2 + 1] = ((v shr 8) and 0xFF).toByte()
                    sumSquares += (v * v).toDouble()
                }
                val rms = sqrt(sumSquares / read)
                mainHandler.post { listener.onAudioLevel(rms) }

                if (rms < noiseFloor) {
                    noiseFloor = noiseFloor * 0.9 + rms * 0.1
                } else {
                    noiseFloor = noiseFloor * 0.98 + rms * 0.02
                }
                val threshold = maxOf(320.0, noiseFloor * 2.6)
                val frameMs = (read * 1000L / SAMPLE_RATE).toInt()

                chunk.write(bytes, 0, read * 2)
                chunkMs += frameMs
                if (rms >= threshold) {
                    speechMs += frameMs
                    silenceMs = 0
                } else {
                    silenceMs += frameMs
                }

                val shouldFlush =
                    (speechMs >= 600 && silenceMs >= 700) ||
                        chunkMs >= 7500 ||
                        (chunkMs >= 1800 && silenceMs >= 1200 && speechMs >= 250)

                if (shouldFlush) {
                    val bytesOut = chunk.toByteArray()
                    chunk.reset()
                    if (speechMs >= 500) {
                        // Keep queue small so subtitles stay near real-time
                        while (!queue.offer(bytesOut) && queue.poll() != null) {
                            // dropped oldest chunk
                        }
                    }
                    chunkMs = 0
                    speechMs = 0
                    silenceMs = 0
                }
            }

            try {
                record.stop()
            } catch (_: Throwable) {
            }
        }.also { it.name = "LT-Capture"; it.start() }

        transcribeThread = Thread {
            while (running) {
                val pcm = try {
                    queue.poll(400, TimeUnit.MILLISECONDS)
                } catch (_: InterruptedException) {
                    null
                } ?: continue

                try {
                    val transcript = sendToSpeechApi(pcm, apiKey, languageCode)
                    consecutiveFatal = 0
                    if (!transcript.isNullOrBlank()) {
                        mainHandler.post { listener.onTranscript(transcript) }
                    }
                } catch (e: ApiClientException) {
                    consecutiveFatal++
                    mainHandler.post { listener.onFatal(e.message ?: "خطأ في مفتاح الترجمة الصوتية") }
                    if (consecutiveFatal >= 2) {
                        running = false
                        break
                    }
                    Thread.sleep(4000)
                } catch (_: Throwable) {
                    // Transient network hiccup — continue capturing next chunk
                }
            }
        }.also { it.name = "LT-Transcribe"; it.start() }
    }

    private class ApiClientException(msg: String) : Exception(msg)

    private fun sendToSpeechApi(pcm: ByteArray, apiKey: String, languageCode: String): String? {
        val url = URL("https://speech.googleapis.com/v1/speech:recognize?key=$apiKey")
        val conn = (url.openConnection() as HttpURLConnection).apply {
            requestMethod = "POST"
            connectTimeout = 10000
            readTimeout = 18000
            doOutput = true
            setRequestProperty("Content-Type", "application/json; charset=utf-8")
        }
        return try {
            val config = JSONObject()
                .put("encoding", "LINEAR16")
                .put("sampleRateHertz", SAMPLE_RATE)
                .put("languageCode", languageCode)
                .put("enableAutomaticPunctuation", true)
            val body = JSONObject()
                .put("config", config)
                .put("audio", JSONObject().put("content", Base64.encodeToString(pcm, Base64.NO_WRAP)))
            conn.outputStream.use { it.write(body.toString().toByteArray(Charsets.UTF_8)) }

            val code = conn.responseCode
            val stream = if (code in 200..299) conn.inputStream else conn.errorStream
            val text = stream?.bufferedReader(Charsets.UTF_8)?.use { it.readText() } ?: ""
            if (code !in 200..299) {
                val errObj = try {
                    JSONObject(text).optJSONObject("error")
                } catch (_: Throwable) {
                    null
                }
                val msg = errObj?.optString("message") ?: text.take(140)
                return when {
                    msg.contains("API key not valid", ignoreCase = true) ||
                        code == 401 -> throw ApiClientException("مفتاح Google Speech API غير صحيح — افتح التطبيق وصحّح المفتاح.")
                    msg.contains("PERMISSION_DENIED", ignoreCase = true) ||
                        msg.contains("has not been used", ignoreCase = true) ||
                        code == 403 -> throw ApiClientException("خدمة Speech-to-Text غير مفعّلة في مشروع Google Cloud الخاص بمفتاحك. فعّلها أو استخدم وضع الميكروفون.")
                    code == 429 -> null
                    else -> throw ApiClientException("خطأ التعرف الصوتي: ${msg.take(90)}")
                }
            }
            val root = JSONObject(text)
            val results = root.optJSONArray("results") ?: JSONArray()
            val sb = StringBuilder()
            for (i in 0 until results.length()) {
                val r = results.optJSONObject(i) ?: continue
                val alts = r.optJSONArray("alternatives") ?: continue
                val first = alts.optJSONObject(0)?.optString("transcript") ?: ""
                if (first.isNotBlank()) {
                    if (sb.isNotEmpty()) sb.append(" ")
                    sb.append(first.trim())
                }
            }
            sb.toString()
        } finally {
            try {
                conn.disconnect()
            } catch (_: Throwable) {
            }
        }
    }

    fun stop() {
        running = false
        queue.clear()
        try {
            captureThread?.interrupt()
        } catch (_: Throwable) {
        }
        try {
            transcribeThread?.interrupt()
        } catch (_: Throwable) {
        }
        captureThread = null
        transcribeThread = null
        val rec = audioRecord
        audioRecord = null
        if (rec != null) {
            try {
                rec.stop()
            } catch (_: Throwable) {
            }
            try {
                rec.release()
            } catch (_: Throwable) {
            }
        }
    }
}
