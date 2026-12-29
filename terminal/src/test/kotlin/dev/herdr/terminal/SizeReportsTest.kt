package dev.herdr.terminal

import org.junit.Test
import kotlin.test.assertEquals

class SizeReportsTest {
  /** A clock turned by hand. */
  private class ManualTimer : SizeReports.Timer {
    private var now = 0L
    private var due: Pair<Long, () -> Unit>? = null
    val pending get() = due != null

    override fun start(delayMs: Long, task: () -> Unit) {
      due = now + delayMs to task
    }

    override fun cancel() {
      due = null
    }

    fun pass(ms: Long) {
      now += ms
      val (at, task) = due ?: return
      if (at > now) return
      due = null
      task()
    }
  }

  private val timer = ManualTimer()

  /** The sizes the grid here took, and those the program was told. */
  private val grid = mutableListOf<Pair<Int, Int>>()
  private val sent = mutableListOf<Pair<Int, Int>>()
  private val reports = SizeReports(timer, { cols, rows -> grid += cols to rows }) { cols, rows -> sent += cols to rows }

  private fun quiet() = timer.pass(SizeReports.QUIET_MS)

  private fun assertBoth(vararg sizes: Pair<Int, Int>) {
    assertEquals(sizes.toList(), grid, "the grid's")
    assertEquals(sizes.toList(), sent, "the program's")
  }

  @Test
  fun theFirstAtOnceThenEachOnceItSettles() {
    reports.laidOut(80, 24)
    assertBoth(80 to 24)
    reports.laidOut(80, 12)
    assertEquals(80 to 12, reports.laid)
    timer.pass(SizeReports.QUIET_MS - 1)
    assertBoth(80 to 24)
    timer.pass(1)
    assertBoth(80 to 24, 80 to 12)
    quiet()
    assertBoth(80 to 24, 80 to 12)
  }

  @Test
  fun theFirstIsAtOnceEvenWhileTheKeyboardMoves() {
    reports.layoutMoving = true
    reports.laidOut(80, 24)
    assertBoth(80 to 24)
  }

  @Test
  fun anAnimationIsOneResize() {
    reports.laidOut(80, 40)
    // The bar steps aside (taller), then the keyboard slides in: 20 frames.
    reports.laidOut(80, 44)
    for (frame in 1..20) {
      timer.pass(16)
      reports.laidOut(80, 44 - frame)
    }
    assertBoth(80 to 40)
    quiet()
    assertBoth(80 to 40, 80 to 24)
  }

  @Test
  fun thereAndBackChangesNeither() {
    reports.laidOut(80, 24)
    for (between in listOf(80 to 12, 80 to 30, 40 to 24)) {
      reports.laidOut(between.first, between.second)
      timer.pass(100)
      reports.laidOut(80, 24)
      assertEquals(false, timer.pending)
      quiet()
    }
    assertBoth(80 to 24)
  }

  @Test
  fun aPauseWhileTheKeyboardIsHeldIsNotItsEnd() {
    reports.laidOut(80, 40)
    reports.layoutMoving = true
    reports.laidOut(80, 30)
    timer.pass(10 * SizeReports.QUIET_MS)
    reports.laidOut(80, 20)
    timer.pass(10 * SizeReports.QUIET_MS)
    assertBoth(80 to 40)
    reports.layoutMoving = false
    timer.pass(SizeReports.QUIET_MS - 1)
    assertBoth(80 to 40)
    timer.pass(1)
    assertBoth(80 to 40, 80 to 20)
  }

  @Test
  fun oneThatWaitedWhenItStartsToMoveWaitsForItsEnd() {
    reports.laidOut(80, 40)
    reports.laidOut(80, 38)
    timer.pass(16)
    reports.layoutMoving = true
    assertEquals(false, timer.pending)
    quiet()
    assertBoth(80 to 40)
    reports.layoutMoving = false
    quiet()
    assertBoth(80 to 40, 80 to 38)
  }

  @Test
  fun aBackSwipeLetGoWhereItBeganChangesNeither() {
    reports.laidOut(80, 20)
    reports.layoutMoving = true
    reports.laidOut(80, 30)
    quiet()
    reports.laidOut(80, 20)
    reports.layoutMoving = false
    assertEquals(false, timer.pending)
    quiet()
    assertBoth(80 to 20)
  }

  @Test
  fun aPinchSettlesOnceLetGo() {
    reports.laidOut(80, 40)
    reports.pinching = true
    reports.laidOut(70, 35)
    quiet()
    reports.laidOut(60, 30)
    quiet()
    assertBoth(80 to 40)
    reports.pinching = false
    // As the view does, rather than wait.
    reports.settle()
    assertBoth(80 to 40, 60 to 30)
    quiet()
    assertBoth(80 to 40, 60 to 30)
  }

  @Test
  fun bothHaveToLetGo() {
    reports.laidOut(80, 40)
    reports.layoutMoving = true
    reports.pinching = true
    reports.laidOut(60, 30)
    reports.pinching = false
    quiet()
    assertBoth(80 to 40)
    reports.layoutMoving = false
    quiet()
    assertBoth(80 to 40, 60 to 30)
  }

  @Test
  fun theSameSizeAgainIsNotAChange() {
    reports.laidOut(80, 24)
    // A new font that lands on the same grid.
    reports.laidOut(80, 24)
    assertEquals(false, timer.pending)
    reports.laidOut(80, 12)
    timer.pass(100)
    // Nor does it put off one that waits.
    reports.laidOut(80, 12)
    timer.pass(50)
    assertBoth(80 to 24, 80 to 12)
  }

  @Test
  fun watchingKeepsTheOneWaitingFromTheProgram() {
    reports.laidOut(80, 24)
    reports.laidOut(80, 12)
    reports.observeOnly = true
    quiet()
    assertEquals(listOf(80 to 24), sent)
    // The grid here still follows.
    assertEquals(listOf(80 to 24, 80 to 12), grid)
  }

  @Test
  fun aViewThatsGoneSendsNothing() {
    reports.laidOut(80, 24)
    reports.laidOut(80, 12)
    reports.cancel()
    assertEquals(false, timer.pending)
    quiet()
    assertBoth(80 to 24)
  }

  @Test
  fun watchingKeepsThemBackUntilItEnds() {
    reports.observeOnly = true
    reports.laidOut(80, 24)
    reports.laidOut(120, 10)
    quiet()
    assertEquals(emptyList(), sent)
    assertEquals(listOf(80 to 24, 120 to 10), grid)
    // Taking over doesn't wait.
    reports.observeOnly = false
    assertEquals(listOf(120 to 10), sent)
    reports.laidOut(80, 24)
    quiet()
    assertEquals(listOf(120 to 10, 80 to 24), sent)
  }

  @Test
  fun takingOverSettlesTheGridTooAtOnce() {
    reports.observeOnly = true
    reports.laidOut(80, 24)
    reports.laidOut(60, 20)
    reports.observeOnly = false
    assertEquals(listOf(80 to 24, 60 to 20), grid)
    assertEquals(listOf(60 to 20), sent)
    assertEquals(false, timer.pending)
  }

  @Test
  fun takingOverAtTheSizeItHasSendsNothing() {
    reports.observeOnly = true
    reports.laidOut(60, 20)
    reports.attachedAt(120, 40)
    reports.laidOut(120, 40)
    reports.observeOnly = false
    quiet()
    assertEquals(emptyList(), sent)
    assertEquals(listOf(60 to 20, 120 to 40), grid)
  }

  @Test
  fun takingOverAgainSendsTheSizeItHadBefore() {
    reports.laidOut(80, 24)
    // Meanwhile the program went back to its own size.
    reports.observeOnly = true
    reports.observeOnly = false
    assertEquals(listOf(80 to 24, 80 to 24), sent)
    assertEquals(listOf(80 to 24), grid)
  }

  @Test
  fun nothingToSendBeforeALayout() {
    reports.observeOnly = true
    reports.observeOnly = false
    reports.attachedAt(80, 24)
    reports.settle()
    assertBoth()
  }

  @Test
  fun aSizeLaidOutByTheResizeItselfSettlesNext() {
    // The host fits a watched terminal's font to the grid it's told of.
    val taken = mutableListOf<Pair<Int, Int>>()
    lateinit var fitting: SizeReports
    fitting = SizeReports(timer, { cols, rows -> taken += cols to rows; if (cols == 80) fitting.laidOut(120, 40) }) { _, _ -> }
    fitting.observeOnly = true
    fitting.laidOut(80, 24)
    assertEquals(120 to 40, fitting.laid)
    quiet()
    assertEquals(listOf(80 to 24, 120 to 40), taken)
    assertEquals(false, timer.pending)
  }

  /** As the app's: reports go nowhere until there's a stream. */
  private class Attaching(timer: ManualTimer) {
    var live = false
    val got = mutableListOf<Pair<Int, Int>>()
    val reports = SizeReports(timer, { _, _ -> }) { cols, rows -> if (live) got += cols to rows }

    fun attached(cols: Int, rows: Int) {
      live = true
      reports.attachedAt(cols, rows)
    }
  }

  @Test
  fun attachedAtTheGridsSizeSendsNothing() {
    val a = Attaching(timer)
    a.reports.laidOut(80, 24)
    a.attached(80, 24)
    quiet()
    assertEquals(emptyList(), a.got)
  }

  @Test
  fun aResizeWhileAttachingIsSentOnceLive() {
    val a = Attaching(timer)
    a.reports.laidOut(80, 24)
    a.reports.laidOut(80, 12)
    // Settled, and lost: there's no stream yet.
    quiet()
    a.attached(80, 24)
    assertEquals(listOf(80 to 12), a.got)
    quiet()
    assertEquals(1, a.got.size)
  }

  @Test
  fun aResizeStillGoingWhenAttachedWaitsForItsEnd() {
    val a = Attaching(timer)
    a.reports.laidOut(80, 24)
    a.reports.laidOut(80, 18)
    a.attached(80, 24)
    timer.pass(16)
    a.reports.laidOut(80, 12)
    assertEquals(emptyList(), a.got)
    quiet()
    assertEquals(listOf(80 to 12), a.got)
  }

  @Test
  fun attachedWhileTheKeyboardMovesWaitsForItsEnd() {
    val a = Attaching(timer)
    a.reports.laidOut(80, 24)
    a.reports.layoutMoving = true
    a.reports.laidOut(80, 18)
    a.attached(80, 24)
    a.reports.laidOut(80, 12)
    quiet()
    assertEquals(emptyList(), a.got)
    a.reports.layoutMoving = false
    quiet()
    assertEquals(listOf(80 to 12), a.got)
  }
}
