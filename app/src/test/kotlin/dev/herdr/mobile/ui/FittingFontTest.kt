package dev.herdr.mobile.ui

import kotlin.test.Test
import kotlin.test.assertEquals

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
}
