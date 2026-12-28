// What's used of the plans agents run on (herdr-usage-limits on the desktop),
// as state for UsageLimitsSheet.kt: asked of one machine at a time, every five
// minutes while it's on screen, with resets counting down in between.

package dev.herdr.mobile.ui

import androidx.lifecycle.ViewModel
import dev.herdr.mobile.session.LimitsSource
import dev.herdr.mobile.session.MachineTarget
import dev.herdr.mobile.session.reason
import herdr.core.LimitProvider
import herdr.core.LimitWindow
import herdr.core.formatRemainingSeconds
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlin.math.roundToInt

/** How often it's asked again while it's on screen, and how often the countdowns move. */
private const val REFRESH_S = 300L
private const val TICK_MS = 30_000L

/** How much of a window is used. Not the context badge's steps: these are the desktop's for plans. */
enum class Heat {
    Normal, Warm, Hot;

    companion object {
        fun of(percent: Double) = when {
            percent >= 85 -> Hot
            percent >= 60 -> Warm
            else -> Normal
        }
    }
}

// ---- The desktop's rules (herdr-usage-limits/main.js)

private val AGY = Regex("^(agy|antigravity)", RegexOption.IGNORE_CASE)
private val THIRD_PARTY = Regex("""^(3p|Third-party)\b""", RegexOption.IGNORE_CASE)
private val LENGTH = Regex("""(\d+)\s*([mhdw])\b""", RegexOption.IGNORE_CASE)
private val BRAND = Regex("""^(?:Google AI|Google|Claude|ChatGPT|Ollama)\s+""", RegexOption.IGNORE_CASE)

/** The windows to show: Antigravity's third-party ones can't be relied on. */
val LimitProvider.shownWindows: List<LimitWindow>
    get() = if (AGY.containsMatchIn(id)) windows.filterNot { THIRD_PARTY.containsMatchIn(it.tag.trim()) } else windows

/** A window's length by its tag (`5h`, `Gemini 7d`), in minutes; one it doesn't say sorts last. */
private fun minutes(w: LimitWindow): Long {
    val (n, unit) = LENGTH.find(w.tag)?.destructured ?: return Long.MAX_VALUE
    return (n.toLongOrNull() ?: return Long.MAX_VALUE) * when (unit.lowercase()) {
        "m" -> 1
        "h" -> 60
        "d" -> 1440
        else -> 10080
    }
}

/** The two that matter most, the shortest first. */
val LimitProvider.mainWindows: List<LimitWindow> get() = shownWindows.sortedBy(::minutes).take(2)

/** How much of its fullest window is used: what its ring shows. Null without any. */
val LimitProvider.peak: Double? get() = shownWindows.maxOfOrNull { it.usedPercentage }

/** `Google AI Ultra` → `Ultra`. */
val LimitProvider.shortPlan: String? get() = plan?.trim()?.replace(BRAND, "")?.ifEmpty { null }

val LimitProvider.name: String get() = label.ifEmpty { id }

val LimitWindow.used: String get() = "${usedPercentage.roundToInt()}%"

private val LEFT = Regex("""^(?:(\d+)w)?\s*(?:(\d+)d)?\s*(?:(\d+)h)?\s*(?:(\d+)m)?$""", RegexOption.IGNORE_CASE)

/** `5d 23h`, `2h 15m`, `40m` in seconds; null when it's none of those. */
internal fun parseLeft(text: String): Long? {
    val parts = LEFT.find(text.trim())?.groupValues?.drop(1)?.takeIf { p -> p.any { it.isNotEmpty() } } ?: return null
    return parts.zip(listOf(604_800L, 86_400L, 3_600L, 60L)).sumOf { (n, s) -> (n.ifEmpty { "0" }.toLongOrNull() ?: return null) * s }
}

/**
 * When it starts over, counting down: by the time it says, or, from an older
 * herdr-agents, by what was left when it was asked. Null once that's past.
 */
fun LimitWindow.resetsIn(askedS: Long, nowS: Long): String? {
    resetsAt?.let { return formatRemainingSeconds(it, nowS) }
    val said = resetIn?.trim()?.ifEmpty { null } ?: return null
    return formatRemainingSeconds(askedS + (parseLeft(said) ?: return said), nowS)
}

// ---- State

data class LimitsState(
    /** The machines that can say. None: nothing about limits shows anywhere. */
    val machines: List<MachineTarget> = emptyList(),
    /** Whose numbers these are. */
    val machine: MachineTarget? = null,
    /** In herdr-agents' order; empty until it first answers. */
    val providers: List<LimitProvider> = emptyList(),
    val loading: Boolean = false,
    /** Why the last try failed; the numbers before it stay. */
    val error: String? = null,
    /** When the numbers came, and now (unix seconds). */
    val askedS: Long = 0,
    val nowS: Long = 0,
    /** The full sheet is open. */
    val open: Boolean = false,
) {
    val available: Boolean get() = machine != null
}

class LimitsViewModel(
    private val source: LimitsSource,
    private val scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate),
    private val tickMs: Long = TICK_MS,
    private val nowS: () -> Long = { System.currentTimeMillis() / 1000 },
) : ViewModel(scope) {
    private data class Answer(
        val providers: List<LimitProvider> = emptyList(),
        val askedS: Long = 0,
        val loading: Boolean = false,
        val error: String? = null,
    )

    // On the scope's one thread, all of it. Machines by host and name: a label can change.
    private var machines = emptyList<MachineTarget>()
    private val answers = HashMap<Pair<String, String?>, Answer>()
    private var picked: Pair<String, String?>? = null
    private var open = false

    /** How many places show it now; the clock only runs for them. */
    private var watching = 0
    private var clock: Job? = null

    private val _state = MutableStateFlow(LimitsState())
    val state: StateFlow<LimitsState> = _state

    private val MachineTarget.key get() = host to machine

    /** The one you picked while it's there, else the first. */
    private val current get() = machines.find { it.key == picked } ?: machines.firstOrNull()

    init {
        scope.launch {
            source.limitsTargets.collect { now ->
                machines = now
                if (now.isEmpty()) open = false
                // Once as it's first there, on screen or not; a reconnect alone is no reason to ask again.
                current?.let { if (it.key !in answers) fetch(it) }
                if (watching > 0) refreshOld()
                show()
            }
        }
    }

    private fun show() {
        val m = current
        val a = m?.let { answers[it.key] } ?: Answer()
        _state.value = LimitsState(
            machines = machines,
            machine = m,
            providers = a.providers.filter { it.windows.isNotEmpty() || it.status.isNotEmpty() },
            loading = a.loading,
            error = a.error,
            askedS = a.askedS,
            nowS = nowS(),
            open = open && m != null,
        )
    }

    private fun refreshOld() {
        val m = current ?: return
        val a = answers[m.key]
        if (a == null || nowS() - a.askedS >= REFRESH_S) fetch(m)
    }

    private fun fetch(m: MachineTarget, fresh: Boolean = false) {
        val had = answers[m.key] ?: Answer()
        if (had.loading) return
        answers[m.key] = had.copy(loading = true)
        show()
        scope.launch {
            answers[m.key] = try {
                Answer(source.fetchLimits(m.host, fresh, m.machine), nowS())
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                had.copy(loading = false, error = e.reason)
            }
            show()
        }
    }

    /** It's on screen: the countdowns run and old numbers are asked for again, until [unwatch]. */
    fun watch() {
        if (watching++ > 0) return
        refreshOld()
        show()
        clock = scope.launch {
            while (true) {
                delay(tickMs)
                refreshOld()
                show()
            }
        }
    }

    fun unwatch() {
        if (--watching > 0) return
        clock?.cancel()
        clock = null
    }

    /** You asked: the providers themselves, not what herdr-agents remembers. */
    fun refresh() {
        current?.let { fetch(it, fresh = true) }
    }

    fun pick(m: MachineTarget) {
        picked = m.key
        refreshOld()
        show()
    }

    fun open() {
        open = true
        show()
    }

    fun close() {
        open = false
        show()
    }
}
