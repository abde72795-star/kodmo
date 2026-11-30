package eu.kanade.tachiyomi.ui.reader.translate.flow

/**
 * The three positions of the "amount of text" bar: how much text is gathered before it is sent to the
 * translation engine. The numbers are really used by [BatchPlanner] and by the collector that waits for
 * neighbouring pages, so changing the level changes the size of every request.
 */
enum class BatchLevel(
    val id: String,
    /** Most text blocks in one request. */
    val maxItems: Int,
    /** Most characters in one request. */
    val maxChars: Int,
    /** Most consecutive pages whose text may share one request. */
    val maxPages: Int,
    /** How long the first collected page may wait for the pages after it before the request is sent. */
    val collectWaitMs: Long,
) {
    SMALL("small", maxItems = 6, maxChars = 600, maxPages = 1, collectWaitMs = 0L),
    MEDIUM("medium", maxItems = 24, maxChars = 2_400, maxPages = 2, collectWaitMs = 400L),
    LARGE("large", maxItems = 80, maxChars = 8_000, maxPages = 4, collectWaitMs = 1_200L),
    ;

    companion object {
        fun fromId(id: String) = entries.firstOrNull { it.id == id } ?: MEDIUM
    }
}

/**
 * The three positions of the independent speed bar. It never changes how much text a request carries, only
 * when and how many requests are made and how far ahead pages are prepared.
 */
enum class SpeedLevel(
    val id: String,
    /** Requests that may be in flight at the same time. */
    val maxConcurrent: Int,
    /** Least time between the start of two requests. */
    val minIntervalMs: Long,
    /** How many pages after the shown one are prepared in the background. */
    val prefetchPages: Int,
    /** Pause before the background preparation of the following pages starts. */
    val prefetchDelayMs: Long,
    /** Base of the wait before a failed request is tried again (grows with each attempt). */
    val retryBaseMs: Long,
) {
    SLOW("slow", maxConcurrent = 1, minIntervalMs = 1_500L, prefetchPages = 2, prefetchDelayMs = 1_500L, retryBaseMs = 4_000L),
    MEDIUM("medium", maxConcurrent = 2, minIntervalMs = 400L, prefetchPages = 4, prefetchDelayMs = 300L, retryBaseMs = 2_000L),
    FAST("fast", maxConcurrent = 4, minIntervalMs = 80L, prefetchPages = 8, prefetchDelayMs = 0L, retryBaseMs = 800L),
    ;

    companion object {
        fun fromId(id: String) = entries.firstOrNull { it.id == id } ?: MEDIUM
    }
}
