package com.aura.live.live

/**
 * Model + language catalog. The app defaults to Gemini 3.8 Live, but the
 * picker makes it trivial to try a newer Live model without code changes.
 */
object LiveConfig {

    const val DEFAULT_MODEL = "gemini-3.8-live"

    data class ModelOption(
        val id: String,
        val name: String,
        val detail: String
    )

    val models = listOf(
        ModelOption(
            "gemini-3.8-live",
            "Gemini 3.8 Live",
            "Low-latency native audio · recommended"
        ),
        ModelOption(
            "gemini-4-live",
            "Gemini 4 Live",
            "Newest Live model · unified endpoint"
        ),
        ModelOption(
            "gemini-3.1-flash-live-preview",
            "Gemini 3.1 Flash Live",
            "Preview · fast and lightweight"
        ),
        ModelOption(
            "gemini-2.5-flash-native-audio-preview-12-2025",
            "Gemini 2.5 Flash Live",
            "Native audio preview"
        )
    )

    fun modelName(id: String): String =
        models.firstOrNull { it.id == id }?.name ?: id

    data class LanguageOption(
        val label: String,
        val code: String
    )

    val languages = listOf(
        LanguageOption("Auto-detect", ""),
        LanguageOption("English (US)", "en-US"),
        LanguageOption("English (UK)", "en-GB"),
        LanguageOption("English (India)", "en-IN"),
        LanguageOption("Bengali", "bn-IN"),
        LanguageOption("Hindi", "hi-IN"),
        LanguageOption("Arabic", "ar-SA"),
        LanguageOption("Spanish", "es-ES"),
        LanguageOption("French", "fr-FR"),
        LanguageOption("German", "de-DE"),
        LanguageOption("Portuguese (Brazil)", "pt-BR"),
        LanguageOption("Italian", "it-IT"),
        LanguageOption("Japanese", "ja-JP"),
        LanguageOption("Korean", "ko-KR"),
        LanguageOption("Chinese (Simplified)", "zh-CN"),
        LanguageOption("Turkish", "tr-TR"),
        LanguageOption("Russian", "ru-RU"),
        LanguageOption("Bahasa Indonesia", "id-ID"),
        LanguageOption("Thai", "th-TH"),
        LanguageOption("Vietnamese", "vi-VN")
    )

    fun languageLabel(code: String): String =
        languages.firstOrNull { it.code == code }?.label ?: "Auto-detect"
}
