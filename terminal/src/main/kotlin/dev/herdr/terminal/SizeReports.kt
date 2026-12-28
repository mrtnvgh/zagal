package dev.herdr.terminal

/**
 * The grid's size, on its way to the program. Watching only ([observeOnly])
 * it's kept back: the grid here follows the layout, the program's terminal
 * stays the size its own viewer gave it.
 */
internal class SizeReports(private val report: (cols: Int, rows: Int) -> Unit) {
  private var size: Pair<Int, Int>? = null

  var observeOnly = false
    set(value) {
      if (field == value) return
      field = value
      // Taking over: the program gets this grid's size, changed meanwhile or not,
      // as it never had it from here.
      if (!value) size?.let { (cols, rows) -> report(cols, rows) }
    }

  /** The grid was laid out at this size. */
  fun laidOut(cols: Int, rows: Int) {
    size = cols to rows
    if (!observeOnly) report(cols, rows)
  }
}
