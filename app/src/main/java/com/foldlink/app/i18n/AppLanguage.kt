package com.foldlink.app.i18n

import java.util.Locale

/**
 * Supported UI languages for FoldLink.
 * [AUTO] detects the device/OS system locale automatically and falls back to [EN]
 * for any language outside the top 11 supported locales.
 */
enum class AppLanguage(
    val code: String,
    val nativeName: String,
    val isRtl: Boolean = false
) {
    AUTO("auto", "Auto"),
    EN("en", "English"),
    ES("es", "Español"),
    PT("pt", "Português"),
    FR("fr", "Français"),
    DE("de", "Deutsch"),
    IT("it", "Italiano"),
    ZH("zh", "中文 (简体)"),
    JA("ja", "日本語"),
    KO("ko", "한국어"),
    AR("ar", "العربية", isRtl = true),
    HI("hi", "हिन्दी");

    companion object {
        val selectableLanguages: List<AppLanguage> = entries

        fun fromCode(code: String?): AppLanguage {
            val normalized = code?.trim()?.lowercase(Locale.ROOT).orEmpty()
            return entries.firstOrNull { it.code == normalized } ?: AUTO
        }

        /**
         * Resolves a stored preference code (`"auto"` or explicit ISO 639-1 code)
         * into a concrete language (never returns [AUTO]).
         */
        fun resolve(code: String?, systemLocale: Locale = Locale.getDefault()): AppLanguage {
            val selected = fromCode(code)
            if (selected != AUTO) return selected
            val sysLang = systemLocale.language.lowercase(Locale.ROOT)
            return when (sysLang) {
                "es" -> ES
                "pt" -> PT
                "fr" -> FR
                "de" -> DE
                "it" -> IT
                "zh" -> ZH
                "ja" -> JA
                "ko" -> KO
                "ar" -> AR
                "hi" -> HI
                "en" -> EN
                else -> EN
            }
        }
    }
}
