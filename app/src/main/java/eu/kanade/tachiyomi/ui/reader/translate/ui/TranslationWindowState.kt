package eu.kanade.tachiyomi.ui.reader.translate.ui

import androidx.compose.runtime.compositionLocalOf
import kotlinx.coroutines.flow.MutableStateFlow

// KMK -->
/** Lets full-screen translation screens shown inside the reader close themselves. */
val LocalScreenClose = compositionLocalOf<(() -> Unit)?> { null }

/** State for the modal popup opened by the translation button in the reader toolbar. */
object TranslationWindowState {
    val expanded = MutableStateFlow(false)
}
// KMK <--
