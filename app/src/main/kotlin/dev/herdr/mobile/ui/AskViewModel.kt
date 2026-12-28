// The questions an agent asks its user (herdr-ask-user on the desktop), as
// state for AskUserSheet.kt. What you've filled in belongs to the question,
// not to the sheet: closing keeps it, until it's sent, cancelled or answered
// on another screen.

package dev.herdr.mobile.ui

import androidx.lifecycle.ViewModel
import dev.herdr.mobile.session.MachineState
import dev.herdr.mobile.session.Session
import dev.herdr.mobile.session.Surveys
import dev.herdr.mobile.session.Terminal
import dev.herdr.mobile.session.askTargetOf
import dev.herdr.mobile.session.hostOf
import dev.herdr.mobile.session.localOf
import dev.herdr.mobile.session.reason
import dev.herdr.mobile.session.same
import herdr.core.AskTarget
import herdr.core.RpcError
import herdr.core.Survey
import herdr.core.SurveyAnswer
import herdr.core.SurveyQuestion
import herdr.core.isStaleQuestionError
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.launch

/** The most herdr-agents takes as your own words for one question, in UTF-8 bytes. */
const val REPLY_LIMIT = 8192

const val STALE_QUESTION = "Question changed or already answered elsewhere"

/** One question and what you've said to it. */
data class AskStep(val question: SurveyQuestion, val selected: List<Int> = emptyList(), val text: String = "") {
    val tooLong: Boolean get() = text.toByteArray(Charsets.UTF_8).size > REPLY_LIMIT
    val filled: Boolean get() = !tooLong && (selected.isNotEmpty() || text.isNotBlank())
}

/** What's under way with the agent's host. */
enum class AskWork { Loading, Sending, Cancelling }

/** A question's sheet: its draft, and how it's going. */
data class AskForm(
    val title: String = "",
    /** Empty until they're loaded. */
    val steps: List<AskStep> = emptyList(),
    val tab: Int = 0,
    val work: AskWork? = null,
    /** Cancel was tapped once: asking whether you mean it. */
    val confirm: Boolean = false,
    val error: String? = null,
    /** Its machine can be reached. */
    val online: Boolean = true,
) {
    val step: AskStep? get() = steps.getOrNull(tab)
    val last: Boolean get() = tab == steps.lastIndex
    val ready: Boolean get() = steps.isNotEmpty() && steps.all { it.filled }
    val canSubmit: Boolean get() = ready && online && work == null
    val canCancel: Boolean get() = online && work == null

    /** Whether the main button does something: on to the next question, or submit. */
    val canAdvance: Boolean get() = if (last) canSubmit else work == null && step?.filled == true
}

/** The sheet while it's open. No [target] yet: a link's host is still connecting. */
data class AskSheet(val target: AskTarget?, val form: AskForm)

private fun checked(survey: Survey): List<AskStep> {
    val questions = survey.questions
    check(questions.size in 1..4 && questions.all { it.options.size in 2..4 }) { "Invalid questionnaire." }
    return questions.map { AskStep(it) }
}

class AskViewModel(
    private val surveys: Surveys,
    private val scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate),
) : ViewModel(scope) {
    private class Link(val address: String, val question: String?)

    // On the scope's one thread, all of it.
    private var forms = emptyMap<AskTarget, AskForm>()
    private var open: AskTarget? = null

    /** A link to a question whose host hasn't listed its terminals yet. */
    private var waiting: Link? = null

    private val _sheet = MutableStateFlow<AskSheet?>(null)

    /** The open sheet, null while there's none. */
    val sheet: StateFlow<AskSheet?> = _sheet

    private val _notices = Channel<String>(Channel.BUFFERED)

    /** What to say once the sheet is gone. */
    val notices: Flow<String> = _notices.receiveAsFlow()

    init {
        scope.launch { surveys.session.collect(::follow) }
    }

    private fun show() {
        val target = open
        _sheet.value = when {
            target != null -> forms[target]?.let { AskSheet(target, it) }
            waiting != null -> AskSheet(null, AskForm(title = "Agent question", work = AskWork.Loading))
            else -> null
        }
    }

    private fun edit(target: AskTarget?, change: (AskForm) -> AskForm) {
        val form = forms[target ?: return] ?: return
        forms = forms + (target to change(form))
        show()
    }

    // ---- Which question, and is it still asked

    private sealed interface Found {
        class Here(val terminal: Terminal) : Found

        /** Its host is away: nothing says it was answered. */
        data object Away : Found
        data object Gone : Found
    }

    private fun Session.find(target: AskTarget): Found {
        val asking = terminals.filter { target.same(askTargetOf(it)) }
        // The way it was opened, unless another host still reaches it.
        val best = asking.sortedBy { it.address != target.address }.minByOrNull { it.offline }
        if (best != null) return Found.Here(best)
        // What a host last said before it went away may be old.
        val there = terminals.find { it.address == target.address }
        return if (if (there != null) there.offline else hostDown(target.address)) Found.Away else Found.Gone
    }

    private fun Session.hostDown(address: String) =
        machines.any { it.host == hostOf(address) && it.name == null && it.state != MachineState.Connected }

    /** `name · space · t7 · @host`, as the desktop's. */
    private fun Session.titleOf(t: Terminal): String {
        val space = spaces.find { it.id == t.space }?.name
        val machine = machines.find { it.host == t.host && it.name == t.on }?.label ?: t.machine
        return listOfNotNull(t.given ?: t.program.name, space, localOf(t.address).substringAfterLast('/'), machine?.let { "@$it" })
            .filter { it.isNotEmpty() }.joinToString(" · ")
    }

    /** Opens what `address` asks; `question`: only that one (a link's). */
    fun open(address: String, question: String? = null) {
        open = null
        waiting = Link(address, question)
        resolve(surveys.session.value)
        show()
    }

    private fun resolve(s: Session) {
        val link = waiting ?: return
        val asking = s.terminals.filter { askTargetOf(it) != null }
        // A link's terminal may be reached another way by now: its question says which it is.
        val t = if (link.question == null) asking.find { it.address == link.address }
        else asking.filter { it.facts?.question == link.question }.let { all -> all.find { it.address == link.address } ?: all.firstOrNull() }
        if (t != null) {
            waiting = null
            return open(t, s)
        }
        val there = s.terminals.find { it.address == link.address }
        val listed = s.terminals.any { it.host == hostOf(link.address) } && !s.hostDown(link.address)
        if (there?.offline == true || !listed) return
        waiting = null
        _notices.trySend(STALE_QUESTION)
    }

    private fun open(t: Terminal, s: Session) {
        val target = askTargetOf(t) ?: return
        open = target
        val form = forms[target] ?: AskForm()
        forms = forms + (target to form.copy(title = s.titleOf(t), online = !t.offline, confirm = false))
        show()
        if (form.steps.isEmpty()) load()
    }

    /** Each time the hosts say something: questions answered elsewhere go, with what was filled in. */
    private fun follow(s: Session) {
        for ((target, form) in forms) {
            // Our own answer makes it go too: its reply says how that went.
            if (form.work == AskWork.Sending || form.work == AskWork.Cancelling) {
                (s.find(target) as? Found.Here)?.let { f -> edit(target) { it.copy(online = !f.terminal.offline) } }
                continue
            }
            when (val found = s.find(target)) {
                Found.Gone -> stale(target)
                Found.Away -> edit(target) { it.copy(online = false) }
                is Found.Here -> {
                    val now = target.copy(address = found.terminal.address)
                    val next = form.copy(title = s.titleOf(found.terminal), online = !found.terminal.offline)
                    if (now != target && form.work == null) {
                        forms = forms - target + (now to next)
                        if (open == target) open = now
                        show()
                    } else if (next != form) edit(target) { next }
                    // Back: what couldn't be loaded can be now.
                    if (!form.online && next.online && open == now) load()
                }
            }
        }
        resolve(s)
        show()
    }

    private fun drop(target: AskTarget) {
        forms = forms - target
        if (open == target) open = null
        show()
    }

    private fun stale(target: AskTarget) {
        val shown = open == target
        drop(target)
        if (shown) _notices.trySend(STALE_QUESTION)
    }

    // ---- Talking to the agent's host

    private fun run(target: AskTarget, work: AskWork, block: suspend () -> Unit) {
        edit(target) { it.copy(work = work, confirm = false, error = null) }
        scope.launch {
            try {
                block()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (target !in forms) return@launch
                if (isStaleQuestionError(e.reason) || surveys.session.value.find(target) == Found.Gone) return@launch stale(target)
                // The line dropped with the answer on its way: it may have arrived.
                val unsure = work != AskWork.Loading && e is RpcError && (e.kind == "lost" || e.kind == "timeout")
                val message = if (unsure) "Delivery uncertain: ${e.reason}. Check the terminal before sending it again." else e.reason
                edit(target) { it.copy(work = null, error = message) }
                if (open != target && work == AskWork.Sending) _notices.trySend("Your answer wasn't confirmed. $message")
            }
        }
    }

    /** Fetches the open question's words, unless they're here or on their way. Again, after it failed. */
    fun load() {
        val target = open ?: return
        val form = forms[target] ?: return
        if (form.steps.isNotEmpty() || form.work != null || !form.online) return
        run(target, AskWork.Loading) {
            val steps = checked(surveys.loadSurvey(target.address, target))
            edit(target) { it.copy(steps = steps, work = null) }
            // It may have been answered, or reached another way, while it loaded.
            follow(surveys.session.value)
        }
    }

    /** Sends the answers. Only ever by a tap: a delivery that's uncertain isn't tried again by itself. */
    fun submit() {
        val target = open ?: return
        val form = forms[target] ?: return
        if (!form.canSubmit) return
        run(target, AskWork.Sending) {
            surveys.answerSurvey(target.address, target, form.steps.map { SurveyAnswer(it.selected, it.text) })
            drop(target)
        }
    }

    /** Asks whether you mean it; [confirmCancel] does it. */
    fun cancel() = edit(open) { if (it.canCancel) it.copy(confirm = true) else it }

    fun keepAnswering() = edit(open) { it.copy(confirm = false) }

    fun confirmCancel() {
        val target = open ?: return
        val form = forms[target] ?: return
        if (!form.confirm || !form.canCancel) return
        run(target, AskWork.Cancelling) {
            surveys.cancelSurvey(target.address, target)
            drop(target)
        }
    }

    /** Closes the sheet; what's filled in stays for the next time. */
    fun close() {
        edit(open) { it.copy(confirm = false, error = null) }
        open = null
        waiting = null
        show()
    }

    // ---- Filling it in

    private fun answer(change: (AskStep) -> AskStep) = edit(open) { f ->
        val step = f.step
        if (step == null || f.work != null) f
        else f.copy(steps = f.steps.toMutableList().also { it[f.tab] = change(step) }, confirm = false)
    }

    /** Picks an option, or takes it back where several can be. One choice, or your own words: not both. */
    fun choose(option: Int) = answer { s ->
        when {
            option !in s.question.options.indices -> s
            !s.question.multiSelect -> s.copy(selected = listOf(option), text = "")
            option in s.selected -> s.copy(selected = s.selected - option)
            else -> s.copy(selected = (s.selected + option).sorted())
        }
    }

    fun type(text: String) = answer { s ->
        s.copy(text = text, selected = if (!s.question.multiSelect && text.isNotBlank()) emptyList() else s.selected)
    }

    fun select(tab: Int) = edit(open) { if (tab in it.steps.indices) it.copy(tab = tab, confirm = false) else it }

    fun back() = _sheet.value?.form?.let { select(it.tab - 1) } ?: Unit

    /** On to the next question; from the last, submits. */
    fun advance() {
        val form = _sheet.value?.form ?: return
        if (!form.canAdvance) return
        if (form.last) submit() else select(form.tab + 1)
    }
}
