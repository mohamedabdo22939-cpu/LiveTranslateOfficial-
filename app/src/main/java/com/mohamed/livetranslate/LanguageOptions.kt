package com.mohamed.livetranslate

data class LanguageItem(
    val code: String,
    val label: String,
    val localeTag: String
)

object LanguageOptions {
    val ALL = listOf(
        LanguageItem("en", "English — الإنجليزية", "en-US"),
        LanguageItem("es", "Español — الإسبانية", "es-ES"),
        LanguageItem("fr", "Français — الفرنسية", "fr-FR"),
        LanguageItem("de", "Deutsch — الألمانية", "de-DE"),
        LanguageItem("it", "Italiano — الإيطالية", "it-IT"),
        LanguageItem("pt", "Português — البرتغالية", "pt-PT"),
        LanguageItem("tr", "Türkçe — التركية", "tr-TR"),
        LanguageItem("ar", "العربية — العربية", "ar-SA")
    )

    fun byCode(code: String): LanguageItem =
        ALL.firstOrNull { it.code == code } ?: ALL.first()

    fun localeFor(code: String): String = byCode(code).localeTag

    fun shortLabel(code: String): String = when (code) {
        "en" -> "الإنجليزية"
        "es" -> "الإسبانية"
        "fr" -> "الفرنسية"
        "de" -> "الألمانية"
        "it" -> "الإيطالية"
        "pt" -> "البرتغالية"
        "tr" -> "التركية"
        "ar" -> "العربية"
        else -> code.uppercase()
    }

    const val MODE_MIC = "mic"
    const val MODE_BLUETOOTH = "bluetooth"
    const val MODE_DEVICE = "device"

    val AUDIO_MODES = listOf(
        Triple(MODE_MIC, "ميكروفون الهاتف (يلتقط صوت السماعة/البلوتوث الخارجي)", ""),
        Triple(MODE_BLUETOOTH, "ميكروفون سماعة البلوتوث (Bluetooth SCO)", ""),
        Triple(MODE_DEVICE, "صوت التطبيق الداخلي (صوت الفيديو مباشرة من الهاتف)", "")
    ).map { it.first to it.second }

    fun audioModeLabel(mode: String): String =
        AUDIO_MODES.firstOrNull { it.first == mode }?.second ?: AUDIO_MODES.first().second
}
