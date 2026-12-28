// A link over fake cores: its connections are in memory, its timing is real.

package dev.herdr.mobile.session

import dev.herdr.ssh.KeyUnreadableException
import dev.herdr.ssh.Seen
import herdr.core.Client
import herdr.core.ConnectionState
import herdr.core.Duplex
import herdr.core.FakeCore
import herdr.core.FakeHerdr
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotSame
import kotlin.test.assertNull
import kotlin.test.assertSame

class LinkTest {
    // One thread, as the app's main one.
    private val main = Executors.newSingleThreadExecutor().asCoroutineDispatcher()
    private val scope = CoroutineScope(main + SupervisorJob())

    @AfterTest
    fun stop() {
        scope.cancel()
        main.close()
    }

    private inner class Connection {
        val core = FakeCore(
            scope,
            FakeHerdr().handlers.apply {
                put("machine.list") { buildJsonObject { put("machines", JsonArray(emptyList())) } }
                put("events.subscribe") {
                    if (broken) throw herdr.core.fault("broken")
                    buildJsonObject {
                        put("channel", 1)
                        put("terminals", JsonArray(emptyList()))
                    }
                }
            },
        )
        val closes = AtomicInteger()
        val duplex = object : Duplex by core.duplex {
            override fun close() {
                closes.incrementAndGet()
                core.duplex.close()
            }
        }
    }

    private var broken = false
    private val made = CopyOnWriteArrayList<Connection>()
    private var gate: CompletableDeferred<Unit>? = null
    private var failure: Exception? = null
    private val opens = AtomicInteger()
    private val keyProblems = AtomicInteger()

    private val dial = object : Dial {
        override suspend fun open(host: Host): Duplex {
            opens.incrementAndGet()
            failure?.let { throw it }
            gate?.await()
            return Connection().also { made += it }.duplex
        }

        override suspend fun probe(host: Host) = Seen("key", "SHA256:x", "ssh-ed25519")
        override suspend fun takesPassword(host: Host) = false
        override fun keyUnreadable(e: KeyUnreadableException) {
            keyProblems.incrementAndGet()
        }
    }

    private val host = Host(id = "dev@alpha.test:22", user = "dev", host = "alpha.test", hostKey = "key")
    private val link = Link(host.id, { host }, dial, MutableStateFlow(true), scope, main)

    private fun test(block: suspend () -> Unit) = runBlocking { withTimeout(20_000) { block() } }
    private suspend fun onMain(block: () -> Unit) = withContext(main) { block() }
    private suspend fun up(other: Client? = null): Client = link.client.filterNotNull().first { it !== other }
    private suspend fun phase(p: Dialer.Phase) = link.phase.first { it == p }

    /** Longer than the first retry's wait: whatever would come late has. */
    private suspend fun settle() = delay(1500)

    @Test
    fun reconnectingByHandIsNotUndoneByTheConnectionItDrops() = test {
        onMain { link.reconnect() }
        val first = up()
        onMain { link.reconnect() }
        val second = up(first)
        settle()
        // The old one's drop neither cancelled the new one nor started a third.
        assertSame(second, link.client.value)
        assertEquals(ConnectionState.Connected, second.state.value)
        assertEquals(Dialer.Phase.Up, link.phase.value)
        assertEquals(listOf(1, 0), made.map { it.closes.get() })
    }

    @Test
    fun aDroppedConnectionIsClosedAndRetried() = test {
        onMain { link.reconnect() }
        val first = up()
        made[0].core.drop()
        assertNotSame(first, up(first))
        assertEquals(listOf(1, 0), made.map { it.closes.get() })
    }

    @Test
    fun reconnectingWhileItWaitsToRetryLeavesOneConnection() = test {
        onMain { link.reconnect() }
        val first = up()
        made[0].core.drop()
        phase(Dialer.Phase.Waiting)
        onMain { link.reconnect() }
        val second = up(first)
        settle()
        assertSame(second, link.client.value)
        assertEquals(2, opens.get())
    }

    @Test
    fun aReplacedLoginStillOpeningLeavesNothingBehind() = test {
        gate = CompletableDeferred()
        onMain { link.reconnect() }
        while (opens.get() == 0) delay(5)
        gate = null
        onMain { link.reconnect() }
        up()
        settle()
        assertEquals(1, made.size)
        assertEquals(0, made[0].closes.get())
    }

    @Test
    fun aConnectionThatFailsAfterItOpenedIsClosed() = test {
        broken = true
        onMain { link.reconnect() }
        phase(Dialer.Phase.Waiting)
        assertEquals(1, made[0].closes.get())
        assertNull(link.client.value)
        broken = false
        up()
        assertNull(link.problem.value)
    }

    @Test
    fun aKeyThatCantBeOpenedIsNotRetried() = test {
        failure = KeyUnreadableException(IllegalStateException("no key"))
        onMain { link.reconnect() }
        phase(Dialer.Phase.Off)
        settle()
        // Nor when the app comes back or the network changes: only when you say so.
        onMain {
            link.wake()
            link.redial()
        }
        settle()
        assertEquals(1, opens.get())
        assertEquals(1, keyProblems.get())
        failure = null
        onMain { link.reconnect() }
        up()
        assertNull(link.problem.value)
    }

    @Test
    fun anotherNetworkConnectsAgainAtOnce() = test {
        onMain { link.reconnect() }
        val first = up()
        // In front again: what's up stays.
        onMain { link.wake() }
        assertSame(first, link.client.value)
        onMain { link.redial() }
        withTimeout(900) { up(first) }
        assertEquals(1, made[0].closes.get())
    }

    @Test
    fun closedForGood() = test {
        onMain { link.reconnect() }
        up()
        onMain {
            link.close()
            link.reconnect()
        }
        settle()
        assertEquals(1, opens.get())
        assertNull(link.client.value)
    }

    @Test
    fun onlyAnotherNetworkRedials() {
        val s = NetworkSwitch()
        assertEquals(
            listOf(NetworkMove.Wake, NetworkMove.None, NetworkMove.Wake, NetworkMove.Redial, NetworkMove.None, NetworkMove.Redial),
            listOf(1L, null, 1L, 2L, null, 3L).map(s::to),
        )
    }
}
