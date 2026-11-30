package eu.kanade.tachiyomi.ui.reader.translate.flow

import kotlin.math.min

/**
 * One recognised text block kept as its own element: the original text, a unique id, where it sits in the
 * image, its place in the reading order and the bubble it belongs to. Translations are matched back to the
 * block by [id], never by position in a reply.
 */
data class TextItem(
    val chapterKey: String,
    val pageIndex: Int,
    /** Reading order inside the page. */
    val order: Int,
    val text: String,
    val left: Int,
    val top: Int,
    val right: Int,
    val bottom: Int,
    val bubbleId: Int,
) {
    val id: String get() = "$chapterKey:$pageIndex:$order"
}

/** What one engine request may carry. */
data class EngineLimits(
    val maxItems: Int,
    val maxChars: Int,
    /** A single text longer than this is split into pieces by the runner. */
    val maxItemChars: Int,
)

class Batch(val items: List<TextItem>) {
    val chars: Int get() = items.sumOf { it.text.length }
    val pages: List<Int> get() = items.map { it.pageIndex }.distinct()
}

object BatchPlanner {

    /** Pages with no text between two pages with text are tolerated; a larger jump starts a new batch. */
    const val MAX_PAGE_GAP = 2

    /**
     * Groups [items] in reading order into batches. A batch never mixes chapters, never skips more than
     * [MAX_PAGE_GAP] pages, never carries more pages than the level allows and respects both the level and the
     * engine limits (the smaller of the two wins).
     */
    fun plan(items: List<TextItem>, level: BatchLevel, limits: EngineLimits): List<Batch> {
        if (items.isEmpty()) return emptyList()
        val maxItems = min(level.maxItems, limits.maxItems).coerceAtLeast(1)
        val maxChars = min(level.maxChars, limits.maxChars).coerceAtLeast(1)
        val batches = ArrayList<Batch>()

        // Chapters keep the order in which they first appear; inside a chapter the reading order decides.
        val byChapter = LinkedHashMap<String, MutableList<TextItem>>()
        for (item in items) byChapter.getOrPut(item.chapterKey) { ArrayList() }.add(item)

        for (chapterItems in byChapter.values) {
            val ordered = chapterItems.sortedWith(compareBy({ it.pageIndex }, { it.order }))
            var current = ArrayList<TextItem>()
            var chars = 0
            val pages = LinkedHashSet<Int>()
            var lastPage = Int.MIN_VALUE

            fun flush() {
                if (current.isNotEmpty()) batches.add(Batch(current))
                current = ArrayList()
                chars = 0
                pages.clear()
            }

            for (item in ordered) {
                val len = item.text.length
                val newPage = item.pageIndex !in pages
                val gap = current.isNotEmpty() && item.pageIndex - lastPage > MAX_PAGE_GAP
                val tooMany = current.size + 1 > maxItems
                val tooLong = current.isNotEmpty() && chars + len > maxChars
                val tooManyPages = current.isNotEmpty() && newPage && pages.size + 1 > level.maxPages
                if (gap || tooMany || tooLong || tooManyPages) flush()
                current.add(item)
                chars += len
                pages.add(item.pageIndex)
                lastPage = item.pageIndex
            }
            flush()
        }
        return batches
    }
}
