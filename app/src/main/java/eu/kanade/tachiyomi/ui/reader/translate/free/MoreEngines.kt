package eu.kanade.tachiyomi.ui.reader.translate.free

import eu.kanade.tachiyomi.ui.reader.translate.Script
import eu.kanade.tachiyomi.ui.reader.translate.ScriptDetector
import eu.kanade.tachiyomi.ui.reader.translate.TranslationLanguages
import eu.kanade.tachiyomi.ui.reader.translate.flow.EngineLimits
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.put
import okhttp3.FormBody
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.util.UUID

private val AUTO = TranslationLanguages.AUTO

private fun parseJson(body: String): JsonElement = try {
    Json.parseToJsonElement(body)
} catch (e: Exception) {
    throw EngineException("unreadable answer", cause = e)
}

/** Microsoft Edge's built-in page translator: a short-lived token, then a request carrying a list of texts. */
class MicrosoftEngine(client: OkHttpClient) : HttpEngine(client) {
    override val id = FreeEngineIds.MICROSOFT
    override val displayName = "Microsoft Edge"
    override val transport = Transport.NATIVE_LIST
    override val limits = EngineLimits(maxItems = 50, maxChars = 10_000, maxItemChars = 4_000)

    private val tokenLock = Mutex()
    private var token: String? = null
    private var tokenUntil = 0L

    private suspend fun token(force: Boolean): String = tokenLock.withLock {
        val now = System.currentTimeMillis()
        val cached = token
        if (!force && cached != null && now < tokenUntil) return cached
        val fresh = send(
            Request.Builder().url("https://edge.microsoft.com/translate/auth").header("User-Agent", MOBILE_UA).build(),
        ).trim()
        if (fresh.isBlank()) throw EngineException("no token")
        token = fresh
        tokenUntil = now + TOKEN_LIFE_MS
        fresh
    }

    override suspend fun translateList(texts: List<String>, source: String, target: String): List<String> {
        val url = "https://api-edge.cognitive.microsofttranslator.com/translate".toHttpUrl().newBuilder()
            .apply { if (source != AUTO) addQueryParameter("from", code(source)) }
            .addQueryParameter("to", code(target))
            .addQueryParameter("api-version", "3.0")
            .addQueryParameter("includeSentenceLength", "true")
            .build()
        val payload = buildJsonArray { texts.forEach { add(buildJsonObject { put("Text", it) }) } }.toString()
        val body = try {
            call(url, payload, token(false))
        } catch (e: EngineException) {
            // An expired token is answered with 401/403: fetch a new one once.
            if (e.rest) call(url, payload, token(true)) else throw e
        }
        return parse(body, texts.size)
    }

    private suspend fun call(url: okhttp3.HttpUrl, payload: String, token: String) = send(
        Request.Builder().url(url)
            .header("Authorization", "Bearer $token")
            .header("User-Agent", MOBILE_UA)
            .post(payload.toRequestBody("application/json".toMediaType()))
            .build(),
    )

    companion object {
        private const val TOKEN_LIFE_MS = 8 * 60_000L

        fun code(language: String) = when (language) {
            "zh" -> "zh-Hans"
            else -> language
        }

        /** The reply is `[{"translations":[{"text":..,"to":..}]}, ...]`, one element per text, same order. */
        fun parse(body: String, expected: Int): List<String> {
            val root = parseJson(body) as? JsonArray ?: throw EngineException("unexpected answer")
            val out = root.map { element ->
                val first = ((element as? JsonObject)?.get("translations") as? JsonArray)?.firstOrNull() as? JsonObject
                (first?.get("text") as? JsonPrimitive)?.contentOrNull
            }
            if (out.size != expected || out.any { it == null }) {
                throw EngineException("returned ${out.size} results for $expected texts")
            }
            return out.map { it!! }
        }
    }
}

/** Yandex Translate as used by its Android app: an anonymous session id and a list of `text` fields. */
class YandexEngine(client: OkHttpClient) : HttpEngine(client) {
    override val id = FreeEngineIds.YANDEX
    override val displayName = "Yandex"
    override val transport = Transport.NATIVE_LIST
    override val limits = EngineLimits(maxItems = 30, maxChars = 9_000, maxItemChars = 5_000)

    override suspend fun translateList(texts: List<String>, source: String, target: String): List<String> {
        val sessionId = UUID.randomUUID().toString().replace("-", "")
        val url = "https://translate.yandex.net/api/v1/tr.json/translate".toHttpUrl().newBuilder()
            .addQueryParameter("id", "$sessionId-0-0")
            .addQueryParameter("srv", "android")
            .build()
        val form = FormBody.Builder()
            .add("lang", if (source == AUTO) target else "$source-$target")
            .apply { texts.forEach { add("text", it) } }
            .build()
        val body = send(
            Request.Builder().url(url)
                .header("User-Agent", "ru.yandex.translate/24.10.1 (Android 13)")
                .post(form)
                .build(),
        )
        return parse(body, texts.size)
    }

    companion object {
        fun parse(body: String, expected: Int): List<String> {
            val root = parseJson(body) as? JsonObject ?: throw EngineException("unexpected answer")
            val code = (root["code"] as? JsonPrimitive)?.contentOrNull?.toIntOrNull()
            if (code == NOT_OFFERED) throw EngineException("does not offer this language pair", retryable = false, rest = true)
            if (code != null && code != OK) throw EngineException("answered with code $code")
            val out = (root["text"] as? JsonArray)?.map { (it as? JsonPrimitive)?.contentOrNull }
                ?: throw EngineException("unexpected answer")
            if (out.size != expected || out.any { it == null }) {
                throw EngineException("returned ${out.size} results for $expected texts")
            }
            return out.map { it!! }
        }

        private const val OK = 200
        private const val NOT_OFFERED = 501
    }
}

/** DeepL's free one-shot endpoint: a JSON list of texts in, a list of translations out. */
class DeepLFreeEngine(client: OkHttpClient) : HttpEngine(client) {
    override val id = FreeEngineIds.DEEPL
    override val displayName = "DeepL"
    override val transport = Transport.NATIVE_LIST
    override val limits = EngineLimits(maxItems = 40, maxChars = 12_000, maxItemChars = 1_500)

    override fun supports(source: String, target: String) =
        (source == AUTO || source in SUPPORTED) && target in SUPPORTED

    override suspend fun translateList(texts: List<String>, source: String, target: String): List<String> {
        val payload = buildJsonObject {
            put("text", buildJsonArray { texts.forEach { add(JsonPrimitive(it)) } })
            put("target_lang", targetCode(target))
            put("usage_type", "translate")
            put("source_lang", if (source == AUTO) "auto" else source.uppercase())
        }.toString()
        val body = send(
            Request.Builder().url("https://oneshot-free.www.deepl.com/v1/translate")
                .header("User-Agent", MOBILE_UA)
                .header("Accept", "*/*")
                .header("Authorization", "None")
                .post(payload.toRequestBody("application/json".toMediaType()))
                .build(),
        )
        return parse(body, texts.size)
    }

    companion object {
        val SUPPORTED = setOf("en", "ar", "ja", "ko", "zh", "fr", "de", "es", "pt", "it", "ru", "tr", "id")

        fun targetCode(language: String) = when (language) {
            "en" -> "EN-US"
            "pt" -> "PT-BR"
            else -> language.uppercase()
        }

        fun parse(body: String, expected: Int): List<String> {
            val root = parseJson(body) as? JsonObject ?: throw EngineException("unexpected answer")
            val list = root["translations"] as? JsonArray ?: throw EngineException("malformed answer")
            val out = list.map { element ->
                when (element) {
                    is JsonPrimitive -> element.contentOrNull
                    is JsonObject -> (element["text"] as? JsonPrimitive)?.contentOrNull
                    else -> null
                }
            }
            if (out.size != expected || out.any { it == null }) {
                throw EngineException("returned ${out.size} results for $expected texts")
            }
            return out.map { it!! }
        }
    }
}

/** DeepL's public translator page endpoint (the one the website itself talks to), several texts per call. */
class DeepLWebEngine(client: OkHttpClient) : HttpEngine(client) {
    override val id = FreeEngineIds.DEEPL_WEB
    override val displayName = "DeepL Web"
    override val transport = Transport.NATIVE_LIST
    override val limits = EngineLimits(maxItems = 30, maxChars = 5_000, maxItemChars = 1_200)

    private var counter = 1_000_000L + (System.nanoTime() % 90_000L)

    override fun supports(source: String, target: String) =
        (source == AUTO || source in DeepLFreeEngine.SUPPORTED) && target in DeepLFreeEngine.SUPPORTED

    override suspend fun translateList(texts: List<String>, source: String, target: String): List<String> {
        val requestId = synchronized(this) { ++counter * 1_000L + 1L }
        val payload = payload(texts, source, target, requestId)
        val body = send(
            Request.Builder().url("https://www2.deepl.com/jsonrpc?client=chrome-extension,1.28.0&method=LMT_handle_texts")
                .header("User-Agent", MOBILE_UA)
                .header("Accept", "*/*")
                .header("Origin", "https://www.deepl.com")
                .header("Referer", "https://www.deepl.com/")
                .post(payload.toRequestBody("application/json".toMediaType()))
                .build(),
        )
        return parse(body, texts.size)
    }

    companion object {
        /** The site is picky about the spacing of the method key, which depends on the request id. */
        fun payload(texts: List<String>, source: String, target: String, requestId: Long): String {
            val json = buildJsonObject {
                put("jsonrpc", "2.0")
                put("method", "LMT_handle_texts")
                put("id", requestId)
                put(
                    "params",
                    buildJsonObject {
                        put("splitting", "newlines")
                        put(
                            "lang",
                            buildJsonObject {
                                put("source_lang_user_selected", if (source == AUTO) "auto" else source.uppercase())
                                put("target_lang", DeepLFreeEngine.targetCode(target))
                            },
                        )
                        put(
                            "texts",
                            buildJsonArray {
                                texts.forEach { text ->
                                    add(
                                        buildJsonObject {
                                            put("text", text)
                                            put("requestAlternatives", 0)
                                        },
                                    )
                                }
                            },
                        )
                        put("timestamp", System.currentTimeMillis())
                    },
                )
            }.toString()
            val spaced = (requestId + 5) % 29 == 0L || (requestId + 3) % 13 == 0L
            return if (spaced) json.replace("\"method\":\"", "\"method\" : \"") else json
        }

        fun parse(body: String, expected: Int): List<String> {
            val root = parseJson(body) as? JsonObject ?: throw EngineException("unexpected answer")
            (root["error"] as? JsonObject)?.let { throw EngineException("refused: ${it["message"]}") }
            val result = root["result"] as? JsonObject ?: throw EngineException("malformed answer")
            val list = result["texts"] as? JsonArray ?: throw EngineException("malformed answer")
            val out = list.map { ((it as? JsonObject)?.get("text") as? JsonPrimitive)?.contentOrNull }
            if (out.size != expected || out.any { it == null }) {
                throw EngineException("returned ${out.size} results for $expected texts")
            }
            return out.map { it!! }
        }
    }
}

/** Bing's public translator page: reads its page token, then translates one text per request. */
class BingEngine(client: OkHttpClient) : HttpEngine(client) {
    override val id = FreeEngineIds.BING
    override val displayName = "Bing"
    override val transport = Transport.JOINED
    override val limits = EngineLimits(maxItems = 20, maxChars = 950, maxItemChars = 950)

    private class Session(val ig: String, val iid: String, val key: String, val token: String, val until: Long)

    private val lock = Mutex()
    private var session: Session? = null
    private var counter = 0

    private suspend fun session(force: Boolean): Session = lock.withLock {
        val cached = session
        if (!force && cached != null && System.currentTimeMillis() < cached.until) return cached
        val html = send(Request.Builder().url(PAGE).header("User-Agent", MOBILE_UA).build())
        val fresh = parsePage(html) ?: throw EngineException("the page has no token")
        session = fresh
        fresh
    }

    private fun parsePage(html: String): Session? {
        val ig = Regex("""IG:"([A-Za-z0-9]+)"""").find(html)?.groupValues?.get(1) ?: return null
        val params = Regex("""params_AbusePreventionHelper\s*=\s*\[\s*(\d+)\s*,\s*"([^"]+)"\s*,\s*(\d+)""")
            .find(html) ?: return null
        val iid = Regex("""data-iid="([^"]+)"""").find(html)?.groupValues?.get(1) ?: "translator.5028"
        val key = params.groupValues[1]
        val life = params.groupValues[3].toLongOrNull() ?: DEFAULT_LIFE_MS
        return Session(ig, iid, key, params.groupValues[2], System.currentTimeMillis() + life.coerceAtMost(DEFAULT_LIFE_MS))
    }

    override suspend fun translateOne(text: String, source: String, target: String): String {
        val body = try {
            post(session(false), text, source, target)
        } catch (e: EngineException) {
            if (e.rest || e.message?.contains("token") == true) post(session(true), text, source, target) else throw e
        }
        return parse(body)
    }

    private suspend fun post(s: Session, text: String, source: String, target: String): String {
        val url = "https://www.bing.com/ttranslatev3".toHttpUrl().newBuilder()
            .addQueryParameter("isVertical", "1")
            .addQueryParameter("IG", s.ig)
            .addQueryParameter("IID", "${s.iid}.${++counter}")
            .build()
        val form = FormBody.Builder()
            .add("fromLang", if (source == AUTO) "auto-detect" else code(source))
            .add("text", text)
            .add("to", code(target))
            .add("token", s.token)
            .add("key", s.key)
            .build()
        return send(Request.Builder().url(url).header("User-Agent", MOBILE_UA).header("Referer", PAGE).post(form).build())
    }

    companion object {
        private const val PAGE = "https://www.bing.com/translator"
        private const val DEFAULT_LIFE_MS = 10 * 60_000L

        fun code(language: String) = when (language) {
            "zh" -> "zh-Hans"
            else -> language
        }

        fun parse(body: String): String {
            val root = parseJson(body)
            if (root is JsonObject) {
                val status = (root["statusCode"] as? JsonPrimitive)?.contentOrNull
                throw EngineException("refused the request (${status ?: "no status"})", rest = status == "429")
            }
            val first = (root as? JsonArray)?.firstOrNull() as? JsonObject ?: throw EngineException("unexpected answer")
            val translations = first["translations"] as? JsonArray ?: throw EngineException("unexpected answer")
            return ((translations.firstOrNull() as? JsonObject)?.get("text") as? JsonPrimitive)?.contentOrNull
                ?: throw EngineException("no translation in the answer")
        }
    }
}

/** MyMemory's public translation memory: one short text per request, needs the source language. */
class MyMemoryEngine(client: OkHttpClient) : HttpEngine(client) {
    override val id = FreeEngineIds.MYMEMORY
    override val displayName = "MyMemory"
    override val transport = Transport.PER_ITEM
    override val limits = EngineLimits(maxItems = 20, maxChars = 2_000, maxItemChars = 450)

    override suspend fun translateOne(text: String, source: String, target: String): String {
        val from = (if (source == AUTO) guessSource(text) else code(source))
            ?: throw EngineException("needs the source language", retryable = false)
        val url = "https://api.mymemory.translated.net/get".toHttpUrl().newBuilder()
            .addQueryParameter("q", text)
            .addQueryParameter("langpair", "$from|${code(target)}")
            .build()
        return parse(send(Request.Builder().url(url).build()))
    }

    companion object {
        fun code(language: String) = when (language) {
            "zh" -> "zh-CN"
            else -> language
        }

        /** MyMemory cannot detect the language; the script of the text gives a good guess. */
        fun guessSource(text: String): String? = when (ScriptDetector.detect(text)) {
            Script.JAPANESE -> "ja"
            Script.KOREAN -> "ko"
            Script.CHINESE -> "zh-CN"
            Script.LATIN -> "en"
            else -> null
        }

        fun parse(body: String): String {
            val root = parseJson(body) as? JsonObject ?: throw EngineException("unexpected answer")
            val status = (root["responseStatus"] as? JsonPrimitive)?.contentOrNull?.toIntOrNull()
            val text = ((root["responseData"] as? JsonObject)?.get("translatedText") as? JsonPrimitive)?.contentOrNull
            if (text != null && text.startsWith("MYMEMORY WARNING", ignoreCase = true)) {
                throw EngineException("daily quota used up", retryable = false, rest = true)
            }
            if (status != null && status != OK) throw EngineException("answered with status $status")
            return text?.takeIf { it.isNotBlank() } ?: throw EngineException("no translation in the answer")
        }

        private const val OK = 200
    }
}

/** Lingva, an open front end of Google Translate with several public servers; the next one is used on failure. */
class LingvaEngine(client: OkHttpClient) : HttpEngine(client) {
    override val id = FreeEngineIds.LINGVA
    override val displayName = "Lingva"
    override val transport = Transport.PER_ITEM
    override val limits = EngineLimits(maxItems = 20, maxChars = 4_000, maxItemChars = 800)

    private var preferred = 0

    override suspend fun translateOne(text: String, source: String, target: String): String {
        var last: EngineException? = null
        for (step in SERVERS.indices) {
            val server = SERVERS[(preferred + step) % SERVERS.size]
            val url = "https://$server/api/v1".toHttpUrl().newBuilder()
                .addPathSegment(if (source == AUTO) "auto" else source)
                .addPathSegment(target)
                .addPathSegment(text)
                .build()
            try {
                val result = parse(send(Request.Builder().url(url).build()))
                preferred = (preferred + step) % SERVERS.size
                return result
            } catch (e: EngineException) {
                last = e
            }
        }
        throw last ?: EngineException("no server answered")
    }

    companion object {
        val SERVERS = listOf("lingva.ml", "lingva.thedaviddelta.com")

        fun parse(body: String): String {
            val root = parseJson(body) as? JsonObject ?: throw EngineException("unexpected answer")
            (root["error"] as? JsonPrimitive)?.contentOrNull?.let { throw EngineException(it) }
            return (root["translation"] as? JsonPrimitive)?.contentOrNull?.takeIf { it.isNotBlank() }
                ?: throw EngineException("no translation in the answer")
        }
    }
}
