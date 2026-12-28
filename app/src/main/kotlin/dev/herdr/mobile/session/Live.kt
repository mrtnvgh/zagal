// The live session: one link per host (SSH, `hc connect`, its own herdr.core
// session), every host the phone has and hasn't switched off connected at
// once, merged into what the screens draw. Dropping is normal (sleep, network
// change): each link reconnects with backoff, and all of them at once when the
// app opens or comes back to the front.

package dev.herdr.mobile.session

import dev.herdr.ssh.KeyUnreadableException
import dev.herdr.ssh.PhoneKey
import dev.herdr.ssh.Seen
import dev.herdr.ssh.Ssh
import dev.herdr.ssh.Target
import herdr.core.Client
import herdr.core.Reach
import herdr.core.SessionSnapshot
import herdr.core.machineOf
import herdr.core.memberOf
import herdr.core.qualify
import herdr.core.teamOf
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import herdr.core.Connection as CoreConnection
import herdr.core.Machine as CoreMachine

/** A new host's key, fetched without logging in, for you to check before anything is sent to it. */
sealed interface Probe {
    data object Fetching : Probe
    data class Got(val seen: Seen) : Probe
    data class Failed(val message: String) : Probe
}

/** How one host's link is doing, for Settings. */
data class HostState(
    val connection: CoreConnection = CoreConnection.Idle,
    /** The last failure, until it connects. */
    val problem: Throwable? = null,
    /** Key refused: whether the host takes a password to install it (null while asking). */
    val password: Boolean? = null,
    val probe: Probe? = null,
    /** Its herdr-core's version, once connected. */
    val version: String? = null,
)

/** What went wrong, to show. */
val Throwable.reason: String get() = message ?: toString()

private val Host.target get() = Target(host, port, user)

/** App-wide ids: the host, then the core's own id (`dev@alpha.local:22 beta/t1`). */
fun ref(host: String, id: String) = "$host $id"
fun hostOf(ref: String) = ref.substringBefore(' ')
fun localOf(ref: String) = ref.substringAfter(' ')

private fun stateOf(reach: Reach) = when (reach) {
    Reach.Connected -> MachineState.Connected
    Reach.Connecting -> MachineState.Connecting
    Reach.NeedsLogin, Reach.NeedsUpdate, Reach.Unreachable -> MachineState.Lost
    Reach.Other -> MachineState.Asleep
}

/** What a host is called on screen: `alpha` for `dev@alpha.local`. */
fun shortName(host: Host) = host.host.removeSuffix(".local")

/** How the phone reaches a core: a host's own (`machine` null), or one its host's core names. */
private data class Via(val host: String, val machine: String?)

/**
 * Which way each core shows, by core id: directly when the phone connects to
 * it, else through the first host that reaches it. Names don't say: a host can
 * call a machine whatever it likes (`hc machine add tryol-server --name server`).
 */
private class Ways(snaps: List<Pair<Host, SessionSnapshot>>) {
    private val via = LinkedHashMap<String, Via>()

    /** Cores the phone connects to, by name, for a machine whose core id isn't known. */
    private val direct = HashSet<String>()

    /** Hosts whose core another host already is (the same machine added twice). */
    private val doubles = HashSet<String>()

    init {
        val up = snaps.filter { it.second.connection == CoreConnection.Connected }
        for ((h, s) in up) {
            val core = s.core ?: continue
            direct += core.name
            if (core.id.isNotEmpty() && via.putIfAbsent(core.id, Via(h.id, null)) != null) doubles += h.id
        }
        val far = up.filter { it.first.id !in doubles }
            .flatMap { (h, s) -> s.machines.filter { !it.local && it.id.isNotEmpty() }.map { it to Via(h.id, it.name) } }
        for ((m, way) in far.sortedBy { it.first.state != Reach.Connected }) via.putIfAbsent(m.id, way)
    }

    private fun id(s: SessionSnapshot, machine: String?): String? =
        (if (machine == null) s.core?.id else s.machines.find { !it.local && it.name == machine }?.id)?.ifEmpty { null }

    /** Whether `machine` shows as `h`'s, not some other way. */
    fun shown(h: Host, s: SessionSnapshot, machine: String?): Boolean {
        if (h.id in doubles) return false
        // A host that's down keeps its row, to connect it again from.
        if (machine == null && s.connection != CoreConnection.Connected) return true
        val id = id(s, machine) ?: return machine == null || machine !in direct
        return (via[id] ?: return true) == Via(h.id, machine)
    }

    /** An address as `h`'s core says it, app-wide: the same whichever host names it. */
    fun ref(h: Host, s: SessionSnapshot, address: String): String {
        val machine = machineOf(address)
        // One this core has no name for stays under its core's id, which another host may know.
        val way = via[id(s, machine) ?: machine] ?: return ref(h.id, address)
        return ref(way.host, qualify(address.substringAfterLast('/'), way.machine))
    }

    /** See [Terminal.uid]; a core whose id isn't known goes by the way there. */
    fun uid(h: Host, s: SessionSnapshot, address: String): String {
        val machine = machineOf(address)
        return "${id(s, machine) ?: ref(h.id, machine.orEmpty())}/${address.substringAfterLast('/')}"
    }
}

/**
 * Every host's snapshot as one session. A machine the phone reaches several
 * ways shows once: directly if it can. Teams are put together here, across
 * hosts: a helper started on, or moved to, another machine is still its lead's.
 */
internal fun merge(snaps: List<Pair<Host, SessionSnapshot>>, idle: Boolean): Session {
    val ways = Ways(snaps)
    val states = snaps.map { it.second.connection }
    fun CoreMachine.label(h: Host, s: SessionSnapshot) = if (local) s.core?.name ?: shortName(h) else name
    val machines = snaps.flatMap { (h, s) ->
        // Every machine is reached through its host's link: while that's down, so are they.
        val link = when (s.connection) {
            CoreConnection.Connected -> null
            CoreConnection.Lost -> MachineState.Lost
            else -> MachineState.Connecting
        }
        s.machines.filter { ways.shown(h, s, if (it.local) null else it.name) }.map {
            Machine(
                host = h.id,
                name = if (it.local) null else it.name,
                label = it.label(h, s),
                state = link ?: if (it.local) MachineState.Connected else stateOf(it.state),
                // While the host's link is down, that's the news, not the machine.
                problem = it.reason.takeIf { _ -> link == null && !it.local },
                since = it.sinceMs.takeIf { _ -> link == null && !it.local },
            )
        }
    }
    val several = machines.size > 1
    val spaces = snaps.flatMap { (h, s) ->
        s.spaces.withIndex().filter { ways.shown(h, s, it.value.machine) }.map { (i, sp) ->
            Space(
                id = ref(h.id, sp.id),
                host = h.id,
                name = sp.name,
                machine = sp.machine,
                // The desktop's own choice lives in its app state, not the core.
                avatar = i,
                tabs = sp.tabs.map { Tab(ref(h.id, it.id), it.name, it.terminals.map { t -> ways.ref(h, s, t) }) },
                given = sp.given,
                folder = sp.folder,
            )
        }
    }
    // Where a layout puts a terminal that shows as another host's.
    val places = spaces.flatMap { sp -> sp.tabs.flatMap { tab -> tab.terminals.map { it to (sp.id to tab.id) } } }.toMap()
    val live = snaps.flatMap { (h, s) ->
        val away = s.machines.filter { !it.local && it.state != Reach.Connected }.mapTo(HashSet()) { it.name }
        s.terminals.filter { ways.shown(h, s, it.machine) }.map { t ->
            val address = ref(h.id, t.address)
            val place = places[address].takeIf { t.space == null }
            val shown = Terminal(
                address = address,
                host = h.id,
                machine = t.machine ?: if (several) s.core?.name ?: shortName(h) else null,
                name = t.agent ?: t.name ?: t.program,
                title = t.detail,
                agent = t.status != null || t.shown.agent || t.attention != null,
                program = t.shown,
                attention = t.attention,
                since = t.statusMs,
                space = t.space?.let { ref(h.id, it) } ?: place?.first,
                tab = t.tab?.let { ref(h.id, it) } ?: place?.second,
                pinned = t.pinned,
                on = t.machine,
                given = t.name,
                parent = t.parent?.let { ways.ref(h, s, it) },
                placed = t.placed || place != null,
                offline = s.connection != CoreConnection.Connected || t.machine in away,
                cwd = t.cwd,
                facts = t.facts,
                alert = t.alert,
                uid = ways.uid(h, s, t.address),
            )
            // What a host that's down last said counts for nothing when another still reaches the machine.
            val stale = s.connection != CoreConnection.Connected && ways.ref(h, s, t.address) != address
            shown to if (stale) null else memberOf(t, address, shown.parent, shown.offline)
        }
    }
    return Session(
        host = when {
            snaps.isEmpty() -> ""
            snaps.size == 1 -> snaps[0].second.core?.name ?: shortName(snaps[0].first)
            else -> "${states.count { it == CoreConnection.Connected }}/${snaps.size} hosts"
        },
        connection = when {
            idle -> Connection.Idle
            states.isNotEmpty() && states.all { it == CoreConnection.Connected } -> Connection.Connected
            states.isEmpty() || states.any { it == CoreConnection.Connecting || it == CoreConnection.Idle } -> Connection.Connecting
            states.any { it == CoreConnection.Connected } -> Connection.Partial
            else -> Connection.Lost
        },
        machines = machines,
        spaces = spaces,
        terminals = live.map { it.first },
        team = teamOf(live.mapNotNull { it.second }),
    )
}

@OptIn(ExperimentalCoroutinesApi::class)
class Live(
    private val store: Store,
    private val key: PhoneKey,
    private val localNetwork: LocalNetwork,
    networks: Networks,
    private val scope: CoroutineScope,
) {
    private val links = MutableStateFlow<Map<String, Link>>(emptyMap())

    private val _keyProblem = MutableStateFlow<KeyUnreadableException?>(null)

    /**
     * The phone's key is there but can't be opened: no host connects until it
     * can ([retryKey]) or you agree to another one (`PhoneKey.regenerate`
     * or `PhoneKey.importKey`, then [keyChanged]). Never retried in a loop.
     */
    val keyProblem: StateFlow<KeyUnreadableException?> = _keyProblem

    private val dial = object : Dial {
        override suspend fun open(host: Host) = Ssh.open(host.target, key, checkNotNull(host.hostKey))
        override suspend fun probe(host: Host) = Ssh.probe(host.target)
        override suspend fun takesPassword(host: Host) = Ssh.takesPassword(host.target, checkNotNull(host.hostKey))
        override fun keyUnreadable(e: KeyUnreadableException) {
            _keyProblem.value = e
        }
    }

    init {
        // Allowed at last: the hosts it blocked connect now.
        scope.launch { localNetwork.allowed.collect { if (it) wake() } }
        // Wi-Fi ↔ mobile: at once, instead of when a keepalive or the backoff notices.
        scope.launch {
            val switch = NetworkSwitch()
            networks.current.collect {
                when (switch.to(it)) {
                    NetworkMove.None -> {}
                    NetworkMove.Wake -> wake()
                    NetworkMove.Redial -> links.value.values.forEach { l -> l.redial() }
                }
            }
        }
        // A link per host that's on, made (and connecting) as hosts are added or switched on.
        scope.launch {
            store.hosts.collect { hosts ->
                val had = links.value
                val want = hosts.filter { !it.off }
                for ((id, l) in had) if (want.none { it.id == id }) l.close()
                links.value = want.associate { h -> h.id to (had[h.id] ?: link(h.id).also { it.reconnect() }) }
                look()
            }
        }
    }

    private fun link(id: String) = Link(id, { store.hosts.value.find { it.id == id } }, dial, localNetwork.allowed, scope)

    // Each link's `each`, as (host id, value) pairs, following hosts coming and going.
    private fun <T> perLink(each: (Link) -> Flow<T>): Flow<List<Pair<String, T>>> = links.flatMapLatest { ls ->
        if (ls.isEmpty()) flowOf(emptyList())
        else combine(ls.values.map { l -> each(l).map { l.id to it } }) { it.toList() }
    }

    // A link that failed (and waits to retry, or on you) counts as lost, not connecting;
    // one dialing again isn't lost because the connection it replaces just closed.
    private fun connection(s: SessionSnapshot, problem: Throwable?, phase: Dialer.Phase) = when {
        s.connection == CoreConnection.Connected -> s.connection
        problem != null -> CoreConnection.Lost
        phase == Dialer.Phase.Trying -> CoreConnection.Connecting
        else -> s.connection
    }

    /** What the screens draw. */
    val session: StateFlow<Session> = combine(
        perLink { l -> combine(l.core.snapshot, l.problem, l.phase) { s, p, ph -> s.copy(connection = connection(s, p, ph)) } },
        store.hosts,
        store.loaded,
    ) { snaps, hosts, loaded ->
        val byId = hosts.associateBy { it.id }
        merge(snaps.mapNotNull { (id, s) -> byId[id]?.let { it to s } }, idle = loaded && hosts.none { !it.off })
    }.stateIn(scope, SharingStarted.Eagerly, Session())

    /** Each host's link, by id, for Settings. */
    val hostStates: StateFlow<Map<String, HostState>> = perLink { l ->
        combine(l.core.snapshot, l.problem, l.probe, l.password, l.phase) { s, p, pr, pw, ph ->
            HostState(connection(s, p, ph), p, password = pw, probe = pr, version = s.core?.version)
        }
    }.map { it.toMap() }.stateIn(scope, SharingStarted.Eagerly, emptyMap())

    /** The host's client while it's connected, for screens that call or attach. */
    fun client(host: String): Flow<Client?> = links.flatMapLatest { it[host]?.client ?: flowOf(null) }

    fun clientNow(host: String): Client? = links.value[host]?.client?.value

    /** Each host's client while it's connected, by host id: one (re)connecting is a new client. */
    val clients: Flow<Map<String, Client?>> = perLink { it.client }.map { it.toMap() }.distinctUntilChanged()

    fun core(host: String): herdr.core.Session? = links.value[host]?.core

    /** Makes the phone's key if there's none yet (the hosts connect as they load). */
    fun boot() {
        scope.launch { readKey() }
    }

    /** Opens the phone's key; false when it can't be ([keyProblem] says why). */
    private suspend fun readKey(): Boolean = try {
        key.publicKey()
        true
    } catch (e: CancellationException) {
        throw e
    } catch (e: KeyUnreadableException) {
        _keyProblem.value = e
        false
    } catch (_: Exception) {
        // Couldn't make or save a first one: the login says so.
        true
    }

    /** One more try at a key that couldn't be opened: the hosts log in with it once more, or it's still [keyProblem]. */
    fun retryKey() {
        if (_keyProblem.value != null) scope.launch { if (readKey() && _keyProblem.value != null) keyChanged() }
    }

    /** The phone has a key it can use (a new one, an imported one, or this one again): every host logs in with it. */
    fun keyChanged() {
        _keyProblem.value = null
        links.value.values.forEach { it.reconnect() }
    }

    private fun wake() = links.value.values.forEach { it.wake() }

    /** Whether the app is in front: what's on its screen only counts as seen then. */
    private var front = false

    /** The app opened or came back to the front: every host that's down tries now, and what's on screen is seen again. */
    fun onAppForeground() {
        front = true
        look()
        wake()
        // The Keystore can fail for a moment: one try each time the app opens.
        retryKey()
    }

    /** The app is out of sight: a terminal left open isn't being looked at, so what finishes there is still news. */
    fun onAppBackground() {
        front = false
        look()
    }

    /** Connects to `id` again now. */
    fun reconnect(id: String) {
        links.value[id]?.reconnect()
    }

    suspend fun setOn(id: String, on: Boolean) = store.updateHost(id) { it.copy(off = !on) }

    private suspend fun pin(id: String, seen: Seen) {
        store.updateHost(id) { it.copy(hostKey = seen.hostKey, fingerprint = seen.fingerprint) }
        links.value[id]?.probe?.value = null
    }

    /** You checked the new host's key and the phone's key is already on it: pin it and connect. */
    suspend fun trust(id: String, seen: Seen) {
        pin(id, seen)
        reconnect(id)
    }

    /**
     * ssh-copy-id with a password, then connect with the key. Only to the
     * host key you checked and pinned; the password goes nowhere else.
     */
    suspend fun installKey(id: String, password: String) {
        val host = store.hosts.value.find { it.id == id } ?: return
        val hostKey = host.hostKey ?: error("check the host's key first")
        Ssh.installKey(host.target, password, hostKey, authorizedLine(key.publicKey()))
        reconnect(id)
    }

    /** Each host's core session as it comes, by host id: what notifications watch. */
    val snapshots: Flow<List<Pair<String, SessionSnapshot>>> = perLink { it.core.snapshot }

    private val _visible = MutableStateFlow<Set<String>>(emptySet())

    /** The terminals on screen now (app-wide addresses). */
    val visible: StateFlow<Set<String>> = _visible

    /** What the terminal screen has open, looked at or not. */
    private var open = emptyList<String>()

    /** What's on screen counts as seen: a done agent stops asking for attention. Only while the app is in front. */
    fun setVisible(addresses: List<String>) {
        open = addresses
        look()
    }

    private fun look() {
        val seen = open.takeIf { front }.orEmpty()
        _visible.value = seen.toSet()
        val byHost = seen.groupBy(::hostOf)
        for ((id, l) in links.value) l.core.setVisible(byHost[id].orEmpty().map(::localOf))
    }

    /** Forgets a host, dropping its connection. */
    suspend fun removeHost(id: String) = store.removeHost(id)
}
