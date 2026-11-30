package eu.kanade.tachiyomi.ui.reader.translate

import eu.kanade.tachiyomi.source.model.Page
import eu.kanade.tachiyomi.ui.reader.model.ReaderPage
import eu.kanade.tachiyomi.ui.reader.translate.flow.PageRef
import eu.kanade.tachiyomi.ui.reader.translate.flow.PrefetchWindow
import eu.kanade.tachiyomi.ui.reader.translate.flow.SpeedLevel
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import tachiyomi.core.common.util.lang.withIOContext
import tachiyomi.core.common.util.system.logcat
import uy.kohesive.injekt.injectLazy

/**
 * Prepares the pages after the one being read while the reader is still on it: waits for their images,
 * reads and translates them in the background and keeps the result in the page cache, so that turning the
 * page shows the translation at once. How many pages ahead and how soon is set by the speed bar; the page
 * nearest to the reader always goes first. Pages the reader has left behind are dropped.
 */
object TranslationPrefetcher {

    private val preferences: TranslationPreferences by injectLazy()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private val lock = Any()
    private val running = HashMap<PageRef, Job>()
    private val prepared = HashSet<PageRef>()
    private val failedAt = HashMap<PageRef, Long>()
    private var settingsKey = ""

    /** Called every time the reader shows another page. */
    fun onPageShown(page: ReaderPage) {
        val pages = page.chapter.pages ?: return
        val shown = page.translationRef()
        PageTranslationService.coordinator.setShown(shown.chapterKey, shown.index)

        if (!preferences.enabled().get()) {
            cancelAll()
            return
        }
        val speed = SpeedLevel.fromId(preferences.speedLevel().get())
        val key = listOf(
            preferences.sourceLanguage().get(),
            preferences.targetLanguage().get(),
            preferences.engine().get(),
            preferences.freeEngine().get(),
            preferences.ocrEngine().get(),
            preferences.epoch().get(),
        ).joinToString("|")
        val wanted = PrefetchWindow.select(page.index, pages.size, speed.prefetchPages)
            .map { PageRef(shown.chapterKey, it) }

        synchronized(lock) {
            if (key != settingsKey) {
                settingsKey = key
                prepared.clear()
                failedAt.clear()
            }
            val keep = wanted.toSet()
            running.entries.removeAll { (ref, job) ->
                (ref !in keep).also { if (it) job.cancel() }
            }
            val now = System.currentTimeMillis()
            for (ref in wanted) {
                if (ref in prepared || running.containsKey(ref)) continue
                if (now - (failedAt[ref] ?: 0L) < RETRY_AFTER_MS) continue
                val job = scope.launch { prepare(pages[ref.index], ref, speed.prefetchDelayMs) }
                running[ref] = job
                job.invokeOnCompletion { synchronized(lock) { if (running[ref] === job) running.remove(ref) } }
            }
        }
    }

    fun cancelAll() {
        synchronized(lock) {
            running.values.forEach { it.cancel() }
            running.clear()
        }
    }

    private suspend fun prepare(page: ReaderPage, ref: PageRef, delayMs: Long) {
        try {
            delay(delayMs)
            val bytes = loadBytes(page) ?: return
            val out = PageTranslationService.translateBytes(bytes, ref, background = true)
            synchronized(lock) {
                if (out != null) prepared.add(ref) else failedAt[ref] = System.currentTimeMillis()
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            logcat { "Could not prepare page ${ref.index}: ${e.message}" }
        }
    }

    /** The image of [page], waiting (bounded) for the reader's page loader to bring it. */
    private suspend fun loadBytes(page: ReaderPage): ByteArray? {
        if (page.status != Page.State.Ready) {
            val loader = page.chapter.pageLoader ?: return null
            // loadPage keeps the page queued for as long as it runs, so it is cancelled once the image is here.
            val request = scope.launch { loader.loadPage(page) }
            try {
                val state = withTimeoutOrNull(ARRIVAL_WAIT_MS) {
                    page.statusFlow.first { it is Page.State.Ready || it is Page.State.Error }
                }
                if (state !is Page.State.Ready) return null
            } finally {
                request.cancel()
            }
        }
        val stream = page.stream ?: return null
        return withIOContext { stream().use { it.readBytes() } }
    }

    private const val ARRIVAL_WAIT_MS = 20_000L
    private const val RETRY_AFTER_MS = 30_000L
}
