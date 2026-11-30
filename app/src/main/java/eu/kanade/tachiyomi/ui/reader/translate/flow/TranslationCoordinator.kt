package eu.kanade.tachiyomi.ui.reader.translate.flow

import eu.kanade.tachiyomi.ui.reader.translate.PageTranslationException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/** Where a page sits: its chapter and its index inside it. */
data class PageRef(val chapterKey: String, val index: Int)

/** One recognised block of a page, as handed to the coordinator. */
class PageText(val text: String, val left: Int, val top: Int, val right: Int, val bottom: Int)

class BatchReply(val texts: List<String>, val engineName: String)

class PageTranslation(val texts: List<String>, val engineName: String)

/**
 * Gathers the recognised text of consecutive pages, cuts it into batches according to the amount-of-text
 * level and the engine limits, sends the batches through the speed-controlled [scheduler] (nearest page
 * first) and hands every translation back to the block it came from.
 */
class TranslationCoordinator(
    private val scope: CoroutineScope,
    private val level: () -> BatchLevel,
    private val limits: () -> EngineLimits,
    private val scheduler: RequestScheduler,
    private val execute: suspend (texts: List<String>, source: String, target: String) -> BatchReply,
    private val now: () -> Long = { System.nanoTime() / 1_000_000L },
) {
    private class Entry(
        val ref: PageRef,
        val source: String,
        val target: String,
        val items: List<TextItem>,
        val arrivedAt: Long,
    ) {
        val results = arrayOfNulls<String>(items.size)
        var remaining = items.size
        var engine = ""
        var failed = false
        val done = CompletableDeferred<PageTranslation>()
    }

    private val lock = Any()
    private val pending = ArrayList<Entry>()
    private val coming = HashSet<PageRef>()
    private var timer: Job? = null
    private val shared = SharedWork<String, PageTranslation>(scope)

    @Volatile
    private var shownChapter = ""

    @Volatile
    private var shownIndex = 0

    /** Request log kept for tests and diagnostics: how many texts each request carried, in send order. */
    val sentBatchSizes: List<Int> get() = synchronized(sent) { sent.toList() }
    private val sent = ArrayList<Int>()

    fun setShown(chapterKey: String, index: Int) {
        shownChapter = chapterKey
        shownIndex = index
    }

    /** A page started its pipeline: its text may still arrive and join the batch of the pages before it. */
    fun pageEntered(ref: PageRef) {
        synchronized(lock) { coming.add(ref) }
    }

    /** The page's pipeline ended (with or without text to translate). */
    fun pageLeft(ref: PageRef) {
        synchronized(lock) { coming.remove(ref) }
        evaluate()
    }

    /** Lower is more urgent: 0 is the shown page, then the pages after it, then pages behind it. */
    fun distanceOf(chapterKey: String, pageIndex: Int): Int = when {
        chapterKey != shownChapter -> FAR + pageIndex
        pageIndex >= shownIndex -> pageIndex - shownIndex
        else -> BEHIND + (shownIndex - pageIndex)
    }

    suspend fun translate(ref: PageRef, texts: List<PageText>, source: String, target: String): PageTranslation {
        if (texts.isEmpty()) return PageTranslation(emptyList(), "")
        val key = "${ref.chapterKey}:${ref.index}|$source|$target|${texts.sumOf { it.text.hashCode() }}|${texts.size}"
        return shared.run(key) { submit(ref, texts, source, target) }
    }

    private suspend fun submit(ref: PageRef, texts: List<PageText>, source: String, target: String): PageTranslation {
        val items = texts.mapIndexed { i, t ->
            TextItem(ref.chapterKey, ref.index, i, t.text, t.left, t.top, t.right, t.bottom, bubbleId = i)
        }
        val entry = Entry(ref, source, target, items, now())
        synchronized(lock) {
            pending.add(entry)
            coming.remove(ref)
        }
        evaluate()
        try {
            return entry.done.await()
        } catch (e: CancellationException) {
            synchronized(lock) { pending.remove(entry) }
            throw e
        }
    }

    /** Sends what is gathered now, or waits a little for the pages that follow when the level asks for it. */
    private fun evaluate() {
        val wait: Long
        synchronized(lock) {
            if (pending.isEmpty()) {
                timer?.cancel()
                timer = null
                return
            }
            val lv = level()
            val chars = pending.sumOf { e -> e.items.sumOf { it.text.length } }
            val send = lv.collectWaitMs <= 0 || chars >= lv.maxChars || !someoneComing(lv)
            if (send) {
                timer?.cancel()
                timer = null
                wait = -1L
            } else {
                if (timer != null) return
                val oldest = pending.minOf { it.arrivedAt }
                wait = (lv.collectWaitMs - (now() - oldest)).coerceAtLeast(0L)
                timer = scope.launch {
                    delay(wait)
                    synchronized(lock) { timer = null }
                    flush()
                }
            }
        }
        if (wait < 0) flush()
    }

    private fun someoneComing(lv: BatchLevel): Boolean {
        val first = pending.minBy { it.ref.index }
        val from = first.ref.index
        return coming.any {
            it.chapterKey == first.ref.chapterKey && it.index >= from && it.index < from + lv.maxPages
        }
    }

    private fun flush() {
        val taken = synchronized(lock) {
            val copy = ArrayList(pending)
            pending.clear()
            copy
        }
        for ((languages, group) in taken.groupBy { it.source to it.target }) {
            val index = HashMap<String, Pair<Entry, Int>>()
            group.forEach { e -> e.items.forEachIndexed { i, item -> index[item.id] = e to i } }
            val batches = BatchPlanner.plan(group.flatMap { it.items }, level(), limits())
            for (batch in batches) {
                scope.launch { runBatch(batch, index, languages.first, languages.second) }
            }
        }
    }

    private suspend fun runBatch(batch: Batch, index: Map<String, Pair<Entry, Int>>, source: String, target: String) {
        val completed = ArrayList<Entry>()
        val failed = ArrayList<Entry>()
        var error: Throwable? = null
        try {
            val reply = scheduler.submit({ batch.items.minOf { distanceOf(it.chapterKey, it.pageIndex) } }) {
                synchronized(sent) { sent.add(batch.items.size) }
                execute(batch.items.map { it.text }, source, target)
            }
            if (reply.texts.size != batch.items.size) {
                throw PageTranslationException("The engine returned ${reply.texts.size} results for ${batch.items.size} texts")
            }
            synchronized(lock) {
                batch.items.forEachIndexed { k, item ->
                    val (entry, i) = index.getValue(item.id)
                    if (entry.failed) return@forEachIndexed
                    entry.results[i] = reply.texts[k]
                    entry.engine = reply.engineName
                    if (--entry.remaining == 0) completed.add(entry)
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            error = e
            synchronized(lock) {
                batch.items.map { index.getValue(it.id).first }.distinct().forEach {
                    if (!it.failed) {
                        it.failed = true
                        failed.add(it)
                    }
                }
            }
        }
        completed.forEach { it.done.complete(PageTranslation(it.results.map { r -> r.orEmpty() }, it.engine)) }
        failed.forEach { it.done.completeExceptionally(error ?: PageTranslationException("Translation failed")) }
    }

    private companion object {
        const val BEHIND = 100
        const val FAR = 1_000
    }
}
