// Which agent works for which, and what that makes of their attention: the
// tree of the desktop's agents list (herdr-agents-sidebar/main.js `agentTree`).
// It only needs addresses to be unique, so it takes one host's terminals or
// several hosts' together.

package herdr.core

data class TeamMember(
    val address: String,
    /** The terminal that started it. */
    val parent: String?,
    val facts: AgentFacts?,
    /** Its [effectiveState]. */
    val state: AgentState?,
    val attention: Attention?,
    /**
     * It is an agent now: reports, or runs one. Not [Terminal.isAgent], which
     * the labels left on a shell are enough for.
     */
    val agent: Boolean,
    val placed: Boolean,
    /** Its machine is away: this is what we last heard. */
    val offline: Boolean,
    val pinned: Boolean,
    val since: Long?,
    /** Its last turn failed (`StopFailure` or error status). */
    val failed: Boolean = false,
)

/** A terminal as a team member; across hosts, with its `address` and `parent` made unique. */
fun memberOf(
    t: Terminal,
    address: String = t.address,
    parent: String? = t.parent,
    offline: Boolean = false,
) = TeamMember(
    address = address,
    parent = parent,
    facts = t.facts,
    state = effectiveState(t.record),
    attention = t.attention,
    agent = t.status != null || t.shown.agent,
    placed = t.placed,
    offline = offline,
    pinned = t.pinned,
    since = t.statusMs,
    failed = t.alert?.kind == AgentAlert.Kind.Failure,
)

data class TeamNode(
    val address: String,
    val children: List<TeamNode>,
    /** Somewhere below an agent. */
    val nested: Boolean,
    /** Its attention on its own. */
    val own: Attention?,
    /** With its helpers': what its row shows. */
    val state: Attention?,
    /** Finished itself, its helpers still work (sleeping peon). */
    val waiting: Boolean,
    /** A helper needs you: its helpers can't be folded away. */
    val forced: Boolean,
    /** Everything below it, and how many of those work. */
    val count: Int,
    val active: Int,
    /** Settled itself, waiting on background tasks (`agents.background`). */
    val background: Boolean = false,
    /** Settled helper waiting to deliver its final reply (`agents.answer` or `agents.held`). */
    val reporting: Boolean = false,
)

/** The terminal's own alert, or its `bg`/`reply` badge from the team tree. */
fun alertFor(alert: AgentAlert?, node: TeamNode?): AgentAlert? = when {
    alert != null -> alert
    node?.background == true -> AgentAlert("bg", "Waiting on background task", AgentAlert.Kind.Background)
    node?.reporting == true -> AgentAlert("reply", "Final reply queued for its parent", AgentAlert.Kind.Reply)
    else -> null
}

data class Team(
    /** Who works for nobody here, in the members' order. */
    val roots: List<TeamNode>,
    val byAddress: Map<String, TeamNode>,
    /** Whom each helper works for, by address. */
    val parents: Map<String, String>,
)

private fun ownAttention(m: TeamMember): Attention? = when {
    m.facts?.question != null || m.state?.blocked == true -> Attention.Blocked
    m.attention != null -> m.attention
    m.state == null -> null
    else -> if (m.state == AgentState.Working) Attention.Working else Attention.Idle
}

/**
 * Puts everyone under whom they work for. `agents.lead` names a conversation,
 * not a terminal: the native parent when it holds that conversation (there can
 * be several copies), else whoever does, else nobody; never the shell the lead
 * left behind. Without a lead it's the native parent.
 *
 * An offline helper stays in the tree, but what it was doing counts for
 * nobody above it.
 */
fun teamOf(members: List<TeamMember>): Team {
    val all = members.associateBy { it.address }

    // Who holds a conversation. A shell left behind by a move can still have the old label.
    fun session(m: TeamMember) = m.facts?.takeIf { !it.arriving && (m.agent || m.state != null || it.role != null) }
        ?.session?.ifBlank { null }
    val sessions = mutableMapOf<String, String>()
    // One we can reach over a copy we can't.
    for (m in all.values.sortedBy { it.offline }) {
        val s = session(m) ?: continue
        if (s !in sessions) sessions[s] = m.address
    }

    val parents = mutableMapOf<String, String>()
    val children = mutableMapOf<String, MutableList<TeamMember>>()
    for (m in all.values) {
        val lead = m.facts?.lead?.ifBlank { null }
        val native = m.parent?.let(all::get)
        val parent = if (lead != null && native?.let(::session) != lead) sessions[lead] else native?.address
        if (parent == null) continue
        // A malformed edge that would close a cycle.
        if (generateSequence(parent) { parents[it] }.any { it == m.address }) continue
        parents[m.address] = parent
        children.getOrPut(parent) { mutableListOf() } += m
    }

    val nodes = mutableMapOf<String, TeamNode>()
    fun visit(m: TeamMember, nested: Boolean): TeamNode {
        val below = children[m.address].orEmpty().map { it to visit(it, nested || m.agent) }
        val online = below.filter { (child, _) -> !child.offline }.map { it.second }
        val base = ownAttention(m)
        val blocked = m.facts?.question != null || m.state == AgentState.Blocked
        val settled = base == Attention.Idle || base == Attention.Done
        val f = m.facts
        val due = f?.isDue == true
        val moving = f?.move != null || f?.arriving == true
        val background = !blocked && !m.failed && settled && f?.background == true
        val working = online.any { it.state == Attention.Working }
        // The final reply waits in the outbox (`answer`) or until background work ends (`held`).
        val reporting = !blocked && !m.failed && settled && !working && !background &&
            (m.address in parents || f?.role != null) && f?.parked != true && (f?.answer == true || f?.held == true)
        val own = when {
            blocked -> Attention.Blocked
            moving || (settled && !m.failed && (due || background || reporting)) -> Attention.Working
            else -> base
        }
        val forced = online.any { it.state == Attention.Blocked }
        val state = when {
            own == Attention.Blocked || forced -> Attention.Blocked
            working -> Attention.Working
            else -> own
        }
        return TeamNode(
            address = m.address,
            children = below.map { it.second },
            nested = nested,
            own = own,
            state = state,
            waiting = state == Attention.Working && (own == Attention.Idle || own == Attention.Done),
            forced = forced,
            count = below.sumOf { (_, n) -> 1 + n.count },
            active = online.sumOf { (if (it.own == Attention.Working) 1 else 0) + it.active },
            background = background,
            reporting = reporting,
        ).also { nodes[m.address] = it }
    }
    val roots = all.values.filter { it.address !in parents }.map { visit(it, false) }
    return Team(roots, nodes, parents)
}

private val SEPARATORS = Regex("""[\\/]+""")
private val HOME = Regex("^/(?:(?:home|Users)/[^/]+|root)/?$")

private fun segments(path: String) = path.split(SEPARATORS).filter { it.isNotEmpty() }

/**
 * A helper's folder when it clearly works outside its lead's repo, else null.
 * Paths can be on different machines, so names are compared, not locations.
 * `leadFolders`: the lead's space's folder and its own; `spaceName`: that space's.
 */
fun otherFolder(helperCwd: String?, leadFolders: List<String?>, spaceName: String?): String? {
    val cwd = helperCwd.orEmpty()
    val path = segments(cwd)
    if (path.isEmpty()) return null
    val leads = leadFolders.filterNotNull()
    if (HOME.matches(cwd)) return if (leads.any(HOME::matches)) null else "~"
    val base = path.last()
    val roots = leads.filterNot(HOME::matches).map(::segments).filter { it.isNotEmpty() }
    // A worktree usually has the repo's name somewhere above it, on either side.
    val names = roots.map { it.last() } + listOfNotNull(spaceName?.ifEmpty { null })
    if (names.any { it in path } || roots.any { base in it }) return null
    // ~/.herdr/worktrees/<repo>/<branch>
    val trees = path.lastIndexOf("worktrees")
    if (trees > 0 && path[trees - 1] == ".herdr") path.getOrNull(trees + 1)?.let { return it }
    // Below the folder that holds the lead's repo, the next name is the other repo.
    val parent = roots.map { it.dropLast(1) }
        .find { dir -> dir.size > 1 && !HOME.matches("/" + dir.joinToString("/")) && path.take(dir.size) == dir }
    return parent?.let { path.getOrNull(it.size) } ?: base
}
