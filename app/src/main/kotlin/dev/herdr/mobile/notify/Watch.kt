// What rings: follows the agents from session to session and says which of
// their changes are news. Pure, so it's tested without Android; Notifier.kt
// shows and sounds what it says.

package dev.herdr.mobile.notify

import dev.herdr.mobile.session.Session
import dev.herdr.mobile.session.Terminal
import dev.herdr.mobile.session.askTargetOf
import herdr.core.AgentAlert
import herdr.core.AgentState
import herdr.core.AskTarget
import herdr.core.Attention
import herdr.core.TeamNode

/** Asked you a question, waits on you otherwise, its turn failed, or finished. */
enum class Alert { Ask, Blocked, Failed, Done }

/**
 * The desktop's rule: entering blocked (or error) needs you; a busy agent
 * going quiet finished, which is news only if you weren't looking.
 */
fun alertFor(prev: AgentState?, new: AgentState?, looking: Boolean): Alert? {
    fun busy(s: AgentState?) = s == AgentState.Working || s?.blocked == true
    return when {
        new?.blocked == true && prev?.blocked != true -> Alert.Blocked
        busy(prev) && new != null && !busy(new) && !looking -> Alert.Done
        else -> null
    }
}

/** One working agent, for the ongoing notification. */
data class Working(val address: String, val title: String)

/** An alert to give. */
data class Ring(
    /** The terminal, whichever host shows it ([Terminal.uid]): one alert each. */
    val uid: String,
    /** Its app-wide address now. */
    val address: String,
    val alert: Alert,
    /** The agent; a helper names whom it's under. */
    val title: String,
    /** What happened: `Quota exhausted`. */
    val what: String,
    /** Its tool, space and machine. */
    val where: String,
    val looking: Boolean = false,
    /** What it asks ([Alert.Ask]). */
    val question: AskTarget? = null,
    /** Its helpers just finished, which may wake it up again: news only if it stays quiet. */
    val unsettled: Boolean = false,
    /** Says better what an alert already given meant. */
    val correction: Boolean = false,
) {
    /** The line under the title; a question's own words when they're known. */
    fun text(preview: String?): String = listOf(preview?.takeIf { alert == Alert.Ask } ?: what, where).filter { it.isNotEmpty() }.joinToString(" · ")

    /** Expanded, with what it asks or shows. */
    fun fullText(preview: String): String = if (alert == Alert.Ask) "$preview\n\n$where".trim() else "${text(null)}\n\n$preview"

    /** All a locked screen says. */
    val redacted: String get() = if (alert == Alert.Done) "Agent finished" else "Agent needs you"
}

/** What one look at the session says: alerts to give, agents working, alerts no longer news (by [Ring.uid]). */
data class Tended(val rings: List<Ring>, val working: List<Working>, val settled: List<String>)

/** What an agent's alert and the ongoing notification call it. */
fun titleOf(t: Terminal): String = t.title ?: t.given ?: t.program.name

private fun helperName(t: Terminal): String = t.given ?: t.facts?.role ?: t.program.name

/** `Needs you to trust the folder` after "Needs you:" is `trust the folder`. */
private fun reasonOf(alert: AgentAlert): String =
    alert.text.removePrefix("Needs you to ").removePrefix("Needs your ")

/**
 * Follows the merged session, where each terminal is once however many hosts
 * reach it. What a core had when first listed isn't news, and what's known of
 * it is kept while it's away, so a lost link doesn't ring everything again.
 *
 * A lead is as busy as its team: it finished once nobody works for it. Its
 * helpers' own news are its to deal with, except a dialog only you can answer.
 */
class Watch {
    /** `word`: as [leadWord] or [helperWord] has it; `own`: its own, whatever its helpers do. */
    private class Last(val word: AgentState?, val own: Attention?, val question: String?)

    private val last = HashMap<String, Last>()

    /** The question each terminal last rang for. */
    private val asked = HashMap<String, String>()

    /** Cores listed at least once. */
    private val listed = HashSet<String>()

    /** An alert given. `unseen`: nobody had looked yet, so somebody looking (on any screen) settles it. */
    private class Told(val ring: Ring, val core: String, val unseen: Boolean)

    /** Those still news, by [Ring.uid]. */
    private val told = HashMap<String, Told>()

    /** Whether an alert is still news. */
    fun stands(ring: Ring): Boolean = told[ring.uid]?.ring === ring

    fun tend(s: Session, looking: (String) -> Boolean): Tended {
        val byAddress = s.terminals.associateBy { it.address }
        // What a machine that's away last said is no news.
        val here = s.terminals.filter { !it.offline }.associateBy { it.uid }
        val cores = here.values.mapTo(HashSet()) { it.core }
        val rings = mutableListOf<Ring>()
        val working = mutableListOf<Working>()
        for ((uid, t) in here) {
            val question = askTargetOf(t)
            // On its way to another machine: neither copy says anything of the agent.
            if (question == null && (t.facts?.move != null || t.facts?.arriving == true)) continue
            val node = s.team.byAddress[t.address]
            val helper = node?.nested == true || t.facts?.role != null
            val word = when {
                question != null -> AgentState.Blocked
                helper -> helperWord(t, node)
                else -> leadWord(t, node, byAddress)
            }
            val before = last.put(uid, Last(word, t.attention, question?.question))
            if (!helper && word == AgentState.Working) working += Working(t.address, titleOf(t))
            val news = question != null && asked.put(uid, question.question) != question.question
            if (t.core !in listed) continue

            val see = looking(t.address)
            // Its question is answered: what blocks it now is something else.
            val prev = if (before?.question != null) AgentState.Working else before?.word
            val failure = t.alert?.takeIf { it.kind == AgentAlert.Kind.Failure }
            val alert = when {
                question != null -> Alert.Ask.takeIf { news }
                else -> when (alertFor(prev, word, see)) {
                    null -> null
                    Alert.Done -> if (helper) null else if (failure != null) Alert.Failed else Alert.Done
                    else -> if (failure != null) Alert.Failed else Alert.Blocked
                }
            }
            // Its hook can say why it stopped just after it did.
            val correction = alert == null && failure != null && told[uid]?.ring?.alert == Alert.Done && word == AgentState.Idle
            if (alert == null && !correction) continue
            val ring = Ring(
                uid = uid,
                address = t.address,
                alert = alert ?: Alert.Failed,
                title = if (helper && question == null) helperTitle(s, t, byAddress) else titleOf(t),
                what = when (alert) {
                    Alert.Ask -> "Waiting for your answer"
                    Alert.Blocked -> t.alert?.let { "Needs you: ${reasonOf(it)}" } ?: "Needs you"
                    Alert.Done -> "Done"
                    else -> failure!!.text
                },
                where = listOfNotNull(t.program.name, s.spaces.find { it.id == t.space }?.name, t.machine)
                    .filter { it.isNotEmpty() }.joinToString(" · "),
                looking = see,
                question = question,
                unsettled = if (correction) told.getValue(uid).ring.unsettled
                else question == null && word == AgentState.Idle && (before?.own == Attention.Idle || before?.own == Attention.Done),
                correction = correction,
            )
            rings += ring
            // One whose helpers worked on can have been seen before they finished.
            told[uid] = Told(ring, t.core, unseen = t.attention != Attention.Idle)
        }
        val given = rings.mapTo(HashSet()) { it.uid }
        val settled = told.filter { (uid, it) -> uid !in given && !holds(it, here[uid], cores, looking) }.keys.toList()
        told -= settled.toSet()
        listed += cores
        return Tended(rings, working, settled)
    }

    private fun holds(told: Told, t: Terminal?, cores: Set<String>, looking: (String) -> Boolean): Boolean {
        // Away, it may still be so; closed, it isn't.
        if (t == null) return told.core !in cores
        val now = last[t.uid] ?: return false
        return when (told.ring.alert) {
            Alert.Ask -> now.question == told.ring.question?.question
            Alert.Blocked -> now.word == AgentState.Blocked && now.question == null
            Alert.Failed, Alert.Done -> now.question == null && !looking(t.address) &&
                !(told.unseen && t.attention == Attention.Idle) &&
                (now.word == AgentState.Idle || t.alert?.kind == AgentAlert.Kind.Failure && now.word == AgentState.Blocked)
        }
    }

    /** Only a dialog of its own is for you: its failures and finishes are its lead's. */
    private fun helperWord(t: Terminal, node: TeamNode?): AgentState? = when {
        t.alert?.kind == AgentAlert.Kind.Dialog -> AgentState.Blocked
        t.attention == null -> null
        t.attention == Attention.Working || node?.own == Attention.Working -> AgentState.Working
        else -> AgentState.Idle
    }

    private fun leadWord(t: Terminal, node: TeamNode?, all: Map<String, Terminal>): AgentState? = when {
        t.attention == null -> null
        t.attention == Attention.Blocked -> AgentState.Blocked
        t.attention == Attention.Working || node != null && (node.own == Attention.Working || teamWorks(node, all)) -> AgentState.Working
        else -> AgentState.Idle
    }

    /** Whether any helper that can be reached still has something to do: works, or waits on you in a dialog. */
    private fun teamWorks(node: TeamNode, all: Map<String, Terminal>): Boolean = node.children.any { child ->
        val t = all[child.address]
        t != null && !t.offline && (
            child.own == Attention.Working ||
                child.own == Attention.Blocked && t.alert?.kind != AgentAlert.Kind.Failure ||
                teamWorks(child, all)
            )
    }

    private fun helperTitle(s: Session, t: Terminal, all: Map<String, Terminal>): String {
        val lead = s.team.parents[t.address]?.let(all::get) ?: return helperName(t)
        val name = if (s.team.byAddress[lead.address]?.nested == true) helperName(lead) else titleOf(lead)
        return "${helperName(t)} (under $name)"
    }
}
