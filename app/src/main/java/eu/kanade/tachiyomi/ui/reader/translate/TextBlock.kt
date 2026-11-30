package eu.kanade.tachiyomi.ui.reader.translate

import android.graphics.Rect

/** A recognised piece of text (usually a speech bubble or caption) in image coordinates. */
data class TextBlock(
    val box: Rect,
    val text: String,
    /** Stable within the source page and retained when the translation is cached. */
    val id: String = "",
    /** OCR reading order, used to keep neighbouring dialogue together. */
    val readingOrder: Int = 0,
)

class TranslatedBlock(
    val box: Rect,
    val original: String,
    val translated: String,
    val id: String = "",
    val readingOrder: Int = 0,
)

/** Raised for failures with a message that can be shown to the reader user. */
class PageTranslationException(message: String, cause: Throwable? = null) : Exception(message, cause)
