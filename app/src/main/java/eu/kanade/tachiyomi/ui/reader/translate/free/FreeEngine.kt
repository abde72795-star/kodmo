package eu.kanade.tachiyomi.ui.reader.translate.free

import eu.kanade.tachiyomi.ui.reader.translate.flow.EngineLimits

/** How an engine takes several texts. The batch runner adapts to each kind so order and ids survive. */
enum class Transport {
    /** One request carries a list and the reply is a list of the same length. */
    NATIVE_LIST,

    /** One request carries one text: several texts are packed with numbered markers (see BatchCodec). */
    JOINED,

    /** One request per text, kept in order. */
    PER_ITEM,
}

/**
 * A failed engine call. [retryable] tells whether trying again (or another engine) may help; [retryAfterMs]
 * is the wait the service asked for, if any. [rest] marks failures that make an engine pointless for a while
 * (quota used up, pair not offered).
 */
class EngineException(
    message: String,
    val retryable: Boolean = true,
    val retryAfterMs: Long? = null,
    val rest: Boolean = false,
    cause: Throwable? = null,
) : Exception(message, cause)

/** A translation service that needs no account and no key. */
interface FreeEngine {
    val id: String
    val displayName: String
    val transport: Transport
    val limits: EngineLimits

    fun supports(source: String, target: String): Boolean = true

    /** Used for [Transport.NATIVE_LIST]: translates the whole list in one go, same length and order. */
    suspend fun translateList(texts: List<String>, source: String, target: String): List<String> =
        texts.map { translateOne(it, source, target) }

    /** Used for [Transport.JOINED] and [Transport.PER_ITEM]. */
    suspend fun translateOne(text: String, source: String, target: String): String =
        translateList(listOf(text), source, target).first()
}

object FreeEngineIds {
    const val GOOGLE = "google"
    const val GOOGLE_BATCH = "google-batch"
    const val MICROSOFT = "microsoft"
    const val YANDEX = "yandex"
    const val DEEPL = "deepl"
    const val DEEPL_WEB = "deepl-web"
    const val BING = "bing"
    const val MYMEMORY = "mymemory"
    const val LINGVA = "lingva"

    /** Order in which engines are tried when the chosen one fails. */
    val fallbackOrder = listOf(GOOGLE, GOOGLE_BATCH, MICROSOFT, YANDEX, DEEPL, DEEPL_WEB, BING, MYMEMORY, LINGVA)
}
