// Core snapshots as a host's core would send them, for tests.

package dev.herdr.mobile

import herdr.core.AgentFacts
import herdr.core.AgentState
import herdr.core.Connection
import herdr.core.CoreInfo
import herdr.core.Machine
import herdr.core.ModelInfo
import herdr.core.Reach
import herdr.core.SessionSnapshot
import herdr.core.Space
import herdr.core.Terminal
import herdr.core.TerminalRecord
import herdr.core.attentionOf
import herdr.core.programNamed
import kotlinx.serialization.json.JsonObject

/** An agent in space `sp1` (or none), saying `status`; seen unless told otherwise. */
fun agent(
    address: String,
    status: String?,
    space: String? = "sp1",
    parent: String? = null,
    seen: Boolean = false,
    machine: String? = null,
    facts: AgentFacts? = null,
) = Terminal(
    address = address,
    machine = machine,
    name = null,
    agent = "claude-code",
    program = "claude",
    shown = programNamed("claude-code")!!,
    title = "",
    cwd = "",
    status = status?.let(AgentState::of),
    detail = "task $address",
    attention = attentionOf(status?.let(AgentState::of), seen),
    statusMs = null,
    space = space,
    tab = space?.let { "tb1" },
    where = null,
    parent = parent,
    pinned = false,
    record = TerminalRecord(JsonObject(emptyMap())),
    placed = space != null,
    facts = facts,
)

/** What herdr-agents says about one it runs: its conversation, and its lead's for a helper. */
fun facts(session: String, lead: String? = null, question: String? = null, cwd: String? = null) = AgentFacts(
    harness = "claude", role = lead?.let { "scout" }, session = session, lead = lead, pid = "1", startedMs = null, turn = 0,
    model = ModelInfo("opus", "high"), context = null, cost = null, task = null, cwd = cwd, harnesses = emptyList(),
    move = null, arriving = false, stopped = false, parked = false, question = question,
)

fun snapshot(
    vararg terminals: Terminal,
    connection: Connection = Connection.Connected,
    core: String = "alpha",
    machines: List<Machine> = listOf(Machine(core, local = true, state = Reach.Connected)),
    /** Its core's id: what other cores know it by, whatever they call it. */
    id: String = core,
    spaces: List<Space> = emptyList(),
) = SessionSnapshot(
    connection = connection,
    core = CoreInfo(id, core, "0.1.15"),
    machines = machines,
    spaces = spaces,
    terminals = terminals.toList(),
)

