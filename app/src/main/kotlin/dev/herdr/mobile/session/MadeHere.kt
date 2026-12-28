// The terminals this phone just made. One of those has no other screen whose
// size it would lose, so it opens fitted to this one, ready to type in; every
// other terminal is only watched until you take it over (ui/TerminalHost.kt).

package dev.herdr.mobile.session

import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeoutOrNull

/** App-wide addresses, each until it's first shown. On the main thread, all of it. */
class MadeHere {
    private val waiting = HashSet<String>()

    fun add(address: String) {
        waiting += address
    }

    /** Whether it was made here and not shown yet: true once. */
    fun take(address: String): Boolean = waiting.remove(address)

    /** The app is out of sight: what's opened later is only watched, as any other. */
    fun clear() = waiting.clear()
}

/** Until a terminal just made is listed: its host's reply can come before the news of it, and a screen can't show it yet. */
suspend fun StateFlow<Session>.awaitListed(address: String, timeoutMs: Long = 5_000) {
    withTimeoutOrNull(timeoutMs) { first { s -> s.terminals.any { it.address == address } } }
}
