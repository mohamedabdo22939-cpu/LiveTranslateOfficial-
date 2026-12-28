package com.mohamed.livetranslate

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject

data class HistoryEntry(
    val original: String,
    val translated: String,
    val source: String,
    val target: String,
    val time: Long
)

object HistoryStore {
    private const val PREFS = "livetranslate_history"
    private const val KEY = "entries"
    private const val MAX_ITEMS = 120

    @Synchronized
    fun add(context: Context, entry: HistoryEntry) {
        if (entry.original.isBlank()) return
        val list = getAll(context).toMutableList()
        val first = list.firstOrNull()
        if (first != null && first.original == entry.original &&
            System.currentTimeMillis() - first.time < 8000
        ) {
            list.removeAt(0)
        }
        list.add(0, entry)
        val trimmed = list.take(MAX_ITEMS)
        val arr = JSONArray()
        trimmed.forEach { item ->
            val obj = JSONObject()
            obj.put("o", item.original)
            obj.put("t", item.translated)
            obj.put("s", item.source)
            obj.put("g", item.target)
            obj.put("time", item.time)
            arr.put(obj)
        }
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit().putString(KEY, arr.toString()).apply()
    }

    @Synchronized
    fun getAll(context: Context): List<HistoryEntry> {
        val raw = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getString(KEY, "[]") ?: "[]"
        val out = mutableListOf<HistoryEntry>()
        try {
            val arr = JSONArray(raw)
            for (i in 0 until arr.length()) {
                val obj = arr.optJSONObject(i) ?: continue
                out.add(
                    HistoryEntry(
                        original = obj.optString("o"),
                        translated = obj.optString("t"),
                        source = obj.optString("s", "en"),
                        target = obj.optString("g", "ar"),
                        time = obj.optLong("time", System.currentTimeMillis())
                    )
                )
            }
        } catch (_: Exception) {
        }
        return out
    }

    @Synchronized
    fun clear(context: Context) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit().remove(KEY).apply()
    }
}
