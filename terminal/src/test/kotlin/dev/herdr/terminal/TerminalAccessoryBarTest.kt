package dev.herdr.terminal

import android.app.Activity
import android.os.Looper
import android.os.SystemClock
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import java.time.Duration
import kotlin.math.abs
import kotlin.test.assertEquals
import kotlin.test.assertTrue

@RunWith(RobolectricTestRunner::class)
class TerminalAccessoryBarTest {
  private val activity = Robolectric.buildActivity(Activity::class.java).setup().get()
  private val sent = mutableListOf<Pair<Int, Int>>()
  private val bar = TerminalAccessoryBar(activity).also {
    it.onKey = { keyCode, meta -> sent += keyCode to meta }
    activity.setContentView(it)
  }

  init {
    pass(0)
  }

  private fun pass(ms: Long) = shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(ms))

  private fun key(label: String): TextView {
    fun all(view: View): List<TextView> =
      if (view is ViewGroup) (0 until view.childCount).flatMap { all(view.getChildAt(it)) } else listOfNotNull(view as? TextView)
    return all(bar).single { it.text.toString() == label }
  }

  private fun touch(key: View, action: Int, x: Float = key.width / 2f, y: Float = key.height / 2f) {
    val now = SystemClock.uptimeMillis()
    val event = MotionEvent.obtain(now, now, action, x, y, 0)
    key.dispatchTouchEvent(event)
    event.recycle()
  }

  @Test
  fun shiftTab() {
    key("⇧TAB").performClick()
    assertEquals(1, sent.size)
    assertEquals(KeyEvent.KEYCODE_TAB, sent[0].first)
    assertTrue(sent[0].second and KeyEvent.META_SHIFT_ON != 0)
    key("TAB").performClick()
    assertEquals(KeyEvent.KEYCODE_TAB to 0, sent[1])
  }

  @Test
  fun theArrowsLineUp() {
    fun center(label: String) = key(label).let { it.left + it.width / 2 }
    assertTrue(abs(center("↑") - center("↓")) <= 2, "${center("↑")} over ${center("↓")}")
  }

  @Test
  fun aShortPressIsOneKeyAsItLifts() {
    touch(key("←"), MotionEvent.ACTION_DOWN)
    pass(100)
    assertEquals(0, sent.size)
    touch(key("←"), MotionEvent.ACTION_UP)
    pass(2000)
    assertEquals(listOf(KeyEvent.KEYCODE_DPAD_LEFT to 0), sent)
  }

  @Test
  fun heldKeysRepeatUntilLetGo() {
    for ((label, code) in listOf(
      "↑" to KeyEvent.KEYCODE_DPAD_UP,
      "↓" to KeyEvent.KEYCODE_DPAD_DOWN,
      "←" to KeyEvent.KEYCODE_DPAD_LEFT,
      "→" to KeyEvent.KEYCODE_DPAD_RIGHT,
      "PGUP" to KeyEvent.KEYCODE_PAGE_UP,
      "PGDN" to KeyEvent.KEYCODE_PAGE_DOWN,
    )) {
      sent.clear()
      touch(key(label), MotionEvent.ACTION_DOWN)
      pass(KeyRepeat.DELAY_MS - 1)
      assertEquals(0, sent.size, label)
      pass(1)
      assertEquals(1, sent.size, label)
      pass(KeyRepeat.INTERVAL_MS * 3)
      assertEquals(List(4) { code to 0 }, sent, label)
      touch(key(label), MotionEvent.ACTION_UP)
      pass(2000)
      assertEquals(4, sent.size, "$label: no more, and no click for the release")
    }
  }

  private fun stoppedBy(stop: (View) -> Unit) {
    val key = key("↓")
    touch(key, MotionEvent.ACTION_DOWN)
    pass(KeyRepeat.DELAY_MS)
    assertEquals(1, sent.size)
    stop(key)
    pass(2000)
    assertEquals(1, sent.size)
  }

  @Test
  fun aCancelledTouchStops() = stoppedBy { touch(it, MotionEvent.ACTION_CANCEL) }

  @Test
  fun slidingOffStops() = stoppedBy { touch(it, MotionEvent.ACTION_MOVE, y = -1f) }

  @Test
  fun leavingTheScreenStops() = stoppedBy { (bar.parent as ViewGroup).removeView(bar) }

  @Test
  fun hidingTheBarStops() = stoppedBy { bar.visibility = View.GONE }

  @Test
  fun otherKeysDoNotRepeat() {
    touch(key("ESC"), MotionEvent.ACTION_DOWN)
    pass(2000)
    touch(key("ESC"), MotionEvent.ACTION_UP)
    pass(0)
    assertEquals(listOf(KeyEvent.KEYCODE_ESCAPE to 0), sent)
  }
}
