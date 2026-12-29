// What's used of the plans agents run on, as the desktop's herdr-usage-limits:
// a ring for each plan over the agents list (a block in the tablet's sidebar),
// and a sheet with all of it. Nothing of it shows without a machine that can
// say; its state and rules are LimitsViewModel.kt.

package dev.herdr.mobile.ui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.LifecycleStartEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import herdr.core.LimitProvider
import herdr.core.LimitWindow
import herdr.core.Program
import herdr.core.programNamed

/** Its numbers stay current for as long as this is on screen, and the app in front. */
@Composable
private fun Watch(vm: LimitsViewModel) = LifecycleStartEffect(vm) {
    vm.watch()
    onStopOrDispose { vm.unwatch() }
}

@Composable
private fun heat(percent: Double): Color = when (Heat.of(percent)) {
    Heat.Normal -> herdr.ansi[10]
    Heat.Warm -> herdr.ansi[11]
    Heat.Hot -> herdr.blocked
}

/** A number's color: the text's own until it's getting high. */
@Composable
private fun figure(percent: Double): Color = if (Heat.of(percent) == Heat.Normal) MaterialTheme.colorScheme.onSurface else heat(percent)

private fun iconOf(p: LimitProvider): Program? = programNamed(p.id)

/** Why there are no fresh numbers; null when there are. */
private fun trouble(p: LimitProvider): String? = when (p.status) {
    "", "ok" -> null
    "needs-login" -> "Sign in needed"
    "unavailable" -> "Unavailable"
    "stale" -> "Cached"
    else -> p.status.replaceFirstChar { it.uppercase() }
}

private fun summary(p: LimitProvider, s: LimitsState) = buildList {
    add(p.name)
    for (w in p.shownWindows) add("${w.tag} ${w.used} used" + (w.resetsIn(s.askedS, s.nowS)?.let { ", resets in $it" } ?: ""))
    trouble(p)?.let(::add)
}.joinToString("; ")

/** How much of its fullest window is used, around its icon. */
@Composable
private fun Ring(p: LimitProvider, s: LimitsState, size: Dp) {
    val percent = p.peak
    val color = percent?.let { heat(it) } ?: Color.Transparent
    val track = MaterialTheme.colorScheme.outlineVariant
    val said = summary(p, s)
    Box(Modifier.size(size).semantics { contentDescription = said }, contentAlignment = Alignment.Center) {
        Canvas(Modifier.fillMaxSize()) {
            val stroke = Stroke(2.5.dp.toPx(), cap = StrokeCap.Round)
            val at = Offset(stroke.width / 2, stroke.width / 2)
            val arc = Size(this.size.width - stroke.width, this.size.height - stroke.width)
            drawArc(track, 0f, 360f, false, at, arc, style = stroke)
            if (percent != null && percent >= 0.5) drawArc(color, -90f, 3.6f * percent.coerceAtMost(100.0).toFloat(), false, at, arc, style = stroke)
        }
        iconOf(p)?.let { ProgramIcon(it, size * 0.5f) }
    }
}

/** The phone's: a ring for each plan over the agents list. A tap opens the sheet. */
@Composable
fun UsageLimitsStrip(vm: LimitsViewModel) {
    val s by vm.state.collectAsStateWithLifecycle()
    if (!s.available) return
    Watch(vm)
    val style = MaterialTheme.typography.labelMedium.merge(tabular)
    Row(
        Modifier.fillMaxWidth().clickable(role = Role.Button, onClickLabel = "Usage limits", onClick = vm::open)
            .heightIn(min = 52.dp).padding(horizontal = 16.dp).testTag("limits-strip"),
        horizontalArrangement = Arrangement.spacedBy(12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (s.providers.isEmpty()) Text(
            if (s.error != null) "Usage limits unavailable" else "Checking usage limits…",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        for (p in s.providers) Row(
            Modifier.weight(1f),
            horizontalArrangement = Arrangement.spacedBy(6.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Ring(p, s, 32.dp)
            val peak = p.peak
            Text(
                peak?.let { "${Math.round(it)}%" } ?: "—",
                Modifier.clearAndSetSemantics {},
                style = style,
                color = peak?.let { figure(it) } ?: herdr.dim,
                maxLines = 1,
                softWrap = false,
            )
        }
    }
}

/** The tablet's, over Settings: folded, its rings on one line; else a row for each plan. On the rail, the rings alone. */
@Composable
fun UsageLimitsBlock(vm: LimitsViewModel, collapsed: Boolean, rail: Boolean, onToggle: () -> Unit) {
    val s by vm.state.collectAsStateWithLifecycle()
    if (!s.available) return
    Watch(vm)
    val dim = MaterialTheme.colorScheme.onSurfaceVariant
    val fold = Modifier.clickable(role = Role.Button, onClickLabel = if (collapsed) "Expand usage limits" else "Collapse usage limits", onClick = onToggle)
    val chevron = if (collapsed) Lucide.ChevronRight else Lucide.ChevronDown
    val open = Modifier.clickable(role = Role.Button, onClickLabel = "Usage limits", onClick = vm::open)
    if (rail) {
        Column(Modifier.fillMaxWidth().testTag("limits-block"), horizontalAlignment = Alignment.CenterHorizontally) {
            Box(Modifier.fillMaxWidth().then(fold).height(32.dp), contentAlignment = Alignment.Center) {
                Icon(chevron, "Usage limits", Modifier.size(14.dp), tint = dim)
            }
            if (!collapsed) Column(
                Modifier.fillMaxWidth().then(open).padding(bottom = 8.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
            ) { for (p in s.providers) Ring(p, s, 28.dp) }
        }
        return
    }
    Column(Modifier.fillMaxWidth().testTag("limits-block")) {
        Row(Modifier.fillMaxWidth().height(40.dp).padding(end = 8.dp), verticalAlignment = Alignment.CenterVertically) {
            Row(
                Modifier.weight(1f).fillMaxHeight().then(fold).padding(start = 16.dp),
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Icon(chevron, null, Modifier.size(14.dp), tint = dim)
                Text("Limits", style = MaterialTheme.typography.labelLarge, color = dim, maxLines = 1)
            }
            if (collapsed) Row(
                Modifier.fillMaxHeight().then(open).padding(horizontal = 6.dp),
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) { for (p in s.providers) Ring(p, s, 24.dp) }
            RefreshButton(s.loading, vm::refresh, Modifier.size(32.dp))
        }
        if (!collapsed) Column(
            Modifier.fillMaxWidth().then(open).padding(start = 16.dp, end = 16.dp, bottom = 10.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            if (s.providers.isEmpty()) Text(
                s.error ?: "Checking…",
                style = MaterialTheme.typography.bodySmall,
                color = dim,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
            for (p in s.providers) Row(
                Modifier.fillMaxWidth().heightIn(min = 28.dp),
                horizontalArrangement = Arrangement.spacedBy(10.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                val said = summary(p, s)
                Box(Modifier.size(16.dp).semantics { contentDescription = said }) { iconOf(p)?.let { ProgramIcon(it, 16.dp) } }
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(1.dp)) {
                    val windows = p.mainWindows
                    if (windows.isEmpty()) Text(trouble(p) ?: "No usage data yet", style = MaterialTheme.typography.labelMedium, color = dim, maxLines = 1)
                    // The largest unit alone: `5d 23h` → `5d`.
                    for (w in windows) Bar(w, w.resetsIn(s.askedS, s.nowS)?.substringBefore(' ').orEmpty())
                }
            }
        }
    }
}

/** A window's bar and how much of it is used; and when it starts over, in a column of its own. */
@Composable
private fun Bar(w: LimitWindow, reset: String? = null, thick: Dp = 4.dp) {
    val style = MaterialTheme.typography.labelSmall.merge(tabular)
    val percent = w.usedPercentage.coerceIn(0.0, 100.0)
    Row(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
        Box(Modifier.weight(1f).height(thick).clip(CircleShape).background(MaterialTheme.colorScheme.surfaceContainerHighest)) {
            if (percent >= 0.5) Box(Modifier.fillMaxWidth((percent / 100).toFloat()).fillMaxHeight().clip(CircleShape).background(heat(percent)))
        }
        Text(w.used, Modifier.width(34.dp), color = figure(percent), style = style, textAlign = TextAlign.End, maxLines = 1, softWrap = false)
        if (reset != null) Text(reset, Modifier.width(30.dp), color = herdr.dim, style = style, textAlign = TextAlign.End, maxLines = 1, overflow = TextOverflow.Ellipsis)
    }
}

@Composable
private fun RefreshButton(loading: Boolean, onClick: () -> Unit, modifier: Modifier = Modifier) {
    IconButton(onClick, modifier.testTag("limits-refresh"), enabled = !loading) {
        if (loading) CircularProgressIndicator(Modifier.size(16.dp), strokeWidth = 2.dp)
        else Icon(Lucide.RefreshCw, "Refresh usage limits", Modifier.size(16.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

/** Every plan in full. Mounted once, over the whole app. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun UsageLimitsSheet(vm: LimitsViewModel) {
    val s by vm.state.collectAsStateWithLifecycle()
    if (!s.open) return
    Watch(vm)
    ModalBottomSheet(onDismissRequest = vm::close, sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)) {
        Column(Modifier.fillMaxWidth().testTag("limits-sheet")) {
            Row(Modifier.fillMaxWidth().padding(start = 20.dp, end = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                Text("Usage limits", Modifier.weight(1f), style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold)
                RefreshButton(s.loading, vm::refresh)
            }
            // Each machine has its own logins.
            if (s.machines.size > 1) Row(
                Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).padding(horizontal = 16.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                for (m in s.machines) FilterChip(m == s.machine, { vm.pick(m) }, { Text(m.label) }, Modifier.testTag("limits-machine"))
            }
            Column(
                Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(start = 16.dp, end = 16.dp, top = 4.dp, bottom = 24.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                s.error?.let {
                    Text(it, Modifier.padding(horizontal = 4.dp), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error, maxLines = 6, overflow = TextOverflow.Ellipsis)
                }
                if (s.providers.isEmpty() && s.error == null) Text(
                    if (s.loading) "Checking limits…" else "No plans to show.",
                    Modifier.padding(4.dp),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                for (p in s.providers) Plan(p, s)
            }
        }
    }
}

@Composable
private fun Plan(p: LimitProvider, s: LimitsState) {
    val scheme = MaterialTheme.colorScheme
    Surface(Modifier.fillMaxWidth(), shape = RoundedCornerShape(10.dp), color = scheme.surfaceContainerHigh) {
        Column(Modifier.padding(horizontal = 14.dp, vertical = 12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                iconOf(p)?.let { ProgramIcon(it, 18.dp) }
                Text(p.name, Modifier.weight(1f, fill = false), style = MaterialTheme.typography.bodyLarge, fontWeight = FontWeight.Medium, maxLines = 1, overflow = TextOverflow.Ellipsis)
                p.shortPlan?.let { Pill(it, scheme.onSurfaceVariant, max = 160.dp) }
                trouble(p)?.let { Pill(it, if (p.status == "stale") herdr.dim else herdr.ansi[3]) }
            }
            for (w in p.shownWindows) Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                val reset = w.resetsIn(s.askedS, s.nowS)
                Row {
                    Text(w.tag, Modifier.weight(1f), style = MaterialTheme.typography.labelMedium, color = scheme.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    if (reset != null) Text("resets in $reset", style = MaterialTheme.typography.labelMedium.merge(tabular), color = herdr.dim, maxLines = 1)
                }
                Bar(w, thick = 6.dp)
            }
            val note = p.note.ifBlank { if (p.shownWindows.isEmpty() && trouble(p) == null) "No usage data yet" else "" }
            if (note.isNotEmpty()) Text(note, style = MaterialTheme.typography.bodySmall, color = scheme.onSurfaceVariant)
        }
    }
}
