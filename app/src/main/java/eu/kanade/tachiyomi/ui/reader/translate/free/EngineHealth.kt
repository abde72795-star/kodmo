package eu.kanade.tachiyomi.ui.reader.translate.free

import kotlin.math.min

/**
 * Remembers which engines keep failing so they are skipped for a while instead of slowing every page down.
 * Three failures in a row, or one failure that says the engine is useless for now (quota, pair not offered),
 * rest the engine; each new rest is twice as long, up to [MAX_REST_MS].
 */
class EngineHealth(private val now: () -> Long = { System.currentTimeMillis() }) {

    private class State(var failures: Int = 0, var restUntil: Long = 0L, var restMs: Long = BASE_REST_MS)

    private val states = HashMap<String, State>()

    private fun state(id: String) = states.getOrPut(id) { State() }

    @Synchronized
    fun isResting(id: String): Boolean = now() < state(id).restUntil

    @Synchronized
    fun restLeftMs(id: String): Long = (state(id).restUntil - now()).coerceAtLeast(0L)

    @Synchronized
    fun success(id: String) {
        val s = state(id)
        s.failures = 0
        s.restMs = BASE_REST_MS
        s.restUntil = 0L
    }

    @Synchronized
    fun failure(id: String, error: EngineException) {
        val s = state(id)
        s.failures++
        if (error.rest || s.failures >= FAILURES_BEFORE_REST) {
            s.restUntil = now() + s.restMs
            s.restMs = min(s.restMs * 2, MAX_REST_MS)
            s.failures = 0
        }
    }

    @Synchronized
    fun reset() = states.clear()

    companion object {
        const val FAILURES_BEFORE_REST = 3
        const val BASE_REST_MS = 2 * 60_000L
        const val MAX_REST_MS = 15 * 60_000L
    }
}
