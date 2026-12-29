package dev.herdr.mobile.ui

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class SoftKeyboardTest {
    private val full = 800

    /** How long an attach that starts now waits (ms). */
    private suspend fun TestScope.waits(keyboard: SoftKeyboard): Long {
        val from = currentTime
        keyboard.settled()
        return currentTime - from
    }

    /** It slides from one height to another, a frame at a time, `after` ms from now. */
    private fun TestScope.slide(keyboard: SoftKeyboard, from: Int, to: Int, after: Long, frames: Int = 18) = launch {
        delay(after)
        for (i in 0..frames) {
            keyboard.moved(from + (to - from) * i / frames, to)
            if (i < frames) delay(16)
        }
    }

    @Test
    fun stillItIsNotWaitedFor() = runTest {
        val keyboard = SoftKeyboard(backgroundScope)
        assertEquals(0, waits(keyboard))
        keyboard.moved(full, full)
        assertEquals(0, waits(keyboard))
        // Asked for what it already is.
        keyboard.asked(open = true)
        assertTrue(keyboard.still)
        assertEquals(0, waits(keyboard))
    }

    @Test
    fun askedToOpenItIsWaitedForUntilItIsUp() = runTest {
        val keyboard = SoftKeyboard(backgroundScope)
        keyboard.asked(open = true)
        assertFalse(keyboard.still)
        // The layout isn't moving yet.
        assertFalse(keyboard.moving)
        slide(keyboard, 0, full, after = 60)
        assertEquals(60 + 18 * 16 + SoftKeyboard.LAYOUT_MS, waits(keyboard))
        assertTrue(keyboard.still)
    }

    @Test
    fun askedToCloseForAnotherTerminalItIsWaitedForUntilItIsGone() = runTest {
        val keyboard = SoftKeyboard(backgroundScope)
        keyboard.moved(full, full)
        // It still stands there, settled, when the next one would attach.
        keyboard.asked(open = false)
        slide(keyboard, full, 0, after = 40)
        assertEquals(40 + 18 * 16 + SoftKeyboard.LAYOUT_MS, waits(keyboard))
    }

    @Test
    fun oneThatNeverOpensIsGivenUp() = runTest {
        val keyboard = SoftKeyboard(backgroundScope)
        keyboard.asked(open = true)
        // From when it was asked, not from when the attach got to it.
        delay(100)
        assertEquals(SoftKeyboard.START_MS - 100 + SoftKeyboard.LAYOUT_MS, waits(keyboard))
        assertEquals(0, waits(keyboard))
    }

    @Test
    fun oneHeldOnTheWayIsNotWaitedForLong() = runTest {
        val keyboard = SoftKeyboard(backgroundScope)
        keyboard.moved(full / 2, full)
        assertTrue(keyboard.moving)
        assertEquals(SoftKeyboard.MAX_MS, waits(keyboard))
        assertTrue(keyboard.moving)
    }

    @Test
    fun askedToOpenWhileItClosesItIsWaitedForUntilItIsUp() = runTest {
        val keyboard = SoftKeyboard(backgroundScope)
        keyboard.moved(full / 2, 0)
        keyboard.asked(open = true)
        launch {
            delay(50)
            // Gone, but it's to come back.
            keyboard.moved(0, 0)
            delay(50)
            keyboard.moved(full, full)
        }
        assertEquals(100 + SoftKeyboard.LAYOUT_MS, waits(keyboard))
    }

    @Test
    fun askedOtherwiseMeanwhileTheLastCounts() = runTest {
        val keyboard = SoftKeyboard(backgroundScope)
        keyboard.asked(open = true)
        val waited = async { waits(keyboard) }
        delay(20)
        // Back to watching before it came.
        keyboard.asked(open = false)
        assertTrue(keyboard.still)
        assertEquals(20 + SoftKeyboard.LAYOUT_MS, waited.await())
        // The first one's end doesn't cut a later one short.
        keyboard.asked(open = true)
        delay(SoftKeyboard.START_MS - 1)
        runCurrent()
        assertFalse(keyboard.still)
    }
}
