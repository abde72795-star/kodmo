package eu.kanade.tachiyomi.ui.reader.translate.free

import eu.kanade.tachiyomi.network.await
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import java.io.IOException

/** Shared plumbing of the engines that talk to a web service. */
abstract class HttpEngine(protected val client: OkHttpClient) : FreeEngine {

    /** Sends [request] and returns the body of a successful answer; every failure becomes an [EngineException]. */
    protected suspend fun send(request: Request): String {
        val response = try {
            client.newCall(request).await()
        } catch (e: IOException) {
            throw EngineException("no connection", cause = e)
        }
        response.use {
            val body = it.body.string()
            return when {
                it.code == TOO_MANY -> throw EngineException("limiting requests", retryAfterMs = retryAfterMs(it))
                it.code == FORBIDDEN || it.code == UNAUTHORIZED -> throw EngineException(
                    "refused the request (HTTP ${it.code})",
                    rest = true,
                )
                !it.isSuccessful -> throw EngineException("HTTP ${it.code}", retryable = it.code >= SERVER_ERROR)
                else -> body
            }
        }
    }

    private fun retryAfterMs(response: Response): Long? =
        response.header("Retry-After")?.trim()?.toLongOrNull()?.times(1_000L)

    protected companion object {
        const val TOO_MANY = 429
        const val FORBIDDEN = 403
        const val UNAUTHORIZED = 401
        const val SERVER_ERROR = 500
        const val MOBILE_UA =
            "Mozilla/5.0 (Linux; Android 13) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/124.0 Mobile Safari/537.36"
    }
}
