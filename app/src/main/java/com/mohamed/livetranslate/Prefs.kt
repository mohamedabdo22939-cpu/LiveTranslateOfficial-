package com.mohamed.livetranslate

import android.content.Context
import android.content.SharedPreferences

object Prefs {
    private const val FILE = "livetranslate_prefs"

    fun prefs(context: Context): SharedPreferences =
        context.getSharedPreferences(FILE, Context.MODE_PRIVATE)

    fun sourceLang(context: Context): String =
        prefs(context).getString("source_lang", "en") ?: "en"

    fun targetLang(context: Context): String =
        prefs(context).getString("target_lang", "ar") ?: "ar"

    fun audioMode(context: Context): String =
        prefs(context).getString("audio_mode", LanguageOptions.MODE_MIC) ?: LanguageOptions.MODE_MIC

    fun fontSize(context: Context): Float =
        prefs(context).getFloat("font_size", 26f)

    fun bgAlphaPercent(context: Context): Int =
        prefs(context).getInt("bg_alpha_percent", 82)

    fun autoTranslate(context: Context): Boolean =
        prefs(context).getBoolean("auto_translate", true)

    fun speakTts(context: Context): Boolean =
        prefs(context).getBoolean("speak_tts", false)

    fun cloudKey(context: Context): String =
        prefs(context).getString("cloud_speech_key", "") ?: ""

    fun bubbleX(context: Context): Int =
        prefs(context).getInt("bubble_x", -1)

    fun bubbleY(context: Context): Int =
        prefs(context).getInt("bubble_y", 220)

    fun saveBubblePos(context: Context, x: Int, y: Int) {
        prefs(context).edit().putInt("bubble_x", x).putInt("bubble_y", y).apply()
    }

    fun isServiceWanted(context: Context): Boolean =
        prefs(context).getBoolean("service_running_flag", false)

    fun setServiceWanted(context: Context, value: Boolean) {
        prefs(context).edit().putBoolean("service_running_flag", value).apply()
    }

    fun isListeningWanted(context: Context): Boolean =
        prefs(context).getBoolean("listening_flag", false)

    fun setListeningWanted(context: Context, value: Boolean) {
        prefs(context).edit().putBoolean("listening_flag", value).apply()
    }
}
