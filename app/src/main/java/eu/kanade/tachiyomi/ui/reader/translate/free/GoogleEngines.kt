package eu.kanade.tachiyomi.ui.reader.translate.free

import eu.kanade.tachiyomi.ui.reader.translate.GoogleWebTranslator
import eu.kanade.tachiyomi.ui.reader.translate.flow.EngineLimits
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonPrimitive
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request

/** Google's public web endpoint, one text per request; several texts travel packed with numbered markers. */
class GoogleEngine(client: OkHttpClient) : HttpEngine(client) {
    override val id = FreeEngineIds.GOOGLE
    override val displayName = "Google"
    override val transport = Transport.JOINED
    override val limits = EngineLimits(maxItems = 30, maxChars = 1_800, maxItemChars = 1_800)

    override suspend fun translateOne(text: String, source: String, target: String): String {
        val body = send(Request.Builder().url(GoogleWebTranslator.buildUrl(text, source, target)).build())
        return try {
            GoogleWebTranslator.parse(body, text)
        } catch (e: Exception) {
            throw EngineException("unreadable answer", cause = e)
        }
    }
}

/** Google's page translation endpoint that accepts many texts in one request and answers with a list. */
class GoogleBatchEngine(client: OkHttpClient) : HttpEngine(client) {
    override val id = FreeEngineIds.GOOGLE_BATCH
    override val displayName = "Google (batch)"
    override val transport = Transport.NATIVE_LIST
    override val limits = EngineLimits(maxItems = 25, maxChars = 6_000, maxItemChars = 2_000)

    override suspend fun translateList(texts: List<String>, source: String, target: String): List<String> {
        val out = ArrayList<String>(texts.size)
        // The texts travel in the address, so they are cut into requests of a safe encoded length.
        for (group in groupByEncodedLength(texts)) {
            val url = buildUrl(group, source, target)
            out.addAll(parse(send(Request.Builder().url(url).build()), group))
        }
        return out
    }

    companion object {
        private const val MAX_ENCODED = 6_500

        fun buildUrl(texts: List<String>, source: String, target: String) = "https://translate.googleapis.com/translate_a/t"
            .toHttpUrl()
            .newBuilder()
            .addQueryParameter("client", "dict-chrome-ex")
            .addQueryParameter("sl", GoogleWebTranslator.code(source))
            .addQueryParameter("tl", GoogleWebTranslator.code(target))
            .addQueryParameter("dt", "t")
            .apply { texts.forEach { addQueryParameter("q", it) } }
            .build()

        fun groupByEncodedLength(texts: List<String>): List<List<String>> {
            val groups = ArrayList<List<String>>()
            var current = ArrayList<String>()
            var size = 0
            for (text in texts) {
                val cost = java.net.URLEncoder.encode(text, "UTF-8").length + 3
                if (current.isNotEmpty() && size + cost > MAX_ENCODED) {
                    groups.add(current)
                    current = ArrayList()
                    size = 0
                }
                current.add(text)
                size += cost
            }
            if (current.isNotEmpty()) groups.add(current)
            return groups
        }

        /**
         * With a known source language the reply is a list of strings, with automatic detection each element
         * is `[translation, detected language]`; with one text it may also be the flat `[translation, language]`.
         */
        fun parse(body: String, texts: List<String>): List<String> {
            val root = try {
                Json.parseToJsonElement(body) as? JsonArray
            } catch (e: Exception) {
                null
            } ?: throw EngineException("unreadable answer")
            val items = root.map { element ->
                when (element) {
                    is JsonPrimitive -> element.takeIf { it.isString }?.content
                    is JsonArray -> (element.firstOrNull() as? JsonPrimitive)?.takeIf { it.isString }?.content
                    else -> null
                }
            }
            if (items.size == texts.size && items.all { it != null }) return items.map { it!! }
            if (texts.size == 1 && items.firstOrNull() != null) return listOf(items.first()!!)
            throw EngineException("returned ${items.size} results for ${texts.size} texts")
        }
    }
}
