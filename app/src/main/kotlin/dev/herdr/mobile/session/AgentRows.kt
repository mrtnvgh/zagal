// The agents list's rows, as the desktop's (herdr-agents-sidebar/main.js):
// each lead with its helpers under it, by what needs you or by space. Plain
// herdr-core agents are leads without helpers. No UI here: ui/TeamTree.kt draws them.

package dev.herdr.mobile.session

import herdr.core.Attention
import herdr.core.Team
import herdr.core.TeamNode
import herdr.core.otherFolder

/** An agent with a row of its own, and what its team makes of its attention. */
data class Lead(val terminal: Terminal, val node: TeamNode) {
    /** One that doesn't report has nothing to say: idle. */
    val state: Attention get() = node.state ?: Attention.Idle
}

/** `Prefs.agentSort`. */
const val BY_PRIORITY = "priority"
const val BY_SPACE = "grouped"

/** The priority list's idle section: folded until you open it, as the desktop's. */
val IDLE_SECTION = "status:${Attention.Idle.name}"

/** [Prefs.sectionFolds] with a section folded or not: only what differs from how it starts is kept. */
fun Map<String, Boolean>.withSection(id: String, folded: Boolean): Map<String, Boolean> =
    if (folded == (id == IDLE_SECTION)) this - id else this + (id to folded)

sealed interface AgentItem {
    val key: String

    data class Section(
        /** What its fold is kept under. */
        val id: String,
        val title: String,
        val count: Int,
        /** Its members' attention, in the priority list; null for the others. */
        val status: Attention?,
        /** The member that needs you most, to show while it's folded. */
        val top: Lead,
        val open: Boolean,
    ) : AgentItem {
        override val key get() = "section:$id"
    }

    data class Agent(
        val lead: Lead,
        val title: String,
        /** After the title: its tab, or what it's doing. */
        val detail: String?,
        val folded: Boolean,
    ) : AgentItem {
        override val key get() = lead.terminal.address
    }

    data class Helper(
        val terminal: Terminal,
        val node: TeamNode,
        /** The lead whose row it's under. */
        val root: String,
        /** Of each level above its own: whether that level's line goes on below. Then whether its own does. */
        val lines: List<Boolean>,
        /** Where it works, when that isn't its lead's repo. */
        val folder: String?,
    ) : AgentItem {
        /** 1: the lead's own helper. */
        val depth get() = lines.size

        // A pinned helper has its own row too, with its helpers under both.
        override val key get() = "helper:$root:${terminal.address}"
    }
}

/**
 * The agents with a row of their own, in the session's order: those no listed
 * agent has under it, and pinned ones. Of hosts that are connected: a lost
 * host's are what it last said, not what they're doing. In a space or not: a
 * host without a layout (hc-tui) has none, and its agents need you all the same.
 */
fun Session.leads(): List<Lead> {
    val up = machines.filter { it.name == null && it.state == MachineState.Connected }.mapTo(HashSet()) { it.host }
    val listed = terminals.filter { it.agent && it.host in up }
    val addresses = listed.mapTo(HashSet()) { it.address }
    return listed.mapNotNull { t ->
        val nested = team.above(t.address).any { it in addresses }
        if (nested && !t.pinned) null else team.byAddress[t.address]?.let { Lead(t, it) }
    }
}

/** Whom it works for, and whom they work for, up to the top. */
private fun Team.above(address: String) = generateSequence(parents[address]) { parents[it] }

private val byPriority = compareByDescending<Lead> { it.state.priority }.thenByDescending { it.terminal.since ?: 0 }

/** The agents to list by priority: most urgent first, then the most recent change. */
fun Session.agents(): List<Terminal> = leads().sortedWith(byPriority).map { it.terminal }

/** How many agents (with their teams) need you. */
fun Session.needYou(): Int = leads().count { it.state == Attention.Blocked }

/**
 * The list, top to bottom: pinned agents, then sections by [sort]. [folds]:
 * whose helpers are folded away (never while one of them needs you);
 * [sections]: which sections are, where that isn't how they start ([withSection]).
 */
fun Session.agentItems(sort: String, folds: Map<String, Boolean>, sections: Map<String, Boolean>): List<AgentItem> {
    val grouped = sort == BY_SPACE
    val leads = leads()
    val bySpace = spaces.associateBy { it.id }
    val byAddress = terminals.associateBy { it.address }
    val names = names(leads, bySpace, grouped)

    class Group(val title: String, val status: Attention?, val members: List<Lead>)

    val (pinned, rest) = leads.partition { it.terminal.pinned }
    val groups = LinkedHashMap<String, Group>()
    fun add(id: String, title: String, status: Attention?, members: List<Lead>) {
        if (members.isNotEmpty()) groups[id] = Group(title, status, members)
    }
    add("pinned", "Pinned", null, if (grouped) pinned else pinned.sortedWith(byPriority))
    if (grouped) {
        val placed = rest.groupBy { it.terminal.space }
        for (s in spaces) add("space:${s.id}", s.name, null, placed[s.id].orEmpty())
        // In no space the phone knows (an hc-tui host): under their machine.
        for ((at, members) in rest.filter { it.terminal.space !in bySpace }.groupBy { ref(it.terminal.host, it.terminal.on.orEmpty()) }) {
            val m = machines.find { ref(it.host, it.name.orEmpty()) == at }
            add("machine:$at", m?.label ?: members[0].terminal.machine ?: hostOf(at), null, members)
        }
    } else {
        val byState = rest.groupBy { it.state }
        for (a in Attention.entries) add("status:${a.name}", "", a, byState[a].orEmpty().sortedWith(byPriority))
    }

    return buildList {
        for ((id, g) in groups) {
            val open = !(sections[id] ?: (id == IDLE_SECTION))
            add(AgentItem.Section(id, g.title, g.members.size, g.status, g.members.maxBy { it.state.priority }, open))
            if (!open) continue
            for (lead in g.members) {
                val address = lead.terminal.address
                val folded = lead.node.count > 0 && !lead.node.forced && folds[address] == true
                val (title, detail) = names.getValue(address)
                add(AgentItem.Agent(lead, title, detail, folded))
                if (!folded) helpers(lead, lead.node.children, byAddress, bySpace[lead.terminal.space], emptyList())
            }
        }
    }
}

private fun MutableList<AgentItem>.helpers(
    root: Lead,
    children: List<TeamNode>,
    terminals: Map<String, Terminal>,
    space: Space?,
    above: List<Boolean>,
) {
    children.forEachIndexed { i, node ->
        val t = terminals[node.address] ?: return@forEachIndexed
        val lines = above + (i < children.lastIndex)
        val folder = otherFolder(t.folder, listOf(space?.folder, root.terminal.folder), space?.name)
        add(AgentItem.Helper(t, node, root.terminal.address, lines, folder))
        helpers(root, node.children, terminals, space, lines)
    }
}

private val Terminal.folder get() = facts?.cwd ?: cwd

/** Each row's title and what comes after it: its space and its tab, or its tab alone under its space's title. */
private fun Session.names(leads: List<Lead>, spaces: Map<String, Space>, grouped: Boolean): Map<String, Pair<String, String?>> {
    val names = leads.associate { (t, _) ->
        val own = t.title ?: t.given ?: t.program.name
        val space = spaces[t.space]?.name?.takeIf { !grouped || t.pinned }
        t.address to if (space == null) own to null else space to t.title?.takeIf { it != space }
    }
    // Two rows that say the same: their tab's place, or the terminal's own id, tells them apart.
    val twice = names.values.groupingBy { it }.eachCount().filterValues { it > 1 }.keys
    return leads.associate { (t, _) ->
        val name = names.getValue(t.address)
        val tab = spaces[t.space]?.tabs?.find { it.id == t.tab }?.name?.ifEmpty { null }
        t.address to if (name !in twice) name else
            name.first to listOfNotNull(name.second, (tab ?: localOf(t.address)).takeIf { it != name.second }).joinToString(" · ")
    }
}

/**
 * [folds] with `address`'s helpers folded or not: only folded ones are kept,
 * and none of terminals a connected host no longer has.
 */
fun Session.foldsWith(folds: Map<String, Boolean>, address: String, folded: Boolean): Map<String, Boolean> {
    val up = machines.filter { it.name == null && it.state == MachineState.Connected }.mapTo(HashSet()) { it.host }
    val there = terminals.mapTo(HashSet()) { it.address }
    val kept = folds.filter { (a, on) -> on && a != address && (a in there || hostOf(a) !in up) }
    return if (folded) kept + (address to true) else kept
}
