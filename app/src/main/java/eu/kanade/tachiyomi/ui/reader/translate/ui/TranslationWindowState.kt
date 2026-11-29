package eu.kanade.tachiyomi.ui.reader.translate.ui

import android.graphics.RectF
import android.view.MotionEvent
import androidx.compose.runtime.compositionLocalOf
import kotlinx.coroutines.flow.MutableStateFlow
import kotlin.math.abs

// KMK -->
/** Lets full-screen translation screens shown inside the reader close themselves. */
val LocalScreenClose = compositionLocalOf<(() -> Unit)?> { null }

/**
 * Shared state of the floating translation window. Touches are only observed (never consumed) so the
 * reader keeps handling scroll, zoom, drag and page navigation exactly as before:
 * - a tap on the page collapses the open window to its icon,
 * - a vertical scroll hides the icon,
 * - the next tap brings the icon back.
 */
object TranslationWindowState {
    val expanded = MutableStateFlow(false)
    val hidden = MutableStateFlow(false)

    /** Bounds of the window or icon in screen pixels, or null when nothing is shown. */
    @Volatile
    var bounds: RectF? = null

    private var downX = 0f
    private var downY = 0f
    private var moved = false
    private var multiTouch = false
    private var startedInside = false

    fun onTouch(event: MotionEvent, touchSlop: Float) {
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                downX = event.rawX
                downY = event.rawY
                moved = false
                multiTouch = false
                startedInside = bounds?.contains(event.rawX, event.rawY) == true
            }
            MotionEvent.ACTION_POINTER_DOWN -> multiTouch = true
            MotionEvent.ACTION_MOVE -> {
                if (startedInside || multiTouch || moved) return
                val dx = abs(event.rawX - downX)
                val dy = abs(event.rawY - downY)
                if (dy > touchSlop && dy > dx) {
                    moved = true
                    expanded.value = false
                    hidden.value = true
                }
            }
            MotionEvent.ACTION_UP -> {
                if (startedInside || multiTouch || moved) return
                val dx = abs(event.rawX - downX)
                val dy = abs(event.rawY - downY)
                if (dx <= touchSlop && dy <= touchSlop) {
                    if (expanded.value) {
                        expanded.value = false
                    } else if (hidden.value) {
                        hidden.value = false
                    }
                }
            }
        }
    }
}
// KMK <--
