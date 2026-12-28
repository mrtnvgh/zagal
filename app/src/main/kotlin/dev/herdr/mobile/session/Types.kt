// What the screens draw: herdr.core's session, mapped in Live.kt.

package dev.herdr.mobile.session

import herdr.core.AgentAlert
import herdr.core.AgentFacts
import herdr.core.Attention
import herdr.core.Program
import herdr.core.Team

/** Partial: several hosts, some up and some lost. */
enum class Connection(val label: String) {
    Idle("no host"), Connected("connected"), Connecting("connecting"), Partial("partly connected"), Lost("lost")
}

enum class MachineState(val label: String) {
    Connected("connected"), Connecting("connecting"), Asleep("asleep"), Lost("lost")
}

data class Machine(
    /** The host (Settings' id) whose core reaches it. */
    val host: String,
    /** null: the host itself. */
    val name: String?,
    /** What to call it: its name, or the host core's. */
    val label: String,
    val state: MachineState,
    /** Why it isn't connected, as the desktop says it (one the host's core reaches). */
    val problem: String? = null,
    /** Since when it isn't connected (ms since the epoch). */
    val since: Long? = null,
) {
    /** Its state to show: `lost · 12m`. */
    fun stateLabel(now: Long) = state.label + (since?.let { " · " + duration(now - it) } ?: "")
}

data class Tab(val id: String, val name: String, val terminals: List<String>)

data class Space(
    /** Host-qualified, as every id here (see `ref`). */
    val id: String,
    val host: String,
    val name: String,
    /** The machine as the host's core names it (null: the host itself). */
    val machine: String?,
    /** Its avatar color: its position, in the desktop's avatar order. */
    val avatar: Int,
    val tabs: List<Tab>,
    /** The name someone gave it; "" when it's named after its folder. */
    val given: String = name,
    /** Where it was made (its terminals may have moved on). */
    val folder: String = "",
)

data class Terminal(
    /** Host-qualified (`dev@alpha.local:22 beta/t1`). */
    val address: String,
    val host: String,
    /** Where it runs, to show: another machine, or the host when there are several. */
    val machine: String?,
    /** The program's name (claude-code, fish, …) or the terminal's own name. */
    val name: String,
    /** What it says it is doing, when that adds something. */
    val title: String?,
    /** An agent now: it reports, or runs one. Not a shell one left behind. */
    val agent: Boolean,
    /** How it shows, as on the desktop: name, icon and tile. */
    val program: Program,
    val attention: Attention?,
    /** When its attention last changed (ms since epoch). */
    val since: Long?,
    val space: String?,
    val tab: String?,
    /** Pinned to the top of the agent lists, on every screen. */
    val pinned: Boolean = false,
    /** The machine as the host's core names it (null: the host itself). */
    val on: String? = null,
    /** The name it was given. */
    val given: String? = null,
    /** The terminal that started it (app-wide address). */
    val parent: String? = null,
    /** A layout has it. An hc-tui host has no layout: its terminals are in no space. */
    val placed: Boolean = true,
    /** Its machine is away: this is what we last heard. */
    val offline: Boolean = false,
    val cwd: String = "",
    /** What herdr-agents says about it; null for what it doesn't run. */
    val facts: AgentFacts? = null,
    /** Why it needs attention itself, regardless of its helpers. */
    val alert: AgentAlert? = null,
    /**
     * The same terminal whichever host shows it: its core's id and the core's
     * own address. [address] follows the way there, which changes as hosts
     * come and go.
     */
    val uid: String = address,
) {
    /** The core it runs in: [uid] without the terminal. */
    val core: String get() = uid.substringBeforeLast('/', hostOf(address))
}

data class Session(
    /** What the connection badge says: the host's name, or how many hosts are up. */
    val host: String = "",
    /** Idle: no host added (or on) yet. */
    val connection: Connection = Connection.Idle,
    val machines: List<Machine> = emptyList(),
    val spaces: List<Space> = emptyList(),
    val terminals: List<Terminal> = emptyList(),
    /** Who works for whom, across hosts, by app-wide address. */
    val team: Team = Team(emptyList(), emptyMap(), emptyMap()),
)

/** The space's most urgent agent, which is what its row speaks up about. */
fun spaceAttention(space: Space, terminals: List<Terminal>): Attention? =
    terminals.filter { it.space == space.id }.mapNotNull { it.attention }.maxByOrNull { it.priority }

fun duration(ms: Long): String {
    val m = ms / 60_000
    if (m < 1) return "<1m"
    if (m < 60) return "${m}m"
    val h = m / 60
    return if (h < 24) "${h}h" else "${h / 24}d"
}
