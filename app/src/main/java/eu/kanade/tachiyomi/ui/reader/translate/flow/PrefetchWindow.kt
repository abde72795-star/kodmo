package eu.kanade.tachiyomi.ui.reader.translate.flow

/** Decides which pages after the shown one are prepared in the background. */
object PrefetchWindow {

    /** Indexes after [shown] (nearest first), at most [ahead] of them and never past the last page. */
    fun select(shown: Int, total: Int, ahead: Int): List<Int> {
        if (ahead <= 0 || total <= 0) return emptyList()
        val first = shown + 1
        val last = minOf(total - 1, shown + ahead)
        return if (first > last) emptyList() else (first..last).toList()
    }
}
