package eu.kanade.tachiyomi.ui.reader.translate

import eu.kanade.tachiyomi.network.await
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.contentOrNull
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.IOException

/**
 * No-key public web translation engines. Google and MyMemory accept grouped text;
 * the segment markers are checked before results are mapped back to OCR blocks.
 */
class GoogleWebTranslator(private val client: OkHttpClient) {

    suspend fun translate(texts: List<String>, source: String, target: String): List<String> = translateGoogle(texts, source, target)

    suspend fun translateMyMemory(texts: List<String>, source: String, target: String): List<String> {
        val result = arrayOfNulls<String>(texts.size)
        val groups = mutableListOf<List<Int>>()
        var current = mutableListOf<Int>()
        var length = 0
        texts.indices.forEach { index ->
            val size = texts[index].length + 24
            if (current.isNotEmpty() && length + size > MYMEMORY_MAX_QUERY_CHARS) {
                groups += current
                current = mutableListOf()
                length = 0
            }
            current += index
            length += size
        }
        if (current.isNotEmpty()) groups += current

        val limiter = Semaphore(MYMEMORY_PARALLEL)
        coroutineScope {
            groups.map { indexes ->
                async {
                    val groupTexts = indexes.map { texts[it] }
                    val translated = limiter.withPermit {
                        if (groupTexts.all { it.isBlank() }) groupTexts
                        else translateMyMemoryGroup(groupTexts, source, target)
                    }
                    indexes.forEachIndexed { i, originalIndex -> result[originalIndex] = translated[i] }
                }
            }.awaitAll()
        }
        return result.mapIndexed { index, value -> value ?: texts[index] }
    }

    private suspend fun translateGoogle(texts: List<String>, source: String, target: String): List<String> {
        if (texts.isEmpty()) return emptyList()
        val groups = mutableListOf<List<Int>>()
        var current = mutableListOf<Int>()
        var length = 0
        texts.indices.forEach { index ->
            val size = texts[index].length + 32
            if (current.isNotEmpty() && length + size > GOOGLE_MAX_QUERY_CHARS) {
                groups += current
                current = mutableListOf()
                length = 0
            }
            current += index
            length += size
        }
        if (current.isNotEmpty()) groups += current

        val output = arrayOfNulls<String>(texts.size)
        groups.forEach { indexes ->
            val values = indexes.map { texts[it] }
            val translated = if (values.size == 1 || values.all { it.isBlank() }) {
                values.map { if (it.isBlank()) it else translateOne(it, source, target) }
            } else {
                translateGrouped(values, source, target) ?: translateIndividually(values, source, target)
            }
            indexes.forEachIndexed { i, original -> output[original] = translated[i] }
        }
        return output.mapIndexed { index, value -> value ?: texts[index] }
    }

    private suspend fun translateGrouped(texts: List<String>, source: String, target: String): List<String>? {
        val markers = texts.indices.map { "ZXQKOMIKKU${it}QXZ" }
        val payload = texts.indices.joinToString("\n") { "${texts[it]}\n${markers[it]}" }
        val translated = translateOne(payload, source, target)
        val parts = ArrayList<String>(texts.size)
        var remainder = translated
        markers.forEach { marker ->
            val markerIndex = remainder.indexOf(marker)
            if (markerIndex < 0) return null
            parts += remainder.substring(0, markerIndex).trim()
            remainder = remainder.substring(markerIndex + marker.length).trimStart()
        }
        return parts.takeIf { it.size == texts.size }
    }

    private suspend fun translateIndividually(texts: List<String>, source: String, target: String): List<String> = coroutineScope {
        val limiter = Semaphore(MAX_PARALLEL)
        texts.map { text ->
            async { if (text.isBlank()) text else limiter.withPermit { translateOne(text, source, target) } }
        }.awaitAll()
    }

    private suspend fun translateMyMemoryGroup(texts: List<String>, source: String, target: String): List<String> {
        if (texts.size == 1) return listOf(translateMyMemoryOne(texts.single(), source, target))
        val markers = texts.indices.map { "ZXQKOMIKKU${it}QXZ" }
        val payload = texts.indices.joinToString("\n") { "${texts[it]}\n${markers[it]}" }
        return try {
            val translated = translateMyMemoryOne(payload, source, target)
            val parts = ArrayList<String>(texts.size)
            var remainder = translated
            markers.forEach { marker ->
                val markerIndex = remainder.indexOf(marker)
                if (markerIndex < 0) throw MarkerLostException()
                parts += remainder.substring(0, markerIndex).trim()
                remainder = remainder.substring(markerIndex + marker.length).trimStart()
            }
            parts
        } catch (_: MarkerLostException) {
            coroutineScope {
                val limiter = Semaphore(MYMEMORY_PARALLEL)
                texts.map { text ->
                    async { if (text.isBlank()) text else limiter.withPermit { translateMyMemoryOne(text, source, target) } }
                }.awaitAll()
            }
        }
    }

    private class MarkerLostException : Exception()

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

    private suspend fun translateMyMemoryOne(text: String, source: String, target: String): String {
        if (text.length > MYMEMORY_MAX_QUERY_CHARS) {
            throw PageTranslationException("MyMemory free requests are limited to about 500 characters per query")
        }
        val url = "https://api.mymemory.translated.net/get".toHttpUrl().newBuilder()
            .addQueryParameter("q", text)
            .addQueryParameter("langpair", "${code(source)}|${code(target)}")
            .build()
        val response = try {
            client.newCall(Request.Builder().url(url).header("User-Agent", "Komikku-Reader/1.0").build()).await()
        } catch (e: IOException) {
            throw PageTranslationException("Could not reach MyMemory. Check the connection", e)
        }
        response.use {
            val body = it.body.string()
            if (!it.isSuccessful) throw PageTranslationException("MyMemory error (HTTP ${it.code})")
            val root = runCatching { Json.parseToJsonElement(body).jsonObject }.getOrNull()
                ?: throw PageTranslationException("MyMemory sent an unreadable answer")
            val status = root["responseStatus"]?.jsonPrimitive?.contentOrNull
            if (status != null && status != "200") {
                val detail = root["responseDetails"]?.jsonPrimitive?.contentOrNull
                throw PageTranslationException(detail ?: "MyMemory free quota or service limit reached")
            }
            return root["responseData"]?.jsonObject?.get("translatedText")?.jsonPrimitive?.contentOrNull
                ?.takeIf { it.isNotBlank() }
                ?: throw PageTranslationException("MyMemory returned no translated text")
        }
    }

    companion object {
        private const val MAX_PARALLEL = 3
        private const val MYMEMORY_PARALLEL = 2
        private const val TOO_MANY = 429
        private const val GOOGLE_MAX_QUERY_CHARS = 3500
        private const val MYMEMORY_MAX_QUERY_CHARS = 450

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
