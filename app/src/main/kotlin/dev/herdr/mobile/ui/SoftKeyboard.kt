package dev.herdr.mobile.ui

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Where the soft keyboard is on its way to, so a terminal attaches once, at
 * the size the keyboard leaves it, rather than before it and again after.
 * Asked to open or close it only starts moving some frames later, and may not
 * at all (a hardware keyboard is there), so asking counts as moving for a while.
 */
internal class SoftKeyboard(private val scope: CoroutineScope) {
    /** Its [height] now, the one it's moving to, and whether it was [asked] to open or close but hasn't started. */
    private data class At(val height: Int = 0, val target: Int = 0, val asked: Boolean? = null) {
        val moving get() = height != target
        val still get() = !moving && asked == null
    }

    private val at = MutableStateFlow(At())
    private var giveUp: Job? = null

    /** It's sliding, or held somewhere on the way by a back swipe. */
    val moving: Boolean get() = at.value.moving

    /** Neither moving nor about to. */
    val still: Boolean get() = at.value.still

    /** Its height and the one it's moving to, as they change. */
    fun moved(height: Int, target: Int) =
        at.update { At(height, target, it.asked.takeIf { open -> open != (target > 0) }) }

    /** It's being asked to [open], or to close; nothing to wait for when it's there or on its way. */
    fun asked(open: Boolean) {
        giveUp?.cancel()
        if ((at.value.target > 0) == open) {
            at.update { it.copy(asked = null) }
            return
        }
        at.update { it.copy(asked = open) }
        giveUp = scope.launch {
            delay(START_MS)
            at.update { it.copy(asked = null) }
        }
    }

    /** Waits until it's [still] and what's above it is laid out; at once when it already is, and never long. */
    suspend fun settled() {
        if (still) return
        withTimeoutOrNull(MAX_MS) {
            at.first { it.still }
            delay(LAYOUT_MS)
        }
    }

    companion object {
        /** It has started to move this long after it was asked, or won't (ms). */
        const val START_MS = 250L

        /** The layout of its last frame, and what that shows or hides (the key bar), is done (ms). */
        const val LAYOUT_MS = 48L

        /** The longest an attach waits for it (ms). */
        const val MAX_MS = 600L
    }
}
