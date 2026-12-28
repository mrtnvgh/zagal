package dev.herdr.terminal

import org.junit.Test
import kotlin.test.assertEquals

class SizeReportsTest {
  private val sent = mutableListOf<Pair<Int, Int>>()
  private val reports = SizeReports { cols, rows -> sent += cols to rows }

  @Test
  fun everySizeByDefault() {
    reports.laidOut(80, 24)
    reports.laidOut(80, 12)
    assertEquals(listOf(80 to 24, 80 to 12), sent)
  }

  @Test
  fun watchingKeepsThemBackUntilItEnds() {
    reports.observeOnly = true
    reports.laidOut(80, 24)
    reports.laidOut(120, 10)
    assertEquals(emptyList(), sent)
    reports.observeOnly = false
    assertEquals(listOf(120 to 10), sent)
    reports.laidOut(80, 24)
    assertEquals(listOf(120 to 10, 80 to 24), sent)
  }

  @Test
  fun nothingToSendBeforeALayout() {
    reports.observeOnly = true
    reports.observeOnly = false
    assertEquals(emptyList(), sent)
  }
}
