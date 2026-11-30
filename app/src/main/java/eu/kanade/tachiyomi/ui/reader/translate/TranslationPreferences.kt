package eu.kanade.tachiyomi.ui.reader.translate

import kotlinx.coroutines.FlowPreview
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.debounce
import tachiyomi.core.common.preference.Preference
import tachiyomi.core.common.preference.PreferenceStore

/**
 * Settings of the page translation feature (what and how to translate).
 * Provider profiles and API keys live in [eu.kanade.tachiyomi.ui.reader.translate.ai.AiProfileStore],
 * fonts and text appearance in [TextStylePreferences].
 */
class TranslationPreferences(
    private val preferenceStore: PreferenceStore,
) {
    fun enabled() = preferenceStore.getBoolean("pref_page_translation_enabled", false)

    /** Language code of the text in the page, or [TranslationLanguages.AUTO]. */
    fun sourceLanguage() = preferenceStore.getString("pref_page_translation_source", TranslationLanguages.AUTO)

    /** One of [TranslationEngine.id]: the AI model of the user, or the free online engine. */
    fun engine() = preferenceStore.getString("pref_page_translation_engine", TranslationEngine.AI.id)

    /** OCR engine: automatic language-aware selection, PaddleOCR, or Google ML Kit. */
    fun ocrEngine() = preferenceStore.getString("pref_page_translation_ocr_engine", OcrEngineMode.AUTO.id)

    fun targetLanguage() = preferenceStore.getString("pref_page_translation_target", "en")

    /** One of [StyleTemplate.id]. */
    fun styleTemplate() = preferenceStore.getString("pref_page_translation_style", StyleTemplate.NATURAL.id)

    /** Free text instructions written by the user, sent with every request. */
    fun customStyle() = preferenceStore.getString("pref_page_translation_custom_style", "")

    fun translateDialogue() = preferenceStore.getBoolean("pref_page_translation_dialogue", true)

    fun translateNarration() = preferenceStore.getBoolean("pref_page_translation_narration", true)

    fun translateSfx() = preferenceStore.getBoolean("pref_page_translation_sfx", true)

    /** Sends the page image to a vision capable model as context. Separate from plain text translation. */
    fun visionEnabled() = preferenceStore.getBoolean("pref_page_translation_vision", false)

    fun cacheMaxMb() = preferenceStore.getInt("pref_page_translation_cache_mb", 256)

    /** Number of OCR blocks sent together to the translation provider. */
    fun batchSize() = preferenceStore.getInt("pref_page_translation_batch_size", 20)

    /** Delay between consecutive translation batches, independent from batch size. */
    fun translationSpeed() = preferenceStore.getInt("pref_page_translation_speed", 1)
    /** Pretranslate downloaded chapter pages in the background so they are ready offline. */
    fun pretranslateDownloads() = preferenceStore.getBoolean("pref_page_translation_pretranslate_downloads", false)

    /** Bumped by "translate again" so that cached results are skipped. */
    fun epoch() = preferenceStore.getInt(Preference.appStateKey("page_translation_epoch"), 0)

    // Floating window
    fun popupEnabled() = preferenceStore.getBoolean("pref_page_translation_popup", true)

    fun popupCollapsed() = preferenceStore.getBoolean(Preference.appStateKey("page_translation_popup_collapsed"), true)

    /** Icon position as a fraction (0..1) of the reader width / height. */
    fun popupIconX() = preferenceStore.getFloat(Preference.appStateKey("page_translation_popup_x"), 0.85f)

    fun popupIconY() = preferenceStore.getFloat(Preference.appStateKey("page_translation_popup_y"), 0.75f)

    fun requestRetranslate() {
        val epoch = epoch()
        epoch.set(epoch.get() + 1)
    }

    /** Emits whenever a setting that changes the translated page changes, so open pages can reload. */
    @OptIn(FlowPreview::class)
    fun reloadSignal(extra: Flow<Any>): Flow<List<Any>> = combine<Any, List<Any>>(
        enabled().changes(),
        sourceLanguage().changes(),
        targetLanguage().changes(),
        engine().changes(),
        ocrEngine().changes(),
        batchSize().changes(),
        visionEnabled().changes(),
        translateDialogue().changes(),
        translateNarration().changes(),
        translateSfx().changes(),
        styleTemplate().changes(),
        customStyle().changes(),
        epoch().changes(),
        extra,
    ) { values -> values.toList() }.debounce(RELOAD_DEBOUNCE_MS)

    private companion object {
        const val RELOAD_DEBOUNCE_MS = 400L
    }
}

enum class StyleTemplate(val id: String, val instruction: String) {
    PROFESSIONAL("professional", "Use a polished, professional register and keep terminology consistent."),
    NATURAL("natural", "Use natural, colloquial everyday speech, the way people really talk."),
    LITERAL("literal", "Translate as literally as possible while staying grammatical; do not paraphrase."),
    NOVEL("novel", "Use a literary, novel-like tone with fluid, descriptive narration."),
    MANHWA("manhwa", "Use a comic (manhwa) style: short, punchy lines that fit speech balloons and keep the emotion."),
    YOUTH("youth", "Use youthful, casual language and slang suited to young readers."),
    CUSTOM("custom", ""),
    ;

    companion object {
        fun fromId(id: String) = entries.firstOrNull { it.id == id } ?: NATURAL
    }
}

enum class TextColorMode(val id: String) {
    AUTO("auto"),
    BLACK("black"),
    WHITE("white"),
    CUSTOM("custom"),
    ;

    companion object {
        fun fromId(id: String) = entries.firstOrNull { it.id == id } ?: AUTO
    }
}

enum class TranslationEngine(val id: String) {
    AI("ai"),
    ONLINE("online"),
    MYMEMORY("mymemory"),
    YANDEX("yandex"),
    REVERSO("reverso"),
    MICROSOFT("microsoft"),
    DEEPL_WEB("deepl-web"),
}

enum class OcrEngineMode(val id: String) {
    AUTO("auto"),
    PADDLE("paddle"),
    MLKIT("mlkit"),
    ;

    companion object {
        fun fromId(id: String) = entries.firstOrNull { it.id == id } ?: AUTO
    }
}

object TranslationLanguages {
    const val AUTO = "auto"

    /** code to English name; the name is also used inside LLM prompts. */
    val all: List<Pair<String, String>> = listOf(
        "en" to "English",
        "ar" to "Arabic",
        "ja" to "Japanese",
        "ko" to "Korean",
        "zh" to "Chinese",
        "fr" to "French",
        "de" to "German",
        "es" to "Spanish",
        "pt" to "Portuguese",
        "it" to "Italian",
        "ru" to "Russian",
        "tr" to "Turkish",
        "id" to "Indonesian",
        "vi" to "Vietnamese",
        "th" to "Thai",
        "hi" to "Hindi",
    )

    fun nameOf(code: String): String = all.firstOrNull { it.first == code }?.second ?: code
}
