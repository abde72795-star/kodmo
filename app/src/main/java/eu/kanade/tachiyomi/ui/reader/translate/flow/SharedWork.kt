package eu.kanade.tachiyomi.ui.reader.translate.flow

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.async

/**
 * Lets several callers that ask for the same thing at the same time share one piece of work (the reader
 * page and the background preparation of that page, for example). When every caller has given up, the work
 * that is still running is cancelled.
 */
class SharedWork<K : Any, V>(private val scope: CoroutineScope) {

    private class Entry<V>(val deferred: Deferred<V>) {
        var waiters = 0
    }

    private val entries = HashMap<K, Entry<V>>()

    suspend fun run(key: K, block: suspend () -> V): V {
        val entry = synchronized(this) {
            val found = entries[key]
            val entry = found ?: Entry(scope.async { block() }).also { created ->
                entries[key] = created
                created.deferred.invokeOnCompletion {
                    synchronized(this) { if (entries[key] === created) entries.remove(key) }
                }
            }
            entry.waiters++
            entry
        }
        try {
            return entry.deferred.await()
        } finally {
            val last = synchronized(this) {
                entry.waiters--
                (entry.waiters == 0).also { if (it && entries[key] === entry) entries.remove(key) }
            }
            if (last && !entry.deferred.isCompleted) entry.deferred.cancel()
        }
    }
}
