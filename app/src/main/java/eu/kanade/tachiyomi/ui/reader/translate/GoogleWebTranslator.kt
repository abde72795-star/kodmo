package eu.kanade.tachiyomi.ui.reader.translate

import eu.kanade.tachiyomi.network.await
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.IOException

/**
 * Free online translation through Google's public web translate endpoint. It needs no key, does not use
 * the page image, and has no style instructions: it is the plain "online" engine next to the AI model.
 */
class GoogleWebTranslator(private val client: OkHttpClient) {

    suspend fun translate(texts: List<String>, source: String, target: String): List<String> = coroutineScope {
        val limiter = Semaphore(MAX_PARALLEL)
        texts.map { text ->
            async {
                if (text.isBlank()) return@async text
                limiter.withPermit { translateOne(text, source, target) }
            }
        }.awaitAll()
    }

    private suspend fun translateOne(text: String, source: String, target: String): String {
        val request = Request.Builder().url(buildUrl(text, source, target)).build()
        val response = try {
            client.newCall(request).await()
        } catch (e: IOException) {
            throw PageTranslationException("Could not reach Google Translate. Check the connection", e)
        }
        response.use {
            val body = it.body.string()
            when {
                it.code == TOO_MANY -> throw PageTranslationException("Google is limiting requests. Try again later")
                !it.isSuccessful -> throw PageTranslationException("Google Translate error (HTTP ${it.code})")
            }
            return parse(body, text)
        }
    }

    companion object {
        private const val MAX_PARALLEL = 3
        private const val TOO_MANY = 429

        /** Our language codes to Google's. */
        fun code(language: String): String = when (language) {
            TranslationLanguages.AUTO -> "auto"
            "zh" -> "zh-CN"
            else -> language
        }

        fun buildUrl(text: String, source: String, target: String) = "https://translate.googleapis.com/translate_a/single"
            .toHttpUrl()
            .newBuilder()
            .addQueryParameter("client", "gtx")
            .addQueryParameter("sl", code(source))
            .addQueryParameter("tl", code(target))
            .addQueryParameter("dt", "t")
            .addQueryParameter("q", text)
            .build()

        /** The reply is `[[[translated, original, ...], ...], ...]`; the translated parts are joined. */
        fun parse(body: String, original: String): String {
            val root = try {
                Json.parseToJsonElement(body).jsonArray
            } catch (e: Exception) {
                throw PageTranslationException("Google Translate sent an unreadable answer", e)
            }
            val parts = root.firstOrNull() as? JsonArray
                ?: throw PageTranslationException("Google Translate sent an unexpected answer")
            val joined = parts.mapNotNull { part ->
                ((part as? JsonArray)?.firstOrNull() as? JsonPrimitive)?.takeIf { it.isString }?.content
            }.joinToString("")
            return joined.ifBlank { original }
        }
    }
}
