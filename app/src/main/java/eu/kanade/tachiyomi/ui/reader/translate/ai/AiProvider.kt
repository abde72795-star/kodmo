package eu.kanade.tachiyomi.ui.reader.translate.ai

import kotlinx.serialization.Serializable

// KMK -->
/** Wire format a provider speaks. Most providers expose the OpenAI chat completions API. */
enum class AiProtocol { OPENAI, GEMINI, CLAUDE }

enum class AiProviderKind(
    val id: String,
    val label: String,
    val protocol: AiProtocol,
    val defaultBaseUrl: String,
    val defaultModel: String,
    /** Model used when the page image is sent too; blank means the provider has no known vision model. */
    val defaultVisionModel: String,
) {
    DEEPSEEK("deepseek", "DeepSeek", AiProtocol.OPENAI, "https://api.deepseek.com", "deepseek-chat", ""),
    OPENAI("openai", "OpenAI", AiProtocol.OPENAI, "https://api.openai.com/v1", "gpt-4o-mini", "gpt-4o-mini"),
    GEMINI(
        "gemini",
        "Google Gemini",
        AiProtocol.GEMINI,
        "https://generativelanguage.googleapis.com/v1beta",
        "gemini-3.8-flash",
        "gemini-3.8-flash",
    ),
    CLAUDE(
        "claude",
        "Anthropic Claude",
        AiProtocol.CLAUDE,
        "https://api.anthropic.com",
        "claude-3-5-haiku-latest",
        "claude-3-5-haiku-latest",
    ),
    OPENROUTER(
        "openrouter",
        "OpenRouter",
        AiProtocol.OPENAI,
        "https://openrouter.ai/api/v1",
        "google/gemma-4-31b-it:free",
        "google/gemma-4-31b-it:free",
    ),
    GROQ(
        "groq",
        "Groq",
        AiProtocol.OPENAI,
        "https://api.groq.com/openai/v1",
        "llama-3.3-70b-versatile",
        "meta-llama/llama-4-scout-17b-16e-instruct",
    ),
    MISTRAL(
        "mistral",
        "Mistral",
        AiProtocol.OPENAI,
        "https://api.mistral.ai/v1",
        "mistral-small-latest",
        "pixtral-12b-2409",
    ),
    CUSTOM("custom", "Custom (OpenAI-compatible)", AiProtocol.OPENAI, "", "", ""),
    ;

    companion object {
        fun fromId(id: String) = entries.firstOrNull { it.id == id } ?: CUSTOM
    }
}

/**
 * One saved provider configuration. The API key is NOT part of this class: it lives in [KeyVault].
 * Prices are optional and only used to estimate the cost shown to the user.
 */
@Serializable
data class AiProfile(
    val id: String,
    val name: String,
    val kind: String = AiProviderKind.OPENAI.id,
    val baseUrl: String = "",
    val model: String = "",
    val visionModel: String = "",
    /** Extra instructions appended to the system prompt of this profile only. */
    val systemPrompt: String = "",
    val priceInPerMillion: Double? = null,
    val priceOutPerMillion: Double? = null,
) {
    val providerKind: AiProviderKind get() = AiProviderKind.fromId(kind)

    val effectiveBaseUrl: String get() = baseUrl.ifBlank { providerKind.defaultBaseUrl }.trim()

    val effectiveModel: String get() = model.ifBlank { providerKind.defaultModel }.trim()

    /** Blank follows the chosen model for providers that can read images, so a retired default is never used. */
    val effectiveVisionModel: String
        get() = visionModel.ifBlank {
            if (providerKind.defaultVisionModel.isNotBlank()) effectiveModel else ""
        }.trim()

    val supportsVision: Boolean get() = effectiveVisionModel.isNotBlank()
}

/** Raised with a message that can be shown to the user. */
class AiException(
    val type: Type,
    message: String,
    val retryAfterSeconds: Long? = null,
    cause: Throwable? = null,
) : Exception(message, cause) {

    enum class Type { CONFIG, AUTH, PAYMENT, PERMISSION, NOT_FOUND, INVALID_REQUEST, TIMEOUT, RATE_LIMIT, UNAVAILABLE, SERVER, NETWORK, BAD_REPLY, OTHER }

    /** Whether trying the fallback profile can help. */
    val fallbackHelps: Boolean get() = type !in setOf(Type.CONFIG, Type.BAD_REPLY, Type.AUTH, Type.PERMISSION)
}
// KMK <--
