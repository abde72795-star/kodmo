package eu.kanade.tachiyomi.ui.reader.translate.flow

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * Runs queued jobs according to the speed level: how many may run at once, how long to wait between two
 * starts and in which order they are taken. The level is read again before every job, so moving the bar
 * takes effect on the very next request. The job with the smallest priority number (the page nearest to the
 * one being read) always goes first; jobs of the same priority keep their arrival order.
 */
class RequestScheduler(
    private val scope: CoroutineScope,
    private val maxConcurrent: () -> Int,
    private val minIntervalMs: () -> Long,
    private val now: () -> Long = { System.nanoTime() / 1_000_000L },
    private val sleep: suspend (Long) -> Unit = { delay(it) },
) {
    private class Job(
        val priority: () -> Int,
        val seq: Long,
        val run: suspend () -> Unit,
        val cancelled: () -> Boolean,
    )

    private val lock = Any()
    private val queue = ArrayList<Job>()
    private var seq = 0L
    private var inFlight = 0
    private var nextSlot = Long.MIN_VALUE

    /** Highest number of jobs that were running together; used by tests and the status line. */
    @Volatile
    var peakInFlight = 0
        private set

    suspend fun <T> submit(priority: () -> Int, block: suspend () -> T): T {
        val result = CompletableDeferred<T>()
        val job = Job(
            priority = priority,
            seq = synchronized(lock) { seq++ },
            run = {
                try {
                    result.complete(block())
                } catch (e: CancellationException) {
                    result.cancel(e)
                    throw e
                } catch (e: Throwable) {
                    result.completeExceptionally(e)
                }
            },
            cancelled = { result.isCancelled },
        )
        synchronized(lock) { queue.add(job) }
        pump()
        try {
            return result.await()
        } catch (e: CancellationException) {
            // The caller gave up (the user moved on): a job that has not started is dropped.
            result.cancel()
            synchronized(lock) { queue.remove(job) }
            throw e
        }
    }

    fun pending(): Int = synchronized(lock) { queue.size }

    private fun pump() {
        while (true) {
            val job = synchronized(lock) {
                queue.removeAll { it.cancelled() }
                if (queue.isEmpty() || inFlight >= maxConcurrent().coerceAtLeast(1)) return
                val best = queue.minWith(compareBy<Job>({ it.priority() }, { it.seq }))
                queue.remove(best)
                inFlight++
                if (inFlight > peakInFlight) peakInFlight = inFlight
                best
            }
            scope.launch {
                try {
                    waitForSlot()
                    if (!job.cancelled()) job.run()
                } finally {
                    synchronized(lock) { inFlight-- }
                    pump()
                }
            }
        }
    }

    /** Hands out start times at least [minIntervalMs] apart, whichever worker asks. */
    private suspend fun waitForSlot() {
        val wait = synchronized(lock) {
            val t = now()
            val slot = maxOf(t, nextSlot)
            nextSlot = slot + minIntervalMs().coerceAtLeast(0L)
            slot - t
        }
        if (wait > 0) sleep(wait)
    }
}
