package dev.herdr.terminal

import android.annotation.SuppressLint
import android.view.MotionEvent
import android.view.View

/**
 * Repeats a key while it's held, as a hardware keyboard does: [onRepeat] after
 * [DELAY_MS], then every [INTERVAL_MS]. A shorter press stays a click, made as
 * the finger lifts, so a swipe up from the screen's edge that starts on a key
 * types nothing. Letting go, sliding off the key, a cancelled touch, or the
 * key leaving the screen stops it.
 */
internal class KeyRepeat private constructor(
  private val key: View,
  private val onRepeat: () -> Unit,
) : View.OnTouchListener, View.OnAttachStateChangeListener, Runnable {
  private var held = false
  private var repeated = false

  @SuppressLint("ClickableViewAccessibility") // performClick is called, for a press.
  override fun onTouch(view: View, event: MotionEvent): Boolean {
    when (event.actionMasked) {
      MotionEvent.ACTION_DOWN -> {
        stop()
        held = true
        repeated = false
        key.isPressed = true
        key.postDelayed(this, DELAY_MS)
      }
      MotionEvent.ACTION_MOVE ->
        if (event.x < 0 || event.y < 0 || event.x >= key.width || event.y >= key.height) stop()
      MotionEvent.ACTION_UP -> {
        val click = held && !repeated
        stop()
        if (click) key.performClick()
      }
      MotionEvent.ACTION_CANCEL -> stop()
    }
    return true
  }

  override fun run() {
    if (!held) return
    // The bar was hidden under the finger (the keyboard closed).
    if (!key.isShown) return stop()
    repeated = true
    onRepeat()
    // onRepeat may have ended it (the view taken away).
    if (held) key.postDelayed(this, INTERVAL_MS)
  }

  private fun stop() {
    held = false
    key.isPressed = false
    key.removeCallbacks(this)
  }

  override fun onViewAttachedToWindow(v: View) {}

  override fun onViewDetachedFromWindow(v: View) = stop()

  companion object {
    const val DELAY_MS = 380L
    const val INTERVAL_MS = 55L

    fun on(key: View, onRepeat: () -> Unit) {
      val repeat = KeyRepeat(key, onRepeat)
      key.setOnTouchListener(repeat)
      key.addOnAttachStateChangeListener(repeat)
    }
  }
}
