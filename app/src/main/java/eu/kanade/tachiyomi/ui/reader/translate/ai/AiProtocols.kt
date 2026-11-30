package eu.kanade.tachiyomi.ui.reader.translate.ai

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
import java.util.Base64

// KMK -->
class ChatMessage(
    val system: String,
    val user: String,
    /** JPEG bytes of the page, sent only when vision is used. */
    val imageJpeg: ByteArray? = null,
)

class HttpCall(val url: String, val headers: Map<String, String>, val body: String)

class ChatReply(val text: String, val inputTokens: Long, val outputTokens: Long)

/**
 * Pure request building / reply parsing for every supported wire format.
 * No network and no Android classes, so it is covered by plain unit tests.
 */
object AiProtocols {

    private const val ANTHROPIC_VERSION = "2023-06-01"
    private const val MAX_OUTPUT_TOKENS = 4096

    fun buildCall(profile: AiProfile, apiKey: String, message: ChatMessage, useVision: Boolean): HttpCall {
        val kind = profile.providerKind
        val model = if (useVision) profile.effectiveVisionModel else profile.effectiveModel
        val base = profile.effectiveBaseUrl.trimEnd('/')
        val image = message.imageJpeg?.takeIf { useVision }?.let { Base64.getEncoder().encodeToString(it) }
        return when (kind.protocol) {
            AiProtocol.OPENAI -> HttpCall(
                url = if (base.endsWith("/chat/completions")) base else "$base/chat/completions",
                headers = mapOf("Authorization" to "Bearer $apiKey"),
                body = openAiBody(model, message, image),
            )
            AiProtocol.GEMINI -> HttpCall(
                url = if (base.contains(":generateContent")) base else "$base/models/$model:generateContent",
                headers = mapOf("x-goog-api-key" to apiKey),
                body = geminiBody(message, image),
            )
            AiProtocol.CLAUDE -> HttpCall(
                url = if (base.endsWith("/v1/messages")) base else "$base/v1/messages",
                headers = mapOf("x-api-key" to apiKey, "anthropic-version" to ANTHROPIC_VERSION),
                body = claudeBody(model, message, image),
            )
        }
    }

    private fun openAiBody(model: String, message: ChatMessage, image: String?): String = buildJsonObject {
        put("model", model)
        put("temperature", 0.2)
        putJsonArray("messages") {
            add(
                buildJsonObject {
                    put("role", "system")
                    put("content", message.system)
                },
            )
            add(
                buildJsonObject {
                    put("role", "user")
                    if (image == null) {
                        put("content", message.user)
                    } else {
                        putJsonArray("content") {
                            add(
                                buildJsonObject {
                                    put("type", "text")
                                    put("text", message.user)
                                },
                            )
                            add(
                                buildJsonObject {
                                    put("type", "image_url")
                                    putJsonObject("image_url") { put("url", "data:image/jpeg;base64,$image") }
                                },
                            )
                        }
                    }
                },
            )
        }
    }.toString()

    private fun geminiBody(message: ChatMessage, image: String?): String = buildJsonObject {
        putJsonObject("systemInstruction") {
            putJsonArray("parts") { add(buildJsonObject { put("text", message.system) }) }
        }
        putJsonArray("contents") {
            add(
                buildJsonObject {
                    put("role", "user")
                    putJsonArray("parts") {
                        add(buildJsonObject { put("text", message.user) })
                        if (image != null) {
                            add(
                                buildJsonObject {
                                    putJsonObject("inline_data") {
                                        put("mime_type", "image/jpeg")
                                        put("data", image)
                                    }
                                },
                            )
                        }
                    }
                },
            )
        }
        putJsonObject("generationConfig") {
            put("temperature", 0.2)
            put("responseMimeType", "application/json")
        }
    }.toString()

    private fun claudeBody(model: String, message: ChatMessage, image: String?): String = buildJsonObject {
        put("model", model)
        put("max_tokens", MAX_OUTPUT_TOKENS)
        put("temperature", 0.2)
        put("system", message.system)
        putJsonArray("messages") {
            add(
                buildJsonObject {
                    put("role", "user")
                    putJsonArray("content") {
                        if (image != null) {
                            add(
                                buildJsonObject {
                                    put("type", "image")
                                    putJsonObject("source") {
                                        put("type", "base64")
                                        put("media_type", "image/jpeg")
                                        put("data", image)
                                    }
                                },
                            )
                        }
                        add(
                            buildJsonObject {
                                put("type", "text")
                                put("text", message.user)
                            },
                        )
                    }
                },
            )
        }
    }.toString()

    fun parseReply(protocol: AiProtocol, body: String): ChatReply {
        val root = try {
            Json.parseToJsonElement(body).jsonObject
        } catch (e: Exception) {
            throw AiException(AiException.Type.BAD_REPLY, "The provider reply is not valid JSON", cause = e)
        }
        val embeddedError = root["error"] as? JsonObject
        if (embeddedError != null) {
            val embeddedCode = (embeddedError["code"] as? JsonPrimitive)?.contentOrNull?.toIntOrNull() ?: 500
            throw errorFor(embeddedCode, body, null)
        }
        return when (protocol) {
            AiProtocol.OPENAI -> {
                val text = root["choices"]?.jsonArray?.firstOrNull()?.jsonObject
                    ?.get("message")?.jsonObject?.get("content")?.let(::contentText)
                val usage = root["usage"] as? JsonObject
                ChatReply(
                    text ?: throw noText(),
                    usage.long("prompt_tokens"),
                    usage.long("completion_tokens"),
                )
            }
            AiProtocol.GEMINI -> {
                val text = root["candidates"]?.jsonArray?.firstOrNull()?.jsonObject
                    ?.get("content")?.jsonObject?.get("parts")?.jsonArray
                    ?.mapNotNull { it.jsonObject["text"]?.jsonPrimitive?.contentOrNull }
                    ?.joinToString("")?.takeIf { it.isNotEmpty() }
                val usage = root["usageMetadata"] as? JsonObject
                ChatReply(
                    text ?: throw noText(),
                    usage.long("promptTokenCount"),
                    usage.long("candidatesTokenCount"),
                )
            }
            AiProtocol.CLAUDE -> {
                val text = root["content"]?.jsonArray
                    ?.mapNotNull { it.jsonObject["text"]?.jsonPrimitive?.contentOrNull }
                    ?.joinToString("")?.takeIf { it.isNotEmpty() }
                val usage = root["usage"] as? JsonObject
                ChatReply(
                    text ?: throw noText(),
                    usage.long("input_tokens"),
                    usage.long("output_tokens"),
                )
            }
        }
    }

    private fun noText() = AiException(AiException.Type.BAD_REPLY, "The provider returned no text")

    /** OpenAI style `content` is a string, or a list of parts with `text`. */
    private fun contentText(element: kotlinx.serialization.json.JsonElement): String? = when (element) {
        is JsonPrimitive -> element.contentOrNull
        else -> element.jsonArray.mapNotNull { it.jsonObject["text"]?.jsonPrimitive?.contentOrNull }
            .joinToString("").takeIf { it.isNotEmpty() }
    }

    private fun JsonObject?.long(name: String): Long = this?.get(name)?.jsonPrimitive?.longOrNull ?: 0L

    /**
     * Converts provider errors without labelling every non-success response as an expired key.
     * Preserve the provider's explanation so model, billing, permission and routing problems remain
     * distinguishable in the UI.
     */
    fun errorFor(code: Int, body: String, retryAfter: Long?): AiException {
        val root = runCatching { Json.parseToJsonElement(body) as? JsonObject }.getOrNull()
        val error = root?.get("error") as? JsonObject
        val metadata = error?.get("metadata") as? JsonObject
        val detail = (error?.get("message") as? JsonPrimitive)?.contentOrNull
            ?: (root?.get("message") as? JsonPrimitive)?.contentOrNull
            ?: body.trim().takeIf { it.isNotBlank() && !it.startsWith("{") }
        val errorType = (metadata?.get("error_type") as? JsonPrimitive)?.contentOrNull
            ?: (error?.get("type") as? JsonPrimitive)?.contentOrNull
        val providerCode = (metadata?.get("provider_code") as? JsonPrimitive)?.contentOrNull
        val metadataReason = (metadata?.get("reason") as? JsonPrimitive)?.contentOrNull
        val providerStatus = (error?.get("status") as? JsonPrimitive)?.contentOrNull
        val looksLikeInvalidGoogleKey = code == 400 && (
            providerStatus == "UNAUTHENTICATED" ||
                detail?.contains("API key not valid", ignoreCase = true) == true ||
                detail?.contains("invalid API key", ignoreCase = true) == true ||
                metadataReason == "API_KEY_INVALID"
            )
        val suffix = buildList {
            detail?.take(400)?.let { add(it) }
            errorType?.takeIf { it.isNotBlank() }?.let { add("type=$it") }
            providerCode?.takeIf { it.isNotBlank() }?.let { add("provider_code=$it") }
            providerStatus?.takeIf { it.isNotBlank() }?.let { add("status=$it") }
        }.joinToString(" · ").take(600).let { if (it.isBlank()) "" else ": $it" }

        val type = when {
            looksLikeInvalidGoogleKey -> AiException.Type.AUTH
            else -> {
                when (code) {
                    400, 422, 413 -> AiException.Type.INVALID_REQUEST
                    401 -> AiException.Type.AUTH
                    402 -> AiException.Type.PAYMENT
                    403 -> AiException.Type.PERMISSION
                    404 -> AiException.Type.NOT_FOUND
                    408, 504, 524 -> AiException.Type.TIMEOUT
                    429 -> AiException.Type.RATE_LIMIT
                    502, 503, 529 -> AiException.Type.UNAVAILABLE
                    in 500..599 -> AiException.Type.SERVER
                    else -> AiException.Type.OTHER
                }
            }
        }
        val message = if (looksLikeInvalidGoogleKey) {
            "Google Gemini rejected this API key; check that the key is active and its API restrictions allow Generative Language API (HTTP 400)$suffix"
        } else {
            when (code) {
                400, 422 -> "Invalid request or unsupported model parameters (HTTP $code)$suffix"
                401 -> "API authentication failed: key missing, invalid, disabled or revoked (HTTP 401)$suffix"
                402 -> if (metadataReason == "in_flight_budget_exhausted") {
                    "OpenRouter has too many paid requests in progress; wait and retry (HTTP 402)$suffix"
                } else {
                    "Insufficient credits or API key spending limit (HTTP 402)$suffix"
                }
                403 -> "Access denied: permissions, model access or safety rules (HTTP 403)$suffix"
                404 -> "Model, endpoint or route not found (HTTP 404)$suffix"
                408, 504, 524 -> "The provider request timed out (HTTP $code)$suffix"
                413 -> "The request or image is too large (HTTP 413)$suffix"
                429 -> "Rate limit reached; wait before retrying (HTTP 429)$suffix"
                502 -> "The selected model provider failed or returned an invalid response (HTTP 502)$suffix"
                503 -> "No available provider can serve this model right now (HTTP 503)$suffix"
                529 -> "The model provider is overloaded (HTTP 529)$suffix"
                in 500..599 -> "Provider server error (HTTP $code)$suffix"
                else -> "Provider request failed (HTTP $code)$suffix"
            }
        }
        return AiException(type, message, retryAfter)
    }
}
