// One host's connection. An attempt owns all it opens for as long as it runs:
// opening it, using it, and waiting for it to drop are one coroutine, so
// cancelling it closes what it had, and nothing an old attempt leaves behind
// (its connection dropping, a late failure) reaches the one that replaced it.

package dev.herdr.mobile.session

import dev.herdr.ssh.KeyUnreadableException
import dev.herdr.ssh.Refused
import dev.herdr.ssh.Seen
import herdr.core.Client
import herdr.core.ConnectionState
import herdr.core.Duplex
import herdr.core.MismatchError
import herdr.core.connect
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Runs one attempt at a time, again with backoff while it asks for it. Used from the scope's one thread. */
internal class Dialer(
    private val scope: CoroutineScope,
    /**
     * Connects and stays until the connection is gone, calling `up` once it's
     * in use. True to try again, false when trying again wouldn't help.
     */
    private val attempt: suspend (up: () -> Unit) -> Boolean,
) {
    enum class Phase { Off, Trying, Up, Waiting }

    private val _phase = MutableStateFlow(Phase.Off)
    val phase: StateFlow<Phase> = _phase

    private var job: Job? = null
    private var run = 0

    /** Tries now, in place of whatever is going on. */
    fun restart() {
        job?.cancel()
        val mine = ++run
        fun say(phase: Phase) {
            if (mine == run) _phase.value = phase
        }
        say(Phase.Trying)
        job = scope.launch {
            var failures = 0
            while (true) {
                say(Phase.Trying)
                val again = attempt {
                    failures = 0
                    say(Phase.Up)
                }
                if (!again) break
                say(Phase.Waiting)
                // 1s, 2s, 4s … up to 30s.
                delay(minOf(30_000L, 1000L shl minOf(failures++, 15)))
            }
            say(Phase.Off)
        }
    }

    /** Tries now if nothing is up or being tried. */
    fun wake() {
        if (_phase.value == Phase.Off || _phase.value == Phase.Waiting) restart()
    }

    fun stop() {
        run++
        job?.cancel()
        _phase.value = Phase.Off
    }
}

/** A failure trying again won't fix: it waits on you. */
internal fun waitsOnYou(e: Throwable?) = e is Refused || e is MismatchError || e is KeyUnreadableException

/** What a link needs from outside: SSH in the app, fakes in tests. */
internal interface Dial {
    suspend fun open(host: Host): Duplex
    suspend fun probe(host: Host): Seen
    suspend fun takesPassword(host: Host): Boolean

    /** The phone's key can't be opened: it's every host's problem. */
    fun keyUnreadable(e: KeyUnreadableException)
}

/** One host: its SSH connection, its client and its core session, retried with backoff. */
internal class Link(
    val id: String,
    private val host: () -> Host?,
    private val dial: Dial,
    private val localNetwork: StateFlow<Boolean>,
    scope: CoroutineScope,
    /** Closing writes to the socket. */
    private val io: CoroutineDispatcher = Dispatchers.IO,
) {
    val core = herdr.core.Session(scope)
    val client = MutableStateFlow<Client?>(null)
    val problem = MutableStateFlow<Throwable?>(null)
    val probe = MutableStateFlow<Probe?>(null)
    val password = MutableStateFlow<Boolean?>(null)

    private val dialer = Dialer(scope, ::attempt)
    val phase: StateFlow<Dialer.Phase> = dialer.phase
    private var closed = false

    /** Connects now, dropping the connection in hand. */
    fun reconnect() {
        if (closed) return
        client.value = null
        problem.value = null
        // Asked again if the key's still refused: the host's setup may have changed.
        password.value = null
        dialer.restart()
    }

    /**
     * The app is in front again, or there's a network: a link that's down
     * tries now, unless it waits on you (a new host's key to trust, a key to
     * install, a changed host key): trying again would only spend a login attempt.
     */
    fun wake() {
        if (!closed && !waiting) dialer.wake()
    }

    /** The phone is on another network: the connection in hand is dead, or soon will be. */
    fun redial() {
        if (closed || waiting) return
        client.value = null
        dialer.restart()
    }

    private val waiting get() = probe.value is Probe.Got || waitsOnYou(problem.value)

    fun close() {
        closed = true
        dialer.stop()
        client.value = null
        core.dispose()
    }

    private suspend fun attempt(up: () -> Unit): Boolean {
        val host = host() ?: return false
        // Blocked by Android: waits for the permission (Live wakes it), no retries.
        if (!localNetwork.value && isLocal(host.host)) {
            problem.value = LocalNetworkBlocked()
            return false
        }
        // Allowed now; a new host's key fetch doesn't clear problems itself.
        if (problem.value is LocalNetworkBlocked) problem.value = null
        if (host.hostKey == null) {
            probe(host)
            return false
        }
        try {
            stay(host, up)
            return true
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            // Replaced meanwhile: its failure is nobody's news.
            currentCoroutineContext().ensureActive()
            problem.value = e
            if (e is Refused.Key) askPassword(host)
            if (e is KeyUnreadableException) dial.keyUnreadable(e)
            return !waitsOnYou(e)
        }
    }

    /** Connects, and returns once the connection is lost. However it ends, the connection is closed. */
    private suspend fun stay(host: Host, up: () -> Unit) {
        core.connecting()
        val duplex = dial.open(host)
        var mine: Client? = null
        try {
            val next = connect(duplex)
            mine = next
            core.use(next)
            problem.value = null
            client.value = next
            up()
            next.state.first { it == ConnectionState.Lost }
        } finally {
            // Only its own: a newer attempt may have put its client there.
            mine?.let { client.compareAndSet(it, null) }
            withContext(NonCancellable + io) { duplex.close() }
        }
    }

    // Whether the key can be installed with a password from here, or by hand only.
    private suspend fun askPassword(host: Host) {
        if (password.value != null) return
        password.value = try {
            dial.takesPassword(host)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            false
        }
    }

    private suspend fun probe(host: Host) {
        if (probe.value is Probe.Got) return
        probe.value = Probe.Fetching
        probe.value = try {
            Probe.Got(dial.probe(host))
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Probe.Failed(e.reason)
        }
    }
}
