package dev.herdr.terminal

import android.view.InputDevice
import android.view.MotionEvent
import android.view.View.MeasureSpec
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.shadows.ShadowLooper
import java.nio.ByteBuffer
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** The native terminal, which isn't built for this machine: only the sizes it's given. */
@Implements(GhosttyVt::class, isInAndroidSdk = false)
internal class FakeGhostty {
  @Implementation fun create(cols: Int, rows: Int, maxScrollback: Long): Long = 1

  @Implementation fun resize(handle: Long, cols: Int, rows: Int, cellWidthPx: Int, cellHeightPx: Int) {
    if (sizes.lastOrNull() != cols to rows) sizes += cols to rows
  }

  @Implementation fun snapshot(handle: Long, buffer: ByteBuffer): Int = -1

  @Implementation fun free(handle: Long) {}

  companion object {
    /** Each size the grid took, a redraw at the one it has left out. */
    val sizes = mutableListOf<Pair<Int, Int>>()

    /** Instead of loading the library. */
    @JvmStatic @Implementation fun __staticInitializer__() {
      org.robolectric.util.ReflectionHelpers.setStaticField(
        GhosttyVt::class.java, "INSTANCE", org.robolectric.util.ReflectionHelpers.callConstructor(GhosttyVt::class.java),
      )
    }
  }
}

/** The view as its host lays it out: when the grid, the program and the host hear of a size. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(shadows = [FakeGhostty::class], instrumentedPackages = ["dev.herdr.terminal.GhosttyVt"])
class TerminalViewSizeTest {
  private lateinit var view: TerminalView
  private val sent = mutableListOf<Pair<Int, Int>>()
  private val zooms = mutableListOf<Float>()
  private var gridSizes = 0

  private val taken get() = FakeGhostty.sizes

  @Before
  fun setUp() {
    taken.clear()
    view = TerminalView(RuntimeEnvironment.getApplication()).apply {
      setKeyBar(KeyBarMode.OFF)
      onResize = { cols, rows -> sent += cols to rows }
      onZoom = { zooms += it }
      onGridSize = { gridSizes++ }
    }
    layOut(1200)
  }

  private fun layOut(height: Int) {
    view.measure(MeasureSpec.makeMeasureSpec(600, MeasureSpec.EXACTLY), MeasureSpec.makeMeasureSpec(height, MeasureSpec.EXACTLY))
    view.layout(0, 0, 600, height)
  }

  private fun pass(ms: Long) = ShadowLooper.idleMainLooper(ms, java.util.concurrent.TimeUnit.MILLISECONDS)

  private fun quiet() = pass(SizeReports.QUIET_MS)

  /** Fingers at two heights, `span` px apart. */
  private fun touch(action: Int, span: Float, at: Long) {
    val fingers = if (action == MotionEvent.ACTION_DOWN || action == MotionEvent.ACTION_UP) 1 else 2
    val properties = Array(fingers) { i -> MotionEvent.PointerProperties().apply { id = i; toolType = MotionEvent.TOOL_TYPE_FINGER } }
    val coords = Array(fingers) { i -> MotionEvent.PointerCoords().apply { x = 300f; y = 500f + if (i == 0) -span / 2 else span / 2; pressure = 1f; size = 1f } }
    val event = MotionEvent.obtain(0, at, action, fingers, properties, coords, 0, 0, 1f, 1f, 1, 0, InputDevice.SOURCE_TOUCHSCREEN, 0)
    view.dispatchTouchEvent(event)
    event.recycle()
  }

  private val secondDown = MotionEvent.ACTION_POINTER_DOWN or (1 shl MotionEvent.ACTION_POINTER_INDEX_SHIFT)
  private val secondUp = MotionEvent.ACTION_POINTER_UP or (1 shl MotionEvent.ACTION_POINTER_INDEX_SHIFT)

  /** Two fingers apart from 200 to `to` px, resting on the way; they stay down. */
  private fun pinch(to: Int) {
    touch(MotionEvent.ACTION_DOWN, 200f, 0)
    touch(secondDown, 200f, 10)
    var at = 20L
    for (span in 220..to step 20) {
      touch(MotionEvent.ACTION_MOVE, span.toFloat(), at)
      at += 16
      if (span == 400) quiet()
    }
  }

  @Test
  fun theFirstLayoutIsTakenAtOnce() {
    assertEquals(listOf(view.gridSize), taken.toList<Pair<Int, Int>?>())
    assertEquals(taken, sent)
    assertEquals(1, gridSizes)
  }

  @Test
  fun aKeyboardSlidingInIsOneResize() {
    val first = taken.toList()
    view.layoutMoving = true
    for (height in 1180 downTo 700 step 40) {
      layOut(height)
      // Held by a finger, even.
      quiet()
    }
    assertEquals(first, taken)
    // What's laid out is known at once, for a host that attaches meanwhile.
    assertTrue(view.gridSize!!.second < first.last().second)
    view.layoutMoving = false
    quiet()
    assertEquals(first + view.gridSize!!, taken)
    assertEquals(taken, sent)
    assertEquals(2, gridSizes)
  }

  @Test
  fun thereAndBackTheGridNeverShrank() {
    val first = taken.toList()
    layOut(700)
    pass(100)
    layOut(1200)
    quiet()
    assertEquals(first, taken)
    assertEquals(first, sent)
    assertEquals(1, gridSizes)
  }

  @Test
  fun aPinchIsOneResizeWhenItsLetGo() {
    val first = taken.toList()
    pinch(to = 600)
    quiet()
    assertEquals(first, taken)
    assertEquals(first, sent)
    assertEquals(emptyList(), zooms)
    touch(secondUp, 600f, 900)
    touch(MotionEvent.ACTION_UP, 600f, 910)
    assertEquals(1, zooms.size)
    assertTrue(zooms.single() > 14f)
    assertEquals(first + view.gridSize!!, taken)
    assertEquals(taken, sent)
    quiet()
    assertEquals(2, sent.size)
  }

  @Test
  fun aPinchWhileWatchingTellsTheHostOnce() {
    view.observeOnly = true
    val first = sent.toList()
    pinch(to = 600)
    assertEquals(1, gridSizes)
    touch(MotionEvent.ACTION_CANCEL, 600f, 900)
    quiet()
    assertEquals(1, zooms.size)
    assertEquals(2, gridSizes)
    assertEquals(first, sent)
  }

  @Test
  fun aNewFontKeepsTheCellsUntilItSettles() {
    val first = taken.toList()
    view.setFontSize(20f)
    assertEquals(first, taken)
    view.setFontSize(14f)
    quiet()
    assertEquals(first, taken)
    view.setFontSize(20f)
    // The host attaches: at the size it'll have.
    view.commitSize()
    assertEquals(first + view.gridSize!!, taken)
  }

  @Test
  fun aViewThatsGoneTakesNoSize() {
    val first = taken.toList()
    layOut(700)
    view.destroy()
    quiet()
    assertEquals(first, taken)
    assertEquals(first, sent)
  }
}
