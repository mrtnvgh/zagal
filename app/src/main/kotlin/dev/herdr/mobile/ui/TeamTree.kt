// The agents list, as the desktop's (herdr-agents-sidebar/main.js), sized for
// a finger: a row per lead, its helpers under it on tree lines, by what needs
// you or by space (session/AgentRows.kt says which rows). An agent
// herdr-agents doesn't run has the same row with less on it.

package dev.herdr.mobile.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.hoverable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsHoveredAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.layout.layout
import androidx.compose.ui.layout.onPlaced
import androidx.compose.ui.layout.positionInParent
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.constrainWidth
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.herdr.mobile.session.AgentItem
import dev.herdr.mobile.session.IDLE_SECTION
import dev.herdr.mobile.session.Prefs
import dev.herdr.mobile.session.Session
import dev.herdr.mobile.session.Terminal
import dev.herdr.mobile.session.agentItems
import dev.herdr.mobile.session.duration
import herdr.core.AgentAlert
import herdr.core.Attention
import herdr.core.ContextUse
import herdr.core.TeamNode
import herdr.core.alertFor

/** Levels that get their own indent; deeper ones stay at the last, tagged (`L5`). */
private const val LEVELS = 4
private val INDENT = 12.dp

/** What's different between the phone's list and the tablet's sidebar. */
private class Metrics(
    val lead: Dp,
    val helper: Dp,
    /** Around a row's content. */
    val inset: Dp,
    /** A button's width inside a row; it's always as tall as the row lets it be. */
    val touch: Dp,
    /** An alert's words, at most. */
    val alert: Dp,
    /** A helper's role, at most: its name needs room too. */
    val role: Dp,
)

private val ROOMY = Metrics(lead = 64.dp, helper = 48.dp, inset = 16.dp, touch = 48.dp, alert = 96.dp, role = 112.dp)
private val DENSE = Metrics(lead = 48.dp, helper = 40.dp, inset = 8.dp, touch = 32.dp, alert = 56.dp, role = 56.dp)

/** What rows do. */
class TeamActions(
    val onOpen: (Terminal) -> Unit,
    /** The Ask pill: the question an agent waits on. */
    val onAsk: (Terminal) -> Unit = onOpen,
    /** A row's long press or right click: true when that's dealt with, else its `menu` shows. */
    val onLongPress: (Terminal) -> Boolean = { false },
    val onPin: (Terminal) -> Unit,
    /** An agent's helpers: folded away, or shown. */
    val onFold: (Terminal, folded: Boolean) -> Unit,
    val onFoldSection: (id: String, folded: Boolean) -> Unit,
)

/**
 * The agents and their teams: the Agents tab, the tablet's sidebar (`dense`)
 * or its `rail` (leads only: each one's tool and mark). `menu`: what a long
 * press opens, anchored to the row.
 */
@Composable
fun TeamTree(
    session: Session,
    prefs: Prefs,
    /** The terminal open now. */
    current: String?,
    actions: TeamActions,
    dense: Boolean = false,
    rail: Boolean = false,
    menu: @Composable (terminal: Terminal, open: Boolean, onDismiss: () -> Unit) -> Unit = { _, _, _ -> },
) {
    val now = rememberNow()
    val items = remember(session, prefs.agentSort, prefs.helperFolds, prefs.sectionFolds, rail) {
        // The rail has no room for sections, so none is folded there.
        if (rail) session.agentItems(prefs.agentSort, prefs.helperFolds, mapOf(IDLE_SECTION to false)).filterIsInstance<AgentItem.Agent>()
        else session.agentItems(prefs.agentSort, prefs.helperFolds, prefs.sectionFolds)
    }
    // By row, not terminal: a pinned helper has two.
    var menuAt by remember { mutableStateOf<String?>(null) }
    val m = if (dense) DENSE else ROOMY
    LazyColumn(contentPadding = PaddingValues(bottom = 24.dp)) {
        items(items, key = { it.key }, contentType = { it::class }) { item ->
            if (item is AgentItem.Section) {
                SectionRow(item, prefs, m) { actions.onFoldSection(item.id, item.open) }
                return@items
            }
            val t = if (item is AgentItem.Agent) item.lead.terminal else (item as AgentItem.Helper).terminal
            val press = { if (!actions.onLongPress(t)) menuAt = item.key }
            Box {
                when (item) {
                    is AgentItem.Agent -> {
                        if (rail) RailAgent(item, t.address == current, actions, press)
                        else LeadRow(item, t.address == current, now, m, actions, press)
                    }
                    is AgentItem.Helper -> HelperRow(item, t.address == current, now, m, actions, press)
                }
                menu(t, menuAt == item.key) { menuAt = null }
            }
        }
    }
}

@Composable
private fun SectionRow(s: AgentItem.Section, prefs: Prefs, m: Metrics, onFold: () -> Unit) {
    val dim = MaterialTheme.colorScheme.onSurfaceVariant
    val style = if (m === DENSE) MaterialTheme.typography.labelMedium else MaterialTheme.typography.labelLarge
    val status = s.status
    Row(
        Modifier.fillMaxWidth().clickable(onClickLabel = if (s.open) "Collapse" else "Expand", onClick = onFold)
            .heightIn(min = if (m === DENSE) 32.dp else 48.dp).padding(horizontal = if (m === DENSE) 16.dp else m.inset),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            status?.let(SECTION::getValue) ?: s.title,
            Modifier.weight(1f, fill = false),
            style = style,
            color = status?.let { tone(it) } ?: dim,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
        Text("${s.count}", style = style.merge(tabular), color = dim)
        Spacer(Modifier.weight(1f))
        // Folded, a section that isn't named after its state still says it.
        if (!s.open && status == null && s.top.state != Attention.Idle) TeamMark(s.top.state, s.top.node.waiting, helper = false, alert = null)
        if (!s.open || status == Attention.Idle) {
            Icon(if (s.open) Lucide.ChevronDown else Lucide.ChevronRight, null, Modifier.size(16.dp), tint = dim)
        }
    }
}

/** A lead or an agent on its own. Its first line: what it is; its second, when it's known: where, and which model. */
@Composable
private fun LeadRow(item: AgentItem.Agent, on: Boolean, now: Long, m: Metrics, actions: TeamActions, onPress: () -> Unit) {
    val t = item.lead.terminal
    val node = item.lead.node
    val state = item.lead.state
    val scheme = MaterialTheme.colorScheme
    val quiet = state == Attention.Idle && !on
    TreeRow(t, on, m.lead, m, actions, onPress) { hovered ->
        ProgramIcon(t.program, if (m === DENSE) 16.dp else 20.dp)
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.Center) {
            Line {
                val style = if (m === DENSE) MaterialTheme.typography.bodyMedium else MaterialTheme.typography.bodyLarge
                Duo(
                    Modifier.weight(1f),
                    first = { Words(item.title, style, if (quiet) scheme.onSurfaceVariant else scheme.onSurface) },
                    second = item.detail?.let { { Words(it, style, herdr.dim, dot = true) } },
                )
                if (node.count > 0) Fold(t, node, item.folded, m, actions)
                Strip(t, node, now, m, actions, helper = node.nested, hovered = hovered)
            }
            Facts(t)
        }
    }
}

/** Whoever works for the row above it, on the tree's lines. */
@Composable
private fun HelperRow(item: AgentItem.Helper, on: Boolean, now: Long, m: Metrics, actions: TeamActions, onPress: () -> Unit) {
    val t = item.terminal
    val node = item.node
    val scheme = MaterialTheme.colorScheme
    val quiet = (node.state == Attention.Idle || node.state == Attention.Done) && alertFor(t.alert, node) == null && !on
    // Where its first line's middle is: its elbow meets it there.
    var elbow by remember { mutableFloatStateOf(0f) }
    val rule = scheme.outlineVariant
    val shown = item.lines.takeLast(LEVELS)
    val tree = Modifier.drawBehind {
        val step = INDENT.toPx()
        val left = m.inset.toPx() + 7.dp.toPx()
        val stroke = 1.dp.toPx()
        shown.forEachIndexed { i, through ->
            val x = left + i * step
            val own = i == shown.lastIndex
            if (own || through) drawLine(rule, Offset(x, 0f), Offset(x, if (through) size.height else elbow), stroke)
            if (own) drawLine(rule, Offset(x, elbow), Offset(x + step - 3.dp.toPx(), elbow), stroke)
        }
    }
    TreeRow(t, on, m.helper, m, actions, onPress, tree) { hovered ->
        Spacer(Modifier.width(INDENT * shown.size - 2.dp))
        var top by remember { mutableFloatStateOf(0f) }
        Column(Modifier.weight(1f).onPlaced { top = it.positionInParent().y }, verticalArrangement = Arrangement.Center) {
            Line(Modifier.onPlaced { elbow = top + it.positionInParent().y + it.size.height / 2f }) {
                if (item.depth > LEVELS) Pill("L${item.depth}", herdr.dim)
                ProgramIcon(t.program, 14.dp)
                // Its role, if herdr-agents gave it one: a plain sub-agent has none to say.
                t.facts?.let { Pill(it.role ?: "general", if (it.role == null || it.role == "general") herdr.dim else herdr.ansi[5], max = m.role) }
                val style = MaterialTheme.typography.bodyMedium
                Duo(
                    Modifier.weight(1f),
                    first = { Words(t.given ?: t.program.name, style, if (quiet) scheme.onSurfaceVariant else scheme.onSurface) },
                    second = item.folder?.let { { Words(it, style, herdr.dim, dot = true) } },
                )
                Strip(t, node, now, m, actions, helper = true, hovered = hovered)
            }
            Facts(t)
        }
    }
}

/** What every row is: its size, its selection, its tap and its long press. */
@Composable
private fun TreeRow(
    t: Terminal,
    on: Boolean,
    height: Dp,
    m: Metrics,
    actions: TeamActions,
    onPress: () -> Unit,
    behind: Modifier = Modifier,
    content: @Composable RowScope.(hovered: Boolean) -> Unit,
) {
    val hover = remember { MutableInteractionSource() }
    val hovered by hover.collectIsHoveredAsState()
    val dense = m === DENSE
    Row(
        Modifier.testTag("agent-row")
            .then(if (dense) Modifier.padding(horizontal = 8.dp).clip(RoundedCornerShape(8.dp)) else Modifier)
            .fillMaxWidth().background(if (on) MaterialTheme.colorScheme.secondaryContainer else Color.Transparent)
            .hoverable(hover)
            .combinedClickable(onClickLabel = "Open terminal") { actions.onOpen(t) }
            .rowMenu("Agent menu", onMenu = onPress)
            .then(behind)
            .heightIn(min = height)
            // Its machine is away: what we last heard.
            .alpha(if (t.offline) 0.5f else 1f)
            .padding(horizontal = m.inset),
        horizontalArrangement = Arrangement.spacedBy(if (dense) 6.dp else 10.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) { content(hovered) }
}

/** The rail's: the tool and its mark, each in a slot of its own so they line up. */
@Composable
private fun RailAgent(item: AgentItem.Agent, on: Boolean, actions: TeamActions, onPress: () -> Unit) {
    val t = item.lead.terminal
    val click = Modifier.combinedClickable(onClickLabel = "Open terminal") { actions.onOpen(t) }.rowMenu("Agent menu", onMenu = onPress)
        .semantics { contentDescription = listOfNotNull(item.title, item.detail).joinToString(" · ") }
    RailRow(on, click, mark = { TeamMark(item.lead.state, item.lead.node.waiting, helper = item.lead.node.nested, alert = alertFor(t.alert, item.lead.node)) }) {
        ProgramIcon(t.program, 16.dp)
    }
}

@Composable
private fun Line(modifier: Modifier = Modifier, content: @Composable RowScope.() -> Unit) = Row(
    modifier.fillMaxWidth().heightIn(min = 22.dp),
    horizontalArrangement = Arrangement.spacedBy(6.dp),
    verticalAlignment = Alignment.CenterVertically,
    content = content,
)

/** The right end of a first line: fixed widths, so its columns line up down the list. */
@Composable
private fun RowScope.Strip(t: Terminal, node: TeamNode, now: Long, m: Metrics, actions: TeamActions, helper: Boolean, hovered: Boolean) {
    val alert = alertFor(t.alert, node)
    alert?.let { a ->
        if (t.facts?.question != null) {
            Box(
                Modifier.reach(m.touch).clickable(role = Role.Button, onClickLabel = "Answer the question") { actions.onAsk(t) }.testTag("ask"),
                contentAlignment = Alignment.Center,
            ) { Pill("Ask", tone(a), weight = FontWeight.SemiBold) }
        } else Pill(a.label, tone(a), Modifier.semantics { contentDescription = a.text }, max = m.alert)
    }
    t.facts?.context?.let { ContextBadge(it) }
    // The desktop's pin button takes the age's place under a mouse.
    if (hovered) {
        HeadAction(if (t.pinned) Lucide.PinOff else Lucide.Pin, if (t.pinned) "Unpin" else "Pin to the top") { actions.onPin(t) }
    } else {
        Text(
            t.since?.let { duration(now - it) }.orEmpty(),
            Modifier.width(26.dp),
            style = MaterialTheme.typography.labelSmall.merge(tabular),
            color = herdr.dim,
            textAlign = TextAlign.End,
            maxLines = 1,
            softWrap = false,
        )
    }
    Box(Modifier.width(22.dp), contentAlignment = Alignment.Center) { TeamMark(node.state, node.waiting, helper, alert) }
}

/** How many work for it; a tap folds them away, or shows them. Not while one of them needs you. */
@Composable
private fun Fold(t: Terminal, node: TeamNode, folded: Boolean, m: Metrics, actions: TeamActions) {
    val color = if (folded) node.state?.let { tone(it) } ?: herdr.dim else herdr.dim
    val tap = if (node.forced) Modifier else Modifier.clickable(role = Role.Button, onClickLabel = if (folded) "Show helpers" else "Hide helpers") {
        actions.onFold(t, !folded)
    }
    val count = if (node.active in 1..<node.count) "${node.active}/${node.count}" else "${node.count}"
    Box(Modifier.reach(m.touch).then(tap).testTag("fold"), contentAlignment = Alignment.Center) {
        Row(
            Modifier.semantics { contentDescription = "$count helpers" },
            horizontalArrangement = Arrangement.spacedBy(2.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Icon(if (folded) Lucide.ChevronRight else Lucide.ChevronDown, null, Modifier.size(14.dp), tint = color)
            Text(count, style = MaterialTheme.typography.labelMedium.merge(tabular), color = color, maxLines = 1)
        }
    }
}

/** The second line: `@host`, then the model and its effort. Nothing when neither is known. */
@Composable
private fun Facts(t: Terminal) {
    val model = t.facts?.model?.takeIf { it.name.isNotEmpty() || it.effort != null }
    val machine = t.machine
    if (machine == null && model == null) return
    val style = MaterialTheme.typography.bodySmall
    val modelLine: (@Composable () -> Unit)? = model?.let {
        {
            // A long model gives way, its effort doesn't.
            Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                if (it.name.isNotEmpty()) Words(it.name, style, MaterialTheme.colorScheme.onSurfaceVariant, Modifier.weight(1f, fill = false))
                it.effort?.let { effort -> Text(if (it.name.isEmpty()) effort else "· $effort", style = style, color = herdr.dim, maxLines = 1) }
            }
        }
    }
    val place: (@Composable () -> Unit)? = machine?.let { { Words("@$it", style, herdr.ansi[if (t.on == null) 6 else 4]) } }
    Duo(Modifier.fillMaxWidth().padding(bottom = 2.dp), gap = 6.dp, first = place ?: modelLine!!, second = modelLine.takeIf { place != null })
}

@Composable
private fun Words(text: String, style: TextStyle, color: Color, modifier: Modifier = Modifier, dot: Boolean = false) {
    if (!dot) return Text(text, modifier, color = color, style = style, maxLines = 1, overflow = TextOverflow.Ellipsis)
    Row(modifier, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
        Text("·", color = color, style = style)
        Text(text, color = color, style = style, maxLines = 1, overflow = TextOverflow.Ellipsis)
    }
}

/** Every pill on a first line has the same height and corners. */
@Composable
internal fun Pill(text: String, color: Color, modifier: Modifier = Modifier, max: Dp = Dp.Unspecified, weight: FontWeight = FontWeight.Medium) {
    Text(
        text,
        modifier.widthIn(max = max).clip(RoundedCornerShape(4.dp)).background(MaterialTheme.colorScheme.surfaceContainerHighest)
            .padding(horizontal = 5.dp, vertical = 1.dp),
        color = color,
        fontSize = 11.sp,
        lineHeight = 15.sp,
        fontWeight = weight,
        maxLines = 1,
        overflow = TextOverflow.Ellipsis,
    )
}

/** How full its context window is: yellow from 70%, red from 90%. */
@Composable
private fun ContextBadge(use: ContextUse) {
    val color = when {
        use.percent >= 90 -> herdr.blocked
        use.percent >= 70 -> herdr.ansi[3]
        else -> MaterialTheme.colorScheme.onSurfaceVariant
    }
    Text(
        use.text,
        Modifier.width(36.dp).clip(RoundedCornerShape(4.dp)).background(MaterialTheme.colorScheme.surfaceContainerHighest)
            .padding(vertical = 1.dp).semantics { contentDescription = "Context ${use.summary}" },
        color = color,
        style = tabular,
        fontSize = 11.sp,
        lineHeight = 15.sp,
        fontWeight = FontWeight.Medium,
        textAlign = TextAlign.Center,
        maxLines = 1,
        softWrap = false,
    )
}

/** A button on a line: a finger's 48dp tall (over the line's edges, within its row), at least `width` wide. */
private fun Modifier.reach(width: Dp) = layout { measurable, constraints ->
    val tall = 48.dp.roundToPx()
    val placeable = measurable.measure(Constraints(minWidth = width.roundToPx().coerceAtMost(constraints.maxWidth), maxWidth = constraints.maxWidth, minHeight = tall, maxHeight = tall))
    // Only a line's height is asked for; the rest reaches over it.
    val line = 20.dp.roundToPx()
    layout(placeable.width, line) { placeable.place(0, (line - tall) / 2) }
}

/**
 * Two words side by side in the room there is: the second gives way first,
 * down to what's left beside 45% for the first; neither takes more than it needs.
 */
@Composable
private fun Duo(modifier: Modifier = Modifier, gap: Dp = 4.dp, first: @Composable () -> Unit, second: (@Composable () -> Unit)?) {
    Layout(
        content = {
            Box { first() }
            if (second != null) Box { second() }
        },
        modifier = modifier,
    ) { measurables, constraints ->
        val between = if (measurables.size > 1) gap.roundToPx() else 0
        val room = (constraints.maxWidth - between).coerceAtLeast(0)
        val wanted = measurables.getOrNull(1)?.maxIntrinsicWidth(constraints.maxHeight) ?: 0
        val a = measurables[0].measure(Constraints(maxWidth = if (between == 0) room else maxOf(room - wanted, room * 45 / 100)))
        val b = measurables.getOrNull(1)?.measure(Constraints(maxWidth = (room - a.width).coerceAtLeast(0)))
        val height = maxOf(a.height, b?.height ?: 0)
        layout(constraints.constrainWidth(a.width + between + (b?.width ?: 0)), height) {
            a.place(0, (height - a.height) / 2)
            b?.place(a.width + between, (height - b.height) / 2)
        }
    }
}
