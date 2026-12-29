package dev.herdr.terminal

import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.GraphicsMode
import kotlin.test.assertEquals

/** Where the grid is drawn while the view's height is ahead of it. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class GridOffsetTest {
  /** 20 rows of 10 px in a view that had 205. */
  private fun offset(height: Int, last: Int, cursor: Int) = GridPainter.drawOffset(height, 205, 20, 10f, last, cursor)

  @Test
  fun aPromptAtTheBottomRidesAboveTheKeyboard() {
    assertEquals(0f, offset(205, last = 19, cursor = 19))
    // Nothing jumps as it starts: the spare pixels under the grid go first.
    assertEquals(0f, offset(201, last = 19, cursor = 19))
    assertEquals(10f, offset(190, last = 19, cursor = 19))
    assertEquals(100f, offset(100, last = 19, cursor = 19))
  }

  @Test
  fun theFooterUnderThePromptStaysToo() {
    assertEquals(100f, offset(100, last = 19, cursor = 16))
    // A program that hides the cursor: its last line counts.
    assertEquals(100f, offset(100, last = 19, cursor = -1))
  }

  @Test
  fun aFreshShellsPromptAtTheTopStays() {
    assertEquals(0f, offset(100, last = 2, cursor = 2))
    // Until the edge is there.
    assertEquals(20f, offset(100, last = 11, cursor = 11))
    // The cursor on an empty line under the text counts as text.
    assertEquals(20f, offset(100, last = 5, cursor = 11))
  }

  @Test
  fun theCursorNeverLeavesAtTheTop() {
    // An editor at the top of its file, its status line at the bottom.
    assertEquals(0f, offset(100, last = 19, cursor = 0))
    assertEquals(30f, offset(100, last = 19, cursor = 3))
  }

  @Test
  fun itFollowsTheKeyboardDownAgain() {
    assertEquals(-95f, offset(300, last = 19, cursor = 19))
    // Not when there's room under it already.
    assertEquals(0f, offset(300, last = 2, cursor = 2))
  }

  @Test
  fun theLastRowWithAnythingOnIt() {
    val grid = Grid(rows = 6)
    assertEquals(-1, grid.painter.lastFilledRow)
    for (row in 0..5) grid.draw(row, cells("  "))
    assertEquals(-1, grid.painter.lastFilledRow)
    grid.draw(1, cells("$ "))
    assertEquals(1, grid.painter.lastFilledRow)
    // A bar without text is something too.
    grid.draw(4, cells("  ", bg = 0xFF0000FF.toInt()))
    assertEquals(4, grid.painter.lastFilledRow)
    // Scrolled up by three: what row 4 showed is on row 1.
    grid.painter.keepRows()
    grid.painter.moveRow(4, 1, -1, -1)
    grid.draw(4, cells(""))
    assertEquals(1, grid.painter.lastFilledRow)
  }
}
