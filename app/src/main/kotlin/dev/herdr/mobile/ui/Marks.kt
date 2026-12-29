// The few pieces Material doesn't have: the desktop's attention marks and
// space avatars, the connection badge in the top bar, and the app's dialog
// (a Material AlertDialog drawn from a ViewModel's DialogState).

package dev.herdr.mobile.ui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.scale
import androidx.compose.ui.graphics.drawscope.translate
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import dev.herdr.mobile.DialogState
import dev.herdr.mobile.session.Connection
import dev.herdr.mobile.session.Machine
import dev.herdr.mobile.session.MachineState
import herdr.core.AgentAlert
import herdr.core.Attention
import kotlinx.coroutines.delay

val SECTION = mapOf(
    Attention.Blocked to "Needs you",
    Attention.Done to "Done",
    Attention.Working to "Working",
    Attention.Idle to "Idle",
)

@Composable
fun tone(a: Attention): Color = when (a) {
    Attention.Blocked -> herdr.blocked
    Attention.Done -> herdr.done
    Attention.Working -> herdr.working
    Attention.Idle -> MaterialTheme.colorScheme.onSurfaceVariant
}

/**
 * How an agent's attention looks, as in the desktop's agents list: a spinner
 * while working, "Needs you" when blocked, a check when done, a ring when idle.
 */
@Composable
fun StatusMark(attention: Attention?, compact: Boolean = false) {
    val label = Modifier.semantics { attention?.let { contentDescription = SECTION.getValue(it) } }
    when (attention) {
        Attention.Working -> Spinner(label.size(15.dp))
        Attention.Blocked -> Box(
            label.clip(RoundedCornerShape(if (compact) 4.dp else 6.dp))
                .background(herdr.blocked.copy(alpha = 0.15f))
                .then(if (compact) Modifier.size(16.dp) else Modifier.padding(horizontal = 6.dp, vertical = 2.dp)),
            contentAlignment = Alignment.Center,
        ) {
            Text(if (compact) "!" else "Needs you", color = herdr.blocked, fontSize = 11.sp, fontWeight = FontWeight.Bold)
        }
        Attention.Done -> Icon(Lucide.Check, null, label.size(14.dp), tint = herdr.done)
        Attention.Idle -> Box(label.padding(horizontal = 3.dp).size(8.dp).border(1.5.dp, herdr.idle, CircleShape))
        null -> Box(Modifier.padding(horizontal = 3.dp).size(8.dp))
    }
}

private const val SLEEP_FRAMES = 10
private const val SLEEP_MS = 180L

private val PEON_SHADOW = Color(0xB30B0B10)
private val PEON_BOOTS = Color(0xFF5C3A21)
private val PEON_BOOTS_OUTLINE = Color(0xFF3B2312)
private val PEON_LEGS = Color(0xFF46A832)
private val PEON_VEST = Color(0xFF7D3B26)
private val PEON_VEST_OUTLINE = Color(0xFF4D2114)
private val PEON_SKIN = Color(0xFF53C63B)
private val PEON_HEAD_OUTLINE = Color(0xFF2D7A1E)
private val PEON_EYE = Color(0xFF183D11)
private val PEON_TUSK = Color(0xFFF0ECD8)
private val PEON_HANDLE = Color(0xFF8C6239)
private val PEON_BLADE = Color(0xFFA8B0BC)
private val PEON_BLADE_OUTLINE = Color(0xFF5E6570)
private val PEON_Z_FILL = Color(0xFF57FF47)
private val PEON_Z_OUTLINE = Color(0xFFC8FF3E)
private val PEON_Z_FILL_LIGHT = Color(0xFF2BB81E)
private val PEON_Z_OUTLINE_LIGHT = Color(0xFF146610)

private class PeonPaths {
    val boots = Path().apply {
        moveTo(13.5f, 17.6f)
        lineTo(18.5f, 17.4f)
        lineTo(19.5f, 15.8f)
        lineTo(18.4f, 15.2f)
        lineTo(17.3f, 16.4f)
        lineTo(13.5f, 16.4f)
        close()
    }
    val ear = Path().apply {
        moveTo(3.8f, 14.9f)
        lineTo(2.5f, 14.1f)
        lineTo(4.6f, 14.6f)
        close()
    }
    val eye = Path().apply {
        moveTo(4f, 15.9f)
        quadraticTo(4.9f, 16.9f, 5.8f, 15.9f)
    }
    val blade = Path().apply {
        moveTo(10.4f, 13.8f)
        cubicTo(11.8f, 13.5f, 12.6f, 14.4f, 12f, 15.8f)
        lineTo(10.2f, 15f)
        close()
    }
    val z = Path().apply {
        moveTo(0.8f, 0.8f)
        lineTo(9.2f, 0.8f)
        lineTo(9.2f, 3.1f)
        lineTo(4.2f, 7.1f)
        lineTo(9.2f, 7.1f)
        lineTo(9.2f, 9.2f)
        lineTo(0.8f, 9.2f)
        lineTo(0.8f, 6.9f)
        lineTo(5.8f, 2.9f)
        lineTo(0.8f, 2.9f)
        close()
    }
}

private fun DrawScope.drawRisingZ(zPath: Path, p: Float, baseX: Float, fill: Color, outline: Color) {
    val opacity = when {
        p < 0.15f -> p / 0.15f
        p > 0.72f -> (1f - p) / 0.28f
        else -> 1f
    }
    if (opacity <= 0.02f) return
    val zSize = 4.4f + 3.2f * p
    val x = baseX + (if (p > 0.5f) 0.7f else -0.3f) * (p - 0.5f) - zSize / 2f
    val y = 12.2f - 9.4f * p - zSize / 2f
    translate(x, y) {
        scale(scale = zSize / 10f, pivot = Offset.Zero) {
            drawPath(zPath, fill.copy(alpha = 0.14f * opacity), style = Stroke(3.6f, join = StrokeJoin.Round))
            drawPath(zPath, fill.copy(alpha = 0.24f * opacity), style = Stroke(2.2f, join = StrokeJoin.Round))
            drawPath(zPath, fill.copy(alpha = opacity))
            drawPath(zPath, outline.copy(alpha = opacity), style = Stroke(0.9f, join = StrokeJoin.Round))
        }
    }
}

/** Finished itself, its helpers still work: the desktop's sleeping Lazy Peon with rising Z's. */
@Composable
fun WaitingMark() {
    val paths = remember { PeonPaths() }
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    var frame by remember { mutableIntStateOf(((System.currentTimeMillis() / SLEEP_MS) % SLEEP_FRAMES).toInt()) }
    LaunchedEffect(lifecycle) {
        lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
            while (true) {
                delay(SLEEP_MS)
                frame = (frame + 1) % SLEEP_FRAMES
            }
        }
    }
    val light = herdr.light
    val zFill = if (light) PEON_Z_FILL_LIGHT else PEON_Z_FILL
    val zOutline = if (light) PEON_Z_OUTLINE_LIGHT else PEON_Z_OUTLINE
    Canvas(Modifier.size(22.dp).semantics { contentDescription = "Waiting on helpers" }) {
        scale(scale = size.minDimension / 22f, pivot = Offset.Zero) {
            drawOval(PEON_SHADOW, topLeft = Offset(2.2f, 18.3f), size = Size(17.6f, 2.6f))
            drawPath(paths.boots, PEON_BOOTS)
            drawPath(paths.boots, PEON_BOOTS_OUTLINE, style = Stroke(0.4f, join = StrokeJoin.Round))
            drawRoundRect(PEON_LEGS, topLeft = Offset(11.4f, 16.1f), size = Size(4.4f, 2.6f), cornerRadius = CornerRadius(1.1f))
            drawRoundRect(PEON_VEST, topLeft = Offset(7.4f, 15.3f), size = Size(5.2f, 3.6f), cornerRadius = CornerRadius(1.2f))
            drawRoundRect(PEON_VEST_OUTLINE, topLeft = Offset(7.4f, 15.3f), size = Size(5.2f, 3.6f), cornerRadius = CornerRadius(1.2f), style = Stroke(0.45f))
            drawOval(PEON_SKIN, topLeft = Offset(2.2f, 14.5f), size = Size(5.2f, 4.4f))
            drawOval(PEON_HEAD_OUTLINE, topLeft = Offset(2.2f, 14.5f), size = Size(5.2f, 4.4f), style = Stroke(0.45f))
            drawPath(paths.ear, PEON_SKIN)
            drawPath(paths.eye, PEON_EYE, style = Stroke(0.65f, cap = StrokeCap.Round))
            drawLine(PEON_TUSK, Offset(6.1f, 17.5f), Offset(7.1f, 16.1f), strokeWidth = 0.75f, cap = StrokeCap.Round)
            drawLine(PEON_HANDLE, Offset(7.9f, 18.6f), Offset(11.7f, 14.3f), strokeWidth = 0.9f, cap = StrokeCap.Round)
            drawPath(paths.blade, PEON_BLADE)
            drawPath(paths.blade, PEON_BLADE_OUTLINE, style = Stroke(0.4f, join = StrokeJoin.Round))

            val phase = frame / SLEEP_FRAMES.toFloat()
            drawRisingZ(paths.z, phase, 10.6f, zFill, zOutline)
            drawRisingZ(paths.z, (phase + 0.5f) % 1f, 11.4f, zFill, zOutline)
        }
    }
}

/** What an alert's pill and mark are drawn in: progress states are green, the rest needs you. */
@Composable
fun tone(alert: AgentAlert): Color = when (alert.kind) {
    AgentAlert.Kind.Moving, AgentAlert.Kind.Background, AgentAlert.Kind.Reply -> herdr.working
    else -> herdr.blocked
}

/**
 * An agent's mark in its team (herdr-agents-sidebar `mark`): needs you first,
 * then waiting on its helpers (sleeping peon), then its own. A settled helper
 * with an alert gets a dot in its alert's color.
 */
@Composable
fun TeamMark(state: Attention?, waiting: Boolean, helper: Boolean, alert: AgentAlert?) {
    val settled = helper && (state == Attention.Idle || state == Attention.Done)
    when {
        state == Attention.Blocked -> StatusMark(state, compact = true)
        waiting -> WaitingMark()
        settled && alert != null -> Box(
            Modifier.padding(horizontal = 3.dp).size(8.dp).clip(CircleShape).background(tone(alert))
                .semantics { contentDescription = alert.text },
        )
        else -> StatusMark(state, compact = true)
    }
}

/**
 * A bold 135-degree arc on its track, matching the desktop's spinner.svg and
 * turning in steps so it redraws 15 times a second instead of 60.
 */
@Composable
private fun Spinner(modifier: Modifier) {
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    var turn by remember { mutableFloatStateOf(0f) }
    LaunchedEffect(lifecycle) {
        lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
            while (true) {
                delay(1000L / 15)
                turn = (turn + 28f) % 360f
            }
        }
    }
    val color = herdr.working
    Canvas(modifier.graphicsLayer { rotationZ = turn }) {
        val stroke = Stroke(2.6.dp.toPx(), cap = StrokeCap.Round)
        val inset = 2.dp.toPx()
        val arc = Size(size.width - inset * 2, size.height - inset * 2)
        drawArc(color.copy(alpha = 0.22f), 0f, 360f, false, Offset(inset, inset), arc, style = stroke)
        drawArc(color, -90f, 135f, false, Offset(inset, inset), arc, style = stroke)
    }
}

// The desktop's avatar colors in its order (spaces mod): one strong color per
// hue, light and dark alike. A space keeps its color while its position does.
private val AVATARS = listOf(
    Color(0xFF22A99A),
    Color(0xFFE3814F),
    Color(0xFF5B8DEF),
    Color(0xFF8B7CF6),
    Color(0xFF3FAE6A),
    Color(0xFFD9649A),
)

@Composable
fun SpaceAvatar(name: String, avatar: Int, size: Dp = 24.dp) {
    val fill = AVATARS[avatar % AVATARS.size]
    Box(
        Modifier.size(size).clip(RoundedCornerShape(size * 0.28f)).background(fill),
        contentAlignment = Alignment.Center,
    ) {
        val first = if (name.isEmpty()) "?" else String(Character.toChars(name.codePointAt(0))).uppercase()
        // Its line as tall as the mark, so the letter sits in the middle at any size
        // (the inherited 24sp line only fits the 24dp mark).
        Text(first, color = Color.White, fontSize = (size.value * 0.55f).sp, lineHeight = size.value.sp, fontWeight = FontWeight.Bold)
    }
}

/** Where the phone is connected: a dot in the connection's color and the host's name. */
@Composable
fun ConnectionBadge(host: String, connection: Connection, end: Dp = 16.dp) {
    val dot = when (connection) {
        Connection.Idle -> MaterialTheme.colorScheme.onSurfaceVariant
        Connection.Connected -> herdr.connected
        Connection.Connecting, Connection.Partial -> herdr.ansi[11]
        Connection.Lost -> herdr.blocked
    }
    DotLabel(host, connection.label, dot, end)
}

/** The same badge for one machine: where a terminal runs, and whether it's reachable. */
@Composable
fun MachineBadge(machine: Machine) {
    val dot = when (machine.state) {
        MachineState.Connected -> herdr.connected
        MachineState.Connecting -> herdr.ansi[11]
        MachineState.Asleep -> MaterialTheme.colorScheme.onSurfaceVariant
        MachineState.Lost -> herdr.blocked
    }
    DotLabel(machine.label, machine.state.label, dot)
}

@Composable
private fun DotLabel(label: String, state: String, dot: Color, end: Dp = 16.dp) {
    Row(
        Modifier.padding(end = end).semantics { contentDescription = "$state $label" },
        horizontalArrangement = Arrangement.spacedBy(6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(Modifier.size(6.dp).clip(CircleShape).background(dot))
        Text(label, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

/** One clock for every "4m" on screen, ticking once a minute. */
@Composable
fun rememberNow(): Long {
    var now by remember { mutableLongStateOf(System.currentTimeMillis()) }
    LaunchedEffect(Unit) {
        while (true) {
            delay(60_000)
            now = System.currentTimeMillis()
        }
    }
    return now
}

@Composable
fun AppDialog(state: DialogState?, onDismiss: () -> Unit) {
    val d = state ?: return
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(d.title) },
        text = d.detail?.takeIf { it.isNotEmpty() }?.let { { Text(it) } },
        confirmButton = {
            if (d.confirm != null) {
                TextButton(
                    d.onConfirm,
                    colors = if (d.destructive) ButtonDefaults.textButtonColors(contentColor = MaterialTheme.colorScheme.error)
                    else ButtonDefaults.textButtonColors(),
                ) { Text(d.confirm) }
            } else {
                TextButton(onDismiss) { Text("OK") }
            }
        },
        dismissButton = if (d.confirm != null) ({ TextButton(onDismiss) { Text("Cancel") } }) else null,
    )
}
