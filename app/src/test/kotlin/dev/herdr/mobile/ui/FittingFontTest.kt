package dev.herdr.mobile.ui

import kotlin.math.ceil
import kotlin.math.roundToInt
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class FittingFontTest {
    @Test
    fun aWatchedTerminalIsDrawnSmallEnoughToShowAllOfIt() {
        // Half as many columns as it needs: half the font.
        assertEquals(6f, fittingFont(12f, 60 to 80, 120 to 40, 12f))
        // Its rows count too.
        assertEquals(6f, fittingFont(12f, 60 to 20, 60 to 40, 12f))
        // Never bigger than your own size, nor smaller than the view draws.
        assertEquals(12f, fittingFont(6f, 200 to 100, 80 to 24, 12f))
        assertEquals(LEAST_FONT, fittingFont(12f, 40 to 80, 400 to 40, 12f))
    }

    /**
     * Android's monospace on 1080×1947 px at density 3: its advance (0.6 em)
     * and its height (1.17 em) in whole pixels, as the view measures them.
     */
    private fun phoneGrid(dp: Float): Pair<Int, Int> {
        val px = dp * 3
        return 1080 / (px * 1229 / 2048).roundToInt() to 1947 / ceil(px * 1.171875f).toInt()
    }

    @Test
    fun fittingAgainChangesNothing() {
        // No size makes 91 columns here: 11 px cells make 98, 12 px ones 90.
        val own = 91 to 48
        var drawn = 13f
        var tries = 0
        fun fit(): Pair<Float, Pair<Int, Int>> {
            drawn = fitFont(own, 13f) { dp ->
                tries++
                drawn = dp
                phoneGrid(dp)
            }
            return drawn to phoneGrid(drawn)
        }
        val first = fit()
        assertEquals(98 to 84, first.second)
        assertTrue(tries <= 12, "$tries tries")
        // The largest that shows all of it: one step up is too big.
        assertTrue(phoneGrid(first.first + FONT_STEP).first < own.first)
        repeat(10) { assertEquals(first, fit()) }
    }

    @Test
    fun theFontFitsWhateverTheProgramsSize() {
        for (cols in 20..300) for (rows in 5..150 step 5) {
            val font = fitFont(cols to rows, 13f, ::phoneGrid)
            val (c, r) = phoneGrid(font)
            assertTrue(c >= cols && r >= rows || font == LEAST_FONT, "$cols×$rows at $font: $c×$r")
            if (font < 13f) {
                val (c1, r1) = phoneGrid(font + FONT_STEP)
                assertTrue(c1 < cols || r1 < rows, "$cols×$rows could be bigger than $font")
            }
        }
    }

    @Test
    fun yourOwnSizeWhenItFitsOrNothingIsLaidOut() {
        assertEquals(13f, fitFont(40 to 20, 13f, ::phoneGrid))
        assertEquals(13f, fitFont(91 to 48, 13f) { null })
        assertEquals(LEAST_FONT, fitFont(1000 to 48, 13f, ::phoneGrid))
    }
}
