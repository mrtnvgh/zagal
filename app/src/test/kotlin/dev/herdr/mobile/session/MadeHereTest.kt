package dev.herdr.mobile.session

import dev.herdr.mobile.agent
import dev.herdr.mobile.snapshot
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class MadeHereTest {
    @Test
    fun onlyWhatThisPhoneMadeAndOnlyOnce() {
        val made = MadeHere()
        made.add("a t1")
        assertFalse(made.take("a t2"))
        assertTrue(made.take("a t1"))
        // Shown again later, it's as any other: only watched.
        assertFalse(made.take("a t1"))
        made.add("a t3")
        made.clear()
        assertFalse(made.take("a t3"))
    }

    @Test
    fun aTerminalJustMadeIsWaitedForButNotForever() = runBlocking {
        val session = MutableStateFlow(Session())
        val waiting = launch(Dispatchers.Unconfined) { session.awaitListed("a t1") }
        assertTrue(waiting.isActive)
        session.value = merge(listOf(Host("a", "dev", "alpha.test") to snapshot(agent("t1", null))), idle = false)
        assertTrue(waiting.isCompleted)
        session.awaitListed("a t2", timeoutMs = 1)
    }
}
