// What you can do to an agent, from a long press on its row, as the keys of
// herdr-agents' dashboard on the desktop; and the mains that ended, to bring
// one back. Sheets over whatever the app shows, on the phone and the tablet
// alike; their state and rules are TeamActionsViewModel.kt.

package dev.herdr.mobile.ui

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.painter.Painter
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.herdr.mobile.session.AppEndedMain
import dev.herdr.mobile.session.duration
import herdr.core.AgentAlert
import herdr.core.alertFor
import herdr.core.PendingMessage
import herdr.core.programNamed

/** The open agent's sheet, if there's one, and what's said once it's gone. Mounted once, over the whole app. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun TeamActionsSheet(vm: TeamActionsViewModel, onAsk: (String) -> Unit) {
    val sheet by vm.sheet.collectAsStateWithLifecycle()
    Notices(vm.notices, "team-notice")
    val s = sheet ?: return
    ModalBottomSheet(onDismissRequest = vm::close, sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)) {
        Column(Modifier.fillMaxWidth().imePadding().verticalScroll(rememberScrollState()).padding(bottom = 16.dp).testTag("team-sheet")) {
            Agent(s)
            s.work?.let { Work(it) }
            HorizontalDivider(Modifier.padding(vertical = 4.dp))
            Actions(s, vm, onAsk)
        }
    }
}

/** What it is, where, and how it's doing. */
@Composable
private fun Agent(s: TeamSheet) {
    val t = s.terminal
    val scheme = MaterialTheme.colorScheme
    Row(
        Modifier.fillMaxWidth().padding(horizontal = 20.dp, vertical = 4.dp),
        horizontalArrangement = Arrangement.spacedBy(12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        ProgramIcon(t.program, 24.dp)
        Column(Modifier.weight(1f)) {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                Text(
                    t.agentName,
                    Modifier.weight(1f, fill = false),
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.SemiBold,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                t.facts?.role?.let { Pill(it, if (it == "general") herdr.dim else herdr.ansi[5], max = 120.dp) }
            }
            val about = listOfNotNull(t.facts?.model?.text?.ifEmpty { null }, t.machine?.let { "@$it" }).joinToString("  ")
            if (about.isNotEmpty()) Text(
                about,
                style = MaterialTheme.typography.bodySmall,
                color = scheme.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            val alert = alertFor(t.alert, s.node)
            val note = when {
                s.gone -> null
                alert != null -> alert.text to tone(alert)
                s.node?.forced == true -> "Helper needs you" to herdr.blocked
                s.node?.waiting == true -> "Waiting on helpers" to herdr.working
                else -> null
            }
            if (note != null) Text(note.first, style = MaterialTheme.typography.bodySmall, color = note.second, maxLines = 2, overflow = TextOverflow.Ellipsis)
        }
        val alert = alertFor(t.alert, s.node)
        val attention = s.node?.state ?: t.attention
        when {
            s.gone -> Pill("Ended", herdr.dim)
            t.offline -> Pill("Offline", herdr.dim)
            alert != null && alert.kind != AgentAlert.Kind.Failure -> Pill(alert.label, tone(alert), max = 96.dp)
            s.node?.waiting == true -> Pill("Waiting", herdr.working)
            attention != null -> Pill(SECTION.getValue(attention), tone(attention))
        }
    }
}

/** A control under way, or how it ended. */
@Composable
private fun Work(work: TeamWork) {
    Row(
        Modifier.fillMaxWidth().heightIn(min = 40.dp).padding(horizontal = 20.dp, vertical = 6.dp).testTag("team-work"),
        horizontalArrangement = Arrangement.spacedBy(10.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        when {
            work.running -> CircularProgressIndicator(Modifier.size(16.dp), strokeWidth = 2.dp)
            work.failed -> Icon(Lucide.X, null, Modifier.size(16.dp), tint = MaterialTheme.colorScheme.error)
            else -> Icon(Lucide.Check, null, Modifier.size(16.dp), tint = herdr.done)
        }
        Text(
            work.text,
            style = MaterialTheme.typography.bodyMedium,
            color = if (work.failed) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurface,
            maxLines = 8,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

@Composable
private fun Actions(s: TeamSheet, vm: TeamActionsViewModel, onAsk: (String) -> Unit) {
    val t = s.terminal
    val c = s.controls
    // It moved away or ended: only what became of it is left to read.
    if (s.gone) return
    if (c.answer) ActionRow("Answer question", Lucide.MessageCircleQuestion, tint = herdr.blocked) {
        vm.close()
        onAsk(t.address)
    }
    ActionRow("Open terminal", Lucide.SquareTerminal, onClick = vm::openTerminal)
    ActionRow(if (t.pinned) "Unpin" else "Pin to the top", if (t.pinned) Lucide.PinOff else Lucide.Pin, onClick = vm::togglePin)
    ControlRow("Reload settings", Lucide.RefreshCw, c.reload, s.busy, onClick = vm::reload)
    ControlRow("Hand off", Lucide.Bot, c.handoff, s.busy, s.panel is TeamPanel.Handoff, vm::handoff)
    (s.panel as? TeamPanel.Handoff)?.let { Handoff(it, c.handoff.on, vm) }
    ControlRow("Move to machine", Lucide.ArrowRightLeft, c.move, s.busy, s.panel is TeamPanel.Move, vm::move)
    (s.panel as? TeamPanel.Move)?.let { Move(it, c.move.on, vm) }
    ControlRow("Pending messages", Lucide.Mail, c.pending, s.busy, s.panel is TeamPanel.Pending, vm::pending)
    (s.panel as? TeamPanel.Pending)?.let { Pending(it, c.discard && !t.offline, vm) }
    if (c.stop.shown) HorizontalDivider(Modifier.padding(vertical = 4.dp))
    ControlRow("Stop", Lucide.Square, c.stop, s.busy, s.panel is TeamPanel.Stop, vm::stop, MaterialTheme.colorScheme.error)
    (s.panel as? TeamPanel.Stop)?.let { Stop(it, c.stop.on, vm) }
}

/** One that can be off: it says why under its name. */
@Composable
private fun ControlRow(label: String, icon: Painter, control: Control, busy: Boolean, open: Boolean = false, onClick: () -> Unit, tint: Color? = null) {
    // Unfolded, it can still be folded away when it's off by now.
    if (control.shown) ActionRow(label, icon, tint = tint, enabled = !busy && (control.on || open), why = control.why.takeIf { !busy }, onClick = onClick)
}

@Composable
private fun ActionRow(label: String, icon: Painter, tint: Color? = null, enabled: Boolean = true, why: String? = null, onClick: () -> Unit) {
    val scheme = MaterialTheme.colorScheme
    Row(
        Modifier.fillMaxWidth().clickable(enabled, role = Role.Button, onClick = onClick).heightIn(min = 48.dp).padding(horizontal = 20.dp, vertical = 6.dp),
        horizontalArrangement = Arrangement.spacedBy(16.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        val faint = Modifier.alpha(if (enabled) 1f else 0.45f)
        Icon(icon, null, Modifier.size(18.dp).then(faint), tint = tint ?: scheme.onSurfaceVariant)
        Column(Modifier.weight(1f)) {
            Text(label, faint, style = MaterialTheme.typography.bodyLarge, color = tint ?: scheme.onSurface)
            if (why != null) Text(why, style = MaterialTheme.typography.bodySmall, color = scheme.onSurfaceVariant)
        }
    }
}

/** What an action unfolds, in line with its label. */
@Composable
private fun Panel(tag: String, content: @Composable () -> Unit) = Column(
    Modifier.fillMaxWidth().padding(start = 54.dp, end = 20.dp, bottom = 10.dp).testTag(tag),
    verticalArrangement = Arrangement.spacedBy(8.dp),
) { content() }

@Composable
private fun Confirm(label: String, enabled: Boolean, vm: TeamActionsViewModel, danger: Boolean = false, onClick: () -> Unit) = Row(
    Modifier.fillMaxWidth(),
    horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End),
) {
    TextButton(vm::fold) { Text("Cancel") }
    Button(
        onClick,
        Modifier.testTag("team-confirm"),
        enabled = enabled,
        colors = if (danger) ButtonDefaults.buttonColors(containerColor = MaterialTheme.colorScheme.error, contentColor = MaterialTheme.colorScheme.onError)
        else ButtonDefaults.buttonColors(),
    ) { Text(label) }
}

@Composable
private fun Hint(text: String, color: Color = MaterialTheme.colorScheme.onSurfaceVariant) =
    Text(text, style = MaterialTheme.typography.bodySmall, color = color)

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun Chips(names: List<String>, on: String, label: @Composable (String) -> String = { it }, onPick: (String) -> Unit) =
    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        for (n in names) FilterChip(n == on, { onPick(n) }, { Text(label(n)) })
    }

/** The CLI's own name: `Codex` for `codex`. */
private fun cli(harness: String) = programNamed(harness)?.name ?: harness

@Composable
private fun Handoff(p: TeamPanel.Handoff, enabled: Boolean, vm: TeamActionsViewModel) = Panel("team-handoff") {
    Hint("It sums up the work for a new conversation in another CLI, which takes its place.")
    Chips(p.targets, p.target, { cli(it) }, vm::handoffTo)
    Confirm("Hand off", enabled, vm, onClick = vm::confirmHandoff)
}

@Composable
private fun Move(p: TeamPanel.Move, enabled: Boolean, vm: TeamActionsViewModel) = Panel("team-move") {
    // The fields' own copies: typing mustn't wait for the state to come back around.
    var machine by remember(p.targets) { mutableStateOf(p.machine) }
    var folder by remember { mutableStateOf(p.folder) }
    if (p.targets == null) Hint("Looking for machines…")
    else if (p.targets.isNotEmpty()) Chips(p.targets, p.machine) {
        machine = it
        vm.moveTo(it)
    }
    OutlinedTextField(
        machine,
        {
            machine = it
            vm.moveTo(it)
        },
        Modifier.fillMaxWidth().testTag("team-machine"),
        label = { Text("Machine") },
        supportingText = { Text("As the agent's own machine calls it") },
        singleLine = true,
    )
    OutlinedTextField(
        folder,
        {
            folder = it
            vm.moveFolder(it)
        },
        Modifier.fillMaxWidth().testTag("team-folder"),
        label = { Text("Folder there") },
        singleLine = true,
    )
    Confirm("Move", enabled && p.ready, vm, onClick = vm::confirmMove)
}

@Composable
private fun Pending(p: TeamPanel.Pending, canDiscard: Boolean, vm: TeamActionsViewModel) = Panel("team-pending") {
    p.error?.let { Hint(it, MaterialTheme.colorScheme.error) }
    val messages = p.messages
    if (messages != null && messages.isEmpty()) Hint("No pending messages.")
    for (m in messages.orEmpty()) Message(m, p, canDiscard, vm)
    if (p.loading) CircularProgressIndicator(Modifier.size(18.dp), strokeWidth = 2.dp)
    else TextButton(vm::loadPending, enabled = p.discarding == null) { Text("Refresh") }
}

@Composable
private fun Message(m: PendingMessage, p: TeamPanel.Pending, canDiscard: Boolean, vm: TeamActionsViewModel) {
    val scheme = MaterialTheme.colorScheme
    Surface(Modifier.fillMaxWidth(), shape = RoundedCornerShape(10.dp), color = scheme.surfaceContainerHigh) {
        Column(Modifier.padding(start = 12.dp, end = 12.dp, top = 10.dp, bottom = if (canDiscard) 0.dp else 10.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Text("To ${m.to}", style = MaterialTheme.typography.labelMedium, color = scheme.onSurfaceVariant, maxLines = 2, overflow = TextOverflow.Ellipsis)
            Text(m.state, style = MaterialTheme.typography.labelSmall, color = if (m.state.startsWith("Uncertain")) herdr.ansi[3] else herdr.dim)
            Text(m.text, style = MaterialTheme.typography.bodyMedium, maxLines = 12, overflow = TextOverflow.Ellipsis)
            if (canDiscard) Row(Modifier.fillMaxWidth().heightIn(min = 48.dp), verticalAlignment = Alignment.CenterVertically) {
                when (m.id) {
                    p.discarding -> Hint("Discarding…")
                    p.asking -> {
                        Text("Discard message?", Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium)
                        TextButton({ vm.askDiscard(null) }) { Text("Keep") }
                        TextButton(vm::confirmDiscard, colors = ButtonDefaults.textButtonColors(contentColor = scheme.error)) { Text("Discard") }
                    }
                    else -> {
                        Spacer(Modifier.weight(1f))
                        TextButton({ vm.askDiscard(m.id) }, enabled = p.discarding == null && !p.loading) { Text("Discard") }
                    }
                }
            }
        }
    }
}

@Composable
private fun Stop(p: TeamPanel.Stop, enabled: Boolean, vm: TeamActionsViewModel) = Panel("team-stop") {
    Text(p.question, style = MaterialTheme.typography.bodyMedium)
    Confirm("Stop", enabled, vm, danger = true, onClick = vm::confirmStop)
}

// ---- Mains that ended

/** By the agents' title: only where a connected machine can bring one back. */
@Composable
fun ResumeButton(vm: TeamActionsViewModel, modifier: Modifier = Modifier) {
    val can by vm.canResume.collectAsStateWithLifecycle()
    if (can) IconButton(vm::openResume, modifier.testTag("resume")) {
        Icon(Lucide.RotateCcw, "Resume an ended agent", Modifier.size(18.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

/** The mains that ended, the last first: a tap brings one back in a new terminal. Mounted once, over the whole app. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ResumeSheet(vm: TeamActionsViewModel) {
    val state by vm.resume.collectAsStateWithLifecycle()
    val s = state ?: return
    val now = rememberNow()
    ModalBottomSheet(onDismissRequest = vm::closeResume, sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)) {
        Column(Modifier.fillMaxWidth().testTag("resume-sheet")) {
            Row(Modifier.fillMaxWidth().padding(start = 20.dp, end = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                Text("Resume", Modifier.weight(1f), style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold)
                IconButton(vm::loadEnded, enabled = !s.loading && s.resuming == null) {
                    if (s.loading) CircularProgressIndicator(Modifier.size(16.dp), strokeWidth = 2.dp)
                    else Icon(Lucide.RefreshCw, "Refresh", Modifier.size(16.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
            s.error?.let {
                Text(it, Modifier.padding(horizontal = 20.dp, vertical = 4.dp), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error, maxLines = 6, overflow = TextOverflow.Ellipsis)
            }
            val mains = s.mains
            if (mains.isNullOrEmpty()) {
                if (s.loading || s.error == null) Text(
                    if (s.loading) "Loading…" else "No ended agents.",
                    Modifier.padding(start = 20.dp, end = 20.dp, top = 8.dp, bottom = 32.dp),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            } else LazyColumn(contentPadding = PaddingValues(bottom = 24.dp)) {
                items(mains, key = { it.main.session }) { Ended(it, now, s.resuming, vm) }
            }
        }
    }
}

@Composable
private fun Ended(ended: AppEndedMain, now: Long, resuming: String?, vm: TeamActionsViewModel) {
    val m = ended.main
    val scheme = MaterialTheme.colorScheme
    Row(
        Modifier.fillMaxWidth().clickable(enabled = resuming == null, role = Role.Button, onClickLabel = "Resume") { vm.resume(ended) }
            .heightIn(min = 64.dp).padding(horizontal = 20.dp, vertical = 8.dp).testTag("ended-main"),
        horizontalArrangement = Arrangement.spacedBy(12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(Modifier.size(20.dp)) { programNamed(m.harness)?.let { ProgramIcon(it, 20.dp) } }
        Column(Modifier.weight(1f)) {
            Text(ended.title, style = MaterialTheme.typography.bodyLarge, maxLines = 1, overflow = TextOverflow.Ellipsis)
            val runs = listOf(cli(m.harness), m.model.text).filter { it.isNotEmpty() }.joinToString(" · ")
            if (runs.isNotEmpty()) Text(runs, style = MaterialTheme.typography.bodySmall, color = scheme.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
            Text(
                listOf("@${ended.machine}", m.cwd).filter { it.isNotEmpty() }.joinToString("  "),
                style = MaterialTheme.typography.bodySmall,
                color = herdr.dim,
                maxLines = 1,
                overflow = TextOverflow.StartEllipsis,
            )
        }
        if (resuming == m.session) CircularProgressIndicator(Modifier.size(18.dp), strokeWidth = 2.dp)
        else (m.finishedMs ?: m.createdMs)?.let {
            Text(duration(now - it), style = MaterialTheme.typography.labelSmall.merge(tabular), color = herdr.dim, maxLines = 1)
        }
    }
}
