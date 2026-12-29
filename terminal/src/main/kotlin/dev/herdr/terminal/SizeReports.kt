package dev.herdr.terminal

import android.os.Handler
import android.os.Looper

/**
 * The size the layout has room for, on its way to the grid here ([resize]) and
 * to the program ([report]). Every size the program is told makes it draw
 * everything again (an inline agent, its whole history), and one the grid here
 * takes cuts what doesn't fit, which only the program could draw again. So of
 * the many a keyboard sliding in, a divider dragged or a pinch lays out, both
 * take the last, together: once nothing moves ([layoutMoving], [pinching]) and
 * no other came for [QUIET_MS]. One that ends where it began changes neither.
 *
 * Watching only ([observeOnly]) the program isn't told: the grid here follows
 * the layout, the program's terminal stays the size its own viewer gave it.
 */
internal class SizeReports(
  private val timer: Timer = MainTimer(),
  private val resize: (cols: Int, rows: Int) -> Unit,
  private val report: (cols: Int, rows: Int) -> Unit,
) {
  /** Runs one task later; [start] again puts it off. */
  interface Timer {
    fun start(delayMs: Long, task: () -> Unit)
    fun cancel()
  }

  /** The size last laid out (columns, rows), which the grid has or will take; null before that. */
  var laid: Pair<Int, Int>? = null
    private set

  // The grid's, and the program's as last known here (null: not known).
  private var grid: Pair<Int, Int>? = null
  private var remote: Pair<Int, Int>? = null
  private var waiting = false

  var observeOnly = false
    set(value) {
      if (field == value) return
      field = value
      if (value) {
        // The program goes back to a size of its own.
        remote = null
        update()
      } else {
        // Taking over: the program gets this size at once.
        settle()
      }
    }

  /** The layout is on its way somewhere (the keyboard slides, or is dragged): nothing settles meanwhile. */
  var layoutMoving = false
    set(value) {
      if (field == value) return
      field = value
      update()
    }

  /** Fingers are on the font's size: nothing settles until they let go. */
  var pinching = false
    set(value) {
      if (field == value) return
      field = value
      update()
    }

  private val held get() = layoutMoving || pinching

  /** The layout has room for this size. */
  fun laidOut(cols: Int, rows: Int) {
    if (laid == cols to rows) return
    laid = cols to rows
    // The first: nothing to wait out, and nothing here to keep.
    if (grid == null) settle() else update()
  }

  /**
   * The program has this size now, whatever was reported before: it was
   * attached at it. A layout that changed meanwhile is reported, once it's quiet.
   */
  fun attachedAt(cols: Int, rows: Int) {
    remote = cols to rows
    if (!observeOnly && !held && !waiting) settle()
  }

  /** Forgets a size still waiting. */
  fun cancel() {
    if (waiting) timer.cancel()
    waiting = false
  }

  /** The grid and the program take the size last laid out now, whatever still moves. */
  fun settle() {
    cancel()
    val size = laid ?: return
    if (grid != size) {
      grid = size
      resize(size.first, size.second)
      // Laid out anew by that (a font that fits it): that one settles by itself.
      if (laid != size) return
    }
    if (!observeOnly && remote != size) {
      remote = size
      report(size.first, size.second)
    }
  }

  /** Waits for what's left to do, from now; not while held, nor when there's nothing. */
  private fun update() {
    cancel()
    val done = laid == grid && (observeOnly || laid == remote)
    if (held || done) return
    waiting = true
    timer.start(QUIET_MS, ::settle)
  }

  /** On the main thread's own handler: a view's needs it in a window, and a kept terminal's isn't. */
  private class MainTimer : Timer {
    private val handler = Handler(Looper.getMainLooper())

    override fun start(delayMs: Long, task: () -> Unit) {
      cancel()
      handler.postDelayed(task, delayMs)
    }

    override fun cancel() = handler.removeCallbacksAndMessages(null)
  }

  companion object {
    /**
     * How long a size holds still before it's taken (ms): many of an
     * animation's frames (8–16 ms apart, a dropped few included), for what
     * moves without saying so (rotation, a split screen's divider), and still
     * soon after it.
     */
    const val QUIET_MS = 150L
  }
}
