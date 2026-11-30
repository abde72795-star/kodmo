package eu.kanade.tachiyomi.ui.reader.translate.free

import eu.kanade.tachiyomi.ui.reader.translate.PageTranslationException
import eu.kanade.tachiyomi.ui.reader.translate.flow.EngineLimits
import eu.kanade.tachiyomi.ui.reader.translate.flow.SpeedLevel
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay

/**
 * Translates with the engine the user chose and, when it fails, with the next free engines (unless the
 * automatic fallback is off). Engines that keep failing rest for a while ([EngineHealth]).
 */
class FreeTranslator(
    private val engines: List<FreeEngine>,
    private val health: EngineHealth,
    private val primaryId: () -> String,
    private val autoFallback: () -> Boolean,
    private val speed: () -> SpeedLevel,
    private val sleep: suspend (Long) -> Unit = { delay(it) },
) {
    class Result(val texts: List<String>, val engine: FreeEngine)

    fun byId(id: String): FreeEngine? = engines.firstOrNull { it.id == id }

    /** The limits requests are planned with: those of the chosen engine. */
    fun limits(): EngineLimits = (byId(primaryId()) ?: engines.first()).limits

    /** Engines to try, in order, for this pair. Resting engines go last so a request is never refused outright. */
    fun chain(source: String, target: String): List<FreeEngine> {
        val first = byId(primaryId()) ?: engines.first()
        val ordered = buildList {
            add(first)
            if (autoFallback()) {
                FreeEngineIds.fallbackOrder.mapNotNull { byId(it) }.filter { it.id != first.id }.forEach { add(it) }
            }
        }.filter { it.supports(source, target) }
        val (ready, resting) = ordered.partition { !health.isResting(it.id) }
        return ready + resting.sortedBy { health.restLeftMs(it.id) }
    }

    suspend fun translate(texts: List<String>, source: String, target: String): Result {
        val chain = chain(source, target)
        if (chain.isEmpty()) throw PageTranslationException("No free engine supports this language pair")
        val problems = ArrayList<String>()
        for (engine in chain) {
            var attempt = 0
            while (true) {
                attempt++
                try {
                    val out = BatchRunner.run(engine, texts, source, target)
                    health.success(engine.id)
                    return Result(out, engine)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: EngineException) {
                    health.failure(engine.id, e)
                    if (e.retryable && !e.rest && attempt < MAX_ATTEMPTS) {
                        sleep((e.retryAfterMs ?: (speed().retryBaseMs * attempt)).coerceAtMost(MAX_WAIT_MS))
                        continue
                    }
                    problems.add("${engine.displayName}: ${e.message}")
                    break
                } catch (e: Exception) {
                    val wrapped = EngineException(e.message ?: e.javaClass.simpleName, cause = e)
                    health.failure(engine.id, wrapped)
                    problems.add("${engine.displayName}: ${wrapped.message}")
                    break
                }
            }
        }
        throw PageTranslationException(problems.joinToString("; "))
    }

    private companion object {
        const val MAX_ATTEMPTS = 2
        const val MAX_WAIT_MS = 20_000L
    }
}
