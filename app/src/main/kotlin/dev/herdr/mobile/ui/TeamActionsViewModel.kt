// What you can do to an agent herdr-agents runs (its dashboard's keys on the
// desktop: ui/mod.rs, control.rs), as state for TeamActionsSheet.kt, and
// bringing back mains that ended. herdr-agents checks each command again where
// the agent runs; what's off here only says why before you try. A control goes
// on when the sheet closes: it's still there when you open it again, and says
// how it ended either way.

package dev.herdr.mobile.ui

import androidx.lifecycle.ViewModel
import dev.herdr.mobile.session.AppEndedMain
import dev.herdr.mobile.session.NotConnectedException
import dev.herdr.mobile.session.Session
import dev.herdr.mobile.session.TeamOps
import dev.herdr.mobile.session.Terminal
import dev.herdr.mobile.session.askTargetOf
import dev.herdr.mobile.session.awaitListed
import dev.herdr.mobile.session.reason
import herdr.core.AgentsApi
import herdr.core.Attention
import herdr.core.ControlJob
import herdr.core.PendingMessage
import herdr.core.RpcError
import herdr.core.TeamNode
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.launch

/** How often a job is asked how it's going, and for how long. */
private const val POLL_MS = 2_000L
private const val JOB_MS = 300_000L

/** Calls in a row that can fail before a job counts as out of sight. */
private const val MISSES = 3

/** An action's row: not there at all, or there and off, saying why. */
data class Control(val shown: Boolean, val why: String? = null) {
    val on: Boolean get() = shown && why == null
}

private val HIDDEN = Control(false)

data class TeamControls(
    val answer: Boolean = false,
    val reload: Control = HIDDEN,
    val handoff: Control = HIDDEN,
    val move: Control = HIDDEN,
    val pending: Control = HIDDEN,
    val discard: Boolean = false,
    val stop: Control = HIDDEN,
)

/** The CLIs an agent may be handed to: those its settings allow (`none`: none), but its own. */
val Terminal.handoffTargets: List<String>
    get() = facts?.let { f -> f.harnesses.filter { it != f.harness && it != "none" } }.orEmpty()

/** What its state allows (control.rs `ready`, `selected`) and its machine can do. */
fun controlsOf(t: Terminal, node: TeamNode?, api: AgentsApi?): TeamControls {
    val f = t.facts ?: return TeamControls()
    val can = api?.commands.orEmpty()
    // Why nothing can be done to it now.
    val away = when {
        t.offline -> "Its machine is offline"
        !t.agent || f.stopped -> "It has ended"
        f.move != null -> "It's moving to another machine"
        f.arriving -> "It's still arriving"
        f.pid == null || f.session == null -> "It hasn't started a conversation yet"
        else -> null
    }
    val busy = away ?: when (node?.own) {
        Attention.Idle, Attention.Done -> if (f.harness == null) "It hasn't started a conversation yet" else null
        Attention.Blocked -> "It needs you first"
        else -> "Wait until it's idle"
    }
    // Only you control a main; a helper is its lead's.
    val main = f.role == null
    val jobs = main && "control-start" in can && "control-result" in can
    return TeamControls(
        answer = askTargetOf(t) != null && !t.offline,
        reload = Control(main && "control" in can, busy),
        handoff = Control(
            jobs,
            busy ?: when {
                (node?.count ?: 0) > 0 -> "Stop or wait for helpers first"
                t.handoffTargets.isEmpty() -> "Its settings allow no other CLI"
                else -> null
            },
        ),
        move = Control(jobs, busy),
        pending = Control(
            "pending" in can,
            if (t.offline) "Its machine is offline" else "It hasn't started a conversation yet".takeIf { f.session == null },
        ),
        discard = "discard" in can,
        stop = Control("stop-tree" in can, away),
    )
}

/** The agent as you saw it: herdr-agents refuses when it's another by now. */
data class Selected(val address: String, val pid: String, val session: String, val turn: Long) {
    fun same(other: Selected?) = other != null && pid == other.pid && session == other.session
}

private fun selected(t: Terminal): Selected? {
    val f = t.facts ?: return null
    return Selected(t.address, f.pid ?: return null, f.session ?: return null, f.turn)
}

/** What's unfolded in the sheet. */
sealed interface TeamPanel {
    data class Handoff(val targets: List<String>, val target: String) : TeamPanel
    data class Move(
        /** The machines its own one reaches; null while asking. You can type another. */
        val targets: List<String>? = null,
        val machine: String = "",
        val folder: String = "",
    ) : TeamPanel {
        val ready: Boolean get() = machine.isNotBlank() && folder.isNotBlank()
    }

    data class Pending(
        /** Null until they're loaded. */
        val messages: List<PendingMessage>? = null,
        val loading: Boolean = false,
        val error: String? = null,
        /** The one you tapped Discard on: asking whether you mean it. */
        val asking: String? = null,
        /** The one being discarded. */
        val discarding: String? = null,
    ) : TeamPanel

    data class Stop(val question: String) : TeamPanel
}

/** A control under way, or how it ended. */
data class TeamWork(val text: String, val running: Boolean = true, val failed: Boolean = false)

data class TeamSheet(
    /** As last heard: it can be gone, moved away. */
    val terminal: Terminal,
    val gone: Boolean = false,
    val controls: TeamControls = TeamControls(),
    val panel: TeamPanel? = null,
    val work: TeamWork? = null,
    val node: TeamNode? = null,
) {
    /** One thing at a time. */
    val busy: Boolean get() = work?.running == true
}

/** The mains that ended, to bring one back. */
data class ResumeSheetState(
    /** Null until they're loaded. */
    val mains: List<AppEndedMain>? = null,
    val loading: Boolean = false,
    val error: String? = null,
    /** The conversation being brought back. */
    val resuming: String? = null,
)

/** Its name, else its folder's, else its CLI's. */
val AppEndedMain.title: String
    get() = main.name.ifEmpty { main.cwd.trimEnd('/').substringAfterLast('/') }.ifEmpty { main.harness }.ifEmpty { "Agent" }

/** What to call an agent. */
val Terminal.agentName: String get() = given ?: title ?: program.name

class TeamActionsViewModel(
    private val ops: TeamOps,
    /** To the top of the agent lists, or back. */
    private val pin: suspend (address: String, pinned: Boolean) -> Unit,
    /** This phone just made a terminal: it opens fitted to it. */
    private val made: (address: String) -> Unit,
    private val scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate),
    private val pollMs: Long = POLL_MS,
    private val jobMs: Long = JOB_MS,
    private val listedMs: Long = 5_000,
) : ViewModel(scope) {
    /** What the open sheet is about: its terminal, which another host may reach another way later. */
    private class Shown(var terminal: Terminal) {
        var gone = false
        var api: AgentsApi? = null
        var panel: TeamPanel? = null

        /** The agent [panel] was unfolded for. */
        var agent: Selected? = null
    }

    // On the scope's one thread, all of it.
    private var shown: Shown? = null

    /** By [Terminal.uid], as the sheet's: it outlives the sheet, and the way there. */
    private val works = HashMap<String, TeamWork>()

    private val _sheet = MutableStateFlow<TeamSheet?>(null)

    /** The open sheet, null while there's none. */
    val sheet: StateFlow<TeamSheet?> = _sheet

    private val _resume = MutableStateFlow<ResumeSheetState?>(null)

    /** The ended mains' sheet, null while it's closed. */
    val resume: StateFlow<ResumeSheetState?> = _resume

    private val _canResume = MutableStateFlow(false)

    /** A connected machine can bring mains back. */
    val canResume: StateFlow<Boolean> = _canResume

    private val _notices = Channel<String>(Channel.BUFFERED)

    /** How something ended, once its sheet is gone. */
    val notices: Flow<String> = _notices.receiveAsFlow()

    private val _opened = Channel<String>(Channel.BUFFERED)

    /** Terminals to open. */
    val opened: Flow<String> = _opened.receiveAsFlow()

    init {
        scope.launch {
            combine(ops.session, ops.apis) { s, _ -> s }.collect {
                _canResume.value = ops.resumeHosts().isNotEmpty()
                follow(it)
            }
        }
    }

    private fun apiOf(t: Terminal) = ops.apis.value[t.host to t.on]

    private fun show() {
        _sheet.value = shown?.let { s ->
            val node = ops.session.value.team.byAddress[s.terminal.address]
            TeamSheet(
                s.terminal,
                s.gone,
                if (s.gone) TeamControls() else controlsOf(s.terminal, node, s.api),
                s.panel,
                works[s.terminal.uid],
                node,
            )
        }
    }

    /** Each time the hosts say something: what's unfolded was for the agent as it was. */
    private fun follow(s: Session) {
        val it = shown ?: return
        val now = s.terminals.filter { t -> t.uid == it.terminal.uid }.minByOrNull { t -> t.offline }
        it.gone = now == null
        if (now != null) {
            it.terminal = now
            // Its machine being away isn't it losing herdr-agents.
            apiOf(now)?.let { api -> it.api = api }
        }
        val agent = it.agent
        // Away, there's no telling: it stays as it is, and can't be confirmed.
        if (it.panel != null && agent != null && now?.offline != true) {
            val next = now?.let(::selected)
            val controls = now?.let { t -> controlsOf(t, s.team.byAddress[t.address], it.api) }
            val stands = agent.same(next) && controls != null && when (it.panel) {
                is TeamPanel.Handoff -> next?.turn == agent.turn && controls.handoff.on
                is TeamPanel.Move -> next?.turn == agent.turn && controls.move.on
                is TeamPanel.Stop -> controls.stop.on
                else -> true
            }
            if (!stands) {
                it.panel = null
                works[it.terminal.uid] = TeamWork("The agent changed. Nothing was done.", running = false, failed = true)
            } else {
                it.agent = next
                // How many a stop takes along may have changed since it asked.
                if (it.panel is TeamPanel.Stop) it.panel = stopPanel(it.terminal, s)
            }
        }
        show()
    }

    /**
     * Opens a terminal's actions; false when there are none: herdr-agents
     * doesn't run it, or isn't on its machine.
     */
    fun open(address: String): Boolean {
        val t = ops.session.value.terminals.find { it.address == address } ?: return false
        val api = apiOf(t)
        if (t.facts == null || api == null) return false
        close()
        shown = Shown(t).also { it.api = api }
        show()
        return true
    }

    /** Closes the sheet; a control under way goes on, and says how it ended. */
    fun close() {
        // How one ended has been read.
        shown?.terminal?.uid?.let { if (works[it]?.running == false) works -= it }
        shown = null
        show()
    }

    private fun panel(change: (TeamPanel?) -> TeamPanel?) {
        val s = shown ?: return
        s.panel = change(s.panel)
        show()
    }

    /** Unfolds [panel], or folds it away when that's what is open. */
    private inline fun <reified T : TeamPanel> toggle(control: (TeamControls) -> Control, panel: (Terminal) -> T): Boolean {
        val s = shown ?: return false
        if (_sheet.value?.busy == true) return false
        if (s.panel is T) {
            fold()
            return false
        }
        if (_sheet.value?.controls?.let(control)?.on != true) return false
        works -= s.terminal.uid
        s.agent = selected(s.terminal)
        s.panel = panel(s.terminal)
        show()
        return true
    }

    fun fold() = panel { null }

    // ---- At once

    fun openTerminal() {
        val s = shown ?: return
        _opened.trySend(s.terminal.address)
        close()
    }

    fun togglePin() {
        val t = shown?.terminal ?: return
        close()
        scope.launch {
            try {
                pin(t.address, !t.pinned)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                _notices.trySend("Could not ${if (t.pinned) "unpin" else "pin"} it: ${e.reason}")
            }
        }
    }

    // ---- Controls

    /**
     * Runs one, whether or not the sheet stays open. What it returns, or what
     * went wrong, shows in the sheet; or, once that's closed, as a notice.
     */
    private fun run(t: Terminal, doing: String, closes: Boolean = false, block: suspend () -> String) {
        works[t.uid] = TeamWork(doing)
        shown?.panel = null
        show()
        scope.launch {
            val end = try {
                TeamWork(block().ifBlank { "Done." }, running = false)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                // The line dropped with the command on its way: it may have arrived.
                val unsure = e is RpcError && (e.kind == "lost" || e.kind == "timeout")
                TeamWork(if (unsure) "Not confirmed: ${e.reason}. Check the agent before trying again." else e.reason, running = false, failed = true)
            }
            val open = shown?.terminal?.uid == t.uid
            if (open && !(closes && !end.failed)) works[t.uid] = end else {
                works -= t.uid
                if (open) shown = null
                _notices.trySend("${t.agentName}: ${end.text}")
            }
            show()
        }
    }

    fun reload() {
        val s = shown ?: return
        val agent = selected(s.terminal) ?: return
        if (_sheet.value?.let { it.busy || !it.controls.reload.on } != false) return
        run(s.terminal, "Reloading settings…") { ops.reloadSettings(agent.address, agent.pid, agent.session, agent.turn) }
    }

    fun handoff() {
        toggle({ it.handoff }) { t ->
            // The dashboard's own first choice.
            val targets = t.handoffTargets
            TeamPanel.Handoff(targets, if ("codex" in targets) "codex" else targets.first())
        }
    }

    fun handoffTo(target: String) = panel { if (it is TeamPanel.Handoff && target in it.targets) it.copy(target = target) else it }

    fun confirmHandoff() {
        val p = shown?.panel as? TeamPanel.Handoff ?: return
        if (_sheet.value?.controls?.handoff?.on != true) return
        job("Handing off to ${p.target}…", listOf("handoff", p.target))
    }

    fun move() {
        if (!toggle({ it.move }) { t -> TeamPanel.Move(folder = t.facts?.cwd ?: t.cwd) }) return
        val s = shown ?: return
        scope.launch {
            // Without them you can still type one.
            val targets = try {
                ops.moveTargets(s.terminal.address)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                emptyList()
            }
            if (shown !== s) return@launch
            panel { p -> if (p is TeamPanel.Move) p.copy(targets = targets, machine = p.machine.ifBlank { targets.singleOrNull().orEmpty() }) else p }
        }
    }

    fun moveTo(machine: String) = panel { if (it is TeamPanel.Move) it.copy(machine = machine) else it }

    fun moveFolder(folder: String) = panel { if (it is TeamPanel.Move) it.copy(folder = folder) else it }

    fun confirmMove() {
        val p = shown?.panel as? TeamPanel.Move ?: return
        if (!p.ready || _sheet.value?.controls?.move?.on != true) return
        val machine = p.machine.trim()
        job("Moving to $machine…", listOf("move-to-machine", machine, p.folder.trim()))
    }

    /** One that takes longer than a call: started, then asked how it's going until it says. */
    private fun job(doing: String, action: List<String>) {
        val s = shown ?: return
        val t = s.terminal
        val agent = s.agent ?: return
        if (_sheet.value?.busy == true) return
        run(t, doing) {
            ending(t, ops.controlStart(agent.address, agent.pid, agent.session, agent.turn, action))
        }
    }

    /** What a job says once it's done; throws when it failed, or when there's no telling. */
    private suspend fun ending(t: Terminal, job: ControlJob): String {
        var misses = 0
        var waited = 0L
        while (true) {
            delay(pollMs)
            val asked = System.nanoTime()
            val outcome = try {
                ops.controlResult(t.host, t.on, job.job, job.token).also { misses = 0 }
            } catch (e: CancellationException) {
                throw e
            } catch (_: NotConnectedException) {
                // Nothing was asked. The job doesn't need the phone: wait for its host to be back.
                null
            } catch (e: IllegalStateException) {
                // herdr-agents' own word on it: final.
                throw e
            } catch (e: Exception) {
                if (++misses >= MISSES) error("Lost sight of it: ${e.reason}. Check the agent before trying again.")
                null
            }
            if (outcome?.done == true) return if (outcome.ok) outcome.message else error(outcome.message.ifBlank { "It didn't work." })
            // herdr-agents can hold each call for up to 10 seconds.
            waited += pollMs + (System.nanoTime() - asked) / 1_000_000
            if (waited >= jobMs) error("No answer after ${jobMs / 60_000} minutes; it may still be going. Check the agent before trying again.")
        }
    }

    // ---- Stop

    private fun stopPanel(t: Terminal, s: Session): TeamPanel.Stop {
        val below = s.team.byAddress[t.address]?.count ?: 0
        val more = if (below == 0) "" else " and $below ${if (below == 1) "helper" else "helpers"} below it"
        return TeamPanel.Stop("Stop ${t.agentName}$more?")
    }

    /** Asks whether you mean it; [confirmStop] does it. */
    fun stop() {
        toggle({ it.stop }) { stopPanel(it, ops.session.value) }
    }

    fun confirmStop() {
        val s = shown ?: return
        val agent = s.agent ?: return
        val open = _sheet.value ?: return
        if (s.panel !is TeamPanel.Stop || open.busy || !open.controls.stop.on) return
        run(s.terminal, "Stopping…", closes = true) { ops.stopTree(agent.address, agent.pid, agent.session) }
    }

    // ---- Messages on their way

    fun pending() {
        if (toggle({ it.pending }) { TeamPanel.Pending() }) loadPending()
    }

    private fun pendingPanel(of: Shown, change: (TeamPanel.Pending) -> TeamPanel.Pending) {
        if (shown === of) panel { if (it is TeamPanel.Pending) change(it) else it }
    }

    /** What to show for what `block` throws; null when it didn't. */
    private suspend fun problem(block: suspend () -> Unit): String? = try {
        block()
        null
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        e.reason
    }

    fun loadPending() {
        val s = shown ?: return
        val p = s.panel as? TeamPanel.Pending ?: return
        if (p.loading || p.discarding != null) return
        pendingPanel(s) { it.copy(loading = true, error = null, asking = null) }
        scope.launch { fetchPending(s, null) }
    }

    /** `before`: what already went wrong, to keep showing. */
    private suspend fun fetchPending(s: Shown, before: String?) {
        val error = problem {
            val messages = ops.pendingMessages(s.terminal.address)
            pendingPanel(s) { it.copy(messages = messages) }
        }
        pendingPanel(s) { it.copy(loading = false, discarding = null, error = before ?: error) }
    }

    /** Asks whether you mean it; null: you don't. */
    fun askDiscard(id: String?) = panel { if (it is TeamPanel.Pending && it.discarding == null) it.copy(asking = id) else it }

    fun confirmDiscard() {
        val s = shown ?: return
        val p = s.panel as? TeamPanel.Pending ?: return
        val id = p.asking ?: return
        if (p.discarding != null || p.loading) return
        pendingPanel(s) { it.copy(asking = null, discarding = id, error = null) }
        scope.launch {
            // Refused, it may have arrived meanwhile: the list says.
            val error = problem { ops.discardMessage(s.terminal.address, id) }
            fetchPending(s, error)
        }
    }

    // ---- Mains that ended

    fun openResume() {
        _resume.value = ResumeSheetState()
        loadEnded()
    }

    fun closeResume() {
        _resume.value = null
    }

    private fun resumeState(change: (ResumeSheetState) -> ResumeSheetState) {
        _resume.value = _resume.value?.let(change)
    }

    fun loadEnded() {
        val now = _resume.value ?: return
        if (now.loading || now.resuming != null) return
        resumeState { it.copy(loading = true, error = null) }
        scope.launch {
            val problems = mutableListOf<String>()
            val error = problem {
                val mains = ops.listEndedMains { problems += it }
                resumeState { it.copy(mains = mains) }
            }
            resumeState { it.copy(loading = false, error = error ?: problems.joinToString("\n").ifEmpty { null }) }
        }
    }

    fun resume(ended: AppEndedMain) {
        val now = _resume.value ?: return
        if (now.resuming != null) return
        resumeState { it.copy(resuming = ended.main.session, error = null) }
        scope.launch {
            val error = problem {
                val address = ops.resumeMain(ended.host, ended.main.address, ended.main.cwd)
                made(address)
                ops.session.awaitListed(address, listedMs)
                _resume.value = null
                _opened.trySend(address)
            }
            if (error != null) resumeState { it.copy(resuming = null, error = error) }
        }
    }
}
