package com.mohamed.livetranslate

import android.util.LruCache
import com.google.mlkit.common.model.DownloadConditions
import com.google.mlkit.nl.translate.Translation
import com.google.mlkit.nl.translate.Translator
import com.google.mlkit.nl.translate.TranslatorOptions
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.tasks.await
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.util.Collections

class TranslationEngine {
    private val clients = Collections.synchronizedMap(mutableMapOf<String, Translator>())
    private val downloadedModels = Collections.synchronizedSet(mutableSetOf<String>())
    private val cache = LruCache<String, String>(250)
    private val mutex = Mutex()

    private fun clientFor(source: String, target: String): Translator {
        val key = "$source|$target"
        return clients[key] ?: run {
            val opts = TranslatorOptions.Builder()
                .setSourceLanguage(source)
                .setTargetLanguage(target)
                .build()
            val client = Translation.getClient(opts)
            clients[key] = client
            client
        }
    }

    fun cached(text: String, source: String, target: String): String? {
        val clean = text.trim()
        return cache.get("$source|$target|$clean")
    }

    suspend fun translate(text: String, source: String, target: String): String? {
        val clean = text.trim().replace("\\s+".toRegex(), " ")
        if (clean.isEmpty()) return ""
        if (source == target) return clean
        val safeText = if (clean.length > 460) clean.take(460) else clean
        val key = "$source|$target|$safeText"
        cache.get(key)?.let { return it }

        // Serialize translation calls to preserve order of live captions
        mutex.withLock {
            cache.get(key)?.let { return it }

            // 1) ML Kit on-device (downloads language pack once automatically)
            try {
                val res = translateWithMlKit(safeText, source, target)
                if (!res.isNullOrBlank()) {
                    cache.put(key, res)
                    return res
                }
            } catch (_: Throwable) {
                // Fall back to network translation below
            }

            // 2) Network fallback (works on devices without Google Play services too)
            val httpRes = withContext(Dispatchers.IO) { translateViaMyMemory(safeText, source, target) }
            if (!httpRes.isNullOrBlank()) {
                cache.put(key, httpRes)
                return httpRes
            }
        }
        return null
    }

    private suspend fun translateWithMlKit(
        text: String,
        source: String,
        target: String
    ): String? {
        val pairKey = "$source|$target"
        val client = clientFor(source, target)
        if (downloadedModels.contains(pairKey)) {
            val out = withTimeoutOrNull(12000) {
                client.translate(text).await()
            }
            if (!out.isNullOrBlank()) return out
        }

        // Try directly (in case model is already installed from another app/session)
        val quick = withTimeoutOrNull(6000) {
            try {
                client.translate(text).await()
            } catch (_: Throwable) {
                null
            }
        }
        if (!quick.isNullOrBlank()) {
            downloadedModels.add(pairKey)
            return quick
        }

        // Download the language pack (first-time use, ~30MB)
        val conditions = DownloadConditions.Builder().build()
        withTimeoutOrNull(60000) {
            try {
                client.downloadModelIfNeeded(conditions).await()
            } catch (_: Throwable) {
            }
        }
        val afterDownload = withTimeoutOrNull(15000) {
            try {
                client.translate(text).await()
            } catch (_: Throwable) {
                null
            }
        }
        if (!afterDownload.isNullOrBlank()) {
            downloadedModels.add(pairKey)
        }
        return afterDownload
    }

    private fun translateViaMyMemory(text: String, source: String, target: String): String? {
        var conn: HttpURLConnection? = null
        return try {
            val encodedQ = URLEncoder.encode(text, "UTF-8")
            val url = URL("https://api.mymemory.translated.net/get?q=$encodedQ&langpair=$source|$target")
            conn = (url.openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                connectTimeout = 8000
                readTimeout = 10000
                setRequestProperty("Accept", "application/json")
            }
            if (conn.responseCode != HttpURLConnection.HTTP_OK) return null
            val body = conn.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
            val json = JSONObject(body)
            val out = json.optJSONObject("responseData")?.optString("translatedText") ?: ""
            if (out.isBlank() || out.contains("MYMEMORY WARNING", ignoreCase = true)) null else out
        } catch (_: Throwable) {
            null
        } finally {
            try {
                conn?.disconnect()
            } catch (_: Throwable) {
            }
        }
    }

    fun close() {
        synchronized(clients) {
            clients.values.forEach {
                try {
                    it.close()
                } catch (_: Throwable) {
                }
            }
            clients.clear()
        }
    }
}
