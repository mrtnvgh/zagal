// The live terminals, kept for as long as the activity: the one on screen and
// the last few shown, each a ghostty view with its attach stream, as herdr-app
// keeps its tabs. Switching back to one shows the same grid with nothing to
// replay, so it never flashes the screen at the size the program had before.
// The core's attach stream feeds each; bytes are credited back only once
// drawn, so a flood can't swamp the phone; a dropped connection reattaches
// (`resumed`) as soon as the client is back.
//
// A terminal is watched (`observe`) until you take it over: it keeps the size
// its own screen gave it, here drawn as small as that needs, and the core
// takes nothing typed here. Taken over (Fit), it's this screen's size and
// this keyboard's, until you leave it. One this phone just made starts that
// way: no other screen has a size it would lose.

package dev.herdr.mobile.ui

import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.graphics.Typeface
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.KeyEvent
import android.view.ViewGroup
import android.widget.Toast
import androidx.core.content.res.ResourcesCompat
import dev.herdr.mobile.R
import dev.herdr.mobile.session.Prefs
import dev.herdr.mobile.session.drawLigatures
import dev.herdr.mobile.session.hostOf
import dev.herdr.mobile.session.localOf
import dev.herdr.mobile.session.readFile
import dev.herdr.mobile.session.readImage
import dev.herdr.mobile.session.reason
import dev.herdr.terminal.KeyBarMode
import dev.herdr.terminal.KeyColors
import dev.herdr.terminal.TerminalTheme
import dev.herdr.terminal.TerminalView
import herdr.core.AttachOptions
import herdr.core.Attached
import herdr.core.Client
import herdr.core.Display
import herdr.core.End
import herdr.core.pasted
import herdr.core.put
import java.io.ByteArrayOutputStream
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

sealed interface PaneState {
    data object Waiting : PaneState
    data object Attaching : PaneState
    data object Live : PaneState
    data class Ended(val why: String) : PaneState
    data class Failed(val why: String) : PaneState
}

private fun TerminalView.detach() {
    (parent as? ViewGroup)?.removeView(this)
}

/** How many terminals stay attached: the one on screen and the last ones shown. */
private const val KEPT = 4

/** A resized program's redraw is in once its output pauses this long (ms)... */
private const val SETTLED_MS = 32L

/** ...or after this long, if it doesn't redraw at all (ms). */
private const val SETTLE_MAX_MS = 100L

/** The most a main-thread turn spends parsing output before letting a frame or a touch in (ms). */
private const val PARSE_BUDGET_MS = 8L

/** One attached terminal: its view, its stream and how the attach is going. */
private class Live(val view: TerminalView, val state: MutableStateFlow<PaneState>, initialObserve: Boolean) {
    var job: Job? = null
    var stream: Attached? = null

    /** Watched, at its own size and without input; else it's this screen's. */
    val observing = MutableStateFlow(initialObserve)

    /** True only when the user explicitly switched this terminal into Observe via the pill. */
    var manualObserve = false

    /** The program's size, as its core has it. */
    var own: Pair<Int, Int>? = null

    /** The font size set here, and the grid that made; null until it's laid out. */
    var font = 0f
    var styledFont = 0f
    var pinched = false
    val grid = MutableStateFlow<Pair<Int, Int>?>(null)

    /** Its typeface, null for the system's; and what [font] was last fitted to, null when it's not a fitted one. */
    var typeface: Typeface? = null
    var fitted: Fitted? = null

    /** Typed since it was taken over, until there's a stream that takes it: sent as that opens. */
    var early: EarlyInput? = null

    /** Output is being parsed: what the view sends now is its answer to the program, not you. */
    var parsing = false
}

/** All that a watched terminal's font size follows from: the same again, and there's nothing to fit. */
private data class Fitted(val area: Pair<Int, Int>, val own: Pair<Int, Int>, val most: Float, val typeface: Typeface?)

/** The most that's kept of what's typed before there's a stream to take it (bytes). */
internal const val EARLY_MAX = 64 * 1024

/**
 * What's typed before there's a stream to take it, up to [max] bytes. A write
 * that doesn't fit is left out whole, half a paste being worse than none, and
 * so is all after it: an Enter meant for that paste mustn't go without it.
 */
internal class EarlyInput(private val max: Int = EARLY_MAX) {
    private val kept = ByteArrayOutputStream()
    private var full = false

    fun write(bytes: ByteArray) {
        if (bytes.size > max - kept.size()) full = true
        if (!full) kept.write(bytes, 0, bytes.size)
    }

    fun toByteArray(): ByteArray = kept.toByteArray()
}

/** What a terminal is attached with: anything else here is a new attach. */
private data class Want(val client: Client?, val observe: Boolean, val grid: Pair<Int, Int>?)

/** The smallest font a watched terminal is drawn in to show all of it (dp; the view's own least). */
internal const val LEAST_FONT = 4f

/**
 * The font size at which a grid that's `grid` cells at `font` holds `own`:
 * no bigger than `most`, your own size, and no smaller than [LEAST_FONT].
 */
internal fun fittingFont(font: Float, grid: Pair<Int, Int>, own: Pair<Int, Int>, most: Float): Float {
    val scale = minOf(grid.first.toFloat() / own.first, grid.second.toFloat() / own.second)
    return (font * scale).coerceIn(LEAST_FONT, most)
}

/** How near [fitFont] gets to the largest font that fits (dp). */
internal const val FONT_STEP = 0.1f

/**
 * The largest font size, to within [FONT_STEP], whose grid holds `own`: `most`
 * if that does, [LEAST_FONT] if none does. `gridAt` is the grid a size makes,
 * null before it's laid out. Whatever size it was drawn in before doesn't
 * count, so the same terminal in the same room always gets the same one.
 *
 * Cells are whole pixels, so a grid jumps from too few cells to more than
 * enough, and [fittingFont]'s guess from either side can be on the other. Each
 * guess narrows down what's between a size that fits and one that doesn't.
 */
internal fun fitFont(own: Pair<Int, Int>, most: Float, gridAt: (Float) -> Pair<Int, Int>?): Float {
    fun holds(grid: Pair<Int, Int>) = grid.first >= own.first && grid.second >= own.second
    var at = most
    var grid = gridAt(at) ?: return most
    if (holds(grid)) return most
    var fits = LEAST_FONT
    var over = most
    while (over - fits > FONT_STEP) {
        val guess = fittingFont(at, grid, own, most)
        at = if (guess >= fits + FONT_STEP && guess <= over - FONT_STEP) guess else (fits + over) / 2
        grid = gridAt(at) ?: return most
        if (holds(grid)) fits = at else over = at
    }
    return fits
}

/** How long "you're only watching" shows after typing into a watched terminal (ms). */
private const val REFUSED_MS = 3000L

/** A watched terminal's grid or its program's size changed: it's painted again once they've stopped changing (ms). */
private const val REPAINT_MS = 150L

/** A view just put (back) on screen is laid out for it within this (ms), looked for every [LAID_OUT_POLL_MS]. */
private const val LAID_OUT_MAX_MS = 100L
private const val LAID_OUT_POLL_MS = 8L

/** Waits for the view's layout, when one is due: until then a kept one has the size it was last on screen at. */
private suspend fun TerminalView.awaitLayout() {
    withTimeoutOrNull(LAID_OUT_MAX_MS) {
        while (!isAttachedToWindow || isLayoutRequested) delay(LAID_OUT_POLL_MS)
    }
}

/** Everything here runs on the main thread (the scope is the activity's composition). */
@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
class TerminalHost(
    private val context: Context,
    private val scope: CoroutineScope,
    /** A host's client while it's connected. */
    private val client: (host: String) -> Flow<Client?>,
    /** A terminal's size as its core has it, as it changes. */
    private val sizes: (address: String) -> Flow<Pair<Int, Int>?>,
    /** Whether this phone just made it: asked as it's shown, true once. */
    private val madeHere: (address: String) -> Boolean,
    /** Whether terminals open read-only (Observe) by default; false opens directly in Fit mode. */
    private val observeByDefault: () -> Boolean = { false },
) {
    // Most recently shown last; the last one is on screen.
    private val kept = LinkedHashMap<String, Live>()
    private val shown = MutableStateFlow<Live?>(null)
    private val main = Handler(Looper.getMainLooper())
    private val keyboard = SoftKeyboard(scope)

    /** The soft keyboard's height and the one it's moving to, as they change: sizes wait while they differ. */
    fun keyboardMoved(height: Int, target: Int) {
        keyboard.moved(height, target)
        for (live in kept.values) live.view.layoutMoving = keyboard.moving
    }

    /** How the terminal on screen is attaching. */
    val state: StateFlow<PaneState> = shown
        .flatMapLatest { it?.state ?: flowOf(PaneState.Waiting) }
        .stateIn(scope, SharingStarted.Eagerly, PaneState.Waiting)

    /** The terminal on screen is only watched: see [takeOver]. */
    val observing: StateFlow<Boolean> = shown
        .flatMapLatest { it?.observing ?: flowOf(true) }
        .stateIn(scope, SharingStarted.Eagerly, true)

    private val _refused = MutableStateFlow(false)

    /** You just typed into a terminal that's only watched: true for a moment, to say so. */
    val refused: StateFlow<Boolean> = _refused
    private val forget = Runnable { _refused.value = false }

    private fun refuse() {
        _refused.value = true
        main.removeCallbacks(forget)
        main.postDelayed(forget, REFUSED_MS)
    }

    /** Your font size (dp). */
    private var font = 14f

    private val view: TerminalView? get() = shown.value?.view

    // This viewer's colors and cell size, for the core: it answers programs that
    // ask whether the terminal is dark or light (CSI ? 996 n) from them.
    private var display: Display? = null

    /**
     * The view for `address` (host-qualified): one kept from before, as it was
     * left, or a fresh one (ghostty's grid belongs to one stream).
     */
    fun show(address: String): TerminalView {
        // Leaving one gives it back its own size while off-screen.
        shown.value?.let { if (it !== kept[address]) observe(it, manual = it.manualObserve) }
        val made = madeHere(address)
        val wantObserve = observeByDefault() && !made
        val live = kept.remove(address) ?: attach(address, initialObserve = wantObserve)
        kept[address] = live
        live.view.layoutMoving = keyboard.moving
        // The oldest beyond what's kept let go of their streams.
        while (kept.size > KEPT) {
            val oldest = kept.keys.first()
            kept.remove(oldest)?.let(::free)
        }
        shown.value = live
        if (made || (!wantObserve && !live.manualObserve)) takeOver()
        else if (live.observing.value) live.view.hideKeyboard()
        live.view.detach()
        return live.view
    }

    /** Takes the terminal on screen over: it's sized to this screen, and typing goes to it. */
    fun takeOver(showKeyboard: Boolean = false) {
        val live = shown.value ?: return
        live.manualObserve = false
        // First: the attach below waits for it, to be at the size it leaves.
        if (showKeyboard) {
            keyboard.asked(open = true)
            live.view.showKeyboard()
        }
        if (live.observing.value) {
            live.observing.value = false
            live.pinched = false
            _refused.value = false
            // Until the keyboard is there it looks as it did, then it's fitted: here too, not only by
            // the attach, which isn't made anew when it was watched for less than a turn.
            if (keyboard.still) fitToScreen(live)
            else scope.launch {
                keyboard.settled()
                if (!live.observing.value) fitToScreen(live)
            }
        }
    }

    /** A terminal taken over gets your font size, then its program the grid that makes. */
    private fun fitToScreen(live: Live) {
        if (!live.view.observeOnly) return
        fit(live)
        live.view.observeOnly = false
    }

    /** Switches the terminal on screen into Observe mode explicitly until you tap Fit. */
    fun observeCurrent() {
        val live = shown.value ?: return
        observe(live, manual = true)
    }

    /** App returned to foreground: restore Fit on the active terminal unless Observe is preferred. */
    fun onForeground() {
        val live = shown.value ?: return
        if (screens > 0 && !observeByDefault() && !live.manualObserve) takeOver()
    }

    /** How many terminal screens there are: two for a moment, when one takes the other's place. */
    private var screens = 0

    fun screenShown() {
        screens++
    }

    /** Off the terminal screen, its terminal gets its own size back; not when another screen of it is already there. */
    fun screenGone() {
        screens--
        // A screen in its place counts itself only after this one is gone.
        main.post {
            if (screens == 0) {
                observeAll()
                // None is there to say where the keyboard goes from here.
                keyboardMoved(0, 0)
            }
        }
    }

    /** Only watches every terminal: out of sight, or off the terminal screen. */
    fun observeAll() = kept.values.forEach { observe(it, manual = it.manualObserve) }

    private fun observe(live: Live, manual: Boolean) {
        live.manualObserve = manual
        if (live.observing.value) return
        live.view.observeOnly = true
        live.observing.value = true
        live.pinched = false
        // The attach that follows, this one's or that of the terminal shown next, waits for it to be gone.
        keyboard.asked(open = false)
        live.view.hideKeyboard()
        fit(live)
    }

    /**
     * Sets the font: yours when the terminal is this screen's; watched, small
     * enough for all of it to show where it can, since the program draws for
     * its own size and anything narrower would only wrap and cut it.
     */
    private fun fit(live: Live) {
        val v = live.view
        fun set(dp: Float) {
            live.font = dp
            v.setFontSize(dp)
        }
        val own = live.own.takeIf { live.observing.value }
        if (own == null) {
            live.fitted = null
            set(font)
        } else {
            val to = Fitted(v.gridArea, own, font, live.typeface)
            if (live.fitted != to) {
                set(fitFont(own, font) { dp ->
                    v.setFontSize(dp)
                    v.gridSize
                })
                // Not laid out yet: there was nothing to fit it to.
                live.fitted = to.takeIf { v.gridSize != null }
            }
        }
        live.grid.value = v.gridSize
    }

    private fun attach(address: String, initialObserve: Boolean): Live {
        val made = TerminalView(context)
        val live = Live(made, MutableStateFlow(PaneState.Waiting), initialObserve)
        made.observeOnly = initialObserve
        made.onInput = { bytes ->
            val stream = live.stream
            when {
                // The core would drop it; the program's own questions are its own screen's to answer.
                live.observing.value -> if (!live.parsing) refuse()
                stream != null -> stream.write(bytes)
                else -> live.early?.write(bytes)
            }
        }
        // While attaching there's no stream to tell: attachedAt catches up.
        made.onResize = { cols, rows -> live.stream?.resize(cols, rows) }
        // Taken over already, it's only waiting for the keyboard.
        made.onObserveTap = { if (live.observing.value) refuse() }
        made.onZoom = { dp ->
            live.pinched = true
            live.font = dp
            live.fitted = null
        }
        // Laid out, or settled at another size (rotation, the keyboard, a pinch).
        made.onGridSize = {
            if (live.observing.value && !live.pinched) fit(live)
            // Yours: a font you pinched stays.
            else live.grid.value = made.gridSize
        }
        made.onLink = ::openLink
        made.onImages = { sendImages(address, it) }
        live.job = scope.launch {
            launch {
                sizes(address).collect {
                    live.own = it
                    if (live.observing.value && !live.pinched) fit(live)
                }
            }
            // The connection it was last attached over: another one means the line dropped,
            // the same one that you took it over, or back.
            var last: Client? = null
            // Attach once there's a client and a grid. Taken over, a later resize (the
            // keyboard, rotation) goes to the live stream, never a fresh attach. Watched, the
            // program won't draw again for a grid that changed here: a fresh attach paints it.
            combine(client(hostOf(address)), live.observing, live.grid) { c, observe, grid ->
                Want(c, observe, if (observe) grid else grid?.let { 0 to 0 })
            }.distinctUntilChanged().collectLatest { (c, observe, laid) ->
                // The program exited: its last screen and why stay.
                val ended = live.state.value is PaneState.Ended && (c == null || c === last)
                if (ended || c == null || laid == null) {
                    live.early = null
                    if (!observe) fitToScreen(live)
                    if (!ended) live.state.value = PaneState.Waiting
                    return@collectLatest
                }
                live.early = if (observe) null else EarlyInput()
                // At the size it'll have, not one it's about to lose: the keyboard is coming (you
                // tapped to type) or going (the terminal before this one had it).
                if (shown.value === live) {
                    made.awaitLayout()
                    keyboard.settled()
                }
                if (!observe) fitToScreen(live) else if (!live.pinched) fit(live)
                // The grid too, before the first paint comes.
                made.commitSize()
                // Fitted to another grid just now, this starts over with that one meanwhile.
                if (observe && (last != null || live.grid.value != laid)) delay(REPAINT_MS)
                val own = live.own
                val s = if (observe) own ?: laid else made.gridSize ?: laid
                live.state.value = PaneState.Attaching
                // Attaching at another size resizes the program: the core's first paint
                // is its old frame cut to the new size, and the program redraws right
                // after. Show neither the old frame nor the jump: hold the grid until
                // its output pauses.
                val settling = !observe && own != null && own != s
                val settled = Runnable {
                    made.held = false
                    if (live.stream != null) live.state.value = PaneState.Live
                }
                // Apart from the pause timer, which output keeps pushing back: a program
                // that never stops printing shows too.
                val cap = Runnable { settled.run() }
                val a = try {
                    c.attach(
                        localOf(address),
                        AttachOptions(
                            s.first,
                            s.second,
                            history = 2000,
                            observe = observe.takeIf { it },
                            resumed = last != null && last !== c,
                            // The program's own screen says what colors it's on.
                            display = display.takeIf { !observe },
                        ),
                    )
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    live.early = null
                    live.state.value = PaneState.Failed(e.reason)
                    return@collectLatest
                }
                last = c
                live.stream = a
                live.early?.let { a.write(it.toByteArray()) }
                live.early = null
                // The size it has now; the grid's own follows if that changed while attaching.
                (if (observe) own else s)?.let { (cols, rows) -> made.attachedAt(cols, rows) }
                if (settling) {
                    made.held = true
                    main.postDelayed(cap, SETTLE_MAX_MS)
                }
                // Stream listeners run on the client's thread; the view is the main thread's.
                // What arrives while the main thread is busy is written together, so a
                // backlog is parsed before the next frame rather than one chunk per frame,
                // but in turns of at most PARSE_BUDGET_MS, so a flood doesn't hold frames
                // and touches until it's all in. Posted to the main thread rather than the
                // view: one off screen is detached, and its output must still be parsed and
                // credited. The end comes in order, after the output before it.
                val backlog = Backlog<End>(
                    now = SystemClock::uptimeMillis,
                    post = { main.post(it) },
                    budgetMs = PARSE_BUDGET_MS,
                    write = { chunk ->
                        if (live.stream === a) {
                            live.parsing = true
                            try {
                                made.write(chunk)
                            } finally {
                                live.parsing = false
                            }
                            // Parsed: credit the stream for them.
                            a.consumed(chunk.size)
                        }
                    },
                    ended = { end ->
                        // Not when it was closed here, to attach another way: the program is still running.
                        if (live.stream === a) {
                            live.stream = null
                            when (end) {
                                is End.Lost -> live.state.value = PaneState.Waiting
                                is End.Closed -> {
                                    made.finish()
                                    live.state.value = PaneState.Ended(end.summary)
                                }
                            }
                        }
                    },
                    afterTurn = {
                        if (made.held) {
                            main.removeCallbacks(settled)
                            main.postDelayed(settled, SETTLED_MS)
                        }
                    },
                )
                a.onData(backlog::add)
                a.onEnd(backlog::end)
                if (!observe) a.focus(shown.value === live)
                if (!settling) live.state.value = PaneState.Live
                try {
                    awaitCancellation()
                } finally {
                    main.removeCallbacks(settled)
                    main.removeCallbacks(cap)
                    made.held = false
                    a.close()
                    if (live.stream === a) live.stream = null
                }
            }
        }
        return live
    }

    private fun free(live: Live) {
        live.job?.cancel()
        live.stream = null
        live.view.detach()
        live.view.destroy()
        if (shown.value === live) shown.value = null
    }

    /** Draws with the user's font and the Herdr palette in use (the terminal on screen's). */
    fun style(prefs: Prefs, colors: HerdrColors) {
        val live = shown.value ?: return
        val v = live.view
        live.typeface = typeface(prefs.font)
        v.setTypeface(live.typeface)
        val targetFont = prefs.fontSize.toFloat()
        val fontChanged = targetFont != font || live.styledFont != targetFont
        font = targetFont
        if (fontChanged) {
            live.styledFont = targetFont
            live.pinched = false
            fit(live)
        }
        v.setLigatures(prefs.drawLigatures)
        v.setKeyBar(
            when {
                !prefs.keyBar -> KeyBarMode.OFF
                prefs.keyBarTyping -> KeyBarMode.TYPING
                else -> KeyBarMode.ALWAYS
            },
        )
        v.setTheme(
            TerminalTheme(
                background = colors.background.hex(),
                foreground = colors.terminalForeground.hex(),
                cursorColor = colors.cursor.hex(),
                selectionBackground = colors.selection.hex(),
                palette = colors.ansi.map { it.hex() },
            ),
        )
        v.setClipboardWrite(prefs.clipboardWrite)
        val (cellWidth, cellHeight) = v.cellPixels
        val next = Display(
            bg = colors.background.hex(),
            fg = colors.terminalForeground.hex(),
            cursor = colors.cursor.hex(),
            cell = listOf(cellWidth, cellHeight),
        )
        if (next != display) {
            display = next
            for (l in kept.values) if (!l.observing.value) l.stream?.facts(next)
        }
        v.setKeyColors(
            KeyColors(
                background = colors.chrome.hex(),
                key = colors.raised.hex(),
                foreground = colors.foreground.hex(),
                activeKey = colors.solid.hex(),
                activeForeground = colors.solidForeground.hex(),
            ),
        )
    }

    /**
     * A tapped link, in the browser; false when it isn't one to open. Only
     * http(s): an OSC 8 target is whatever the program wrote, and other
     * schemes (intent:, file:, app links) aren't for a terminal to open.
     */
    private fun openLink(link: String): Boolean {
        val uri = Uri.parse(link)
        if (uri.scheme?.lowercase() !in setOf("http", "https") || uri.host.isNullOrEmpty()) return false
        return try {
            context.startActivity(Intent(Intent.ACTION_VIEW, uri).addCategory(Intent.CATEGORY_BROWSABLE))
            true
        } catch (_: ActivityNotFoundException) {
            false
        }
    }

    // Images and other files on their way to a terminal.
    private val inFlight = MutableStateFlow(0 to 0)

    /** What's on its way to a terminal, to show while it goes ("sending 2 files…"); null when nothing is. */
    val sending: StateFlow<String?> = inFlight.map { (images, files) ->
        val n = images + files
        when {
            n == 0 -> null
            files == 0 -> if (n == 1) "sending image…" else "sending $n images…"
            else -> if (n == 1) "sending file…" else "sending $n files…"
        }
    }.stateIn(scope, SharingStarted.Eagerly, null)

    /** Images for `address`'s program (picked, pasted, or the keyboard's), made ready for agents ([readImage]). */
    fun sendImages(address: String, uris: List<Uri>) = send(address, uris, files = false)

    /** Files for `address`'s program, as they are ([readFile]). */
    fun sendFiles(address: String, uris: List<Uri>) = send(address, uris, files = true)

    /**
     * Each copied beside `address`, on its machine, then where they landed
     * pasted into it, as herdr-app pastes an image into a terminal elsewhere.
     * One that can't go (too big, unreadable) doesn't stop the others.
     */
    private fun send(address: String, uris: List<Uri>, files: Boolean) {
        if (uris.isEmpty()) return
        // Its path is pasted, which is typing.
        if (kept[address]?.observing?.value != false) {
            Toast.makeText(context, "Only watching this terminal: take it over first, then send.", Toast.LENGTH_LONG).show()
            return
        }
        fun count(by: Int) = inFlight.update { (i, f) -> if (files) i to f + by else i + by to f }
        scope.launch {
            count(uris.size)
            val failed = mutableListOf<String>()
            try {
                val c = client(hostOf(address)).first() ?: error("Not connected")
                val paths = uris.mapNotNull { uri ->
                    try {
                        val upload = withContext(Dispatchers.IO) {
                            if (files) readFile(context.contentResolver, uri) else readImage(context.contentResolver, uri)
                        }
                        put(c, localOf(address), upload.name, upload.bytes)
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        failed += e.reason
                        null
                    }
                }
                if (paths.isNotEmpty()) kept[address]?.view?.paste(pasted(paths))
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                failed += e.reason
            } finally {
                count(-uris.size)
            }
            if (failed.isNotEmpty()) {
                val what = if (files) "file" else "image"
                Toast.makeText(context, "Couldn't send the $what: ${failed.joinToString("; ")}", Toast.LENGTH_LONG).show()
            }
        }
    }

    private val typefaces = mutableMapOf<String?, Typeface?>()

    private fun typeface(font: String?): Typeface? = typefaces.getOrPut(font) {
        when (font) {
            "JetBrains Mono" -> ResourcesCompat.getFont(context, R.font.jetbrains_mono)
            "Geist Mono" -> ResourcesCompat.getFont(context, R.font.geist_mono)
            else -> null
        }
    }

    /** A hardware keyboard's key for the terminal on screen, if one is; false if it isn't taken. */
    fun takeHardwareKey(event: KeyEvent): Boolean = view?.takeIf { it.isShown }?.takeHardwareKey(event) ?: false

    /** Detaches and frees every terminal (none to show, or the activity is gone). */
    fun release() {
        for (live in kept.values) free(live)
        kept.clear()
        shown.value = null
    }
}
