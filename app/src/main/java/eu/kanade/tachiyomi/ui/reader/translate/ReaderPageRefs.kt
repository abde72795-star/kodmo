package eu.kanade.tachiyomi.ui.reader.translate

import eu.kanade.tachiyomi.ui.reader.model.ReaderPage
import eu.kanade.tachiyomi.ui.reader.translate.flow.PageRef

/** Identifies this page for the translation pipeline: its chapter and its index in it. */
fun ReaderPage.translationRef() = PageRef(chapter.chapter.id.toString(), index)
